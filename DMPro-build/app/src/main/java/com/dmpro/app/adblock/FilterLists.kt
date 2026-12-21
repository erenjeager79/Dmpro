/*
 * SPDX-License-Identifier: MPL-2.0
 * Filter subscription catalog, adapted from Orbit Browser (MPL-2.0).
 *
 * Per the project's licensing decision, only freely redistributable lists
 * ship here (EasyList / EasyPrivacy / AdGuard / Fanboy / OISD / Peter Lowe).
 * uBlock Origin's own GPL-3.0 lists are intentionally NOT included.
 */
package com.dmpro.app.adblock

data class FilterList(
    val id: String,
    val title: String,
    val url: String,
    val defaultOn: Boolean
)

object FilterLists {

    val CATALOG: List<FilterList> = listOf(
        // core
        FilterList("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt", true),
        FilterList("easyprivacy", "EasyPrivacy", "https://easylist.to/easylist/easyprivacy.txt", true),
        FilterList("peter-lowe", "Peter Lowe — ad/tracker servers",
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&mimetype=plaintext", true),
        // AdGuard
        FilterList("adguard-base", "AdGuard — Base",
            "https://filters.adtidy.org/extension/ublock/filters/2.txt", true),
        FilterList("adguard-tracking", "AdGuard — Tracking Protection",
            "https://filters.adtidy.org/extension/ublock/filters/3.txt", true),
        FilterList("adguard-mobile", "AdGuard — Mobile ads",
            "https://filters.adtidy.org/extension/ublock/filters/11.txt", true),
        FilterList("adguard-annoyances", "AdGuard — Annoyances",
            "https://filters.adtidy.org/extension/ublock/filters/14.txt", true),
        // cookie / annoyances
        FilterList("easylist-cookie", "EasyList Cookie (cookie notices)",
            "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt", true),
        FilterList("fanboy-annoyance", "Fanboy — Annoyances",
            "https://secure.fanboy.co.nz/fanboy-annoyance.txt", false),
        FilterList("fanboy-social", "Fanboy — Social buttons",
            "https://easylist.to/easylist/fanboy-social.txt", false),
        // OISD
        FilterList("oisd-small", "OISD — small", "https://small.oisd.nl/", true),
    )

    fun byId(id: String): FilterList? = CATALOG.firstOrNull { it.id == id }

    val defaultIds: Set<String> get() = CATALOG.filter { it.defaultOn }.map { it.id }.toSet()
}




