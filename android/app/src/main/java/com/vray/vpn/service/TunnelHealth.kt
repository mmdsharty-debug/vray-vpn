package com.vray.vpn.service

import kotlinx.coroutines.CancellationException

/** One instance per verified session. Panel latency limits rank candidates,
 * but are not proof that a tunnel carrying user traffic has stopped. */
internal class TunnelHealth {
    enum class Action { HEALTHY, RETRY, RECOVER, PAUSE }

    private var misses = 0
    private var network: Long? = null

    fun pause(): Action {
        misses = 0
        network = null
        return Action.PAUSE
    }

    fun check(
        before: Long?, after: Long?, pathReady: Boolean,
        probeOk: Boolean, rxBytes: Long, warp: Boolean
    ): Action {
        if (before == null || before != after) return pause()
        if (network != before) misses = 0
        network = before
        // WARP trace uses Aether's SOCKS port directly. It does not traverse
        // the device TUN or advance HEV counters when the phone is idle.
        if (pathReady && (probeOk || (!warp && rxBytes >= HalfDeadTracker.HEALTHY_RX_BYTES))) {
            misses = 0
            return Action.HEALTHY
        }
        misses++
        return if (misses >= (if (warp) 2 else 3)) Action.RECOVER else Action.RETRY
    }

    companion object {
        private const val PRIMARY = "https://www.google.com/gen_204"
        private const val SECONDARY = "https://cp.cloudflare.com/generate_204"

        /** Both probes use the running controller. Never substitute direct local HTTP. */
        fun probe(measure: (String) -> Long): Long {
            val first = try { measure(PRIMARY) } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { -1L }
            if (first > 0L) return first
            return try { measure(SECONDARY) } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { -1L }
        }

        fun receivedSince(previous: Long?, current: Long?) =
            if (previous == null || current == null || current < previous) 0L else current - previous
    }
}
