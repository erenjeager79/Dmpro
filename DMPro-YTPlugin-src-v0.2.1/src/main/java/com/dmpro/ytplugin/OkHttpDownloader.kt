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

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.util.concurrent.TimeUnit

/** OkHttp transport for NewPipeExtractor. */
class OkHttpDownloader : Downloader() {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    override fun execute(request: Request): Response {
        val method = request.httpMethod()
        val rawBody = request.dataToSend()
        val body = when {
            method == "GET" || method == "HEAD" -> null
            rawBody != null -> rawBody.toRequestBody(
                request.headers()["Content-Type"]?.firstOrNull()?.toMediaTypeOrNull()
            )
            else -> ByteArray(0).toRequestBody(null)
        }
        val builder = okhttp3.Request.Builder().url(request.url())
        request.headers().forEach { (name, values) ->
            values.forEach { builder.addHeader(name, it) }
        }
        builder.method(method, body)
        client.newCall(builder.build()).execute().use { resp ->
            val headers = HashMap<String, List<String>>()
            for (name in resp.headers.names()) {
                headers[name] = resp.headers.values(name)
            }
            return Response(
                resp.code,
                resp.message,
                headers,
                resp.body?.string(),
                resp.request.url.toString()
            )
        }
    }
}
