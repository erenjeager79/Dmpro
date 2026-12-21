package com.dmpro.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Phase B — media capture ("like 1DM+"): finds downloadable video/audio/file
 * links on the page and feeds the engine with the browser session (cookies +
 * referer + UA) so gated hosts accept the request.
 *
 * Priority order (the "better plan"): 1) what the site itself hands us
 * (DownloadListener / Content-Disposition), 2) DOM links + video elements +
 * fetch/XHR probes (TurboScripts.MEDIA_JS), 3) network sniffing. Classification
 * follows mrowser (MIT): manifest > plain file, segments told apart from whole
 * files by filename. No GPL code here.
 */
object MediaCapture {

    enum class Kind { FILE, HLS, DASH }
    enum class MediaType { VIDEO, AUDIO, OTHER }

    data class Candidate(
        val url: String,
        val kind: Kind,
        val label: String,
        val pageUrl: String,
        val size: Long = -1L,
        val mimeType: String = "",
        val seenAt: Long = System.currentTimeMillis(),
        val headers: Map<String, String> = emptyMap(),
        val quality: String = "",
        val track: String = "",
        val sourceHint: String = "",
        val groupKey: String = "",
        val isMaster: Boolean = false,
        val title: String = "",
        val durationSec: Long = -1L,
    )

    /** Invoked on the main thread whenever the candidate list changes. */
    var onChanged: (() -> Unit)? = null

    private lateinit var appContext: Context
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val MAX_CANDIDATES = 512
    private val byTab =
        ConcurrentHashMap<Int, MutableMap<String, Candidate>>()

    private val mediaExtRe = Regex(
        "(?i)[.](mp4|mkv|webm|avi|mov|m4v|flv|wmv|ogv|3gp|mp3|m4a|aac|flac|wav|ogg|opus|zip|rar|7z|iso|apk)([?#]|\$)"
    )
    // Fragment-segment detection lives in MediaIdentity.isSegment (pure,
    // unit-tested); isLikelySegment below delegates to it.
    private val dispositionNameRe = Regex("(?i)filename[*]?=[^;,]+")

    fun isLikelySegment(url: String): Boolean = MediaIdentity.isSegment(url)

    fun streamGroup(url: String, kind: Kind): String {
        val uri = runCatching { URI(url) }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        val path = uri?.path.orEmpty().lowercase()
        return host + "|" + path + "|" + kind.name
    }

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    // ---------- classification + registry ----------

    /** YouTube (and clones) stream via extension-less videoplayback URLs. */
    fun isYouTubeStream(url: String): Boolean = MediaIdentity.isYouTubeStream(url)

    private fun ytKey(url: String): String? = MediaIdentity.ytIdentity(url)
    private fun hlsFamily(c: Candidate): String {
        val uri = runCatching { java.net.URI(c.url) }.getOrNull()
        val parent = uri?.path.orEmpty().substringBeforeLast('/', "")
        return (c.pageUrl.ifBlank { uri?.host.orEmpty() } + "|" + parent).lowercase()
    }

    private fun candidateIdentity(c: Candidate): String = MediaIdentity.identity(c.url)
    private fun ytCandidate(url: String): Candidate {
        val mime = MediaIdentity.ytMime(url)
        return Candidate(
            url, Kind.FILE, MediaIdentity.ytLabel(MediaIdentity.ytItag(url), mime),
            pageUrl = "", size = MediaIdentity.ytSize(url), mimeType = mime,
        )
    }

    fun classify(
        url: String,
        trusted: Boolean = false,
        mimeType: String = "",
    ): Kind? {
        val u = url.lowercase()
        val mime = mimeType.lowercase()
        if (".m3u8" in u || "mpegurl" in mime) return Kind.HLS
        if (".mpd" in u || "dash+xml" in mime) return Kind.DASH
        if (isYouTubeStream(url)) return Kind.FILE
        if (isLikelySegment(url)) return null
        // A <video> element, media request, or player API TOLD us this is media.
        // Trust it even without a file extension (token endpoints and CDN links).
        if (trusted) return Kind.FILE
        return if (mediaExtRe.containsMatchIn(url)) Kind.FILE else null
    }

    fun observe(
        tabId: Int,
        url: String,
        hint: String = "",
        trusted: Int = 0,
        pageUrl: String = "",
        mimeType: String = "",
        headers: Map<String, String> = emptyMap(),
        title: String = "",
        durationSec: Long = -1L,
    ) {
        if (tabId < 0 || url.length > 4096 || !url.startsWith("http")) return
        // YouTube/adaptive streams: many segment requests share one itag -
        // keep ONE candidate per quality, or the list fills with duplicates.
        val yk = ytKey(url)
        if (yk != null) {
            // Keep the newest signed URL for this quality. Tokens rotate often,
            // so replacing the old candidate is safer than keeping its first URL.
            val base = ytCandidate(url)
            offer(
                tabId,
                base.copy(
                    pageUrl = pageUrl,
                    mimeType = mimeType.ifBlank { base.mimeType },
                    headers = headers,
                    title = title,
                    durationSec = durationSec,
                )
            )
            return
        }
        val kind = classify(url, trusted != 0, mimeType) ?: return
        val label = mediaLabel(url, hint, mimeType, kind)
        offer(
            tabId,
            Candidate(
                url = url,
                kind = kind,
                label = label,
                pageUrl = pageUrl,
                mimeType = mimeType,
                headers = headers,
                title = title,
                durationSec = durationSec,
            )
        )
    }

    fun offer(tabId: Int, raw: Candidate) {
        if (tabId < 0 || isLikelySegment(raw.url)) return
        val c = raw.copy(
            groupKey = raw.groupKey.ifBlank { streamGroup(raw.url, raw.kind) },
            label = raw.label.trim().ifBlank {
                mediaLabel(raw.url, raw.sourceHint, raw.mimeType, raw.kind)
            },
        )
        val map = byTab.getOrPut(tabId) {
            Collections.synchronizedMap(LinkedHashMap())
        }
        synchronized(map) {
            // Master playlists are the user-facing stream. Different signed
            // query strings for the same master URL must not create duplicate rows.
            val key = if (c.kind == Kind.HLS && c.isMaster) {
                "master|" + streamGroup(c.url, c.kind)
            } else {
                candidateIdentity(c)
            }
            if (map.size >= MAX_CANDIDATES && !map.containsKey(key)) {
                val stale = map.entries.firstOrNull { !isYouTubeStream(it.value.url) }?.key
                if (stale != null) map.remove(stale) else return
            }
            // SniffPass1 F-03: identical specific label + kind + type means
            // the same stream whose signed URL churned past identity (the
            // on-device duplicate rows). Keep the newest URL only. Generic
            // placeholder labels are exempt (multi-video pages, R-3).
            if (!MediaIdentity.isGenericLabel(c.label)) {
                val typeNow = mediaType(c)
                val dupes = map.entries.filter { (k, e) ->
                    k != key && e.kind == c.kind &&
                        e.label.equals(c.label, ignoreCase = true) &&
                        mediaType(e) == typeNow &&
                        (e.size == c.size || e.size < 0L || c.size < 0L)
                }.map { it.key }
                dupes.forEach { map.remove(it) }
            }
            map[key] = c
        }
        main.post { onChanged?.invoke() }
    }

    fun clearTab(tabId: Int) {
        if (tabId < 0) return
        if (byTab.remove(tabId) != null) main.post { onChanged?.invoke() }
    }

    fun forTab(tabId: Int): List<Candidate> {
        val map = byTab[tabId] ?: return emptyList()
        synchronized(map) {
            val all = map.values.toList()
            val masters = all.filter { it.kind == Kind.HLS && it.isMaster }
            // A master playlist is the complete stream. Its child media
            // playlists/variants are implementation details, not separate videos.
            val visible = all.filter { candidate ->
                candidate.kind != Kind.HLS ||
                    candidate.isMaster ||
                    masters.none { master -> hlsFamily(master) == hlsFamily(candidate) }
            }
            val pageTitle = tabTitle(tabId)
            return visible.sortedWith(
                compareByDescending<Candidate> { candidatePriority(it) }
                    .thenByDescending { it.size }
                    .thenByDescending { it.seenAt }
            ).map { c ->
                val titled = if (c.title.isBlank() && pageTitle.isNotBlank()) {
                    c.copy(title = pageTitle)
                } else {
                    c
                }
                titled.copy(
                    label = MediaIdentity.displayLabel(titled.title, titled.label)
                )
            }
        }
    }

    /** Live page title for naming ("" when unknown / still "New tab"). */
    fun tabTitle(tabId: Int): String {
        if (tabId < 0) return ""
        val t = TabManager.all().firstOrNull { it.id == tabId }?.title.orEmpty()
        return if (t.isBlank() || t == "New tab") "" else t
    }

    fun typeWord(candidate: Candidate): String = MediaIdentity.typeWord(
        candidate.kind.name, candidate.mimeType, candidate.label, candidate.url
    )

    /** Candidate quality, normalised: raw "1280x720" becomes "720p" (F-06). */
    fun qualityOf(candidate: Candidate): String {
        val q = candidate.quality.trim()
        if (q.isNotBlank()) return MediaIdentity.qualityFromWxH(q).ifBlank { q }
        return MediaIdentity.qualityFromWxH(candidate.label, candidate.url)
    }

    /** HLS variants hidden behind a master (F-11), best quality first. */
    fun hlsVariants(tabId: Int, master: Candidate): List<Candidate> {
        val map = byTab[tabId] ?: return emptyList()
        val pageTitle = tabTitle(tabId)
        synchronized(map) {
            return map.values
                .filter {
                    it.kind == Kind.HLS && !it.isMaster &&
                        hlsFamily(it) == hlsFamily(master)
                }
                .sortedByDescending { variantRank(it) }
                .map { v ->
                    val titled = if (v.title.isBlank() && pageTitle.isNotBlank()) {
                        v.copy(title = pageTitle)
                    } else {
                        v
                    }
                    titled.copy(
                        label = MediaIdentity.displayLabel(titled.title, titled.label)
                    )
                }
        }
    }

    private fun variantRank(v: Candidate): Int {
        val h = MediaIdentity.heightOfWxH(v.quality)
        if (h > 0) return h
        return Regex("([0-9]+)").find(v.quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun candidatePriority(candidate: Candidate): Int {
        val manifest = candidate.kind == Kind.HLS || candidate.kind == Kind.DASH
        return when {
            manifest && candidate.isMaster -> 100
            manifest -> 85
            mediaType(candidate) == MediaType.AUDIO && candidate.label.contains("with sound") -> 80
            mediaType(candidate) == MediaType.VIDEO -> 70
            candidate.size > 0 -> 60
            else -> 50
        }
    }

    fun mediaType(candidate: Candidate): MediaType =
        when (MediaIdentity.mediaTypeOf(candidate.mimeType, candidate.label, candidate.url)) {
            "AUDIO" -> MediaType.AUDIO
            "VIDEO" -> MediaType.VIDEO
            else -> MediaType.OTHER
        }

    /** Best pick: a stream if one exists, else the most file-like candidate. */
    fun best(tabId: Int): Candidate? {
        val list = forTab(tabId)
        return list.firstOrNull { (it.kind == Kind.HLS || it.kind == Kind.DASH) && it.isMaster }
            ?: list.firstOrNull { it.kind == Kind.HLS }
            ?: list.firstOrNull { it.kind == Kind.DASH }
            ?: list.firstOrNull { it.kind == Kind.FILE && it.label.contains("with sound") }
            ?: list.firstOrNull { it.kind == Kind.FILE && it.size > 0 }
            ?: list.firstOrNull { it.kind == Kind.FILE }
            ?: list.firstOrNull()
    }

    // ---------- layer 1: the site's own download button ----------

    /**
     * DownloadListener hook — the site handed us a download (Content-Disposition
     * or a:download). This IS the one tap: start it immediately with the browser
     * session attached, and also register it as a candidate for re-downloads.
     */
    fun onSiteDownload(
        tabId: Int,
        url: String,
        contentDisposition: String?,
        mime: String?,
        contentLength: Long,
        pageUrl: String?,
        userAgent: String? = null,
    ) {
        if (!url.startsWith("http")) return // blob:/data: handled by the caller
        val name = dispositionNameRe.find(contentDisposition ?: "")
            ?.value?.substringAfter('=')?.trim()?.trim('"')
            ?: labelFromUrl(url)
        val kind = classify(url, mimeType = mime.orEmpty()) ?: Kind.FILE
        val c = Candidate(
            url = url,
            kind = kind,
            label = name,
            pageUrl = pageUrl ?: "",
            size = contentLength,
            mimeType = mime.orEmpty(),
            headers = userAgent?.let { mapOf("User-Agent" to it) } ?: emptyMap(),
        )
        offer(tabId, c)
        toast("Downloading: " + name.take(60))
        download(tabId, c)
    }

    // ---------- the actual download ----------

    fun sameResource(a: Candidate, b: Candidate): Boolean {
        return candidateIdentity(a) == candidateIdentity(b) ||
            (a.kind == b.kind && a.label.equals(b.label, ignoreCase = true))
    }

    private suspend fun refreshCandidate(
        tabId: Int,
        old: Candidate,
    ): EngineRepo.RefreshedDownload? {
        val startedAt = System.currentTimeMillis()
        val tab = TabManager.all().firstOrNull { it.id == tabId } ?: return null
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            tab.webView.reload()
        }
        kotlinx.coroutines.delay(7000)
        val fresh = forTab(tabId).firstOrNull {
            sameResource(old, it) && it.url != old.url && it.seenAt >= startedAt
        } ?: return null
        return EngineRepo.RefreshedDownload(
            url = fresh.url,
            headers = EngineRepo.webHeaders(
                fresh.pageUrl.ifBlank { old.pageUrl }.ifBlank { fresh.url },
                fresh.url,
            ).toMutableMap().apply { putAll(fresh.headers) },
            downloadPage = fresh.pageUrl.ifBlank { old.pageUrl },
        )
    }

    private fun installBrowserRefresh(tabId: Int, old: Candidate, id: Long) {
        if (id < 0) return
        EngineRepo.installRefreshProvider(id) { refreshCandidate(tabId, old) }
    }

    fun download(tabId: Int, c: Candidate) {
        scope.launch {
            runCatching {
                // SniffPass1: compose the titled display label once. Idempotent
                // for sheet candidates (already composed by forTab).
                val named = c.copy(
                    label = MediaIdentity.displayLabel(
                        c.title.ifBlank { tabTitle(tabId) }, c.label
                    )
                )
                val headers = EngineRepo.webHeaders(
                    named.pageUrl.ifBlank { named.url },
                    named.url,
                ).toMutableMap().apply { putAll(named.headers) }
                when (named.kind) {
                    Kind.FILE -> downloadFile(tabId, named, headers)
                    Kind.HLS -> {
                        val (target, ext) = resolveHls(named.url, headers)
                        val name = MediaIdentity.stripMediaExt(named.label) + ext
                        EngineRepo.addHlsAndStart(target, name, headers)
                    }
                    Kind.DASH -> {
                        val id = EngineRepo.addAndStart(
                            named.url,
                            preferredName = MediaIdentity.fileNameFor(
                                named.title, named.label, named.mimeType, named.url
                            ),
                            streamMode = true,
                            headers = headers,
                            downloadPage = named.pageUrl,
                        )
                        installBrowserRefresh(tabId, named, id)
                    }
                }
            }.onFailure {
                main.post {
                    toast("Download not started: " + (it.message ?: it.javaClass.simpleName))
                }
            }
        }
    }

    /** FILE handoff (F-09/F-12): video-only streams auto-pair with the best
     *  audio candidate on the page and merge via DashMerge (the plugin flow);
     *  with no audio candidate they download single with an honest warning. */
    private suspend fun downloadFile(
        tabId: Int,
        named: Candidate,
        headers: Map<String, String>,
    ) {
        val fileName = MediaIdentity.fileNameFor(
            named.title, named.label, named.mimeType, named.url
        )
        if (MediaIdentity.isVideoOnlyLabel(named.label)) {
            val audio = forTab(tabId).firstOrNull {
                it.kind == Kind.FILE && MediaIdentity.isAudioOnlyLabel(it.label)
            }
            if (audio != null) {
                val base = MediaIdentity.stripMediaExt(named.label)
                val vExt = MediaIdentity.extForMime(named.mimeType)
                    .ifBlank { MediaIdentity.extOfUrl(named.url) }.ifBlank { "mp4" }
                val aExt = MediaIdentity.extForMime(audio.mimeType)
                    .ifBlank { MediaIdentity.extOfUrl(audio.url) }.ifBlank { "m4a" }
                val outExt = when {
                    vExt == "webm" && (aExt == "webm" || aExt == "weba") -> "webm"
                    vExt == "mp4" && (aExt == "m4a" || aExt == "mp4") -> "mp4"
                    else -> "mkv"
                }
                val outName = "$base.$outExt"
                val vid = EngineRepo.addAndStart(
                    named.url,
                    preferredName = "$base.video-part.$vExt",
                    headers = headers,
                    downloadPage = named.pageUrl,
                )
                val audioHeaders = EngineRepo.webHeaders(
                    audio.pageUrl.ifBlank { audio.url }, audio.url,
                ).toMutableMap().apply { putAll(audio.headers) }
                val aid = EngineRepo.addAndStart(
                    audio.url,
                    preferredName = "$base.audio-part.$aExt",
                    headers = audioHeaders,
                    downloadPage = audio.pageUrl,
                )
                installBrowserRefresh(tabId, named, vid)
                installBrowserRefresh(tabId, audio, aid)
                if (vid >= 0 && aid >= 0) {
                    DashMerge.watch(vid, aid, outName)
                    toast("Video-only + audio: downloading both, auto-merge to $outName")
                } else {
                    toast("Video-only stream downloading (merge skipped: stream URL, not a plain file)")
                }
                return
            }
            toast("Video-only stream - no audio track found on this page")
        }
        // Do not probe signed YouTube URLs: the extra ranged request can
        // invalidate the token before the real transfer starts. The engine
        // validates the response. (Pre-existing rule, kept.)
        val id = EngineRepo.addAndStart(
            named.url,
            preferredName = fileName,
            headers = headers,
            downloadPage = named.pageUrl,
        )
        installBrowserRefresh(tabId, named, id)
    }

    /** F-11: download one chosen HLS variant playlist instead of the master. */
    fun downloadHlsVariant(tabId: Int, master: Candidate, variant: Candidate) {
        scope.launch {
            runCatching {
                val headers = EngineRepo.webHeaders(
                    variant.pageUrl.ifBlank { variant.url },
                    variant.url,
                ).toMutableMap().apply { putAll(variant.headers) }
                val (target, ext) = resolveHls(variant.url, headers)
                val namedMaster = master.copy(
                    label = MediaIdentity.displayLabel(
                        master.title.ifBlank { tabTitle(tabId) }, master.label
                    )
                )
                val q = qualityOf(variant).ifBlank { "variant" }
                val name = MediaIdentity.stripMediaExt(namedMaster.label) + " - " + q + ext
                EngineRepo.addHlsAndStart(target, name, headers)
                main.post { toast("Downloading HLS $q: " + name.take(60)) }
            }.onFailure {
                main.post {
                    toast("Download not started: " + (it.message ?: it.javaClass.simpleName))
                }
            }
        }
    }
    /** Returns a named refusal if YouTube proves this link is a stub/dead,
     *  or null when the stream looks real (or the probe itself failed). */
    private fun ytStubError(url: String, headers: Map<String, String>): String? {
        return try {
            val req = Request.Builder().url(url).apply {
                headers.forEach { (k, v) -> header(k, v) }
                header("Range", "bytes=0-1")
            }.build()
            http.newCall(req).execute().use { resp ->
                when {
                    resp.code == 401 || resp.code == 403 || resp.code == 410 ->
                        "YouTube refused this stream link (HTTP " + resp.code +
                            ") - links expire fast. Reopen the video, play 5 seconds, then tap Media again."
                    resp.isSuccessful -> {
                        val type = resp.header("Content-Type").orEmpty().lowercase()
                        val total = resp.header("Content-Range")
                            ?.substringAfter('/')?.toLongOrNull()
                            ?: resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        if ((type.startsWith("video/") || type.startsWith("audio/")) && total > 16384L) null
                        else if (total in 1..16384L || type.startsWith("text/"))
                            "YouTube sent only " + (if (total > 0) "$total B" else "an error page") +
                                " - that is a stub, not the video. Play the video a few seconds, then tap Media again."
                        else null
                    }
                    else -> null
                }
            }
        } catch (t: Throwable) {
            null // probe itself failed — never block a possibly-good download
        }
    }

    /**
     * HLS: fetch the (tiny) playlist; if it is a master playlist, resolve the
     * highest-bandwidth variant; tell TS from fMP4 by EXT-X-MAP.
     */
    fun resolveHlsForEngine(url: String, headers: Map<String, String>): Pair<String, String> =
        resolveHls(url, headers, preferVariant = true)

    private fun resolveHls(
        url: String,
        headers: Map<String, String>,
        preferVariant: Boolean = false,
    ): Pair<String, String> {
        val first = fetchText(url, headers)
        // A master playlist with EXT-X-MEDIA renditions owns alternate audio.
        // Picking only its highest video variant silently drops that audio, so
        // hand the complete master to NRE/FFmpeg instead.
        // A master playlist can contain several video qualities and alternate
        // audio. Let the proven stream core choose/mux the tracks instead of
        // silently downloading only one child playlist.
        if (first.contains("#EXT-X-STREAM-INF")) {
            if (!preferVariant) return url to ".mp4"
            val variant = pickVariant(first, url)
                ?: throw IllegalStateException("HLS master has no downloadable variant")
            val variantText = fetchText(variant, headers)
            return variant to if (variantText.contains("#EXT-X-MAP")) ".mp4" else ".ts"
        }
        val variant = pickVariant(first, url)
        val mediaUrl = variant ?: url
        val text = if (variant != null) fetchText(mediaUrl, headers) else first
        val ext = if (text.contains("#EXT-X-MAP")) ".mp4" else ".ts"
        return mediaUrl to ext
    }

    private fun fetchText(url: String, headers: Map<String, String>): String {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("server refused the stream (HTTP " + resp.code + ")")
            }
            return resp.body?.string() ?: ""
        }
    }

    private fun pickVariant(playlistText: String, baseUrl: String): String? {
        if (!playlistText.contains("#EXT-X-STREAM-INF")) return null
        var best: String? = null
        var bestBw = -1L
        var bw = -1L
        var expect = false
        for (raw in playlistText.lineSequence()) {
            val l = raw.trim()
            when {
                l.startsWith("#EXT-X-STREAM-INF") -> {
                    bw = Regex("BANDWIDTH=([0-9]+)").find(l)
                        ?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                    expect = true
                }
                expect && l.isNotEmpty() && !l.startsWith("#") -> {
                    if (bw > bestBw) {
                        bestBw = bw
                        best = l
                    }
                    expect = false
                }
            }
        }
        return best?.let { runCatching { URI(baseUrl).resolve(it)?.toString() }.getOrNull() }
    }

    // ---------- helpers ----------

    private fun mediaLabel(
        url: String,
        hint: String,
        mimeType: String,
        kind: Kind,
    ): String {
        val mime = mimeType.lowercase()
        val site = MediaSiteExtractor.siteLabel(pageUrlForLabel(url, hint))
        val prefix = if (site.isBlank()) "" else "$site "
        return when {
            kind == Kind.HLS -> prefix + "HLS stream"
            kind == Kind.DASH -> prefix + "DASH stream"
            mime.startsWith("video/") -> prefix + "Video stream"
            mime.startsWith("audio/") -> prefix + "Audio stream"
            else -> prefix + labelFromUrl(url).ifBlank { hint.ifBlank { "media" } }
        }
    }

    private fun pageUrlForLabel(url: String, hint: String): String {
        return if (hint.startsWith("http")) hint else url
    }

    fun labelFromUrl(url: String): String {
        return runCatching {
            val path = URI(url).path.orEmpty()
            val name = path.substringAfterLast('/')
            java.net.URLDecoder.decode(name, "UTF-8")
        }.getOrDefault("").trim().ifBlank { "media" }
    }

    private fun toast(msg: String) {
        main.post {
            runCatching {
                Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}




