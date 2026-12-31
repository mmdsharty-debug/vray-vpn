package com.vray.vpn.service

/**
 * Pure-Kotlin half-death scoring and hysteresis.
 *
 * All timestamps supplied by the service use elapsedRealtime(), not
 * wall-clock time. Node resets preserve the session-wide switch budget.
 */
internal class HalfDeadTracker {

    data class FlowCounters(val tx: Long, val rx: Long)

    data class FlowDelta(val tx: Long, val rx: Long)

    companion object {
        const val TRIGGER_SCORE = 6

        /** Score a same-node restart leaves behind (F4): a still-dead
         *  node re-triggers after roughly +3 of new evidence instead
         *  of rebuilding all the way from 0. */
        const val RESTART_SCORE_FLOOR = 3

        const val DEMAND_BYTES = 10L * 1024L
        const val HEALTHY_RX_BYTES = 1024L

        /** Per-window floor of the cumulative stalled-demand gate (F5):
         *  a starved window below this size neither joins nor resets
         *  the current run — it only pauses it. */
        const val STALLED_TX_FLOOR_BYTES = 3L * 1024L

        const val GRACE_MS = 20_000L
        const val RESTART_ESCALATION_MS = 5 * 60_000L
        const val SWITCH_WINDOW_MS = 10 * 60_000L
        const val SWITCH_BUDGET = 2
        const val DETECTOR_BACKOFF_MS = 10 * 60_000L
        const val BACKOFF_CADENCE_MS = 60_000L
        const val SUSPECT_TTL_MS = 30 * 60_000L

        const val NORMAL_SLOW_FLOOR_MS = 2_500L
        const val PATIENT_SLOW_MS = 2_500L

        /**
         * A timestamp is active only when it is positive, not in the
         * future, and its age has not exceeded the requested TTL.
         */
        fun timestampActive(
            markedAt: Long,
            now: Long,
            ttl: Long
        ): Boolean {
            if (markedAt <= 0L || ttl < 0L) return false
            return now - markedAt in 0..ttl
        }

        fun normalSlowThreshold(timeoutMs: Long): Long =
            maxOf(
                NORMAL_SLOW_FLOOR_MS,
                (timeoutMs * 0.6).toLong()
            )
    }

    var score: Int = 0
        private set

    private var previousCounters: FlowCounters? = null
    private var stallWindows = 0
    private var stallRunTxBytes = 0L
    private var sameNodeRestarts = 0
    private var lastRestartAt = 0L
    private var graceUntil = 0L
    private var networkWasAbsent = false
    private var suppressed = false
    private var backoffUntil = 0L
    private var nextEvaluationAt = 0L

    private val switchTimestamps = ArrayDeque<Long>()

    /** A new connection workflow starts a new session budget. */
    fun resetSession() {
        resetNodeState()
        switchTimestamps.clear()
        networkWasAbsent = false
        suppressed = false
        backoffUntil = 0L
        nextEvaluationAt = 0L
    }

    /**
     * A peer switch changes the node, not the overall connection
     * session. Preserve the 10-minute switch budget.
     */
    fun beginNode(now: Long) {
        resetNodeState()
        graceUntil = now + GRACE_MS
        networkWasAbsent = false
        suppressed = false
    }

    private fun resetNodeState() {
        score = 0
        previousCounters = null
        resetStallRun()
        sameNodeRestarts = 0
        lastRestartAt = 0L
        graceUntil = 0L
    }

    /** Clears the whole stalled-demand run (window count and the
     *  accumulated tx sum). Used at EVERY site that used to reset
     *  `stallWindows`, so a stale run can never survive a restart,
     *  node change or network handover (F4/F5 reset completeness). */
    private fun resetStallRun() {
        stallWindows = 0
        stallRunTxBytes = 0L
    }

    fun onConnected(now: Long) {
        graceUntil = now + GRACE_MS
    }

    fun inGrace(now: Long): Boolean = now < graceUntil

    fun shouldEvaluate(now: Long): Boolean =
        !suppressed &&
            now >= graceUntil &&
            now >= backoffUntil &&
            now >= nextEvaluationAt

    /**
     * Refresh the baseline without scoring. The first snapshot and
     * counter resets never produce a synthetic demand window.
     */
    fun refreshCounters(current: FlowCounters): FlowDelta? {
        val previous = previousCounters
        previousCounters = current

        if (previous == null) return null

        val tx = current.tx - previous.tx
        val rx = current.rx - previous.rx

        if (tx < 0L || rx < 0L) {
            resetStallRun()
            return null
        }

        return FlowDelta(tx, rx)
    }

    /** Returns the probe contribution: +2, +1, or -1. */
    fun addProbe(
        delayMs: Long,
        patient: Boolean,
        timeoutMs: Long
    ): Int {
        val contribution = when {
            delayMs <= 0L -> 2
            !patient && delayMs > timeoutMs -> 2
            patient && delayMs > PATIENT_SLOW_MS -> 1
            !patient && delayMs > normalSlowThreshold(timeoutMs) -> 1
            else -> -1
        }
        applyScore(contribution)
        return contribution
    }

    /**
     * Apply one HEV demand window (F5 cumulative gate).
     *
     * A healthy window (rx >= HEALTHY_RX_BYTES) clears the run and
     * scores -1. A starved window with tx >= STALLED_TX_FLOOR_BYTES
     * joins the current run (window count + accumulated tx sum); a
     * lighter starved window is idle and only pauses the run. The run
     * fires +3 (TCP) / +4 (UDP) on the window that brings BOTH the
     * count to >= 2 and the accumulated sum to >= DEMAND_BYTES — no
     * extra confirmation window.
     */
    fun addFlow(delta: FlowDelta, udpBased: Boolean): Int {
        if (delta.rx >= HEALTHY_RX_BYTES) {
            resetStallRun()
            applyScore(-1)
            return -1
        }

        // Starved window below the per-window floor: idle — it neither
        // joins nor resets the run (a gentle retryer's light windows
        // pause accumulation instead of destroying it).
        if (delta.tx < STALLED_TX_FLOOR_BYTES) {
            return 0
        }

        stallWindows++
        stallRunTxBytes += delta.tx
        if (stallWindows < 2 || stallRunTxBytes < DEMAND_BYTES) return 0

        resetStallRun()
        val contribution = if (udpBased) 4 else 3
        applyScore(contribution)
        return contribution
    }

    private fun applyScore(delta: Int) {
        score = (score + delta).coerceAtLeast(0)
    }

    fun triggered(): Boolean = score >= TRIGGER_SCORE

    fun restartAllowed(now: Long, maximum: Int): Boolean {
        if (sameNodeRestarts >= maximum) return false
        if (lastRestartAt > 0L &&
            now - lastRestartAt in 0..RESTART_ESCALATION_MS
        ) return false
        return true
    }

    fun recordRestart(now: Long) {
        sameNodeRestarts++
        lastRestartAt = now
        score = RESTART_SCORE_FLOOR
        resetStallRun()
        previousCounters = null
        graceUntil = now + GRACE_MS
    }

    fun canSwitch(now: Long): Boolean {
        pruneSwitches(now)
        return switchTimestamps.size < SWITCH_BUDGET
    }

    fun recordSwitch(now: Long) {
        pruneSwitches(now)
        switchTimestamps.addLast(now)
    }

    private fun pruneSwitches(now: Long) {
        while (switchTimestamps.isNotEmpty() &&
            now - switchTimestamps.first() >= SWITCH_WINDOW_MS
        ) {
            switchTimestamps.removeFirst()
        }
    }

    fun startSwitchBackoff(now: Long) {
        backoffUntil = now + DETECTOR_BACKOFF_MS
        nextEvaluationAt = now + BACKOFF_CADENCE_MS
    }

    fun suppress() {
        suppressed = true
    }

    fun onNetworkLost() {
        score = 0
        resetStallRun()
        previousCounters = null
        networkWasAbsent = true
    }

    /**
     * The returning network is a new packet path. Install its baseline
     * and skip evidence accumulated before the handover.
     *
     * Returns true when a handover actually happened (the network had
     * been absent), so the caller can skip scoring for this tick.
     */
    fun onNetworkReturned(current: FlowCounters?): Boolean {
        if (!networkWasAbsent) return false
        score = 0
        resetStallRun()
        previousCounters = current
        networkWasAbsent = false
        return true
    }

    /** Discard an unusable HEV baseline without erasing probe evidence. */
    fun resetFlowBaseline() {
        previousCounters = null
        resetStallRun()
    }

    fun resetScoreAndBaseline(current: FlowCounters?) {
        score = 0
        resetStallRun()
        previousCounters = current
    }
}

