package com.vray.vpn.usage

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Aggregated per-config accounting WITHOUT any per-user data. Two
 * kinds of report bodies leave the app:
 *
 *   { report_id, config_id, up_bytes, down_bytes, connects, install_id? }
 *
 * - byte reports: up/down deltas, connects = 0;
 * - connect reports: up = down = 0, connects = N successful connections
 *   sealed for one config (see [sealConnects]).
 * - install_id (optional, omitted by pre-upgrade queued reports):
 *   a random UUIDv4 minted once per app install and persisted in
 *   UsageStore under INSTALL_ID_KEY; it is never rotated and resets
 *   only on uninstall / clear-data. It is NOT an Android id, a
 *   hardware id, or a device-derived id, and is never derived from
 *   the user, device, or hardware.
 *
 * report_id is a random UUID minted per report and used by the backend
 * purely for idempotent dedup; it is distinct from install_id, which
 * identifies only the app installation (for distinct-device counting).
 * No Android id, hardware id, or user id ever leaves the app.
 *
 * Design notes (owner spec, v1.9.51):
 *  - HEV counters are cumulative per tunnel session and RESET whenever
 *    the tunnel/core/HEV is torn down or rebuilt. So the tracker keeps
 *    only a baseline PER CONFIG ID and computes deltas on flush points
 *    (config switch, tunnel reset, disconnect).
 *  - A negative delta means "the counter wrapped / HEV restarted since
 *    the last baseline" and is IGNORED (baseline rebases to the new
 *    counter value) — bytes between the last flush and the reset are
 *    lost, by design.
 *  - Pending reports are persisted as COMPLETE report bodies (stable
 *    report_id) in SharedPreferences so a crash/kill between flush
 *    attempts can never double-count: the server dedups on report_id.
 *
 * Connect counting (v1.9.57, owner decisions 2026-12-09):
 *  - a connection is counted ONLY at the verified-success point in the
 *    service (never at onConfigActivated, never on a rebroadcast);
 *  - a reconnect of the SAME config that starts within
 *    [ConfigUsageTracker.RECONNECT_MERGE_WINDOW_MS] after the previous
 *    session ended is merged into that session (not counted again);
 *  - open counters are persisted under [CONNECTS_KEY] and sealed into
 *    complete reports (stable report_id) at flush time, in ONE batch
 *    write together with the pending reports — a kill can never leave
 *    the counter both sealed and still open;
 *  - connect reports never depend on the byte-delta early return: a
 *    session without HEV stats (classic TUN) still counts its connect.
 */

/** Storage seam so the accounting logic is unit-testable on the JVM
 *  without an Android runtime. Implemented by SharedPrefsUsageStore. */
interface UsageStore {
    fun read(key: String): String?
    fun write(key: String, value: String)

    /** Writes several keys as ONE commit. The default writes per key and
     *  is only used by test fakes; SharedPrefsUsageStore overrides it with
     *  a single batch commit (one prefs file = one atomic write). */
    fun writeAll(entries: Map<String, String>) {
        entries.forEach { (key, value) -> write(key, value) }
    }
}

data class UsageReport(
    val reportId: String,
    val configId: String,
    val upBytes: Long,
    val downBytes: Long,
    /** Successful connections sealed into this report (0 for byte reports). */
    val connects: Long = 0L,
    /** Per-install random UUID (null on pre-upgrade queued reports). */
    val installId: String? = null
) {
    fun toJson(): JSONObject = JSONObject()
        .put("report_id", reportId)
        .put("config_id", configId)
        .put("up_bytes", upBytes)
        .put("down_bytes", downBytes)
        .put("connects", connects)
        .apply { if (!installId.isNullOrEmpty()) put("install_id", installId) }

    fun toJsonString(): String = toJson().toString()

    companion object {
        fun fromJson(obj: JSONObject): UsageReport? = runCatching {
            val reportId = obj.getString("report_id")
            val configId = obj.getString("config_id")
            UsageReport(
                reportId = reportId,
                configId = configId,
                upBytes = obj.getLong("up_bytes"),
                downBytes = obj.getLong("down_bytes"),
                // Entries persisted by older builds have no connects field.
                connects = obj.optLong("connects", 0L),
                // install_id absent/empty on entries persisted by older builds.
                installId = obj.optString("install_id", "").takeIf { it.isNotEmpty() }
            )
        }.getOrNull()
    }
}

/** What the caller should do with a report after seeing the server's
 *  answer for it. Pure decision, unit-tested. */
enum class SendDisposition {
    /** 2xx: the server durably acknowledged the report; remove from pending. */
    ACK,
    /** Permanent client error: the report can never succeed; drop it so pending stays clean. */
    DROP,
    /** Transient error or throttling: keep the report for a later flush. */
    RETRY,
}

fun dispositionForHttpStatus(code: Int): SendDisposition = when {
    code in 200..299 -> SendDisposition.ACK
    code == 408 || code == 425 || code == 429 -> SendDisposition.RETRY
    code in 400..499 -> SendDisposition.DROP
    else -> SendDisposition.RETRY
}

class ConfigUsageTracker(private val store: UsageStore) {

    companion object {
        const val PENDING_KEY = "pending_reports_v1"

        /** Open (not yet sealed) successful-connect counters: a JSON object
         *  { config_id: count }. Sealed into [PENDING_KEY] at flush time. */
        const val CONNECTS_KEY = "pending_connects_v1"

        /** Per-install random UUIDv4 for distinct-device counting.
         *  Minted lazily once (see getOrMintInstallIdLocked), never
         *  rotated; resets only on uninstall / clear-data. */
        const val INSTALL_ID_KEY = "install_id_v1"

        /** Per-report cap for connects; must match the backend's
         *  MAX_CONNECTS_PER_REPORT. Larger counts are split into reports. */
        const val MAX_CONNECTS_PER_REPORT = 1000L
        const val MAX_BYTES_PER_REPORT = 1_000_000_000_000L

        // Bound expansion of very large persisted counters. Any remainder stays on disk.
        private const val MAX_NEW_CHUNKS = 64

        /** A reconnect of the SAME config that verifies within this window
         *  after the previous session ended is merged (not counted again). */
        const val RECONNECT_MERGE_WINDOW_MS = 30_000L

        /** config ids that are not UUIDs (e.g. bootstrap nodes) cannot be
         *  attributed server-side — config_usage_daily references
         *  xray_configs(id). Refuse to enqueue rather than burn a 400
         *  on every flush. */
        private val UUID_REGEX = Regex(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
        )
    }

    private val lock = Any()

    /** Config whose bytes are currently being accumulated, or null when
     *  the tunnel is down / no config is active. */
    private var currentConfigId: String? = null

    /** Baseline counters for [currentConfigId]. Meaningful only when
     *  [baselineSet] is true. */
    private var lastTx: Long = 0L
    private var lastRx: Long = 0L
    private var baselineSet: Boolean = false

    /** Monotonic stamp (SystemClock.elapsedRealtime) of the last session
     *  end, -1 when none. In-memory only: a process restart is a new
     *  session anyway. Guarded by [lock]. */
    private var sessionEndedAtMs: Long = -1L

    /** Config of the last CONNECT that was counted (merge reference).
     *  In-memory only, guarded by [lock]. */
    private var lastCountedConfigId: String? = null

    /** Called whenever a node becomes the active tunnel config (initial
     *  connect, failover to a peer, user-picked switch) or the counters
     *  become readable again. [tx]/[rx] are the HEV cumulative counters
     *  (txBytes = upload, rxBytes = download); null when HEV stats are
     *  unavailable (classic-TUN sessions report nothing). */
    fun onConfigActivated(configId: String, tx: Long?, rx: Long?) {
        synchronized(lock) {
            if (currentConfigId == configId) {
                // Repeated activation of the same exit shares the live counters.
                // Keep uncommitted bytes unless the tunnel actually restarted.
                if (tx != null && rx != null && (!baselineSet || tx < lastTx || rx < lastRx)) {
                    rebaseLocked(tx, rx)
                }
                return
            }
            // Different config than the one we were accumulating for:
            // settle the OLD config's bytes against the current counters
            // first, then rebase the baseline onto the new config.
            if (tx != null && rx != null) {
                commitDeltaLocked(tx, rx)
            }
            currentConfigId = configId
            if (tx != null && rx != null) rebaseLocked(tx, rx) else baselineSet = false
        }
    }

    /**
     * Called when the active tunnel changes to a transport that has no
     * attributable config (currently WARP). Commits the outgoing
     * config's final readable delta, then clears identity/baseline.
     */
    fun onUnattributedSessionActivated(tx: Long?, rx: Long?) {
        synchronized(lock) {
            if (tx != null && rx != null) {
                commitDeltaLocked(tx, rx)
            }
            currentConfigId = null
            baselineSet = false
        }
    }

    /** Called right BEFORE the tunnel tears HEV down / resets the TUN,
     *  i.e. while [tx]/[rx] are still meaningful counters of the ACTIVE
     *  config. Commits the accumulated delta to pending. After this the
     *  baseline is dropped because the next counters start from zero. */
    fun commitCurrent(tx: Long, rx: Long) {
        synchronized(lock) {
            commitDeltaLocked(tx, rx)
            // Counters are about to reset with the tunnel: no baseline
            // may survive into the next session.
            baselineSet = false
        }
    }

    /** Called by the service when a tunnel session ends, i.e. the
     *  published state leaves CONNECTED. Starts the merge window. */
    fun markSessionEnded(nowMs: Long) {
        synchronized(lock) {
            sessionEndedAtMs = nowMs
        }
    }

    /** Counts ONE successful connection to [configId]. Called only at the
     *  verified-success point in the service. Returns true when a new
     *  connection was counted, false when it was merged into the previous
     *  session (same config, within [RECONNECT_MERGE_WINDOW_MS]) or the
     *  config id is not attributable. Never touches the byte baseline. */
    fun recordVerifiedConnect(configId: String, nowMs: Long): Boolean = synchronized(lock) {
        if (!UUID_REGEX.matches(configId)) return@synchronized false
        val endedAt = sessionEndedAtMs
        val withinWindow = endedAt >= 0L && (nowMs - endedAt) in 0L..RECONNECT_MERGE_WINDOW_MS
        val merge = configId == lastCountedConfigId && withinWindow
        sessionEndedAtMs = -1L
        lastCountedConfigId = configId
        if (merge) return@synchronized false
        val open = readOpenConnectsLocked().toMutableMap()
        open[configId] = (open[configId] ?: 0L).coerceAtMost(Long.MAX_VALUE - 1) + 1L
        writeOpenConnectsLocked(open)
        true
    }

    /** Seals the open connect counters into complete report bodies, each
     *  with a fresh stable report_id, appended to pending. Called at the
     *  start of every flush, BEFORE [pendingReports]. The sealed reports
     *  and the cleared counters, and the per-install id, are written in
     *  ONE batch, so a kill can never leave the same connections both
     *  sealed and still open. Newly sealed reports carry install_id;
     *  reports queued before the upgrade (installId == null) are not
     *  backfilled. */
    fun sealConnects(newReportId: () -> String = { UUID.randomUUID().toString() }) {
        synchronized(lock) {
            val open = readOpenConnectsLocked()
            if (open.isEmpty()) return
            val installId = getOrMintInstallIdLocked()
            val pending = readPendingLocked().toMutableList()
            val remaining = JSONObject()
            var budget = MAX_NEW_CHUNKS
            for ((configId, count) in open) {
                var left = count
                while (left > 0L && budget > 0) {
                    budget--
                    val chunk = minOf(left, MAX_CONNECTS_PER_REPORT)
                    pending += UsageReport(
                        reportId = newReportId(),
                        configId = configId,
                        upBytes = 0L,
                        downBytes = 0L,
                        connects = chunk,
                        installId = installId
                    )
                    left -= chunk
                }
                if (left > 0L) remaining.put(configId, left)
            }
            store.writeAll(
                mapOf(
                    PENDING_KEY to encodePendingLocked(pending),
                    CONNECTS_KEY to remaining.toString(),
                    INSTALL_ID_KEY to installId
                )
            )
        }
    }

    /** Pending (unacknowledged) reports, oldest first. Reads through the
     *  store so reports survive process death. Tolerates a corrupted
     *  prefs payload by resetting to empty rather than crashing. Open
     *  connect counters are NOT included until [sealConnects] runs. */
    fun pendingReports(): List<UsageReport> = synchronized(lock) { readPendingLocked() }

    /** The API caps each direction independently. Split before sending, including
     *  old queued reports, and persist the ids before the first network call.
     *  Only the first chunk carries the original connect count. */
    internal fun reportsForFlush(): List<UsageReport> = synchronized(lock) {
        val pending = readPendingLocked()
        val limit = MAX_BYTES_PER_REPORT
        fun oversized(r: UsageReport) = r.upBytes > limit || r.downBytes > limit
        val firstLarge = pending.indexOfFirst(::oversized)
        if (firstLarge < 0) return@synchronized pending

        val ready = pending.take(firstLarge).toMutableList()
        var budget = (MAX_NEW_CHUNKS - firstLarge).coerceAtLeast(0)
        for (index in firstLarge until pending.size) {
            var rest = pending[index]
            while (oversized(rest)) {
                if (budget == 0) {
                    if (ready.size > firstLarge) {
                        writePendingLocked(ready + rest + pending.subList(index + 1, pending.size))
                    }
                    return@synchronized ready
                }
                budget--
                val part = rest.copy(
                    upBytes = minOf(rest.upBytes, limit), downBytes = minOf(rest.downBytes, limit)
                )
                ready += part
                rest = rest.copy(
                    reportId = UUID.randomUUID().toString(),
                    upBytes = rest.upBytes - part.upBytes,
                    downBytes = rest.downBytes - part.downBytes,
                    connects = 0L
                )
            }
            ready += rest
        }
        writePendingLocked(ready)
        ready
    }

    /** Removes exactly the given report ids from pending. Called with the
     *  ids the server ACKed (or permanently rejected) after a flush; failed
     *  reports stay queued. */
    fun removeReported(reportIds: Set<String>) {
        if (reportIds.isEmpty()) return
        synchronized(lock) {
            val remaining = readPendingLocked().filterNot { it.reportId in reportIds }
            writePendingLocked(remaining)
        }
    }

    // ------------------------------------------------------------------

    private fun rebaseLocked(tx: Long, rx: Long) {
        lastTx = tx
        lastRx = rx
        baselineSet = true
    }

    private fun commitDeltaLocked(tx: Long, rx: Long) {
        val configId = currentConfigId
        if (configId == null || !baselineSet) {
            rebaseLocked(tx, rx)
            return
        }
        val up = tx - lastTx
        val down = rx - lastRx
        // Negative delta ⇒ HEV restarted / counters reset since the last
        // baseline. Ignored BY DESIGN (owner spec 1); rebase and move on.
        if (up < 0L || down < 0L) {
            rebaseLocked(tx, rx)
            return
        }
        rebaseLocked(tx, rx)
        if (up == 0L && down == 0L) return
        if (!UUID_REGEX.matches(configId)) return
        val installId = getOrMintInstallIdLocked()
        val pending = readPendingLocked().toMutableList()
        pending += UsageReport(
            reportId = UUID.randomUUID().toString(),
            configId = configId,
            upBytes = up,
            downBytes = down,
            connects = 0L,
            installId = installId
        )
        writePendingLocked(pending)
    }

    private fun readPendingLocked(): List<UsageReport> {
        val raw = store.read(PENDING_KEY) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { UsageReport.fromJson(it)?.let(::add) }
                }
            }
        }.getOrElse {
            // Corrupted payload: reset instead of crash-looping flushes.
            writePendingLocked(emptyList())
            emptyList()
        }
    }

    private fun encodePendingLocked(reports: List<UsageReport>): String {
        val arr = JSONArray()
        reports.forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    private fun writePendingLocked(reports: List<UsageReport>) {
        store.write(PENDING_KEY, encodePendingLocked(reports))
    }

    private fun readOpenConnectsLocked(): Map<String, Long> {
        val raw = store.read(CONNECTS_KEY) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val result = LinkedHashMap<String, Long>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val count = obj.optLong(key, 0L)
                if (count > 0L && UUID_REGEX.matches(key)) result[key] = count
            }
            result
        }.getOrElse {
            // Corrupted counters: drop them rather than crash the connect path.
            store.write(CONNECTS_KEY, "{}")
            emptyMap()
        }
    }

    private fun writeOpenConnectsLocked(open: Map<String, Long>) {
        val obj = JSONObject()
        open.forEach { (key, count) -> obj.put(key, count) }
        store.write(CONNECTS_KEY, obj.toString())
    }

    /** Returns the persisted per-install id, minting and persisting a
     *  fresh random UUIDv4 when absent or corrupt. The caller must
     *  hold [lock]. A valid stored value is never rotated. */
    private fun getOrMintInstallIdLocked(): String {
        val existing = store.read(INSTALL_ID_KEY)
        if (existing != null && UUID_REGEX.matches(existing)) return existing
        val fresh = UUID.randomUUID().toString()
        store.write(INSTALL_ID_KEY, fresh)
        return fresh
    }
}
