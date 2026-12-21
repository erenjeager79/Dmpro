package com.dmpro.app

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.net.URLDecoder

/**
 * Small, dependency-free player-response adapter layer.
 *
 * It is deliberately generic: known anime/movie hosts get better labels, while
 * nested JSON keys used by common players are understood for unknown hosts too.
 * This is not a DRM bypass and never invents a URL that was not exposed by the
 * page or its player API.
 */
object MediaSiteExtractor {

    data class MediaRef(
        val url: String,
        val strong: Boolean,
        val labelHint: String = "",
        val quality: String = "",
        val track: String = "",
        val sourceHint: String = "",
    )

    private val knownSites = mapOf(
        "ani.pm" to "ANI.PM",
        "ani.nz" to "ANI.PM",
        "hianime.to" to "HiAnime",
        "hianimez.to" to "HiAnime",
        "hianime.com" to "HiAnime",
        "aniwatch.to" to "Aniwatch",
        "aniwatchtv.to" to "Aniwatch",
        "cno.to" to "CNO.TO",
    )

    private val mediaExtRe = Regex(
        "(?i)[.](mp4|mkv|webm|avi|mov|m4v|flv|wmv|ogv|3gp|mp3|m4a|aac|flac|wav|ogg|opus|m3u8|mpd)([?#]|$)"
    )
    private val mediaHintRe = Regex(
        "(?i)(?:m3u8|mpd|mpegurl|dash|videoplayback|googlevideo|/stream|/streams|/source|/sources|/playlist|/manifest|/download|/episode|/file)"
    )
    private val urlKeys = setOf(
        "file", "src", "source", "url", "playurl", "play_url", "video_url",
        "streamurl", "stream_url", "playlist", "manifest", "hls", "dash",
        "m3u8", "mpd", "download", "link", "embed", "stream", "streams",
        "sources", "tracks", "episode", "episodes", "playback", "media"
    )
    private val strongKeys = setOf(
        "file", "src", "source", "playurl", "play_url", "video_url",
        "streamurl", "stream_url", "playlist", "manifest", "hls", "dash",
        "m3u8", "mpd", "download", "stream", "streams", "sources", "tracks"
    )

    fun siteLabel(pageUrl: String): String {
        val host = runCatching { URI(pageUrl).host.orEmpty().lowercase() }.getOrDefault("")
        return knownSites.entries.firstOrNull { host == it.key || host.endsWith("." + it.key) }?.value ?: ""
    }

    fun extract(rawText: String, baseUrl: String, pageUrl: String = ""): List<MediaRef> {
        val text = normalize(rawText)
        if (text.isBlank()) return emptyList()
        val out = LinkedHashMap<String, MediaRef>()

        fun add(value: String, key: String, quality: String, track: String, strong: Boolean) {
            val cleaned = cleanUrl(value, baseUrl) ?: return
            if (!looksLikeMedia(cleaned, key, strong)) return
            val label = when {
                key.equals("file", true) -> "Player file"
                key.equals("playlist", true) || key.equals("manifest", true) -> "Player manifest"
                key.equals("hls", true) -> "HLS stream"
                key.equals("dash", true) -> "DASH stream"
                else -> ""
            }
            out.putIfAbsent(
                cleaned,
                MediaRef(
                    url = cleaned,
                    strong = strong || strongKeys.contains(key.lowercase()),
                    labelHint = label,
                    quality = quality,
                    track = track,
                    sourceHint = siteLabel(pageUrl).ifBlank { "player-api" },
                )
            )
        }

        fun walk(node: Any?, key: String, inheritedQuality: String, inheritedTrack: String) {
            when (node) {
                is JSONObject -> {
                    val quality = firstValue(node, listOf("quality", "resolution", "height", "bandwidth"))
                        .ifBlank { inheritedQuality }
                    val track = firstValue(node, listOf("language", "lang", "type", "track", "codec", "label"))
                        .ifBlank { inheritedTrack }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val childKey = keys.next()
                        walk(runCatching { node.get(childKey) }.getOrNull(), childKey, quality, track)
                    }
                }
                is JSONArray -> {
                    for (index in 0 until node.length()) {
                        walk(runCatching { node.get(index) }.getOrNull(), key, inheritedQuality, inheritedTrack)
                    }
                }
                is String -> {
                    val normalized = normalize(node)
                    if (normalized.isNotBlank() && (urlKeys.contains(key.lowercase()) || looksLikeMedia(normalized, key, false))) {
                        add(normalized, key, inheritedQuality, inheritedTrack, strongKeys.contains(key.lowercase()))
                    }
                }
                else -> Unit
            }
        }

        parseJson(text)?.let { root ->
            walk(root, "", "", "")
        }

        // JSONP, HTML data attributes, and player configs that are not valid
        // JSON still expose keyed URLs. Keep this fallback small and strong.
        val keyed = Regex(
            "(?i)(?:file|src|source|url|play[_-]?url|video[_-]?url|stream[_-]?url|playlist|manifest|hls|dash|m3u8|mpd|download|link|embed)" +
                "[\"']?\\s*[:=]\\s*[\"']([^\"']+)[\"']"
        )
        keyed.findAll(text).forEach { match ->
            add(match.groupValues[1], match.groupValues[0].substringBefore(':').trim(), "", "", true)
        }

        return out.values.toList()
    }

    private fun parseJson(text: String): Any? {
        val trimmed = text.trim()
        val candidates = listOf(
            trimmed,
            trimmed.substringAfter('(', "").substringBeforeLast(')', "").trim(),
            trimmed.substringAfter('=', "").substringBeforeLast(';', "").trim(),
        )
        return candidates.asSequence()
            .filter { it.length >= 2 && (it.startsWith('{') || it.startsWith('[')) }
            .mapNotNull { runCatching { JSONTokener(it).nextValue() }.getOrNull() }
            .firstOrNull()
    }

    private fun firstValue(obj: JSONObject, names: List<String>): String {
        for (name in names) {
            val value = runCatching { obj.opt(name) }.getOrNull()
            if (value is String && value.isNotBlank()) return value.trim()
            if (value is Number) return value.toString()
        }
        return ""
    }

    private fun looksLikeMedia(value: String, key: String, strong: Boolean): Boolean {
        val lower = value.lowercase()
        if (lower.startsWith("http") || lower.startsWith("//") || lower.startsWith("/")) {
            return strong || mediaExtRe.containsMatchIn(lower) || mediaHintRe.containsMatchIn(lower)
        }
        return false
    }

    private fun normalize(value: String): String {
        return value
            .replace("\\/", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("&amp;", "&")
            .trim()
    }

    private fun cleanUrl(value: String, baseUrl: String): String? {
        var raw = normalize(value).trim().trimEnd(',', ';', '.', ')', ']', '}', '\'', '"')
        if (raw.isEmpty()) return null
        if (raw.contains("%3A", ignoreCase = true) || raw.contains("%2F", ignoreCase = true)) {
            raw = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
        if (raw.startsWith("//")) raw = "https:" + raw
        val normalized = runCatching { URI(baseUrl).resolve(raw).toString() }.getOrDefault(raw)
        if (!normalized.startsWith("http") || normalized.length > 4096) return null
        val lower = normalized.lowercase()
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("javascript:")) return null
        return normalized
    }
}
