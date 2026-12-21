package com.dmpro.app

import android.content.Context
import android.content.SharedPreferences
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * One owner for automatic connection decisions. Manual choices are kept
 * separate from automatic measurements and never trigger probing.
 */
object AdaptiveScheduler {
    private val VALID_CONNECTIONS = intArrayOf(1, 2, 4, 8, 12, 16, 32)
    private const val PREFS = "dmpro_hosts"

    private lateinit var prefs: SharedPreferences
    private lateinit var performanceStore: HostPerformanceStore
    private val memory = ConcurrentHashMap<String, Int>()
    private val speedControllers = ConcurrentHashMap<Long, AdaptiveSpeedController>()
    private val throughputMonitors = ConcurrentHashMap<Long, ThroughputMonitor>()
    private val manualConnections = ConcurrentHashMap<Long, Int>()
    private val manualHosts = ConcurrentHashMap.newKeySet<String>()
    private val activeWorkers = ConcurrentHashMap<Long, Int>()

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        performanceStore = HostPerformanceStore(context)
        prefs.all.forEach { (key, value) ->
            if (key.startsWith("manual_host:")) {
                if (value == true) manualHosts.add(key.removePrefix("manual_host:"))
            } else {
                (value as? Int)?.takeIf { it in VALID_CONNECTIONS }?.let { memory[key] = it }
            }
        }
    }

    fun hostOf(link: String): String =
        runCatching { URI(link).host ?: "" }.getOrDefault("").lowercase()

    fun hostN(link: String): Int? = memory[hostOf(link)]?.takeIf { it in VALID_CONNECTIONS }

    fun initialN(): Int = 8

    /** Size-aware start count: big files begin wide instead of ramping. */
    fun initialN(sizeBytes: Long): Int =
        if (sizeBytes > 0L) ConnectionPolicy.initial(sizeBytes, true) else initialN()

    fun isManual(id: Long): Boolean = manualConnections.containsKey(id)

    fun isManualHost(link: String): Boolean = manualHosts.contains(hostOf(link))

    fun onManualChoice(link: String, n: Int?) {
        if (n != null) remember(link, n)
    }

    fun onManualChoice(id: Long, link: String, n: Int?) {
        if (n == null) {
            manualConnections.remove(id)
            clearManualHost(link)
            return
        }
        manualConnections[id] = n.coerceIn(1, ConnectionPolicy.MANUAL_MAX)
        remember(link, n)
    }

    private fun clearManualHost(url: String) {
        val host = hostOf(url)
        manualHosts.remove(host)
        runCatching {
            prefs.edit()
                .remove("manual_host:$host")
                .remove(host)
                .apply()
        }
        performanceStore.invalidate(url)
    }

    private fun remember(url: String, n: Int) {
        val host = hostOf(url)
        if (host.isEmpty() || n !in VALID_CONNECTIONS) return
        memory[host] = n
        manualHosts.add(host)
        runCatching {
            prefs.edit()
                .putInt(host, n)
                .putBoolean("manual_host:$host", true)
                .apply()
        }
        runCatching { performanceStore.save(url, n) }
    }

    private fun controllerFor(id: Long): AdaptiveSpeedController =
        speedControllers.computeIfAbsent(id) { AdaptiveSpeedController() }

    private fun monitorFor(id: Long): ThroughputMonitor =
        throughputMonitors.computeIfAbsent(id) { ThroughputMonitor() }

    private fun releaseSpeedState(id: Long) {
        speedControllers.remove(id)
        throughputMonitors.remove(id)
        activeWorkers.remove(id)
    }

    private fun availableBudget(id: Long): Int {
        val otherActive = activeWorkers.entries.sumOf { (key, value) ->
            if (key == id) 0 else value.coerceAtLeast(0)
        }
        return (ConnectionPolicy.MANUAL_MAX - otherActive).coerceAtLeast(0)
    }

    /** Compatibility entry point retained for existing callers. */
    fun tick(
        id: Long,
        link: String,
        speedBps: Long,
        partCount: Int,
        activeParts: Int = partCount,
        contentLength: Long = -1L,
    ): Int? {
        return tick(
            id = id,
            link = link,
            usefulDownloadedBytes = 0L,
            contentLength = contentLength,
            activeParts = activeParts,
            rangeVerified = partCount > 1,
            manualMode = false,
            speedBps = speedBps,
            partCount = partCount,
        )
    }

    /** Returns a new connection count to apply, or null to change nothing. */
    fun tick(
        id: Long,
        link: String,
        usefulDownloadedBytes: Long,
        contentLength: Long,
        activeParts: Int,
        rangeVerified: Boolean,
        manualMode: Boolean,
        speedBps: Long = 0L,
        partCount: Int = activeParts,
    ): Int? {
        activeWorkers[id] = activeParts.coerceAtLeast(0)
        if (manualMode || manualConnections.containsKey(id)) return null
        if (activeParts <= 0 || partCount <= 1) return null
        if (!rangeVerified || contentLength <= 0L) {
            return if (activeParts > 1) 1 else null
        }

        val budget = availableBudget(id)
        if (budget <= 0) return null
        val maximum = ConnectionPolicy.allowedConnections(
            requested = ConnectionPolicy.automaticMaximum(contentLength, true),
            size = contentLength,
            rangeVerified = true,
            manual = false,
            availableBudget = budget,
        )
        if (maximum <= 0) return null

        // SpeedPass2 S1 fast-path: jump straight to the size-based start
        // count instead of spending the first minute at 4 connections
        // while the measuring controller slowly ramps up.
        val desiredInitial = ConnectionPolicy.initial(contentLength, true).coerceAtMost(maximum)
        if (activeParts < desiredInitial) return desiredInitial

        val monitor = monitorFor(id)
        monitor.update(usefulDownloadedBytes, contentLength)
        val recommendation = controllerFor(id).tick(
            downloaded = usefulDownloadedBytes,
            total = contentLength,
            active = activeParts,
            maximum = maximum,
            rangeVerified = true,
            manual = false,
        )
        return recommendation
    }

    fun adjustmentRejected(id: Long) {
        speedControllers[id]?.adjustmentRejected()
    }

    /** Stops auto-tuning and releases measurement state for this download. */
    fun drop(id: Long) {
        manualConnections.remove(id)
        releaseSpeedState(id)
    }

    fun release(id: Long) {
        releaseSpeedState(id)
    }
}
