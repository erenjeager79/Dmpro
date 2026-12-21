package com.dmpro.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast

/**
 * Owns browser tab lifecycle (anti-TurboDM rule: this module alone decides
 * tab create/switch/close). WebViews are kept alive outside the view tree so
 * switching to Downloads NEVER destroys page state (requirement 5).
 */
object TabManager {
    data class Tab(
        val id: Int,
        val webView: WebView,
        var title: String = "New tab",
        var url: String = "about:blank",
        /** REFINED Phase 2: site favicon for the tab rail / tab sheet */
        var favicon: Bitmap? = null,
        var progress: Int = 0,
        /** cached per-page cosmetic injection (Orbit pattern) */
        var cosmeticUrl: String? = null,
        var cosmeticJs: String? = null,
        /** created via window.open / target=_blank (v0.20: sniffed for ad jumps) */
        val fromPopup: Boolean = false,
        /** main-frame navs still to sniff in a popup-born tab (chains resolve in 1-3 hops) */
        var sniffLeft: Int = if (fromPopup) 3 else 0,
        /** tab to return to when this popup tab gets closed as an ad */
        val openerTabId: Int? = null,
        /** stable user-facing pages, separate from WebView redirect history */
        val stableHistory: MutableList<String> = mutableListOf(),
        var stableHistoryIndex: Int = -1,
        var expectedHistoryIndex: Int? = null,
        var adSession: Boolean = false,
        var navigationFromGesture: Boolean = false,
        var navigationWasRedirect: Boolean = false,
        var lastStableUrl: String = "about:blank",
        /** SpeedPass3: restored tab URL not yet loaded (loads on first switch). */
        var pendingUrl: String? = null,
    )

    const val MAX_TABS = 6
    // concurrent: shouldInterceptRequest reads tabs from WebView IO threads
    private val tabs = java.util.concurrent.ConcurrentHashMap<Int, Tab>()
    private var nextId = 1
    /** Most recently active tabs, newest last. Back uses this to return to
     *  the exact tab the user left when a popup/ad has no page history. */
    private val activeHistory = java.util.ArrayDeque<Int>()
    var activeId: Int? = null
        private set

    lateinit var container: FrameLayout
    lateinit var appContext: Context
    private val sessionHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var sessionSavePending = false
    private var restoringSession = false

    /** Brave adblock-rust engine (forked from Orbit Browser, MPL-2.0). */
    val adblock: com.dmpro.app.adblock.AdblockService by lazy {
        com.dmpro.app.adblock.AdblockService.get(appContext)
    }

    /** page-side cosmetic runtime (orbit_cosmetic.js), read once */
    private val cosmeticRuntimeJs: String by lazy {
        runCatching {
            appContext.assets.open("orbit_cosmetic.js").bufferedReader().use { it.readText() }
        }.getOrDefault("")
    }
    var onStateChanged: (() -> Unit)? = null

    /** REFINED v2.5: HTML5 fullscreen handoff to the Activity (it owns the window). */
    var onFullscreenShow: ((android.view.View, WebChromeClient.CustomViewCallback) -> Unit)? = null
    var onFullscreenHide: (() -> Unit)? = null

    /** REFINED v3.2: fired when a tab lands on Google's "unusual traffic"
     *  block page, so the Activity can offer the same search elsewhere. */
    var onGoogleBlocked: ((String) -> Unit)? = null

    /** v3.5: ASK-policy site permission prompts are decided by the Activity
     *  (camera/mic via PermissionRequest, location via geolocation prompt).
     *  (host, kind, grant yes/no) - kind is "media" or "location". */
    var onSitePermission: ((String, String, (Boolean) -> Unit) -> Unit)? = null

    /** v3.5: apply the global browser prefs to one WebView. */
    fun applyBrowserPrefs(wv: WebView) {
        val ctx = appContext
        runCatching {
            wv.settings.apply {
                javaScriptEnabled = BrowserPrefs.jsOnFor(ctx, wv.url)
                blockNetworkImage = BrowserPrefs.blockImages(ctx)
                loadsImagesAutomatically = !BrowserPrefs.blockImages(ctx)
                textZoom = BrowserPrefs.textZoom(ctx)
                if (BrowserPrefs.desktopDefault(ctx) &&
                    !userAgentString.orEmpty().contains("Desktop")
                ) {
                    userAgentString =
                        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                }
            }
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(BrowserPrefs.cookieMode(ctx) != "NONE")
            cm.setAcceptThirdPartyCookies(wv, BrowserPrefs.cookieMode(ctx) == "ALL")
        }
    }

    fun applyBrowserPrefsToAll() {
        tabs.values.forEach { applyBrowserPrefs(it.webView) }
    }

    /** Google's robot block lives at google.<tld>/sorry/... — the page loads,
     *  but search is refused for the whole IP until the CAPTCHA is solved. */
    fun isGoogleSorry(url: String?): Boolean {
        val u = url.orEmpty()
        val host = runCatching { Uri.parse(u).host }.getOrNull().orEmpty()
        return host.contains("google.") && u.contains("/sorry")
    }

    // ad / tracker blocking — mode-aware, persisted, and shared by all tabs
    var adBlockEnabled: Boolean = true

    fun protectionMode(): com.dmpro.app.adblock.ProtectionMode =
        BrowserPrefs.protectionMode(appContext)

    fun applyAdBlockEnabled(enabled: Boolean) {
        adBlockEnabled = enabled
        BrowserPrefs.setAdBlockEnabled(appContext, enabled)
        adblock.decisions.clear()
    }

    fun setProtectionMode(mode: com.dmpro.app.adblock.ProtectionMode) {
        BrowserPrefs.setProtectionMode(appContext, mode)
        adblock.decisions.clear()
    }

    /** REFINED Phase 2: effective state = global toggle AND not excepted for this site. */
    fun adBlockOnFor(url: String?): Boolean =
        adBlockEnabled && BrowserPrefs.adBlockOnFor(appContext, url)

    fun isDesktop(tab: Tab): Boolean =
        tab.webView.settings.userAgentString.orEmpty().contains("Desktop")

    // v0.20: see onCreateWindow — Brave-parity popup handling lives there now.

    // ad-network plumbing in URLs — unambiguous, safe to block even for page
    // navigations (/tdt/?c=…&click_id= popunder landers, prelanders, click?key=)
    private val adPlumbingRe = Regex(
        "(?i)(/td[ts]/\\?c=\\d+|/prelanders?/|/click\\?key=|[?&]click_id=|[/._-]tds\\d*[/._?=&-])"
    )
    // scam/ad keywords — only used to suppress POPUPS, never same-tab navigation
    // (so a YouTube search for a movie named "Casino" still works)
    private val adKeywordRe = Regex(
        "(?i)(casino|satta|betting|kbc\\d|winner|lucky[-_]?draw|giveaway|mystery[-_]?box|" +
            "spin[-_]?wheel|free[-_]?cash|earn[-_]?cash|not[-_]?a[-_]?robot|verify[-_]?robot|" +
            "popunder|adsterra|monetag|propellerads|1xbet|melbet|parimatch|mostbet|4rabet|" +
            "slot|gacor|togel|toto|scatter|maxwin|jackpot|pragmatic|olympus)"
    )

    /** Should this URL be kept away from the user? */
    fun looksLikeAd(url: String): Boolean {
        if (adBlockOnFor(url) &&
            AdBlockEngine.decide(url, null, true, "document", protectionMode()).blocked
        ) return true
        if (adBlockOnFor(url) && adblock.engine.blocks(url, url, "document", "GET")) return true
        return adPlumbingRe.containsMatchIn(url) || adKeywordRe.containsMatchIn(url)
    }

    // shared blocked responses (Orbit pattern: images get 1x1 transparent GIF
    // so page layouts don't collapse; everything else gets an empty response)
    private val BLOCKED = WebResourceResponse("text/plain", "utf-8", null)
    private val GIF_1X1 = byteArrayOf(
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
        0x00, 0x00, 0x00, 0x21, 0xf9.toByte(), 0x04, 0x01, 0x00,
        0x00, 0x00, 0x00, 0x2c, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00,
        0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00, 0x3b
    )

    private fun blockedResponse(request: WebResourceRequest, url: String, type: String?): WebResourceResponse {
        val path = request.url.path.orEmpty()
        val isImage = type == "image" || path.endsWith(".png", true) || path.endsWith(".jpg", true) ||
            path.endsWith(".jpeg", true) || path.endsWith(".gif", true) || path.endsWith(".webp", true) ||
            path.endsWith(".svg", true) || path.endsWith(".ico", true)
        return if (isImage) {
            WebResourceResponse(
                "image/gif", "utf-8", 200, "OK",
                mapOf("Access-Control-Allow-Origin" to "*"),
                GIF_1X1.inputStream()
            )
        } else BLOCKED
    }

    fun isBlockedHost(host: String): Boolean {
        if (!adBlockOnFor("https://$host/")) return false
        return AdBlockEngine.shouldBlock(
            "https://$host/",
            host,
            false,
            "other",
            protectionMode(),
        )
    }

    fun init(context: Context, container: FrameLayout) {
        appContext = context.applicationContext
        adBlockEnabled = BrowserPrefs.adBlockEnabled(appContext)
        if (this::container.isInitialized && this.container !== container) {
            // activity recreation: re-home WebViews stranded on the dead container
            tabs.values.forEach { (it.webView.parent as? android.view.ViewGroup)?.removeView(it.webView) }
        }
        this.container = container
        CookieManager.getInstance().apply {
            setAcceptCookie(true) // item 20: cookies persist → login sessions survive
        }
        // warm the ad-block engine (host list + EasyList) off the UI thread
        Thread { runCatching { AdBlockEngine.load(appContext) } }.start()
        if (tabs.isEmpty()) restoreSession()
        attachActive()
    }

    fun current(): Tab? = activeId?.let { tabs[it] }

    fun all(): List<Tab> = tabs.values.sortedBy { it.id }

    private fun rememberActive(id: Int) {
        activeHistory.remove(id)
        activeHistory.addLast(id)
    }

    private fun previousTabId(excludeId: Int): Int? =
        activeHistory.toList().asReversed().firstOrNull { it != excludeId && tabs[it] != null }

    /** Mark a navigation initiated by the address bar, shortcut, or external link. */
    fun markUserNavigation() {
        current()?.apply {
            adSession = false
            navigationFromGesture = true
            navigationWasRedirect = false
            expectedHistoryIndex = null
        }
    }

    private fun isAdLander(tab: Tab, url: String): Boolean {
        if (url.isBlank() || url == "about:blank") return false
        if (AdBlockEngine.shouldBlock(url, null, true, "document", protectionMode())) return true
        if (adblock.engine.blocks(url, url, "document", "GET")) return true
        if (adPlumbingRe.containsMatchIn(url)) return true
        return tab.fromPopup && adKeywordRe.containsMatchIn(url)
    }

    private fun isAdHopForBack(tab: Tab, url: String): Boolean =
        isAdLander(tab, url) || (tab.adSession && url != tab.lastStableUrl)

    private fun recordStableNavigation(tab: Tab, url: String) {
        if (!url.startsWith("http") || isAdLander(tab, url)) return
        val expected = tab.expectedHistoryIndex
        tab.expectedHistoryIndex = null
        if (expected != null && expected in tab.stableHistory.indices &&
            tab.stableHistory[expected] == url
        ) {
            tab.stableHistoryIndex = expected
            tab.lastStableUrl = url
            return
        }
        if (tab.stableHistoryIndex >= 0 &&
            tab.stableHistory.getOrNull(tab.stableHistoryIndex) == url
        ) {
            tab.lastStableUrl = url
            return
        }
        if (tab.stableHistoryIndex < tab.stableHistory.lastIndex) {
            tab.stableHistory.subList(tab.stableHistoryIndex + 1, tab.stableHistory.size).clear()
        }
        tab.stableHistory.add(url)
        tab.stableHistoryIndex = tab.stableHistory.lastIndex
        tab.lastStableUrl = url
    }

    fun newTab(url: String = "about:blank", fromPopup: Boolean = false, openerTabId: Int? = null, deferLoad: Boolean = false): Tab? { // SpeedPass3 deferLoad
        if (tabs.size >= MAX_TABS) {
            Toast.makeText(appContext, "Max $MAX_TABS tabs — close one first", Toast.LENGTH_SHORT).show()
            return null
        }
        val tab = Tab(id = nextId++, webView = buildWebView(), fromPopup = fromPopup, openerTabId = openerTabId)
        if (url.startsWith("http")) {
            tab.navigationFromGesture = true
        }
        tabs[tab.id] = tab
        switchTab(tab.id) // Brave parity: tap-opened flow tabs take the screen
        if (url != "about:blank" && deferLoad) {
            // SpeedPass3: restored tabs must NOT all load at cold start —
            // creating up to 6 WebViews and loading 6 heavy pages during
            // onCreate got the process killed before opening on iQOO Z9.
            // The page loads the first time the tab is actually switched to.
            tab.pendingUrl = url
            tab.url = url
        } else if (url != "about:blank") tab.webView.loadUrl(url) else tab.url = "about:blank"
        scheduleSessionSave()
        return tab
    }

    fun switchTab(id: Int) {
        val tab = tabs[id] ?: return
        // SpeedPass2 B1: the outgoing tab stops rendering/timers/media —
        // background tabs must not burn CPU/bandwidth away from downloads.
        if (activeId != id) {
            activeId?.let { rememberActive(it) }
            runCatching { tabs[activeId]?.webView?.onPause() } // SpeedPass3 guard
        }
        // detach the old webview (keep its instance + state), attach the new one
        container.removeAllViews()
        (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
        container.addView(
            tab.webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        activeId = id
        runCatching { tab.webView.onResume() } // SpeedPass3 guard
        if (!restoringSession) {
            val pending = tab.pendingUrl
            if (pending != null) {
                tab.pendingUrl = null
                runCatching { tab.webView.loadUrl(pending) }
            }
        }
        rememberActive(id)
        scheduleSessionSave()
        onStateChanged?.invoke()
    }

    /** REFINED Phase 4: last 5 user-closed tabs (popup/ad closes excluded). */
    val recentlyClosed = ArrayDeque<Pair<String, String>>()

    fun closeTab(id: Int, record: Boolean = true, preferredReturnId: Int? = null) {
        val tab = tabs.remove(id) ?: return
        MediaCapture.clearTab(id)
        if (record && !tab.fromPopup && tab.url.startsWith("http")) {
            recentlyClosed.addFirst(tab.title.ifBlank { tab.url } to tab.url)
            while (recentlyClosed.size > 5) recentlyClosed.removeLast()
        }
        (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
        tab.webView.destroy()
        activeHistory.remove(id)
        if (activeId == id) {
            val returnId = preferredReturnId?.takeIf { tabs[it] != null }
                ?: tab.openerTabId?.takeIf { tabs[it] != null }
                ?: previousTabId(id)
                ?: tabs.keys.sorted().lastOrNull()
            activeId = null
            if (returnId != null) switchTab(returnId)
            else {
                container.removeAllViews()
                onStateChanged?.invoke()
            }
        } else onStateChanged?.invoke()
        scheduleSessionSave()
    }

    /** v0.20: Brave-style kill — close the ad tab, return to the opener, named bar. */
    fun killPopupTab(t: Tab, host: String, undoUrl: String) {
        adblock.onBlocked(undoUrl, t.url, "document", "popup redirect")
        val back = t.openerTabId
        val what = if (t.title.isBlank() || t.title == "New tab") host else t.title + " | " + host
        closeTab(t.id, record = false, preferredReturnId = back)
        showClosedBar(what, undoUrl)
    }

    /** v0.20: the "Closed … | Undo" bar (Brave parity: name what died, allow undo). */
    private var closedBar: android.view.View? = null
    private fun showClosedBar(what: String, undoUrl: String?) {
        val ctx = container.context
        val bar = android.widget.LinearLayout(ctx)
        bar.orientation = android.widget.LinearLayout.HORIZONTAL
        bar.setBackgroundColor(0xFF242C37.toInt())
        bar.setPadding(28, 18, 28, 18)
        val msg = android.widget.TextView(ctx)
        msg.text = "Closed: " + what.take(70)
        msg.setTextColor(0xFF8B96A5.toInt())
        msg.textSize = 13f
        msg.maxLines = 1
        bar.addView(msg, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (undoUrl != null && undoUrl.startsWith("http")) {
            val undo = android.widget.TextView(ctx)
            undo.text = "  Undo  "
            undo.setTextColor(0xFFF6B83D.toInt())
            undo.textSize = 14f
            undo.setOnClickListener {
                container.removeView(bar)
                if (closedBar === bar) closedBar = null
                newTab(undoUrl)
            }
            bar.addView(undo)
        }
        closedBar?.let { container.removeView(it) }
        closedBar = bar
        container.addView(bar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM
        ))
        bar.postDelayed({
            if (closedBar === bar) {
                container.removeView(bar)
                closedBar = null
            }
        }, 5000)
    }


    /**
     * REFINED v2.7: smart Back, second attempt (v2.6 recognised ad hops in
     * history but not when the CURRENT page itself was the ad lander - Back
     * then stepped onto the redirector, which threw the user forward again).
     * Now: if this page looks like a lander, every hop of its chain is
     * skipped (same host, same URL traps, blocked/plumbing/keyword URLs);
     * with no real page behind it, a popup tab closes to its opener and a
     * hijacked single tab falls back to the start page instead of sticking.
     */
    /** After a smart Back, ad chains often re-fire instantly; shield briefly. */
    @Volatile
    var backShieldUntil: Long = 0L

    private fun navigateBackTo(tab: Tab, targetUrl: String, targetIndex: Int?): Boolean {
        if (!targetUrl.startsWith("http")) return false
        val list = runCatching { tab.webView.copyBackForwardList() }.getOrNull()
        val steps = list?.let { backList ->
            var index = backList.currentIndex - 1
            while (index >= 0) {
                if (runCatching { backList.getItemAtIndex(index)?.url }.getOrNull() == targetUrl) {
                    return@let backList.currentIndex - index
                }
                index--
            }
            null
        }
        tab.expectedHistoryIndex = targetIndex
        tab.adSession = false
        tab.navigationFromGesture = false
        tab.navigationWasRedirect = false
        backShieldUntil = System.currentTimeMillis() + 6000
        if (steps != null && steps > 0) tab.webView.goBackOrForward(-steps)
        else tab.webView.loadUrl(targetUrl)
        if (targetIndex != null && targetIndex in tab.stableHistory.indices) {
            tab.stableHistoryIndex = targetIndex
            tab.lastStableUrl = targetUrl
        }
        onStateChanged?.invoke()
        return true
    }

    private fun findBackTargetInWebView(tab: Tab): Pair<String, Int?>? {
        val list = runCatching { tab.webView.copyBackForwardList() }.getOrNull() ?: return null
        var index = list.currentIndex - 1
        while (index >= 0) {
            val url = runCatching { list.getItemAtIndex(index)?.url }.getOrNull().orEmpty()
            if (url.startsWith("http") && url != tab.url && !isAdHopForBack(tab, url)) {
                val stableIndex = tab.stableHistory.indexOfFirst {
                    it == url && it != tab.stableHistory.getOrNull(tab.stableHistoryIndex)
                }
                return url to if (stableIndex >= 0) stableIndex else null
            }
            index--
        }
        return null
    }

    /** Smart Back: skip ad redirects, close popup ads to their opener, and
     *  return to the last stable page or the exact tab the user left. */
    fun goBackSmart(): Boolean {
        val tab = current() ?: return false
        val currentUrl = tab.url
        val currentIsAd = tab.adSession || isAdLander(tab, currentUrl)

        if (tab.fromPopup) {
            val opener = tab.openerTabId?.takeIf { tabs[it] != null }
            val previous = previousTabId(tab.id)
            val returnId = opener ?: previous
            backShieldUntil = System.currentTimeMillis() + 6000
            closeTab(tab.id, record = false, preferredReturnId = returnId)
            return true
        }

        val stableIndex = tab.stableHistoryIndex
        if (stableIndex > 0) {
            val targetIndex = stableIndex - 1
            return navigateBackTo(tab, tab.stableHistory[targetIndex], targetIndex)
        }

        findBackTargetInWebView(tab)?.let { (url, targetIndex) ->
            return navigateBackTo(tab, url, targetIndex)
        }

        if (currentIsAd) {
            val previous = previousTabId(tab.id)
            if (previous != null) {
                backShieldUntil = System.currentTimeMillis() + 6000
                if (tab.stableHistory.isEmpty()) closeTab(tab.id, record = false, preferredReturnId = previous)
                else switchTab(previous)
                return true
            }
            if (tabs.size <= 1) {
                backShieldUntil = System.currentTimeMillis() + 6000
                closeTab(tab.id, record = false)
                return newTab() != null
            }
        }

        val previous = previousTabId(tab.id)
        if (previous != null) {
            switchTab(previous)
            return true
        }
        return false
    }

    private fun sessionPrefs(): android.content.SharedPreferences =
        appContext.getSharedPreferences("dmpro_tab_session", Context.MODE_PRIVATE)

    private fun scheduleSessionSave() {
        if (restoringSession || sessionSavePending || !::appContext.isInitialized) return
        sessionSavePending = true
        sessionHandler.postDelayed({
            sessionSavePending = false
            saveSession()
        }, 250)
    }

    /** Persist useful pages only. WebViews stay alive in memory while the
     *  process lives; this restores the visible tab set after process death. */
    fun saveSession() {
        if (!::appContext.isInitialized || restoringSession) return
        val usable = tabs.values.sortedBy { it.id }
            .filter { it.url.startsWith("http") && !isAdLander(it, it.url) && !it.adSession }
        if (usable.isEmpty()) {
            sessionPrefs().edit().clear().apply()
            return
        }
        val urls = org.json.JSONArray()
        val titles = org.json.JSONArray()
        usable.forEach {
            urls.put(it.url)
            titles.put(it.title.ifBlank { it.url })
        }
        val activeIndex = usable.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
        sessionPrefs().edit()
            .putString("urls", urls.toString())
            .putString("titles", titles.toString())
            .putInt("active", activeIndex)
            .apply()
    }

    fun clearSession() {
        if (!::appContext.isInitialized) return
        sessionPrefs().edit().clear().apply()
    }

    private fun restoreSession() {
        val rawUrls = sessionPrefs().getString("urls", null) ?: return
        val rawTitles = sessionPrefs().getString("titles", null)
        val urls = runCatching { org.json.JSONArray(rawUrls) }.getOrNull() ?: return
        val titles = runCatching { rawTitles?.let { org.json.JSONArray(it) } }.getOrNull()
        restoringSession = true
        try {
            val restored = ArrayList<Tab>()
            for (index in 0 until minOf(urls.length(), MAX_TABS)) {
                val url = urls.optString(index)
                if (!url.startsWith("http")) continue
                val tab = runCatching { newTab(url, deferLoad = true) }.getOrNull() ?: continue // SpeedPass3: lazy load + per-tab guard
                tab.title = titles?.optString(index).orEmpty().ifBlank { tab.title }
                restored.add(tab)
            }
            val activeIndex = sessionPrefs().getInt("active", 0)
            restoringSession = false // SpeedPass3: active tab loads now, others stay pending
            restored.getOrNull(activeIndex)?.let { switchTab(it.id) }
        } finally {
            restoringSession = false
            scheduleSessionSave()
        }
    }

    /** Browser leaves the screen: detach but NEVER destroy (requirement 5). */
    fun detachActive() {
        val tab = current() ?: return
        tab.webView.onPause() // SpeedPass2 B1: hidden panel => frozen page
        (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
    }

    fun attachActive() {
        val tab = current() ?: return
        tab.webView.onResume() // SpeedPass2 B1
        if (tab.webView.parent == null) {
            container.addView(
                tab.webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
    }

    /** SpeedPass2 B1: app backgrounded — freeze the visible WebView too. */
    fun pauseActive() {
        runCatching { current()?.webView?.onPause() }
    }

    fun resumeActive() {
        runCatching { current()?.webView?.onResume() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(): WebView {
        val wv = WebView(appContext)
        wv.settings.apply {
            javaScriptEnabled = BrowserPrefs.javaScriptOn(appContext)
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // popups/target=_blank reach onCreateWindow where WE decide:
            // ad → suppressed, legit → opens in a real DMPro tab
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            // v3.5 MUST set
            blockNetworkImage = BrowserPrefs.blockImages(appContext)
            loadsImagesAutomatically = !BrowserPrefs.blockImages(appContext)
            textZoom = BrowserPrefs.textZoom(appContext)
            if (BrowserPrefs.desktopDefault(appContext)) {
                userAgentString =
                    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            }
        }
        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(BrowserPrefs.cookieMode(appContext) != "NONE")
            cm.setAcceptThirdPartyCookies(wv, BrowserPrefs.cookieMode(appContext) == "ALL")
        }

        fun findTab(v: WebView?): Tab? = tabs.values.firstOrNull { it.webView == v }

        // cosmetic bridge: page reports real class/ids, engine answers with CSS
        val bridge = com.dmpro.app.adblock.CosmeticBridge(adblock) { adBlockOnFor(wv.url) }
        bridge.attach(wv)
        wv.addJavascriptInterface(bridge, "OrbitCosmetic")

        // v0.21 Phase B: media capture bridge (DOM scan + fetch/XHR probes)
        wv.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun onMedia(url: String, hint: String, trusted: Int, mimeType: String) {
                MediaCapture.observe(
                    findTab(wv)?.id ?: -1,
                    url,
                    hint,
                    trusted,
                    pageUrl = findTab(wv)?.url.orEmpty(),
                    mimeType = mimeType,
                )
            }

            // SniffPass1: same bridge, plus page title + media duration so
            // rows can be named/identified like 1DM+ (no extra requests).
            @android.webkit.JavascriptInterface
            fun onMediaRich(
                url: String,
                hint: String,
                trusted: Int,
                mimeType: String,
                title: String,
                durationSec: Double,
            ) {
                MediaCapture.observe(
                    findTab(wv)?.id ?: -1,
                    url,
                    hint,
                    trusted,
                    pageUrl = findTab(wv)?.url.orEmpty(),
                    mimeType = mimeType,
                    title = title,
                    durationSec = if (durationSec > 0) durationSec.toLong() else -1L,
                )
            }
        }, "DMProMedia")

        // v0.21 Phase B: the site's own download button lands here — this IS
        // the one tap; it starts immediately with cookies + referer attached
        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            val tabId = findTab(wv)?.id ?: -1
            if (url != null && url.startsWith("http")) {
                MediaCapture.onSiteDownload(
                    tabId,
                    url,
                    contentDisposition,
                    mimeType,
                    contentLength,
                    wv.url,
                    userAgent,
                )
            } else {
                // blob:/data: — the page holds the file in memory (MSE player)
                Toast.makeText(
                    appContext,
                    "In-memory (blob) stream — DMPro cannot save blob players yet; HLS/DASH/direct streams work",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        wv.webViewClient = object : WebViewClient() {
            // v3.5: per-site JavaScript follows the page actually being shown
            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (view != null && !url.isNullOrBlank() && url.startsWith("http")) {
                    val want = BrowserPrefs.jsOnFor(appContext, url)
                    runCatching {
                        if (view.settings.javaScriptEnabled != want) {
                            view.settings.javaScriptEnabled = want
                        }
                    }
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme ?: return false
                val navTab = findTab(view)
                if (request?.isForMainFrame == true && navTab != null) {
                    navTab.navigationFromGesture = request.hasGesture()
                    navTab.navigationWasRedirect = request.isRedirect
                    if (request.hasGesture()) {
                        navTab.adSession = false
                        navTab.expectedHistoryIndex = null
                    }
                    if (isAdLander(navTab, uri.toString())) navTab.adSession = true
                }
                // ad-blocked main-frame navigation: CANCEL it so the current
                // page survives click-hijacks/popunders (instead of a blank tab)
                // v0.20: popup-born tabs are sniffed for their first navigations —
                // ad-chain jumps (mediator -> click_id -> gambling) close the tab
                // Brave-style (named bar + Undo); flow tabs are left alone
                if (request?.isForMainFrame == true &&
                    System.currentTimeMillis() < backShieldUntil &&
                    looksLikeAd(uri.toString())
                ) {
                    return true // just escaped an ad chain - it does not re-open
                }
                if (request?.isForMainFrame == true) {
                    val sniffed = findTab(view)
                    if (sniffed != null && sniffed.fromPopup && sniffed.sniffLeft > 0) {
                        sniffed.sniffLeft--
                        if (adBlockOnFor(uri.toString()) && looksLikeAd(uri.toString())) {
                            killPopupTab(sniffed, uri.host ?: "ad page", uri.toString())
                            return true
                        }
                    }
                }
                val targetUrl = uri.toString()
                val targetDecision = AdBlockEngine.decide(
                    targetUrl,
                    findTab(view)?.url,
                    true,
                    "document",
                    protectionMode(),
                )
                if (adBlockOnFor(targetUrl) &&
                    (targetDecision.blocked || adblock.engine.blocks(
                        targetUrl,
                        findTab(view)?.url.orEmpty(),
                        "document",
                        request?.method ?: "GET",
                    ))
                ) {
                    adblock.onBlocked(
                        targetUrl,
                        findTab(view)?.url.orEmpty(),
                        "document",
                        targetDecision.reason.ifBlank { "navigation filter rule" },
                    )
                    return true
                }
                // popunder lander chains (the /tdt/?c=…&click_id= class) die here
                if (adBlockOnFor(targetUrl) && request?.isForMainFrame == true &&
                    adPlumbingRe.containsMatchIn(targetUrl)
                ) {
                    adblock.onBlocked(targetUrl, findTab(view)?.url.orEmpty(), "document", "ad redirect chain")
                    return true
                }
                return if (scheme == "http" || scheme == "https") {
                    false // load inside the browser
                } else {
                    // odd schemes (intent:, market:, mailto:) → external apps
                    runCatching {
                        appContext.startActivity(
                            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                    true
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?, request: WebResourceRequest?
            ): WebResourceResponse? {
                // This callback runs on a WebView IO THREAD: never touch `view`
                // here — every WebView method (e.g. getUrl) throws off the main
                // thread (that was the v0.12 crash), and never let an exception
                // escape this callback or the app dies.
                return runCatching {
                    val uri = request?.url ?: return@runCatching null
                    val url = uri.toString()

                    // v0.21 Phase B: feed the media sniffer (cheap checks only)
                    val sniffTab = findTab(view)
                    val reqHost = uri.host?.lowercase().orEmpty()
                    val referer = request.requestHeaders.entries
                        .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                        ?.value
                    val pageUrl = sniffTab?.url.orEmpty()
                    val sourcePageUrl = referer ?: pageUrl
                    val gateType = com.dmpro.app.adblock.RequestTypes.of(request, url)
                    MediaCapture.observe(
                        sniffTab?.id ?: -1,
                        url,
                        hint = gateType,
                        trusted = if (gateType == "media") 1 else 0,
                        pageUrl = sourcePageUrl,
                        mimeType = MediaProbe.requestMime(request.requestHeaders),
                        headers = request.requestHeaders,
                    )
                    if (MediaProbe.shouldProbe(
                            url,
                            gateType,
                            request.method ?: "GET",
                            request.requestHeaders["Accept"].orEmpty()
                        )
                    ) {
                        MediaProbe.probeAsync(
                            sniffTab?.id ?: -1,
                            url,
                            sourcePageUrl,
                            gateType,
                            request.requestHeaders,
                        )
                    }

                    val refHost = referer?.let {
                        runCatching { java.net.URI(it).host }.getOrNull()
                    }
                    val sourceUrl = referer ?: pageUrl
                    val sourceHost = refHost ?: runCatching {
                        java.net.URI(sourceUrl).host
                    }.getOrNull()
                    // Google search/reCAPTCHA integrity assets are allowed only
                    // for Google-owned infrastructure, not every Google URL.
                    val googleIntegrity = sourceHost?.contains("google.") == true &&
                        (
                            reqHost.endsWith("gstatic.com") ||
                                reqHost.endsWith("googleapis.com") ||
                                reqHost.endsWith("recaptcha.net") ||
                                reqHost.endsWith("googleusercontent.com")
                            ) &&
                        (
                            url.contains("/sorry") ||
                                url.contains("/recaptcha") ||
                                url.contains("/generate_204") ||
                                gateType == "stylesheet" ||
                                gateType == "font"
                            )
                    if (googleIntegrity) return@runCatching null
                    if (AdBlockEngine.firstPartyPass(url, sourceHost, request.isForMainFrame, gateType)) {
                        return@runCatching null
                    }

                    // cosmetic CSS served via the injected <link> (Orbit trick)
                    if (uri.path == "/orbit_inject_blocker.css") {
                        val css = if (adBlockOnFor(pageUrl) && pageUrl.isNotEmpty()) {
                            adblock.engine.cosmetic(pageUrl)?.css.orEmpty()
                        } else ""
                        return@runCatching WebResourceResponse(
                            "text/css", "utf-8", 200, "OK",
                            mapOf(
                                "Access-Control-Allow-Origin" to "*",
                                "Cache-Control" to "no-store, no-cache"
                            ),
                            css.toByteArray().inputStream()
                        )
                    }

                    val protectionOn = if (request.isForMainFrame) {
                        adBlockOnFor(url)
                    } else {
                        adBlockOnFor(pageUrl.ifBlank { url })
                    }
                    if (!protectionOn) return@runCatching null

                    // layer 1: offline domain and URL policy, including
                    // first-party requests and main-frame advertising landings.
                    val offlineDecision = AdBlockEngine.decide(
                        url,
                        sourceHost,
                        request.isForMainFrame,
                        gateType,
                        protectionMode(),
                    )
                    if (offlineDecision.blocked) {
                        adblock.onBlocked(url, sourceUrl, gateType, offlineDecision.reason)
                        return@runCatching blockedResponse(request, url, null)
                    }

                    // layer 2: hosts fast-path built from the filter lists
                    val host = uri.host
                    if (host != null && adblock.hosts.blocks(host)) {
                        adblock.onBlocked(url, sourceUrl, gateType, "filter host list")
                        return@runCatching blockedResponse(request, url, null)
                    }

                    // layer 3: Brave adblock-rust engine (EasyList/AdGuard rules)
                    val method = request.method ?: "GET"
                    val cache = adblock.decisions
                    val cached = cache.get(url, sourceUrl, gateType, method)
                    val nativeDecision = cached?.let {
                        com.dmpro.app.adblock.BlockDecision(
                            blocked = it,
                            source = "native-cache",
                            reason = if (it) "filter rule" else "no match",
                        )
                    } ?: adblock.engine.decision(url, sourceUrl, gateType, method).also {
                        cache.put(url, sourceUrl, gateType, method, it.blocked)
                    }
                    if (nativeDecision.blocked) {
                        adblock.onBlocked(url, sourceUrl, gateType, nativeDecision.reason)
                        return@runCatching blockedResponse(request, url, gateType)
                    }
                    null
                }.getOrNull()
            }

            /** page-specific hiding CSS + procedural/generic filters (Orbit pattern) */
            private fun injectCosmetic(view: WebView?, url: String) {
                if (!adBlockOnFor(url)) return
                if (!url.startsWith("http")) return
                val tab = findTab(view) ?: return
                val cached = if (url == tab.cosmeticUrl) tab.cosmeticJs else null
                val js = cached ?: buildCosmeticJs(url)?.also {
                    tab.cosmeticUrl = url
                    tab.cosmeticJs = it
                } ?: return
                view?.evaluateJavascript(js, null)
            }

            private fun buildCosmeticJs(url: String): String? {
                val result = adblock.engine.cosmetic(url) ?: return null
                val generic = !result.genericHide
                val hasCss = result.css.isNotEmpty()
                val hasProcedural = result.proceduralJson.length > 2
                if (!hasCss && !hasProcedural && !generic) return null
                val uri = Uri.parse(url)
                val host = uri.host.orEmpty()
                val scheme = uri.scheme ?: "https"
                return buildString {
                    append("(function(){var o=window.__orbit;if(!o)return;")
                    if (hasCss && host.isNotEmpty()) {
                        // inject a <link> and let shouldInterceptRequest answer
                        // with the CSS — native CSS parser, no giant JS strings
                        append("if(!document.getElementById('__orbit_css')){")
                        append("var l=document.createElement('link');l.id='__orbit_css';l.rel='stylesheet';")
                        append("l.href='").append(scheme).append("://").append(host)
                            .append("/orbit_inject_blocker.css';")
                        append("(document.head||document.documentElement).appendChild(l);}")
                    }
                    if (hasProcedural) {
                        append("o.procedural(")
                            .append(org.json.JSONObject.quote(result.proceduralJson))
                            .append(");")
                    }
                    append("o.generic(").append(generic).append(");")
                    if (result.script.isNotBlank()) {
                        append(result.script)
                        append(';')
                    }
                    append("})();")
                }
            }

            /** REFINED Phase 4: a real error page instead of a white void. */
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                if (request?.isForMainFrame != true) return
                val failing = request.url?.toString().orEmpty()
                if (failing.isBlank() || failing.startsWith("data:")) return
                val desc = error?.description?.toString()?.takeIf { it.isNotBlank() }
                    ?: "The page could not be loaded."
                val esc = android.text.Html.escapeHtml(failing)
                val escDesc = android.text.Html.escapeHtml(desc)
                val html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'>" +
                    "<style>body{background:#14181E;color:#D7DDE5;font-family:sans-serif;padding:28px;}" +
                    "h2{color:#F6B83D;}a.btn{display:inline-block;background:#F6B83D;color:#14181E;" +
                    "padding:12px 22px;border-radius:8px;text-decoration:none;font-weight:bold;}" +
                    "p.small{color:#8B96A5;word-break:break-all;}</style></head><body>" +
                    "<h2>Page not loaded</h2><p>" + escDesc + "</p>" +
                    "<p class='small'>" + esc + "</p>" +
                    "<p>Check the connection, then try again.</p>" +
                    "<a class='btn' href='" + esc + "'>Retry</a></body></html>"
                view?.stopLoading()
                view?.loadDataWithBaseURL(null, html, "text/html", "utf-8", failing)
                findTab(view)?.let {
                    it.progress = 100
                    onStateChanged?.invoke()
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                findTab(view)?.let {
                    it.url = url ?: it.url
                    it.progress = 5
                    if (!url.isNullOrBlank()) {
                        if (isAdLander(it, url)) it.adSession = true
                        else {
                            if (it.navigationFromGesture) it.adSession = false
                            if (!it.adSession) recordStableNavigation(it, url)
                        }
                    }
                    it.navigationFromGesture = false
                    it.navigationWasRedirect = false
                    onStateChanged?.invoke()
                }
                // v3.4: trusted first-party players/search get NO timer,
                // fingerprint or control-fighting scripts. FAST_CLOCK scaled
                // every 0.8-30s site timer to 5% (player auto-hide timers
                // fired instantly = flicker on every touch), ANTI_FP spoofed
                // canvas/hardware values that Google/YouTube bot checks
                // detect (= "unusual traffic"), and YT_CLEAN fought
                // YouTube's own control show/hide on each tap.
                val hostNow = runCatching { Uri.parse(url).host }.getOrNull()
                    ?.lowercase().orEmpty()
                val trustedSite = hostNow.contains("google.") ||
                    hostNow.contains("youtube.") || hostNow == "youtu.be" ||
                    hostNow.endsWith("gstatic.com") ||
                    hostNow.contains("vimeo.") || hostNow.contains("dailymotion.") ||
                    hostNow.contains("twitch.") || hostNow.contains("netflix.") ||
                    hostNow.contains("primevideo.") || hostNow.contains("hotstar.") ||
                    hostNow.contains("jiocinema.") || hostNow.contains("mxplayer.")
                val pageProtection = adBlockOnFor(url) &&
                    protectionMode().atLeast(com.dmpro.app.adblock.ProtectionMode.MID)
                // cosmetic runtime FIRST (defines window.__orbit for later calls)
                if (pageProtection && !trustedSite && !cosmeticRuntimeJs.isNullOrEmpty()) {
                    view?.evaluateJavascript(cosmeticRuntimeJs, null)
                }
                // handoff §6 order — load-bearing:
                // fast clock BEFORE the site schedules its countdown timers
                if (pageProtection && !trustedSite) {
                    view?.evaluateJavascript(TurboScripts.FAST_CLOCK_JS, null)
                }
                if (pageProtection && !trustedSite) {
                    view?.evaluateJavascript(TurboScripts.ANTI_FP_JS, null)
                }
                if (pageProtection && !trustedSite) {
                    view?.evaluateJavascript(TurboScripts.SHIELD_JS, null)
                }
                // gate guard AFTER the ad sheet so its later rules win
                if (pageProtection && !trustedSite) {
                    view?.evaluateJavascript(TurboScripts.GATE_GUARD_JS, null)
                }
                if (pageProtection && !trustedSite) injectCosmetic(view, url ?: return)
                // v0.21 Phase B: media probes. Keep candidates across redirects
                // and SPA navigation; only tab close/reset clears them.
                view?.evaluateJavascript(TurboScripts.MEDIA_JS, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                findTab(view)?.let {
                    it.url = url ?: it.url
                    it.progress = 100
                    if (!url.isNullOrBlank()) {
                        if (isAdLander(it, url)) it.adSession = true
                        else if (!it.adSession) recordStableNavigation(it, url)
                    }
                    onStateChanged?.invoke()
                    scheduleSessionSave()
                }
                if (isGoogleSorry(url)) onGoogleBlocked?.invoke(url.orEmpty())
                val finHost = runCatching { Uri.parse(url).host }.getOrNull()
                    ?.lowercase().orEmpty()
                val finTrusted = finHost.contains("google.") ||
                    finHost.contains("youtube.") || finHost == "youtu.be" ||
                    finHost.endsWith("gstatic.com") ||
                    finHost.contains("vimeo.") || finHost.contains("dailymotion.") ||
                    finHost.contains("twitch.") || finHost.contains("netflix.") ||
                    finHost.contains("primevideo.") || finHost.contains("hotstar.") ||
                    finHost.contains("jiocinema.") || finHost.contains("mxplayer.")
                val finProtection = adBlockOnFor(url) &&
                    protectionMode().atLeast(com.dmpro.app.adblock.ProtectionMode.MID)
                // re-inject for SPA DOM replacement (self-guard flags prevent double-run);
                // trusted players/search stay script-free (v3.4, see onPageStarted)
                if (finProtection && !finTrusted) {
                    view?.evaluateJavascript(TurboScripts.ANTI_FP_JS, null)
                }
                if (finProtection && !finTrusted) {
                    view?.evaluateJavascript(TurboScripts.SHIELD_JS, null)
                }
                if (finProtection && !finTrusted) injectCosmetic(view, url ?: return)
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            // v3.5: camera/microphone - per-site ASK/ALLOW/DENY (BrowserPrefs)
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
                val host = runCatching { Uri.parse(request.origin.toString()).host }
                    .getOrNull().orEmpty()
                when (BrowserPrefs.sitePerm(appContext, host, "media")) {
                    "ALLOW" -> runCatching { request.grant(request.resources) }
                    "DENY" -> runCatching { request.deny() }
                    else -> {
                        val cb = onSitePermission
                        if (cb == null) runCatching { request.deny() }
                        else cb(host, "media") { granted ->
                            runCatching {
                                if (granted) request.grant(request.resources)
                                else request.deny()
                            }
                        }
                    }
                }
            }

            // v3.5: location - same per-site policy
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: android.webkit.GeolocationPermissions.Callback?
            ) {
                val host = runCatching { Uri.parse(origin).host }.getOrNull().orEmpty()
                when (BrowserPrefs.sitePerm(appContext, host, "location")) {
                    "ALLOW" -> callback?.invoke(origin, true, false)
                    "DENY" -> callback?.invoke(origin, false, false)
                    else -> {
                        val cb = onSitePermission
                        if (cb == null) callback?.invoke(origin, false, false)
                        else cb(host, "location") { granted ->
                            callback?.invoke(origin, granted, false)
                        }
                    }
                }
            }

            // REFINED v2.5: without this, the fullscreen button on YouTube
            // and every other player simply did nothing.
            override fun onShowCustomView(
                view: android.view.View?,
                callback: CustomViewCallback?
            ) {
                if (view == null) return
                val cb = callback ?: object : CustomViewCallback {
                    override fun onCustomViewHidden() {}
                }
                onFullscreenShow?.invoke(view, cb)
            }

            override fun onHideCustomView() {
                onFullscreenHide?.invoke()
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                findTab(view)?.let {
                    it.progress = newProgress
                    onStateChanged?.invoke()
                }
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                if (icon != null) findTab(view)?.let {
                    it.favicon = icon
                    onStateChanged?.invoke()
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                findTab(view)?.let {
                    if (!title.isNullOrBlank()) it.title = title
                    onStateChanged?.invoke()
                }
            }

            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                // v3.5: Block popups setting - no window is even created.
                // (Ad popups from taps still die in the dummy transport below;
                // this covers sites trying to spawn windows unprompted.)
                if (BrowserPrefs.blockPopups(appContext) && !isUserGesture) {
                    return false
                }
                // v0.20 (Brave parity — from the user's frame-by-frame video):
                // tap-opened popups ARE the download flow ("Download" buttons open
                // the link-hider chain) — they become real tabs and take the screen.
                // Everything else dies invisibly with a named "Closed … | Undo" bar:
                // ad URLs, blank popunders, and no-tap background popups. The dummy
                // transport only reads the first URL — it never becomes a tab.
                val msg = resultMsg ?: return false
                val transport = msg.obj as? WebView.WebViewTransport ?: return false
                val dummy = WebView(view?.context ?: appContext)
                dummy.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                        val u = req?.url?.toString()
                        dummy.post { runCatching { dummy.destroy() } }
                        val opener = findTab(view)?.id
                        when {
                            u == null || !u.startsWith("http") -> {
                                adblock.onBlocked("", findTab(view)?.url.orEmpty(), "popup", "blank popunder")
                                showClosedBar("blank popunder (no page)", null)
                            }
                            adBlockOnFor(u) && looksLikeAd(u) -> {
                                adblock.onBlocked(u, findTab(view)?.url.orEmpty(), "popup", "ad popup")
                                showClosedBar(android.net.Uri.parse(u).host ?: "ad page", u)
                            }
                            isUserGesture -> {
                                newTab(u, fromPopup = true, openerTabId = opener)
                            }
                            !BrowserPrefs.blockPopups(appContext) -> {
                                // user turned popup blocking OFF - let it open
                                newTab(u, fromPopup = true, openerTabId = opener)
                            }
                            else -> {
                                adblock.onBlocked(u, findTab(view)?.url.orEmpty(), "popup", "unprompted popup")
                                showClosedBar("no-tap popup: " + (android.net.Uri.parse(u).host ?: ""), u)
                            }
                        }
                        return true
                    }
                }
                transport.webView = dummy
                msg.sendToTarget()
                return true
            }
        }
        return wv
    }

    fun openExternally() {
        val url = current()?.url ?: return
        if (url == "about:blank") return
        runCatching {
            appContext.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun toggleDesktopMode() {
        val tab = current() ?: return
        val desktop = !tab.webView.settings.userAgentString.orEmpty().contains("Desktop")
        tab.webView.settings.userAgentString = if (desktop) {
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        } else null
        tab.webView.reload()
        Toast.makeText(appContext, if (desktop) "Desktop site" else "Mobile site", Toast.LENGTH_SHORT).show()
    }

    /** REFINED Phase 2: wipe one site's cookies + storage, keep the rest. */
    fun clearSiteData() {
        val tab = current() ?: return
        val host = runCatching { Uri.parse(tab.url).host }.getOrNull()
        if (host.isNullOrBlank()) {
            Toast.makeText(appContext, "No site loaded in this tab", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val cm = CookieManager.getInstance()
            val origin = "https://$host"
            cm.getCookie(origin)?.split(";")?.forEach { part ->
                val name = part.substringBefore("=").trim()
                if (name.isNotEmpty()) {
                    cm.setCookie(origin, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                }
            }
            cm.flush()
            android.webkit.WebStorage.getInstance().deleteOrigin(origin)
            android.webkit.WebStorage.getInstance().deleteOrigin("http://$host")
            tab.webView.evaluateJavascript(
                "try{localStorage.clear();sessionStorage.clear();}catch(e){}", null
            )
        }
        Toast.makeText(appContext, "Site data cleared for $host", Toast.LENGTH_SHORT).show()
    }

    fun clearCookies() {
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            Toast.makeText(appContext, "Cookies + logins cleared", Toast.LENGTH_SHORT).show()
        }
    }
}




