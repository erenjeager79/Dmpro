package ir.amirab.downloader.utils

object ResumeCheckpointValidator {

    data class Checkpoint(
        val start: Long,
        val endInclusive: Long?,
        val nextByte: Long
    ) {
        val downloaded: Long
            get() = nextByte - start
    }

    enum class Result {
        EMPTY,
        VALID_PARTIAL,
        VALID_COMPLETE,
        INVALID_BOUNDARY,
        INVALID_POSITION,
        INVALID_STORAGE,
        CHECKSUM_FAILED,
        VERIFICATION_REQUIRED
    }

    fun validate(
        checkpoint: Checkpoint,
        durableRangeVerified: Boolean,
        checksumValid: Boolean?,
        expectedTotal: Long? = null
    ): Result {

        val start = checkpoint.start
        val end = checkpoint.endInclusive
        val current = checkpoint.nextByte

        if (start < 0L) {
            return Result.INVALID_BOUNDARY
        }

        if (expectedTotal != null &&
            expectedTotal < 0L
        ) {
            return Result.INVALID_BOUNDARY
        }

        if (end != null &&
            (end < start || end == Long.MAX_VALUE)
        ) {
            return Result.INVALID_BOUNDARY
        }

        if (current < start) {
            return Result.INVALID_POSITION
        }

        if (end != null && current > end + 1L) {
            return Result.INVALID_POSITION
        }

        if (expectedTotal != null) {

            if (start > expectedTotal ||
                current > expectedTotal
            ) {
                return Result.INVALID_BOUNDARY
            }

            if (end != null && end >= expectedTotal) {
                return Result.INVALID_BOUNDARY
            }
        }

        if (current == start) {
            return Result.EMPTY
        }

        if (!durableRangeVerified) {
            return Result.INVALID_STORAGE
        }

        if (checksumValid == false) {
            return Result.CHECKSUM_FAILED
        }

        if (checksumValid == null) {
            return Result.VERIFICATION_REQUIRED
        }

        if (end != null && current == end + 1L) {
            return Result.VALID_COMPLETE
        }

        return Result.VALID_PARTIAL
    }
}
