package com.vray.vpn.service

import org.json.JSONObject

/** State of the optional WARP range supplied by the panel. */
data class WarpScanRangeState(
    /** True when the backend explicitly supplied a nonempty range. */
    val configured: Boolean = false,

    /** Original backend value, retained for persistence/debugging. */
    val raw: String? = null,

    /** Null when configured input failed local validation. */
    val policy: WarpRangePolicy? = null
) {
    val invalid: Boolean
        get() = configured && policy == null

    companion object {
        fun fromRaw(raw: String?): WarpScanRangeState {
            if (raw.isNullOrBlank()) return WarpScanRangeState()

            return WarpScanRangeState(
                configured = true,
                raw = raw,
                policy = WarpRangePolicy.parse(raw)
            )
        }
    }
}

/** Absent or malformed masque_sni selects Aether's original TLS name. */
data class WarpSettings(
    val enabled: Boolean = true,
    val endpoint: String? = null,
    val scanRange: WarpScanRangeState = WarpScanRangeState(),
    val masqueSni: String? = null
)

/**
 * Last verified-on-device WARP endpoint. [endpoint] is the mapped
 * MASQUE peer that demonstrably passed real traffic, or null when the
 * working session came from Aether's own scan (the chosen endpoint is
 * not reported to the app). [transport] is "h3" or "h2".
 */
data class WarpLastGood(
    val endpoint: String?,
    val transport: String
)

object WarpPayloadParser {

    /** Never throws. Any malformation degrades to the defaults above. */
    fun parse(root: JSONObject?): WarpSettings {
        try {
            val warp = root?.optJSONObject("warp") ?: return WarpSettings()
            val enabledValue = warp.opt("enabled")
            val enabled = if (enabledValue is Boolean) enabledValue else true
            val endpointValue = warp.opt("endpoint")
            val endpoint = (endpointValue as? String)
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { WarpEndpointPolicy.validate(it) }

            val scanRangeValue = warp.opt("scan_range")
            val scanRange = when (scanRangeValue) {
                is String -> WarpScanRangeState.fromRaw(scanRangeValue)
                JSONObject.NULL -> WarpScanRangeState()
                null -> WarpScanRangeState()
                else -> WarpScanRangeState(
                    configured = true,
                    raw = scanRangeValue.toString(),
                    policy = null
                )
            }

            return WarpSettings(
                enabled = enabled,
                endpoint = endpoint,
                scanRange = scanRange,
                masqueSni = WarpEndpointPolicy.normalizeMasqueSni(warp.opt("masque_sni") as? String)
            )
        } catch (_: Throwable) {
            return WarpSettings()
        }
    }
}
