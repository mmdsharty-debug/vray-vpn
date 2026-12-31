package com.vray.vpn

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.VpnService
import android.os.Looper
import android.view.View
import android.widget.*
import com.vray.vpn.network.SyncSource
import com.vray.vpn.network.VpnNode
import com.vray.vpn.network.VrayVpnOrchestrator
import com.vray.vpn.service.ConnectionTarget
import com.vray.vpn.widget.VpnWidgetProvider
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import java.io.File
import java.util.concurrent.TimeUnit

@Implements(VpnService::class)
class GrantedVpn {
    companion object {
        @Implementation @JvmStatic fun prepare(@Suppress("UNUSED_PARAMETER") context: Context): Intent? = null
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "fa-rIR-w360dp-h740dp-xhdpi", shadows = [GrantedVpn::class])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerUiTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
    private val pool = ServerLibrary.FAVORITES
    private val nodes = listOf("DE","NL","GB","US","FR","CH","IT","JP","CA","AU","TR","PL","ES","KR","IN","SG").mapIndexed { i, cc ->
        VpnNode(('a' + i).toString(), when (i) {
            0 -> "برلین ۱"
            1 -> "آمستردام ۲"
            2 -> "لندن ۳"
            else -> CountryUi.nameFa(cc) + " " + (i + 1)
        }, cc, "vless", "{}", measuredDelayMs = 53L + 9 * i,
            modes = if (i % 2 == 1) listOf("music", "gaming") else listOf("ai"),
            chainHopEligible = i != 2)
    }

    private fun idle() = repeat(55) { shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS) }
    private fun open(sample: List<VpnNode> = nodes, night: Boolean = false): MainActivity {
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        VrayVpnOrchestrator::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        prefs.edit().clear().putString("conn_mode", "manual").putBoolean("notif_perm_asked", true)
            .putString("manual_node_id", "a").putBoolean("ui_night", night).apply()
        ServerCategories.panelModes = emptyList()
        val fixture = javaClass.getResourceAsStream("/test_modes.json")!!.bufferedReader().use { it.readText() }
        app.getSharedPreferences("xray_encrypted_cache", Context.MODE_PRIVATE).edit()
            .putString("panel_modes_json",fixture)
            .putString(ManualGroup.PREF, """[{"id":"music","title":"ویژه","config_ids":["b","d","f","h","j","l","n","p"]}]""").apply()
        val orchestrator = VrayVpnOrchestrator.getInstance(app)
        orchestrator.storeLoadedConfigSession(sample, sample, null, SyncSource.FRESH, "true:false")
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        return activity
    }
    private fun MainActivity.card(tag: String) = requireNotNull(findViewById<View>(R.id.modeList).findViewWithTag<View>(tag)) { tag }
    private fun MainActivity.tab(i: Int) {
        findViewById<LinearLayout>(R.id.modeRow).getChildAt(i).performClick()
        idle()
    }
    private fun MainActivity.capture(name: String) {
        val dir = System.getProperty("vray.captures") ?: return
        val root = window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        File(dir,"$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
        bitmap.recycle()
    }
    @Test fun emptyOrOldPanelCannotRestorePredefinedManualChips() {
        val ctx = open()
        val orch = VrayVpnOrchestrator.getInstance(app)
        val settings = orch.javaClass.getDeclaredMethod("applyPayloadSettings", org.json.JSONObject::class.java)
            .apply { isAccessible = true }
        val chips = ctx.findViewById<LinearLayout>(R.id.manualCategories)
        assertEquals(2, chips.childCount)
        chips.findViewWithTag<View>("music").performClick()
        idle()
        settings.invoke(orch, org.json.JSONObject("""{"manual_categories":[]}"""))
        ctx.findViewById<EditText>(R.id.serverSearch).setText("آمستردام")
        idle()
        assertEquals(0, chips.childCount)
        assertNotNull(ctx.card("node:b"))
        settings.invoke(orch, org.json.JSONObject("""{"manual_categories":[{"id":"special","title":"منتخب","config_ids":["a"]}]}"""))
        ctx.findViewById<EditText>(R.id.serverSearch).text.clear()
        idle()
        chips.findViewWithTag<View>("special").performClick()
        idle()
        assertNotNull(ctx.card("node:a"))
        assertNull(ctx.findViewById<LinearLayout>(R.id.modeList).findViewWithTag<View>("node:b"))
        settings.invoke(orch, org.json.JSONObject("""{"modes":[{"slug":"music","title":"Music"}]}"""))
        ctx.findViewById<EditText>(R.id.serverSearch).setText("برلین")
        idle()
        assertEquals(0, chips.childCount)
    }

    @Test fun orderSelectorAndSolidFlags() = with(open()) {
        val list = findViewById<LinearLayout>(R.id.modeList)
        val scroll = findViewById<ScrollView>(R.id.homeScroll)
        val group = findViewById<LinearLayout>(R.id.manualCategories)
        assertEquals(2, group.childCount)
        assertEquals("ویژه", group.findViewWithTag<TextView>("music").text.toString())
        val badge = card("node:d").findViewById<ImageView>(R.id.ivFlag)
        assertTrue(badge.drawable is com.vray.vpn.ui.CountryBadge)
        assertEquals(badge.width, (badge.parent as View).width)
        assertEquals(badge.height, (badge.parent as View).height)
        val button = findViewById<TextView>(R.id.manualSort)
        button.performClick()
        idle()
        val popup = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        val picker = popup.listView
        val which = ManualOrder.HIGH.ordinal
        picker.performItemClick(picker.getChildAt(which), which, picker.adapter.getItemId(which))
        idle()
        assertEquals("HIGH",prefs.getString(ManualOrder.PREF,null))
        assertTrue(card("node:p").top < card("node:a").top)
        assertEquals(ConnectionTarget.Manual("a"),ConnectionTarget.fromPrefs(app))
        scroll.scrollTo(0, (list.top - 140 * resources.displayMetrics.density).toInt())
        idle()
        capture("manual-order")
        group.findViewWithTag<View>("music").performClick()
        idle()
        assertNull(list.findViewWithTag<View>("node:a"))
        assertTrue(card("node:p").top < card("node:b").top)
        capture("manual-group")
    }

    @Test fun manualToolsAndFavorites() = with(open()) {
        val list = findViewById<LinearLayout>(R.id.modeList)
        val scroll = findViewById<ScrollView>(R.id.homeScroll)
        val top = findViewById<View>(R.id.backToList)
        fun checkScroll() {
            scroll.scrollTo(0, 100000)
            idle()
            val bottom = scroll.scrollY
            if (prefs.getString("conn_mode", null) == "manual") capture("back-to-top")
            assertEquals("bottom $bottom", View.VISIBLE, top.visibility)
            top.performClick()
            idle()
            assertTrue(scroll.scrollY < bottom)
            assertEquals(View.GONE, top.visibility)
        }
        checkScroll()
        capture("manual")
        card("node:b").findViewById<View>(R.id.favoriteServer).performClick()
        card("node:b").findViewById<View>(R.id.pinServer).performClick()
        idle()
        assertTrue(card("node:b").findViewById<View>(R.id.favoriteServer).isSelected)
        assertTrue(card("node:b").top < card("node:a").top)
        assertEquals(ConnectionTarget.Manual("a"), ConnectionTarget.fromPrefs(app))
        val row = findViewById<LinearLayout>(R.id.manualCategories)
        row.findViewWithTag<View>("music").performClick()
        idle()
        assertNull(list.findViewWithTag<View>("node:a"))
        assertNotNull(card("node:d"))
        findViewById<EditText>(R.id.serverSearch).setText("آمستردام 2")
        idle()
        assertNotNull(card("node:b"))
        assertNull(list.findViewWithTag<View>("node:d"))
        capture("filter")
        findViewById<View>(R.id.clearSearch).performClick()
        idle()
        assertNotNull(card("node:d"))
        row.findViewWithTag<View>("").performClick()
        idle()
        assertNotNull(card("node:a"))
        tab(1)
        checkScroll()
        val music = card("region:cat_music")
        assertEquals(View.VISIBLE, music.findViewById<View>(R.id.ivFlag).visibility)
        assertEquals("صدا و تصویر", music.findViewById<TextView>(R.id.tvModeSubtitle).text)
        card("region:$pool").findViewById<View>(R.id.btnDropdown).performClick()
        idle()
        capture("favorites")
        assertNull(list.findViewWithTag<View>("drop_node:$pool:a"))
        val only = card("drop_node:$pool:b")
        assertEquals(listOf("b"), VrayVpnOrchestrator.getInstance(app).filterNodesForTarget(nodes, pool).map { it.id })
        only.performClick()
        idle()
        assertEquals(ConnectionTarget.Pool(pool,"b"), ConnectionTarget.fromPrefs(app))
        tab(2)
        card("node:b").findViewById<View>(R.id.favoriteServer).performClick()
        assertTrue(ServerLibrary(prefs).favorites.isEmpty())
        assertNull(prefs.getString("pref_region_node_$pool", null))
        assertTrue(VrayVpnOrchestrator.getInstance(app).filterNodesForTarget(nodes, pool).isEmpty())
        card("node:b").findViewById<View>(R.id.pinServer).performClick()
        idle()
        assertTrue(card("node:b").top > card("node:a").top)
    }

    @Test fun widgetAndClick() {
        prefs.edit().putString("conn_mode","manual").putString("manual_node_id","b").apply()
        app.resources.getXml(R.xml.vpn_widget_info).use { xml ->
            while (xml.next() != org.xmlpull.v1.XmlPullParser.START_TAG) Unit
            val ns = "http://schemas.android.com/apk/res/android"
            for (dim in listOf("Width","Height")) {
                assertEquals(1, xml.getAttributeIntValue(ns,"targetCell$dim",0))
                assertEquals("40.0dip",xml.getAttributeValue(ns,"min$dim"))
            }
        }
        val tile = RemoteViews(app.packageName,R.layout.widget_switch).apply(app,FrameLayout(app))
        val icon = tile.findViewById<View>(R.id.layout_background)
        assertEquals((app.resources.displayMetrics.density * 40).toInt(), icon.layoutParams.width)
        assertEquals(icon.layoutParams.width, icon.layoutParams.height)
        VpnWidgetProvider().onReceive(app, Intent(VpnWidgetProvider.ACTION_CLICK))
        val intent = shadowOf(app).nextStartedService
        assertEquals("manual", intent.getStringExtra("target_kind"))
        assertEquals("b", intent.getStringExtra("node_id"))
    }

    @Test fun quickHopIntent() = with(open()) {
        card("node:c").findViewById<View>(R.id.quickHopServer).performClick()
        assertEquals(ConnectionTarget.Manual("a"), ConnectionTarget.fromPrefs(app))
        card("node:b").findViewById<View>(R.id.quickHopServer).performClick()
        idle()
        assertEquals(ConnectionTarget.QuickHop("b"), ConnectionTarget.fromPrefs(app))
        val intent = shadowOf(app).nextStartedService
        assertEquals("quick_hop", intent.getStringExtra("target_kind"))
        assertEquals("__hops__", intent.getStringExtra("country"))
        assertEquals("b", intent.getStringExtra("node_id"))
    }

    @Test fun noQuickHopWithoutDifferentEntry() = with(open(nodes.take(1))) {
        card("node:a").findViewById<View>(R.id.quickHopServer).performClick()
        idle()
        assertEquals(ConnectionTarget.Manual("a"), ConnectionTarget.fromPrefs(app))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    @Config(qualifiers = "fa-rIR-w320dp-h640dp-xhdpi")
    fun narrowNightModeAndNoResults() = with(open(night = true)) {
        val scroll = findViewById<ScrollView>(R.id.homeScroll)
        scroll.scrollTo(0, 100000)
        idle()
        findViewById<View>(R.id.backToList).performClick()
        idle()
        val card = card("node:a")
        card.findViewById<View>(R.id.favoriteServer).performClick()
        card.findViewById<View>(R.id.pinServer).performClick()
        idle()
        val actions = card("node:a").findViewById<LinearLayout>(R.id.serverActions)
        assertEquals(3,actions.childCount)
        for (i in 0 until actions.childCount) {
            val label = actions.getChildAt(i) as TextView
            assertTrue(label.measuredHeight >= 48 * resources.displayMetrics.density)
            assertTrue(label.width > 0 && label.right <= actions.width)
            assertTrue((0 until label.lineCount).all { label.layout.getEllipsisCount(it) == 0 })
        }
        capture("night")
        val query = findViewById<EditText>(R.id.serverSearch)
        query.setText("Unknown name")
        idle()
        query.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
        idle()
        assertNull(findViewById<LinearLayout>(R.id.modeList).findViewWithTag<View>("node:a"))
        assertEquals(View.GONE, findViewById<View>(R.id.backToList).visibility)
        findViewById<View>(R.id.clearSearch).performClick()
        idle()
        assertTrue(card("node:a").findViewById<View>(R.id.pinServer).isSelected)
    }

    @Test fun multipleStarsAutomaticAndEmpty() = with(open()) {
        for (id in listOf("b","d")) card("node:$id").findViewById<View>(R.id.favoriteServer).performClick()
        tab(1)
        fun expand() {
            card("region:$pool").findViewById<View>(R.id.btnDropdown).performClick()
            idle()
        }
        expand()
        assertNotNull(card("drop_node:$pool:b"))
        card("drop_node:$pool:d").performClick()
        idle()
        assertEquals(ConnectionTarget.Pool(pool,"d"), ConnectionTarget.fromPrefs(app))
        expand()
        card("drop_auto:$pool").performClick()
        idle()
        assertEquals(ConnectionTarget.Pool(pool), ConnectionTarget.fromPrefs(app))
        tab(2)
        for (id in listOf("b","d")) card("node:$id").findViewById<View>(R.id.favoriteServer).performClick()
        tab(1)
        expand()
        val drop = card("pool_drop:$pool") as LinearLayout
        assertEquals(1, drop.childCount)
        assertTrue((drop.getChildAt(0) as TextView).text.contains("ستاره"))
        assertEquals(ConnectionTarget.Pool(pool), ConnectionTarget.fromPrefs(app))
    }

    @Test fun artworkMaskAndFallback() = with(open()) {
        tab(1)
        val mode = requireNotNull(ServerCategories.findById("cat_music"))
        assertEquals("circle", mode.iconShape)
        assertEquals("#218785", mode.accent)
        assertEquals(0, mode.sortOrder)
        val icon = card("region:cat_music").findViewById<ImageView>(R.id.ivFlag)
        val bitmap = Bitmap.createBitmap(icon.width,icon.height,Bitmap.Config.ARGB_8888)
        icon.draw(Canvas(bitmap))
        assertEquals(0, android.graphics.Color.alpha(bitmap.getPixel(0,0)))
        assertEquals(255, android.graphics.Color.alpha(bitmap.getPixel(icon.width/2,icon.height/2)))
        val fallback = layoutInflater.inflate(R.layout.item_server, null)
        ModeArt.bind(fallback, mode.copy(imageData = "data:image/png;base64,QQ=="))
        assertEquals(View.GONE, fallback.findViewById<View>(R.id.ivFlag).visibility)
        assertEquals(View.VISIBLE, fallback.findViewById<View>(R.id.tvFlag).visibility)
        val legacy = ModeArt.parse(JSONArray("""[{"slug":"demo","title":"نمونه"}]""")).single()
        assertEquals("",legacy.imageData)
        assertNull(legacy.sortOrder)
    }

    @Test fun widgetShowsOffAndOnInOneCell() {
        val host = shadowOf(AppWidgetManager.getInstance(app))
        val id = host.createWidget(VpnWidgetProvider::class.java, R.layout.widget_switch)
        fun draw(state: String): Bitmap {
            VpnWidgetProvider.updateAll(app, state)
            val root = host.getViewFor(id)
            val size = (app.resources.displayMetrics.density * 48).toInt()
            val constraint = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            root.measure(constraint, constraint)
            root.layout(0,0,size,size)
            assertTrue(root.findViewById<View>(R.id.layout_switch).hasOnClickListeners())
            val icon = root.findViewById<View>(R.id.layout_background)
            assertEquals(size, icon.left + icon.right)
            assertEquals(size, icon.top + icon.bottom)
            return Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888).also { root.draw(Canvas(it)) }
        }
        val off = draw("DISCONNECTED")
        val on = draw("CONNECTED")
        assertFalse(off.sameAs(on))
        System.getProperty("vray.captures")?.let { dir ->
            for ((file, bmp) in listOf("widget-off" to off, "widget-on" to on)) {
                File(dir,"$file.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG,100,it) }
            }
        }
    }
}
