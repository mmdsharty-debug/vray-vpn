package com.vray.vpn

import com.vray.vpn.network.PingPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class PingPolicyTest {
    @Test fun timeoutClampHonoursPanel100s() {
        assertEquals(100_000L, PingPolicy.clampTimeoutMs(100_000L))
        assertEquals(1_000L, PingPolicy.clampTimeoutMs(10L))
        assertEquals(600_000L, PingPolicy.clampTimeoutMs(9_999_999L))
    }

    @Test fun testMaxClamp() {
        assertEquals(18_000L, PingPolicy.clampTestMaxMs(18_000L))
        assertEquals(5_000L, PingPolicy.clampTestMaxMs(100L))
        assertEquals(600_000L, PingPolicy.clampTestMaxMs(9_999_999L))
    }
}
