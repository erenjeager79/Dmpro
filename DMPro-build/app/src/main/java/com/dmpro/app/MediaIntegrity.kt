package com.dmpro.app

import android.content.Context
import ir.amirab.downloader.exception.MediaValidationException
import ir.amirab.downloader.utils.FileChecksums
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object MediaIntegrity {
    data class Inspection(
        val valid: Boolean,
        val hasVideo: Boolean = false,
        val hasAudio: Boolean = false,
        val hasSubtitle: Boolean = false,
        val durationSeconds: Double = 0.0,
        val message: String = "",
        val mime: String = "",
    )

    private val verifiedIds = ConcurrentHashMap<Long, Boolean>()
    private val mediaExtensions = setOf(
        "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "wmv", "ogv", "3gp",
        "ts", "m2ts", "m4s", "cmfv", "cmfa", "mp3", "m4a", "aac", "flac", "wav",
        "ogg", "opus",
    )
    private val subtitleExtensions = setOf("srt", "ass", "ssa", "vtt", "sub", "sup")

    fun integrityVerified(id: Long): Boolean = verifiedIds[id] == true

    fun isSubtitle(file: File): Boolean =
        file.extension.lowercase() in subtitleExtensions

    fun isMedia(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L || isSubtitle(file)) return false
        val ext = file.extension.lowercase()
        if (ext in mediaExtensions) return true
        return runCatching {
            file.inputStream().use { input ->
                val head = ByteArray(16)
                val n = input.read(head)
                n >= 4 && (
                    head.copyOfRange(0, minOf(n, 4)).contentEquals(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())) ||
                        head.copyOfRange(0, minOf(n, 4)).contentEquals(byteArrayOf(0x4F, 0x67, 0x67, 0x53)) ||
                        head.copyOfRange(0, minOf(n, 3)).contentEquals(byteArrayOf(0x49, 0x44, 0x33)) ||
                        n >= 12 && head.copyOfRange(4, 8).contentEquals(byteArrayOf(0x66, 0x74, 0x79, 0x70)) ||
                        n >= 1 && head[0] == 0x47.toByte()
                    )
            }
        }.getOrDefault(false)
    }

    fun validateOrThrow(context: Context, id: Long, file: File, name: String) {
        if (!file.exists() || file.length() <= 0L) {
            throw MediaValidationException("output file is missing or empty")
        }
        if (!isMedia(file)) {
            verifiedIds[id] = true
            return
        }
        val result = inspect(context, file)
        if (!result.valid) {
            verifiedIds[id] = false
            throw MediaValidationException(
                "media integrity failed for $name: " +
                    result.message.ifBlank { "container/track validation failed" }
            )
        }
        val lower = name.lowercase()
        if (lower.substringAfterLast('.', "") in setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "m2ts") &&
            !result.hasVideo
        ) {
            throw MediaValidationException("video output has no readable video track")
        }
        if (result.durationSeconds <= 0.0) {
            throw MediaValidationException("media output has no readable duration")
        }
        verifiedIds[id] = true
    }

    fun inspect(context: Context, file: File): Inspection {
        if (!file.isFile || file.length() <= 0L) {
            return Inspection(false, message = "file is missing or empty", mime = mimeFor(file))
        }
        if (isSubtitle(file)) {
            return Inspection(true, hasSubtitle = true, message = "subtitle sidecar", mime = subtitleMime(file))
        }
        val ffmpeg = File(context.applicationInfo.nativeLibraryDir, "libdmpro_ffmpeg.so")
        if (!ffmpeg.exists()) {
            return structuralInspection(file)
        }
        return runCatching {
            val cmd = listOf(
                ffmpeg.absolutePath,
                "-nostdin", "-hide_banner", "-loglevel", "info", "-xerror",
                "-i", file.absolutePath,
                "-map", "0", "-c", "copy", "-f", "null", "-"
            )
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val log = proc.inputStream.bufferedReader().readLines()
            val code = proc.waitFor()
            val text = log.joinToString("\n")
            val duration = Regex("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)")
                .find(text)
                ?.groupValues
                ?.drop(1)
                ?.map { it.toDoubleOrNull() ?: 0.0 }
                ?.let { it[0] * 3600 + it[1] * 60 + it[2] }
                ?: 0.0
            val hasVideo = Regex("(?i)Stream #[^\\n]*Video:").containsMatchIn(text)
            val hasAudio = Regex("(?i)Stream #[^\\n]*Audio:").containsMatchIn(text)
            val hasSubtitle = Regex("(?i)Stream #[^\\n]*Subtitle:").containsMatchIn(text)
            val message = log.lastOrNull { it.isNotBlank() }?.take(240).orEmpty()
            Inspection(
                valid = code == 0 && (hasVideo || hasAudio),
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                hasSubtitle = hasSubtitle,
                durationSeconds = duration,
                message = message,
                mime = mimeFor(file, hasVideo, hasAudio),
            )
        }.getOrElse {
            structuralInspection(file).copy(message = it.message ?: it.javaClass.simpleName)
        }
    }

    fun sha256(file: File): String? =
        FileChecksums.sha256(file, 0L, file.length())

    fun mimeFor(file: File, hasVideo: Boolean = true, hasAudio: Boolean = false): String {
        return when (file.extension.lowercase()) {
            "mkv" -> "video/x-matroska"
            "webm" -> if (hasVideo) "video/webm" else "audio/webm"
            "mp4", "m4v" -> if (hasVideo) "video/mp4" else "audio/mp4"
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg", "opus" -> if (hasVideo) "video/ogg" else "audio/ogg"
            "ts", "m2ts" -> "video/mp2t"
            else -> "application/octet-stream"
        }
    }

    private fun subtitleMime(file: File): String = when (file.extension.lowercase()) {
        "vtt" -> "text/vtt"
        "srt", "sub" -> "application/x-subrip"
        "ass", "ssa" -> "text/x-ssa"
        else -> "text/plain"
    }

    private fun structuralInspection(file: File): Inspection {
        val valid = runCatching {
            val head = ByteArray(16)
            file.inputStream().use { it.read(head) }
            val matroska = head.copyOfRange(0, 4).contentEquals(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))
            val mp4 = head.size >= 12 && head.copyOfRange(4, 8).contentEquals(byteArrayOf(0x66, 0x74, 0x79, 0x70))
            matroska || mp4 || head[0] == 0x47.toByte()
        }.getOrDefault(false)
        return Inspection(
            valid = valid,
            hasVideo = true,
            message = if (valid) "structural media signature only" else "unrecognized media container",
            mime = mimeFor(file),
        )
    }
}
