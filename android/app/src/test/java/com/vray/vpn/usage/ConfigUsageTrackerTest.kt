package com.vray.vpn.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

class ConfigUsageTrackerTest {

    private val cfgA = "11111111-1111-4111-8111-111111111111"
    private val cfgB = "22222222-2222-4222-8222-222222222222"

    private lateinit var store: InMemoryUsageStore
    private lateinit var tracker: ConfigUsageTracker

    @Before
    fun setUp() {
        store = InMemoryUsageStore()
        tracker = ConfigUsageTracker(store)
    }

    @Test
    fun repeatActivationDoesNotEraseBytesOfTheSameExit() {
        tracker.onConfigActivated(cfgA, 10, 30)
        tracker.onConfigActivated(cfgA, 100, 200)
        tracker.onConfigActivated(cfgA, null, null)
        tracker.commitCurrent(120, 310)
        assertEquals(110L, tracker.pendingReports().single().upBytes)
        assertEquals(280L, tracker.pendingReports().single().downBytes)
    }

    @Test
    fun sameExitWithResetCountersStartsANewBaseline() {
        tracker.onConfigActivated(cfgA, 100, 200)
        tracker.onConfigActivated(cfgA, 2, 4)
        tracker.commitCurrent(3, 10)
        tracker.onConfigActivated(cfgA, 500, 700)
        tracker.commitCurrent(510, 710)
        assertEquals(listOf(1L, 10L), tracker.pendingReports().map { it.upBytes })
        assertEquals(listOf(6L, 10L), tracker.pendingReports().map { it.downBytes })
    }

    @Test
    fun throttlingAndTransientHttpErrorsKeepPendingReports() {
        for (code in listOf(408, 425, 429)) {
            assertEquals(SendDisposition.RETRY, dispositionForHttpStatus(code))
        }
    }

    @Test
    fun deltaIsAttributedToConfigBeforeSwitch() {
        tracker.onConfigActivated(cfgA, tx = 1_000L, rx = 500L)
        // Counters grow while A is active.
        // Config switch to B: the delta between the baseline and the
        // counters at switch time belongs to A.
        tracker.onConfigActivated(cfgB, tx = 1_600L, rx = 800L)

        val pending = tracker.pendingReports()
        assertEquals(1, pending.size)
        assertEquals(cfgA, pending[0].configId)
        assertEquals(600L, pending[0].upBytes)
        assertEquals(300L, pending[0].downBytes)

        // And the baseline for B starts at the switch-time counters.
        tracker.commitCurrent(tx = 1_900L, rx = 1_000L)
        val pendingAfter = tracker.pendingReports()
        assertEquals(2, pendingAfter.size)
        assertEquals(cfgB, pendingAfter[1].configId)
        assertEquals(300L, pendingAfter[1].upBytes)
        assertEquals(200L, pendingAfter[1].downBytes)
    }

    @Test
    fun negativeDeltaIsIgnoredAndBaselineRebases() {
        tracker.onConfigActivated(cfgA, tx = 9_000L, rx = 9_000L)
        // HEV restarted: counters reset to small values.
        tracker.commitCurrent(tx = 100L, rx = 200L)
        assertTrue(tracker.pendingReports().isEmpty())

        // The session after the reset must count from the rebased baseline.
        tracker.onConfigActivated(cfgA, tx = 350L, rx = 500L)
        tracker.commitCurrent(tx = 400L, rx = 700L)
        val pending = tracker.pendingReports()
        assertEquals(1, pending.size)
        assertEquals(cfgA, pending[0].configId)
        assertEquals(50L, pending[0].upBytes)
        assertEquals(200L, pending[0].downBytes)
    }

    @Test
    fun pendingReportsSurviveProcessDeathViaPrefs() {
        tracker.onConfigActivated(cfgA, tx = 1_000L, rx = 1_000L)
        tracker.commitCurrent(tx = 1_500L, rx = 1_800L)
        assertEquals(1, tracker.pendingReports().size)

        // Simulate process death: a brand-new tracker over the SAME store
        // must see the pending report (with its stable report_id).
        val revived = ConfigUsageTracker(store)
        val pending = revived.pendingReports()
        assertEquals(1, pending.size)
        assertEquals(cfgA, pending[0].configId)
        assertEquals(500L, pending[0].upBytes)
        assertEquals(800L, pending[0].downBytes)
        assertNotNull(pending[0].reportId)
        assertTrue(pending[0].reportId.isNotBlank())
    }

    @Test
    fun dispositionForHttpStatusImplementsAckDropRetry() {
        assertEquals(SendDisposition.ACK, dispositionForHttpStatus(200))
        assertEquals(SendDisposition.ACK, dispositionForHttpStatus(204))
        assertEquals(SendDisposition.DROP, dispositionForHttpStatus(400))
        assertEquals(SendDisposition.DROP, dispositionForHttpStatus(404))
        assertEquals(SendDisposition.DROP, dispositionForHttpStatus(413))
        assertEquals(SendDisposition.RETRY, dispositionForHttpStatus(500))
        assertEquals(SendDisposition.RETRY, dispositionForHttpStatus(503))
        assertEquals(SendDisposition.RETRY, dispositionForHttpStatus(0))
    }

    @Test
    fun failedFlushKeepsPendingAndSuccessClearsOnlyAcked() {
        tracker.onConfigActivated(cfgA, tx = 0L, rx = 0L)
        tracker.commitCurrent(tx = 100L, rx = 200L)
        tracker.onConfigActivated(cfgB, tx = 0L, rx = 0L)
        tracker.commitCurrent(tx = 300L, rx = 50L)
        val pendingBefore = tracker.pendingReports()
        assertEquals(2, pendingBefore.size)

        // Simulate a flush where the first report was ACKed by the server
        // and the second failed with 5xx (RETRY): only the ACKed id is
        // removed; the failed report keeps its delta and its report_id.
        val acked = pendingBefore[0].reportId
        tracker.removeReported(setOf(acked))
        val remaining = tracker.pendingReports()
        assertEquals(1, remaining.size)
        assertEquals(pendingBefore[1].reportId, remaining[0].reportId)
        assertEquals(cfgB, remaining[0].configId)
        assertEquals(300L, remaining[0].upBytes)
        assertEquals(50L, remaining[0].downBytes)
    }

    @Test
    fun zeroDeltaProducesNoReport() {
        tracker.onConfigActivated(cfgA, tx = 5_000L, rx = 5_000L)
        tracker.commitCurrent(tx = 5_000L, rx = 5_000L)
        assertTrue(tracker.pendingReports().isEmpty())
    }

    @Test
    fun nonUuidConfigIdIsNeverReported() {
        tracker.onConfigActivated("bootstrap-0", tx = 1_000L, rx = 1_000L)
        tracker.commitCurrent(tx = 2_000L, rx = 2_000L)
        assertTrue(tracker.pendingReports().isEmpty())
    }

    // ---------------- connect counting ----------------

    @Test
    fun connectWithoutAnyBytesIsCounted() {
        // Classic-TUN session: no HEV counters at all (null bytes). The
        // verified connect must still be counted.
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 1_000L))
        tracker.sealConnects { "rid-connect-1" }
        val pending = tracker.pendingReports()
        assertEquals(1, pending.size)
        assertEquals(cfgA, pending[0].configId)
        assertEquals(1L, pending[0].connects)
        assertEquals(0L, pending[0].upBytes)
        assertEquals(0L, pending[0].downBytes)
        assertEquals("rid-connect-1", pending[0].reportId)
    }

    @Test
    fun connectIsNotCountedWithoutVerification() {
        // onConfigActivated alone (attempt before verification) must not count.
        tracker.onConfigActivated(cfgA, tx = 0L, rx = 0L)
        tracker.sealConnects()
        assertTrue(tracker.pendingReports().isEmpty())
    }

    @Test
    fun sameConfigReconnectWithin30sIsMerged() {
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 0L))
        tracker.markSessionEnded(nowMs = 10_000L)
        assertFalse(tracker.recordVerifiedConnect(cfgA, nowMs = 10_000L + 29_999L))
        tracker.sealConnects()
        assertEquals(1L, tracker.pendingReports().sumOf { it.connects })
    }

    @Test
    fun sameConfigReconnectAfter30sCountsAsNew() {
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 0L))
        tracker.markSessionEnded(nowMs = 10_000L)
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 10_000L + 30_001L))
        tracker.sealConnects()
        assertEquals(2L, tracker.pendingReports().sumOf { it.connects })
    }

    @Test
    fun differentConfigWithinWindowAlwaysCounts() {
        // Peer failover: a different config is a new connection even if fast.
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 0L))
        tracker.markSessionEnded(nowMs = 10_000L)
        assertTrue(tracker.recordVerifiedConnect(cfgB, nowMs = 10_500L))
        tracker.sealConnects()
        val pending = tracker.pendingReports()
        assertEquals(2L, pending.sumOf { it.connects })
        assertEquals(setOf(cfgA, cfgB), pending.map { it.configId }.toSet())
    }

    @Test
    fun connectWithoutPriorSessionEndIsCounted() {
        // No markSessionEnded (e.g. process restarted): never merged.
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 0L))
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 1L))
    }

    @Test
    fun nonUuidConnectIsNeverCounted() {
        assertFalse(tracker.recordVerifiedConnect("bootstrap-0", nowMs = 0L))
        tracker.sealConnects()
        assertTrue(tracker.pendingReports().isEmpty())
    }

    @Test
    fun connectsDoNotTouchByteBaselineOrBytePendingReports() {
        tracker.onConfigActivated(cfgA, tx = 1_000L, rx = 1_000L)
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 0L))
        tracker.commitCurrent(tx = 1_500L, rx = 1_200L)
        tracker.sealConnects()
        val pending = tracker.pendingReports()
        assertEquals(2, pending.size)
        val bytes = pending.first { it.connects == 0L }
        assertEquals(500L, bytes.upBytes)
        assertEquals(200L, bytes.downBytes)
        assertEquals(1L, pending.first { it.connects == 1L }.connects)
    }

    @Test
    fun sealingIsIdempotentAndSurvivesProcessDeath() {
        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 0L))
        tracker.sealConnects { "rid-a" }
        // Second seal without new connects must not duplicate anything.
        tracker.sealConnects { "rid-should-not-be-used" }
        val revived = ConfigUsageTracker(store)
        val pending = revived.pendingReports()
        assertEquals(1, pending.size)
        assertEquals("rid-a", pending[0].reportId)
        assertEquals(1L, pending[0].connects)
    }

    @Test
    fun oversizeReportsPreserveTotalsAndRetryIdsAcrossRestarts() {
        val limit = ConfigUsageTracker.MAX_BYTES_PER_REPORT
        tracker.onConfigActivated(cfgA, 0, 0)
        tracker.commitCurrent(limit + 15, 2 * limit + 7)
        val pieces = tracker.reportsForFlush()
        assertEquals(3, pieces.size)
        assertEquals(listOf(limit, 15L, 0L), pieces.map { it.upBytes })
        assertEquals(listOf(limit, limit, 7L), pieces.map { it.downBytes })
        assertEquals(3, pieces.map { it.reportId }.distinct().size)
        assertEquals(1, pieces.map { it.installId }.distinct().size)
        assertEquals(pieces, ConfigUsageTracker(store).reportsForFlush())
        tracker.removeReported(setOf(pieces.first().reportId))
        assertEquals(pieces.drop(1), tracker.reportsForFlush())
    }

    @Test
    fun veryLargeCounterExpandsInBoundedBatchesAndRetainsRemainder() {
        tracker.onConfigActivated(cfgA, 0, 0)
        tracker.commitCurrent(Long.MAX_VALUE, 2)
        val batch = tracker.reportsForFlush()
        assertTrue(batch.size in 1..64)
        assertEquals(batch, tracker.reportsForFlush())
        assertEquals(Long.MAX_VALUE, tracker.pendingReports().sumOf { it.upBytes })
        tracker.removeReported(batch.map { it.reportId }.toSet())
        assertEquals(Long.MAX_VALUE - batch.sumOf { it.upBytes }, tracker.pendingReports().single().upBytes)
    }

    @Test
    fun hugeConnectCountIsPartiallySealedWithoutDroppingTheRemainder() {
        store.write(ConfigUsageTracker.CONNECTS_KEY, org.json.JSONObject().put(cfgA, 64005).toString())
        tracker.sealConnects()
        assertEquals(64000L, tracker.pendingReports().sumOf { it.connects })
        ConfigUsageTracker(store).sealConnects()
        assertEquals(64005L, tracker.pendingReports().sumOf { it.connects })
    }

    @Test
    fun sealedConnectsSplitIntoCappedReports() {
        val total = ConfigUsageTracker.MAX_CONNECTS_PER_REPORT + 1L
        for (i in 0 until total) {
            val now = i * 100_000L
            assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = now))
            tracker.markSessionEnded(nowMs = now + 1L)
        }
        tracker.sealConnects()
        val pending = tracker.pendingReports()
        assertEquals(2, pending.size)
        assertEquals(ConfigUsageTracker.MAX_CONNECTS_PER_REPORT, pending[0].connects)
        assertEquals(1L, pending[1].connects)
        assertEquals(total, pending.sumOf { it.connects })
    }

    @Test
    fun reportJsonRoundTripKeepsConnectsAndOldEntriesDefaultToZero() {
        val report = UsageReport("3fa85f64-5717-4562-b3fc-2c963f66afa6", cfgA, 0L, 0L, connects = 4L)
        val back = UsageReport.fromJson(org.json.JSONObject(report.toJsonString()))
        assertEquals(report, back)
        val legacy = org.json.JSONObject(
            "{\"report_id\":\"x\",\"config_id\":\"$cfgA\",\"up_bytes\":1,\"down_bytes\":2}"
        )
        assertEquals(0L, UsageReport.fromJson(legacy)!!.connects)
    }

    // ---------------- install id (distinct-device counting) ----------------

    @Test
    fun mintsValidInstallIdOnceAndPersistsUnderInstallIdV1() {
        val uuidRegex = Regex(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
        )
        assertEquals("install_id_v1", ConfigUsageTracker.INSTALL_ID_KEY)
        assertTrue(store.read(ConfigUsageTracker.INSTALL_ID_KEY) == null)

        tracker.onConfigActivated(cfgA, tx = 1_000L, rx = 1_000L)
        tracker.commitCurrent(tx = 1_500L, rx = 1_800L)

        val stored = store.read(ConfigUsageTracker.INSTALL_ID_KEY)
        assertNotNull(stored)
        assertTrue(uuidRegex.matches(stored!!))
        val pending = tracker.pendingReports()
        assertEquals(1, pending.size)
        assertEquals(stored, pending[0].installId)
        assertEquals(stored, pending[0].toJson().getString("install_id"))
        assertTrue(pending[0].reportId != pending[0].installId)

        // A second report reuses the same minted id (never rotated).
        tracker.onConfigActivated(cfgA, tx = 1_500L, rx = 1_800L)
        tracker.commitCurrent(tx = 1_600L, rx = 1_900L)
        val afterSecond = tracker.pendingReports()
        assertEquals(2, afterSecond.size)
        assertEquals(stored, afterSecond[1].installId)
        assertEquals(stored, store.read(ConfigUsageTracker.INSTALL_ID_KEY))
    }

    @Test
    fun reusesInstallIdAcrossReportsAndTrackerInstances() {
        val uuidRegex = Regex(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
        )
        tracker.onConfigActivated(cfgA, tx = 0L, rx = 0L)
        tracker.commitCurrent(tx = 100L, rx = 200L)
        val firstInstallId = tracker.pendingReports()[0].installId
        assertNotNull(firstInstallId)
        assertTrue(uuidRegex.matches(firstInstallId!!))
        assertEquals(firstInstallId, store.read(ConfigUsageTracker.INSTALL_ID_KEY))

        // Process restart: a new tracker over the SAME store must reuse
        // the persisted install_id for both byte and connect reports.
        val revived = ConfigUsageTracker(store)
        revived.onConfigActivated(cfgB, tx = 0L, rx = 0L)
        revived.commitCurrent(tx = 300L, rx = 400L)
        assertTrue(revived.recordVerifiedConnect(cfgA, nowMs = 0L))
        revived.sealConnects { "rid-reused-install-connect" }

        val all = revived.pendingReports()
        assertEquals(3, all.size)
        assertTrue(all.all { it.installId == firstInstallId })
        assertTrue(all.all { it.reportId != it.installId })
        assertEquals(firstInstallId, store.read(ConfigUsageTracker.INSTALL_ID_KEY))
    }

    @Test
    fun corruptedInstallIdIsReplacedWithFreshUuid() {
        val uuidRegex = Regex(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
        )
        store.write(ConfigUsageTracker.INSTALL_ID_KEY, "not-a-uuid")

        tracker.onConfigActivated(cfgA, tx = 0L, rx = 0L)
        tracker.commitCurrent(tx = 10L, rx = 20L)

        val stored = store.read(ConfigUsageTracker.INSTALL_ID_KEY)
        assertNotNull(stored)
        assertTrue(stored != "not-a-uuid")
        assertTrue(uuidRegex.matches(stored!!))
        val pending = tracker.pendingReports()
        assertEquals(1, pending.size)
        assertEquals(stored, pending[0].installId)
        assertEquals(stored, pending[0].toJson().getString("install_id"))
        assertTrue(pending[0].reportId != pending[0].installId)
    }

    @Test
    fun preUpgradePendingReportsParseWithoutInstallId() {
        store.write(
            ConfigUsageTracker.PENDING_KEY,
            "[{\"report_id\":\"legacy-report-1\",\"config_id\":\"$cfgA\"," +
                "\"up_bytes\":11,\"down_bytes\":22,\"connects\":0}]"
        )

        val before = tracker.pendingReports()
        assertEquals(1, before.size)
        assertEquals("legacy-report-1", before[0].reportId)
        assertEquals(cfgA, before[0].configId)
        assertEquals(11L, before[0].upBytes)
        assertEquals(22L, before[0].downBytes)
        assertEquals(0L, before[0].connects)
        assertTrue(before[0].installId == null)
        assertFalse(before[0].toJson().has("install_id"))

        assertTrue(tracker.recordVerifiedConnect(cfgA, nowMs = 0L))
        tracker.sealConnects { "rid-new-connect-after-upgrade" }

        val after = tracker.pendingReports()
        assertEquals(2, after.size)
        val legacyAfter = after.first { it.reportId == "legacy-report-1" }
        assertTrue(legacyAfter.installId == null)
        assertFalse(legacyAfter.toJson().has("install_id"))
        assertEquals(11L, legacyAfter.upBytes)
        assertEquals(22L, legacyAfter.downBytes)
        assertEquals(0L, legacyAfter.connects)

        val sealed = after.first { it.reportId == "rid-new-connect-after-upgrade" }
        assertEquals(cfgA, sealed.configId)
        assertEquals(1L, sealed.connects)
        assertNotNull(sealed.installId)
        assertEquals(store.read(ConfigUsageTracker.INSTALL_ID_KEY), sealed.installId)
        assertEquals(sealed.installId, sealed.toJson().getString("install_id"))
        assertTrue(sealed.reportId != sealed.installId)
    }

    private class InMemoryUsageStore : UsageStore {
        private val data = HashMap<String, String>()
        override fun read(key: String): String? = data[key]
        override fun write(key: String, value: String) {
            data[key] = value
        }
    }
}
