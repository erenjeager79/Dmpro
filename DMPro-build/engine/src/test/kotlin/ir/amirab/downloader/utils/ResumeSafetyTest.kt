package ir.amirab.downloader.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumeSafetyTest {
    @Test
    fun weakEtagsCannotAuthorizeIfRange() {
        assertEquals(null, DownloadIdentityValidator.strongETag("W/\"abc\""))
        assertEquals("\"abc\"", DownloadIdentityValidator.strongETag("\"abc\""))
    }

    @Test
    fun matchingEtagStillRequiresKnownResourceLocation() {
        val saved = DownloadIdentityValidator.Identity(10, "\"abc\"", null, "identity")
        val remote = DownloadIdentityValidator.Identity(10, "\"abc\"", null, "identity")
        assertEquals(
            DownloadIdentityValidator.Decision.SAFE_RESUME,
            DownloadIdentityValidator.compare(saved, remote),
        )
        assertFalse(
            DownloadIdentityValidator.sameResourceLocation(
                null,
                "https://cdn.test/file",
            ),
        )
        assertTrue(
            DownloadIdentityValidator.sameResourceLocation(
                "https://cdn.test/file?id=7&token=old",
                "https://cdn.test/file?token=new&id=7",
            ),
        )
    }

    @Test
    fun checkpointsRejectMissingDurableBytes() {
        assertEquals(
            ResumeCheckpointValidator.Result.INVALID_STORAGE,
            ResumeCheckpointValidator.validate(
                ResumeCheckpointValidator.Checkpoint(0, 99, 50),
                durableRangeVerified = false,
                checksumValid = true,
                expectedTotal = 100,
            ),
        )
        assertEquals(
            ResumeCheckpointValidator.Result.CHECKSUM_FAILED,
            ResumeCheckpointValidator.validate(
                ResumeCheckpointValidator.Checkpoint(0, 99, 50),
                durableRangeVerified = true,
                checksumValid = false,
                expectedTotal = 100,
            ),
        )
    }
}
