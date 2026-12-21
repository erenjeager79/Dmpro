package ir.amirab.downloader.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FileChecksumsTest {
    @Test
    fun checksumsDetectChangedBytesInsideARange() {
        val file = File.createTempFile("dmpro-integrity", ".bin")
        try {
            file.writeBytes(ByteArray(4096) { it.toByte() })
            val before = FileChecksums.sha256(file, 1024, 2048)

            file.writeBytes(
                file.readBytes().also { bytes ->
                    bytes[2048] = (bytes[2048] + 1).toByte()
                }
            )
            val after = FileChecksums.sha256(file, 1024, 2048)

            assertNotEquals(before, after)
        } finally {
            file.delete()
        }
    }

    @Test
    fun checksumRejectsRangesBeyondEndOfFile() {
        val file = File.createTempFile("dmpro-integrity", ".bin")
        try {
            file.writeBytes(ByteArray(16))
            assertEquals(null, FileChecksums.sha256(file, 8, 16))
        } finally {
            file.delete()
        }
    }
}
