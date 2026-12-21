package ir.amirab.downloader.utils

object RetryPolicy {
    const val MAX_PART_RETRIES = 5
    const val PART_RETRY_DELAY_MS = 1_000L
    const val MAX_JOB_RETRIES = 3
    val JOB_RETRY_DELAYS_MS = longArrayOf(10_000L, 30_000L, 90_000L)

    fun jobDelay(attempt: Int): Long =
        JOB_RETRY_DELAYS_MS[(attempt - 1).coerceIn(0, JOB_RETRY_DELAYS_MS.lastIndex)]
}
