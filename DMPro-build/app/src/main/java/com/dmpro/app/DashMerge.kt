/*
 * DMPro — main app (Apache-2.0). v1.5 DASH merge.
 * YouTube-class extractors cap muxed (single-file) streams at 720p; anything
 * higher ships as separate video-only + audio tracks. This coordinator takes
 * the two completed engine jobs and losslessly muxes them with the bundled
 * static ffmpeg (libdmpro_ffmpeg.so — the same binary NRE remuxes with).
 * Failure policy: NEVER delete the parts; name the real ffmpeg cause.
 */
package com.dmpro.app

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

object DashMerge {

    private class Pending(
        var videoId: Long,
        var audioId: Long,
        val outName: String
    ) {
        val done = HashMap<Long, File>()
    }

    private val lock = Any()
    private val byId = HashMap<Long, Pending>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Register the two engine download ids of one merge pair. */
    fun watch(videoId: Long, audioId: Long, outName: String) {
        if (videoId < 0 || audioId < 0 || videoId == audioId) return
        synchronized(lock) {
            val p = Pending(videoId, audioId, outName)
            byId[videoId] = p
            byId[audioId] = p
        }
    }

    /** Keep a merge pair attached when expired-link recovery replaces an ID. */
    fun replaceDownloadId(oldId: Long, newId: Long) {
        if (oldId < 0 || newId < 0 || oldId == newId) return
        synchronized(lock) {
            val pending = byId.remove(oldId) ?: return
            when (oldId) {
                pending.videoId -> pending.videoId = newId
                pending.audioId -> pending.audioId = newId
                else -> {}
            }
            pending.done.remove(oldId)?.let { pending.done[newId] = it }
            byId[newId] = pending
        }
    }

    /** EngineRepo OnJobCompleted hook. file = the completed part on disk. */
    fun onPartDone(id: Long, file: File) {
        val p = synchronized(lock) {
            val p0 = byId[id] ?: return
            if (!file.exists() || file.length() == 0L) {
                byId.remove(p0.videoId)
                byId.remove(p0.audioId)
                notify("Merge aborted: part missing/empty — " + file.name)
                return
            }
            p0.done[id] = file
            if (p0.done.size < 2) return
            byId.remove(p0.videoId)
            byId.remove(p0.audioId)
            p0
        }
        scope.launch { merge(p) }
    }

    private fun merge(p: Pending) {
        val ctx = appContext ?: return
        val video = p.done[p.videoId] ?: return
        val audio = p.done[p.audioId] ?: return
        val out = File(video.parentFile, p.outName)
        val ffmpeg = File(ctx.applicationInfo.nativeLibraryDir, "libdmpro_ffmpeg.so")
        if (!ffmpeg.exists()) {
            notify("Merge failed: bundled ffmpeg missing (" + ffmpeg.absolutePath + ") — parts kept")
            return
        }
        notifyOngoing("Merging video + audio — " + p.outName)
        val cmd = listOf(
            ffmpeg.absolutePath,
            "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
            "-i", video.absolutePath,
            "-i", audio.absolutePath,
            "-map", "0:v:0", "-map", "1:a:0",
            "-c", "copy",
            out.absolutePath
        )
        try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            // drain fully BEFORE waitFor — never deadlock on a full pipe
            val log = proc.inputStream.bufferedReader().readLines()
            val code = proc.waitFor()
            val verified = if (code == 0 && out.exists() && out.length() > 0L) {
                verifyOutput(ffmpeg, out)
            } else {
                false to "ffmpeg merge did not produce a non-empty file"
            }
            if (code == 0 && verified.first) {
                runCatching { video.delete() }
                runCatching { audio.delete() }
                notify("Merged: " + p.outName)
            } else {
                runCatching { if (out.exists()) out.delete() }
                val tail = log.joinToString(" | ").trim().takeLast(300)
                notify(
                    "Merge failed validation (ffmpeg exit " + code + "): " +
                        (verified.second.ifBlank {
                            if (tail.isEmpty()) "no ffmpeg output" else tail
                        }) + " — parts kept"
                )
            }
        } catch (t: Throwable) {
            notify("Merge failed: " + (t.message ?: t.javaClass.simpleName) + " — parts kept")
        } finally {
            cancelOngoing()
        }
    }

    /** Container-level sanity check before raw parts are deleted. */
    private fun verifyOutput(ffmpeg: File, out: File): Pair<Boolean, String> {
        return try {
            val cmd = listOf(
                ffmpeg.absolutePath,
                "-nostdin", "-hide_banner", "-loglevel", "error",
                "-i", out.absolutePath,
                "-xerror", "-map", "0:v:0", "-map", "0:a:0", "-f", "null", "-"
            )
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val log = proc.inputStream.bufferedReader().readLines()
            val code = proc.waitFor()
            val tail = log.joinToString(" | ").trim().takeLast(300)
            (code == 0) to if (code == 0) "" else tail.ifBlank { "output container rejected by ffmpeg" }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun notify(msg: String) {
        runCatching {
            val nm = appContext!!.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                4,
                NotificationCompat.Builder(appContext!!, "dmpro-dl")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("DMPro merge")
                    .setContentText(msg)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                    .setOngoing(false)
                    .build()
            )
        }
    }

    private fun notifyOngoing(msg: String) {
        runCatching {
            val nm = appContext!!.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                5,
                NotificationCompat.Builder(appContext!!, "dmpro-dl")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("DMPro merge")
                    .setContentText(msg)
                    .setOngoing(true)
                    .build()
            )
        }
    }

    private fun cancelOngoing() {
        runCatching {
            (appContext!!.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(5)
        }
    }
}
