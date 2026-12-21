package com.dmpro.app

object ConnectionPolicy {

    const val AUTO_MAX = 16
    const val MANUAL_MAX = 32

    private const val MB = 1024L * 1024L

    fun initial(
        size: Long,
        rangeVerified: Boolean
    ): Int {

        if (!rangeVerified || size <= 0L) {
            return 1
        }

        // SpeedPass2 S1: size-based START count (this function existed but
        // was never called — everything started at 4). The engine falls
        // back to a single part when the server lacks Range support, so
        // starting wide on large files cannot corrupt anything.
        return when {
            size < 4L * MB -> 2
            size < 16L * MB -> 4
            size < 64L * MB -> 8
            size < 256L * MB -> 12
            else -> AUTO_MAX
        }
    }

    fun automaticMaximum(
        size: Long,
        rangeVerified: Boolean
    ): Int {

        if (!rangeVerified || size <= 0L) {
            return 1
        }

        return when {
            size < 2L * MB -> 1
            size < 8L * MB -> 4
            size < 32L * MB -> 8
            size < 128L * MB -> 12
            else -> AUTO_MAX
        }
    }

    fun minimumSegmentSize(size: Long): Long {
        return when {
            size <= 0L -> MB
            size < 100L * MB -> MB
            size < 500L * MB -> 2L * MB
            size < 2048L * MB -> 4L * MB
            else -> 8L * MB
        }
    }

    fun allowedConnections(
        requested: Int,
        size: Long,
        rangeVerified: Boolean,
        manual: Boolean,
        availableBudget: Int
    ): Int {

        if (availableBudget <= 0) {
            return 0
        }

        if (!rangeVerified || size <= 0L) {
            return 1
        }

        val ceiling = if (manual) {
            MANUAL_MAX
        } else {
            automaticMaximum(size, true)
        }

        val minimum = minimumSegmentSize(size)

        val segmentLimit = (size / minimum)
            .coerceIn(1L, MANUAL_MAX.toLong())
            .toInt()

        return minOf(
            requested.coerceAtLeast(1),
            ceiling,
            segmentLimit,
            availableBudget
        )
    }
}
