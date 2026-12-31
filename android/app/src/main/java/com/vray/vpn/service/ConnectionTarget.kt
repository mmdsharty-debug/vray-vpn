package com.vray.vpn.service

import android.content.Context
import android.content.Intent

/**
 * مدل واحد هدف اتصال در کل اپ.
 * MainActivity، Widget، Quick Settings Tile و Always-on VPN همه از همین کلاس
 * برای خواندن تنظیمات و ساخت Intent سرویس استفاده می‌کنند.
 */
sealed class ConnectionTarget {
    data object Smart : ConnectionTarget()
    data class Pool(val poolKey: String, val pinnedNodeId: String? = null) : ConnectionTarget()
    data class Manual(val nodeId: String?) : ConnectionTarget()
    /** Quick-hop: Smart-picked entry chained into the chosen exit. */
    data class QuickHop(val exitId: String) : ConnectionTarget()
    /** Cloudflare WARP via the bundled Aether engine (no Xray core). */
    data object Warp : ConnectionTarget()

    fun toServiceIntent(context: Context): Intent =
        Intent(context, VrayVpnService::class.java).apply {
            action = VrayVpnService.ACTION_SMART_CONNECT
            when (this@ConnectionTarget) {
                Smart -> {
                    putExtra(EXTRA_TARGET_KIND, KIND_SMART)
                    putExtra("country", "AUTO")
                }
                is Pool -> {
                    putExtra(EXTRA_TARGET_KIND, KIND_POOL)
                    putExtra("country", poolKey)
                    pinnedNodeId?.let { putExtra("node_id", it) }
                }
                is Manual -> {
                    putExtra(EXTRA_TARGET_KIND, KIND_MANUAL)
                    putExtra("country", "AUTO")
                    nodeId?.let { putExtra("node_id", it) }
                }
                is QuickHop -> {
                    putExtra(EXTRA_TARGET_KIND, KIND_QUICK_HOP)
                    putExtra("country", "__hops__")
                    putExtra("node_id", exitId)
                }
                is Warp -> {
                    putExtra(EXTRA_TARGET_KIND, KIND_WARP)
                    putExtra("country", "WARP")
                }
            }
        }

    companion object {
        const val EXTRA_TARGET_KIND = "target_kind"
        const val KIND_SMART = "smart"
        const val KIND_POOL = "pool"
        const val KIND_MANUAL = "manual"
        const val KIND_QUICK_HOP = "quick_hop"
        const val KIND_WARP = "warp"

        /** True when an intent asks for a manual connect but carries no
         *  node id — the service would otherwise read it as Smart AUTO. */
        fun isManualWithoutNode(intent: Intent): Boolean =
            intent.getStringExtra(EXTRA_TARGET_KIND) == KIND_MANUAL &&
                intent.getStringExtra("node_id").isNullOrBlank()

        fun fromPrefs(context: Context): ConnectionTarget {
            val prefs = context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
            // WARP is persisted in the region slot (pref_region="warp",
            // conn_mode="warp" or "region"): the WARP card lives in the
            // Regions & Modes list, so its selection must survive exactly
            // like a region selection and never degrade to Smart.
            val connMode = prefs.getString("conn_mode", "smart")
            if (connMode == KIND_WARP ||
                (connMode == "region" && prefs.getString("pref_region", null) == KIND_WARP)
            ) {
                return Warp
            }
            return when (prefs.getString("conn_mode", "smart")) {
                "region" -> {
                    val key = prefs.getString("pref_region", null)?.takeIf { it.isNotBlank() }
                    if (key == null) {
                        Smart
                    } else {
                        val pin = prefs.getString("pref_region_node_$key", null)
                            ?.takeIf { it.isNotBlank() }
                        val quickExitId =
                            if (key == "__hops__") quickHopExitIdFromPin(pin) else null
                        if (quickExitId != null) {
                            QuickHop(quickExitId)
                        } else {
                            Pool(poolKey = key, pinnedNodeId = pin)
                        }
                    }
                }
                "manual" -> Manual(
                    nodeId = prefs.getString("manual_node_id", null)?.takeIf { it.isNotBlank() }
                )
                else -> Smart
            }
        }
    }
}

/** Exit config id from a quick-hop pin ("chain:quick:<exitId>"), else null. */
internal fun quickHopExitIdFromPin(pin: String?): String? =
    pin
        ?.takeIf { it.startsWith("chain:quick:") }
        ?.removePrefix("chain:quick:")
        ?.takeIf { it.isNotBlank() }
