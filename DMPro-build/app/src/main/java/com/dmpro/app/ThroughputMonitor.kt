package com.dmpro.app

import android.os.SystemClock

class ThroughputMonitor {

    data class Snapshot(
        val speedBps: Long,
        val averageBps: Long,
        val peakBps: Long,
        val etaSeconds: Long?,
        val downloadedBytes: Long
    )

    private var lastTime = -1L
    private var lastBytes = 0L
    private var measuredBytes = 0.0
    private var measuredMillis = 0.0
    private var smoothedSpeed = 0.0
    private var peakSpeed = 0L
    private var initialized = false

    @Synchronized
    fun reset() {
        lastTime = -1L
        lastBytes = 0L
        measuredBytes = 0.0
        measuredMillis = 0.0
        smoothedSpeed = 0.0
        peakSpeed = 0L
        initialized = false
    }

    @Synchronized
    fun update(
        downloaded: Long,
        total: Long = -1L,
        now: Long = SystemClock.elapsedRealtime()
    ): Snapshot {

        val bytes = downloaded.coerceAtLeast(0L)

        if (lastTime < 0L ||
            now < lastTime ||
            bytes < lastBytes
        ) {
            reset()
            lastTime = now
            lastBytes = bytes
            return snapshot(bytes, total)
        }

        val elapsed = now - lastTime

        if (elapsed < 500L) {
            return snapshot(bytes, total)
        }

        val delta = bytes - lastBytes

        val instant =
            delta.toDouble() * 1000.0 /
                elapsed.toDouble()

        val alpha = 1.0 -
            kotlin.math.exp(
                -elapsed.toDouble() / 2500.0
            )

        smoothedSpeed = if (!initialized) {
            instant
        } else {
            alpha * instant +
                (1.0 - alpha) * smoothedSpeed
        }

        initialized = true

        measuredBytes += delta.toDouble()
        measuredMillis += elapsed.toDouble()

        peakSpeed = maxOf(
            peakSpeed,
            smoothedSpeed.toLong()
        )

        lastTime = now
        lastBytes = bytes

        return snapshot(bytes, total)
    }

    private fun snapshot(
        bytes: Long,
        total: Long
    ): Snapshot {

        val speed = smoothedSpeed
            .toLong()
            .coerceAtLeast(0L)

        val average = if (measuredMillis > 0.0) {
            (measuredBytes * 1000.0 /
                measuredMillis).toLong()
        } else {
            0L
        }

        val eta = when {
            total < 0L -> null
            bytes >= total -> 0L
            speed <= 0L -> null
            else -> kotlin.math.ceil(
                (total - bytes).toDouble() /
                    speed.toDouble()
            ).toLong()
        }

        return Snapshot(
            speedBps = speed,
            averageBps = average,
            peakBps = peakSpeed,
            etaSeconds = eta,
            downloadedBytes = bytes
        )
    }
}
