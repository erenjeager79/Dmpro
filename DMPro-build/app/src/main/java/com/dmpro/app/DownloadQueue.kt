package com.dmpro.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import ir.amirab.downloader.DownloadManagerEvents
import ir.amirab.downloader.downloaditem.DownloadStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.util.Calendar

/**
 * Owns the "how many downloads run at once" policy — this module decides
 * start / promote / queue and nothing else does (anti-TurboDM rule).
 *
 * - New downloads wait in FIFO order while activeCount >= maxActive.
 * - Any slot that frees up (completed / paused / errored / removed) promotes
 *   the next queued download automatically.
 * - A manual Resume always starts immediately — user intent beats the limit.
 */
object DownloadQueue {
    private const val PREFS = "dmpro_queue"
    private const val KEY_MAX = "max_active"
    private const val KEY_QUEUE = "queued_ids"
    private const val KEY_SCHEDULE_ENABLED = "schedule_enabled"
    private const val KEY_SCHEDULE_START = "schedule_start_minute"
    private const val KEY_SCHEDULE_END = "schedule_end_minute"
    private val queue = ArrayDeque<Long>()
    private val streamQueue = ArrayDeque<Long>()
    private lateinit var prefs: SharedPreferences
    private lateinit var appCtx: Context
    private val wakeHandler = Handler(Looper.getMainLooper())
    private val wakeRunnable = Runnable { kick() }

    /** REFINED Phase 4: true only on Wi-Fi/Ethernet - the Wi-Fi-only gate. */
    fun onWifi(): Boolean {
        if (!::appCtx.isInitialized) return true
        return runCatching {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
        }.getOrDefault(true)
    }

    private fun wifiGateClosed(): Boolean =
        ::appCtx.isInitialized && BrowserPrefs.wifiOnly(appCtx) && !onWifi()

    /** Re-check the gates (network changed, setting toggled). */
    fun kick() {
        EngineRepo.scope.launch { pump() }
    }

    @Volatile
    private var globallyPaused = false

    var maxActive: Int = 3
        private set

    var scheduleEnabled: Boolean = false
        private set
    var scheduleStartMinute: Int = 150
        private set
    var scheduleEndMinute: Int = 450
        private set

    /** Item 14 support: Pause all freezes promotion; Resume all unfreezes. */
    fun setGloballyPaused(paused: Boolean) {
        globallyPaused = paused
        if (!paused) EngineRepo.scope.launch { pump() }
    }

    /** Item 13: drag-reorder of queued downloads (priority). */
    fun reorder(orderedIds: List<Long>) {
        synchronized(queue) {
            queue.clear()
            queue.addAll(orderedIds)
            persistQueueLocked()
        }
        EngineRepo.scope.launch { pump() }
    }

    fun queuedIds(): List<Long> = synchronized(queue) { queue.toList() }

    fun install(scope: CoroutineScope, context: Context) {
        appCtx = context.applicationContext
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        maxActive = prefs.getInt(KEY_MAX, 3)
        scheduleEnabled = prefs.getBoolean(KEY_SCHEDULE_ENABLED, false)
        scheduleStartMinute = prefs.getInt(KEY_SCHEDULE_START, 150)
        scheduleEndMinute = prefs.getInt(KEY_SCHEDULE_END, 450)
        synchronized(queue) {
            queue.clear()
            runCatching {
                val saved = JSONArray(prefs.getString(KEY_QUEUE, "[]"))
                for (i in 0 until saved.length()) {
                    val id = saved.getLong(i)
                    if (id > 0 && !queue.contains(id)) queue.addLast(id)
                }
            }
        }
        // Phase 4: when Wi-Fi arrives, held downloads start by themselves.
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            cm.registerDefaultNetworkCallback(object :
                android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    kick()
                }
            })
        }
        scope.launch {
            EngineRepo.manager.listOfJobsEvents.collect { ev ->
                when (ev) {
                    is DownloadManagerEvents.OnJobCompleted,
                    is DownloadManagerEvents.OnJobCanceled,
                    is DownloadManagerEvents.OnJobRemoved,
                    -> pump()
                    else -> {}
                }
            }
        }
    }

    fun setMaxActive(n: Int) {
        maxActive = n
        runCatching { prefs.edit().putInt(KEY_MAX, n).apply() }
        EngineRepo.scope.launch { pump() }
    }

    fun setSchedule(enabled: Boolean, startMinute: Int, endMinute: Int) {
        scheduleEnabled = enabled
        scheduleStartMinute = startMinute.coerceIn(0, 1439)
        scheduleEndMinute = endMinute.coerceIn(0, 1439)
        prefs.edit()
            .putBoolean(KEY_SCHEDULE_ENABLED, scheduleEnabled)
            .putInt(KEY_SCHEDULE_START, scheduleStartMinute)
            .putInt(KEY_SCHEDULE_END, scheduleEndMinute)
            .apply()
        kick()
    }

    fun scheduleLabel(): String {
        if (!scheduleEnabled) return "Off"
        fun fmt(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)
        return "${fmt(scheduleStartMinute)} to ${fmt(scheduleEndMinute)}"
    }

    /** A newly added download enters the system here. */
    fun submitStream(id: Long) {
        synchronized(streamQueue) { streamQueue.addLast(id) }
        if (!globallyPaused) EngineRepo.scope.launch { pump() }
    }

    fun submit(id: Long, forceStart: Boolean = false) {
        // Phase 4: Wi-Fi-only holds EVERYTHING (even direct starts) as queued.
        if (wifiGateClosed()) {
            synchronized(queue) { queue.addLast(id) }
            persistQueue()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    android.widget.Toast.makeText(
                        appCtx,
                        "Wi-Fi only is ON - queued, starts on Wi-Fi",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
            return
        }
        if (forceStart) {
            EngineRepo.scope.launch { EngineRepo.startNow(id) }
            return
        }
        synchronized(queue) { queue.addLast(id) }
        persistQueue()
        if (!globallyPaused) EngineRepo.scope.launch { pump() }
    }

    /** User tapped Resume: start now even above the limit. */
    fun manualStart(id: Long) {
        synchronized(queue) {
            queue.remove(id)
            persistQueueLocked()
        }
        EngineRepo.scope.launch { EngineRepo.startNow(id) }
    }

    fun remove(id: Long) {
        synchronized(queue) {
            queue.remove(id)
            streamQueue.remove(id)
            persistQueueLocked()
        }
    }

    private suspend fun pump() {
        if (globallyPaused) return
        if (wifiGateClosed()) return // Wi-Fi only: stay queued, start on Wi-Fi
        if (scheduleGateClosed()) {
            scheduleWake()
            return
        }
        // SpeedPass2 S3: slots are counted per start. The old code computed
        // roomAvailable ONCE before the loop, so a single pump() started
        // the entire queue at once, defeating maxActive and splitting
        // bandwidth across every queued download simultaneously.
        var slotsUsed = activeCount()
        while (true) {
            if (slotsUsed >= maxActive) return
            val nextStream = synchronized(streamQueue) {
                if (streamQueue.isEmpty()) null else streamQueue.removeFirst()
            }
            if (nextStream != null) {
                EngineRepo.startStreamJob(nextStream)
                slotsUsed++
                continue
            }
            val nextId = synchronized(queue) {
                if (queue.isEmpty()) null else queue.removeFirst()
            } ?: return
            val item = EngineRepo.dlDb.getById(nextId)
            if (item == null) {
                synchronized(queue) {
                    queue.addLast(nextId)
                    persistQueueLocked()
                }
                return
            }
            if (item.status == DownloadStatus.Added) {
                EngineRepo.startNow(nextId)
                slotsUsed++
            }
        }
    }

    private fun scheduleGateClosed(): Boolean {
        if (!scheduleEnabled) return false
        val now = Calendar.getInstance()
        val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val inside = if (scheduleStartMinute <= scheduleEndMinute) {
            minute in scheduleStartMinute..scheduleEndMinute
        } else {
            minute >= scheduleStartMinute || minute <= scheduleEndMinute
        }
        return !inside
    }

    private fun scheduleWake() {
        if (!scheduleEnabled) return
        val now = Calendar.getInstance()
        val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val target = if (scheduleStartMinute <= scheduleEndMinute) {
            if (minute < scheduleStartMinute) scheduleStartMinute else scheduleStartMinute + 1440
        } else {
            if (minute in (scheduleEndMinute + 1)..scheduleStartMinute) scheduleStartMinute else scheduleStartMinute + 1440
        }
        val delay = ((target - minute) * 60_000L).coerceAtLeast(30_000L)
        wakeHandler.removeCallbacks(wakeRunnable)
        wakeHandler.postDelayed(wakeRunnable, delay)
    }

    private fun persistQueue() {
        synchronized(queue) { persistQueueLocked() }
    }

    private fun persistQueueLocked() {
        if (!::prefs.isInitialized) return
        val arr = JSONArray()
        queue.forEach { arr.put(it) }
        prefs.edit().putString(KEY_QUEUE, arr.toString()).apply()
    }

    private suspend fun activeCount(): Int =
        EngineRepo.dlDb.getAll().count { it.status == DownloadStatus.Downloading } +
            StreamJobRegistry.activeCount()
}




