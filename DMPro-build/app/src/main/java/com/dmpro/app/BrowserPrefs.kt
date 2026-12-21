package com.dmpro.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * REFINED Phase 2: the few things worth remembering between sessions —
 * search engine choice, most-visited sites for the start page, per-site
 * ad-block exceptions, and the global speed limit. One tiny prefs file,
 * no database, nothing else stored.
 */
object BrowserPrefs {
    private const val PREFS = "dmpro_refined"
    private const val KEY_ENGINE = "search_engine"
    private const val KEY_VISITS = "visits_json"
    private const val KEY_ADBLOCK_OFF = "adblock_off_hosts"
    private const val KEY_ADBLOCK_ENABLED = "adblock_enabled"
    private const val KEY_ADBLOCK_MODE = "adblock_mode"
    private const val KEY_SPEED = "speed_limit_bps"

    // SpeedPass2 B5: hot-path caches. adBlockOnFor/jsOnFor/protectionMode
    // run on EVERY WebView request (IO threads) — they used to hit
    // SharedPreferences (plus a StringSet copy + lowercase scan) each time.
    // Invalidated by the setters below, the only writers.
    @Volatile private var cachedAdBlockOff: Set<String>? = null
    @Volatile private var cachedJsOff: Set<String>? = null
    @Volatile private var cachedProtectionMode: com.dmpro.app.adblock.ProtectionMode? = null

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------- search engine ----------
    val ENGINES = listOf("Google", "DuckDuckGo", "Bing", "Custom")

    fun searchEngine(ctx: Context): String =
        prefs(ctx).getString(KEY_ENGINE, "Google") ?: "Google"

    fun setSearchEngine(ctx: Context, name: String) {
        prefs(ctx).edit().putString(KEY_ENGINE, name).apply()
    }

    fun customSearchTemplate(ctx: Context): String =
        prefs(ctx).getString("custom_search", "") ?: ""

    fun setCustomSearchTemplate(ctx: Context, tpl: String) {
        prefs(ctx).edit().putString("custom_search", tpl.trim()).apply()
    }

    fun searchUrl(ctx: Context, query: String): String {
        val q = URLEncoder.encode(query, "UTF-8")
        return when (searchEngine(ctx)) {
            "DuckDuckGo" -> "https://duckduckgo.com/?q=$q"
            "Bing" -> "https://www.bing.com/search?q=$q"
            "Custom" -> {
                val tpl = customSearchTemplate(ctx)
                if (tpl.contains("%s")) tpl.replace("%s", q)
                else if (tpl.isNotBlank()) tpl + q
                else "https://www.google.com/search?q=$q"
            }
            else -> "https://www.google.com/search?q=$q"
        }
    }

    // ---------- browser behaviour (v3.5 MUST set) ----------
    fun bool(ctx: Context, key: String, def: Boolean): Boolean =
        prefs(ctx).getBoolean(key, def)

    fun setBool(ctx: Context, key: String, v: Boolean) {
        prefs(ctx).edit().putBoolean(key, v).apply()
    }

    fun intPref(ctx: Context, key: String, def: Int): Int =
        prefs(ctx).getInt(key, def)

    fun setInt(ctx: Context, key: String, v: Int) {
        prefs(ctx).edit().putInt(key, v).apply()
    }

    fun suggestionsOn(ctx: Context): Boolean = bool(ctx, "suggestions", true)
    fun domainOnlyUrl(ctx: Context): Boolean = bool(ctx, "domain_only_url", false)
    fun javaScriptOn(ctx: Context): Boolean = bool(ctx, "js_on", true)
    fun blockPopups(ctx: Context): Boolean = bool(ctx, "block_popups", true)
    fun blockImages(ctx: Context): Boolean = bool(ctx, "block_images", false)
    fun clearOnExit(ctx: Context): Boolean = bool(ctx, "clear_on_exit", false)
    fun desktopDefault(ctx: Context): Boolean = bool(ctx, "desktop_default", false)
    fun textZoom(ctx: Context): Int = intPref(ctx, "text_zoom", 100)

    fun adBlockEnabled(ctx: Context): Boolean = bool(ctx, KEY_ADBLOCK_ENABLED, true)

    fun setAdBlockEnabled(ctx: Context, enabled: Boolean) {
        setBool(ctx, KEY_ADBLOCK_ENABLED, enabled)
    }

    fun protectionMode(ctx: Context): com.dmpro.app.adblock.ProtectionMode {
        cachedProtectionMode?.let { return it }
        val loaded = com.dmpro.app.adblock.ProtectionMode.fromKey(
            prefs(ctx).getString(KEY_ADBLOCK_MODE, com.dmpro.app.adblock.ProtectionMode.MID.key)
        )
        cachedProtectionMode = loaded
        return loaded
    }

    fun setProtectionMode(ctx: Context, mode: com.dmpro.app.adblock.ProtectionMode) {
        prefs(ctx).edit().putString(KEY_ADBLOCK_MODE, mode.key).apply()
        cachedProtectionMode = null
    }

    /** ALL | NO_THIRD | NONE */
    fun cookieMode(ctx: Context): String =
        prefs(ctx).getString("cookie_mode", "NO_THIRD") ?: "NO_THIRD"

    fun setCookieMode(ctx: Context, mode: String) {
        prefs(ctx).edit().putString("cookie_mode", mode).apply()
    }

    // ---------- per-site switches ----------
    fun jsOffHosts(ctx: Context): Set<String> {
        cachedJsOff?.let { return it }
        val loaded = prefs(ctx).getStringSet("js_off_hosts", emptySet()) ?: emptySet()
        cachedJsOff = loaded
        return loaded
    }

    fun setJsForSite(ctx: Context, host: String, on: Boolean) {
        val set = jsOffHosts(ctx).toMutableSet()
        if (on) set.remove(host) else set.add(host)
        prefs(ctx).edit().putStringSet("js_off_hosts", set).apply()
        cachedJsOff = null
    }

    fun jsOnFor(ctx: Context, url: String?): Boolean {
        if (!javaScriptOn(ctx)) return false
        val host = runCatching { android.net.Uri.parse(url.orEmpty()).host }.getOrNull()
            ?: return true
        return host !in jsOffHosts(ctx)
    }

    /** Site permission policy: ASK (default) | ALLOW | DENY. kind = media|location */
    fun sitePerm(ctx: Context, host: String, kind: String): String =
        prefs(ctx).getString("perm_${kind}_$host", "ASK") ?: "ASK"

    fun setSitePerm(ctx: Context, host: String, kind: String, policy: String) {
        prefs(ctx).edit().putString("perm_${kind}_$host", policy).apply()
    }

    // ---------- most visited (start page) ----------
    data class Visit(val url: String, val title: String, val count: Int)

    fun recordVisit(ctx: Context, url: String, title: String) {
        if (!url.startsWith("http")) return
        runCatching {
            val arr = JSONArray(prefs(ctx).getString(KEY_VISITS, "[]"))
            var found: JSONObject? = null
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.getString("u") == url) { found = o; break }
            }
            if (found != null) {
                found.put("c", found.optInt("c", 1) + 1)
                if (title.isNotBlank()) found.put("t", title.take(80))
            } else {
                arr.put(JSONObject().put("u", url).put("t", title.take(80)).put("c", 1))
            }
            // keep the store tiny: top 30 by count
            val list = (0 until arr.length()).map { arr.getJSONObject(it) }
                .sortedByDescending { it.optInt("c", 1) }.take(30)
            val out = JSONArray()
            list.forEach { out.put(it) }
            prefs(ctx).edit().putString(KEY_VISITS, out.toString()).apply()
        }
    }

    fun mostVisited(ctx: Context, limit: Int = 8): List<Visit> = runCatching {
        val arr = JSONArray(prefs(ctx).getString(KEY_VISITS, "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Visit(o.getString("u"), o.optString("t"), o.optInt("c", 1))
        }.sortedByDescending { it.count }.take(limit)
    }.getOrDefault(emptyList())

    fun clearVisits(ctx: Context) {
        prefs(ctx).edit().remove(KEY_VISITS).apply()
    }

    // ---------- per-site ad block ----------
    private fun siteHost(url: String?): String? =
        runCatching { android.net.Uri.parse(url.orEmpty()).host?.lowercase()?.removePrefix("www.") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    fun adBlockOffHosts(ctx: Context): Set<String> {
        cachedAdBlockOff?.let { return it }
        val loaded = (prefs(ctx).getStringSet(KEY_ADBLOCK_OFF, emptySet()) ?: emptySet())
            .mapNotNull { it.lowercase().removePrefix("www.").takeIf(String::isNotBlank) }
            .toSet()
        cachedAdBlockOff = loaded
        return loaded
    }

    fun setAdBlockForSite(ctx: Context, host: String, on: Boolean) {
        val normalized = host.lowercase().removePrefix("www.")
        val set = adBlockOffHosts(ctx).toMutableSet()
        if (on) set.remove(normalized) else set.add(normalized)
        prefs(ctx).edit().putStringSet(KEY_ADBLOCK_OFF, set).apply()
        cachedAdBlockOff = null
    }

    fun adBlockOnFor(ctx: Context, url: String?): Boolean {
        val host = siteHost(url) ?: return true
        val disabled = adBlockOffHosts(ctx)
        return host !in disabled && !disabled.any { host.endsWith(".$it") }
    }

    // ---------- wifi-only downloads ----------
    fun wifiOnly(ctx: Context): Boolean = prefs(ctx).getBoolean("wifi_only", false)

    fun setWifiOnly(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("wifi_only", on).apply()
    }

    // ---------- global speed limit ----------
    fun speedLimit(ctx: Context): Long = prefs(ctx).getLong(KEY_SPEED, 0L)

    fun setSpeedLimit(ctx: Context, bps: Long) {
        prefs(ctx).edit().putLong(KEY_SPEED, bps).apply()
    }
}
