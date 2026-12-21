package com.dmpro.app

import android.content.Context
import com.dmpro.app.adblock.BlockDecision
import com.dmpro.app.adblock.ProtectionMode
import java.io.ByteArrayOutputStream

/**
 * Network-request ad/tracker blocking (TurboDM handoff §5a).
 *  - 275K-domain list stored as ONE compact byte[] (UTF-8, NUL-separated)
 *    with IntArray offsets + binary search. NOT a HashSet — that cost
 *    50-60 MB heap on-device and caused OOM (measured).
 *  - tiny safety-net regexes for first-party banner URLs
 *  - @@ allow-hosts (exact/prefix) override blocking
 */
object AdBlockEngine {

    private var data = ByteArray(0)      // NUL-separated sorted domains
    private var offsets = IntArray(0)    // start index of each entry
    private var lengths = IntArray(0)
    private var allowHosts = HashSet<String>()

    @Volatile private var loaded = false
    @Volatile private var failed = false
    private val loadLock = Any()

    @Volatile var blockedCount = 0L
        private set
    private val log = ArrayDeque<String>()

    private val safetyNet = listOf(
        Regex("(?i)[/?&._-](adserver|advert|adserv|banner|banners|popunder|popup-ads|pop-ads)([/?&._-]|$)"),
        Regex("(?i)[/?&._-](ads|ad)([/?&._-]|$)[^/?&._-]*\\.(gif|jpg|jpeg|png|webp|mp4|html|js)([?&#]|$)"),
        Regex("(?i)(casino|gambling|satta|bet365|olympus|scatter|sweetbonanza|plinko|tiranga|daman|91club|bigmumbai|goagames)[^a-z]*([/?&._-]|$)"),
    )

    /** dirt-cheap spam TLDs — third-party subresources on these are almost
     *  always ad/redirect CDNs (rotating throwaway domains). Main frame exempt. */
    private val suspectTlds = listOf(
        ".click", ".top", ".xyz", ".icu", ".buzz", ".club", ".monster", ".cfd",
        ".rest", ".quest", ".hair", ".mom", ".cyou", ".sbs", ".bond", ".site",
    )

    fun load(context: Context) {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            runCatching {
                // ONE decompressed byte[] (~6 MB) — no String list (that cost
                // ~40 MB transient heap and can get apps killed on MIUI).
                // The asset was written by `LC_ALL=C sort` = byte-lexicographic,
                // which is exactly binary-search order — no sort needed here.
                val bytes = context.applicationContext.assets
                    .open("adblock/domains.txt").use { input ->
                    val bos = ByteArrayOutputStream(6 shl 20)
                    input.copyTo(bos)
                    bos.toByteArray()
                }
                var count = 0
                for (b in bytes) if (b == NL) count++
                val offs = IntArray(count + 1)
                val lens = IntArray(count + 1)
                var n = 0
                var start = 0
                for (i in bytes.indices) {
                    if (bytes[i] == NL || bytes[i] == CR) {
                        if (i > start) {
                            offs[n] = start
                            lens[n] = i - start
                            n++
                        }
                        bytes[i] = 0 // in-place NUL separator
                        start = i + 1
                    }
                }
                if (bytes.size > start) {
                    offs[n] = start
                    lens[n] = bytes.size - start
                    n++
                }
                data = bytes
                offsets = if (n == offs.size) offs else offs.copyOf(n)
                lengths = if (n == lens.size) lens else lens.copyOf(n)
                loaded = true
                failed = false
            }
            if (!loaded) {
                data = ByteArray(0)
                offsets = IntArray(0)
                lengths = IntArray(0)
                failed = true
            }
        }
        runCatching {
            context.applicationContext.assets.open("adblock/allow-hosts.txt")
                .bufferedReader().use { r ->
                    r.forEachLine { l -> l.trim().lowercase().let { if (it.isNotEmpty()) allowHosts.add(it) } }
                }
        }
    }

    private val NL = '\n'.code.toByte()
    private val CR = '\r'.code.toByte()

    fun isLoaded(): Boolean = loaded
    fun isFailed(): Boolean = failed

    /** v0.23.1: segment-anchored ad paths only ("/ads/x.js", "advert…"),
     *  NOT innocent filenames like "loading-ad.js" (the site's own script). */
    private val adSegmentRe =
        Regex("(?i)(^|/)(ads?|advert[a-z]*|adserver|popunder|prebid|adframe|doubleclick)([._/?#-]|$)")

    /**
     * The "never break the page the user opened" gate. true = ALLOW this
     * request no matter what any list or engine says. Covers all layers:
     *  1) Cloudflare challenge machinery always loads (v0.22 guarantee)
     *  2) stylesheets + fonts are never blocked (lost ad-CSS is cheap;
     *     a broken layout is not)
     *  3) all other requests are evaluated by the filter engines. The old
     *     main-frame/first-party bypass was too broad and hid first-party ads.
     */
    fun firstPartyPass(
        url: String,
        pageHost: String?,
        isMainFrame: Boolean,
        resourceType: String? = null,
    ): Boolean {
        val lu = url.lowercase()
        if (lu.contains("cdn-cgi/challenge") || lu.contains("challenges.cloudflare.com")) return true
        val t = resourceType?.lowercase() ?: ""
        if (t == "stylesheet" || t == "style" || t == "font" || t == "font_resource") return true
        return false
    }

    private fun sameSite(a: String, b: String): Boolean {
        val x = a.removePrefix("www.")
        val y = b.removePrefix("www.")
        return x == y || x.endsWith(".$y") || y.endsWith(".$x")
    }

    /** Legacy helper retained for callers that only need a visible log entry. */
    fun noteBlocked(u: String) {
        synchronized(log) {
            log.addFirst(u.take(110))
            while (log.size > 40) log.removeLast()
        }
    }

    /** Return a policy decision without mutating the shared blocked counter. */
    fun decide(
        url: String,
        pageHost: String?,
        isMainFrame: Boolean,
        resourceType: String? = null,
        mode: ProtectionMode = ProtectionMode.MID,
    ): BlockDecision {
        if (firstPartyPass(url, pageHost, isMainFrame, resourceType)) {
            return BlockDecision(false, "trusted", "challenge")
        }
        val host = runCatching {
            java.net.URI(url).host?.lowercase()
        }.getOrNull() ?: return BlockDecision(false, "url", "no-host")
        if (isAllowed(host)) return BlockDecision(false, "allowlist", "host")

        if (loaded && hostInList(host)) {
            return BlockDecision(true, "domain-list", "known ad or tracker host")
        }

        if (mode.atLeast(ProtectionMode.MID) && safetyNet.any { it.containsMatchIn(url) }) {
            return BlockDecision(true, "heuristic", "advertising URL pattern")
        }
        if (mode.atLeast(ProtectionMode.AGGRESSIVE) && !isMainFrame &&
            suspectTlds.any { host.endsWith(it) }
        ) {
            return BlockDecision(true, "heuristic", "suspect advertising domain")
        }
        return BlockDecision(false, "engine", "no match")
    }

    /** True if this request should be blocked. */
    fun shouldBlock(
        url: String,
        pageHost: String?,
        isMainFrame: Boolean,
        resourceType: String? = null,
        mode: ProtectionMode = ProtectionMode.MID,
    ): Boolean = decide(url, pageHost, isMainFrame, resourceType, mode).blocked

    private fun isAllowed(host: String): Boolean {
        if (allowHosts.isEmpty()) return false
        var candidate = host
        while (true) {
            if (allowHosts.contains(candidate)) return true
            val dot = candidate.indexOf('.')
            if (dot < 0) return false
            candidate = candidate.substring(dot + 1)
        }
    }

    /** suffix walk: "x.doubleclick.net" matches list entry "doubleclick.net" */
    private fun hostInList(host: String): Boolean {
        var candidate = host
        while (true) {
            if (binarySearch(candidate)) return true
            val dot = candidate.indexOf('.')
            if (dot < 0) return false
            candidate = candidate.substring(dot + 1)
        }
    }

    private fun binarySearch(host: String): Boolean {
        val target = host.lowercase().toByteArray(Charsets.UTF_8)
        var lo = 0
        var hi = offsets.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = compareEntry(mid, target)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return true
            }
        }
        return false
    }

    private fun compareEntry(i: Int, target: ByteArray): Int {
        val off = offsets[i]
        val len = lengths[i]
        val n = if (len < target.size) len else target.size
        for (k in 0 until n) {
            val a = data[off + k].toInt() and 0xFF
            val b = target[k].toInt() and 0xFF
            if (a != b) return a - b
        }
        return len - target.size
    }

    fun logLines(): List<String> = synchronized(log) { log.toList() }

    fun resetStats() {
        blockedCount = 0
        synchronized(log) { log.clear() }
    }
}




