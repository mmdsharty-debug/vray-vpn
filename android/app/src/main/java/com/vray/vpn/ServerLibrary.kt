package com.vray.vpn

import android.content.SharedPreferences
import com.vray.vpn.network.VpnNode
import java.util.Locale

/** Stable panel IDs only. Never copy credentials/configs into UI preferences. */
internal class ServerLibrary(private val prefs: SharedPreferences) {
    companion object {
        const val FAVORITES = "__favorites__"
        private const val STARS = "favorite_server_ids"
        private const val PINS = "pinned_server_ids"

        private fun normalize(text: String): String = text.lowercase(Locale.ROOT)
            .replace('ي', 'ی').replace('ك', 'ک').replace('‌', ' ')
            .map { if (it.isDigit()) it.digitToInt().digitToChar() else it }.joinToString("")

        fun manualRows(
            nodes: List<VpnNode>, pins: Set<String>, search: String, allowed: Set<String>?,
            order: ManualOrder = ManualOrder.PANEL,
            latency: (VpnNode) -> Long? = { it.measuredDelayMs }
        ): List<VpnNode> {
            val words = normalize(search).split(Regex("\\s+")).filter(String::isNotEmpty)
            val rows = nodes.filter { node ->
                if (node.isChain || (allowed != null && node.id !in allowed)) return@filter false
                if (words.isEmpty()) return@filter true
                val text = normalize("${node.name} ${node.countryCode} ${CountryUi.nameFa(node.countryCode)} ${node.protocol}")
                words.all(text::contains)
            }
            // Compute collation keys and take a single snapshot of live ping values.
            // Never read a changing sweep inside a sort comparator.
            val pinned = compareByDescending<VpnNode> { it.id in pins }
            val by = when (order) {
                ManualOrder.PANEL -> pinned
                ManualOrder.LOW, ManualOrder.HIGH -> {
                    val scores = rows.associate { node ->
                        val value = latency(node)?.takeIf(com.vray.vpn.network.PingPolicy::isAlive)
                        node.id to (if (value == null) Long.MAX_VALUE else if (order == ManualOrder.LOW) value else -value)
                    }
                    pinned.thenBy { scores[it.id] }
                }
                else -> {
                    val collator = java.text.Collator.getInstance(Locale.forLanguageTag("fa-IR"))
                    val keys = rows.associate { n ->
                        val label = if (order == ManualOrder.COUNTRY) CountryUi.nameFa(n.countryCode) else n.name
                        n.id to collator.getCollationKey(normalize(label.trim()))
                    }
                    if (order == ManualOrder.DESC) pinned.thenByDescending { keys[it.id] }
                    else pinned.thenBy { keys[it.id] }
                }
            }
            return rows.sortedWith(by)
        }

        fun members(nodes: List<VpnNode>, ids: Set<String>): List<VpnNode> =
            nodes.filter { !it.isChain && it.id in ids }
    }

    val favorites: Set<String> get() = prefs.getStringSet(STARS, null).orEmpty().toSet()
    val pins: Set<String> get() = prefs.getStringSet(PINS, null).orEmpty().toSet()

    fun toggleFavorite(id: String): Boolean {
        val old = favorites
        val add = id !in old
        val editor = prefs.edit().putStringSet(STARS, if (add) old + id else old - id)
        val pin = "pref_region_node_$FAVORITES"
        if (!add && prefs.getString(pin, null) == id) editor.remove(pin)
        editor.apply()
        return add
    }

    fun togglePin(id: String): Boolean {
        val old = pins
        val add = id !in old
        prefs.edit().putStringSet(PINS, if (add) old + id else old - id).apply()
        return add
    }
}
