/*
 * SPDX-License-Identifier: MPL-2.0
 * Settings store for the forked adblock service (port of Orbit Browser's
 * Prefs surface used by AdblockService).
 */
package com.dmpro.app.adblock

import android.content.Context

class FilterPrefs(context: Context) {
    private val sp =
        context.applicationContext.getSharedPreferences("dmpro_adblock", Context.MODE_PRIVATE)

    var engineStamp: String
        get() = sp.getString("engine_stamp", "") ?: ""
        set(v) {
            sp.edit().putString("engine_stamp", v).apply()
        }

    var pendingBuildStamp: String
        get() = sp.getString("pending_stamp", "") ?: ""
        set(v) {
            sp.edit().putString("pending_stamp", v).apply()
        }

    var lastListUpdate: Long
        get() = sp.getLong("last_update", 0L)
        set(v) {
            sp.edit().putLong("last_update", v).apply()
        }

    var enabledLists: MutableSet<String>
        get() = sp.getStringSet("enabled_lists", null)?.toMutableSet()
            ?: FilterLists.defaultIds.toMutableSet()
        set(v) {
            sp.edit().putStringSet("enabled_lists", v).apply()
        }

    var customFilterUrls: Set<String>
        get() = sp.getStringSet("custom_urls", emptySet()) ?: emptySet()
        set(value) {
            sp.edit().putStringSet("custom_urls", value.map { it.trim() }.filter { it.isNotEmpty() }.toSet()).apply()
        }

    var customRules: String
        get() = sp.getString("custom_rules", "") ?: ""
        set(value) {
            sp.edit().putString("custom_rules", value.trim()).apply()
        }

    var blockedCount: Long
        get() = sp.getLong("blocked_count", 0L)
        set(v) {
            sp.edit().putLong("blocked_count", v).apply()
        }
}




