package com.vray.vpn

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.*
import com.vray.vpn.service.VpnStopReport

/**
 * Advanced settings — the core toggles, plus the operator (ISP)
 * section that moved here from the main screen in 1.5.1 and was
 * ENABLED in 1.5.2: the persisted choice is sent to the backend as
 * ?isp= by the orchestrator, which falls back to the full config
 * list when no config is tagged for that operator. Connection modes,
 * the region list and the manual server list live on the main screen.
 */
class AdvancedActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("ui_prefs", Context.MODE_PRIVATE) }

    private var reportJob: Job? = null

    override fun onResume() {
        super.onResume()
        reportJob?.cancel()
        reportJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            val report = withContext(Dispatchers.IO) { VpnStopReport.describe(applicationContext) }
            findViewById<TextView>(R.id.lastVpnStop).apply {
                text = report
                visibility = if (report == null) android.view.View.GONE else android.view.View.VISIBLE
            }
        }
    }

    override fun onPause() {
        reportJob?.cancel()
        super.onPause()
    }

    override fun attachBaseContext(newBase: Context) {
        // Explicit day/night configuration overlay independent of system dark mode:
        // force NIGHT_YES when ui_night is true and NIGHT_NO when ui_night is false.
        val night = newBase.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
            .getBoolean("ui_night", false)
        val nightMode = if (night) {
            Configuration.UI_MODE_NIGHT_YES
        } else {
            Configuration.UI_MODE_NIGHT_NO
        }
        val config = Configuration(newBase.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_advanced)
        window.setBackgroundDrawableResource(R.drawable.bg_root)

        val isNight = prefs.getBoolean("ui_night", false)
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).apply {
            // AdvancedActivity has a solid white background in Day mode and deep plum in Night mode:
            // dark system bar icons in Day, light icons in Night.
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        // Edge-to-edge (forced for targetSdk 35+): pad the content
        // with the system-bar and cutout insets in both portrait and landscape.
        val content = findViewById<android.view.View>(R.id.advancedContent)
        val baseLeft = content.paddingLeft
        val baseTop = content.paddingTop
        val baseRight = content.paddingRight
        val baseBottom = content.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            content.setPadding(
                baseLeft + bars.left, baseTop + bars.top,
                baseRight + bars.right, baseBottom + bars.bottom
            )
            insets
        }

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }

        buildIspChips()
        bindToggle(R.id.swBypassIran, "bypass_iran", true)
        bindToggle(R.id.swFragment, "auto_fragment", false)
        bindToggle(R.id.swLightConnection, NativePolicy.PREF, NativePolicy.defaultFor(this))
        bindToggle(R.id.swWatchdog, "watchdog", true)
        buildSplitSection()
    }

    // ------------------------------------------------------------ split
    /**
     * Split tunneling: mode (off / only-selected / bypass-selected)
     * picked with chips; the app list below toggles membership in the
     * persisted selection set. The service reads both preferences
     * when it builds the TUN interface (per connection, like
     * v2rayNG). The app's own package is never listed: its traffic
     * must stay out of the tunnel to avoid a loop (the Builder
     * always disallows it).
     */
    private fun buildSplitSection() {
        val modeRow = findViewById<LinearLayout>(R.id.splitModeRow)
        val countView = findViewById<TextView>(R.id.tvSplitCount)
        val listView = findViewById<LinearLayout>(R.id.splitAppList)
        val modes = listOf(
            SPLIT_OFF to "خاموش — همه از VPN",
            SPLIT_ONLY to "فقط انتخابی‌ها از VPN",
            SPLIT_BYPASS to "انتخابی‌ها بدون VPN"
        )
        fun currentMode() = prefs.getString(SPLIT_MODE_KEY, SPLIT_OFF) ?: SPLIT_OFF
        fun selectedSet(): MutableSet<String> =
            (prefs.getStringSet(SPLIT_APPS_KEY, emptySet()) ?: emptySet()).toMutableSet()
        fun refreshCount() {
            val n = selectedSet().size
            countView.text = when (currentMode()) {
                SPLIT_OFF -> "حالت خاموش است — فهرست انتخابی اثری ندارد"
                else -> "$n برنامه انتخاب شده"
            }
            listView.alpha = if (currentMode() == SPLIT_OFF) 0.45f else 1f
        }
        val chipFont = androidx.core.content.res.ResourcesCompat.getFont(
            this@AdvancedActivity, R.font.vazirmatn
        )
        modes.forEachIndexed { index, (value, label) ->
            val chip = TextView(this).apply {
                text = label
                typeface = chipFont
                textSize = 11.5f
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setBackgroundResource(R.drawable.bg_chip)
                // 1.9.62: bg_chip elevation from drawable comment (8dp, both themes).
                elevation = dp(8).toFloat()
                isSelected = value == currentMode()
                setTextColor(if (isSelected) Color.WHITE else getColor(R.color.ink))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (index > 0) marginStart = dp(8) }
                setOnClickListener {
                    for (i in 0 until modeRow.childCount) {
                        val c = modeRow.getChildAt(i) as TextView
                        c.isSelected = c === this
                        c.setTextColor(if (c.isSelected) Color.WHITE else getColor(R.color.ink))
                    }
                    prefs.edit().putString(SPLIT_MODE_KEY, value).apply()
                    refreshCount()
                }
            }
            modeRow.addView(chip)
        }
        // The app list is built ONLY when the owner taps the button
        // below (his request, 2026-11-09): opening Advanced must not
        // scan the phone. The scan then lists EVERY installed app —
        // the old launch-intent filter hid apps without a launcher
        // entry — in alphabetical order by label. QUERY_ALL_PACKAGES
        // (manifest) keeps Android 11+ visibility rules from
        // filtering the enumeration down to a subset.
        val showBtn = findViewById<Button>(R.id.btnSplitShowApps)
        fun loadAppList() {
            showBtn.isEnabled = false
            showBtn.text = "در حال بررسی برنامه‌ها…"
            kotlin.concurrent.thread {
                val pm = packageManager
                val apps = runCatching {
                    pm.getInstalledApplications(0)
                        .filter { it.packageName != packageName }
                        .map { it.packageName to (pm.getApplicationLabel(it).toString()) }
                        .sortedWith(compareBy({ it.second.lowercase() }, { it.first }))
                }.getOrDefault(emptyList())
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    listView.removeAllViews()
                    val selected = selectedSet()
                    // Hoisted out of the per-row loop: getFont/getColor
                    // per row (300+ apps) janked the UI thread.
                    val rowFont = androidx.core.content.res.ResourcesCompat.getFont(
                        this@AdvancedActivity, R.font.vazirmatn
                    )
                    val inkColor = getColor(R.color.ink)
                    apps.forEach { (pkg, label) ->
                        val rowLayout = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            setBackgroundResource(R.drawable.bg_setting_row)
                            setPadding(dp(12), dp(8), dp(12), dp(8))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(6) }
                        }
                        val check = android.widget.CheckBox(this).apply {
                            isChecked = pkg in selected
                            setOnCheckedChangeListener { _, checked ->
                                val set = selectedSet()
                                if (checked) set.add(pkg) else set.remove(pkg)
                                prefs.edit().putStringSet(SPLIT_APPS_KEY, set).apply()
                                refreshCount()
                            }
                        }
                        val name = TextView(this).apply {
                            text = label
                            typeface = rowFont
                            textSize = 13f
                            setTextColor(inkColor)
                            layoutParams = LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                            )
                        }
                        rowLayout.addView(check)
                        rowLayout.addView(name)
                        rowLayout.setOnClickListener { check.isChecked = !check.isChecked }
                        listView.addView(rowLayout)
                    }
                    showBtn.text = "به‌روزرسانی فهرست برنامه‌ها"
                    showBtn.isEnabled = true
                    refreshCount()
                }
            }
        }
        showBtn.setOnClickListener { loadAppList() }
        refreshCount()
    }

    companion object {
        const val SPLIT_MODE_KEY = "split_mode"
        const val SPLIT_APPS_KEY = "split_apps"
        const val SPLIT_OFF = "off"
        const val SPLIT_ONLY = "only"
        const val SPLIT_BYPASS = "bypass"
    }

    /** Operator chips — selectable; the choice is persisted as the
     *  "isp" preference and consumed by the orchestrator on sync.
     *  Default ("") means all operators (no filter) so simply opening
     *  Advanced never hijacks an Irancell/Wi-Fi user onto MCI. */
    private fun buildIspChips() {
        val row = findViewById<LinearLayout>(R.id.ispRow)
        var selectedIsp = prefs.getString("isp", null)?.takeIf { it.isNotBlank() } ?: ""
        val chipFont = androidx.core.content.res.ResourcesCompat.getFont(
            this@AdvancedActivity, R.font.vazirmatn
        )
        listOf(
            "" to "همه اپراتورها",
            "mci" to "همراه اول",
            "mtn" to "ایرانسل",
            "tci" to "مخابرات / شاتل"
        ).forEachIndexed { index, (value, label) ->
            val chip = TextView(this).apply {
                text = label
                typeface = chipFont
                textSize = 12.5f
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setBackgroundResource(R.drawable.bg_chip)
                elevation = dp(8).toFloat()
                isSelected = value == selectedIsp
                setTextColor(if (isSelected) Color.WHITE else getColor(R.color.ink))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (index > 0) marginStart = dp(8) }
                setOnClickListener {
                    for (i in 0 until row.childCount) {
                        val c = row.getChildAt(i) as TextView
                        c.isSelected = c === this
                        c.setTextColor(if (c.isSelected) Color.WHITE else getColor(R.color.ink))
                    }
                    selectedIsp = value
                    if (value.isEmpty()) {
                        prefs.edit().remove("isp").apply()
                    } else {
                        prefs.edit().putString("isp", value).apply()
                    }
                }
            }
            row.addView(chip)
        }
    }

    private fun bindToggle(id: Int, key: String, default: Boolean) {
        val sw = findViewById<Switch>(id)
        sw.isChecked = prefs.getBoolean(key, default)
        sw.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(key, checked).apply()
        }
    }
}
