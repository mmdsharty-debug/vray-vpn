package com.vray.vpn

import android.app.Activity
import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.view.View
import android.widget.ImageView
import android.widget.FrameLayout
import com.vray.vpn.service.VpnStateStore
import com.vray.vpn.service.VpnStopReport
import com.vray.vpn.service.VrayVpnService as Service
import com.vray.vpn.ui.DayNightToggleView
import com.vray.vpn.ui.ThemeCrossfade
import com.vray.vpn.widget.VpnControls
import com.vray.vpn.widget.VpnTileService
import com.vray.vpn.widget.VpnWidgetProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import java.util.concurrent.TimeUnit

@Implements(android.app.Service::class)
class DeniedForeground : org.robolectric.shadows.ShadowService() {
    @Implementation
    override fun startForeground(id: Int, notification: android.app.Notification) {
        throw SecurityException("denied")
    }

    @Implementation(minSdk = 29)
    override fun startForeground(id: Int, notification: android.app.Notification, type: Int) {
        throw SecurityException("denied")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 33, 34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ControlAuditTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
    private fun advance(ms: Long = 600) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun field(name: String, value: Any?) {
        Service::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null,value)
    }
    @Before fun before() {
        VpnControls::class.java.getDeclaredField("lastTap").apply { isAccessible = true }.set(null,null)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        prefs.edit().clear().apply()
        advance()
    }
    @After fun reset() {
        VpnControls::class.java.getDeclaredField("lastTap").apply { isAccessible = true }.set(null,null)
        field("isServiceAlive", false)
        VpnStateStore.update(Service.STATE_DISCONNECTED)
        ThemeCrossfade.clear()
        advance()
    }

    private fun awaitCommands(service: Service) {
        val handler = Service::class.java.getDeclaredField("commandHandler")
            .apply { isAccessible = true }.get(service) as android.os.Handler
        val settled = java.util.concurrent.CountDownLatch(1)
        handler.post { settled.countDown() }
        assertTrue(settled.await(5, TimeUnit.SECONDS))
    }

    @Test fun foregroundAndRevokeDoNotReopenVpn() {
        val ctrl = Robolectric.buildService(Service::class.java).create()
        try {
            val service = ctrl.get()
            val promote = Service::class.java.getDeclaredMethod("startForegroundNotification")
                .apply { isAccessible = true }
            assertEquals(true, promote.invoke(service))
            val first = shadowOf(service).lastForegroundNotification
            assertNotNull(first)
            assertEquals(true, promote.invoke(service))
            assertSame(first, shadowOf(service).lastForegroundNotification)
            service.onRevoke()
            awaitCommands(service)
            assertEquals(Service.STATE_DISCONNECTED, VpnStateStore.state.value.state)
            assertTrue(VpnStopReport.describe(app)!!.contains("لغو"))
            assertTrue(shadowOf(service).isForegroundStopped)
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    @Config(shadows = [DeniedForeground::class])
    fun rejectedForegroundCannotStartTunnel() {
        val ctrl = Robolectric.buildService(Service::class.java).create()
        try {
            val service = ctrl.get()
            service.onStartCommand(Intent(Service.ACTION_SMART_CONNECT), 0, 1)
            awaitCommands(service)
            assertEquals(Service.STATE_ERROR, VpnStateStore.state.value.state)
            assertTrue(VpnStopReport.describe(app)!!.contains("پیش‌زمینه"))
            for (key in listOf("workflowJob", "tunInterface", "notificationBuilder")) {
                assertNull(Service::class.java.getDeclaredField(key).apply { isAccessible = true }.get(service))
            }
        } finally {
            ctrl.destroy()
        }
    }

    @Config(shadows = [GrantedVpn::class])
    @Test fun duplicateWidgetAndTileCommandsAreCoalesced() {
        val click = Intent(VpnWidgetProvider.ACTION_CLICK)
        VpnWidgetProvider().onReceive(app, click)
        VpnControls.tap(app) { fail("unexpected fallback") }
        assertEquals(Service.ACTION_SMART_CONNECT, shadowOf(app).nextStartedService.action)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun noManualSelectionDoesNotStartSmart() {
        prefs.edit().putString("conn_mode","manual").apply()
        VpnWidgetProvider().onReceive(app,Intent(VpnWidgetProvider.ACTION_CLICK))
        assertEquals(MainActivity::class.java.name,shadowOf(app).nextStartedActivity.component!!.className)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun invisibleVpnOwnerCannotFlipARealSessionOff() {
        field("isServiceAlive", true)
        for (state in listOf(Service.STATE_CONNECTING,Service.STATE_VERIFYING,Service.STATE_CONNECTED)) {
            VpnStateStore.update(state, "demo")
            prefs.edit().putLong("vpn_state_at_ms",1L).apply()
            assertEquals(state,Service.controlState())
            VpnControls.tap(app) { fail("expected stop") }
            assertEquals(Service.ACTION_DISCONNECT,shadowOf(app).nextStartedService.action)
            advance()
        }
        field("isServiceAlive",false)
        assertEquals(Service.STATE_DISCONNECTED,Service.controlState())
    }

    @Test fun rejectedStopDoesNotReportAFalseDisconnect() {
        field("isServiceAlive",true)
        VpnStateStore.update(Service.STATE_CONNECTED)
        var fallback = false
        val rejected = object : android.content.ContextWrapper(app) {
            override fun startService(service: Intent): android.content.ComponentName? =
                throw IllegalStateException()
        }
        VpnControls.tap(rejected) { fallback = true }
        assertTrue(fallback)
        assertEquals(Service.STATE_CONNECTED, Service.controlState())
    }

    @Test fun tileTracksConnectionOnlyWhileListening() {
        val ctrl = Robolectric.buildService(VpnTileService::class.java).create()
        val service = ctrl.get()
        field("isServiceAlive",true)
        VpnStateStore.update(Service.STATE_CONNECTING)
        service.onStartListening()
        advance()
        assertEquals(Tile.STATE_ACTIVE,service.qsTile.state)
        VpnStateStore.update(Service.STATE_CONNECTED,"example")
        advance()
        assertEquals("example",service.qsTile.label.toString())
        service.onClick()
        assertEquals(Service.ACTION_DISCONNECT, shadowOf(app).nextStartedService.action)
        service.onStopListening()
        VpnStateStore.update(Service.STATE_DISCONNECTED)
        advance()
        assertEquals(Tile.STATE_ACTIVE,service.qsTile.state)
        service.onStartListening()
        advance()
        assertEquals(Tile.STATE_INACTIVE,service.qsTile.state)
        // Robolectric 4.14 ShadowTileService does not extend ShadowService.
        // End the SystemUI listening cycle explicitly.
        service.onStopListening()
    }

    @Test fun allWidgetsRenderFinalStateAfterBurst() {
        val host = shadowOf(AppWidgetManager.getInstance(app))
        val ids = host.createWidgets(VpnWidgetProvider::class.java, R.layout.widget_switch, 2)
        field("isServiceAlive",true)
        for (state in listOf(Service.STATE_CONNECTED,Service.STATE_DISCONNECTED,Service.STATE_VERIFYING)) {
            VpnStateStore.update(state)
            VpnWidgetProvider.scheduleUpdate(app)
        }
        advance()
        assertEquals(2,ids.size)
        for (id in ids) assertTrue(host.getViewFor(id).contentDescription.contains("لغو"))
    }

    @Test fun staleConnectionIsRecordedOnceWithoutNodeOrCredentials() {
        prefs.edit().putString("vpn_node","private-demo").putString("vpn_state",Service.STATE_CONNECTED).apply()
        assertTrue(VpnStopReport.checkInterrupted(app))
        assertFalse(VpnStopReport.checkInterrupted(app))
        assertFalse(prefs.contains("vpn_node"))
        assertTrue(VpnStopReport.describe(app)!!.contains("اجرای قبلی"))
        VpnStopReport.record(app,VpnStopReport.Reason.WATCHDOG)
        assertTrue(VpnStopReport.describe(app)!!.contains("پایشگر"))
        assertFalse(prefs.all.toString().contains("private-demo"))
    }

    @Test fun dayNightTapAccessibilityAndCancellation() {
        val ctrl = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = ctrl.get()
        val toggle = DayNightToggleView(activity)
        activity.setContentView(toggle,FrameLayout.LayoutParams(220,100))
        var count = 0
        toggle.onNightChanged = { count++ }
        advance()
        toggle.performClick()
        advance(60)
        toggle.performClick()
        advance(60)
        toggle.performClick()
        advance(2000)
        val info = toggle.createAccessibilityNodeInfo()
        assertTrue(info.isCheckable && info.isChecked && toggle.isNight)
        assertEquals(3,count)
        toggle.isEnabled = false
        assertFalse(toggle.performClick())
        assertEquals(3,count)
        val image = Bitmap.createBitmap(220,100,Bitmap.Config.ARGB_8888)
        toggle.draw(Canvas(image))
        toggle.setNight(false,true)
        activity.setContentView(View(activity))
        advance()
        for (key in listOf("ticking","transition")) {
            val value = toggle.javaClass.getDeclaredField(key).apply { isAccessible = true }.get(toggle)
            if (key == "ticking") assertEquals(false,value) else assertNull(value)
        }
        ctrl.pause().stop().destroy()
    }

    @Test fun reducedMotionNeverStartsTransition() {
        val ctrl = Robolectric.buildActivity(Activity::class.java).setup()
        val toggle = DayNightToggleView(ctrl.get())
        ctrl.get().setContentView(toggle)
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        toggle.performClick()
        assertTrue(toggle.isNight)
        assertNull(toggle.javaClass.getDeclaredField("transition").apply { isAccessible = true }.get(toggle))
        ctrl.pause().stop().destroy()
    }

    @Config(qualifiers = "w412dp-h915dp-xxhdpi")
    @Test fun unclaimedThemeSnapshotHasBoundedMemoryAndExpires() {
        val ctrl = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = ctrl.get()
        activity.setContentView(ImageView(activity))
        advance()
        ThemeCrossfade.capture(activity)
        val field = ThemeCrossfade.javaClass.getDeclaredField("snapshot").apply { isAccessible = true }
        val bitmap = field.get(ThemeCrossfade) as Bitmap
        assertTrue(bitmap.byteCount <= 3 * 1024 * 1024)
        advance(2600)
        assertNull(field.get(ThemeCrossfade))
        ctrl.pause().stop().destroy()
    }
}
