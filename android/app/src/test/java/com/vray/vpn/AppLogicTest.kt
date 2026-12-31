package com.vray.vpn

import com.vray.vpn.network.AdsFrequencyCap
import com.vray.vpn.network.AdsFrequencyEvaluator
import com.vray.vpn.network.AdsSettings
import com.vray.vpn.network.AdsSettingsStore
import com.vray.vpn.network.VpnNode
import com.vray.vpn.network.compareVersions
import com.vray.vpn.network.effectiveLatestVersion
import com.vray.vpn.network.isForcedUpdate
import com.vray.vpn.network.isUpdateRequired
import com.vray.vpn.network.parseAppUpdateInfo
import com.vray.vpn.network.shouldShowPopup
import com.vray.vpn.service.VpnStateStore
import com.vray.vpn.service.VrayVpnService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class AppLogicTest {

    @Test
    fun appUpdateParsesNullsCleanlyAndComparesVersions() {
        val parsed = parseAppUpdateInfo(
            """
            {
              "min_required_version": "v1.9.40",
              "force_update": true,
              "store_url": "https://example.com/vray.apk",
              "popup": { "title": null, "message": "  اطلاعیه جدید  " }
            }
            """.trimIndent()
        )
        assertEquals("v1.9.40", parsed.minRequiredVersion)
        assertTrue(parsed.forceUpdate)
        assertEquals("https://example.com/vray.apk", parsed.storeUrl)
        assertNull(parsed.popupTitle)
        assertEquals("اطلاعیه جدید", parsed.popupMessage)
        assertTrue(parsed.hasPopup)

        assertTrue(compareVersions("1.9.9", "1.9.40") < 0)
        assertEquals(0, compareVersions("1.9.40", "v1.9.40"))
        assertEquals(0, compareVersions("1.9.40-beta", "1.9.40"))
        assertTrue(compareVersions("2.0", "1.9.99") > 0)

        assertTrue(isUpdateRequired("1.9.39", parsed))
        assertFalse(isUpdateRequired("1.9.40", parsed))
        assertFalse(isUpdateRequired("1.9.39", parsed.copy(storeUrl = null)))
    }

    @Test
    fun updateDialogTargetsLatestVersionAndForcedFloor() {
        // Panel state for a 1.9.50 release: latest=1.9.50, min=1.9.40, force=true.
        val info = parseAppUpdateInfo(
            """
            {
                "min_required_version": "1.9.40",
                "force_update": true,
                "store_url": "https://example.com/app.apk",
                "latest_version": "1.9.50",
                "popup_only_for_older_versions": true
            }
            """.trimIndent()
        )
        // نسخهٔ برابر با latest → هیچ دیالوگی.
        assertFalse(isUpdateRequired("1.9.50", info))
        // current < latest → دیالوگ (قابل رد، چون بالای min است).
        assertTrue(isUpdateRequired("1.9.45", info))
        assertFalse(isForcedUpdate("1.9.45", info))
        // current < min + force → اجباری.
        assertTrue(isUpdateRequired("1.9.39", info))
        assertTrue(isForcedUpdate("1.9.39", info))
        // لینک خالی → هیچ دیالوگی.
        assertFalse(isUpdateRequired("1.9.30", info.copy(storeUrl = null)))
    }

    @Test
    fun popupRestrictedToOlderVersions() {
        val info = parseAppUpdateInfo(
            """
            {
                "min_required_version": "1.9.40",
                "force_update": false,
                "store_url": "https://example.com/app.apk",
                "latest_version": "1.9.50",
                "popup_only_for_older_versions": true,
                "popup": {"title": "New", "message": "Update available"}
            }
            """.trimIndent()
        )
        // کاربر به‌روز (روی latest) پاپ‌آپ «نسخهٔ جدید» را نمی‌بیند.
        assertFalse(shouldShowPopup("1.9.50", info))
        // کاربر عقب‌تر پاپ‌آپ را می‌بیند.
        assertTrue(shouldShowPopup("1.9.45", info))
    }

    @Test
    fun legacyPayloadWithoutNewFieldsBehavesLikeBefore() {
        val legacy = parseAppUpdateInfo(
            """
            {
                "min_required_version": "1.9.40",
                "force_update": true,
                "store_url": "https://example.com/app.apk",
                "popup": {"title": "Hi", "message": "Hello"}
            }
            """.trimIndent()
        )
        // latestVersion غایب یعنی latest = min.
        assertEquals("1.9.40", effectiveLatestVersion(legacy))
        assertTrue(isUpdateRequired("1.9.39", legacy))
        assertFalse(isUpdateRequired("1.9.40", legacy))
        // popupOnlyForOlderVersions غایب یعنی رفتار قدیمی: پاپ‌آپ
        // نسخه‌کور، برای همه (حتی کاربرِ به‌روز) نشان داده می‌شود.
        assertTrue(shouldShowPopup("1.9.40", legacy))
        assertTrue(shouldShowPopup("1.9.39", legacy))
    }

    @Test
    fun countryUiAndCategoriesMatchNormalizedNames() {
        assertEquals("آلمان", CountryUi.nameFa("de"))
        assertEquals("🇩🇪", CountryUi.flagEmoji("DE"))
        assertEquals("🌐", CountryUi.flagEmoji("INVALID"))
        assertTrue(CountryUi.isCategory("cat_gaming"))
        assertFalse(CountryUi.isCategory("DE"))

        val gaming = ServerCategories.findById("cat_gaming")!!
        val ai = ServerCategories.findById("cat_ai")!!
        val nodes = listOf(
            VpnNode(id = "1", name = "سرور گیمینگ پابجي", countryCode = "DE", protocol = "VLESS", xrayJsonConfig = ""),
            VpnNode(id = "2", name = "US ChatGPT Fast", countryCode = "US", protocol = "VLESS", xrayJsonConfig = ""),
            VpnNode(id = "3", name = "NL Standard", countryCode = "NL", protocol = "VLESS", xrayJsonConfig = "")
        )
        assertEquals(listOf("1"), ServerCategories.matchingNodes(gaming, nodes).map { it.id })
        assertEquals(listOf("2"), ServerCategories.matchingNodes(ai, nodes).map { it.id })
    }

    @Test
    fun vpnStateStoreAtomicUpdatesAndPingGuard() {
        VpnStateStore.update(VrayVpnService.STATE_DISCONNECTED)
        val afterDisconnect = VpnStateStore.state.value.eventId

        // Ping updates while disconnected must be ignored
        VpnStateStore.updatePing(123L)
        assertEquals(VrayVpnService.STATE_DISCONNECTED, VpnStateStore.state.value.state)
        assertEquals(afterDisconnect, VpnStateStore.state.value.eventId)

        // Ping updates while connected advance eventId and update pingMs
        VpnStateStore.update(VrayVpnService.STATE_CONNECTED, nodeName = "DE-1", pingMs = 200L)
        val connectedId = VpnStateStore.state.value.eventId
        VpnStateStore.updatePing(150L)
        assertEquals(150L, VpnStateStore.state.value.pingMs)
        assertEquals(connectedId + 1L, VpnStateStore.state.value.eventId)

        // Concurrent updates must never drop eventId increments
        val threads = 4
        val perThread = 100
        val startId = VpnStateStore.state.value.eventId
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        repeat(threads) {
            pool.submit {
                repeat(perThread) {
                    VpnStateStore.update(VrayVpnService.STATE_CONNECTING)
                }
                latch.countDown()
            }
        }
        latch.await()
        pool.shutdownNow()
        assertEquals(startId + (threads * perThread), VpnStateStore.state.value.eventId)

        VpnStateStore.update(VrayVpnService.STATE_DISCONNECTED)
    }

    @Test
    fun adsSettingsParsesMultiButtonTextlessSizesAndLegacyFallback() {
        val multiJson = JSONObject(
            """
            {
              "startup_enabled": true,
              "startup_media_type": "image",
              "startup_media_url": "https://cdn.example.com/start.png",
              "startup_duration_seconds": 6,
              "startup_close_after_seconds": 2,
              "startup_show_countdown": false,
              "startup_max_total_shows": 10,
              "startup_window_seconds": 86400,
              "startup_max_shows_per_window": 2,
              "startup_cap_epoch": 3,
              "promo_enabled": true,
              "promo_text": "Ignored when promo_buttons exists",
              "promo_buttons": [
                {
                  "id": "btn-img",
                  "enabled": true,
                  "image_url": "https://cdn.example.com/banner.png",
                  "width_dp": 160,
                  "height_dp": 44,
                  "shape": "circle",
                  "corner_radius_dp": 16
                },
                {
                  "id": "btn-color",
                  "enabled": true,
                  "colored": true,
                  "color": "#FF5722",
                  "click_url": "https://t.me/vrayapp"
                },
                {
                  "id": "btn-off",
                  "enabled": false,
                  "text": "خاموش"
                }
              ]
            }
            """.trimIndent()
        )
        val multi = AdsSettingsStore.parse(multiJson)
        assertTrue(multi.startup.isUsable())
        assertFalse(multi.startup.showCountdown)
        assertEquals(10, multi.startup.frequency.maxTotalShows)
        assertEquals(86400, multi.startup.frequency.windowSeconds)
        assertEquals(2, multi.startup.frequency.maxShowsPerWindow)
        assertEquals(3, multi.startup.frequency.capEpoch)

        assertEquals(3, multi.promoButtons.size)
        val imgOnly = multi.promoButtons[0]
        assertTrue(imgOnly.isUsable())
        assertFalse(imgOnly.hasText())
        assertTrue(imgOnly.hasValidImage())
        assertNull(imgOnly.clickUrl)
        assertEquals(160, imgOnly.widthDp)
        assertEquals(44, imgOnly.heightDp)
        assertEquals("circle", imgOnly.shape)
        assertEquals(16, imgOnly.cornerRadiusDp)

        val colorOnly = multi.promoButtons[1]
        assertTrue(colorOnly.isUsable())
        assertFalse(colorOnly.hasText())
        assertTrue(colorOnly.hasValidColor())
        // Old button payloads without the new fields retain the old rounded look.
        assertEquals("rounded", colorOnly.shape)
        assertEquals(16, colorOnly.cornerRadiusDp)

        assertFalse(multi.promoButtons[2].isUsable())
        assertEquals("btn-img", multi.promoButton.id)

        // Empty promo_buttons array must not resurrect legacy single button
        val cleared = AdsSettingsStore.parse(
            JSONObject("""{"promo_enabled": true, "promo_text": "قدیمی", "promo_buttons": []}""")
        )
        assertTrue(cleared.promoButtons.isEmpty())
        assertFalse(cleared.promoButton.isUsable())

        // Legacy payload without promo_buttons falls back cleanly
        val legacy = AdsSettingsStore.parse(
            JSONObject(
                """
                {
                  "promo_enabled": true,
                  "promo_text": "تلگرام",
                  "promo_click_url": "https://t.me/vrayapp"
                }
                """.trimIndent()
            )
        )
        assertEquals(1, legacy.promoButtons.size)
        assertEquals(AdsSettings.LEGACY_PROMO_ID, legacy.promoButton.id)
        assertTrue(legacy.promoButton.isUsable())
        assertEquals("rounded", legacy.promoButton.shape)
        assertEquals(16, legacy.promoButton.cornerRadiusDp)
    }

    @Test
    fun adsButtonShapeParserFallsBackAndClampsRadius() {
        val parsed = AdsSettingsStore.parse(
            JSONObject("""{"promo_buttons":[
                {"enabled":false,"shape":"square","corner_radius_dp":-4},
                {"enabled":false,"shape":"triangle","corner_radius_dp":999},
                {"enabled":false}
            ]}""")
        )
        assertEquals("square", parsed.promoButtons[0].shape)
        assertEquals(0, parsed.promoButtons[0].cornerRadiusDp)
        assertEquals("rounded", parsed.promoButtons[1].shape)
        assertEquals(150, parsed.promoButtons[1].cornerRadiusDp)
        assertEquals("rounded", parsed.promoButtons[2].shape)
        assertEquals(16, parsed.promoButtons[2].cornerRadiusDp)
    }

    @Test
    fun adsFrequencyEvaluatorEnforcesWindowTotalAndEpochResets() {
        val unlimited = AdsFrequencyCap()
        assertTrue(AdsFrequencyEvaluator.canShow(null, unlimited, nowMs = 1_000L))

        val cap = AdsFrequencyCap(
            maxTotalShows = 3,
            windowSeconds = 86_400,
            maxShowsPerWindow = 2,
            capEpoch = 1
        )
        var rec = AdsFrequencyEvaluator.recordShown(null, cap, nowMs = 10_000L)
        assertTrue(AdsFrequencyEvaluator.canShow(rec, cap, nowMs = 20_000L))
        rec = AdsFrequencyEvaluator.recordShown(rec, cap, nowMs = 20_000L)
        // Reached 2 shows in rolling 24h window -> blocked
        assertFalse(AdsFrequencyEvaluator.canShow(rec, cap, nowMs = 30_000L))

        // After 24h from first show, window drops below 2 and allows 3rd (total=2 < 3)
        val afterDay = 10_000L + 86_400_000L
        assertTrue(AdsFrequencyEvaluator.canShow(rec, cap, nowMs = afterDay))
        rec = AdsFrequencyEvaluator.recordShown(rec, cap, nowMs = afterDay)

        // Reached maxTotalShows = 3 -> blocked permanently even after another day
        assertFalse(AdsFrequencyEvaluator.canShow(rec, cap, nowMs = afterDay + 172_800_000L))

        // JSON persistence round-trip preserves epoch, total, and timestamps
        val decoded = AdsFrequencyEvaluator.decode(AdsFrequencyEvaluator.encode(rec))!!
        assertEquals(rec, decoded)

        // Epoch bump resets quota cleanly
        val bumpedCap = cap.copy(capEpoch = 2)
        assertTrue(AdsFrequencyEvaluator.canShow(decoded, bumpedCap, nowMs = afterDay + 172_800_000L))
    }
}
