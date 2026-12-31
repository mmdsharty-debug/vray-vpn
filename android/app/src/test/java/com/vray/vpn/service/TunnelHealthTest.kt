package com.vray.vpn.service

import com.vray.vpn.service.TunnelHealth.Action.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

class TunnelHealthTest {
    private val health = TunnelHealth()
    private fun tick(warp: Boolean = false, success: Boolean = false, rx: Long = 0L,
                     ready: Boolean = true, network: Long? = 1L) =
        health.check(network, network, ready, success, rx, warp)

    @Test fun idleSmartWarpSurvivesSixtyPollingIntervalsWithoutTunTraffic() {
        repeat(60) { assertEquals(HEALTHY, tick(warp = true, success = true)) }
    }

    @Test fun warpStillRequiresVerifiedTraceAndForwarder() {
        assertEquals(RETRY, tick(warp = true, rx = 50_000))
        assertEquals(RECOVER, tick(warp = true, rx = 50_000))
        assertEquals(HEALTHY, tick(warp = true, success = true))
        assertEquals(RETRY, tick(warp = true, success = true, ready = false))
        assertEquals(RECOVER, tick(warp = true, success = true, ready = false))
    }

    @Test fun primaryPassAvoidsBackupAndSlowSuccessDoesNotCloseSession() {
        var calls = 0
        repeat(50) {
            val delay = TunnelHealth.probe { calls++; 6000L }
            assertEquals(HEALTHY, tick(success = delay > 0))
        }
        assertEquals(50, calls)
    }

    @Test fun primaryBlockedOrExceptionUsesDifferentHost() {
        for (throws in listOf(true,false)) {
            val urls = mutableListOf<String>()
            val latency = TunnelHealth.probe { url ->
                urls.add(url)
                if (urls.size == 1) {
                    if (throws) throw IOException("test")
                    -1L
                } else 91L
            }
            assertEquals(91L, latency)
            assertEquals(2, urls.map { java.net.URI(it).host }.distinct().size)
        }
    }

    @Test(expected = CancellationException::class) fun cancellingNeverRetries() {
        var calls = 0
        TunnelHealth.probe { check(++calls == 1); throw CancellationException() }
    }

    @Test fun stableRxProtectsLiveXrayButNotBrokenPacketPath() {
        repeat(60) { assertEquals(HEALTHY, tick(rx = 1024L)) }
        repeat(2) { assertEquals(RETRY, tick(rx = 2048L, ready = false)) }
        assertEquals(RECOVER, tick(rx = 2048L, ready = false))
    }

    @Test fun repeatedRealOutageStillTriggersRecovery() {
        repeat(2) { assertEquals(RETRY, tick()) }
        assertEquals(HEALTHY, tick(success = true))
        repeat(2) { assertEquals(RETRY, tick()) }
        assertEquals(RECOVER, tick())
    }

    @Test fun lossOrHandoffResetsHistory() {
        repeat(2) { tick() }
        assertEquals(PAUSE, tick(network = null))
        repeat(2) { assertEquals(RETRY, tick()) }
        assertEquals(PAUSE, health.check(1L, 2L, true, false, 0L, false))
        repeat(2) { assertEquals(RETRY, tick(network = 2L)) }
        assertEquals(RETRY, tick(network = 3L))
        assertEquals(PAUSE, health.pause())
        assertEquals(RETRY, tick(network = 3L))
    }

    @Test fun counterRollbackAndMissingSnapshotsAreNotTraffic() {
        assertEquals(0L,TunnelHealth.receivedSince(35000L,0L))
        assertEquals(0L,TunnelHealth.receivedSince(null,18000L))
        assertEquals(0L,TunnelHealth.receivedSince(0L,null))
        assertEquals(1234L,TunnelHealth.receivedSince(10L,1244L))
    }
}
