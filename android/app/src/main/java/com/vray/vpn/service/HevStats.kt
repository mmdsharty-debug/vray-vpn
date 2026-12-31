package com.vray.vpn.service

/**
 * Parsed snapshot of the counters returned by
 * `TProxyService.TProxyGetStats()` (hev-socks5-tunnel).
 *
 * The native long[] layout is
 * `[tx_packets, tx_bytes, rx_packets, rx_bytes]` — verified by
 * disassembly of the bundled libhev-socks5-tunnel.so on 2026-12-06
 * (the JNI function allocates a fixed 4-element array; there is no
 * short or null return path). Byte counters therefore live at
 * indices 1 and 3; indices 0 and 2 are packet counts and must never
 * be fed to the half-dead flow scoring, which is calibrated in bytes.
 *
 * Pure Kotlin with no Android dependencies, so the parsing rule is
 * unit testable on the JVM.
 */
data class HevStats(
    val txBytes: Long,
    val rxBytes: Long
) {
    companion object {
        /** The native array always has exactly this many elements. */
        const val EXPECTED_SIZE = 4

        const val TX_BYTES_INDEX = 1
        const val RX_BYTES_INDEX = 3

        /**
         * Parses a raw `TProxyGetStats()` result. Returns null for a
         * null array or any size other than [EXPECTED_SIZE]: an
         * unexpected layout means the counters cannot be trusted, and
         * the caller treats null as "no flow evidence this tick" (the
         * probe term keeps scoring; the flow term abstains). There is
         * deliberately no fallback for other sizes — no hev build is
         * known to return a different layout, and guessing one would
         * risk silently restoring wrong byte/packet semantics.
         */
        fun parse(stats: LongArray?): HevStats? {
            if (stats == null || stats.size != EXPECTED_SIZE) return null
            return HevStats(
                txBytes = stats[TX_BYTES_INDEX].coerceAtLeast(0L),
                rxBytes = stats[RX_BYTES_INDEX].coerceAtLeast(0L)
            )
        }
    }
}
