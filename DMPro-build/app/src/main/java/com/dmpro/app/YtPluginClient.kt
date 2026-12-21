/*
 * DMPro — main app (Apache-2.0). Client side of the tier-3 plugin IPC.
 * The resolver itself lives in the separate GPL-3.0 APK (com.dmpro.ytplugin);
 * this file only speaks the Messenger contract to it. Keeping the GPL code in
 * its own APK is what keeps THIS app's license clean.
 */
package com.dmpro.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger

object YtPluginClient {

    const val PLUGIN_PKG = "com.dmpro.ytplugin"
    private const val PLUGIN_SERVICE = "$PLUGIN_PKG.ResolveService"
    private const val ACTION_RESOLVE = "com.dmpro.ytplugin.ACTION_RESOLVE"
    private const val WHAT_RESOLVE = 1
    private const val WHAT_OK = 2
    private const val TIMEOUT_MS = 60_000L

    data class StreamInfo(
        val url: String,
        val kind: String,       // muxed | video | audio
        val height: Int,
        val width: Int,
        val mimeType: String,
        val bitrate: Int
    )

    data class Resolution(
        val service: String,
        val title: String,
        val uploader: String,
        val streams: List<StreamInfo>
    )

    private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{6,}$")

    private fun queryValue(rawQuery: String?, key: String): String? =
        rawQuery?.split('&')
            ?.mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null
                else part.substring(0, idx) to part.substring(idx + 1)
            }
            ?.firstOrNull { it.first.equals(key, ignoreCase = true) }
            ?.second
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }

    /** Normalize mobile/shared YouTube links before handing them to NewPipe. */
    internal fun canonicalizePluginUrl(raw: String): String {
        val trimmed = raw.trim()
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return trimmed
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return trimmed
        if (host == "youtu.be") {
            val id = uri.path.orEmpty().trim('/').substringBefore('/').substringBefore('?')
            return if (VIDEO_ID.matches(id)) "https://www.youtube.com/watch?v=$id" else trimmed
        }
        val youtubeHost = host == "youtube.com" ||
            host.endsWith(".youtube.com") ||
            host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com")
        if (!youtubeHost) return trimmed

        val path = uri.path.orEmpty()
        val id = when {
            path == "/watch" -> queryValue(uri.rawQuery, "v")
            path.startsWith("/shorts/") -> path.substringAfter("/shorts/").substringBefore('/')
            path.startsWith("/embed/") -> path.substringAfter("/embed/").substringBefore('/')
            path.startsWith("/live/") -> path.substringAfter("/live/").substringBefore('/')
            path.startsWith("/v/") -> path.substringAfter("/v/").substringBefore('/')
            else -> null
        }
        return if (!id.isNullOrBlank() && VIDEO_ID.matches(id)) {
            "https://www.youtube.com/watch?v=$id"
        } else {
            "https://www.youtube.com" + path + (uri.rawQuery?.let { "?$it" } ?: "")
        }
    }

    /** Hosts the plugin's extractors actually know. v0.2: Niconico REMOVED —
     *  NewPipeExtractor 0.27.1 has only YouTube/SoundCloud/MediaCCC/PeerTube/
     *  Bandcamp; nicovideo links now fall through to the browser-sniff flow
     *  instead of failing in the plugin. Dailymotion + Vimeo = hand-rolled
     *  JSON API resolvers inside the plugin. Anything else keeps browser sniff. */
    fun matches(url: String): Boolean {
        val normalized = canonicalizePluginUrl(url)
        val host = try {
            java.net.URI(normalized).host?.lowercase() ?: return false
        } catch (t: Throwable) {
            return false
        }
        return host.endsWith("youtube.com") || host == "youtu.be" ||
            host.endsWith("soundcloud.com") ||
            host.endsWith("bandcamp.com") ||
            host.endsWith("media.ccc.de") || host == "media.ccc.de" ||
            host.contains("peertube") || host.endsWith("framatube.org") ||
            host.endsWith("dailymotion.com") || host == "dai.ly" ||
            host.endsWith("vimeo.com") || host == "vimeo.com"
    }

    /** One row of the v1.4 quality picker (360/720/1080...). mergeAudio = the
     *  v1.5 DASH pair: when set, tapping the row downloads video+audio as two
     *  parts and muxes them losslessly (DashMerge). */
    data class QualityOption(
        val label: String,
        val stream: StreamInfo,
        val mergeAudio: StreamInfo? = null
    )

    /** v1.4: group streams into one row per quality. Muxed (video+audio) wins a
     *  height bucket; video-only fills heights WITHOUT muxed and is labeled
     *  honestly ("video-only, no audio track"); best audio gets its own row.
     *  Sorted high -> low. Streams with no usable height (m3u8 etc.) fall back
     *  to one "Best available" row. */
    fun qualityOptions(streams: List<StreamInfo>): List<QualityOption> {
        val opts = ArrayList<QualityOption>()
        val muxed = streams.filter { it.kind == "muxed" && it.height > 0 }
            .groupBy { it.height }
        for (h in muxed.keys.sortedDescending()) {
            val best = muxed[h]!!.maxByOrNull { it.bitrate } ?: continue
            opts.add(QualityOption(h.toString() + "p - video + audio (" + extOf(best) + ")", best))
        }
        val bestAudio = streams.filter { it.kind == "audio" }.maxByOrNull { it.bitrate }
        if (bestAudio != null) {
            val kbps = if (bestAudio.bitrate > 0) " " + (bestAudio.bitrate / 1000) + " kbps" else ""
            opts.add(QualityOption("Audio only" + kbps + " (" + extOf(bestAudio) + ")", bestAudio))
        }
        val vonly = streams.filter {
            it.kind == "video" && it.height > 0 && !muxed.containsKey(it.height)
        }.groupBy { it.height }
        for (h in vonly.keys.sortedDescending()) {
            val best = vonly[h]!!.maxByOrNull { it.bitrate } ?: continue
            if (bestAudio != null) {
                // v1.5: video-only + audio = mergeable pair — honest label
                opts.add(QualityOption(h.toString() + "p - video + audio (2-file merge)", best, bestAudio))
            } else {
                opts.add(QualityOption(h.toString() + "p - video-only, no audio track (" + extOf(best) + ")", best))
            }
        }
        if (opts.isEmpty()) {
            val best = pickBest(streams) ?: return opts
            opts.add(QualityOption("Best available (auto) (" + extOf(best) + ")", best))
        }
        return opts
    }

    fun extOf(s: StreamInfo): String = when {
        s.mimeType.contains("mpegurl") -> "m3u8"
        s.mimeType.contains("audio/mp4") -> "m4a"
        s.mimeType.contains("audio/webm") -> "webm"
        s.mimeType.contains("webm") -> "webm"
        s.kind == "audio" -> "m4a"
        else -> "mp4"
    }

    /** Prefer the single-file muxed stream (video+audio); else best audio; else
     *  best video-only (caller labels it honestly). */
    fun pickBest(streams: List<StreamInfo>): StreamInfo? {
        val muxed = streams.filter { it.kind == "muxed" }
        if (muxed.isNotEmpty()) return muxed.maxByOrNull { it.height * 1000 + it.bitrate }
        val audio = streams.filter { it.kind == "audio" }
        if (audio.isNotEmpty()) return audio.maxByOrNull { it.bitrate }
        val video = streams.filter { it.kind == "video" }
        return video.maxByOrNull { it.height * 1000 + it.bitrate }
    }

    fun fileName(title: String, s: StreamInfo): String {
        val suffix = when {
            s.mimeType.contains("mpegurl") -> ".m3u8"
            s.mimeType.contains("audio/mp4") -> ".m4a"
            s.mimeType.contains("audio/webm") -> ".weba"
            s.mimeType.contains("webm") -> ".webm"
            s.kind == "audio" -> ".m4a"
            else -> ".mp4"
        }
        val clean = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
            .ifBlank { "video" }
            .take(90)
        return clean + suffix
    }

    fun resolve(ctx: Context, url: String, onDone: (Result<Resolution>) -> Unit) {
        val normalizedUrl = canonicalizePluginUrl(url)
        val intent = Intent(ACTION_RESOLVE).setClassName(PLUGIN_PKG, PLUGIN_SERVICE)
        val appCtx = ctx.applicationContext
        var finished = false
        lateinit var conn: ServiceConnection
        val timeout = Handler(Looper.getMainLooper())
        fun finish(r: Result<Resolution>) {
            if (finished) return
            finished = true
            timeout.removeCallbacksAndMessages(null)
            runCatching { appCtx.unbindService(conn) }
            onDone(r)
        }
        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val remote = Messenger(service ?: run {
                    finish(Result.failure(Exception("plugin binder is null")))
                    return
                })
                val reply = Messenger(object : Handler(Looper.getMainLooper()) {
                    override fun handleMessage(msg: Message) {
                        val json = msg.data?.getString("json") ?: "{}"
                        try {
                            val o = org.json.JSONObject(json)
                            if (msg.what != WHAT_OK || !o.optBoolean("ok", false)) {
                                finish(Result.failure(Exception(o.optString("error", "plugin error"))))
                                return
                            }
                            val arr = o.optJSONArray("streams") ?: org.json.JSONArray()
                            val list = ArrayList<StreamInfo>(arr.length())
                            for (i in 0 until arr.length()) {
                                val s = arr.optJSONObject(i) ?: continue
                                list.add(
                                    StreamInfo(
                                        url = s.optString("url"),
                                        kind = s.optString("kind"),
                                        height = s.optInt("height"),
                                        width = s.optInt("width"),
                                        mimeType = s.optString("mimeType"),
                                        bitrate = s.optInt("bitrate")
                                    )
                                )
                            }
                            finish(
                                Result.success(
                                    Resolution(
                                        service = o.optString("service", "plugin"),
                                        title = o.optString("title", ""),
                                        uploader = o.optString("uploader", ""),
                                        streams = list
                                    )
                                )
                            )
                        } catch (t: Throwable) {
                            finish(Result.failure(Exception("plugin reply parse: " + (t.message ?: "unknown"))))
                        }
                    }
                })
                val m = Message.obtain(null, WHAT_RESOLVE)
                m.data = Bundle().apply { putString("url", normalizedUrl) }
                m.replyTo = reply
                try {
                    remote.send(m)
                } catch (t: Throwable) {
                    finish(Result.failure(Exception("plugin send failed: " + (t.message ?: "unknown"))))
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                finish(Result.failure(Exception("plugin process died")))
            }
        }
        val bound = try {
            appCtx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (sec: SecurityException) {
            finish(Result.failure(Exception("Android blocked the YT plugin service - uninstall old com.dmpro.ytplugin builds, install the matching 0.2.2 plugin, then retry")))
            return
        }
        if (!bound) {
            finish(Result.failure(Exception("DMPro YT Plugin not installed (ytplugin-debug.apk from Drive)")))
            return
        }
        timeout.postDelayed({
            finish(Result.failure(Exception("plugin timeout after 60s (extraction stuck)")))
        }, TIMEOUT_MS)
    }
}
