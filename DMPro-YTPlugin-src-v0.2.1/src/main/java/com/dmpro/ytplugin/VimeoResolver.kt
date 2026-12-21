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

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Vimeo: player.vimeo.com/video/{id}/config JSON -> progressive mp4 renditions
 * (muxed video+audio). Adaptive-only (HLS/DASH) videos are named failures —
 * no fake success. Signed URLs are short-lived: download immediately.
 */
object VimeoResolver {

    private val idRe = Regex("vimeo\\.com/(?:.*?/)?(\\d+)(?:$|[?#])")

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Contract JSON string, or null when the URL is not a Vimeo link. */
    fun resolve(url: String): String? {
        val m = idRe.find(url.trim()) ?: return null
        val id = m.groupValues[1]
        return try {
            val req = Request.Builder()
                .url("https://player.vimeo.com/video/" + id + "/config")
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
                )
                .header("Referer", "https://player.vimeo.com/video/" + id)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return YtResolver.fail("Vimeo config HTTP " + resp.code)
                val body = resp.body?.string() ?: return YtResolver.fail("Vimeo config empty body")
                val o = JSONObject(body)
                if (o.has("error")) {
                    return YtResolver.fail("Vimeo: " + o.optString("error", "config error"))
                }
                val video = o.optJSONObject("video")
                val progressive = o.optJSONObject("request")
                    ?.optJSONObject("files")
                    ?.optJSONArray("progressive")
                if (progressive == null || progressive.length() == 0) {
                    return YtResolver.fail("Vimeo: adaptive-only video (no progressive mp4 renditions) — browser sniff may capture segments")
                }
                val streams = JSONArray()
                for (i in 0 until progressive.length()) {
                    val p = progressive.optJSONObject(i) ?: continue
                    val u = p.optString("url")
                    if (u.isNullOrBlank()) continue
                    val s = JSONObject()
                    s.put("url", u)
                    s.put("kind", "muxed")
                    s.put("height", p.optInt("height", 0))
                    s.put("width", p.optInt("width", 0))
                    s.put("mimeType", p.optString("mime", "video/mp4"))
                    s.put("bitrate", 0)
                    streams.put(s)
                }
                if (streams.length() == 0) {
                    return YtResolver.fail("Vimeo: progressive list empty")
                }
                JSONObject().apply {
                    put("ok", true)
                    put("service", "Vimeo")
                    put("title", video?.optString("title", "") ?: "")
                    put("uploader", o.optJSONObject("owner")?.optString("name", "") ?: "")
                    put("streams", streams)
                }.toString()
            }
        } catch (t: Throwable) {
            YtResolver.fail("Vimeo: " + t.javaClass.simpleName + ": " + (t.message ?: "unknown"))
        }
    }
}
