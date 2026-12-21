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
 * Dailymotion: www.dailymotion.com/player/metadata/video/{id} (the endpoint
 * the web player calls) -> "qualities" map. Progressive mp4 entries become
 * muxed rows; HLS-only videos return the m3u8 as one honest stream (the main
 * app routes it through the engine/NRE streamMode path). The public API v1
 * "formats" field is gone — do not use api.dailymotion.com for stream URLs.
 * Signed URLs are short-lived: download immediately.
 */
object DailymotionResolver {

    private val idRe = Regex("(?:dailymotion\\.com/(?:embed/)?video/|dai\\.ly/)([A-Za-z0-9]+)")

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Contract JSON string, or null when the URL is not a Dailymotion link. */
    fun resolve(url: String): String? {
        val m = idRe.find(url) ?: return null
        val id = m.groupValues[1]
        return try {
            val req = Request.Builder()
                .url("https://www.dailymotion.com/player/metadata/video/" + id)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
                )
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return YtResolver.fail("Dailymotion metadata HTTP " + resp.code)
                val body = resp.body?.string() ?: return YtResolver.fail("Dailymotion metadata empty body")
                val o = JSONObject(body)
                if (o.has("error")) {
                    val msg = (o.opt("error") as? JSONObject)?.optString("message", "unknown")
                        ?: o.optString("error", "unknown")
                    return YtResolver.fail("Dailymotion: " + msg)
                }
                val qualities = o.optJSONObject("qualities")
                    ?: return YtResolver.fail("Dailymotion: no qualities in metadata (private/removed/password video?)")
                var hlsUrl = ""
                val streams = JSONArray()
                for (key in qualities.keys()) {
                    val arr = qualities.optJSONArray(key) ?: continue
                    for (i in 0 until arr.length()) {
                        val e = arr.optJSONObject(i) ?: continue
                        val u = e.optString("url")
                        if (u.isNullOrBlank()) continue
                        val type = e.optString("type", "")
                        if (type.contains("mpegurl")) {
                            if (hlsUrl.isEmpty()) hlsUrl = u
                        } else if (type.startsWith("video/")) {
                            val h = key.toIntOrNull() ?: continue
                            val s = JSONObject()
                            s.put("url", u)
                            s.put("kind", "muxed")
                            s.put("height", h)
                            s.put("width", 0)
                            s.put("mimeType", type)
                            s.put("bitrate", 0)
                            streams.put(s)
                        }
                    }
                }
                if (streams.length() == 0 && hlsUrl.isNotEmpty()) {
                    // HLS-only video: one honest stream row, engine streamMode handles it
                    val s = JSONObject()
                    s.put("url", hlsUrl)
                    s.put("kind", "muxed")
                    s.put("height", 0)
                    s.put("width", 0)
                    s.put("mimeType", "application/x-mpegURL")
                    s.put("bitrate", 0)
                    streams.put(s)
                }
                if (streams.length() == 0) {
                    return YtResolver.fail("Dailymotion: no stream URLs in player metadata")
                }
                val owner = o.optJSONObject("owner")
                JSONObject().apply {
                    put("ok", true)
                    put("service", "Dailymotion")
                    put("title", o.optString("title", ""))
                    put("uploader", owner?.optString("screenname", owner.optString("username", "")) ?: "")
                    put("streams", streams)
                }.toString()
            }
        } catch (t: Throwable) {
            YtResolver.fail("Dailymotion: " + t.javaClass.simpleName + ": " + (t.message ?: "unknown"))
        }
    }
}
