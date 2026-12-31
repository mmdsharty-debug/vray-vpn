package com.vray.vpn.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the pure-Kotlin half-dead scoring unit, implementing
 * the test list proposed with the feature patches (probe scoring, HEV
 * flow scoring, threshold/restart behaviour, network/session
 * hysteresis, suspect expiry), plus the section-J corrections
 * (Boolean onNetworkReturned, resetFlowBaseline).
 */
class HalfDeadTrackerTest {

    private val timeoutMs = 4_000L
    private val stallDelta = HalfDeadTracker.FlowDelta(tx = 20_000L, rx = 0L)
    private val healthyDelta = HalfDeadTracker.FlowDelta(tx = 20_000L, rx = 5_000L)

    /** A true idle window under the F5 gate: starved (rx < 1 KB) but
     *  below STALLED_TX_FLOOR_BYTES (3 KiB), so it pauses the run
     *  instead of joining it. The old 5_000-byte fixture would now
     *  join the run, so it was retuned to 2_048. */
    private val idleDelta = HalfDeadTracker.FlowDelta(tx = 2_048L, rx = 0L)

    // ---------------------------------------------------------------
    // Probe scoring
    // ---------------------------------------------------------------

    @Test
    fun failedProbeAddsTwoPoints() {
        val tracker = HalfDeadTracker()
        assertEquals(2, tracker.addProbe(0L, patient = false, timeoutMs = timeoutMs))
        assertEquals(2, tracker.score)
        val tracker2 = HalfDeadTracker()
        assertEquals(2, tracker2.addProbe(-1L, patient = false, timeoutMs = timeoutMs))
    }

    @Test
    fun normalProbeAboveTimeoutAddsTwoPoints() {
        val tracker = HalfDeadTracker()
        assertEquals(2, tracker.addProbe(timeoutMs + 1, patient = false, timeoutMs = timeoutMs))
    }

    @Test
    fun normalSlowProbeAddsOnePoint() {
        val tracker = HalfDeadTracker()
        // Above the 2_500 ms slow floor, within the 4_000 ms failure line.
        assertEquals(1, tracker.addProbe(3_000L, patient = false, timeoutMs = timeoutMs))
        assertEquals(1, tracker.score)
    }

    @Test
    fun normalSlowThresholdUses2500Minimum() {
        // 0.6 × 4_000 = 2_400 < 2_500, so the floor wins.
        assertEquals(2_500L, HalfDeadTracker.normalSlowThreshold(4_000L))
    }

    @Test
    fun normalSlowThresholdUses60PercentTimeout() {
        // 0.6 × 10_000 = 6_000 > 2_500, so the percentage wins.
        assertEquals(6_000L, HalfDeadTracker.normalSlowThreshold(10_000L))
    }

    @Test
    fun patientProbeAbove2500AddsOnePoint() {
        // F6: the patient slow band is now 2_500 ms (was 5_000).
        val tracker = HalfDeadTracker()
        assertEquals(1, tracker.addProbe(2_501L, patient = true, timeoutMs = timeoutMs))
        // Exactly at the threshold is still healthy (-1).
        assertEquals(-1, tracker.addProbe(2_500L, patient = true, timeoutMs = timeoutMs))
    }

    @Test
    fun patientPositiveDelayNeverCountsAsFailure() {
        val tracker = HalfDeadTracker()
        // An extremely slow but positive patient delay is +1, never +2.
        assertEquals(1, tracker.addProbe(3_600_000L, patient = true, timeoutMs = timeoutMs))
    }

    @Test
    fun healthyProbeSubtractsOne() {
        val tracker = HalfDeadTracker()
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        assertEquals(4, tracker.score)
        assertEquals(-1, tracker.addProbe(100L, patient = false, timeoutMs = timeoutMs))
        assertEquals(3, tracker.score)
    }

    @Test
    fun scoreNeverDropsBelowZero() {
        val tracker = HalfDeadTracker()
        repeat(5) { tracker.addProbe(100L, patient = false, timeoutMs = timeoutMs) }
        assertEquals(0, tracker.score)
    }

    // ---------------------------------------------------------------
    // HEV flow scoring
    // ---------------------------------------------------------------

    @Test
    fun idleUplinkDoesNotScore() {
        val tracker = HalfDeadTracker()
        assertEquals(0, tracker.addFlow(idleDelta, udpBased = false))
        assertEquals(0, tracker.score)
    }

    @Test
    fun idleWindowPausesRunWithoutLosingAccumulation() {
        // F5 reverses the old premise: an idle (sub-floor) window
        // pauses the run instead of breaking it — the accumulated
        // count and sum survive across it.
        val tracker = HalfDeadTracker()
        tracker.addFlow(stallDelta, udpBased = false) // joins: 1 window, 20 KB
        tracker.addFlow(idleDelta, udpBased = false)   // pause: count and sum kept
        assertEquals(0, tracker.score)
        // Third window completes the run: 2 windows, 40 KB >= 10 KB.
        assertEquals(3, tracker.addFlow(stallDelta, udpBased = false))
        assertEquals(3, tracker.score)
    }

    @Test
    fun firstDemandStallDoesNotScore() {
        val tracker = HalfDeadTracker()
        assertEquals(0, tracker.addFlow(stallDelta, udpBased = false))
        assertEquals(0, tracker.score)
    }

    @Test
    fun twoConsecutiveStallsAddThreeForTcp() {
        val tracker = HalfDeadTracker()
        tracker.addFlow(stallDelta, udpBased = false)
        assertEquals(3, tracker.addFlow(stallDelta, udpBased = false))
        assertEquals(3, tracker.score)
    }

    @Test
    fun twoConsecutiveStallsAddFourForUdp() {
        val tracker = HalfDeadTracker()
        tracker.addFlow(stallDelta, udpBased = true)
        assertEquals(4, tracker.addFlow(stallDelta, udpBased = true))
        assertEquals(4, tracker.score)
    }

    @Test
    fun stallSetResetsAfterScoring() {
        val tracker = HalfDeadTracker()
        tracker.addFlow(stallDelta, udpBased = false)
        tracker.addFlow(stallDelta, udpBased = false)
        assertEquals(3, tracker.score)
        // A fresh set needs two new windows.
        assertEquals(0, tracker.addFlow(stallDelta, udpBased = false))
        assertEquals(3, tracker.addFlow(stallDelta, udpBased = false))
    }

    @Test
    fun healthyDemandFlowSubtractsOne() {
        val tracker = HalfDeadTracker()
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        assertEquals(-1, tracker.addFlow(healthyDelta, udpBased = false))
        assertEquals(1, tracker.score)
    }

    @Test
    fun healthyFlowResetsStallSequence() {
        val tracker = HalfDeadTracker()
        tracker.addFlow(stallDelta, udpBased = false)
        tracker.addFlow(healthyDelta, udpBased = false)
        assertEquals(0, tracker.addFlow(stallDelta, udpBased = false))
        assertEquals(0, tracker.score)
    }

    @Test
    fun counterResetDoesNotCreateSyntheticDemand() {
        val tracker = HalfDeadTracker()
        tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 100_000L, rx = 50_000L))
        // Counters went backwards (native restart): no delta is produced.
        assertNull(tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 10L, rx = 5L)))
        assertEquals(0, tracker.score)
    }

    @Test
    fun missingInitialSnapshotDoesNotScore() {
        val tracker = HalfDeadTracker()
        assertNull(tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 90_000L, rx = 0L)))
        assertEquals(0, tracker.score)
    }

    @Test
    fun counterRollbackClearsStalledRun() {
        // Reset completeness (F5): a counter rollback (null delta)
        // clears the whole run, not just the baseline.
        val tracker = HalfDeadTracker()
        tracker.addFlow(HalfDeadTracker.FlowDelta(tx = 4_096L, rx = 0L), udpBased = false) // 1 window, 4 KB
        tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 100_000L, rx = 0L))
        // Counters went backwards: null delta, run cleared.
        assertNull(tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 10L, rx = 5L)))
        // If the run had survived, count 2 + sum 11 KB would fire +3 here.
        assertEquals(0, tracker.addFlow(HalfDeadTracker.FlowDelta(tx = 7_000L, rx = 0L), udpBased = false))
        assertEquals(0, tracker.score)
    }

    // ---------------------------------------------------------------
    // F5 contract cases A–E (cumulative stalled-demand gate)
    // ---------------------------------------------------------------

    @Test
    fun contractA_heavyStarvedUserFiresOnSecondWindow() {
        // tx >= 10 KB, rx < 1 KB every window → contribution on window 2
        // (window 1 already satisfies the sum but not the count).
        val tracker = HalfDeadTracker()
        assertEquals(0, tracker.addFlow(stallDelta, udpBased = false))
        assertEquals(3, tracker.addFlow(stallDelta, udpBased = false))
        assertEquals(3, tracker.score)
    }

    @Test
    fun contractB_gentleRetryerFiresOnThirdWindow() {
        // tx ≈ 4 KB, rx < 1 KB every window: 4+4 = 8 KB < 10 KB on
        // window 2; 4+4+4 = 12 KB >= 10 KB with count 3 on window 3.
        val tracker = HalfDeadTracker()
        val gentle = HalfDeadTracker.FlowDelta(tx = 4_096L, rx = 0L)
        assertEquals(0, tracker.addFlow(gentle, udpBased = false))
        assertEquals(0, tracker.addFlow(gentle, udpBased = false))
        assertEquals(3, tracker.addFlow(gentle, udpBased = false))
        assertEquals(3, tracker.score)
    }

    @Test
    fun contractC_idleGapPreservesAccumulatedSum() {
        // A sub-floor idle window pauses the run: the sum accumulated
        // before it still counts towards the 10 KB threshold after it.
        val tracker = HalfDeadTracker()
        assertEquals(0, tracker.addFlow(HalfDeadTracker.FlowDelta(tx = 4_096L, rx = 0L), udpBased = false))
        assertEquals(0, tracker.addFlow(idleDelta, udpBased = false)) // pause: 1 window, 4 KB kept
        // 4 KB + 7 KB = 11 KB >= 10 KB with count 2 → fires. If the
        // idle gap had reset the sum, 7 KB alone would not fire.
        assertEquals(3, tracker.addFlow(HalfDeadTracker.FlowDelta(tx = 7_000L, rx = 0L), udpBased = false))
        assertEquals(3, tracker.score)
    }

    @Test
    fun contractD_healthyWindowResetsRunAndScoresMinusOne() {
        // One window with rx >= 1 KB anywhere resets everything and
        // scores -1 — regardless of its tx size.
        val tracker = HalfDeadTracker()
        tracker.addProbe(0L, patient = false, timeoutMs = timeoutMs) // +2
        tracker.addProbe(0L, patient = false, timeoutMs = timeoutMs) // +2 → 4
        assertEquals(0, tracker.addFlow(HalfDeadTracker.FlowDelta(tx = 4_096L, rx = 0L), udpBased = false))
        // Healthy, low-tx window: still -1 (rx is the only condition).
        assertEquals(-1, tracker.addFlow(HalfDeadTracker.FlowDelta(tx = 100L, rx = 2_048L), udpBased = false))
        assertEquals(3, tracker.score)
        // The run was cleared: a single starved window must not fire.
        assertEquals(0, tracker.addFlow(stallDelta, udpBased = false))
        assertEquals(3, tracker.score)
    }

    @Test
    fun contractE_runJustUnderDemandThresholdNeverFires() {
        // 3 × 3 KiB = 9 KB < 10 KB: each window is at the floor and
        // joins the run, count reaches 3, but the sum never makes it.
        val tracker = HalfDeadTracker()
        val floorWindow = HalfDeadTracker.FlowDelta(tx = 3_072L, rx = 0L)
        assertEquals(0, tracker.addFlow(floorWindow, udpBased = false))
        assertEquals(0, tracker.addFlow(floorWindow, udpBased = false))
        assertEquals(0, tracker.addFlow(floorWindow, udpBased = false))
        assertEquals(0, tracker.score)
    }

    // ---------------------------------------------------------------
    // Threshold and restart behaviour
    // ---------------------------------------------------------------

    @Test
    fun scoreBelowSixDoesNotTrigger() {
        val tracker = HalfDeadTracker()
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        tracker.addProbe(3_000L, patient = false, timeoutMs = timeoutMs)
        assertEquals(5, tracker.score)
        assertFalse(tracker.triggered())
    }

    @Test
    fun scoreExactlySixTriggers() {
        val tracker = HalfDeadTracker()
        repeat(3) { tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs) }
        assertEquals(6, tracker.score)
        assertTrue(tracker.triggered())
    }

    @Test
    fun scoreAboveSixTriggers() {
        val tracker = HalfDeadTracker()
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        tracker.addFlow(stallDelta, udpBased = false)
        tracker.addFlow(stallDelta, udpBased = false)
        assertEquals(7, tracker.score)
        assertTrue(tracker.triggered())
    }

    @Test
    fun normalNodeGetsOneRestartPerSession() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        assertTrue(tracker.restartAllowed(t0, maximum = 1))
        tracker.recordRestart(t0)
        // Even after the escalation window, the budget of 1 is spent.
        assertFalse(tracker.restartAllowed(t0 + 600_000L, maximum = 1))
    }

    @Test
    fun udpNodeGetsAtMostTwoRestartsPerSession() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.recordRestart(t0)
        tracker.recordRestart(t0 + 400_000L)
        assertFalse(tracker.restartAllowed(t0 + 900_000L, maximum = 2))
    }

    @Test
    fun restartRetriggerWithinFiveMinutesEscalates() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.recordRestart(t0)
        // A retrigger inside the 5-minute window must escalate, not restart.
        assertFalse(tracker.restartAllowed(t0 + 60_000L, maximum = 2))
    }

    @Test
    fun udpRestartAfterFiveMinutesCanUseRemainingBudget() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.recordRestart(t0)
        assertTrue(tracker.restartAllowed(t0 + 300_001L, maximum = 2))
    }

    @Test
    fun restartFloorsScoreAndClearsStallWindows() {
        val tracker = HalfDeadTracker()
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs) // +2
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs) // +2 → 4
        tracker.addFlow(stallDelta, udpBased = false)                 // pending run
        tracker.recordRestart(1_000_000L)
        // F4: the restart leaves the floor score, not 0.
        assertEquals(HalfDeadTracker.RESTART_SCORE_FLOOR, tracker.score)
        // The pending stall run was cleared: one new stall is not a set.
        assertEquals(0, tracker.addFlow(stallDelta, udpBased = false))
    }

    @Test
    fun restartClearsStalledRunSum() {
        // F4/F5 reset completeness: the accumulated run sum must not
        // survive a restart and fire early on the next window.
        val tracker = HalfDeadTracker()
        val floorWindow = HalfDeadTracker.FlowDelta(tx = 3_072L, rx = 0L)
        tracker.addFlow(floorWindow, udpBased = false) // 1 window, 3 KB
        tracker.addFlow(floorWindow, udpBased = false) // 2 windows, 6 KB < 10 KB → no fire
        tracker.recordRestart(1_000_000L)
        assertEquals(HalfDeadTracker.RESTART_SCORE_FLOOR, tracker.score)
        // If the run had survived, count 3 + sum 26 KB would fire +3 here.
        assertEquals(0, tracker.addFlow(stallDelta, udpBased = false))
    }

    @Test
    fun restartStartsTwentySecondGrace() {
        // F3: GRACE_MS is 20_000 (was 60_000).
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.recordRestart(t0)
        assertTrue(tracker.inGrace(t0 + 19_999L))
        assertFalse(tracker.shouldEvaluate(t0 + 19_999L))
        assertFalse(tracker.inGrace(t0 + 20_000L))
    }

    // ---------------------------------------------------------------
    // Network and session hysteresis
    // ---------------------------------------------------------------

    @Test
    fun networkLossResetsScoreAndSnapshot() {
        val tracker = HalfDeadTracker()
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 50_000L, rx = 1_000L))
        tracker.onNetworkLost()
        assertEquals(0, tracker.score)
        // Snapshot was dropped: the next snapshot only sets a baseline.
        assertNull(tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 60_000L, rx = 1_000L)))
    }

    @Test
    fun networkReturnInstallsFreshBaseline() {
        val tracker = HalfDeadTracker()
        tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 50_000L, rx = 1_000L))
        tracker.onNetworkLost()
        val baseline = HalfDeadTracker.FlowCounters(tx = 200_000L, rx = 9_000L)
        assertTrue(tracker.onNetworkReturned(baseline))
        // Deltas are measured from the post-handover baseline, not the old one.
        val delta = tracker.refreshCounters(
            HalfDeadTracker.FlowCounters(tx = 205_000L, rx = 9_500L)
        )
        assertEquals(HalfDeadTracker.FlowDelta(tx = 5_000L, rx = 500L), delta)
    }

    @Test
    fun networkReturnDoesNotScoreSameTick() {
        val tracker = HalfDeadTracker()
        // No prior loss: not a handover, returns false (tick may score).
        assertFalse(tracker.onNetworkReturned(HalfDeadTracker.FlowCounters(0L, 0L)))
        tracker.onNetworkLost()
        // A real handover returns true so the caller skips this tick.
        assertTrue(tracker.onNetworkReturned(HalfDeadTracker.FlowCounters(0L, 0L)))
        assertEquals(0, tracker.score)
    }

    @Test
    fun resetFlowBaselineKeepsProbeScore() {
        val tracker = HalfDeadTracker()
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        tracker.addProbe(-1L, patient = false, timeoutMs = timeoutMs)
        tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 50_000L, rx = 1_000L))
        // Section J: an unusable HEV snapshot drops ONLY the flow baseline.
        tracker.resetFlowBaseline()
        assertEquals(4, tracker.score)
        assertNull(tracker.refreshCounters(HalfDeadTracker.FlowCounters(tx = 60_000L, rx = 2_000L)))
    }

    @Test
    fun nodeSwitchPreservesSessionSwitchBudget() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.recordSwitch(t0)
        tracker.recordSwitch(t0 + 1_000L)
        tracker.beginNode(t0 + 2_000L)
        assertFalse(tracker.canSwitch(t0 + 3_000L))
    }

    @Test
    fun newSessionResetsSwitchBudget() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.recordSwitch(t0)
        tracker.recordSwitch(t0 + 1_000L)
        tracker.resetSession()
        assertTrue(tracker.canSwitch(t0 + 2_000L))
    }

    @Test
    fun twoSwitchesWithinTenMinutesAreAllowed() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        assertTrue(tracker.canSwitch(t0))
        tracker.recordSwitch(t0)
        assertTrue(tracker.canSwitch(t0 + 1_000L))
        tracker.recordSwitch(t0 + 1_000L)
    }

    @Test
    fun thirdSwitchWithinTenMinutesIsRejected() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.recordSwitch(t0)
        tracker.recordSwitch(t0 + 1_000L)
        assertFalse(tracker.canSwitch(t0 + 2_000L))
    }

    @Test
    fun switchBudgetExpiresAfterTenMinutes() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.recordSwitch(t0)
        tracker.recordSwitch(t0 + 1_000L)
        assertTrue(tracker.canSwitch(t0 + 600_001L))
    }

    @Test
    fun backoffUsesSixtySecondDetectorCadence() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.startSwitchBackoff(t0)
        // Evaluation is deferred: nothing is evaluated before the
        // 60-second cadence point, and the backoff window (10 min)
        // dominates the cadence marker, so evaluation resumes only
        // once the backoff has fully elapsed.
        assertFalse(tracker.shouldEvaluate(t0 + 59_999L))
        assertFalse(tracker.shouldEvaluate(t0 + 60_000L))
        assertTrue(tracker.shouldEvaluate(t0 + 600_000L))
    }

    @Test
    fun backoffDoesNotChangeWatchdogCadence() {
        val tracker = HalfDeadTracker()
        val t0 = 1_000_000L
        tracker.startSwitchBackoff(t0)
        // After the backoff the tracker imposes no cadence quantisation
        // of its own: back-to-back ticks both evaluate, so the watchdog
        // loop's own 12 s / 60 s cadence remains the only scheduler.
        assertTrue(tracker.shouldEvaluate(t0 + 600_000L))
        assertTrue(tracker.shouldEvaluate(t0 + 600_001L))
    }

    // ---------------------------------------------------------------
    // Suspect expiration (timestampActive with the suspect TTL)
    // ---------------------------------------------------------------

    @Test
    fun suspectMarkIsActiveBeforeThirtyMinutes() {
        val t0 = 5_000_000L
        assertTrue(
            HalfDeadTracker.timestampActive(
                t0, t0 + 29 * 60_000L, HalfDeadTracker.SUSPECT_TTL_MS
            )
        )
    }

    @Test
    fun suspectMarkExpiresAtThirtyMinutes() {
        val t0 = 5_000_000L
        // House semantics (same as isPeerExhausted): age in 0..TTL is
        // active, so the mark is still active at exactly the TTL and
        // expired immediately after it.
        assertTrue(
            HalfDeadTracker.timestampActive(
                t0, t0 + HalfDeadTracker.SUSPECT_TTL_MS, HalfDeadTracker.SUSPECT_TTL_MS
            )
        )
        assertFalse(
            HalfDeadTracker.timestampActive(
                t0, t0 + HalfDeadTracker.SUSPECT_TTL_MS + 1L, HalfDeadTracker.SUSPECT_TTL_MS
            )
        )
    }

    @Test
    fun futureSuspectTimestampIsInvalid() {
        val t0 = 5_000_000L
        assertFalse(
            HalfDeadTracker.timestampActive(
                t0 + 1_000L, t0, HalfDeadTracker.SUSPECT_TTL_MS
            )
        )
    }

    @Test
    fun missingSuspectTimestampIsInactive() {
        assertFalse(
            HalfDeadTracker.timestampActive(
                0L, 5_000_000L, HalfDeadTracker.SUSPECT_TTL_MS
            )
        )
    }

    @Test
    fun expiredSuspectDoesNotConsumeBudget() {
        // Suspect marks live in preferences, not in the tracker's
        // switch budget: an expired mark is simply inactive and the
        // budget arithmetic is untouched by it.
        val t0 = 5_000_000L
        assertFalse(
            HalfDeadTracker.timestampActive(
                t0, t0 + HalfDeadTracker.SUSPECT_TTL_MS + 1L, HalfDeadTracker.SUSPECT_TTL_MS
            )
        )
        val tracker = HalfDeadTracker()
        assertTrue(tracker.canSwitch(t0))
    }
}

