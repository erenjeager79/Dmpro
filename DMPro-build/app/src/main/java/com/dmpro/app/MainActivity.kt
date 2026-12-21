package com.dmpro.app

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ir.amirab.downloader.downloaditem.DownloadStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class MainActivity : ComponentActivity() {

    private lateinit var adapter: DownloadAdapter
    private lateinit var urlInput: EditText
    private lateinit var pathText: TextView
    private lateinit var grantButton: Button

    private lateinit var modeToggle: TextView
    private lateinit var downloadsTitle: TextView
    private lateinit var topBar: LinearLayout
    private var activeDlCount: Int = 0
    private var fullscreenView: View? = null
    private var fullscreenCallback: android.webkit.WebChromeClient.CustomViewCallback? = null
    private var orientationBeforeFs: Int =
        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    // REFINED v2.3: types match activity_main.xml (rail=LinearLayout, tabsBtn=TextView)
    private lateinit var rail: LinearLayout
    private lateinit var tabsBtn: TextView
    private lateinit var tabStrip: LinearLayout
    private lateinit var browserPanel: LinearLayout
    private lateinit var downloadsPanel: LinearLayout
    private lateinit var browserUrl: EditText
    private lateinit var webContainer: FrameLayout
    private lateinit var startPage: ScrollView
    private lateinit var startPageContent: LinearLayout
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView
    private var lastVisitRecorded: String? = null
    private lateinit var btnBack: TextView
    private lateinit var btnForward: TextView
    private lateinit var webProgress: ProgressBar
    private lateinit var stripSpeed: TextView
    private lateinit var stripInfo: TextView
    private lateinit var stripGraph: SpeedGraphView

    // REFINED Phase 3: downloads filter/search + side-panel state
    private var dlFilterKey: String = "ALL"
    private var dlQuery: String = ""
    private var downloadsOpen: Boolean = false
    private val chipViews = HashMap<String, TextView>()
    /** REFINED Phase 4: system voice search (no mic permission held by us). */
    private val voiceLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = result.data
            ?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
        if (!spoken.isNullOrBlank()) {
            showBrowser()
            browserUrl.setText(spoken)
            loadTypedUrl()
        }
    }

    private val speedWindows = HashMap<Long, ArrayDeque<Pair<Long, Long>>>()
    private var lastGlobalSpeed = 0L
    private var lastClipboardUrl: String? = null
    // SpeedPass2 B6: field-owned so onDestroy can cancel the shield ticker.
    private val shieldHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var shieldTick: Runnable? = null
    private var refreshBtnView: TextView? = null
    private var tabStripSignature: String? = null
    private var pendingCrashReport: String? = null // SpeedPass3
    private var isDragging = false

    private fun handleViewIntent(intent: android.content.Intent?) {
        val u = intent?.dataString
        if (intent?.action == android.content.Intent.ACTION_VIEW &&
            u != null && u.startsWith("http")
        ) {
            TabManager.newTab(u)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashCatcher.install(this)
        // SpeedPass3: read any previous crash BEFORE the risky init below,
        // and breadcrumb every stage. A failure in any single subsystem
        // must degrade the app, never crash-loop the launch.
        StartupLog.mark(this, "onCreate start")
        pendingCrashReport = CrashCatcher.peek(this)
        setContentView(R.layout.activity_main)
        runCatching { EngineRepo.init(this) }.onFailure { e ->
            StartupLog.mark(this, "EngineRepo.init FAILED: ${e.javaClass.simpleName}")
            CrashCatcher.report(this, "EngineRepo.init", e)
        }
        StartupLog.mark(this, "engine init done")
        // start the forked Brave-adblock engine (downloads lists + compiles in background)
        runCatching { com.dmpro.app.adblock.AdblockService.get(this).start() }.onFailure { e ->
            StartupLog.mark(this, "AdblockService.start FAILED: ${e.javaClass.simpleName}")
        }
        StartupLog.mark(this, "adblock start done")

        modeToggle = findViewById(R.id.modeToggle)
        downloadsTitle = findViewById(R.id.downloadsTitle)
        topBar = findViewById(R.id.browserTopBar)
        rail = findViewById(R.id.rail)
        tabsBtn = findViewById(R.id.tabsBtn)
        tabsBtn.setOnClickListener { showTabSheet() }
        applyInsets()
        tabStrip = findViewById(R.id.tabStrip)
        browserPanel = findViewById(R.id.browserPanel)
        downloadsPanel = findViewById(R.id.downloadsPanel)

        // v0.23.1: visible shield counter (honest UI — tap to see WHAT was blocked)
        val shieldBadge = findViewById<TextView>(R.id.shieldBadge)
        shieldBadge.setOnClickListener {
            val service = com.dmpro.app.adblock.AdblockService.get(this)
            val lines = service.logLines()
            android.app.AlertDialog.Builder(this)
                .setTitle("Ad blocker — ${service.blockedTotal} blocked")
                .setMessage(
                    if (lines.isEmpty()) "Nothing blocked yet."
                    else lines.joinToString("\n")
                )
                .setPositiveButton("OK", null)
                .show()
        }
        // SpeedPass2 B6: was a local fun + local Handler that could never
        // be cancelled and retained the Activity after onDestroy.
        val tick = object : Runnable {
            override fun run() {
                val t = "Blocked ${com.dmpro.app.adblock.AdblockService.get(this@MainActivity).blockedTotal}"
                if (shieldBadge.text.toString() != t) shieldBadge.text = t
                if (!isFinishing && !isDestroyed) shieldHandler.postDelayed(this, 2500)
            }
        }
        shieldTick = tick
        tick.run()
        browserUrl = findViewById(R.id.browserUrl)
        webContainer = findViewById(R.id.webContainer)
        startPage = findViewById(R.id.startPage)
        startPageContent = findViewById(R.id.startPageContent)
        findBar = findViewById(R.id.findBar)
        findInput = findViewById(R.id.findInput)
        findCount = findViewById(R.id.findCount)
        findSetup()
        topBarSetup()
        btnBack = findViewById(R.id.btnBack)
        btnForward = findViewById(R.id.btnForward)
        webProgress = findViewById(R.id.webProgress)
        stripSpeed = findViewById(R.id.stripSpeed)
        stripInfo = findViewById(R.id.stripInfo)
        stripGraph = findViewById(R.id.stripGraph)
        urlInput = findViewById(R.id.urlInput)
        pathText = findViewById(R.id.pathText)
        grantButton = findViewById(R.id.grantButton)

        // ---- browser (Phase A) ----
        runCatching { TabManager.init(this, findViewById(R.id.webContainer)) }.onFailure { e ->
            // SpeedPass3: a broken WebView provider / restore failure must
            // not kill the launch — downloads UI still opens.
            StartupLog.mark(this, "TabManager.init FAILED: ${e.javaClass.simpleName}")
            CrashCatcher.report(this, "TabManager.init", e)
        }
        StartupLog.mark(this, "tabs init done")
        TabManager.onStateChanged = { runOnUiThread { refreshBrowserChrome(); refreshTabStrip(); refreshMediaBar() } }
        TabManager.onGoogleBlocked = { sorryUrl -> runOnUiThread { showGoogleBlockedDialog(sorryUrl) } }
        // v3.5: ASK-policy site permissions (camera/mic/location)
        TabManager.onSitePermission = { host, kind, decide ->
            runOnUiThread {
                val what = if (kind == "media") "Camera / microphone" else "Location"
                AlertDialog.Builder(this)
                    .setTitle(what)
                    .setMessage("$host wants to use: $what")
                    .setPositiveButton("Allow") { _, _ -> decide(true) }
                    .setNegativeButton("Block") { _, _ -> decide(false) }
                    .setOnCancelListener { decide(false) }
                    .show()
            }
        }
        runCatching {
            if (TabManager.current() == null) TabManager.newTab()
        }.onFailure { e ->
            StartupLog.mark(this, "first tab FAILED: ${e.javaClass.simpleName}")
            CrashCatcher.report(this, "TabManager.newTab", e)
        }
        runCatching {
            val limit = BrowserPrefs.speedLimit(this)
            if (limit > 0) EngineRepo.manager.limitGlobalSpeed(limit)
        }
        runCatching { handleViewIntent(intent) }

        modeToggle.setOnClickListener {
            if (downloadsOpen) showBrowser() else showDownloads()
        }
        findViewById<TextView>(R.id.newTabBtn).setOnClickListener { TabManager.newTab() }

        browserUrl.setOnEditorActionListener { _, _, _ ->
            loadTypedUrl()
            true
        }
        findViewById<TextView>(R.id.btnRefresh).setOnClickListener {
            // v3.5: this button is Stop while a page is loading, Refresh after
            val tab = TabManager.current()
            if (tab != null && tab.progress in 1..99) tab.webView.stopLoading()
            else tab?.webView?.reload()
        }
        findViewById<TextView>(R.id.btnMenu).setOnClickListener { showBrowserMenu() }
        // undo/redo of page history = smart back / forward
        btnBack.setOnClickListener {
            if (TabManager.goBackSmart()) {
                refreshBrowserChrome()
                refreshTabStrip()
            } else {
                Toast.makeText(this, "No earlier page in this tab", Toast.LENGTH_SHORT).show()
            }
        }
        btnForward.setOnClickListener {
            val wv = TabManager.current()?.webView
            if (wv != null && wv.canGoForward()) {
                wv.goForward()
                refreshBrowserChrome()
            } else {
                Toast.makeText(this, "No later page in this tab", Toast.LENGTH_SHORT).show()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullscreenView != null) {
                    exitFullscreen()
                    return
                }
                if (browserPanel.visibility == View.VISIBLE && findBar.visibility == View.VISIBLE) {
                    hideFindBar()
                    return
                }
                // REFINED v2.6: smart back (skips ad hops, popup tabs return
                // to the page before the ad). Back NEVER dumps the user into
                // Downloads any more - the toggle is for switching, Back is
                // for going back. With nowhere to go, Back exits the app.
                if (browserPanel.visibility == View.VISIBLE && TabManager.goBackSmart()) {
                    refreshBrowserChrome()
                    refreshTabStrip()
                } else {
                    finish()
                }
            }
        })

        // ---- downloads (existing) ----
        adapter = DownloadAdapter(
            onToggle = { id ->
                if (id >= 0) lifecycleScope.launch { EngineRepo.togglePause(id) }
            },
            onRemove = { id ->
                speedWindows.remove(id)
                if (id < 0) {
                    StreamJobRegistry.remove(id)
                    lifecycleScope.launch { render() }
                } else lifecycleScope.launch {
                    val item = EngineRepo.snapshot().firstOrNull { it.id == id }
                    if (item == null) {
                        EngineRepo.remove(id)
                        render()
                    } else {
                        showRemoveChoice(item.id, item.name, item.status == DownloadStatus.Completed)
                    }
                }
            },
            onLongPress = { row -> showRowMenu(row) },
            onPlay = { id ->
                lifecycleScope.launch {
                    EngineRepo.play(id)?.let { err ->
                        Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
        val list: RecyclerView = findViewById(R.id.downloadList)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        // item 13: drag queued rows to set priority
        val dragHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                val pos = viewHolder.bindingAdapterPosition
                val queued = pos in 0 until adapter.itemCount &&
                    adapter.snapshotRows().getOrNull(pos)?.status == DownloadStatus.Added
                return if (queued) makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
                else makeMovementFlags(0, 0)
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) isDragging = true
            }

            override fun onMove(
                rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder
            ): Boolean {
                adapter.moveRow(vh.bindingAdapterPosition, target.bindingAdapterPosition)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                isDragging = false
                if (dlFilterKey == "ALL" && dlQuery.isEmpty()) {
                    val ordered = adapter.snapshotRows()
                        .filter { it.status == DownloadStatus.Added }
                        .map { it.id }
                    DownloadQueue.reorder(ordered)
                }
                lifecycleScope.launch { render() }
            }
        })
        dragHelper.attachToRecyclerView(list)
        adapter.onStartDrag = { vh -> dragHelper.startDrag(vh) }

        downloadsToolsSetup()
        downloadButtonSetup()
        MediaCapture.init(this)
        mediaCaptureSetup()
        grantSetup()
        setupParallelSpinner()

        EngineRepo.askBatteryOptimization(this)
        handleIncomingIntent(intent)
        requestNotificationPermissionIfNeeded()
        showBrowser()
        applyAdaptiveLayout()
        startPolling()

        // surface the REAL error from any previous crash (honest UI)
        pendingCrashReport?.let { report ->
            CrashCatcher.clear(this)
            AlertDialog.Builder(this)
                .setTitle("Last session crashed — real error")
                .setMessage((report.take(1200) + "\n--- startup log ---\n" + StartupLog.tail(this)).take(2500))
                .setPositiveButton("OK", null)
                .show()
        }
    }

    // ================= navigation =================

    private fun showBrowser() {
        downloadsOpen = false
        applyPanelMode()
        TabManager.attachActive()
        refreshBrowserChrome()
        refreshTabStrip()
        refreshTopBar()
        applyAdaptiveLayout()
    }

    /** REFINED v2.5/Phase 3: ONE toggle; label names where it takes you. */
    private fun styleNav() {
        val dlVisible = downloadsPanel.visibility == View.VISIBLE
        val brVisible = browserPanel.visibility == View.VISIBLE
        modeToggle.text = when {
            dlVisible && brVisible -> "Downloads (side)"
            dlVisible -> "Browser"
            activeDlCount > 0 -> "Downloads $activeDlCount"
            else -> "Downloads"
        }
    }

    private fun showDownloads() {
        downloadsOpen = true
        applyPanelMode()
        refreshTopBar()
        refreshMediaBar()
        applyAdaptiveLayout()
        lifecycleScope.launch { render() } // SpeedPass2 B3: refresh now that panel is visible
    }

    /** Expanded landscape (Pad 6): downloads open BESIDE the browser. */
    private fun sideBySide(): Boolean {
        val cfg = resources.configuration
        return cfg.screenWidthDp >= 840 && cfg.screenWidthDp > cfg.screenHeightDp
    }

    private fun applyPanelMode() {
        if (!::browserPanel.isInitialized || !::downloadsPanel.isInitialized) return
        val lp = downloadsPanel.layoutParams as LinearLayout.LayoutParams
        when {
            !downloadsOpen -> {
                browserPanel.visibility = View.VISIBLE
                downloadsPanel.visibility = View.GONE
            }
            sideBySide() -> {
                browserPanel.visibility = View.VISIBLE
                downloadsPanel.visibility = View.VISIBLE
                lp.width = dp(430)
                lp.weight = 0f
                downloadsPanel.layoutParams = lp
                TabManager.attachActive() // browser stays alive beside the panel
            }
            else -> {
                TabManager.detachActive() // keep-alive: state survives
                browserPanel.visibility = View.GONE
                downloadsPanel.visibility = View.VISIBLE
                lp.width = 0
                lp.weight = 1f
                downloadsPanel.layoutParams = lp
            }
        }
        if (::modeToggle.isInitialized) styleNav()
    }

    /**
     * REFINED v2.5: single-bar policy. Everything lives in the top bar;
     * while the address field is being edited it takes the whole bar
     * (Chrome pattern), and on narrow screens the Blocked pill steps
     * aside (its count still lives in the menu).
     */
    private fun refreshTopBar() {
        if (!::modeToggle.isInitialized || !::browserUrl.isInitialized) return
        if (fullscreenView != null) return
        val inBrowser = browserPanel.visibility == View.VISIBLE
        val editing = inBrowser && browserUrl.hasFocus()
        val wide = resources.configuration.screenWidthDp >= 600
        fun vis(v: View, show: Boolean) {
            // v3.4: only touch visibility on a real change - setting it on
            // every progress/title event forced a top-bar relayout pass
            // dozens of times per page (seen as chrome flicker).
            val target = if (show) View.VISIBLE else View.GONE
            if (v.visibility != target) v.visibility = target
        }
        vis(btnBack, inBrowser && !editing)
        vis(btnForward, inBrowser && !editing)
        vis(browserUrl, inBrowser)
        vis(findViewById(R.id.btnRefresh), inBrowser && !editing)
        vis(findViewById(R.id.shieldBadge), inBrowser && !editing && wide)
        vis(tabsBtn, inBrowser && !editing && !wide)
        vis(modeToggle, !editing)
        vis(findViewById(R.id.btnMenu), inBrowser && !editing)
        vis(downloadsTitle, !inBrowser)
        // clear keeps its slot (INVISIBLE, never GONE) so the address field
        // width never jumps while typing / during SPA url updates
        val clearBtn = findViewById<View>(R.id.urlClear)
        val clearTarget =
            if (inBrowser && browserUrl.text.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        if (clearBtn.visibility != clearTarget) clearBtn.visibility = clearTarget
    }

    private fun topBarSetup() {
        val clear = findViewById<TextView>(R.id.urlClear)
        clear.setOnClickListener {
            browserUrl.text.clear()
            browserUrl.requestFocus()
        }
        browserUrl.setOnFocusChangeListener { _, hasFocus ->
            refreshTopBar()
            if (hasFocus) browserUrl.post { refreshTopBar() }
            if (hasFocus && BrowserPrefs.domainOnlyUrl(this)) {
                // domain-only display: tapping the bar reveals the full URL
                val full = TabManager.current()?.url.orEmpty()
                if (full.startsWith("http") && browserUrl.text.toString() != full) {
                    browserUrl.setText(full)
                    browserUrl.setSelection(full.length)
                }
            }
            if (!hasFocus) hideSuggestions()
        }
        browserUrl.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                // v3.4: typing must only toggle the clear button, not rebuild
                // the whole bar (that relayout was the address-bar flicker)
                val clearBtn = findViewById<View>(R.id.urlClear)
                val t = if (!e.isNullOrEmpty()) View.VISIBLE else View.INVISIBLE
                if (clearBtn.visibility != t) clearBtn.visibility = t
                scheduleSuggestions(e?.toString().orEmpty())
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        // HTML5 fullscreen (YouTube & co): TabManager hands us the view,
        // we take over the whole screen until the site exits fullscreen.
        TabManager.onFullscreenShow = { v, cb -> enterFullscreen(v, cb) }
        TabManager.onFullscreenHide = { exitFullscreen() }
    }

    /** v3.4: real fullscreen - the site's view is attached to the decor
     *  (window) layer with true match-parent bounds + immersive flags, so
     *  it fills portrait AND landscape on phone and tablet; all DMPro
     *  chrome (top bar, status strip, rail) is removed, not just hidden
     *  behind it, and rotation only re-lays-out the video view. */
    private fun enterFullscreen(v: View, cb: android.webkit.WebChromeClient.CustomViewCallback) {
        if (fullscreenView != null) exitFullscreen()
        fullscreenView = v
        fullscreenCallback = cb
        orientationBeforeFs = requestedOrientation
        v.setBackgroundColor(android.graphics.Color.BLACK)
        v.keepScreenOn = true
        (v.parent as? android.view.ViewGroup)?.removeView(v)
        (window.decorView as android.widget.FrameLayout).addView(
            v,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        topBar.visibility = View.GONE
        findViewById<View>(R.id.statusStrip).visibility = View.GONE
        rail.visibility = View.GONE
        val controller = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        requestedOrientation =
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        v.post { v.requestLayout(); v.invalidate() }
    }

    private fun exitFullscreen() {
        val v = fullscreenView ?: return
        fullscreenView = null
        (v.parent as? android.view.ViewGroup)?.removeView(v)
            ?: (window.decorView as android.view.ViewGroup).removeView(v)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        fullscreenCallback?.onCustomViewHidden()
        fullscreenCallback = null
        val controller = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
        controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        requestedOrientation = orientationBeforeFs
        topBar.visibility = View.VISIBLE
        findViewById<View>(R.id.statusStrip).visibility = View.VISIBLE
        applyAdaptiveLayout()
        refreshTopBar()
        refreshMediaBar()
    }

    private fun refreshBrowserChrome() {
        val tab = TabManager.current() ?: return
        // v3.7: Stop/Refresh icon follows load state
        val refreshBtn = refreshBtnView ?: findViewById<TextView>(R.id.btnRefresh).also { refreshBtnView = it } // SpeedPass2 B6
        val wantIcon = if (tab.progress in 1..99) R.drawable.ic_close else R.drawable.ic_refresh
        if (refreshBtn.tag != wantIcon) {
            refreshBtn.setCompoundDrawablesWithIntrinsicBounds(wantIcon, 0, 0, 0)
            refreshBtn.tag = wantIcon
        }
        if (!browserUrl.hasFocus()) {
            // v3.5: domain-only display option (full URL returns on focus)
            val shown = if (BrowserPrefs.domainOnlyUrl(this) && tab.url.startsWith("http")) {
                runCatching { android.net.Uri.parse(tab.url).host }.getOrNull() ?: tab.url
            } else tab.url
            if (browserUrl.text.toString() != shown) browserUrl.setText(shown)
        }
        if (tab.progress == 100 && tab.url.startsWith("http") && tab.url != lastVisitRecorded) {
            lastVisitRecorded = tab.url
            BrowserPrefs.recordVisit(this, tab.url, tab.title)
        }
        refreshStartPageVisibility()
        webProgress.progress = tab.progress
        webProgress.visibility = if (tab.progress in 1..99) View.VISIBLE else View.INVISIBLE
        // v0.18: nav buttons update only when navigation SETTLES (progress 100,
        // or a switched-to tab already settled) — mid-load history flapping was
        // making the forward ("redo") button flicker = "irregular"
        if (tab.progress == 100) {
            btnBack.alpha = if (tab.webView.canGoBack()) 1f else 0.35f
            btnForward.alpha = if (tab.webView.canGoForward()) 1f else 0.35f
        }
    }

    private fun refreshTabStrip() {
        if (::tabsBtn.isInitialized) tabsBtn.text = "Tabs " + TabManager.all().size
        // SpeedPass2 B2: onStateChanged also fires on mere progress —
        // rebuilding every chip + re-scaling favicons each tick flickered.
        val sig = TabManager.all().joinToString("|") {
            "${it.id}:${it.title}:${it.id == TabManager.activeId}:${it.favicon != null}"
        }
        if (sig == tabStripSignature && tabStrip.childCount > 0) return
        tabStripSignature = sig
        tabStrip.removeAllViews()
        TabManager.all().forEach { tab ->
            val chip = TextView(this)
            val active = tab.id == TabManager.activeId
            chip.text = tab.title.take(14)
            chip.textSize = 13f
            tab.favicon?.let { icon ->
                val scaled = android.graphics.Bitmap.createScaledBitmap(icon, dp(18), dp(18), true)
                val dr = android.graphics.drawable.BitmapDrawable(resources, scaled)
                chip.setCompoundDrawablesWithIntrinsicBounds(dr, null, null, null)
                chip.compoundDrawablePadding = dp(6)
            }
            chip.setPadding(12, 16, 12, 16)
            chip.setBackgroundResource(if (active) R.drawable.chip_active_bg else R.drawable.chip_bg)
            chip.setTextColor(
                ContextCompat.getColor(this, if (active) R.color.amber else R.color.textDim)
            )
            chip.setOnClickListener { TabManager.switchTab(tab.id); refreshTabStrip() }
            chip.setOnLongClickListener {
                // v0.16: closing needs a deliberate tap — accidental long-press
                // used to silently eat tabs while switching
                AlertDialog.Builder(this)
                    .setTitle("Close tab?")
                    .setMessage(tab.title.take(60))
                    .setPositiveButton("Close") { _, _ ->
                        TabManager.closeTab(tab.id)
                        refreshTabStrip()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                true
            }
            tabStrip.addView(chip)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * REFINED v2.3: the app bar sits slightly BELOW the system notification /
     * status bar (status-bar inset + 6dp) on every device (iQOO Z9, Pad 6),
     * and the status strip clears the gesture-nav bar. No content under bars.
     */
    private fun applyInsets() {
        val modeRow = findViewById<View>(R.id.browserTopBar)
        val strip = findViewById<View>(R.id.statusStrip)
        ViewCompat.setOnApplyWindowInsetsListener(modeRow) { v, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            v.setPadding(v.paddingLeft, top + dp(6), v.paddingRight, v.paddingBottom)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(strip) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bottom)
            insets
        }
    }

    /**
     * REFINED v2.3: ONE adaptive policy from WINDOW size classes
     * (compact <600dp, medium 600-839dp, expanded >=840dp; compact-height
     * <480dp = phone landscape). Rail only on wide windows; phones get the
     * Tabs button + sheet. Rotation/fold/resize re-runs this, no recreation
     * (configChanges in the manifest), no tab reload.
     */
    private fun applyAdaptiveLayout() {
        if (!::rail.isInitialized || !::tabsBtn.isInitialized || !::btnBack.isInitialized) return
        val cfg = resources.configuration
        val w = cfg.screenWidthDp
        val h = cfg.screenHeightDp
        rail.visibility = if (w >= 600) View.VISIBLE else View.GONE
        refreshTopBar()
        val compactHeight = h < 480
        val barH = dp(if (compactHeight) 44 else 48) // SpeedPass2 B4: 48dp touch target (was 40/46)
        listOf(btnBack, btnForward).forEach {
            it.layoutParams = it.layoutParams.apply { height = barH }
        }
        runCatching {
            listOf(R.id.btnRefresh, R.id.btnMenu, R.id.shieldBadge, R.id.tabsBtn, R.id.browserUrl)
                .forEach { id ->
                    val v = findViewById<View>(id)
                    v.layoutParams = v.layoutParams.apply { height = barH }
                }
        }
        runCatching {
            val strip = findViewById<View>(R.id.statusStrip)
            strip.layoutParams = strip.layoutParams.apply {
                height = dp(if (compactHeight) 44 else 48) // SpeedPass2 B4
            }
        }
        val panelPad = dp(when { w >= 840 -> 24; w >= 600 -> 16; else -> 10 })
        downloadsPanel.setPadding(panelPad, dp(10), panelPad, dp(10))
        applyPanelMode()
        refreshTopBar()
    }

    override fun onDestroy() {
        shieldTick?.let { shieldHandler.removeCallbacks(it) }
        suggestHandler.removeCallbacksAndMessages(null)
        TabManager.saveSession()
        // v3.5: Clear on exit (only on a real finish, not rotation)
        if (isFinishing && BrowserPrefs.clearOnExit(this)) {
            TabManager.clearSession()
            runCatching {
                android.webkit.CookieManager.getInstance().removeAllCookies(null)
                android.webkit.CookieManager.getInstance().flush()
                android.webkit.WebStorage.getInstance().deleteAllData()
                TabManager.all().forEach { it.webView.clearCache(true) }
                BrowserPrefs.clearVisits(this)
            }
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // v3.4: rotating inside fullscreen must only re-fit the video view -
        // running the normal adaptive layout here brought DMPro chrome back
        // over/under the video and was the portrait/landscape FS bug
        if (fullscreenView != null) {
            val v = fullscreenView!!
            v.layoutParams = android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
            val controller =
                androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.post { v.requestLayout(); v.invalidate() }
            return
        }
        applyAdaptiveLayout()
        refreshTabStrip()
        refreshBrowserChrome()
    }

    private var lastBlockPromptAt = 0L

    /**
     * v3.4: Google refused this network ("unusual traffic" /sorry page).
     * This is Google blocking the shared/mobile IP, not a broken tab - and
     * the old modal dialog made it FEEL broken (it covered the page and
     * keyboard). Now: no popup at all. The /sorry page itself loads fully
     * (all Google hosts are exempt from blocking/scripts, v3.4) so the
     * puzzle can be solved in place; we only show one quiet toast, at most
     * once per 5 minutes. Switching engine stays a manual menu choice.
     */
    private fun showGoogleBlockedDialog(sorryUrl: String) {
        val now = System.currentTimeMillis()
        if (now - lastBlockPromptAt < 300_000) return
        lastBlockPromptAt = now
        Toast.makeText(
            this,
            "Google is rate-limiting this network IP - solve the puzzle on this page, " +
                "or change search engine in the menu. The tab is fine.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun loadTypedUrl() {
        val raw = browserUrl.text.toString().trim()
        if (raw.isEmpty()) return
        hideSuggestions()
        val url = when {
            raw.startsWith("http") -> raw
            raw.contains(".") && !raw.contains(" ") -> "https://$raw"
            else -> BrowserPrefs.searchUrl(this, raw)
        }
        val tab = TabManager.current()
        if (tab != null) {
            TabManager.markUserNavigation()
            tab.webView.loadUrl(url)
        } else {
            TabManager.newTab(url)
        }
    }

    // ================= v3.5: search suggestions =================
    private val suggestHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var suggestSeq = 0

    private fun hideSuggestions() {
        if (::browserPanel.isInitialized) {
            findViewById<View>(R.id.suggestBar)?.visibility = View.GONE
        }
    }

    private fun scheduleSuggestions(text: String) {
        suggestHandler.removeCallbacksAndMessages(null)
        val q = text.trim()
        if (!BrowserPrefs.suggestionsOn(this) || !browserUrl.hasFocus() ||
            q.length < 2 || q.startsWith("http") || (q.contains(".") && !q.contains(" "))
        ) {
            hideSuggestions()
            return
        }
        val seq = ++suggestSeq
        suggestHandler.postDelayed({ fetchSuggestions(q, seq) }, 220)
    }

    private fun fetchSuggestions(q: String, seq: Int) {
        Thread {
            val items = runCatching {
                val engine = BrowserPrefs.searchEngine(this)
                val url = if (engine == "DuckDuckGo") {
                    "https://duckduckgo.com/ac/?type=list&q=" + Uri.encode(q)
                } else {
                    "https://suggestqueries.google.com/complete/search?client=firefox&q=" +
                        Uri.encode(q)
                }
                val conn = (java.net.URL(url).openConnection()
                    as java.net.HttpURLConnection).apply {
                    connectTimeout = 2500
                    readTimeout = 2500
                    setRequestProperty("User-Agent", "DMPro")
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val arr = org.json.JSONArray(body)
                val list = arr.optJSONArray(1) ?: org.json.JSONArray()
                (0 until minOf(list.length(), 6)).map { list.optString(it) }
                    .filter { it.isNotBlank() }
            }.getOrDefault(emptyList())
            runOnUiThread {
                if (seq != suggestSeq || items.isEmpty()) return@runOnUiThread
                val bar = findViewById<LinearLayout>(R.id.suggestBar)
                bar.removeAllViews()
                items.forEach { s ->
                    val row = TextView(this)
                    row.text = "⌕  $s"
                    row.textSize = 14f
                    row.setTextColor(ContextCompat.getColor(this, R.color.text))
                    row.setPadding(dp(14), dp(11), dp(14), dp(11))
                    row.setOnClickListener {
                        browserUrl.setText(s)
                        loadTypedUrl()
                    }
                    bar.addView(row)
                }
                bar.visibility = View.VISIBLE
            }
        }.start()
    }

    private fun showBrowserMenu() {
        // REFINED Phase 4: grouped menu. Header rows re-open.
        val blocked = com.dmpro.app.adblock.AdblockService.get(this).blockedTotal
        val tab = TabManager.current()
        val desktopOn = tab?.let { TabManager.isDesktop(it) } == true
        val host = runCatching { android.net.Uri.parse(tab?.url.orEmpty()).host }.getOrNull()
        val siteAdOn = TabManager.adBlockOnFor(tab?.url)
        val protectionLabel = TabManager.protectionMode().label
        val items = arrayOf(
            "-- Tabs --", // 0 header
            "New tab", // 1
            "Recently closed...", // 2
            "Close tab", // 3
            "-- This page --", // 4 header
            "Find in page...", // 5
            if (desktopOn) "Desktop site: ON for this tab" else "Desktop site: OFF for this tab", // 6
            "Site settings...", // 7
            "Media on this page...", // 8
            "Open in external browser", // 9
            "Share page...", // 10
            "Copy link", // 11
            "Paste and go", // 12
            "-- Ad blocking --", // 13 header
            if (!TabManager.adBlockEnabled) "Ad block: OFF (all sites) — tap to change"
            else if (!siteAdOn && host != null) "Ad block: OFF for $host"
            else "Ad block: $protectionLabel ($blocked blocked)", // 14
            "Filter lists...", // 15
            "Update filter lists now", // 16
            "Clear cookies & logins", // 17
            "-- App --", // 18 header
            "Voice search...", // 19
            "Settings...", // 20
            "Cancel", // 21
        )
        AlertDialog.Builder(this)
            .setTitle(TabManager.current()?.title ?: "Browser")
            .setItems(items) { _, which ->
                when (which) {
                    0, 4, 13, 18 -> showBrowserMenu()
                    1 -> TabManager.newTab()
                    2 -> showRecentlyClosed()
                    3 -> TabManager.activeId?.let { TabManager.closeTab(it); refreshTabStrip() }
                    5 -> showFindBar()
                    6 -> TabManager.toggleDesktopMode()
                    7 -> showSiteSheet()
                    8 -> {
                        if (MediaCapture.forTab(TabManager.activeId ?: -1).isEmpty()) {
                            Toast.makeText(this, "No media captured yet on this page", Toast.LENGTH_SHORT).show()
                        } else showMediaDialog()
                    }
                    9 -> TabManager.openExternally()
                    10 -> {
                        val u = TabManager.current()?.url.orEmpty()
                        if (u.startsWith("http")) {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, u)
                            }
                            startActivity(Intent.createChooser(send, "Share page"))
                        } else Toast.makeText(this, "No page to share", Toast.LENGTH_SHORT).show()
                    }
                    11 -> {
                        val u = TabManager.current()?.url.orEmpty()
                        if (u.startsWith("http")) {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("DMPro link", u))
                            Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
                        } else Toast.makeText(this, "No link to copy", Toast.LENGTH_SHORT).show()
                    }
                    12 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
                        if (clip.isNullOrBlank()) {
                            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                        } else {
                            showBrowser()
                            browserUrl.setText(clip)
                            loadTypedUrl()
                        }
                    }
                    14 -> {
                        showProtectionDialog()
                    }
                    15 -> showFilterListsDialog()
                    16 -> {
                        Toast.makeText(this, "Updating filter lists...", Toast.LENGTH_SHORT).show()
                        com.dmpro.app.adblock.AdblockService.get(this).refresh { ok ->
                            Toast.makeText(
                                this,
                                if (ok) "Filter lists updated" else "Update failed - keeping current lists",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    17 -> TabManager.clearCookies()
                    19 -> startVoiceSearch()
                    20 -> showSettings()
                }
            }
            .show()
    }

    private fun showProtectionDialog() {
        val modes = com.dmpro.app.adblock.ProtectionMode.values()
        val labels = arrayOf("Off", *modes.map { it.label }.toTypedArray())
        val selected = if (TabManager.adBlockEnabled) {
            1 + modes.indexOf(TabManager.protectionMode())
        } else {
            0
        }
        AlertDialog.Builder(this)
            .setTitle("Ad protection")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                if (which == 0) {
                    TabManager.applyAdBlockEnabled(false)
                    Toast.makeText(this, "Ad blocking OFF for all sites", Toast.LENGTH_SHORT).show()
                } else {
                    val mode = modes[which - 1]
                    TabManager.applyAdBlockEnabled(true)
                    TabManager.setProtectionMode(mode)
                    Toast.makeText(this, "Ad protection: ${mode.label}", Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
                TabManager.current()?.webView?.reload()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** REFINED v2.4: phone tab sheet with favicons and per-tab close. */
    private fun showTabSheet() {
        val tabs = TabManager.all()
        if (tabs.isEmpty()) {
            Toast.makeText(this, "No tabs open", Toast.LENGTH_SHORT).show()
            return
        }
        val list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        list.setPadding(dp(8), dp(4), dp(8), dp(4))
        lateinit var dialog: AlertDialog
        tabs.forEach { tab ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            row.setPadding(dp(10), dp(10), dp(6), dp(10))
            row.setBackgroundResource(
                if (tab.id == TabManager.activeId) R.drawable.chip_active_bg else R.drawable.row_bg
            )
            val iv = ImageView(this)
            iv.layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            tab.favicon?.let { iv.setImageBitmap(it) }
            row.addView(iv)
            val label = TextView(this)
            label.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            label.text = (if (tab.id == TabManager.activeId) "● " else "") +
                tab.title.ifBlank { tab.url }.take(48).ifBlank { "New tab" }
            label.textSize = 14f
            label.setTextColor(ContextCompat.getColor(this, R.color.text))
            label.setPadding(dp(10), 0, dp(6), 0)
            row.addView(label)
            val close = TextView(this)
            close.text = "Close"
            close.textSize = 13f
            close.setTextColor(ContextCompat.getColor(this, R.color.amber))
            close.setPadding(dp(8), dp(6), dp(8), dp(6))
            close.setOnClickListener {
                TabManager.closeTab(tab.id)
                dialog.dismiss()
                refreshTabStrip()
                if (TabManager.all().isNotEmpty()) showTabSheet()
            }
            row.addView(close)
            row.setOnClickListener {
                TabManager.switchTab(tab.id)
                showBrowser()
                dialog.dismiss()
            }
            list.addView(row)
        }
        val scroll = ScrollView(this)
        scroll.addView(list)
        dialog = AlertDialog.Builder(this)
            .setTitle("Tabs (" + tabs.size + ")")
            .setView(scroll)
            .setNeutralButton("+ New tab") { _, _ ->
                TabManager.newTab()
                showBrowser()
                refreshTabStrip()
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    // ================= Phase 2: find in page =================

    private fun findSetup() {
        findViewById<TextView>(R.id.findPrev).setOnClickListener {
            TabManager.current()?.webView?.findNext(false)
        }
        findViewById<TextView>(R.id.findNext).setOnClickListener {
            TabManager.current()?.webView?.findNext(true)
        }
        findViewById<TextView>(R.id.findClose).setOnClickListener { hideFindBar() }
        findInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                val q = e?.toString().orEmpty()
                val wv = TabManager.current()?.webView ?: return
                if (q.isEmpty()) {
                    wv.clearMatches()
                    findCount.text = "0 / 0"
                } else wv.findAllAsync(q)
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        findInput.setOnEditorActionListener { _, _, _ ->
            TabManager.current()?.webView?.findNext(true)
            true
        }
    }

    private fun showFindBar() {
        val wv = TabManager.current()?.webView
        if (wv == null) {
            Toast.makeText(this, "No page open", Toast.LENGTH_SHORT).show()
            return
        }
        wv.setFindListener { active, total, _ ->
            runOnUiThread {
                findCount.text = if (total == 0) "0 / 0" else "${active + 1} / $total"
            }
        }
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
        val q = findInput.text.toString()
        if (q.isNotEmpty()) wv.findAllAsync(q)
    }

    private fun hideFindBar() {
        TabManager.current()?.webView?.clearMatches()
        findBar.visibility = View.GONE
        findCount.text = "0 / 0"
    }

    // ================= Phase 2: start page =================

    private fun refreshStartPageVisibility() {
        if (!::startPage.isInitialized) return
        val tab = TabManager.current()
        val blank = tab == null || tab.url == "about:blank" || tab.url.isBlank()
        val show = blank && browserPanel.visibility == View.VISIBLE
        if (show && startPage.visibility != View.VISIBLE) {
            startPage.visibility = View.VISIBLE
            webContainer.visibility = View.GONE
            buildStartPage()
        } else if (!show && startPage.visibility == View.VISIBLE) {
            startPage.visibility = View.GONE
            webContainer.visibility = View.VISIBLE
        }
        if (show) refreshMediaBar()
    }

    private fun startRowLabel(text: String, amber: Boolean = false): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 12f
        tv.setTextColor(ContextCompat.getColor(this, if (amber) R.color.amber else R.color.textDim))
        tv.setPadding(0, dp(14), 0, dp(6))
        return tv
    }

    private fun buildStartPage() {
        startPageContent.removeAllViews()
        val title = TextView(this)
        title.text = "DMPro Browser"
        title.textSize = 24f
        title.setTextColor(ContextCompat.getColor(this, R.color.amber))
        title.setPadding(0, dp(8), 0, dp(2))
        startPageContent.addView(title)
        val sub = TextView(this)
        sub.text = "Browse, download, and stream from one clean place."
        sub.textSize = 13f
        sub.setTextColor(ContextCompat.getColor(this, R.color.textDim))
        sub.setPadding(0, 0, 0, dp(12))
        startPageContent.addView(sub)

        val search = TextView(this)
        search.text = "Search the web"
        search.textSize = 16f
        search.setTextColor(ContextCompat.getColor(this, R.color.bg))
        search.gravity = android.view.Gravity.CENTER
        search.setBackgroundResource(R.drawable.btn_amber_bg)
        search.setPadding(dp(16), dp(14), dp(16), dp(14))
        search.setOnClickListener {
            browserUrl.requestFocus()
            browserUrl.post {
                val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(browserUrl, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        startPageContent.addView(search)

        startPageContent.addView(startRowLabel("SHORTCUTS", amber = true))
        val sites = listOf(
            "Google" to "https://www.google.com",
            "YouTube" to "https://m.youtube.com",
            "Instagram" to "https://www.instagram.com",
            "Twitch" to "https://m.twitch.tv",
            "Wikipedia" to "https://en.m.wikipedia.org",
            "Reddit" to "https://www.reddit.com",
            "X" to "https://x.com",
            "GitHub" to "https://github.com",
        )
        sites.chunked(4).forEach { rowSites ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            rowSites.forEach { (name, url) ->
                val b = TextView(this)
                b.layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                }
                b.gravity = android.view.Gravity.CENTER
                b.text = name
                b.textSize = 13f
                b.setTextColor(ContextCompat.getColor(this, R.color.text))
                b.setBackgroundResource(R.drawable.chip_bg)
                b.setOnClickListener { openInCurrentTab(url) }
                row.addView(b)
            }
            startPageContent.addView(row)
        }

        startPageContent.addView(startRowLabel("MOST VISITED"))
        val visits = BrowserPrefs.mostVisited(this)
        if (visits.isEmpty()) {
            val empty = TextView(this)
            empty.text = "Sites you visit will appear here."
            empty.textSize = 13f
            empty.setTextColor(ContextCompat.getColor(this, R.color.textDim))
            startPageContent.addView(empty)
        } else {
            visits.forEach { v ->
                val host = runCatching { android.net.Uri.parse(v.url).host }.getOrNull() ?: v.url
                val row = TextView(this)
                row.text = v.title.ifBlank { host } + "  ·  " + host
                row.textSize = 14f
                row.setTextColor(ContextCompat.getColor(this, R.color.text))
                row.setBackgroundResource(R.drawable.row_bg)
                row.setPadding(dp(12), dp(12), dp(12), dp(12))
                (row.layoutParams as? LinearLayout.LayoutParams) ?: Unit
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, dp(3), 0, dp(3))
                row.layoutParams = lp
                row.setOnClickListener { openInCurrentTab(v.url) }
                startPageContent.addView(row)
            }
            val clear = TextView(this)
            clear.text = "Clear most-visited list"
            clear.textSize = 13f
            clear.setTextColor(ContextCompat.getColor(this, R.color.amber))
            clear.setPadding(0, dp(10), 0, 0)
            clear.setOnClickListener {
                BrowserPrefs.clearVisits(this)
                buildStartPage()
            }
            startPageContent.addView(clear)
        }
    }

    private fun openInCurrentTab(url: String) {
        val tab = TabManager.current()
        if (tab != null) {
            TabManager.markUserNavigation()
            tab.webView.loadUrl(url)
        } else {
            TabManager.newTab(url)
        }
        refreshStartPageVisibility()
    }

    // ================= Phase 2: site sheet =================

    private fun showSiteSheet() {
        val tab = TabManager.current()
        val host = runCatching { android.net.Uri.parse(tab?.url.orEmpty()).host }.getOrNull()
        if (tab == null || host.isNullOrBlank()) {
            Toast.makeText(this, "No site loaded in this tab", Toast.LENGTH_SHORT).show()
            return
        }
        val desktopOn = TabManager.isDesktop(tab)
        val adOn = TabManager.adBlockOnFor(tab.url)
        val jsOn = BrowserPrefs.jsOnFor(this, tab.url)
        fun permLabel(kind: String, name: String): String =
            "$name: " + when (BrowserPrefs.sitePerm(this, host, kind)) {
                "ALLOW" -> "Allow"
                "DENY" -> "Block"
                else -> "Ask"
            }
        val items = arrayOf(
            if (desktopOn) "Desktop site: ON for this tab" else "Desktop site: OFF for this tab",
            if (adOn) "Ad block: ON for $host" else "Ad block: OFF for $host",
            if (jsOn) "JavaScript: ON for $host" else "JavaScript: OFF for $host",
            permLabel("media", "Camera / microphone"),
            permLabel("location", "Location"),
            "Clear site data for $host",
            "Cancel",
        )
        AlertDialog.Builder(this)
            .setTitle(host)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> TabManager.toggleDesktopMode()
                    1 -> {
                        BrowserPrefs.setAdBlockForSite(this, host, !adOn)
                        Toast.makeText(
                            this,
                            if (!adOn) "Ad block ON for $host" else "Ad block OFF for $host",
                            Toast.LENGTH_SHORT
                        ).show()
                        tab.webView.reload()
                    }
                    2 -> {
                        BrowserPrefs.setJsForSite(this, host, !jsOn)
                        Toast.makeText(
                            this,
                            if (!jsOn) "JavaScript ON for $host" else "JavaScript OFF for $host",
                            Toast.LENGTH_SHORT
                        ).show()
                        tab.webView.reload()
                    }
                    3, 4 -> {
                        val kind = if (which == 3) "media" else "location"
                        val cur = BrowserPrefs.sitePerm(this, host, kind)
                        val next = when (cur) {
                            "ASK" -> "ALLOW"
                            "ALLOW" -> "DENY"
                            else -> "ASK"
                        }
                        BrowserPrefs.setSitePerm(this, host, kind, next)
                        Toast.makeText(this, "Permission for $host: $next", Toast.LENGTH_SHORT).show()
                    }
                    5 -> TabManager.clearSiteData()
                }
            }
            .show()
    }

    // ================= Phase 2: one small settings screen =================

    private fun settingsRow(label: String, onClick: () -> Unit): TextView {
        val tv = TextView(this)
        tv.text = label
        tv.textSize = 15f
        tv.setTextColor(ContextCompat.getColor(this, R.color.text))
        tv.setBackgroundResource(R.drawable.row_bg)
        tv.setPadding(dp(14), dp(14), dp(14), dp(14))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, dp(4), 0, dp(4))
        tv.layoutParams = lp
        tv.setOnClickListener { onClick() }
        return tv
    }

    private fun showSettings() {
        val body = LinearLayout(this)
        body.orientation = LinearLayout.VERTICAL
        body.setPadding(dp(14), dp(8), dp(14), dp(8))
        val engineName = BrowserPrefs.searchEngine(this)
        val maxActive = DownloadQueue.maxActive
        val limit = BrowserPrefs.speedLimit(this)
        val limitLabel = when (limit) {
            0L -> "Unlimited"
            512L * 1024 -> "512 KB/s"
            1024L * 1024 -> "1 MB/s"
            5L * 1024 * 1024 -> "5 MB/s"
            10L * 1024 * 1024 -> "10 MB/s"
            else -> humanBytes(limit) + "/s"
        }
        lateinit var dialog: AlertDialog
        body.addView(settingsRow("Search engine: $engineName") {
            val names = BrowserPrefs.ENGINES.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Search engine")
                .setSingleChoiceItems(names, names.indexOf(engineName)) { d, which ->
                    BrowserPrefs.setSearchEngine(this, names[which])
                    d.dismiss()
                    dialog.dismiss()
                    showSettings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        if (engineName == "Custom") {
            body.addView(settingsRow("Custom search URL: " +
                BrowserPrefs.customSearchTemplate(this).ifBlank { "not set (uses Google)" }) {
                val input = EditText(this)
                input.setText(BrowserPrefs.customSearchTemplate(this))
                input.hint = "https://example.com/search?q=%s"
                AlertDialog.Builder(this)
                    .setTitle("Custom search URL (%s = query)")
                    .setView(input)
                    .setPositiveButton("Save") { _, _ ->
                        BrowserPrefs.setCustomSearchTemplate(this, input.text.toString())
                        dialog.dismiss()
                        showSettings()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            })
        }
        // ---- v3.5 browser MUST set ----
        fun toggleRow(label: String, key: String, def: Boolean, applyAll: Boolean = false) {
            val on = BrowserPrefs.bool(this, key, def)
            body.addView(settingsRow("$label: " + if (on) "ON" else "OFF") {
                BrowserPrefs.setBool(this, key, !on)
                if (applyAll) TabManager.applyBrowserPrefsToAll()
                Toast.makeText(this, "$label: " + if (!on) "ON" else "OFF", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                showSettings()
            })
        }
        toggleRow("Search suggestions", "suggestions", true)
        toggleRow("Show domain only in address bar", "domain_only_url", false)
        toggleRow("JavaScript (all sites)", "js_on", true, applyAll = true)
        toggleRow("Block popups", "block_popups", true)
        toggleRow("Block images (data saver)", "block_images", false, applyAll = true)
        toggleRow("Desktop site by default", "desktop_default", false, applyAll = true)
        toggleRow("Clear browsing data on exit", "clear_on_exit", false)
        val protectionLabel = TabManager.protectionMode().label
        body.addView(settingsRow("Ad protection: $protectionLabel") {
            dialog.dismiss()
            showProtectionDialog()
        })
        val cookieLabel = when (BrowserPrefs.cookieMode(this)) {
            "NO_THIRD" -> "Block third-party"
            "NONE" -> "Block all"
            else -> "Allow all"
        }
        body.addView(settingsRow("Cookies: $cookieLabel") {
            val labels = arrayOf("Allow all", "Block third-party", "Block all")
            val modes = listOf("ALL", "NO_THIRD", "NONE")
            AlertDialog.Builder(this)
                .setTitle("Cookies")
                .setSingleChoiceItems(labels, modes.indexOf(BrowserPrefs.cookieMode(this))) { d, which ->
                    BrowserPrefs.setCookieMode(this, modes[which])
                    TabManager.applyBrowserPrefsToAll()
                    d.dismiss()
                    dialog.dismiss()
                    showSettings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        body.addView(settingsRow("Text size: " + BrowserPrefs.textZoom(this) + "%") {
            val labels = arrayOf("75%", "100%", "125%", "150%")
            val vals = listOf(75, 100, 125, 150)
            AlertDialog.Builder(this)
                .setTitle("Text size")
                .setSingleChoiceItems(labels, vals.indexOf(BrowserPrefs.textZoom(this))) { d, which ->
                    BrowserPrefs.setInt(this, "text_zoom", vals[which])
                    TabManager.applyBrowserPrefsToAll()
                    d.dismiss()
                    dialog.dismiss()
                    showSettings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        body.addView(settingsRow(
            "Filter lists: last updated " +
                com.dmpro.app.adblock.AdblockService.get(this).lastUpdateLabel() +
                " (auto: daily on Wi-Fi)"
        ) {
            Toast.makeText(this, "Updating filter lists...", Toast.LENGTH_SHORT).show()
            com.dmpro.app.adblock.AdblockService.get(this).refresh { ok ->
                Toast.makeText(
                    this,
                    if (ok) "Filter lists updated" else "Update failed - keeping current lists",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })
        body.addView(settingsRow("Custom filter lists and rules...") {
            dialog.dismiss()
            showCustomFiltersDialog()
        })
        body.addView(settingsRow("Download folder: " + EngineRepo.targetDir.absolutePath) {
            Toast.makeText(this, "Downloads save to " + EngineRepo.targetDir.absolutePath, Toast.LENGTH_LONG).show()
        })
        body.addView(settingsRow("Max active downloads: " + if (maxActive >= 99) "Unlimited" else maxActive.toString()) {
            val labels = arrayOf("1", "2", "3", "5", "Unlimited")
            val values = listOf(1, 2, 3, 5, 99)
            AlertDialog.Builder(this)
                .setTitle("Max active downloads")
                .setSingleChoiceItems(labels, values.indexOf(maxActive).let { if (it < 0) 1 else it }) { d, which ->
                    DownloadQueue.setMaxActive(values[which])
                    d.dismiss()
                    dialog.dismiss()
                    showSettings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        body.addView(settingsRow("Download schedule: " + DownloadQueue.scheduleLabel()) {
            dialog.dismiss()
            showScheduleDialog()
        })
        body.addView(settingsRow("Grab page links / filename pattern") {
            dialog.dismiss()
            showPageGrabDialog()
        })
        body.addView(settingsRow("Global speed limit: $limitLabel") {
            val labels = arrayOf("Unlimited", "512 KB/s", "1 MB/s", "5 MB/s", "10 MB/s")
            val values = listOf(0L, 512L * 1024, 1024L * 1024, 5L * 1024 * 1024, 10L * 1024 * 1024)
            AlertDialog.Builder(this)
                .setTitle("Global speed limit")
                .setSingleChoiceItems(labels, values.indexOf(limit).let { if (it < 0) 0 else it }) { d, which ->
                    BrowserPrefs.setSpeedLimit(this, values[which])
                    runCatching { EngineRepo.manager.limitGlobalSpeed(values[which]) }
                    Toast.makeText(this, "Speed limit: " + labels[which], Toast.LENGTH_SHORT).show()
                    d.dismiss()
                    dialog.dismiss()
                    showSettings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        body.addView(settingsRow("Clear browsing data (cookies, storage, visits)") {
            AlertDialog.Builder(this)
                .setTitle("Clear browsing data?")
                .setMessage("Cookies and logins, site storage, cached pages and the most-visited list will be removed. Downloads are not touched.")
                .setPositiveButton("Clear") { _, _ ->
                    runCatching {
                        android.webkit.CookieManager.getInstance().removeAllCookies(null)
                        android.webkit.CookieManager.getInstance().flush()
                        android.webkit.WebStorage.getInstance().deleteAllData()
                        TabManager.all().forEach { it.webView.clearCache(true) }
                        BrowserPrefs.clearVisits(this)
                    }
                    Toast.makeText(this, "Browsing data cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        val wifiOnly = BrowserPrefs.wifiOnly(this)
        body.addView(settingsRow("Wi-Fi only downloads: " + if (wifiOnly) "ON" else "OFF") {
            val now = !wifiOnly
            BrowserPrefs.setWifiOnly(this, now)
            if (!now) DownloadQueue.kick()
            Toast.makeText(
                this,
                if (now) "Wi-Fi only ON - new downloads wait for Wi-Fi"
                else "Wi-Fi only OFF - downloads can use mobile data",
                Toast.LENGTH_SHORT
            ).show()
            dialog.dismiss()
            showSettings()
        })
        body.addView(settingsRow("About DMPro") {
            val info = runCatching {
                packageManager.getPackageInfo(packageName, 0)
            }.getOrNull()
            AlertDialog.Builder(this)
                .setTitle("DMPro")
                .setMessage(
                    "Version " + (info?.versionName ?: "?") +
                        "\nSimple browser + downloader. Browse, stream and save media in one place.\n" +
                        "Ad blocking: DMPro engine + Brave adblock-rust (Orbit fork, MPL-2.0)."
                )
                .setPositiveButton("OK", null)
                .show()
        })
        val scroll = ScrollView(this)
        scroll.addView(body)
        dialog = AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }

    /** REFINED Phase 4: the Removed... | Undo strip (5 seconds, then gone). */
    private var undoBarView: View? = null
    private fun showUndoBar(message: String, onUndo: () -> Unit) {
        undoBarView?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = android.view.Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(0xFF242C37.toInt())
        bar.setPadding(dp(16), dp(10), dp(8), dp(10))
        val msg = TextView(this)
        msg.text = message
        msg.textSize = 13f
        msg.setTextColor(ContextCompat.getColor(this, R.color.textDim))
        msg.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        bar.addView(msg)
        val undo = TextView(this)
        undo.text = "Undo"
        undo.textSize = 14f
        undo.setTextColor(ContextCompat.getColor(this, R.color.amber))
        undo.setPadding(dp(12), dp(6), dp(12), dp(6))
        undo.setOnClickListener {
            (bar.parent as? android.view.ViewGroup)?.removeView(bar)
            if (undoBarView === bar) undoBarView = null
            onUndo()
        }
        bar.addView(undo)
        downloadsPanel.addView(bar)
        undoBarView = bar
        bar.postDelayed({
            if (undoBarView === bar) {
                (bar.parent as? android.view.ViewGroup)?.removeView(bar)
                undoBarView = null
            }
        }, 5000)
    }

    private fun showRecentlyClosed() {
        val closed = TabManager.recentlyClosed.toList()
        if (closed.isEmpty()) {
            Toast.makeText(this, "No recently closed tabs", Toast.LENGTH_SHORT).show()
            return
        }
        val names = closed.map { (title, url) ->
            title.take(44) + " - " +
                (runCatching { android.net.Uri.parse(url).host }.getOrNull() ?: "")
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Recently closed")
            .setItems(names) { _, which ->
                TabManager.newTab(closed[which].second)
                showBrowser()
                refreshTabStrip()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startVoiceSearch() {
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Speak to search")
        }
        if (intent.resolveActivity(packageManager) == null) {
            Toast.makeText(this, "Voice search is not available on this device", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { voiceLauncher.launch(intent) }.onFailure {
            Toast.makeText(this, "Voice search could not start", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showFilterListsDialog() {
        val fp = com.dmpro.app.adblock.FilterPrefs(this)
        val enabled = fp.enabledLists
        val names = com.dmpro.app.adblock.FilterLists.CATALOG.map { it.title }.toTypedArray()
        val checked = BooleanArray(names.size) {
            com.dmpro.app.adblock.FilterLists.CATALOG[it].id in enabled
        }
        AlertDialog.Builder(this)
            .setTitle("Filter lists")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                val id = com.dmpro.app.adblock.FilterLists.CATALOG[which].id
                val set = fp.enabledLists
                if (isChecked) set.add(id) else set.remove(id)
                fp.enabledLists = set
            }
            .setPositiveButton("Apply & rebuild") { _, _ ->
                Toast.makeText(this, "Rebuilding ad-block engine…", Toast.LENGTH_SHORT).show()
                com.dmpro.app.adblock.AdblockService.get(this).rebuild()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showCustomFiltersDialog() {
        val fp = com.dmpro.app.adblock.FilterPrefs(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
        }
        val urlsLabel = TextView(this).apply { text = "Filter-list URLs (one per line)" }
        val urlsInput = EditText(this).apply {
            setText(fp.customFilterUrls.sorted().joinToString("\n"))
            hint = "https://example.com/filters.txt"
            minLines = 3
            maxLines = 5
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val rulesLabel = TextView(this).apply {
            text = "Custom rules (AdBlock/uBlock syntax)"
            setPadding(0, dp(12), 0, 0)
        }
        val rulesInput = EditText(this).apply {
            setText(fp.customRules)
            hint = "||ads.example.com^\nexample.com##.ad-banner"
            minLines = 6
            maxLines = 10
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        layout.addView(urlsLabel)
        layout.addView(urlsInput)
        layout.addView(rulesLabel)
        layout.addView(rulesInput)
        AlertDialog.Builder(this)
            .setTitle("Custom filters")
            .setView(layout)
            .setPositiveButton("Save & rebuild") { _, _ ->
                fp.customFilterUrls = urlsInput.text.toString()
                    .lineSequence()
                    .map(String::trim)
                    .filter { it.startsWith("https://") || it.startsWith("http://") }
                    .toSet()
                fp.customRules = rulesInput.text.toString()
                Toast.makeText(this, "Rebuilding with custom filters...", Toast.LENGTH_SHORT).show()
                com.dmpro.app.adblock.AdblockService.get(this).rebuild()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ================= downloads =================

    // ---------- Phase B: media capture bar (v0.21) ----------

    private var mediaBtnView: TextView? = null

    /** REFINED v2.5: 1DM-style floating Media button (bottom bar removed). */
    private fun mediaCaptureSetup() {
        val btn = findViewById<TextView>(R.id.mediaBtn)
        mediaBtnView = btn
        MediaCapture.onChanged = { runOnUiThread { refreshMediaBar() } }
        btn.setOnClickListener { showMediaDialog() }
        btn.setOnLongClickListener {
            val best = MediaCapture.best(TabManager.activeId ?: -1)
            if (best == null) {
                Toast.makeText(this, "No media captured yet on this page", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Downloading: " + best.label.take(60), Toast.LENGTH_SHORT).show()
                lifecycleScope.launch { MediaCapture.download(TabManager.current()?.id ?: -1, best) }
            }
            true
        }
    }

    private fun refreshMediaBar() {
        val btn = mediaBtnView ?: return
        if (::startPage.isInitialized && startPage.visibility == View.VISIBLE) {
            btn.visibility = View.GONE
            return
        }
        if (browserPanel.visibility != View.VISIBLE || fullscreenView != null) {
            btn.visibility = View.GONE
            return
        }
        val list = MediaCapture.forTab(TabManager.activeId ?: -1)
        // REFINED v3.1: on plugin hosts the button is the plugin's doorbell -
        // it must exist even when the sniffer found nothing (the 31 B case)
        val pluginPage = YtPluginClient.matches(TabManager.current()?.url.orEmpty())
        btn.visibility = View.VISIBLE
        btn.text = when {
            list.isNotEmpty() -> "Media " + list.size
            pluginPage -> "Media YT"
            else -> "Media 0"
        }
    }

    private fun showMediaDialog() {
        // REFINED v3.1: extractor hosts (YouTube & friends) resolve through the
        // paired YT plugin first - real stream URLs, real qualities, separate
        // audio. The sniffer list stays as the honest fallback.
        val pageUrl = TabManager.current()?.url.orEmpty()
        if (YtPluginClient.matches(pageUrl)) {
            resolveViaPlugin(pageUrl) { showSnifferDialog() }
            return
        }
        showSnifferDialog()
    }

    private fun showSnifferDialog() {
        val raw = MediaCapture.forTab(TabManager.activeId ?: -1)
        val density = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (6 * density).toInt(), (16 * density).toInt(), 0)
        }
        val filters = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val filterScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(filters)
        }
        root.addView(filterScroll)
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (360 * density).toInt().coerceAtMost(
                    resources.displayMetrics.heightPixels / 2
                )
            )
        }
        root.addView(rows)

        var activeFilter = MediaCapture.MediaType.VIDEO
        var filterAll = true
        var sortMode = 0
        lateinit var dialog: AlertDialog

        fun copyLink(candidate: MediaCapture.Candidate) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("DMPro media link", candidate.url))
            Toast.makeText(this, "Media link copied", Toast.LENGTH_SHORT).show()
        }

        fun render() {
            rows.removeAllViews()
            val visible = raw.filter {
                filterAll || MediaCapture.mediaType(it) == activeFilter
            }.sortedWith(
                when (sortMode) {
                    1 -> compareByDescending<MediaCapture.Candidate> { it.size }
                        .thenByDescending { it.seenAt }
                    2 -> compareByDescending { it.seenAt }
                    else -> compareByDescending<MediaCapture.Candidate> {
                        when {
                            it.isMaster -> 4
                            it.kind != MediaCapture.Kind.FILE -> 3
                            it.label.contains("with sound") -> 2
                            else -> 1
                        }
                    }.thenByDescending { it.size }
                        .thenByDescending { it.seenAt }
                }
            )
            dialog.setTitle(
                "Streams and files (" + visible.size + ") - tap to download"
            )
            if (visible.isEmpty()) {
                rows.addView(TextView(this).apply {
                    text = "Nothing found in this filter.\nPlay the video, then tap Media — streams appear automatically. Rescan re-scans the page."
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
                    setPadding(0, (24 * density).toInt(), 0, (24 * density).toInt())
                })
                return
            }
            val bestUrl = MediaCapture.best(TabManager.activeId ?: -1)?.url
            visible.forEach { candidate ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.row_bg)
                    setPadding(
                        (12 * density).toInt(), (10 * density).toInt(),
                        (8 * density).toInt(), (10 * density).toInt()
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (6 * density).toInt() }
                }
                val mark = when (candidate.kind) {
                    MediaCapture.Kind.HLS -> "◆"
                    MediaCapture.Kind.DASH -> "◇"
                    MediaCapture.Kind.FILE -> "•"
                }
                val type = MediaCapture.typeWord(candidate)
                val details = buildList {
                    add(type)
                    val q = MediaCapture.qualityOf(candidate)
                    if (q.isNotBlank()) add(q)
                    if (candidate.track.isNotBlank()) add(candidate.track)
                    if (candidate.durationSec > 0) {
                        add(MediaIdentity.formatDuration(candidate.durationSec))
                    }
                    if (candidate.sourceHint.isNotBlank() &&
                        candidate.sourceHint !in setOf("embedded", "perf", "fetch", "xhr", "media")
                    ) {
                        add(candidate.sourceHint)
                    }
                    if (candidate.size > 0) add(humanBytes(candidate.size))
                }.joinToString(" · ")
                val titleView = TextView(this).apply {
                    text = mark + "  " + (if (candidate.url == bestUrl) "★ BEST · " else "") + candidate.label.take(56) + "\n" + details
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                    textSize = 15f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val copy = TextView(this).apply {
                    setText("Copy")
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.amber))
                    textSize = 13f
                    setPadding((12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
                    setOnClickListener { copyLink(candidate) }
                }
                row.addView(titleView)
                row.addView(copy)
                row.setOnClickListener {
                    dialog.dismiss()
                    Toast.makeText(this, "Downloading: " + candidate.label.take(60), Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch { MediaCapture.download(TabManager.current()?.id ?: -1, candidate) }
                }
                row.setOnLongClickListener {
                    if (candidate.kind == MediaCapture.Kind.HLS && candidate.isMaster) {
                        showHlsVariantPicker(candidate) { dialog.dismiss() }
                    } else {
                        copyLink(candidate)
                    }
                    true
                }
                rows.addView(row)
            }
        }

        fun addFilter(label: String, all: Boolean, type: MediaCapture.MediaType) {
            filters.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
                setOnClickListener {
                    filterAll = all
                    activeFilter = type
                    render()
                }
            })
        }
        addFilter("All", true, MediaCapture.MediaType.OTHER)
        addFilter("Video", false, MediaCapture.MediaType.VIDEO)
        addFilter("Audio", false, MediaCapture.MediaType.AUDIO)
        filters.addView(TextView(this).apply {
            text = "Sort: Smart"
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.amber))
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            setOnClickListener {
                sortMode = (sortMode + 1) % 3
                text = when (sortMode) {
                    1 -> "Sort: Size"
                    2 -> "Sort: Newest"
                    else -> "Sort: Smart"
                }
                render()
            }
        })

        fun showHlsVariantPicker(master: MediaCapture.Candidate, onPicked: () -> Unit) {
            val tabId = TabManager.activeId ?: -1
            val variants = MediaCapture.hlsVariants(tabId, master)
            if (variants.isEmpty()) {
                Toast.makeText(
                    this, "No variant list found for this stream", Toast.LENGTH_SHORT
                ).show()
                return
            }
            val items = variants.map { v ->
                val bits = buildList {
                    add(MediaCapture.qualityOf(v).ifBlank { "variant" })
                    if (v.track.isNotBlank()) add(v.track)
                    if (MediaCapture.mediaType(v) == MediaCapture.MediaType.AUDIO) add("audio")
                }
                bits.joinToString(" · ")
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Choose HLS quality")
                .setItems(items) { d, which ->
                    d.dismiss()
                    onPicked()
                    Toast.makeText(
                        this, "Downloading: " + items[which], Toast.LENGTH_SHORT
                    ).show()
                    MediaCapture.downloadHlsVariant(tabId, master, variants[which])
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        dialog = AlertDialog.Builder(this)
            .setView(root)
            .setNeutralButton("Save best") { _, _ ->
                val best = MediaCapture.best(TabManager.activeId ?: -1)
                if (best != null) {
                    Toast.makeText(this, "Downloading: " + best.label.take(60), Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch { MediaCapture.download(TabManager.current()?.id ?: -1, best) }
                }
            }
            .setPositiveButton("Rescan") { _, _ -> rescanMedia() }
            .setNegativeButton("Cancel", null)
            .create()
        render()
        dialog.show()
    }

    private fun rescanMedia() {
        TabManager.current()?.webView?.evaluateJavascript(
            "window.__dmMediaRescan && window.__dmMediaRescan();",
            null
        )
        Toast.makeText(this, "Scanning this page for media...", Toast.LENGTH_SHORT).show()
        mediaBtnView?.postDelayed({
            if (!isFinishing && !isDestroyed && browserPanel.visibility == View.VISIBLE) {
                showSnifferDialog()
            }
        }, 1400)
    }

    /** REFINED v3.1: plugin resolve -> quality picker. Ported from the v1.9
     *  flow that worked; every failure names itself, then the caller falls back. */
    private fun resolveViaPlugin(pageUrl: String, fallback: () -> Unit) {
        Toast.makeText(this, "Resolving via DMPro YT Plugin\u2026", Toast.LENGTH_SHORT).show()
        YtPluginClient.resolve(this, pageUrl) { result ->
            runOnUiThread {
                result.onSuccess { r ->
                    val opts = YtPluginClient.qualityOptions(r.streams)
                    when {
                        opts.isEmpty() -> {
                            Toast.makeText(this, "Plugin: extractor returned no streams for this page", Toast.LENGTH_LONG).show()
                            fallback()
                        }
                        opts.size == 1 -> enqueueQualityOption(r, opts[0])
                        else -> showQualityPicker(r, opts)
                    }
                }.onFailure {
                    Toast.makeText(this, "YT plugin: " + (it.message ?: "unknown error"), Toast.LENGTH_LONG).show()
                    fallback()
                }
            }
        }
    }

    /** One tapped picker row -> a single download, or a video+audio pair that
     *  DashMerge muxes into one file after both parts land. */
    private fun enqueueQualityOption(r: YtPluginClient.Resolution, opt: YtPluginClient.QualityOption) {
        val s = opt.stream
        val a = opt.mergeAudio
        if (s.kind == "video" && a != null) {
            val vExt = YtPluginClient.extOf(s)
            val aExt = YtPluginClient.extOf(a)
            val outExt = when {
                vExt == "webm" && aExt == "webm" -> "webm"
                vExt == "mp4" && (aExt == "m4a" || aExt == "mp4") -> "mp4"
                else -> "mkv"
            }
            val base = YtPluginClient.fileName(r.title, s).substringBeforeLast('.')
            val outName = base + "." + outExt
            lifecycleScope.launch {
                runCatching {
                    val headers = EngineRepo.webHeaders(
                        TabManager.current()?.url?.takeIf { it.startsWith("http") } ?: s.url,
                        s.url,
                    )
                    val vid = EngineRepo.addAndStart(
                        s.url,
                        preferredName = base + ".video-part." + vExt,
                        headers = headers,
                    )
                    val aid = EngineRepo.addAndStart(
                        a.url,
                        preferredName = base + ".audio-part." + aExt,
                        headers = headers,
                    )
                    if (vid < 0 || aid < 0) {
                        Toast.makeText(this@MainActivity, "Merge skipped: a part is a stream URL, not a plain file - pick a single-file row", Toast.LENGTH_LONG).show()
                    } else {
                        installPluginRefresh(vid, s, TabManager.current()?.url.orEmpty())
                        installPluginRefresh(aid, a, TabManager.current()?.url.orEmpty())
                        DashMerge.watch(vid, aid, outName)
                        Toast.makeText(this@MainActivity, r.service + ": video + audio downloading separately, auto-merge to " + outName + " when both finish", Toast.LENGTH_LONG).show()
                    }
                }.onFailure {
                    Toast.makeText(this@MainActivity, "Enqueue failed: " + (it.message ?: "unknown"), Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        enqueuePluginStream(r, s)
    }

    /** Enqueue one picked stream. Labels stay honest: video-only says so. */
    private fun enqueuePluginStream(r: YtPluginClient.Resolution, s: YtPluginClient.StreamInfo) {
        val name = YtPluginClient.fileName(r.title, s)
        val label = when {
            s.kind == "muxed" && s.height > 0 -> name + " (" + s.height + "p)"
            s.kind == "muxed" -> name + " (adaptive stream)"
            s.kind == "audio" -> name + " (audio)"
            else -> name + " (video-only, no audio track)"
        }
        lifecycleScope.launch {
            runCatching {
                val id = EngineRepo.addAndStart(
                    s.url,
                    preferredName = name,
                    streamMode = s.mimeType.contains("mpegurl") || s.url.contains(".m3u8"),
                    headers = EngineRepo.webHeaders(
                        TabManager.current()?.url?.takeIf { it.startsWith("http") } ?: s.url,
                        s.url,
                    ),
                )
                installPluginRefresh(id, s, TabManager.current()?.url.orEmpty())
            }.onFailure {
                Toast.makeText(this@MainActivity, "Enqueue failed: " + (it.message ?: "unknown"), Toast.LENGTH_LONG).show()
            }
            Toast.makeText(this@MainActivity, r.service + " -> " + label, Toast.LENGTH_LONG).show()
        }
    }

    private fun installPluginRefresh(
        id: Long,
        wanted: YtPluginClient.StreamInfo,
        pageUrl: String,
    ) {
        if (id < 0 || pageUrl.isBlank()) return
        EngineRepo.installRefreshProvider(id) {
            suspendCoroutine { continuation ->
                YtPluginClient.resolve(this, pageUrl) { result ->
                    val fresh = result.getOrNull()?.streams?.firstOrNull {
                        samePluginStream(it, wanted)
                    }?.let {
                        EngineRepo.RefreshedDownload(
                            url = it.url,
                            headers = EngineRepo.webHeaders(pageUrl, it.url),
                        )
                    }
                    continuation.resume(fresh)
                }
            }
        }
    }

    private fun samePluginStream(
        actual: YtPluginClient.StreamInfo,
        wanted: YtPluginClient.StreamInfo,
    ): Boolean {
        return actual.kind == wanted.kind &&
            actual.height == wanted.height &&
            actual.width == wanted.width &&
            (actual.mimeType.equals(wanted.mimeType, ignoreCase = true) ||
                actual.bitrate == wanted.bitrate)
    }

    /** Quality picker: large tap rows on the dark slate theme, one per quality. */
    private fun showQualityPicker(r: YtPluginClient.Resolution, opts: List<YtPluginClient.QualityOption>) {
        val density = resources.displayMetrics.density
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * density).toInt(), (4 * density).toInt(), (12 * density).toInt(), (4 * density).toInt())
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Choose quality" + if (r.title.isBlank()) "" else " - " + r.title.take(60))
            .setView(list)
            .setNegativeButton("Cancel", null)
            .create()
        opts.forEachIndexed { i, opt ->
            if (i > 0) {
                list.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, (1 * density).toInt()
                    )
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.line))
                })
            }
            list.addView(TextView(this).apply {
                text = opt.label
                textSize = 20f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = (64 * density).toInt()
                setPadding((12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt())
                setOnClickListener {
                    dlg.dismiss()
                    enqueueQualityOption(r, opt)
                }
            })
        }
        dlg.show()
    }

    /** REFINED Phase 3: search + filter chips + Pause all / Resume all. */
    private fun downloadsToolsSetup() {
        val search = findViewById<EditText>(R.id.dlSearch)
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                dlQuery = e?.toString()?.trim().orEmpty()
                lifecycleScope.launch { render() }
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val chipsBox = findViewById<LinearLayout>(R.id.filterChips)
        val defs = listOf(
            "ALL" to "All", "DOWNLOADING" to "Downloading", "QUEUED" to "Queued",
            "PAUSED" to "Paused", "ERROR" to "Errors", "DONE" to "Done",
        )
        defs.forEach { (key, label) ->
            val chip = TextView(this)
            chip.text = label
            chip.textSize = 12f
            chip.gravity = android.view.Gravity.CENTER
            chip.setPadding(dp(12), dp(8), dp(12), dp(8))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)
            )
            lp.setMargins(0, 0, dp(6), dp(2))
            chip.layoutParams = lp
            chip.setOnClickListener {
                dlFilterKey = key
                styleFilterChips()
                lifecycleScope.launch { render() }
            }
            chipViews[key] = chip
            chipsBox.addView(chip)
        }
        styleFilterChips()
        findViewById<TextView>(R.id.pauseAllBtn).setOnClickListener {
            lifecycleScope.launch {
                EngineRepo.pauseAll()
                Toast.makeText(this@MainActivity, "All downloads paused", Toast.LENGTH_SHORT).show()
                render()
            }
        }
        findViewById<TextView>(R.id.resumeAllBtn).setOnClickListener {
            lifecycleScope.launch {
                EngineRepo.resumeAll()
                Toast.makeText(this@MainActivity, "Paused downloads resumed", Toast.LENGTH_SHORT).show()
                render()
            }
        }
    }

    private fun styleFilterChips() {
        chipViews.forEach { (key, chip) ->
            val active = key == dlFilterKey
            chip.setBackgroundResource(if (active) R.drawable.btn_amber_bg else R.drawable.chip_bg)
            chip.setTextColor(
                ContextCompat.getColor(this, if (active) R.color.bg else R.color.text)
            )
        }
    }

    private fun downloadButtonSetup() {
        findViewById<Button>(R.id.downloadButton).setOnClickListener {
            val urls = EngineRepo.extractUrls(urlInput.text.toString())
            if (urls.isEmpty()) {
                Toast.makeText(this, "Paste an http(s) link first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val streamMode = findViewById<CheckBox>(R.id.streamModeCheck).isChecked
            if (urls.size == 1 && YtPluginClient.matches(urls[0])) {
                // REFINED v3.1: extractor hosts resolve via the paired plugin -
                // never enqueue the watch page itself as if it were the video
                val target = urls[0]
                urlInput.text.clear()
                resolveViaPlugin(target) {
                    Toast.makeText(this@MainActivity, "Link NOT added - adding it raw would download the web page, not the video", Toast.LENGTH_LONG).show()
                }
                return@setOnClickListener
            }
            if (urls.size == 1) {
                // item 12: duplicate smartness — same link OR same file name
                lifecycleScope.launch {
                    val name = runCatching { EngineRepo.resolveName(urls[0]) }.getOrNull()
                    val existing = EngineRepo.findByLink(urls[0])
                        ?: name?.let { EngineRepo.findByName(it) }
                    if (existing != null) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Already in your list")
                            .setMessage("${existing.name}\nContinue that download instead of adding a copy?")
                            .setPositiveButton("Continue existing") { _, _ ->
                                lifecycleScope.launch { DownloadQueue.manualStart(existing.id) }
                            }
                            .setNegativeButton("Add as copy") { _, _ ->
                                lifecycleScope.launch {
                                    runCatching {
                                        EngineRepo.addAndStart(urls[0], preferredName = name, streamMode = streamMode)
                                    }
                                }
                            }
                            .setNeutralButton("Cancel", null)
                            .show()
                    } else {
                        runCatching {
                            EngineRepo.addAndStart(urls[0], preferredName = name, streamMode = streamMode)
                        }.onFailure {
                            Toast.makeText(this@MainActivity, "Failed: ${it.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } else {
                // batch: auto-skip duplicates (same link OR same file name), queue the rest
                lifecycleScope.launch {
                    var skipped = 0
                    urls.forEach { u ->
                        val name = runCatching { EngineRepo.resolveName(u) }.getOrNull()
                        val dup = EngineRepo.findByLink(u) != null ||
                            (name != null && EngineRepo.findByName(name) != null)
                        if (dup) skipped++
                        else runCatching {
                            EngineRepo.addAndStart(u, preferredName = name, streamMode = streamMode)
                        }
                    }
                    val msg = "Queued ${urls.size - skipped} links" +
                        (if (skipped > 0) " ($skipped duplicates skipped)" else "")
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
            urlInput.text.clear()
        }
    }

    private fun grantSetup() {
        grantButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 30) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    100
                )
            }
        }
    }

    private fun setupParallelSpinner() {
        val spinner: Spinner = findViewById(R.id.parallelSpinner)
        val labels = listOf("1", "2", "3", "5", "∞")
        val values = listOf(1, 2, 3, 5, 99)
        spinner.adapter = android.widget.ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            labels
        )
        val current = values.indexOf(DownloadQueue.maxActive).let { if (it == -1) 1 else it }
        spinner.setSelection(current)
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: View?,
                position: Int, id: Long
            ) {
                DownloadQueue.setMaxActive(values[position])
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    /**
     * REFINED v3.0: "Remove from app" (entry only, finished file stays on disk)
     * vs "Delete from storage" (entry + file). Unfinished downloads have no
     * finished file to keep, so they get one honest option.
     */
    private fun showRemoveChoice(id: Long, name: String, completed: Boolean, directDelete: Boolean? = null) {
        if (directDelete != null) {
            performRemove(id, name, directDelete)
            return
        }
        val options = if (completed) {
            arrayOf("Remove from app (keep file)", "Delete from storage (delete file)")
        } else {
            arrayOf("Remove download (partial file is deleted)")
        }
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(options) { _, which ->
                performRemove(id, name, !completed || which == 1)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performRemove(id: Long, name: String, deleteFile: Boolean) {
                lifecycleScope.launch {
                    val item = EngineRepo.snapshot().firstOrNull { it.id == id }
                    EngineRepo.remove(id, deleteFile)
                    if (deleteFile) {
                        if (item != null) {
                            showUndoBar("Deleted: " + item.name.take(50)) {
                                lifecycleScope.launch {
                                    runCatching {
                                        EngineRepo.addAndStart(item.link, preferredName = item.name)
                                    }
                                }
                            }
                        }
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Removed from app - file kept: " + name.take(50),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    render()
                }
    }

    private fun showRowMenu(row: Row) {
        val items = mutableListOf("Connections…")
        items.add("Request headers…")
        items.add(if (row.isStreamMode) "Switch to normal mode" else "Switch to stream mode")
        if (row.status == DownloadStatus.Added) items.add("Move up in queue")
        items.add("MD5 / SHA-256 checksums")
        items.add("Copy link")
        if (row.status == DownloadStatus.Completed) items.add("Remove from app (keep file)")
        items.add("Delete from storage (delete file)")
        items.add("Cancel")
        AlertDialog.Builder(this)
            .setTitle(row.name)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "Connections…" -> showConnectionDialog(row)
                    "Request headers…" -> showRequestHeadersDialog(row)
                    "Switch to normal mode", "Switch to stream mode" -> {
                        lifecycleScope.launch {
                            EngineRepo.setStreamMode(row.id, !row.isStreamMode)
                            Toast.makeText(
                                this@MainActivity,
                                "Mode changed — download restarts from zero",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    "Move up in queue" -> {
                        val queued = DownloadQueue.queuedIds()
                        val idx = queued.indexOf(row.id)
                        if (idx > 0) {
                            val reordered = queued.toMutableList()
                            reordered.removeAt(idx)
                            reordered.add(idx - 1, row.id)
                            DownloadQueue.reorder(reordered)
                        }
                    }
                    "MD5 / SHA-256 checksums" -> {
                        Toast.makeText(this, "Computing checksums… (big files take minutes)", Toast.LENGTH_SHORT).show()
                        lifecycleScope.launch {
                            val res = EngineRepo.checksums(row.id)
                            if (res == null) {
                                Toast.makeText(this@MainActivity, "File not on disk", Toast.LENGTH_SHORT).show()
                            } else {
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle(row.name)
                                    .setMessage("MD5:\n${res.first}\n\nSHA-256:\n${res.second}")
                                    .setPositiveButton("OK", null)
                                    .show()
                            }
                        }
                    }
                    "Remove from app (keep file)", "Delete from storage (delete file)" -> {
                        showRemoveChoice(row.id, row.name, row.status == DownloadStatus.Completed,
                            directDelete = items[which] == "Delete from storage (delete file)")
                    }
                    "Copy link" -> {
                        lifecycleScope.launch {
                            val link = EngineRepo.snapshot().firstOrNull { it.id == row.id }?.link
                            if (link != null) {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("link", link))
                                Toast.makeText(this@MainActivity, "Link copied", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            .show()
    }

    private fun parseMinute(value: String, fallback: Int): Int {
        val parts = value.trim().split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull() ?: return fallback
        val minute = parts.getOrNull(1)?.toIntOrNull() ?: return fallback
        return (hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59))
    }

    private fun showScheduleDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        val enabled = CheckBox(this).apply {
            text = "Enable daily download schedule"
            isChecked = DownloadQueue.scheduleEnabled
        }
        val start = EditText(this).apply {
            hint = "Start time, for example 02:30"
            setText("%02d:%02d".format(DownloadQueue.scheduleStartMinute / 60, DownloadQueue.scheduleStartMinute % 60))
        }
        val end = EditText(this).apply {
            hint = "End time, for example 07:30"
            setText("%02d:%02d".format(DownloadQueue.scheduleEndMinute / 60, DownloadQueue.scheduleEndMinute % 60))
        }
        layout.addView(enabled)
        layout.addView(TextView(this).apply { text = "Start time" })
        layout.addView(start)
        layout.addView(TextView(this).apply { text = "End time" })
        layout.addView(end)
        AlertDialog.Builder(this)
            .setTitle("Download schedule")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                DownloadQueue.setSchedule(
                    enabled.isChecked,
                    parseMinute(start.text.toString(), DownloadQueue.scheduleStartMinute),
                    parseMinute(end.text.toString(), DownloadQueue.scheduleEndMinute),
                )
                Toast.makeText(this, "Schedule saved", Toast.LENGTH_SHORT).show()
                showSettings()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRequestHeadersDialog(row: Row) {
        if (row.id < 0) return
        lifecycleScope.launch {
            val config = EngineRepo.requestConfig(row.id)
            runOnUiThread { showRequestHeadersDialogWithConfig(row, config) }
        }
    }

    private fun showRequestHeadersDialogWithConfig(row: Row, config: EngineRepo.RequestConfig) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        fun field(label: String, value: String?): EditText {
            layout.addView(TextView(this).apply { text = label })
            val input = EditText(this)
            input.setText(value.orEmpty())
            layout.addView(input)
            return input
        }
        val cookie = field("Cookie", config.headers?.entries?.firstOrNull { it.key.equals("Cookie", true) }?.value)
        val referer = field("Referer", config.headers?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value)
        val userAgent = field("User-Agent", config.userAgent ?: config.headers?.entries?.firstOrNull { it.key.equals("User-Agent", true) }?.value)
        val custom = field("Custom headers (Name: value, one per line)", config.headers
            ?.filterKeys { !it.equals("Cookie", true) && !it.equals("Referer", true) && !it.equals("User-Agent", true) }
            ?.entries?.joinToString("\n") { "${it.key}: ${it.value}" })
        val page = field("Download page / Referer URL", config.downloadPage)
        AlertDialog.Builder(this)
            .setTitle(row.name)
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val headers = linkedMapOf<String, String>()
                cookie.text.toString().trim().takeIf { it.isNotEmpty() }?.let { headers["Cookie"] = it }
                referer.text.toString().trim().takeIf { it.isNotEmpty() }?.let { headers["Referer"] = it }
                userAgent.text.toString().trim().takeIf { it.isNotEmpty() }?.let { headers["User-Agent"] = it }
                custom.text.toString().lineSequence().forEach { line ->
                    val cut = line.indexOf(':')
                    if (cut > 0) {
                        val key = line.take(cut).trim()
                        val value = line.drop(cut + 1).trim()
                        if (key.isNotEmpty() && value.isNotEmpty()) headers[key] = value
                    }
                }
                lifecycleScope.launch {
                    EngineRepo.updateRequestConfig(
                        row.id,
                        headers.ifEmpty { null },
                        userAgent.text.toString().trim().ifEmpty { null },
                        page.text.toString().trim().ifEmpty { null },
                    )
                    render()
                }
                Toast.makeText(this, "Request headers saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPageGrabDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        val pattern = EditText(this).apply { hint = "Filename/URL regex, optional (episode|movie)" }
        val extensions = EditText(this).apply { hint = "Extensions, optional (mp4, mkv, mp3)" }
        layout.addView(TextView(this).apply { text = "Filename or URL pattern" })
        layout.addView(pattern)
        layout.addView(TextView(this).apply { text = "File extensions" })
        layout.addView(extensions)
        AlertDialog.Builder(this)
            .setTitle("Grab links from this page")
            .setView(layout)
            .setPositiveButton("Find and queue") { _, _ ->
                val tab = TabManager.current()
                val pageUrl = tab?.url.orEmpty()
                val js = "JSON.stringify(Array.from(document.querySelectorAll('a,source,video,audio,iframe')).map(function(e){return {u:e.href||e.src||'',n:e.getAttribute('download')||e.getAttribute('title')||''};}).filter(function(x){return x.u.indexOf('http')===0;}))"
                tab?.webView?.evaluateJavascript(js) { raw ->
                    val result = runCatching {
                        val value = org.json.JSONTokener(raw ?: "[]").nextValue()
                        when (value) {
                            is JSONArray -> value
                            is String -> JSONArray(value)
                            else -> JSONArray()
                        }
                    }.getOrDefault(JSONArray())
                    val rx = runCatching { Regex(pattern.text.toString(), RegexOption.IGNORE_CASE) }.getOrNull()
                    val exts = extensions.text.toString().lowercase().split(',', ' ', ';')
                        .map { it.trim().removePrefix(".") }.filter { it.isNotEmpty() }.toSet()
                    val urls = LinkedHashSet<String>()
                    for (i in 0 until result.length()) {
                        val item = result.optJSONObject(i) ?: continue
                        val url = item.optString("u")
                        if (url.isBlank()) continue
                        val name = item.optString("n").ifBlank { url }
                        val matchesPattern = rx?.containsMatchIn(url) == true || rx?.containsMatchIn(name) == true || rx == null
                        val matchesExt = exts.isEmpty() || exts.any { url.substringBefore('?').substringBefore('#').endsWith(".$it", true) }
                        if (matchesPattern && matchesExt) urls += url
                    }
                    lifecycleScope.launch {
                        var added = 0
                        urls.forEach { u ->
                            runCatching {
                                EngineRepo.addAndStart(
                                    u,
                                    downloadPage = pageUrl,
                                    headers = EngineRepo.webHeaders(pageUrl, u),
                                )
                                added++
                            }
                        }
                        Toast.makeText(this@MainActivity, "Queued $added matching links", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showConnectionDialog(row: Row) {
        val options = arrayOf("Auto", "1 connection", "2 connections", "4 connections", "8 connections", "16 connections", "32 connections")
        val values = arrayOf<Int?>(null, 1, 2, 4, 8, 16, 32)
        val current = values.indexOfFirst { it == row.conns }.let { if (it == -1) 0 else it }
        AlertDialog.Builder(this)
            .setTitle(row.name)
            .setSingleChoiceItems(options, current) { dialog, which ->
                lifecycleScope.launch { EngineRepo.applyConnections(row.id, values[which]) }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ================= polling / status strip =================

    private fun startPolling() {
        lifecycleScope.launch {
            while (true) {
                render()
                delay(2000)
            }
        }
    }

    /** Windowed speed: (newest bytes - oldest bytes) / (newest t - oldest t) over ≤4 samples. */
    private fun windowedSpeed(id: Long, bytes: Long, now: Long): Long {
        val w = speedWindows.getOrPut(id) { ArrayDeque() }
        if (w.isNotEmpty() && bytes < w.last().first) w.clear()
        w.addLast(bytes to now)
        while (w.size > 4) w.removeFirst()
        if (w.size < 2) return 0L
        val first = w.first()
        val last = w.last()
        val dt = (last.second - first.second).coerceAtLeast(1)
        return if (last.first >= first.first) (last.first - first.first) * 1000 / dt else 0L
    }

    private suspend fun render() {
        val now = System.currentTimeMillis()
        val items = runCatching { EngineRepo.snapshot() }.getOrDefault(emptyList())
        val seen = HashSet<Long>()
        var globalSpeed = 0L
        val rows = items.map { item ->
            seen.add(item.id)
            val bytes = EngineRepo.downloadedBytes(item.id)
            val speed = if (item.status == DownloadStatus.Downloading) {
                windowedSpeed(item.id, bytes, now)
            } else {
                speedWindows.remove(item.id)
                0L
            }
            globalSpeed += speed
            val parts = EngineRepo.partStats(item.id)
            if (item.status == DownloadStatus.Downloading) {
                val newN = AdaptiveScheduler.tick(
                    id = item.id,
                    link = item.link,
                    usefulDownloadedBytes = bytes,
                    contentLength = item.contentLength,
                    activeParts = parts.active,
                    rangeVerified = EngineRepo.rangeVerified(item.id),
                    manualMode = AdaptiveScheduler.isManual(item.id) || AdaptiveScheduler.isManualHost(item.link),
                    speedBps = speed,
                    partCount = parts.total,
                )
                if (newN != null) {
                    runCatching {
                        EngineRepo.manager.updateDownloadItem(item.id, null) { it ->
                            (it as? ir.amirab.downloader.downloaditem.IDownloadItem)
                                ?.preferredConnectionCount = newN
                        }
                    }.onFailure {
                        AdaptiveScheduler.adjustmentRejected(item.id)
                    }
                }
            } else {
                if (item.status == DownloadStatus.Completed) {
                    AdaptiveScheduler.drop(item.id)
                } else {
                    AdaptiveScheduler.release(item.id)
                }
            }
            Row(
                id = item.id,
                name = item.name,
                status = item.status,
                downloaded = bytes,
                total = item.contentLength,
                speedBps = speed,
                parts = parts.total,
                activeParts = parts.active,
                conns = item.preferredConnectionCount,
                error = if (item.status == DownloadStatus.Error) EngineRepo.errorText(item.id) else null,
                statusMessage = EngineRepo.retryStatus(item.id),
                isStreamMode = (item as? ir.amirab.downloader.downloaditem.http.HttpDownloadItem)
                    ?.forceSingleStream ?: false,
                partPercents = EngineRepo.partPercents(item.id),
                integrityChecked = MediaIntegrity.integrityVerified(item.id),
            )
        }.toMutableList()
        StreamJobRegistry.snapshot().forEach { job ->
            rows += Row(
                id = job.id,
                name = job.name,
                status = job.status,
                downloaded = job.progressPercent?.toLong() ?: 0L,
                total = -1L,
                speedBps = 0L,
                parts = 0,
                activeParts = 0,
                conns = null,
                error = if (job.status == DownloadStatus.Error) job.message else null,
                isStreamMode = true,
                statusMessage = job.message,
                progressPercent = job.progressPercent,
                integrityChecked = job.status == DownloadStatus.Completed &&
                    job.message.contains("integrity", ignoreCase = true),
            )
        }
        speedWindows.keys.retainAll(seen)

        // row order: Downloading first, then QUEUED in start order (next at top —
        // so dragging up = starts sooner), then Paused/Error/Completed.
        val qpos = DownloadQueue.queuedIds().withIndex().associate { (i, id) -> id to i }
        val sorted = rows.sortedWith(
            compareBy<Row> {
                when (it.status) {
                    DownloadStatus.Downloading -> 0
                    DownloadStatus.Added -> 1
                    DownloadStatus.Paused -> 2
                    DownloadStatus.Error -> 3
                    DownloadStatus.Completed -> 4
                    else -> 5
                }
            }.thenBy { if (it.status == DownloadStatus.Added) qpos[it.id] ?: 999 else 0 }
                .thenByDescending { it.id }
        )
        // REFINED Phase 3: filter chips + search narrow the visible list.
        val display = sorted.filter { row ->
            val statusOk = when (dlFilterKey) {
                "DOWNLOADING" -> row.status == DownloadStatus.Downloading
                "QUEUED" -> row.status == DownloadStatus.Added
                "PAUSED" -> row.status == DownloadStatus.Paused
                "ERROR" -> row.status == DownloadStatus.Error
                "DONE" -> row.status == DownloadStatus.Completed
                else -> true
            }
            val queryOk = dlQuery.isEmpty() || row.name.contains(dlQuery, ignoreCase = true)
            statusOk && queryOk
        }
        // SpeedPass2 B3: downloads panel hidden => skip adapter/chips/path
        // work entirely; the status strip below still updates every poll.
        val dlPanelVisible = downloadsPanel.visibility == View.VISIBLE
        if (!isDragging && dlPanelVisible) adapter.submit(display)

        // status strip (item 18: live speed + sparkline, honest numbers)
        lastGlobalSpeed = globalSpeed
        stripSpeed.text = humanBytes(globalSpeed) + "/s"
        stripGraph.addSample(globalSpeed.toFloat())
        val active = rows.count { it.status == DownloadStatus.Downloading }
        val queued = rows.count { it.status == DownloadStatus.Added }
        stripInfo.text = "$active dl · $queued queued"
        // REFINED Phase 3: chip counts + totals follow the real list.
        val doneCount = rows.count { it.status == DownloadStatus.Completed }
        val pausedCount = rows.count { it.status == DownloadStatus.Paused }
        val errorCount = rows.count { it.status == DownloadStatus.Error }
        if (dlPanelVisible) {
            chipViews["ALL"]?.text = "All ${rows.size}"
            chipViews["DOWNLOADING"]?.text = "Downloading $active"
            chipViews["QUEUED"]?.text = "Queued $queued"
            chipViews["PAUSED"]?.text = "Paused $pausedCount"
            chipViews["ERROR"]?.text = "Errors $errorCount"
            chipViews["DONE"]?.text = "Done $doneCount"
        }
        if (dlPanelVisible) runCatching {
            findViewById<TextView>(R.id.dlTotals).text =
                "$active active · $queued queued · $doneCount done"
        }
        activeDlCount = active
        if (::modeToggle.isInitialized && browserPanel.visibility == View.VISIBLE) styleNav()

        if (dlPanelVisible) {
        EngineRepo.refreshTargetDir()
        val usingPublic = EngineRepo.usingPublicDir
        pathText.text = if (usingPublic) {
            "Saving to: ${EngineRepo.targetDir.absolutePath}"
        } else {
            "Saving to: ${EngineRepo.targetDir.absolutePath} (limited access)"
        }
        grantButton.visibility = if (usingPublic) Button.GONE else Button.VISIBLE
        } // SpeedPass2 B3 dlPanelVisible
    }

    private fun humanBytes(v: Long): String {
        if (v <= 0) return "0 B"
        val kb = 1024.0
        return when {
            v >= kb * kb * kb -> "%.2f GB".format(v / (kb * kb * kb))
            v >= kb * kb -> "%.1f MB".format(v / (kb * kb))
            v >= kb -> "%.0f KB".format(v / kb)
            else -> "$v B"
        }
    }

    // ================= misc =================

    override fun onPause() {
        TabManager.pauseActive() // SpeedPass2 B1: freeze rendering in background
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        StartupLog.mark(this, "ui resumed") // SpeedPass3 breadcrumb
        TabManager.resumeActive() // SpeedPass2 B1
        EngineRepo.refreshTargetDir()
        checkClipboard()
    }

    /** Item 15: clipboard link suggestion. */
    private fun checkClipboard() {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: return
            val urls = EngineRepo.extractUrls(text)
            if (urls.isEmpty()) return
            if (urls[0] == lastClipboardUrl) return
            lastClipboardUrl = urls[0]
            AlertDialog.Builder(this)
                .setTitle("Link found in clipboard")
                .setMessage(urls.joinToString("\n").take(300))
                .setPositiveButton("Download") { _, _ ->
                    val streamMode = findViewById<CheckBox>(R.id.streamModeCheck).isChecked
                    lifecycleScope.launch {
                        urls.forEach { u ->
                            runCatching { EngineRepo.addAndStart(u, streamMode = streamMode) }
                        }
                        Toast.makeText(this@MainActivity, "Queued ${urls.size} links", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Dismiss", null)
                .show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        // v0.23.2: VIEW links (Stremio "open with DMPro") arrive here when the
        // app is already running — they were silently dropped before
        runCatching { handleViewIntent(intent) }
        if (intent?.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank()) {
                showDownloads()
                urlInput.setText(text.trim())
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }
    }
}




