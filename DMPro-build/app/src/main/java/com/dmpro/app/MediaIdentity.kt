package com.dmpro.app

import java.net.URI
import java.net.URLDecoder

/**
 * SniffPass1 (F-14): pure sniffing logic — identity, classification, itag
 * labels, naming — extracted from MediaCapture so it is unit-testable on the
 * JVM (no android.* imports allowed in this file). MediaCapture delegates
 * here; behaviour changes are covered by MediaIdentityTest fixtures,
 * including reconstructions of the on-device screenshot defects.
 */
object MediaIdentity {

    // ---------- YouTube streams ----------

    fun isYouTubeStream(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty()
        return host.endsWith("googlevideo.com") && path.contains("videoplayback")
    }

    private fun queryParams(url: String): Map<String, String> {
        val raw = runCatching { URI(url).rawQuery.orEmpty() }.getOrDefault("")
        if (raw.isBlank()) return emptyMap()
        return raw.split('&').mapNotNull { part ->
            val k = part.substringBefore('=')
            if (k.isBlank()) null else k.lowercase() to runCatching {
                URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
            }.getOrDefault(part.substringAfter('=', ""))
        }.toMap()
    }

    /** Stable per-quality identity for googlevideo URLs (F-03). */
    fun ytIdentity(url: String): String? {
        if (!isYouTubeStream(url)) return null
        val q = queryParams(url)
        val itag = q["itag"] ?: return "yt-stream"
        return "yt|$itag|${q["mime"].orEmpty().lowercase()}"
    }

    /** F-13: expanded itag table (VP9/AVC/AV1/audio). Labels keep the
     *  "video only" / "audio only" / "with sound" semantics the rest of the
     *  app (mediaType, pairing, sort) already keys on. */
    val ytItagLabels: Map<Int, String> = mapOf(
        18 to "360p (with sound)", 22 to "720p (with sound)",
        36 to "240p (with sound)", 37 to "1080p (with sound)",
        38 to "2160p (with sound)",
        43 to "360p WebM (with sound)", 44 to "480p WebM (with sound)",
        45 to "720p WebM (with sound)", 46 to "1080p WebM (with sound)",
        59 to "480p (with sound)",
        133 to "240p video only - no sound", 134 to "360p video only - no sound",
        135 to "480p video only - no sound", 136 to "720p video only - no sound",
        137 to "1080p video only - no sound", 138 to "2160p video only - no sound",
        160 to "144p video only - no sound",
        264 to "1440p video only - no sound", 266 to "2160p video only - no sound",
        299 to "1080p60 video only - no sound", 300 to "720p60 video only - no sound",
        247 to "720p WebM video only - no sound", 248 to "1080p WebM video only - no sound",
        271 to "1440p WebM video only - no sound", 272 to "4320p WebM video only - no sound",
        278 to "144p WebM video only - no sound", 303 to "1080p60 WebM video only - no sound",
        308 to "1440p WebM video only - no sound", 313 to "2160p WebM video only - no sound",
        315 to "2160p WebM video only - no sound",
        394 to "144p AV1 video only - no sound", 395 to "240p AV1 video only - no sound",
        396 to "360p AV1 video only - no sound", 397 to "480p AV1 video only - no sound",
        398 to "720p AV1 video only - no sound", 399 to "1080p AV1 video only - no sound",
        400 to "1440p AV1 video only - no sound", 401 to "2160p AV1 video only - no sound",
        402 to "4320p AV1 video only - no sound",
        139 to "audio only (m4a low)", 140 to "audio only (m4a)", 141 to "audio only (m4a)",
        249 to "audio only (WebM Opus)", 250 to "audio only (WebM Opus)",
        251 to "audio only (WebM Opus)",
    )

    fun ytItag(url: String): Int? = queryParams(url)["itag"]?.toIntOrNull()
    fun ytMime(url: String): String = queryParams(url)["mime"].orEmpty()
    fun ytSize(url: String): Long = queryParams(url)["clen"]?.toLongOrNull() ?: -1L

    fun ytLabel(itag: Int?, mime: String): String {
        val known = itag?.let { ytItagLabels[it] }
        return when {
            known != null -> "YouTube $known"
            mime.startsWith("audio") -> "YouTube audio only"
            mime.startsWith("video") -> "YouTube video stream"
            else -> "YouTube stream"
        }
    }

    // ---------- identity (F-03) ----------

    private val volatileKeys = setOf(
        "token", "sig", "signature", "expires", "expire", "expiry", "exp",
        "policy", "key", "hm", "hmac", "auth", "authorization", "ip", "ua",
        "hdnea", "st", "e", "ts", "timestamp", "session", "sessionid",
        "rand", "rnd", "cb", "cachebuster", "_"
    )

    private fun isVolatileKey(key: String): Boolean {
        if (key in volatileKeys) return true
        val k = key.lowercase()
        return "token" in k || "signature" in k || "auth" in k ||
            "expire" in k || "hmac" in k || "hdnea" in k || "session" in k
    }

    /** Stream identity ignoring per-request signature/query churn. */
    fun identity(url: String): String {
        ytIdentity(url)?.let { return it }
        val uri = runCatching { URI(url) }.getOrNull()
            ?: return url.substringBefore('?').substringBefore('#').lowercase()
        val stableQuery = uri.rawQuery.orEmpty()
            .split('&')
            .filter { part ->
                val key = part.substringBefore('=').lowercase()
                key.isNotBlank() && !isVolatileKey(key)
            }
            .sorted()
            .joinToString("&")
        return (uri.host.orEmpty().lowercase() + "|" +
            uri.path.orEmpty().lowercase() + "|" + stableQuery)
            .ifBlank { url.substringBefore('?').lowercase() }
    }

    // ---------- segments (F-04, semantics unchanged from MediaCapture) ----------

    private val segmentRe = Regex(
        "(?i)(?:[.](?:ts|m4s|cmfv|cmfa)(?:[?#]|\\$)|" +
            "(?:^|[/_.-])(?:init|fragment|frag|chunk|segment|seg|part|sequence|seq|filesequence|media)" +
            "(?:[-_]?[a-z]*[0-9]+)*(?:[._-]|\\$)|" +
            "(?:^|/)[0-9]{3,}[.](?:ts|m4s|cmfv|cmfa)(?:[/?#]|\\$)|" +
            "(?:^|[/_.-])(?:preview|sprite|thumbnail|heatmap|_tpl_|template)(?:[._-]|\\$)|" +
            "(?:^|[?&])(?:range|seq|sequence|start|end|byte|part|segment)=[^&]+)"
    )

    fun isSegment(url: String): Boolean {
        if (isYouTubeStream(url)) return false
        return segmentRe.containsMatchIn(url)
    }

    // ---------- classification words (F-05) ----------

    val videoExts = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "flv", "wmv", "ogv", "3gp")
    val audioExts = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus")

    fun extOfUrl(url: String): String {
        val path = runCatching { URI(url).path.orEmpty() }
            .getOrDefault(url.substringBefore('?').substringBefore('#'))
        val ext = path.substringAfterLast('.', "").lowercase()
        return if (ext.length in 2..5) ext else ""
    }

    fun isVideoOnlyLabel(label: String): Boolean = "video only" in label.lowercase()
    fun isAudioOnlyLabel(label: String): Boolean = "audio only" in label.lowercase()

    /** "VIDEO" / "AUDIO" / "OTHER" (mapped to MediaCapture.MediaType by caller). */
    fun mediaTypeOf(mime: String, label: String, url: String): String {
        val m = mime.lowercase()
        val l = label.lowercase()
        if (m.startsWith("audio/") || "audio only" in l) return "AUDIO"
        if (m.startsWith("video/") || "with sound" in l || "video only" in l) return "VIDEO"
        val e = extOfUrl(url)
        if (e in audioExts) return "AUDIO"
        if (e in videoExts) return "VIDEO"
        if ("video" in l) return "VIDEO"
        if ("audio" in l) return "AUDIO"
        return "OTHER"
    }

    /** Sheet type word (F-05/F-09). kindName is MediaCapture.Kind.name. */
    fun typeWord(kindName: String, mime: String, label: String, url: String): String {
        return when (kindName) {
            "HLS" -> "HLS"
            "DASH" -> "DASH"
            else -> when (mediaTypeOf(mime, label, url)) {
                "AUDIO" -> if (isAudioOnlyLabel(label)) "audio-only" else "audio"
                "VIDEO" -> if (isVideoOnlyLabel(label)) "video-only (no sound)" else "video"
                else -> "file"
            }
        }
    }

    // ---------- quality / duration ----------

    private val wxhRe = Regex("(\\d{3,4})x(\\d{3,4})")

    /** Height parsed from the first WxH token, or -1. */
    fun heightOfWxH(text: String): Int =
        wxhRe.find(text)?.groupValues?.getOrNull(2)?.toIntOrNull() ?: -1

    fun pLabel(height: Int): String = when {
        height <= 0 -> ""
        height <= 144 -> "144p"
        height <= 240 -> "240p"
        height <= 360 -> "360p"
        height <= 480 -> "480p"
        height <= 720 -> "720p"
        height <= 1080 -> "1080p"
        height <= 1440 -> "1440p"
        height <= 2160 -> "2160p"
        else -> "4320p"
    }

    /** Human quality from any WxH in the given texts (F-06), "" if none. */
    fun qualityFromWxH(vararg texts: String): String {
        for (t in texts) {
            val h = heightOfWxH(t)
            if (h > 0) return pLabel(h)
        }
        return ""
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0) return ""
        val s = seconds % 60
        val m = (seconds / 60) % 60
        val h = seconds / 3600
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    // ---------- naming (F-01/F-02/F-12) ----------

    fun cleanTitle(title: String): String {
        var s = title.trim().replace(Regex("\\s+"), " ")
        for (suffix in listOf(" - YouTube", " | YouTube")) {
            if (s.endsWith(suffix, ignoreCase = true)) {
                s = s.dropLast(suffix.length).trim()
            }
        }
        return s.take(120)
    }

    private val genericTails = listOf("Video stream", "Audio stream", "HLS stream", "DASH stream")
    private val wxhStartRe = Regex("^\\d{3,4}x\\d{3,4}\\b")

    /** Generic placeholder labels must never drive dedupe collapse (R-3). */
    fun isGenericLabel(label: String): Boolean {
        val l = label.trim()
        if (l.isBlank() || l.equals("media", ignoreCase = true)) return true
        return genericTails.any { l.endsWith(it, ignoreCase = true) }
    }

    private fun descriptor(raw: String): String {
        var r = raw.trim()
        if (r.startsWith("YouTube ", ignoreCase = true)) r = r.removePrefix(r.take(8)).trim()
        if (r.isBlank() || r.equals("media", ignoreCase = true) ||
            r.equals("HLS variant", ignoreCase = true)
        ) return ""
        if (genericTails.any { r.endsWith(it, ignoreCase = true) }) return ""
        // Resolution-junk filename descriptors ("526x298.78.t.webm") carry no
        // information once a real title exists — drop them (F-02).
        if (wxhStartRe.containsMatchIn(r)) return ""
        return r
    }

    /** `Title - 720p (with sound)` / `Title - HLS master - video + audio` / raw label. */
    fun displayLabel(title: String, rawLabel: String): String {
        val t = cleanTitle(title)
        val raw = rawLabel.trim()
        if (t.isBlank()) return raw.ifBlank { "media" }
        if (raw.startsWith(t)) return raw
        val d = descriptor(raw)
        return if (d.isBlank()) t else "$t - $d"
    }

    private val mediaExtTailRe = Regex(
        "(?i)\\.(mp4|mkv|webm|avi|mov|m4v|flv|wmv|ogv|3gp|mp3|m4a|aac|flac|wav|ogg|opus|weba|m3u8|mpd|ts|bin)$"
    )

    /** Removes a trailing media extension only (never chops at title dots). */
    fun stripMediaExt(label: String): String = label.trim().replace(mediaExtTailRe, "")

    fun extForMime(mime: String): String {
        val m = mime.lowercase()
        return when {
            m.contains("mpegurl") || m.contains(".m3u8") -> "m3u8"
            m.contains("dash+xml") -> "mpd"
            m.startsWith("audio/webm") || m.contains("opus") -> "weba"
            m.startsWith("audio/mp4") || m.contains("x-m4a") -> "m4a"
            m.startsWith("audio/mpeg") -> "mp3"
            m.startsWith("audio/") -> ""
            m.contains("webm") -> "webm"
            m.contains("mp4") -> "mp4"
            m.startsWith("video/") -> ""
            else -> ""
        }
    }

    /** Saved-file name: titled base + real extension from mime or URL (F-12). */
    fun fileNameFor(title: String, label: String, mime: String, url: String): String {
        val base = stripMediaExt(displayLabel(title, label))
        val ext = extForMime(mime).ifBlank { extOfUrl(url) }
        return if (ext.isBlank()) base.ifBlank { "media" } else "$base.$ext"
    }
}
