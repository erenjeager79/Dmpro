package ir.amirab.downloader.utils

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

object FileChecksums {
    fun sha256(file: File, start: Long, length: Long): String? {
        if (!file.isFile || start < 0L || length < 0L) return null
        if (start + length > file.length()) return null
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024 * 1024)
            RandomAccessFile(file, "r").use { input ->
                input.seek(start)
                var remaining = length
                while (remaining > 0L) {
                    val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, wanted)
                    if (read < 0) return null
                    digest.update(buffer, 0, read)
                    remaining -= read
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }
}
