package com.dmpro.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

object NreRunner {
    @Volatile private var ready = false
    @Volatile private var execPath = ""

    private data class Candidate(
        val file: File,
        val inspection: MediaIntegrity.Inspection,
    )

    fun available(context: Context): Boolean = synchronized(this) {
        if (ready) return true
        if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) return false
        val nre = File(context.applicationInfo.nativeLibraryDir, "libdmpro_nre.so")
        if (!nre.exists()) return false
        val libDir = File(context.filesDir, "nre-libs").apply { mkdirs() }
        fun extract(src: String, dst: File) {
            val s = File(context.applicationInfo.nativeLibraryDir, src)
            if (s.exists() && !dst.exists()) s.copyTo(dst, overwrite = true)
        }
        extract("libdmpro_ssl.so", File(libDir, "libssl.so.3"))
        extract("libdmpro_crypto.so", File(libDir, "libcrypto.so.3"))
        val ca = File(libDir, "cacert.pem")
        if (!ca.exists()) runCatching {
            context.assets.open("cacert.pem").use { input ->
                ca.outputStream().use { input.copyTo(it) }
            }
        }
        execPath = nre.absolutePath
        ready = true
        true
    }

    suspend fun run(
        context: Context,
        url: String,
        name: String,
        headers: Map<String, String>,
        onStatus: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!available(app)) {
            onStatus("N_m3u8DL-RE not available on this device (arm64 only)")
            return@withContext
        }
        val nm = NotificationManagerCompat.from(app)
        runCatching {
            val ch = android.app.NotificationChannel(
                "dmpro-dl", "Downloads", android.app.NotificationManager.IMPORTANCE_LOW
            )
            (app.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                .createNotificationChannel(ch)
        }
        var lastText = ""
        fun say(t: String) {
            lastText = t
            onStatus(t)
            runCatching {
                nm.notify(2, NotificationCompat.Builder(app, "dmpro-dl")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("Stream: $name")
                    .setContentText(t.take(120))
                    .setOngoing(true)
                    .build())
            }
        }

        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dmpro:nre").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
        try {
            val safeName = name.substringBeforeLast('.')
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .take(120)
            val jobKey = safeName + "_" + System.currentTimeMillis()
            val outDir = File(
                app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir,
                "nre-out/$jobKey"
            ).apply { mkdirs() }
            val tmpDir = File(app.filesDir, "nre-tmp/$jobKey").apply { mkdirs() }
            val cmd = mutableListOf(
                execPath, url,
                "--save-dir", outDir.absolutePath,
                "--tmp-dir", tmpDir.absolutePath,
                "--save-name", safeName,
                "--auto-select",
                "--binary-merge",
                "--download-retry-count", "5",
                "--ffmpeg-binary-path",
                File(app.applicationInfo.nativeLibraryDir, "libdmpro_ffmpeg.so").absolutePath,
                "--decryption-engine", "FFMPEG",
            )
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) cmd += listOf("--header", "$k: $v")
            }
            val env = mapOf(
                "LD_LIBRARY_PATH" to File(app.filesDir, "nre-libs").absolutePath,
                "SSL_CERT_FILE" to File(app.filesDir, "nre-libs/cacert.pem").absolutePath,
                "SSL_CERT_DIR" to "/system/etc/security/cacerts",
            )
            say("Starting N_m3u8DL-RE (proven core)…")
            val proc = ProcessBuilder(cmd)
                .directory(tmpDir)
                .redirectErrorStream(true)
                .apply { environment().putAll(env) }
                .start()
            var last = ""
            proc.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val t = line.trim()
                    if (t.isEmpty()) continue
                    last = t
                    val interesting = t.contains('%') ||
                        t.contains("Downloading", true) || t.contains("Muxing", true) ||
                        t.contains("Merging", true) || t.contains("fail", true) ||
                        t.contains("error", true) || t.contains("Done", true)
                    if (interesting) say(t.take(120))
                }
            }
            val code = proc.waitFor()
            val produced = (outDir.listFiles() ?: emptyArray())
                .filter { it.isFile && it.length() > 0L && !isIgnoredOutput(it) }
                .map { Candidate(it, MediaIntegrity.inspect(app, it)) }
            val primary = selectPrimary(produced)
            if (code != 0 || primary == null) {
                val detail = primary?.inspection?.message
                    ?: produced.firstOrNull { !it.inspection.valid }?.inspection?.message
                    ?: last.ifEmpty { "no output" }
                say("N_m3u8DL-RE failed integrity/output check (exit $code) — $detail — parts kept")
                return@withContext
            }

            say("Validating merged media before publishing…")
            val publishedPrimary = publishVerified(app, primary.file, primary.file.name, primary.inspection)
            if (!publishedPrimary) {
                say("Output copy failed integrity check — parts kept in app folder")
                return@withContext
            }

            val sidecars = produced.filter {
                MediaIntegrity.isSubtitle(it.file) ||
                    (it.inspection.valid && it.file != primary.file &&
                        (it.inspection.hasVideo || it.inspection.hasAudio))
            }
            var sidecarsPublished = true
            sidecars.forEach { candidate ->
                val suffix = if (MediaIntegrity.isSubtitle(candidate.file)) {
                    candidate.file.extension
                } else {
                    if (candidate.inspection.hasVideo && !primary.inspection.hasVideo) "video." + candidate.file.extension
                    else if (candidate.inspection.hasAudio && !primary.inspection.hasAudio) "audio." + candidate.file.extension
                    else candidate.file.extension
                }
                val displayName = primary.file.nameWithoutExtension + "." + suffix
                if (!publishVerified(app, candidate.file, displayName, candidate.inspection)) {
                    sidecarsPublished = false
                }
            }

            if (sidecarsPublished) {
                runCatching { outDir.deleteRecursively() }
                runCatching { tmpDir.deleteRecursively() }
            }
            val where = "Download/DMPro"
            say(
                "Completed ✓ ${primary.file.name} → $where " +
                    "(integrity checked" +
                    (if (sidecars.isNotEmpty()) ", ${sidecars.size} sidecar track(s)" else "") +
                    ")"
            )
            runCatching {
                nm.notify(2, NotificationCompat.Builder(app, "dmpro-dl")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Completed ✓ ${primary.file.name}")
                    .setContentText("Saved to $where (integrity checked)")
                    .setOngoing(false)
                    .build())
            }
        } catch (t: Throwable) {
            say("N_m3u8DL-RE launch error: ${t.message} — parts kept")
        } finally {
            runCatching { wl.release() }
        }
    }

    private fun selectPrimary(candidates: List<Candidate>): Candidate? {
        return candidates
            .filter {
                !MediaIntegrity.isSubtitle(it.file) &&
                    it.inspection.valid &&
                    (it.inspection.hasVideo || it.inspection.hasAudio)
            }
            .maxByOrNull { candidate ->
                val i = candidate.inspection
                val extScore = when (candidate.file.extension.lowercase()) {
                    "mkv" -> 60
                    "mp4", "m4v" -> 55
                    "webm" -> 50
                    "mov" -> 45
                    "ts", "m2ts" -> 35
                    else -> 20
                }
                (if (i.hasVideo && i.hasAudio) 400 else if (i.hasVideo) 200 else 100) +
                    extScore + i.durationSeconds.toInt().coerceAtMost(100) +
                    (candidate.file.length() / (1024L * 1024L)).toInt().coerceAtMost(100)
            }
    }

    private fun isIgnoredOutput(file: File): Boolean =
        file.extension.lowercase() in setOf("tmp", "part", "json", "txt", "log", "nfo", "jpg", "jpeg", "png", "webp")

    private fun publishVerified(
        context: Context,
        file: File,
        displayName: String,
        inspection: MediaIntegrity.Inspection,
    ): Boolean {
        val sourceHash = MediaIntegrity.sha256(file) ?: return false
        val mime = if (MediaIntegrity.isSubtitle(file)) {
            when (file.extension.lowercase()) {
                "vtt" -> "text/vtt"
                "ass", "ssa" -> "text/x-ssa"
                else -> "application/x-subrip"
            }
        } else {
            inspection.mime.ifBlank { MediaIntegrity.mimeFor(file, inspection.hasVideo, inspection.hasAudio) }
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DMPro")
                }
                val uri = context.contentResolver
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return false
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                context.contentResolver.openOutputStream(uri)!!.use { raw ->
                    DigestOutputStream(raw, digest).use { out ->
                        file.inputStream().use { copied = copyAndCount(it, out) }
                    }
                }
                val destinationHash = digest.digest().joinToString("") { "%02x".format(it) }
                if (copied != file.length() || destinationHash != sourceHash) {
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    false
                } else {
                    true
                }
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "DMPro"
                ).apply { mkdirs() }
                val dst = File(dir, displayName)
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                DigestOutputStream(dst.outputStream(), digest).use { out ->
                    file.inputStream().use { copied = copyAndCount(it, out) }
                }
                val destinationHash = digest.digest().joinToString("") { "%02x".format(it) }
                if (copied != file.length() || destinationHash != sourceHash) {
                    dst.delete()
                    false
                } else {
                    MediaScannerConnection.scanFile(context, arrayOf(dst.absolutePath), null, null)
                    true
                }
            }
        }.getOrDefault(false)
    }

    private fun copyAndCount(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(1024 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            total += n
        }
        output.flush()
        return total
    }
}
