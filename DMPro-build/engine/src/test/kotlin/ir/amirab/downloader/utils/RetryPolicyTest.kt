package ir.amirab.downloader.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class RetryPolicyTest {
    @Test
    fun retryDelaysUseOneSharedBackoffPolicy() {
        assertEquals(10_000L, RetryPolicy.jobDelay(1))
        assertEquals(30_000L, RetryPolicy.jobDelay(2))
        assertEquals(90_000L, RetryPolicy.jobDelay(3))
        assertEquals(90_000L, RetryPolicy.jobDelay(4))
    }

    @Test
    fun retryLimitsAreBounded() {
        assertEquals(5, RetryPolicy.MAX_PART_RETRIES)
        assertEquals(3, RetryPolicy.MAX_JOB_RETRIES)
    }
}
