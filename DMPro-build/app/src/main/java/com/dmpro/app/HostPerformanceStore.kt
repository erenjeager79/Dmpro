package com.dmpro.app

import android.content.Context
import java.net.URI
import java.util.Locale

class HostPerformanceStore(context: Context) {

    companion object {

        private const val EXPIRY_MS =
            7L * 24L * 60L * 60L * 1000L

        private const val MAX_ENTRIES = 256
    }

    private val prefs =
        context.applicationContext
            .getSharedPreferences(
                "dmpro_performance_v2",
                Context.MODE_PRIVATE
            )

    private fun host(url: String): String? {

        return runCatching {
            URI(url).host
                ?.lowercase(Locale.ROOT)
                ?.trimEnd('.')
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun recommended(
        url: String,
        defaultCount: Int,
        maximum: Int
    ): Int {

        if (maximum <= 0) return 0

        val fallback =
            defaultCount.coerceIn(1, maximum)

        val key = host(url) ?: return fallback

        val record = prefs.getString(key, null)
            ?: return fallback

        val values = record.split('|')

        if (values.size != 2) {
            return fallback
        }

        val count = values[0].toIntOrNull()
            ?: return fallback

        val time = values[1].toLongOrNull()
            ?: return fallback

        val now = System.currentTimeMillis()

        if (time > now || now - time > EXPIRY_MS) {
            prefs.edit().remove(key).apply()
            return fallback
        }

        return count.coerceIn(
            1,
            minOf(maximum, 8)
        )
    }

    @Synchronized
    fun save(
        url: String,
        stableCount: Int
    ) {

        val key = host(url) ?: return

        val count = stableCount.coerceIn(
            1,
            ConnectionPolicy.AUTO_MAX
        )

        val entries = prefs.all

        if (!entries.containsKey(key) &&
            entries.size >= MAX_ENTRIES
        ) {

            val oldest = entries.minByOrNull {
                it.value.toString()
                    .substringAfterLast('|')
                    .toLongOrNull() ?: 0L
            }

            if (oldest != null) {
                prefs.edit()
                    .remove(oldest.key)
                    .apply()
            }
        }

        prefs.edit()
            .putString(
                key,
                "$count|${System.currentTimeMillis()}"
            )
            .apply()
    }

    fun invalidate(url: String) {

        val key = host(url) ?: return

        prefs.edit().remove(key).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
