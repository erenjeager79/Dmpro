package com.dmpro.app

import android.content.Context
import android.content.SharedPreferences
import ir.amirab.downloader.downloaditem.DownloadStatus
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Visible registry for N_m3u8DL-RE stream jobs. These jobs run outside the
 * normal download engine, so they need their own rows in the Downloads screen.
 */
object StreamJobRegistry {
    data class Job(
        val id: Long,
        val name: String,
        val url: String,
        val status: DownloadStatus,
        val message: String,
        val progressPercent: Int? = null,
        val createdAt: Long = System.currentTimeMillis(),
    )

    private val jobs = ConcurrentHashMap<Long, Job>()
    private val nextId = AtomicLong(-1L)
    private var prefs: SharedPreferences? = null

    /** Keep stream rows across process restarts. A restored row is visible and
     *  can be removed, but the external NRE process cannot be resumed blindly. */
    fun install(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("dmpro_stream_jobs", Context.MODE_PRIVATE)
        val saved = runCatching { JSONArray(prefs?.getString("jobs", "[]") ?: "[]") }.getOrDefault(JSONArray())
        for (i in 0 until saved.length()) {
            val o = saved.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            if (id >= 0) continue
            jobs[id] = Job(
                id = id,
                name = o.optString("name", "Stream download"),
                url = o.optString("url", ""),
                status = runCatching { DownloadStatus.valueOf(o.optString("status", "Added")) }
                    .getOrDefault(DownloadStatus.Added)
                    .let { if (it == DownloadStatus.Downloading) DownloadStatus.Added else it },
                message = o.optString("message", "Restored - rescan the page if it did not finish"),
                progressPercent = if (o.has("progress")) o.optInt("progress") else null,
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
            )
            if (id < nextId.get()) nextId.set(id - 1)
        }
    }

    private fun persist() {
        val p = prefs ?: return
        val arr = JSONArray()
        jobs.values.sortedByDescending { it.createdAt }.forEach { job ->
            arr.put(JSONObject()
                .put("id", job.id)
                .put("name", job.name)
                .put("url", job.url)
                .put("status", job.status.name)
                .put("message", job.message)
                .put("createdAt", job.createdAt)
                .apply { job.progressPercent?.let { put("progress", it) } })
        }
        p.edit().putString("jobs", arr.toString()).apply()
    }

    fun create(name: String, url: String): Long {
        val id = nextId.decrementAndGet()
        jobs[id] = Job(id, name, url, DownloadStatus.Added, "Waiting for stream engine")
        persist()
        return id
    }

    fun update(
        id: Long,
        status: DownloadStatus,
        message: String,
        progressPercent: Int? = null,
    ) {
        val old = jobs[id] ?: return
        jobs[id] = old.copy(
            status = status,
            message = message.take(240),
            progressPercent = progressPercent ?: old.progressPercent,
        )
        persist()
    }

    fun remove(id: Long) {
        if (jobs.remove(id) != null) persist()
    }

    fun activeCount(): Int = jobs.values.count { it.status == DownloadStatus.Downloading }

    fun queuedCount(): Int = jobs.values.count { it.status == DownloadStatus.Added }

    fun get(id: Long): Job? = jobs[id]

    fun snapshot(): List<Job> =
        jobs.values.sortedWith(compareByDescending<Job> { it.createdAt }.thenByDescending { it.id })
}
