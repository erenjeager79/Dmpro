package com.dmpro.app

import android.os.SystemClock

class AdaptiveSpeedController {

    companion object {

        private val RUNGS = intArrayOf(
            1, 2, 4, 8, 12, 16
        )

        private const val WINDOW_MS = 3000L // SpeedPass2 S2: was 6000 — ramp twice as fast
        private const val COOLDOWN_MS = 4000L // SpeedPass2 S2: was 12000
        private const val THROTTLE_MS = 30000L

        private const val REQUIRED_GAIN = 1.05 // SpeedPass2 S2: was 1.10
        private const val SIGNIFICANT_DROP = 0.75
    }

    private var startedAt = -1L
    private var startedBytes = 0L
    private var measuredCount = 0

    private var baselineSpeed = 0.0
    private var baselineCount = 0

    private var testingIncrease = false
    private var cooldownUntil = 0L
    private var throttleUntil = 0L

    private var badWindows = 0

    @Synchronized
    fun reset() {

        startedAt = -1L
        startedBytes = 0L
        measuredCount = 0

        baselineSpeed = 0.0
        baselineCount = 0

        testingIncrease = false
        cooldownUntil = 0L
        throttleUntil = 0L

        badWindows = 0
    }

    private fun nextCount(
        current: Int,
        maximum: Int
    ): Int {

        return RUNGS.firstOrNull {
            it > current && it <= maximum
        } ?: current
    }

    private fun previousCount(
        current: Int
    ): Int {

        return RUNGS.lastOrNull {
            it < current
        } ?: 1
    }

    private fun beginWindow(
        now: Long,
        downloaded: Long,
        active: Int
    ) {
        startedAt = now
        startedBytes = downloaded
        measuredCount = active
    }

    @Synchronized
    fun onThrottled(
        current: Int,
        retryAfterMs: Long = 0L,
        now: Long = SystemClock.elapsedRealtime()
    ): Int {

        val delay = maxOf(
            THROTTLE_MS,
            retryAfterMs.coerceAtLeast(0L)
        )

        val until = if (delay > Long.MAX_VALUE - now) {
            Long.MAX_VALUE
        } else {
            now + delay
        }

        throttleUntil = maxOf(throttleUntil, until)
        cooldownUntil = throttleUntil

        testingIncrease = false
        baselineSpeed = 0.0
        baselineCount = 0
        startedAt = -1L

        badWindows = 0

        return previousCount(current)
    }

    @Synchronized
    fun tick(
        downloaded: Long,
        total: Long,
        active: Int,
        maximum: Int,
        rangeVerified: Boolean,
        manual: Boolean,
        now: Long = SystemClock.elapsedRealtime()
    ): Int? {

        if (manual || active <= 0 || maximum <= 0) {
            return null
        }

        if (!rangeVerified || total <= 0L) {
            return if (active > 1) 1 else null
        }

        val cap = maximum.coerceIn(
            1,
            ConnectionPolicy.AUTO_MAX
        )

        if (active > cap) {
            startedAt = -1L
            testingIncrease = false
            baselineSpeed = 0.0
            return cap
        }

        if (now < throttleUntil) {
            return null
        }

        val bytes = downloaded.coerceAtLeast(0L)
        val remaining = (total - bytes)
            .coerceAtLeast(0L)

        if (remaining == 0L) {
            return null
        }

        if (startedAt < 0L ||
            now < startedAt ||
            bytes < startedBytes ||
            active != measuredCount
        ) {

            if (bytes < startedBytes) {
                baselineSpeed = 0.0
                baselineCount = 0
                testingIncrease = false
            }

            beginWindow(now, bytes, active)
            return null
        }

        val elapsed = now - startedAt

        if (elapsed < WINDOW_MS) {
            return null
        }

        val delta = bytes - startedBytes

        val speed =
            delta.toDouble() * 1000.0 /
                elapsed.toDouble()

        beginWindow(now, bytes, active)

        if (testingIncrease) {

            if (active <= baselineCount) {
                return null
            }

            testingIncrease = false

            if (speed < baselineSpeed * REQUIRED_GAIN) {

                val restore = baselineCount
                    .coerceIn(1, cap)

                cooldownUntil = now + COOLDOWN_MS

                baselineSpeed = 0.0
                baselineCount = 0
                startedAt = -1L

                return if (restore != active) {
                    restore
                } else {
                    null
                }
            }

            baselineSpeed = speed
            baselineCount = active
            cooldownUntil = now + COOLDOWN_MS

            badWindows = 0

            return null
        }

        if (baselineSpeed > 0.0 &&
            speed < baselineSpeed * SIGNIFICANT_DROP
        ) {
            badWindows++
        } else {
            badWindows = 0
        }

        if (badWindows >= 2 && active > 1) {

            badWindows = 0

            baselineSpeed = 0.0
            baselineCount = 0

            cooldownUntil = now + COOLDOWN_MS
            startedAt = -1L

            return previousCount(active)
        }

        if (speed <= 0.0) {
            return null
        }

        if (baselineSpeed <= 0.0 ||
            baselineCount != active
        ) {
            baselineSpeed = speed
            baselineCount = active
        } else {
            baselineSpeed =
                baselineSpeed * 0.70 +
                    speed * 0.30
        }

        if (now < cooldownUntil ||
            badWindows > 0 ||
            active >= cap
        ) {
            return null
        }

        val next = nextCount(active, cap)

        if (next <= active) {
            return null
        }

        val minimum =
            ConnectionPolicy.minimumSegmentSize(total)

        if (remaining < minimum * next.toLong()) {
            return null
        }

        val estimatedRemainingSeconds =
            remaining.toDouble() / speed

        if (estimatedRemainingSeconds < 5.0) { // SpeedPass2 S2: was 12.0
            return null
        }

        baselineCount = active
        testingIncrease = true
        startedAt = -1L

        return next
    }

    @Synchronized
    fun adjustmentRejected() {

        testingIncrease = false
        startedAt = -1L

        baselineCount = 0
        baselineSpeed = 0.0

        cooldownUntil =
            SystemClock.elapsedRealtime() +
                COOLDOWN_MS
    }
}
