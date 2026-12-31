package com.vray.vpn

import org.json.JSONArray

/** Only explicit memberships from the independent panel catalog are eligible.
 * No names, modes or keywords can implicitly opt a server into a group. */
internal data class ManualGroup(val id: String, val title: String, val order: Int, val ids: Set<String>) {
    companion object {
        const val PREF = "manual_categories_v1"

        fun parse(data: JSONArray?): List<ManualGroup> {
            if (data == null) return emptyList()
            val seen = HashSet<String>()
            return buildList {
                for (index in 0 until data.length()) {
                    val row = data.optJSONObject(index) ?: continue
                    val id = (row.opt("id") as? String)?.trim().orEmpty()
                    val title = (row.opt("title") as? String)?.trim().orEmpty()
                    val values = row.optJSONArray("config_ids") ?: continue
                    if (id.length !in 1..80 || title.length !in 1..120 || title == "همه") continue
                    val members = buildSet {
                        for (n in 0 until values.length()) {
                            val ref = (values.opt(n) as? String)?.trim().orEmpty()
                            if (ref.isNotBlank()) add(ref)
                        }
                    }
                    if (members.isNotEmpty() && seen.add(id)) {
                        add(ManualGroup(id, title, row.optInt("sort_order", 0), members))
                    }
                }
            }.sortedBy { it.order }
        }
    }
}

internal enum class ManualOrder(val label: String) {
    LOW("کمترین پینگ"), HIGH("بیشترین پینگ"), ASC("نام از الف تا ی"),
    DESC("نام از ی تا الف"), COUNTRY("کشور"), PANEL("ترتیب پنل");

    companion object {
        const val PREF = "manual_server_order"
        fun restore(value: String?) = entries.firstOrNull { it.name == value } ?: LOW
    }
}
