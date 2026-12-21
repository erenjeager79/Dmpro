/*
 * DMPro YT Plugin — GPL-3.0 (see LICENSE in this module).
 * Copyright (C) 2026 DMPro contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */
package com.dmpro.ytplugin

import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamExtractor
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * URL -> direct stream resolver: NewPipeExtractor services (YouTube,
 * SoundCloud, Bandcamp, PeerTube, MediaCCC) + v0.2 hand-rolled APIs
 * (Dailymotion, Vimeo). Niconico is NOT in NewPipeExtractor 0.27.1.
 *
 * Returns one JSON document:
 *  {"ok":true,"service":"YouTube","title":"..","uploader":"..",
 *   "streams":[{"url":"..","kind":"muxed|video|audio","height":720,
 *               "width":1280,"mimeType":"video/mp4","bitrate":123}]}
 *  {"ok":false,"error":"RealCause: message"}
 */
object YtResolver {

    @Volatile
    private var inited = false

    private val videoId = Regex("^[A-Za-z0-9_-]{6,}$")

    private fun queryValue(rawQuery: String?, key: String): String? =
        rawQuery?.split('&')
            ?.mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
            }
            ?.firstOrNull { it.first.equals(key, ignoreCase = true) }
            ?.second
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return trimmed
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return trimmed
        if (host == "youtu.be") {
            val id = uri.path.orEmpty().trim('/').substringBefore('/').substringBefore('?')
            return if (videoId.matches(id)) "https://www.youtube.com/watch?v=$id" else trimmed
        }
        val isYouTube = host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")
        if (!isYouTube) return trimmed
        val path = uri.path.orEmpty()
        val id = when {
            path == "/watch" -> queryValue(uri.rawQuery, "v")
            path.startsWith("/shorts/") -> path.substringAfter("/shorts/").substringBefore('/')
            path.startsWith("/embed/") -> path.substringAfter("/embed/").substringBefore('/')
            path.startsWith("/live/") -> path.substringAfter("/live/").substringBefore('/')
            path.startsWith("/v/") -> path.substringAfter("/v/").substringBefore('/')
            else -> null
        }
        return if (!id.isNullOrBlank() && videoId.matches(id)) {
            "https://www.youtube.com/watch?v=$id"
        } else {
            "https://www.youtube.com" + path + (uri.rawQuery?.let { "?$it" } ?: "")
        }
    }

    private fun ensureInit() {
        if (!inited) {
            synchronized(this) {
                if (!inited) {
                    NewPipe.init(OkHttpDownloader())
                    inited = true
                }
            }
        }
    }

    fun resolve(url: String): String {
        return try {
            val normalizedUrl = normalizeUrl(url)
            // v0.2 more extractors: hand-rolled JSON API resolvers run first
            // (their hosts are not NewPipeExtractor services in 0.27.1)
            DailymotionResolver.resolve(normalizedUrl)?.let { return it }
            VimeoResolver.resolve(normalizedUrl)?.let { return it }
            ensureInit()
            val service = NewPipe.getServiceByUrl(normalizedUrl)
                ?: return fail("no extractor matches this URL host")
            val ex: StreamExtractor = service.getStreamExtractor(normalizedUrl)
            ex.fetchPage()

            val streamType = try { ex.streamType } catch (t: Throwable) { null }
            if (streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM) {
                return fail("live stream — plugin resolves VOD only")
            }

            val streams = JSONArray()
            fun put(s: org.schabi.newpipe.extractor.stream.Stream, kind: String, height: Int, width: Int, bitrate: Int) {
                val o = JSONObject()
                o.put("url", s.url ?: return)
                o.put("kind", kind)
                o.put("height", height)
                o.put("width", width)
                o.put("mimeType", s.format?.mimeType ?: "")
                o.put("bitrate", bitrate)
                streams.put(o)
            }
            fun putAudio(a: AudioStream) {
                val o = JSONObject()
                o.put("url", a.url ?: return)
                o.put("kind", "audio")
                o.put("height", 0)
                o.put("width", 0)
                o.put("mimeType", a.format?.mimeType ?: "")
                o.put("bitrate", a.bitrate)
                streams.put(o)
            }
            try { ex.videoStreams.forEach { put(it, if (it.isVideoOnly) "video" else "muxed", it.height, it.width, it.bitrate) } } catch (t: Throwable) {}
            try { ex.videoOnlyStreams.forEach { put(it, "video", it.height, it.width, it.bitrate) } } catch (t: Throwable) {}
            try { ex.audioStreams.forEach { putAudio(it) } } catch (t: Throwable) {}

            if (streams.length() == 0) return fail("extractor returned no streams")

            val out = JSONObject()
            out.put("ok", true)
            out.put("service", service.serviceInfo.name)
            out.put("title", ex.name ?: "")
            out.put("uploader", try { ex.uploaderName } catch (t: Throwable) { "" })
            out.put("streams", streams)
            out.toString()
        } catch (t: Throwable) {
            fail((t.javaClass.simpleName) + ": " + (t.message ?: "unknown"))
        }
    }

    /** Shared failure contract: {"ok":false,"error":"RealCause: message"}. */
    internal fun fail(cause: String): String =
        JSONObject().put("ok", false).put("error", cause).toString()
}
