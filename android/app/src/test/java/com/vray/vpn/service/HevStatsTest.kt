package com.vray.vpn.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [HevStats.parse]: the TProxyGetStats() layout
 * [tx_packets, tx_bytes, rx_packets, rx_bytes] verified by
 * disassembly of the bundled libhev-socks5-tunnel.so (2026-12-06).
 */
class HevStatsTest {

    @Test
    fun parsesByteCountersFromFourElementArray() {
        // [tx_packets, tx_bytes, rx_packets, rx_bytes]
        val stats = HevStats.parse(longArrayOf(120L, 98_304L, 340L, 1_048_576L))
        assertEquals(98_304L, stats?.txBytes)
        assertEquals(1_048_576L, stats?.rxBytes)
    }

    @Test
    fun doesNotMistakePacketCountsForBytes() {
        // Packet counts (indices 0 and 2) deliberately differ wildly
        // from the byte counters: if parse() read the wrong indices,
        // these assertions fail.
        val stats = HevStats.parse(longArrayOf(7L, 3_000L, 9L, 1_500L))
        assertEquals(3_000L, stats?.txBytes)
        assertEquals(1_500L, stats?.rxBytes)
    }

    @Test
    fun rejectsUnexpectedSizesAndNull() {
        assertNull(HevStats.parse(longArrayOf(3_000L, 1_500L)))
        assertNull(HevStats.parse(longArrayOf()))
        assertNull(HevStats.parse(longArrayOf(1L, 2L, 3L, 4L, 5L)))
        assertNull(HevStats.parse(null))
    }
}
