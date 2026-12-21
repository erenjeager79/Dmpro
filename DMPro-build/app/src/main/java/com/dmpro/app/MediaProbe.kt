package com.dmpro.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object MediaProbe {

    private data class Extracted(
        val url: String,
        val strong: Boolean,
        val label: String = "",
        val quality: String = "",
        val track: String = "",
        val sourceHint: String = "",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val attempted = ConcurrentHashMap.newKeySet<String>()
    private val attemptsByTab = ConcurrentHashMap<Int, AtomicInteger>()
    private const val MAX_PROBES_PER_TAB = 64 // SpeedPass2 S7: was 160 — probe GETs compete with real downloads
    private const val MAX_BODY_BYTES = 256L * 1024L // SpeedPass2 S7: was 768K

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .callTimeout(24, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val playerHintRe = Regex(
        "(?i)(?:play|player|stream|video|audio|source|manifest|playlist|m3u8|mpd|" +
            "embed|episode|media|file|download|get[_-]?src|get[_-]?url|api)"
    )
    private val mediaExtRe = Regex(
        "(?i)[.](mp4|mkv|webm|avi|mov|m4v|flv|wmv|ogv|3gp|mp3|m4a|aac|flac|wav|ogg|opus|m3u8|mpd)([?#]|$)"
    )
    private val junkRe = Regex(
        "(?i)(?:^|[/_.-])(?:init|fragment|frag|chunk|segment|seg|part)[-_]?[0-9]+(?:[._-]|$)|" +
            "(?:^|[/_.-])(?:preview|sprite|thumbnail|heatmap|_tpl_|template)(?:[._-]|$)"
    )
    private val keyUrlRe = Regex(
        "(?i)(?:file|src|source|url|play[_-]?url|video[_-]?url|stream[_-]?url|manifest|hls|dash)" +
            "[\"']?\\s*[:=]\\s*[\"']([^\"']+)[\"']"
    )
    private val anyHttpRe = Regex("https?://[^\\s\"'<>\\\\]+", RegexOption.IGNORE_CASE)
    private val encodedHttpRe = Regex(
        "https?(?:%3A|:)(?:%2F|/){2}[^\\s\"'<>\\\\]+",
        RegexOption.IGNORE_CASE
    )
    private val relativeMediaRe = Regex(
        "(?i)[\"']([^\"']+\\.(?:mp4|mkv|webm|avi|mov|m4v|flv|wmv|ogv|3gp|mp3|m4a|aac|flac|wav|ogg|opus|m3u8|mpd)(?:\\?[^\"']*)?)[\"']"
    )

    fun shouldProbe(
        url: String,
        gateType: String,
        method: String,
        hint: String = "",
    ): Boolean {
        if (!url.startsWith("http") || method.uppercase() !in setOf("GET", "HEAD")) return false
        if (junkRe.containsMatchIn(url)) return false
        if (mediaExtRe.containsMatchIn(url)) return false
        return gateType in setOf("manifest", "xhr", "sub_frame") ||
            gateType == "script" && looksLikePlayerEndpoint(url) ||
            gateType == "script" && playerHintRe.containsMatchIn(hint)
    }

    fun requestMime(headers: Map<String, String>): String {
        val accept = headers.entries
            .firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value
            ?.lowercase()
            .orEmpty()
        return when {
            accept.contains("mpegurl") -> "application/vnd.apple.mpegurl"
            accept.contains("dash+xml") -> "application/dash+xml"
            accept.startsWith("audio/") -> accept.substringBefore(',').trim()
            accept.startsWith("video/") -> accept.substringBefore(',').trim()
            else -> ""
        }
    }

    fun looksLikePlayerEndpoint(url: String): Boolean {
        return mediaExtRe.containsMatchIn(url) ||
            playerHintRe.containsMatchIn(url) ||
            url.contains("googlevideo.com") ||
            url.contains("videoplayback")
    }

    fun probeAsync(
        tabId: Int,
        url: String,
        pageUrl: String,
        hint: String = "",
        headers: Map<String, String> = emptyMap(),
    ) {
        if (tabId < 0 || !url.startsWith("http") || url.length > 4096) return
        val key = tabId.toString() + "|" + url
        if (!attempted.add(key)) return
        val counter = attemptsByTab.getOrPut(tabId) { AtomicInteger() }
        if (counter.incrementAndGet() > MAX_PROBES_PER_TAB) return
        scope.launch {
            runCatching {
                probe(tabId, url, pageUrl, hint, headers)
            }
        }
    }

    private fun probe(
        tabId: Int,
        url: String,
        pageUrl: String,
        hint: String,
        requestHeaders: Map<String, String>,
    ) {
        val headers = EngineRepo.webHeaders(pageUrl, url).toMutableMap()
        headers.putAll(requestHeaders.filterKeys {
            !it.equals("Sec-Fetch-Mode", true) &&
                !it.equals("Sec-Fetch-Dest", true) &&
                !it.equals("Sec-Fetch-Site", true)
        })
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) -> header(name, value) }
        }.get().build()
        http.newCall(request).execute().use { response ->
            val finalUrl = response.request.url.toString()
            val mime = response.header("Content-Type").orEmpty().substringBefore(';').trim()
            val lowerMime = mime.lowercase()
            val length = response.header("Content-Length")?.toLongOrNull() ?: -1L
            val kind = when {
                lowerMime.contains("mpegurl") -> MediaCapture.Kind.HLS
                lowerMime.contains("dash+xml") -> MediaCapture.Kind.DASH
                lowerMime.startsWith("video/") || lowerMime.startsWith("audio/") ->
                    MediaCapture.Kind.FILE
                else -> null
            }
            if (kind != null && response.isSuccessful) {
                accept(tabId, finalUrl, kind, mime, pageUrl, headers, hint, length)
                if (kind != MediaCapture.Kind.FILE) {
                    val text = readLimited(response.body, MAX_BODY_BYTES)
                    analyzeBody(tabId, finalUrl, pageUrl, text, mime, headers)
                }
                return
            }
            if (!response.isSuccessful) return
            if (lowerMime.startsWith("image/") ||
                lowerMime.startsWith("font/") ||
                lowerMime.contains("javascript") && !looksLikePlayerEndpoint(finalUrl)
            ) return
            val text = readLimited(response.body, MAX_BODY_BYTES)
            analyzeBody(tabId, finalUrl, pageUrl, text, mime, headers)
            if (text.isBlank() && length >= 1_048_576L &&
                looksLikePlayerEndpoint(finalUrl)
            ) {
                accept(
                    tabId,
                    finalUrl,
                    MediaCapture.Kind.FILE,
                    mime,
                    pageUrl,
                    headers,
                    hint,
                    length,
                )
            }
        }
    }

    private fun analyzeBody(
        tabId: Int,
        sourceUrl: String,
        pageUrl: String,
        rawText: String,
        mime: String,
        headers: Map<String, String>,
    ) {
        if (rawText.isBlank()) return
        val text = normalizeText(rawText)
        val hls = text.contains("#EXTM3U")
        val dash = text.contains("<MPD") || text.contains("<mpd")
        if (hls) {
            val master = text.contains("#EXT-X-STREAM-INF")
            val hasAudio = Regex("(?i)#EXT-X-MEDIA[^\\n]*TYPE=AUDIO").containsMatchIn(text)
            accept(
                tabId,
                sourceUrl,
                MediaCapture.Kind.HLS,
                mime.ifBlank { "application/vnd.apple.mpegurl" },
                pageUrl,
                headers,
                "manifest",
                -1L,
                labelHint = when {
                    master && hasAudio -> "HLS master - video + audio"
                    master -> "HLS master - video"
                    else -> "HLS playlist"
                },
                sourceHint = "manifest",
                isMaster = master,
            )
            playlistLocations(text, sourceUrl).forEach { item ->
                accept(
                    tabId,
                    item.url,
                    MediaCapture.Kind.HLS,
                    "application/vnd.apple.mpegurl",
                    pageUrl,
                    headers,
                    "hls-variant",
                    -1L,
                    labelHint = item.label,
                    quality = item.quality,
                    track = item.track,
                    sourceHint = "hls-variant",
                )
            }
        }
        if (dash) {
            accept(
                tabId,
                sourceUrl,
                MediaCapture.Kind.DASH,
                mime.ifBlank { "application/dash+xml" },
                pageUrl,
                headers,
                "manifest",
                -1L,
                labelHint = "DASH manifest - video + audio",
                sourceHint = "manifest",
                isMaster = true,
            )
        }
        val extracted = ArrayList<Extracted>()
        extracted += MediaSiteExtractor.extract(text, sourceUrl, pageUrl).map {
            Extracted(it.url, it.strong, it.labelHint, it.quality, it.track, it.sourceHint)
        }
        extracted += anyHttpRe.findAll(text).map {
            Extracted(cleanUrl(it.value, sourceUrl).orEmpty(), false)
        }
        extracted += encodedHttpRe.findAll(text).map {
            val decoded = runCatching {
                URLDecoder.decode(it.value, "UTF-8")
            }.getOrDefault(it.value)
            Extracted(cleanUrl(decoded, sourceUrl).orEmpty(), false)
        }
        extracted += relativeMediaRe.findAll(text).map {
            Extracted(cleanUrl(it.groupValues[1], sourceUrl).orEmpty(), true)
        }
        extracted += keyUrlRe.findAll(text).map {
            Extracted(cleanUrl(it.groupValues[1], sourceUrl).orEmpty(), true)
        }
        extracted.asSequence()
            .map { it.copy(url = it.url.trim().trimEnd(',', ';', '.', ')', ']', '}', '\'', '"')) }
            .filter {
                it.url.startsWith("http") &&
                    it.url.length <= 4096 &&
                    !junkRe.containsMatchIn(it.url) &&
                    !MediaCapture.isLikelySegment(it.url)
            }
            .distinctBy { it.url }
            .forEach { item ->
                val kind = MediaCapture.classify(item.url, false, "")
                if (kind != null) {
                    accept(
                        tabId,
                        item.url,
                        kind,
                        "",
                        pageUrl,
                        headers,
                        "embedded",
                        -1L,
                        labelHint = item.label,
                        quality = item.quality,
                        track = item.track,
                        sourceHint = item.sourceHint,
                    )
                } else if (item.strong || looksLikePlayerEndpoint(item.url)) {
                    probeAsync(tabId, item.url, pageUrl, "embedded", headers)
                }
            }
    }

    private data class PlaylistLocation(
        val url: String,
        val label: String,
        val quality: String,
        val track: String,
    )

    private fun playlistLocations(text: String, baseUrl: String): List<PlaylistLocation> {
        val values = LinkedHashMap<String, PlaylistLocation>()
        var pendingAttributes = ""

        fun add(raw: String, label: String, quality: String, track: String) {
            val url = cleanUrl(raw, baseUrl) ?: return
            if (MediaCapture.isLikelySegment(url)) return
            values.putIfAbsent(
                url,
                PlaylistLocation(
                    url = url,
                    label = label.ifBlank { "HLS variant" },
                    quality = quality,
                    track = track,
                )
            )
        }

        fun attrs(label: String): Pair<String, String> {
            val quality = Regex("(?i)RESOLUTION=([0-9]+x[0-9]+)").find(label)
                ?.groupValues?.get(1)
                ?: Regex("(?i)BANDWIDTH=([0-9]+)").find(label)
                    ?.groupValues?.get(1)?.let { "$it bps" }
                ?: ""
            val track = Regex("(?i)(?:TYPE|LANGUAGE|NAME)=\\s*[\"']?([^,\"']+)")
                .find(label)?.groupValues?.get(1)?.trim().orEmpty()
            return quality to track
        }

        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> pendingAttributes = line.substringAfter(':')
                line.startsWith("#EXT-X-MEDIA:") -> {
                    val attributes = line.substringAfter(':')
                    val uri = Regex("(?i)URI=\"([^\"]+)\"").find(attributes)?.groupValues?.get(1)
                    if (uri != null) {
                        val (quality, track) = attrs(attributes)
                        add(uri, "HLS " + track.ifBlank { "alternate track" }, quality, track)
                    }
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val (quality, track) = attrs(pendingAttributes)
                    add(line, "HLS " + quality.ifBlank { "variant" }, quality, track)
                    pendingAttributes = ""
                }
            }
            Regex("(?i)URI=\"([^\"]+)\"").findAll(line).forEach {
                val (quality, track) = attrs(line)
                add(it.groupValues[1], "HLS " + track.ifBlank { "track" }, quality, track)
            }
        }
        return values.values.toList()
    }

    private fun normalizeText(text: String): String {
        return text
            .replace("\\/", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("&amp;", "&")
            .take(MAX_BODY_BYTES.toInt())
    }

    private fun cleanUrl(value: String, baseUrl: String): String? {
        var raw = value.trim()
        if (raw.isEmpty()) return null
        if (raw.contains("%3A", ignoreCase = true) || raw.contains("%2F", ignoreCase = true)) {
            raw = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
        raw = raw.replace("\\/", "/").replace("&amp;", "&")
        if (raw.startsWith("//")) raw = "https:" + raw
        val normalized = runCatching { URI(baseUrl).resolve(raw).toString() }
            .getOrDefault(raw)
        if (!normalized.startsWith("http") || normalized.length > 4096) return null
        val lower = normalized.lowercase()
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("javascript:")) return null
        return normalized
    }

    private fun accept(
        tabId: Int,
        url: String,
        kind: MediaCapture.Kind,
        mime: String,
        pageUrl: String,
        headers: Map<String, String>,
        hint: String,
        size: Long,
        labelHint: String = "",
        quality: String = "",
        track: String = "",
        sourceHint: String = "",
        isMaster: Boolean = false,
    ) {
        if (!url.startsWith("http") || junkRe.containsMatchIn(url) || MediaCapture.isLikelySegment(url)) return
        val site = MediaSiteExtractor.siteLabel(pageUrl)
        val prefix = if (site.isBlank()) "" else "$site "
        MediaCapture.offer(
            tabId,
            MediaCapture.Candidate(
                url = url,
                kind = kind,
                label = labelHint.ifBlank {
                    when {
                        kind == MediaCapture.Kind.HLS -> prefix + "HLS stream"
                        kind == MediaCapture.Kind.DASH -> prefix + "DASH stream"
                        mime.startsWith("audio/") -> prefix + "Audio stream"
                        mime.startsWith("video/") -> prefix + "Video stream"
                        else -> prefix + MediaCapture.labelFromUrl(url).ifBlank { hint.ifBlank { "media" } }
                    }
                },
                pageUrl = pageUrl,
                size = size,
                mimeType = mime,
                headers = headers,
                quality = quality,
                track = track,
                sourceHint = sourceHint.ifBlank { hint },
                isMaster = isMaster,
            )
        )
    }

    private fun readLimited(body: okhttp3.ResponseBody?, maxBytes: Long): String {
        val source = body?.source() ?: return ""
        val buffer = Buffer()
        var total = 0L
        while (total < maxBytes) {
            val read = source.read(buffer, minOf(16L * 1024L, maxBytes - total))
            if (read == -1L) break
            total += read
        }
        return buffer.readUtf8()
    }
}
