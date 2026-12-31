package com.vray.vpn

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import com.vray.vpn.network.AdsFrequencyStore
import com.vray.vpn.network.AdsImageCache
import com.vray.vpn.network.AdsSettings
import com.vray.vpn.network.AdsSettingsStore
import com.vray.vpn.ui.PromoFlowLayout
import com.vray.vpn.network.LocalChainSpec
import com.vray.vpn.network.LocalChainStore
import com.vray.vpn.network.mergeLocalChains
import com.vray.vpn.network.PingPolicy
import com.vray.vpn.network.SyncSource
import com.vray.vpn.network.VpnNode
import com.vray.vpn.network.VrayVpnOrchestrator
import com.vray.vpn.service.ConnectionTarget
import com.vray.vpn.service.VpnStateStore
import com.vray.vpn.service.VrayVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Main screen — v3 split theme (saturated-orange hero over a white
 * body) with the connection-mode UX:
 *
 *  - The operator (ISP) section lives in [AdvancedActivity]; since
 *    1.5.2 the choice is live and filters the config pool via the
 *    backend's ?isp= parameter (see VrayVpnOrchestrator).
 *  - Three connection modes:
 *      • هوشمند (smart): the lowest-ping server overall is picked.
 *      • انتخاب منطقه (region): a list of regions (flag + name); the
 *        best — lowest-ping — config of the chosen region is used.
 *      • انتخاب دستی (manual): every config listed with flag, name and
 *        live ping, sorted by lowest ping; the tapped config is used.
 *  Core toggles live in [AdvancedActivity].
 *
 * Connection state is driven EXCLUSIVELY by the service's state
 * broadcasts: the UI shows "connected" only after the service has
 * verified that data actually flows through the tunnel (live URL test
 * through the running core). There is no optimistic transition.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs by lazy { getSharedPreferences("ui_prefs", Context.MODE_PRIVATE) }

    private var hopPinMigrationDone = false

    /** Update/announcement dialog shows at most once per activity
     *  instance, however often the list refreshes underneath it. */
    private var updateDialogShown = false

    private lateinit var tvStatus: TextView
    private lateinit var powerBtn: FrameLayout
    private lateinit var tvPowerLabel: TextView
    private lateinit var tvPowerSub: TextView
    private lateinit var powerIcon: android.widget.ImageView
    private lateinit var tvModeHint: TextView
    private lateinit var tvListTitle: TextView
    private lateinit var tvListStatus: TextView
    private lateinit var modeList: LinearLayout
    private lateinit var btnPingTest: Button
    private lateinit var btnUpdateServers: Button
    private var promoButtonsContainer: PromoFlowLayout? = null
    private var promoRenderGeneration = 0
    private val sessionCountedPromoKeys = linkedSetOf<String>()
    private lateinit var haloRing: View
    private lateinit var haloRing2: View
    private lateinit var cometRing: View
    private lateinit var modeTrack: android.widget.FrameLayout
    private lateinit var modePill: View
    private var haloAnimators: List<android.animation.ValueAnimator> = emptyList()
    private var cometAnimator: android.animation.ObjectAnimator? = null
    private var busyAnimators: Map<View, android.animation.ValueAnimator> = emptyMap()

    private var connected = false
    private var connecting = false
    private var disconnecting = false
    private var lastPowerTapAtMs = 0L
    private var currentNodeName: String? = null
    // Two independent safety timers. Sharing one field let a late
    // CONNECTED broadcast (which cancels "the" timeout job) silently
    // kill the DISCONNECT safety net, stranding the UI on "disconnecting".
    private var connectTimeoutJob: kotlinx.coroutines.Job? = null
    private var disconnectTimeoutJob: kotlinx.coroutines.Job? = null

    // ---- connection-mode state
    private var mode: String = MODE_SMART
    private var selectedRegion: String? = null
    private var manualNodeId: String? = null
    private var expandedPoolKey: String? = null
    private var allNodes: List<VpnNode> = emptyList()
    private var measuredNodes: List<VpnNode>? = null
    private var measuring = false
    // Guards the non-measure refresh path too. Without it, mashing
    // "Update servers" or an onResume ISP-refresh racing onCreate's
    // load fires overlapping syncs that clobber allNodes/measuredNodes.
    private var loadingConfigs = false
    private var loadJob: kotlinx.coroutines.Job? = null
    /** Identity token of the newest loadConfigs invocation; a
     *  superseded load's tail must not reset the new load's flags. */
    private var loadToken: Any? = null
    private var lastRenderedPingMs: Long = -1L
    /** ISP the current lists were loaded with — a change made in
     *  Advanced settings triggers a reload when we come back. */
    private var lastLoadedIsp: String? = null
    /** ISP currently being fetched by an active loadConfigs run, so the
     *  immediate onResume right after onCreate doesn't cancel its own load. */
    private var inFlightIsp: String? = null
    /** Core-affecting Advanced toggles as of the last load; a change
     *  invalidates the loaded session exactly like an ISP change. */
    private var lastCoreFlagsKey: String? = null
    /** Source of the most recent list load — a BOOTSTRAP (emergency)
     *  list must never overwrite the user's saved region selection. */
    private var lastSyncSource: SyncSource = SyncSource.FRESH
    /** Last VpnStateStore eventId synced directly (onCreate/onResume). */
    private var lastSyncedEventId: Long = 0L
    private var startupAdShownThisActivity = false
    private var pendingStartupAdKey: String? = null
    private var pendingStartupVideoView: VideoView? = null
    private var activeStartupOverlay: FrameLayout? = null
    private var activeStartupVideoView: VideoView? = null

    private fun currentCoreFlagsKey(): String =
        "${prefs.getBoolean("bypass_iran", true)}:${prefs.getBoolean("auto_fragment", false)}"

    // ------------------------------------------------------- panel ads
    // Panel-managed ads (backend "ads" payload object, parsed by
    // AdsSettingsStore at config-parse time). Fail-safe by design: an
    // unusable / disabled / over-quota / unloadable ad shows nothing
    // and never blocks or slows app entry.

    private fun openExternalUrl(url: String?) {
        val u = url?.trim().orEmpty()
        if (!u.startsWith("https://") && !u.startsWith("http://")) return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
        }
    }

    private fun applyPromoButtons(ads: List<AdsSettings.PromoButtonAd>) {
        val container = promoButtonsContainer ?: return
        val gen = ++promoRenderGeneration

        for (i in container.childCount - 1 downTo 0) {
            val child = container.getChildAt(i)
            if (child.id != R.id.btnTelegram) {
                container.removeViewAt(i)
            }
        }

        val promoFont = androidx.core.content.res.ResourcesCompat.getFont(
            this@MainActivity, R.font.vazirmatn
        )

        for (ad in ads) {
            if (!ad.isUsable()) continue
            val sessionKey = "${ad.id}:${ad.frequency.capEpoch}"
            val alreadyShownInSession = sessionCountedPromoKeys.contains(sessionKey)
            if (!alreadyShownInSession &&
                !AdsFrequencyStore.canShow(this, AdsFrequencyStore.promoKey(ad.id), ad.frequency)
            ) {
                continue
            }

            val buttonView = buildPromoButtonView(
                ad = ad,
                promoFont = promoFont,
                renderGen = gen,
                sessionKey = sessionKey,
                alreadyShownInSession = alreadyShownInSession
            )
            container.addView(buttonView)
        }
    }

    private fun markPromoShown(
        ad: AdsSettings.PromoButtonAd,
        sessionKey: String,
        alreadyShownInSession: Boolean
    ) {
        if (!alreadyShownInSession && sessionCountedPromoKeys.add(sessionKey)) {
            AdsFrequencyStore.recordShown(
                this,
                AdsFrequencyStore.promoKey(ad.id),
                ad.frequency
            )
        }
    }

    private fun buildPromoButtonView(
        ad: AdsSettings.PromoButtonAd,
        promoFont: Typeface?,
        renderGen: Int,
        sessionKey: String,
        alreadyShownInSession: Boolean
    ): View {
        val hasText = ad.hasText()
        val hasImage = ad.hasValidImage()
        val hasColor = ad.hasValidColor()

        val shape = ad.shape.takeIf {
            it == "square" || it == "rounded" || it == "pill" || it == "circle"
        } ?: "rounded"
        val configuredHeightDp = (ad.heightDp ?: 52).coerceIn(24, 300)
        val fixedWidthDp = ad.widthDp?.coerceIn(24, 600)
        val colorOnlyDefaultWidthDp =
            if (!hasText && hasColor && !hasImage && fixedWidthDp == null) 110 else null
        val circleWidthHintDp = fixedWidthDp ?: colorOnlyDefaultWidthDp ?: configuredHeightDp
        val heightDp = if (shape == "circle") {
            minOf(circleWidthHintDp, configuredHeightDp)
        } else {
            configuredHeightDp
        }
        val heightPx = dp(heightDp)
        val fixedWidthPx = fixedWidthDp?.let(::dp)
        val colorOnlyDefaultWidthPx = colorOnlyDefaultWidthDp?.let(::dp)
        val resolvedWidthPx = if (shape == "circle") {
            heightPx
        } else {
            fixedWidthPx ?: colorOnlyDefaultWidthPx ?: ViewGroup.LayoutParams.WRAP_CONTENT
        }
        val cornerRadiusPx = when (shape) {
            "square" -> 0f
            "pill", "circle" -> heightPx / 2f
            else -> minOf(dp(ad.cornerRadiusDp.coerceIn(0, 150)), heightPx / 2).toFloat()
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = ViewGroup.LayoutParams(resolvedWidthPx, heightPx)
            if (shape == "circle") tag = PromoFlowLayout.CIRCLE_SHAPE_TAG
            contentDescription = ad.text ?: "تبلیغ"
            if (ad.hasValidClickUrl()) {
                isClickable = true
                isFocusable = true
                setOnClickListener { openExternalUrl(ad.clickUrl) }
            } else {
                isClickable = false
                isFocusable = false
            }

            when {
                hasText -> {
                    val padH = if (shape == "circle") dp(2) else if (heightDp < 44) dp(12) else dp(18)
                    setPadding(padH, 0, padH, 0)
                }
                hasColor && hasImage && fixedWidthPx == null -> {
                    val pad = dp(4)
                    setPadding(pad, pad, pad, pad)
                }
                else -> setPadding(0, 0, 0, 0)
            }

            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    if (shape == "circle") {
                        outline.setOval(0, 0, view.width, view.height)
                    } else {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                    }
                }
            }
            clipToOutline = true

            when {
                hasColor -> {
                    runCatching {
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(ad.color))
                            cornerRadius = cornerRadiusPx
                        }
                    }.onFailure {
                        setBackgroundResource(R.drawable.bg_btn_telegram)
                    }
                }
                hasText || !hasImage -> {
                    if (shape == "rounded" && ad.cornerRadiusDp.coerceIn(0, 150) == 16 && heightDp == 52) {
                        // Preserve the exact existing selector / pressed state for the default button.
                        setBackgroundResource(R.drawable.bg_btn_telegram)
                    } else {
                        background = GradientDrawable().apply {
                            setColor(0xFF229ED9.toInt())
                            setStroke(dp(1), 0xFF2AABEE.toInt())
                            cornerRadius = cornerRadiusPx
                        }
                    }
                }
                else -> {
                    background = null
                }
            }
        }

        val imageView: ImageView? = if (hasImage) {
            ImageView(this).apply {
                scaleType = if (shape == "circle" && !hasText) {
                    ImageView.ScaleType.CENTER_CROP
                } else {
                    ImageView.ScaleType.FIT_CENTER
                }
                contentDescription = null
                if (hasText) {
                    val iconSize = (heightPx - dp(16)).coerceIn(dp(14), dp(28))
                    layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                        marginEnd = dp(6)
                    }
                    visibility = View.GONE
                } else if (resolvedWidthPx != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                } else {
                    adjustViewBounds = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                container.addView(this)
            }
        } else {
            null
        }

        if (hasText) {
            val tv = TextView(this).apply {
                text = ad.text
                setTextColor(Color.WHITE)
                textSize = (19f * (heightDp.toFloat() / 52f)).coerceIn(11f, 22f)
                setTypeface(promoFont, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            container.addView(tv)
        }

        val needsImageToBeVisible = !hasText && !hasColor && hasImage
        val imageUrl = ad.imageUrl?.trim().orEmpty()
        val cachedBmp = if (hasImage) AdsImageCache.getCached(imageUrl) else null

        if (cachedBmp != null && imageView != null) {
            imageView.setImageBitmap(cachedBmp)
            imageView.visibility = View.VISIBLE
            container.visibility = View.VISIBLE
            markPromoShown(ad, sessionKey, alreadyShownInSession)
        } else if (needsImageToBeVisible) {
            container.visibility = View.GONE
            scope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    AdsImageCache.loadBitmap(imageUrl, 2500, 2500, 512)
                }
                if (bmp != null &&
                    !isFinishing &&
                    !isDestroyed &&
                    promoRenderGeneration == renderGen &&
                    container.parent != null
                ) {
                    imageView?.setImageBitmap(bmp)
                    imageView?.visibility = View.VISIBLE
                    container.visibility = View.VISIBLE
                    markPromoShown(ad, sessionKey, alreadyShownInSession)
                }
            }
        } else {
            container.visibility = View.VISIBLE
            markPromoShown(ad, sessionKey, alreadyShownInSession)
            if (hasImage && imageView != null) {
                scope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        AdsImageCache.loadBitmap(imageUrl, 2500, 2500, 512)
                    }
                    if (bmp != null &&
                        !isFinishing &&
                        !isDestroyed &&
                        promoRenderGeneration == renderGen &&
                        container.parent != null
                    ) {
                        imageView.setImageBitmap(bmp)
                        imageView.visibility = View.VISIBLE
                    }
                }
            }
        }

        return container
    }

    private fun maybeShowStartupAd(ad: AdsSettings.StartupAd) {
        if (startupAdShownThisActivity || !ad.isUsable()) return
        if (!AdsFrequencyStore.canShow(this, AdsFrequencyStore.startupKey(), ad.frequency)) return

        val mediaUrl = ad.mediaUrl?.trim().orEmpty()
        val key = "${ad.mediaType?.lowercase()}:$mediaUrl"
        if (pendingStartupAdKey == key) return

        pendingStartupVideoView?.let { runCatching { it.stopPlayback() } }
        pendingStartupVideoView = null
        pendingStartupAdKey = key

        when (ad.mediaType?.lowercase()) {
            "image" -> preloadAndShowImageStartupAd(ad, mediaUrl, key)
            "video" -> showVideoStartupAdWhenPrepared(ad, mediaUrl, key)
        }
    }

    private fun preloadAndShowImageStartupAd(
        ad: AdsSettings.StartupAd,
        url: String,
        adKey: String
    ) {
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                AdsImageCache.loadBitmap(url, 3500, 3500, 1440)
            }
            if (bmp == null) {
                if (pendingStartupAdKey == adKey) pendingStartupAdKey = null
                return@launch
            }
            if (isFinishing || isDestroyed || startupAdShownThisActivity || pendingStartupAdKey != adKey) {
                return@launch
            }

            val image = ImageView(this@MainActivity).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.BLACK)
                if (ad.clickUrl != null && AdsSettings.isValidHttpUrl(ad.clickUrl)) {
                    setOnClickListener { openExternalUrl(ad.clickUrl) }
                }
            }

            showStartupAdOverlay(ad, image)
        }
    }

    private fun showVideoStartupAdWhenPrepared(
        ad: AdsSettings.StartupAd,
        url: String,
        adKey: String
    ) {
        if (isFinishing || isDestroyed) return

        val video = VideoView(this).apply {
            setVideoURI(Uri.parse(url))
            setBackgroundColor(Color.BLACK)
            if (ad.clickUrl != null && AdsSettings.isValidHttpUrl(ad.clickUrl)) {
                setOnClickListener { openExternalUrl(ad.clickUrl) }
            }
        }
        pendingStartupVideoView = video

        var shown = false
        video.setOnPreparedListener { mp ->
            if (shown || isFinishing || isDestroyed || startupAdShownThisActivity || pendingStartupAdKey != adKey) {
                runCatching { video.stopPlayback() }
                return@setOnPreparedListener
            }
            shown = true
            pendingStartupVideoView = null
            mp.isLooping = true
            showStartupAdOverlay(ad, video)
            video.start()
        }
        video.setOnErrorListener { _, _, _ ->
            if (pendingStartupAdKey == adKey) pendingStartupAdKey = null
            if (pendingStartupVideoView === video) pendingStartupVideoView = null
            true
        }
    }

    private fun showStartupAdOverlay(ad: AdsSettings.StartupAd, mediaView: View) {
        if (isFinishing || isDestroyed || startupAdShownThisActivity) return

        val root = window.decorView as? ViewGroup ?: return
        startupAdShownThisActivity = true
        pendingStartupAdKey = null
        AdsFrequencyStore.recordShown(this, AdsFrequencyStore.startupKey(), ad.frequency)

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        activeStartupOverlay = overlay
        if (mediaView is VideoView) {
            activeStartupVideoView = mediaView
        }

        overlay.addView(
            mediaView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Subtle top shade: the media remains full-screen beneath it.
        val topShade = View(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x99000000.toInt(), Color.TRANSPARENT)
            )
            isClickable = false
        }
        overlay.addView(
            topShade,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(116),
                Gravity.TOP
            )
        )

        val close = TextView(this).apply {
            text = "×"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#3D0F2E"))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xE6FFFFFF.toInt())
                setStroke(dp(1), 0x88FFFFFF.toInt())
            }
            elevation = dp(5).toFloat()
            isClickable = true
            isFocusable = true
            minWidth = dp(48)
            minHeight = dp(48)
            visibility = View.GONE
            setOnClickListener {
                runCatching { (mediaView as? VideoView)?.stopPlayback() }
                if (activeStartupVideoView === mediaView) activeStartupVideoView = null
                if (activeStartupOverlay === overlay) activeStartupOverlay = null
                if (overlay.parent != null) root.removeView(overlay)
            }
        }

        overlay.addView(
            close,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(26)
                marginEnd = dp(18)
            }
        )

        var countdownProgress: android.widget.ProgressBar? = null
        val countdown: TextView? = if (ad.showCountdown) {
            val pill = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                setPadding(dp(16), dp(8), dp(16), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(0xB322081A.toInt())
                    setStroke(dp(1), 0x55FFFFFF)
                }
                elevation = dp(5).toFloat()
            }
            val label = TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                textDirection = View.TEXT_DIRECTION_RTL
            }
            pill.addView(
                label,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val progress = android.widget.ProgressBar(
                this,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                isIndeterminate = false
                max = 1000
                this.progress = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(
                    Color.parseColor("#FF8A3C")
                )
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(
                    0x55FFFFFF.toInt()
                )
            }
            countdownProgress = progress
            pill.addView(
                progress,
                android.widget.LinearLayout.LayoutParams(dp(136), dp(3)).apply {
                    topMargin = dp(6)
                }
            )

            overlay.addView(
                pill,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                ).apply {
                    bottomMargin = dp(34)
                }
            )
            label
        } else {
            null
        }

        root.addView(overlay)

        val total = ad.durationSeconds.coerceIn(1, 300)
        val closeAfter = ad.closeAfterSeconds.coerceIn(0, total)

        scope.launch {
            for (left in total downTo 0) {
                if (isFinishing || isDestroyed || overlay.parent == null) return@launch
                countdown?.text = "تبلیغ تا $left ثانیه دیگر بسته می‌شود"
                countdownProgress?.progress = (left * 1000f / total).toInt()
                if (total - left >= closeAfter) close.visibility = View.VISIBLE
                if (left == 0) break
                delay(1000)
            }

            runCatching { (mediaView as? VideoView)?.stopPlayback() }
            if (activeStartupVideoView === mediaView) activeStartupVideoView = null
            if (activeStartupOverlay === overlay) activeStartupOverlay = null
            if (overlay.parent != null) root.removeView(overlay)
        }
    }

    /** The service is the single source of truth for connection state. */
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val state = intent.getStringExtra(VrayVpnService.EXTRA_STATE) ?: return
            lastSyncedEventId = maxOf(lastSyncedEventId, VpnStateStore.state.value.eventId)
            val nodeName = intent.getStringExtra(VrayVpnService.EXTRA_NODE_NAME)
            val ping = intent.getLongExtra(VrayVpnService.EXTRA_PING_MS, -1L)
            val message = intent.getStringExtra(VrayVpnService.EXTRA_MESSAGE)
            if (disconnecting && state != VrayVpnService.STATE_DISCONNECTED && state != VrayVpnService.STATE_ERROR) {
                return
            }
            when (state) {
                VrayVpnService.STATE_CONNECTING -> {
                    // Re-arm: after a recreation mid-connect the old job was
                    // cancelled in onDestroy and only VERIFYING re-armed it,
                    // so the screen could spin on "connecting" with no timer.
                    armConnectTimeout(if (mode == MODE_MANUAL) 105_000L else 70_000L)
                    showConnecting("در حال دریافت کانفیگ‌ها و تست پینگ سرورها…")
                }
                VrayVpnService.STATE_VERIFYING -> {
                    // The service's patient verify budget is 90 s —
                    // re-arm the UI safety net so a slow manual node
                    // is not declared dead at the old flat 60 s.
                    armConnectTimeout(
                        when {
                            isWarpSelected() -> 165_000L
                            mode == MODE_MANUAL -> 105_000L
                            else -> 70_000L
                        }
                    )
                    showConnecting("در حال راستی‌آزمایی «${nodeName ?: "سرور"}» — تا داده‌ای رد نشود، متصل حساب نمی‌شود")
                }
                VrayVpnService.STATE_CONNECTED -> showConnected(nodeName, ping)
                VrayVpnService.STATE_PING -> updateLivePing(ping)
                VrayVpnService.STATE_ERROR -> showError(message ?: "اتصال برقرار نشد")
                VrayVpnService.STATE_DISCONNECTED -> applyDisconnectedUi()
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // Day/night: always force either UI_MODE_NIGHT_YES or UI_MODE_NIGHT_NO
        // from the saved ui_night preference so @color/@drawable -night variants
        // stay completely independent of the system-wide dark mode setting.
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            startupAdShownThisActivity = savedInstanceState.getBoolean(STATE_STARTUP_AD_SHOWN, false)
            savedInstanceState.getStringArrayList(STATE_PROMO_AD_COUNTED)?.let {
                sessionCountedPromoKeys.addAll(it)
            }
        }
        // Draw behind system bars; keep interactive content clear via insets.
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        // Android 15+ already makes the status bar transparent for this target SDK.
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.statusBarColor = android.graphics.Color.TRANSPARENT
        }

        // Allow the hero background to extend behind display cutouts.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val windowParams = window.attributes
            windowParams.layoutInDisplayCutoutMode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            window.attributes = windowParams
        }

        setContentView(R.layout.activity_main)
        window.setBackgroundDrawableResource(R.drawable.bg_root)

        val nightNow = getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
            .getBoolean("ui_night", false)
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).apply {
            // Hero header is saturated orange in Day and deep plum in Night:
            // status bar icons must stay light in both themes; navigation bar
            // sits over white in Day (dark icons) and deep plum in Night (light icons).
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = !nightNow
        }

        // Day/night toggle (top-left of the hero). A tap saves the preference,
        // snapshots the old screen (with the toggle punched out) and recreates
        // IMMEDIATELY. The new activity then starts the toggle from the OLD
        // state and runs its choreography at the same moment the old-theme
        // snapshot starts fading out — button and app change together.
        val themeToggle = findViewById<com.vray.vpn.ui.DayNightToggleView>(R.id.dayNightToggle)
        themeToggle.animateOnClick = false // animate once, in the recreated activity
        themeToggle.setNight(nightNow, animate = false)
        val crossfading = com.vray.vpn.ui.ThemeCrossfade.play(this) {
            themeToggle.setNight(nightNow, animate = true)
        }
        if (crossfading) {
            // Park at the previous state until the crossfade's first frame.
            themeToggle.setNight(!nightNow, animate = false)
        }
        var themeRecreateQueued = false
        themeToggle.onNightChanged = { night ->
            getSharedPreferences("ui_prefs", Context.MODE_PRIVATE).edit()
                .putBoolean("ui_night", night).apply()
            if (!themeRecreateQueued && !isFinishing && !isDestroyed) {
                themeRecreateQueued = true
                themeToggle.isEnabled = false
                if (!reducedMotion()) com.vray.vpn.ui.ThemeCrossfade.capture(this, themeToggle)
                recreate()
            }
        }

        tvStatus = findViewById(R.id.tvStatus)
        // Footer version label reads the REAL installed versionName —
        // a hardcoded string here once drifted a release behind.
        findViewById<TextView>(R.id.tvVersion).text =
            "نسخه " + (currentVersionName() ?: "")
        powerBtn = findViewById(R.id.powerBtn)
        tvPowerLabel = findViewById(R.id.tvPowerLabel)
        tvPowerSub = findViewById(R.id.tvPowerSub)
        powerIcon = findViewById(R.id.powerIcon)
        tvModeHint = findViewById(R.id.tvModeHint)
        tvListTitle = findViewById(R.id.tvListTitle)
        tvListStatus = findViewById(R.id.tvListStatus)
        modeList = findViewById(R.id.modeList)
        setupServerTools(savedInstanceState)
        btnPingTest = findViewById(R.id.btnPingTest)
        btnUpdateServers = findViewById(R.id.btnUpdateServers)
        promoButtonsContainer = findViewById(R.id.promoButtonsContainer)
        AdsSettingsStore.load(this)
        applyPromoButtons(AdsSettingsStore.latest.promoButtons)
        maybeShowStartupAd(AdsSettingsStore.latest.startup)
        haloRing = findViewById(R.id.haloRing)
        haloRing2 = findViewById(R.id.haloRing2)
        cometRing = findViewById(R.id.cometRing)
        modeTrack = findViewById(R.id.modeTrack)
        modePill = findViewById(R.id.modePill)

        // Edge-to-edge is forced for targetSdk 35+: keep the hero
        // clear of the status bar / cutout and the body clear of the
        // navigation bar in both portrait and landscape.
        val hero = findViewById<View>(R.id.heroContainer)
        val body = findViewById<View>(R.id.bodyContainer)
        val heroBaseLeft = hero.paddingLeft
        val heroBaseTop = hero.paddingTop
        val heroBaseRight = hero.paddingRight
        val bodyBaseLeft = body.paddingLeft
        val bodyBaseRight = body.paddingRight
        val bodyBaseBottom = body.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            statusBarTop = bars.top
            val lp = upButton.layoutParams as FrameLayout.LayoutParams
            if (lp.bottomMargin != bars.bottom + dp(16) || lp.marginEnd != bars.left + dp(16)) {
                lp.bottomMargin = bars.bottom + dp(16)
                lp.marginEnd = bars.left + dp(16)
                upButton.layoutParams = lp
            }
            hero.setPadding(heroBaseLeft + bars.left, heroBaseTop + bars.top, heroBaseRight + bars.right, hero.paddingBottom)
            body.setPadding(bodyBaseLeft + bars.left, body.paddingTop, bodyBaseRight + bars.right, bodyBaseBottom + bars.bottom)
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(window.decorView)

        // POST_NOTIFICATIONS is never requested anywhere else: on
        // Android 13+ the VPN status notification (with its
        // disconnect action) stayed hidden until the user granted
        // the permission manually in system settings. Ask once.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("notif_perm_asked", false)
        ) {
            prefs.edit().putBoolean("notif_perm_asked", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 102)
        }

        // Restore mode state. Migration: the pre-1.5 location choice in
        // Advanced settings ("country") becomes region mode.
        mode = prefs.getString("conn_mode", null) ?: run {
            val legacy = prefs.getString("country", "AUTO") ?: "AUTO"
            if (legacy != "AUTO") {
                selectedRegion = legacy.uppercase()
                MODE_REGION
            } else MODE_SMART
        }
        if (selectedRegion == null) selectedRegion = prefs.getString("pref_region", null)
        if (mode == MODE_WARP) {
            // Saved WARP target: the UI list it lives in is Regions &
            // Modes. selectedRegion (restored just above from
            // pref_region="warp") keeps the card selected there.
            mode = MODE_REGION
        }
        manualNodeId = prefs.getString("manual_node_id", null)
        tvPowerSub.text = defaultModeSub()

        buildChips(
            findViewById(R.id.modeRow),
            listOf(
                MODE_SMART to "اتصال هوشمند",
                MODE_REGION to "مناطق و حالت‌ها",
                MODE_MANUAL to "انتخاب دستی"
            ),
            mode,
            // Equal-weight segments: three mode labels always fit one
            // row on any screen width — a wrapping/clipping chip row
            // could hide the manual mode entirely on narrow phones.
            textSizeSp = 12f,
            horizontalPaddingDp = 4,
            equalWeight = true
        ) { value ->
            if (value == mode) return@buildChips
            // Commit the selected mode immediately so rapid A -> B -> A taps
            // during the 100 ms fade-out never get dropped or desync pill vs list.
            mode = value
            prefs.edit().putString("conn_mode", value).apply()
            slideModePill(value, animate = true)
            if (!connected && !connecting && !disconnecting) {
                crossfadePowerSub(defaultModeSub())
            }
            animateModeSwitch { onSwapComplete ->
                selectedCardView = null
                // The completion fires only after the new list has
                // been fully built and reached pre-draw.
                renderModeSection(onSwapComplete)
                // Manual and region modes measure only on app entry
                // and when the user explicitly presses Ping Test
                // (owner's rule, 2026-11-11) — a mode switch renders
                // whatever data exists and never starts a sweep.
            }
        }

        // Anchor the sliding pill ONCE, when the track's geometry is
        // first known. Deliberately NOT a global-layout listener:
        // the 1.9.8 listener re-ran on every layout (including the
        // ones setLayoutParams itself triggered) and reset the
        // pill's translation mid-animation, snapping it back.
        installInitialModePillAnchor()

        btnPingTest.setOnClickListener { loadConfigs(measure = true) }
        // "Update servers" (owner request): refresh the server list
        // from the backend ONLY — no ping measurement. Measured
        // delays from the previous run are dropped with the old list
        // so region/manual never act on pings of a stale snapshot.
        btnUpdateServers.setOnClickListener {
            if (measuring || loadingConfigs) return@setOnClickListener
            measuredNodes = null
            VrayVpnOrchestrator.getInstance(applicationContext)
                .clearLoadedConfigSession()
            loadConfigs(measure = false)
        }
        findViewById<Button>(R.id.btnAdvanced).setOnClickListener {
            startActivity(Intent(this, AdvancedActivity::class.java))
        }
        // Telegram channel button: try any installed Telegram client via
        // tg:// deep link (Play Store, direct APK org.telegram.messenger.web,
        // Telegram X, etc.), falling back to the browser link if none exists.
        findViewById<android.widget.LinearLayout>(R.id.btnTelegram).setOnClickListener {
            val appIntent = Intent(
                Intent.ACTION_VIEW,
                android.net.Uri.parse("tg://resolve?domain=vrayapp")
            )
            try {
                startActivity(appIntent)
            } catch (_: android.content.ActivityNotFoundException) {
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://t.me/vrayapp"))
                    )
                }
            }
        }
        powerBtn.setOnClickListener { onPowerTapped() }

        val filter = IntentFilter(VrayVpnService.BROADCAST_ACTION)
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            stateReceiver,
            filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val orchestrator = VrayVpnOrchestrator.getInstance(applicationContext)
        val session = orchestrator.loadedConfigSession()
        val currentIsp = prefs.getString("isp", null)?.takeIf { it.isNotBlank() }
        val currentFlags = currentCoreFlagsKey()

        if (session != null &&
            session.isp == currentIsp &&
            session.coreFlagsKey == currentFlags &&
            orchestrator.isLoadedSessionFresh(session)
        ) {
            // Activity recreation within the session TTL (e.g. a day/night
            // theme switch): restore the process-held session, including
            // its ping results. Do not sync or measure again.
            allNodes = session.nodes
            measuredNodes = session.measuredNodes
            lastLoadedIsp = session.isp
            lastSyncSource = session.source
            lastCoreFlagsKey = currentFlags
            renderModeSection()
            tvPowerSub.text = defaultModeSub()
            tvListStatus.text = when (session.source) {
                SyncSource.FRESH ->
                    "${session.nodes.size} کانفیگ به‌روز دریافت شد" +
                        if (session.measuredNodes != null) " • تست پینگ انجام شد" else ""
                SyncSource.CACHE ->
                    "${session.nodes.size} کانفیگ از حافظه (به‌روزرسانی تازه انجام نشد)"
                SyncSource.BOOTSTRAP ->
                    "⚠ سرور در دسترس نیست — فقط کانفیگ اضطراری"
            }
            // The gate is per activity instance: a rotation or theme toggle
            // after the forced-update dialog must not leave the app usable.
            maybeShowAppUpdate()
        } else {
            // Cold start, ISP/core-flag mismatch or an expired session: perform
            // the normal entry sync, without automatically measuring pings.
            orchestrator.clearLoadedConfigSession()
            renderModeSection()
            loadConfigs(measure = false)
        }

        // If the tunnel is already up (e.g. activity was recreated),
        // read the service's current state from the in-process store
        // instead of starting the service just to ask.
        syncStateFromServiceStore(allowErrorReplay = true)
    }

    private fun syncStateFromServiceStore(allowErrorReplay: Boolean) {
        val snapshot = VpnStateStore.state.value
        if (!VrayVpnService.isServiceAlive) {
            if (connected || connecting || disconnecting) {
                applyDisconnectedUi()
            }
            lastSyncedEventId = snapshot.eventId
            return
        }
        if (snapshot.eventId <= 0L || snapshot.eventId == lastSyncedEventId) return
        lastSyncedEventId = snapshot.eventId
        if (!allowErrorReplay && snapshot.state == VrayVpnService.STATE_ERROR) {
            if (connected || connecting || disconnecting) applyDisconnectedUi()
            return
        }
        val stateIntent = Intent(VrayVpnService.BROADCAST_ACTION).apply {
            putExtra(VrayVpnService.EXTRA_STATE, snapshot.state)
            snapshot.nodeName?.let { putExtra(VrayVpnService.EXTRA_NODE_NAME, it) }
            if (snapshot.pingMs > 0) putExtra(VrayVpnService.EXTRA_PING_MS, snapshot.pingMs)
            snapshot.message?.let { putExtra(VrayVpnService.EXTRA_MESSAGE, it) }
        }
        stateReceiver.onReceive(this, stateIntent)
    }

    override fun onResume() {
        super.onResume()
        // Keep hero UI synced with any disconnect/connect triggered from
        // the notification action, widget, tile, or OS service destroy.
        syncStateFromServiceStore(allowErrorReplay = false)
        // Rotation/resizing re-anchors the mode pill — but only when
        // the track's size genuinely changed (see anchorModePill).
        modeTrack.post { reanchorPillIfTrackResized() }
        // The operator may have been changed in Advanced settings —
        // the server lists must reflect the newly filtered pool. The
        // core-affecting toggles (bypass_iran / auto_fragment) count
        // too: their change rebuilds every config. Manual and region
        // modes measure only on app entry and when the user
        // explicitly presses Ping Test.
        val isp = prefs.getString("isp", null)?.takeIf { it.isNotBlank() }
        val coreFlags = currentCoreFlagsKey()
        val ispMismatch = if (loadingConfigs) isp != inFlightIsp else isp != lastLoadedIsp
        val flagsMismatch = lastCoreFlagsKey != null && coreFlags != lastCoreFlagsKey
        if (ispMismatch || flagsMismatch) {
            // Cancel any in-flight load first: loadConfigs early-
            // returns while one is running, which used to silently
            // DROP this refresh (the ISP change was lost until the
            // next onResume — or forever, via lastLoadedIsp).
            loadJob?.cancel()
            loadJob = null
            inFlightIsp = null
            loadingConfigs = false
            measuring = false
            activeSweep.set(null)
            setButtonBusy(btnPingTest, false)
            setButtonBusy(btnUpdateServers, false)
            btnPingTest.isEnabled = true
            btnUpdateServers.isEnabled = true
            measuredNodes = null
            VrayVpnOrchestrator.getInstance(applicationContext)
                .clearLoadedConfigSession()
            loadConfigs(measure = false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("manual_filter", filterSlug)
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STARTUP_AD_SHOWN, startupAdShownThisActivity)
        outState.putStringArrayList(STATE_PROMO_AD_COUNTED, ArrayList(sessionCountedPromoKeys))
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(stateReceiver) }
        scope.cancel()
        pendingStartupVideoView?.let { runCatching { it.stopPlayback() } }
        pendingStartupVideoView = null
        activeStartupVideoView?.let { runCatching { it.stopPlayback() } }
        activeStartupVideoView = null
        activeStartupOverlay?.let { overlay ->
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        activeStartupOverlay = null
        pendingStartupAdKey = null
        // Infinite ValueAnimators are held by the global AnimationHandler,
        // NOT by the window — they outlive the Activity and leak its whole
        // view tree if not cancelled. This bites on every day/night
        // recreate() that happens while connecting (comet) or ping-testing
        // (busy border) is running.
        connectTimeoutJob?.cancel()
        disconnectTimeoutJob?.cancel()
        stopComet()
        stopHalos()
        clearPendingPillLayoutListener()
        pillSlideAnimator?.cancel(); pillSlideAnimator = null
        modeSwitchAnimator?.cancel(); modeSwitchAnimator = null
        pendingModeSwitch = null
        busyAnimators.values.forEach { it.cancel() }
        busyAnimators = emptyMap()
        if (isFinishing && !isChangingConfigurations) {
            com.vray.vpn.ui.ThemeCrossfade.clear()
        }
        // Invalidate any in-flight incremental list build so its posted
        // frame callbacks (which also capture views) stop re-posting.
        modeListBuildGeneration++
        modeListBuildInProgress = false
        super.onDestroy()
    }

    // ---------------------------------------------------------------- chips
    /**
     * رنگ متن چیپ انتخاب‌شده؛ در تم روز برای کنتراست بهتر روی قرص نارنجی.
     */
    private fun selectedChipTextColor(row: LinearLayout): Int {
        if (row.id != R.id.modeRow) return Color.WHITE
        val isNight =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        return Color.parseColor(if (isNight) "#FFF9F4" else "#351A19")
    }

    private fun buildChips(
        row: LinearLayout,
        options: List<Pair<String, String>>,
        initial: String,
        textSizeSp: Float = 12.5f,
        horizontalPaddingDp: Int = 12,
        equalWeight: Boolean = false,
        onSelect: (String) -> Unit
    ) {
        val chipFont = androidx.core.content.res.ResourcesCompat.getFont(
            this@MainActivity, R.font.vazirmatn
        )
        // Neon 1.9.72: bold Vazirmatn for the active chip.
        val chipFontBold = chipFont?.let {
            android.graphics.Typeface.create(it, android.graphics.Typeface.BOLD)
        }
        val isNightMode =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val padH = dp(horizontalPaddingDp)
        val padV = dp(8)
        options.forEachIndexed { index, (value, label) ->
            // 1.9.62: owner SVG icons for the three mode values only;
            // any other buildChips() caller keeps modeIconRes 0 (no icon).
            val modeIconRes = when (value) {
                MODE_SMART -> R.drawable.ic_mode_smart
                MODE_REGION -> R.drawable.ic_mode_globe
                MODE_MANUAL -> R.drawable.ic_mode_antenna
                else -> 0
            }
            val isModeRow = row.id == R.id.modeRow
            val chip = TextView(this).apply {
                text = label
                isSelected = value == initial
                // Programmatic views do NOT inherit the theme's
                // fontFamily the way inflated ones do on every OEM
                // skin — pin Vazirmatn explicitly (owner: mixed fonts
                // across the app, 2026-11-09).
                // Neon 1.9.72: active chip is bold; the icon stacks
                // ABOVE the label (Studio flex-direction: column),
                // so the Persian label gets the full chip width.
                typeface = if (isModeRow && isSelected) chipFontBold ?: chipFont else chipFont
                textSize = if (isModeRow) {
                    if (isSelected) 14f else 12f
                } else {
                    textSizeSp
                }
                if (isModeRow) {
                    includeFontPadding = false
                    setLineSpacing(0f, 0.94f)
                    // Muse correction (a): Neon wrote dp(94), assuming
                    // the 1.9.62 +10% height boost still adds height —
                    // it does not (no-op since 1.9.70). The Studio
                    // spec is 105dp, so minHeight is 105dp directly.
                    minHeight = dp(105)
                    val topPadding = if (isSelected) dp(10) else dp(14)
                    setPadding(padH, topPadding, padH, dp(10))
                    if (isSelected) {
                        setShadowLayer(
                            dp(2).toFloat(),
                            0f,
                            dp(1).toFloat(),
                            Color.parseColor(if (isNightMode) "#CC190A1E" else "#9EFFFFFF")
                        )
                    } else {
                        setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                    }
                } else {
                    setPadding(padH, padV, padH, padV)
                }
                setBackgroundResource(R.drawable.bg_chip_mode)
                setTextColor(
                    if (isSelected) selectedChipTextColor(row)
                    else if (isModeRow) Color.parseColor(
                        if (isNightMode) "#D9FFF0E7" else "#DB412725"
                    ) else getColor(R.color.ink)
                )
                if (modeIconRes != 0) {
                    // 1.9.73: mode tiles show the icon inside a frosted
                    // badge (reference mockup). The badge is what
                    // scales 40<->48dp; the icon inside scales with it
                    // via the layer-list insets. No tint: the owner
                    // SVGs are multicolour by design.
                    val modeBadgeRes = when (value) {
                        MODE_SMART -> R.drawable.ic_mode_smart_badge
                        MODE_REGION -> R.drawable.ic_mode_globe_badge
                        MODE_MANUAL -> R.drawable.ic_mode_antenna_badge
                        else -> 0
                    }
                    val iconSize = if (isModeRow) {
                        if (isSelected) dp(48) else dp(40)
                    } else {
                        dp(18)
                    }
                    val iconRes = if (isModeRow && modeBadgeRes != 0) modeBadgeRes else modeIconRes
                    val modeIcon = androidx.core.content.ContextCompat.getDrawable(
                        this@MainActivity, iconRes
                    )?.mutate()?.apply { setBounds(0, 0, iconSize, iconSize) }
                    if (modeIcon != null) {
                        if (isModeRow) {
                            setCompoundDrawablesRelative(null, modeIcon, null, null)
                            compoundDrawablePadding = dp(5)
                        } else {
                            setCompoundDrawablesRelative(modeIcon, null, null, null)
                            compoundDrawablePadding = dp(6)
                        }
                    }
                }
                if (equalWeight) {
                    gravity = android.view.Gravity.CENTER
                    maxLines = 2
                }
                layoutParams = if (equalWeight) {
                    LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1f
                    ).apply {
                        // Inside the segmented track the gaps belong
                        // BETWEEN chips only — a start margin on the
                        // first chip would push the whole control off
                        // centre inside its padded track.
                        // 1.9.73: wider gaps between the mode tiles
                        // (reference mockup: separate glassy tiles).
                        if (index > 0) marginStart = dp(if (row.id == R.id.modeRow) 8 else 4)
                    }
                } else {
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { if (index > 0) marginStart = dp(6) }
                }
                attachPressFeedback(this, settleOvershoot = 1.7f, pressScale = 0.96f)
                setOnClickListener {
                    if (value != mode) {
                        for (i in 0 until row.childCount) {
                            val c = row.getChildAt(i) as TextView
                            c.isSelected = c === this
                            if (row.id == R.id.modeRow) {
                                // Muse correction (b): typeface + shadow
                                // swap instantly (like colour); sizes
                                // glide via animateModeChipSizes (1.9.71)
                                // — Neon's draft snapped them, which
                                // would undo the 1.9.71 smoothing.
                                c.typeface = if (c.isSelected) chipFontBold ?: chipFont else chipFont
                                if (c.isSelected) {
                                    c.setShadowLayer(
                                        dp(2).toFloat(),
                                        0f,
                                        dp(1).toFloat(),
                                        Color.parseColor(if (isNightMode) "#CC190A1E" else "#9EFFFFFF")
                                    )
                                } else {
                                    c.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                                }
                            }
                            c.setTextColor(
                                if (c.isSelected) selectedChipTextColor(row)
                                else if (row.id == R.id.modeRow) {
                                    Color.parseColor(if (isNightMode) "#D9FFF0E7" else "#DB412725")
                                } else getColor(R.color.ink)
                            )
                        }
                        if (row.id == R.id.modeRow) animateModeChipSizes(row)
                    }
                    onSelect(value)
                }
            }
            row.addView(chip)
        }
        if (equalWeight && row.id == R.id.modeRow) {
            // 1.9.62: TOTAL mode-chip height +10%, extra split equally
            // as top/bottom padding. extraPerSide is measured at runtime
            // from this row's first laid-out height (the tallest chip;
            // every mode chip is MATCH_PARENT that height), so the
            // result is exact for 1- and 2-line labels at any density
            // or font scale (5% per side, px-rounded). Vertical padding
            // does not affect wrapping. The initial pill anchor waits
            // for modeChipHeightBoostSettled, so it lands on the boosted
            // bounds; slideModePill/applyModePillBounds are unchanged
            // and read the chip rect via modeChipBoundsInTrack.
            val boostListener = object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View, left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
                ) {
                    if (modeChipHeightBoostSettled) {
                        row.removeOnLayoutChangeListener(this)
                        return
                    }
                    if (!modeChipHeightBoostApplied) {
                        if (row.width <= 0 || row.height <= 0 || row.childCount <= 0) return
                        val extraPerSide = Math.round(row.height * 0.05f)
                        if (extraPerSide <= 0) {
                            modeChipHeightBoostSettled = true
                            row.removeOnLayoutChangeListener(this)
                            return
                        }
                        // 1.9.70: chip height is now the explicit 105dp
                        // minHeight from the Studio spec — the +10% boost
                        // would push it to ~115dp. Keep the settle
                        // handshake (modeRowIsLaidOut waits on the flag),
                        // but add no padding.
                        modeChipHeightBoostApplied = true
                        modeChipHeightBoostSettled = true
                        row.removeOnLayoutChangeListener(this)
                        row.requestLayout()
                        return
                    }
                    modeChipHeightBoostSettled = true
                    row.removeOnLayoutChangeListener(this)
                    row.requestLayout()
                }
            }
            row.addOnLayoutChangeListener(boostListener)
        }
    }

    // ------------------------------------------------------- config loading
    private fun loadConfigs(measure: Boolean) {
        if (measuring || loadingConfigs) return
        loadingConfigs = true
        val flagsAtStart = currentCoreFlagsKey()
        lastCoreFlagsKey = flagsAtStart
        // lastLoadedIsp is only committed after a SUCCESSFUL load
        // (below): committing it up front meant a failed load marked
        // the new ISP as loaded and no later onResume ever retried.
        val ispAtStart = prefs.getString("isp", null)?.takeIf { it.isNotBlank() }
        inFlightIsp = ispAtStart
        val token = Any()
        loadToken = token
        loadJob = scope.launch {
            btnPingTest.isEnabled = false
            btnUpdateServers.isEnabled = false
            if (measure) {
                measuring = true
                setButtonBusy(btnPingTest, true)
                tvListStatus.text = "در حال تست پینگ سرورها…"
            } else {
                setButtonBusy(btnUpdateServers, true)
                tvListStatus.text = "در حال دریافت سرورهای تازه…"
            }
            runCatching {
                val orchestrator = VrayVpnOrchestrator.getInstance(applicationContext)
                val result = orchestrator.syncConfigsWithReport()
                val oldIds = allNodes.map { it.id }
                allNodes = result.nodes
                val newIds = result.nodes.map { it.id }
                lastSyncSource = result.source
                if (measure) {
                    // If the node set changed, render once BEFORE the
                    // sweep so the progressive ping callbacks have
                    // fresh cards to paint (previously the first
                    // render happened only after the whole sweep).
                    if (oldIds != newIds) {
                        // measuredNodes still holds the previous list: drop it
                        // first, or the manual list and the region dropdown
                        // render the old servers (and old pings) while the
                        // new sweep runs.
                        measuredNodes = null
                        renderModeSection()
                    }
                    // Progressive display (Claude patch, 2026-11-11):
                    // cards are painted in place as each ping arrives.
                    // `sweep` is this invocation's identity token — a
                    // superseded or finished sweep fails the identity
                    // check in onProgressivePing and paints nothing.
                    val sweep = ProgressiveSweep()
                    activeSweep.set(sweep)
                    try {
                        val measured = orchestrator.measureAllDelays(result.nodes) { node, delayMs ->
                            onProgressivePing(sweep, node, delayMs)
                        }
                        measuredNodes = if (allNodes === result.nodes) measured
                            else mergeLocalChains(measured, allNodes)
                    } finally {
                        activeSweep.compareAndSet(sweep, null) // retire; late posts become no-ops
                    }
                }
                tvListStatus.text = when (result.source) {
                    SyncSource.FRESH ->
                        // The backend domain stays out of the UI
                        // entirely (owner's call, 1.9.15) — users see
                        // counts and states, never the endpoint.
                        "${allNodes.size} کانفیگ به‌روز دریافت شد" +
                            if (measure) " • تست پینگ انجام شد" else ""
                    SyncSource.CACHE ->
                        // From Theo's screenshot: the old text dumped the
                        // raw exception (class name + full URL) into the
                        // UI. A cached list is a normal degraded state,
                        // not an error to shout about — say it plainly.
                        "${allNodes.size} کانفیگ از حافظه (به‌روزرسانی تازه انجام نشد)"
                    SyncSource.BOOTSTRAP ->
                        "⚠ سرور در دسترس نیست — فقط کانفیگ اضطراری"
                }
                // In manual mode keep a valid selection. A selection
                // that merely timed out is still the user's explicit
                // choice and survives re-measurement (owner's ruling,
                // 2026-11-11); only a missing selection, or one whose
                // node vanished from the list entirely, defaults to
                // the best answering server.
                if (mode == MODE_MANUAL && measuredNodes != null) {
                    val nodes = measuredNodes!!
                    // A vanished chain selection first returns to the
                    // previous valid manual pick (if still present);
                    // otherwise the pre-existing fallback below applies.
                    restoreManualChainFallback(nodes)
                    if (manualNodeId == null || nodes.none { it.id == manualNodeId }) {
                        // Fallback stays over single configs; a chain is
                        // picked only when no single config remains.
                        manualNodeId = nodes.firstOrNull { !it.isChain && PingPolicy.isAlive(it.measuredDelayMs) }?.id
                            ?: nodes.firstOrNull { !it.isChain }?.id
                            ?: nodes.firstOrNull()?.id
                        prefs.edit().putString("manual_node_id", manualNodeId).apply()
                    }
                }
                lastLoadedIsp = ispAtStart
                orchestrator.storeLoadedConfigSession(
                    nodes = allNodes,
                    measuredNodes = measuredNodes,
                    isp = lastLoadedIsp,
                    source = result.source,
                    coreFlagsKey = flagsAtStart
                )
                renderModeSection()
                if (!connected && !connecting && !disconnecting) {
                    setPowerSubImmediate(defaultModeSub())
                }
                maybeShowAppUpdate()
                // Fresh ads settings may have arrived with this sync
                // (the orchestrator's parse hook already stored them):
                // apply the promo buttons now, and give the startup ad
                // its one chance for this activity instance.
                applyPromoButtons(AdsSettingsStore.latest.promoButtons)
                maybeShowStartupAd(AdsSettingsStore.latest.startup)
            }.onFailure { e ->
                // runCatching also catches CancellationException: a load
                // superseded by the onResume refresh must not overwrite the
                // new load's status line with a failure message.
                if (e is kotlinx.coroutines.CancellationException) throw e
                tvListStatus.text = "دریافت کانفیگ ناموفق بود — اتصال اینترنت را بررسی کنید"
            }
            // A superseded load (cancelled by an onResume refresh)
            // must not reset the flags/buttons the new load owns.
            if (loadToken === token) {
                loadToken = null
                loadJob = null
                inFlightIsp = null
                setButtonBusy(btnPingTest, false)
                setButtonBusy(btnUpdateServers, false)
                measuring = false
                btnPingTest.isEnabled = true
                btnUpdateServers.isEnabled = true
                loadingConfigs = false
            }
        }
    }

    // ------------------------------------------ app update / announcement
    //
    // The panel's settings card (minimum version, forced update,
    // download link, popup) arrives inside the encrypted configs
    // payload and is persisted by the orchestrator on every successful
    // sync (see AppUpdate.kt). Until 1.9.17 the app never read those
    // fields, so no user ever saw an update prompt. Rules:
    //  - Update gate first: running below the panel's latest_version
    //    (or min_required_version when latest is absent) with a
    //    download link set → update dialog. Below the minimum version
    //    with the forced toggle on, the dialog cannot be dismissed.
    //  - Otherwise the panel's popup is a plain announcement, shown
    //    once per unique content; it reappears when the text changes.
    //    When popupOnlyForOlderVersions is on, only users below the
    //    effective latest version see it.
    private fun maybeShowAppUpdate() {
        if (updateDialogShown || isFinishing || isDestroyed) return
        val info = VrayVpnOrchestrator.getInstance(applicationContext).cachedAppUpdateInfo()
        val current = currentVersionName() ?: return
        val gate = com.vray.vpn.network.isUpdateRequired(current, info)
        val forced = gate && com.vray.vpn.network.isForcedUpdate(current, info)
        if (!gate) {
            if (!com.vray.vpn.network.shouldShowPopup(current, info)) return
            if (prefs.getString("popup_shown_key", null) == info.popupKey) return
        }

        val titleText = if (gate) "به‌روزرسانی جدید" else info.popupTitle ?: "پیام"
        val messageText = if (gate) {
            if (info.forceUpdate)
                "نسخه‌ی تازه‌ای از Vray VPN منتشر شده و برای ادامه‌ی استفاده، به‌روزرسانی لازم است.\n\nنسخه‌ی فعلی شما: $current"
            else
                "نسخه‌ی تازه‌ای از Vray VPN منتشر شده است.\n\nنسخه‌ی فعلی شما: $current"
        } else {
            info.popupMessage ?: ""
        }
        val latest = com.vray.vpn.network.effectiveLatestVersion(info)

        runCatching {
            val dialog = android.app.Dialog(this)
            val ink = resources.getColor(R.color.ink, theme)
            val cardColor = resources.getColor(R.color.card_bg, theme)
            val lineColor = resources.getColor(R.color.line_light, theme)

            fun makeText(
                value: String,
                sizeSp: Float,
                color: Int,
                bold: Boolean = false
            ): android.widget.TextView =
                android.widget.TextView(this).apply {
                    text = value
                    textSize = sizeSp
                    setTextColor(color)
                    gravity = Gravity.START
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                    textDirection = View.TEXT_DIRECTION_RTL
                    if (bold) {
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    }
                }

            val card = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(26).toFloat()
                    setColor(cardColor)
                    setStroke(dp(1), lineColor)
                }
                clipToOutline = true
                elevation = dp(12).toFloat()
            }

            val header = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                setPadding(dp(20), dp(18), dp(20), dp(18))
                background = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(
                        Color.parseColor("#22081A"),
                        Color.parseColor("#571740"),
                        Color.parseColor("#E65100")
                    )
                )
            }
            val brandMark = makeText("V", 19f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(0x33FFFFFF)
                    setStroke(dp(1), 0x77FFFFFF)
                }
            }
            header.addView(
                brandMark,
                android.widget.LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                    marginEnd = dp(14)
                }
            )

            val brandCopy = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            brandCopy.addView(
                makeText("VRAY VPN", 15f, Color.WHITE, true),
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            brandCopy.addView(
                makeText(
                    if (forced) "به‌روزرسانی ضروری"
                    else if (gate) "نسخه تازه منتشر شده"
                    else "پیام و اطلاعیه",
                    12f,
                    0xE6FFFFFF.toInt()
                ),
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            header.addView(
                brandCopy,
                android.widget.LinearLayout.LayoutParams(
                    0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
            )
            card.addView(
                header,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val content = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                setPadding(dp(22), dp(20), dp(22), dp(22))
            }
            content.addView(
                makeText(titleText, 19f, ink, true),
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val versions = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            fun addVersionChip(label: String, version: String) {
                val chip = makeText("$label: $version", 11f, ink).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(10), 0, dp(10), 0)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(17).toFloat()
                        setColor(cardColor)
                        setStroke(dp(1), lineColor)
                    }
                }
                versions.addView(
                    chip,
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(34)
                    ).apply {
                        marginEnd = dp(8)
                    }
                )
            }
            addVersionChip("نسخه فعلی", current)
            latest?.let { addVersionChip("نسخه جدید", it) }
            content.addView(
                versions,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(13)
                }
            )

            val message = makeText(messageText, 14f, ink).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
            }
            content.addView(
                message,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(14)
                }
            )

            val positiveLabel = if (gate) {
                "دانلود و نصب"
            } else {
                "دانلود نسخه جدید".takeIf { info.storeUrl != null }
            }
            val negativeLabel = if (gate) {
                "بعداً".takeIf { !forced }
            } else {
                "باشه"
            }

            val actions = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            fun makeAction(label: String, primary: Boolean): android.widget.TextView =
                makeText(label, 14f, if (primary) Color.WHITE else ink, true).apply {
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    background = if (primary) {
                        android.graphics.drawable.GradientDrawable(
                            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                            intArrayOf(
                                Color.parseColor("#E65100"),
                                Color.parseColor("#FF8A3C")
                            )
                        ).apply {
                            cornerRadius = dp(16).toFloat()
                        }
                    } else {
                        android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(16).toFloat()
                            setColor(cardColor)
                            setStroke(dp(1), lineColor)
                        }
                    }
                    elevation = dp(2).toFloat()
                }

            if (positiveLabel != null && negativeLabel != null) {
                actions.addView(
                    makeAction(positiveLabel, true).apply {
                        setOnClickListener {
                            openStoreUrl(info.storeUrl)
                            if (!forced) dialog.dismiss()
                        }
                    },
                    android.widget.LinearLayout.LayoutParams(0, dp(50), 1f)
                )
                actions.addView(
                    View(this),
                    android.widget.LinearLayout.LayoutParams(dp(10), dp(1))
                )
                actions.addView(
                    makeAction(negativeLabel, false).apply {
                        setOnClickListener { dialog.dismiss() }
                    },
                    android.widget.LinearLayout.LayoutParams(0, dp(50), 1f)
                )
            } else if (positiveLabel != null) {
                actions.addView(
                    makeAction(positiveLabel, true).apply {
                        setOnClickListener {
                            openStoreUrl(info.storeUrl)
                            if (!forced) dialog.dismiss()
                        }
                    },
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(50)
                    )
                )
            } else if (negativeLabel != null) {
                actions.addView(
                    makeAction(negativeLabel, false).apply {
                        setOnClickListener { dialog.dismiss() }
                    },
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(50)
                    )
                )
            }
            content.addView(
                actions,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(20)
                }
            )
            card.addView(
                content,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            dialog.setContentView(card)
            dialog.setCancelable(!forced)
            dialog.setCanceledOnTouchOutside(!forced)
            dialog.show()
            dialog.window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                setLayout(
                    minOf(dp(420), this@MainActivity.resources.displayMetrics.widthPixels - dp(36)),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setDimAmount(0.62f)
                decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
            }

            updateDialogShown = true
            if (!gate) {
                prefs.edit().putString("popup_shown_key", info.popupKey).apply()
            }
        }
    }

    private fun currentVersionName(): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(
                packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            ).versionName
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        }
    }.getOrNull()

    private fun openStoreUrl(url: String?) {
        if (url.isNullOrBlank()) return
        val uri = android.net.Uri.parse(url.trim())
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return
        runCatching {
            startActivity(
                Intent(Intent.ACTION_VIEW, uri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure {
            Toast.makeText(this, "باز کردن لینک دانلود ممکن نشد", Toast.LENGTH_SHORT).show()
        }
    }

    /** Busy border for the Ping / Update buttons (owner 2026-11-09,
     *  rebuilt in 1.9.8): two gradient lines with a highlight
     *  travelling around the button's border via BusyBorderDrawable
     *  as the FOREGROUND — no overlay view, no layout impact. The
     *  button itself stays fully gradient in every state. */
    private fun setButtonBusy(button: Button, on: Boolean) {
        if (on) {
            busyAnimators[button]?.cancel()
            val drawable = com.vray.vpn.ui.BusyBorderDrawable(resources.displayMetrics.density)
            button.foreground = drawable
            val anim = android.animation.ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 1500
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { drawable.angle = it.animatedValue as Float }
                start()
            }
            busyAnimators = busyAnimators + (button to anim)
        } else {
            busyAnimators[button]?.cancel()
            busyAnimators = busyAnimators - button
            button.foreground = null
        }
    }

    // ------------------------------------------ sliding mode pill
    //
    // Geometry (GPT fix, 1.9.12): the selected chip's ACTUAL layout
    // rectangle, measured by walking its parent chain in modeTrack
    // coordinates, is the single source of truth; the pill is
    // positioned with FrameLayout margins (track padding subtracted
    // once, explicitly) — the earlier translation origin
    // double-counted the 5dp padding and shifted the pill by
    // exactly that much.
    //
    // Smoothness (GPT fix, 1.9.13): margins are written ONLY at
    // rest. During a slide the layout rectangle stays fixed and
    // only transforms move (translation = the RELATIVE delta
    // between the two chip rectangles — immune to the padding
    // bug — plus scale for differently-sized chips; with the
    // equal-weight chips scale stays exactly 1). At the end, ONE
    // commit writes the target rectangle into the layout and the
    // transforms are reset inside the layout-change callback, so
    // no frame ever shows a jump and no layout pass runs per
    // animation frame.

    private data class ModePillBounds(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int
    )

    private var modeChipViews: Map<String, TextView> = emptyMap()
    private var pillAnchored = false
    // 1.9.62 +10% mode-chip height boost (see buildChips): initial
    // pill anchoring waits until the boosted layout has settled.
    private var modeChipHeightBoostApplied = false
    private var modeChipHeightBoostSettled = false
    private var pillTrackSize = 0 to 0
    // The actual, untransformed layout rectangle of the pill.
    // Remains fixed throughout each animation.
    private var pillBaseBounds: ModePillBounds? = null
    private var pillSlideAnimator: android.animation.ValueAnimator? = null
    // 1.9.71: the pill slide and the chip size swap share one transition
    // (350 ms, easeOutQuint) so they move as a single motion instead of
    // the sizes snapping while only the pill glided.
    private var chipSizeAnimator: android.animation.ValueAnimator? = null
    private val modeTransitionDuration = 350L
    private fun modeTransitionInterpolator() =
        androidx.core.view.animation.PathInterpolatorCompat.create(0.22f, 1f, 0.36f, 1f)
    private var pendingPillLayoutListener: View.OnLayoutChangeListener? = null

    private fun clearPendingPillLayoutListener() {
        pendingPillLayoutListener?.let { modePill.removeOnLayoutChangeListener(it) }
        pendingPillLayoutListener = null
    }

    /** True only after the track, row and all three chips have
     *  completed layout with their final measured dimensions,
     *  including the settled 1.9.62 +10% mode-chip height boost. */
    private fun modeRowIsLaidOut(row: LinearLayout): Boolean {
        val contentWidth =
            modeTrack.width - modeTrack.paddingLeft - modeTrack.paddingRight
        if (modeTrack.width <= 0 || contentWidth <= 0 ||
            row.width != contentWidth || row.height <= 0 ||
            !modeChipHeightBoostSettled || row.childCount != 3
        ) {
            return false
        }
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            if (child.width <= 0 || child.height <= 0) return false
        }
        return true
    }

    /** Run [action] only once the chip row's layout is final —
     *  a plain post{} does not guarantee that. */
    private fun whenModeRowLaidOut(action: () -> Unit) {
        val row = findViewById<LinearLayout>(R.id.modeRow)
        if (modeRowIsLaidOut(row)) {
            action()
            return
        }
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                if (modeRowIsLaidOut(row)) {
                    row.removeOnLayoutChangeListener(this)
                    action()
                }
            }
        }
        row.addOnLayoutChangeListener(listener)
        row.requestLayout()
        modeTrack.requestLayout()
    }

    /** Initial anchor, called once after buildChips(). */
    private fun installInitialModePillAnchor() {
        whenModeRowLaidOut {
            // 1.9.62 elevations from the supplied drawables' comments,
            // route (b) code: attachBaseContext forces the saved
            // ui_night preference into the configuration, so this
            // follows that preference, not system dark mode.
            // Keep the pill below modeRow (15dp); day shadow is strengthened
            // while remaining below the chip row. Night remains at 14dp.
            val isNight =
                (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            // 1.9.73: the track is transparent now (reference mockup:
            // separate tiles, no visible track), so it casts no
            // shadow. The pill keeps its elevation (selected tile).
            modeTrack.elevation = 0f
            modePill.elevation = dp(if (isNight) 14 else 10).toFloat()
            anchorModePill()
        }
    }

    /** The chip's layout rectangle in modeTrack coordinates, by
     *  walking the actual parent chain. View.left/top already
     *  include parent padding and resolved (RTL) margins, so this
     *  needs no correction terms at all. */
    private fun modeChipBoundsInTrack(chip: View): ModePillBounds {
        var absoluteLeft = 0
        var absoluteTop = 0
        var node: View = chip
        while (node !== modeTrack) {
            val parent = node.parent as? View
                ?: throw IllegalStateException("Mode chip is not a descendant of modeTrack")
            absoluteLeft += node.left - parent.scrollX
            absoluteTop += node.top - parent.scrollY
            node = parent
        }
        return ModePillBounds(
            left = absoluteLeft,
            top = absoluteTop,
            width = chip.width,
            height = chip.height
        )
    }

    /** Establish an exact, untransformed layout rectangle for the
     *  pill (rest state). FrameLayout positions a LEFT|TOP child
     *  at padding + margin, so the track padding is subtracted
     *  here: pill.left = paddingLeft + (bounds.left -
     *  paddingLeft) = bounds.left, the chip's exact edge. */
    @android.annotation.SuppressLint("RtlHardcoded")
    private fun applyModePillBounds(bounds: ModePillBounds) {
        clearPendingPillLayoutListener()
        val params =
            modePill.layoutParams as android.widget.FrameLayout.LayoutParams
        params.gravity = android.view.Gravity.LEFT or android.view.Gravity.TOP
        params.width = bounds.width
        params.height = bounds.height
        params.leftMargin = bounds.left - modeTrack.paddingLeft
        params.topMargin = bounds.top - modeTrack.paddingTop
        params.rightMargin = 0
        params.bottomMargin = 0
        // Transforms pivot around the top-left corner.
        modePill.pivotX = 0f
        modePill.pivotY = 0f
        // An anchor is always an untransformed, exact rectangle.
        modePill.translationX = 0f
        modePill.translationY = 0f
        modePill.scaleX = 1f
        modePill.scaleY = 1f
        modePill.layoutParams = params
        modePill.visibility = View.VISIBLE
        pillBaseBounds = bounds
    }

    /** Hand-off at the end of a slide: write the destination
     *  rectangle into the layout ONCE, keeping the final transform
     *  (which already renders the pill exactly there) until
     *  FrameLayout applies the new rectangle; the transforms are
     *  then reset inside the layout-change callback, before the
     *  next draw — so no frame shows a jump. */
    @android.annotation.SuppressLint("RtlHardcoded")
    private fun commitModePillBoundsAfterTransform(bounds: ModePillBounds) {
        clearPendingPillLayoutListener()
        val params =
            modePill.layoutParams as android.widget.FrameLayout.LayoutParams
        params.gravity = android.view.Gravity.LEFT or android.view.Gravity.TOP
        params.width = bounds.width
        params.height = bounds.height
        params.leftMargin = bounds.left - modeTrack.paddingLeft
        params.topMargin = bounds.top - modeTrack.paddingTop
        params.rightMargin = 0
        params.bottomMargin = 0
        val alreadyAtTarget =
            modePill.left == bounds.left && modePill.top == bounds.top &&
                modePill.width == bounds.width && modePill.height == bounds.height
        if (alreadyAtTarget) {
            modePill.translationX = 0f
            modePill.translationY = 0f
            modePill.scaleX = 1f
            modePill.scaleY = 1f
            pillBaseBounds = bounds
            return
        }
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                val correctLayout =
                    left == bounds.left && top == bounds.top &&
                        right - left == bounds.width && bottom - top == bounds.height
                if (!correctLayout) return
                modePill.removeOnLayoutChangeListener(this)
                if (pendingPillLayoutListener === this) pendingPillLayoutListener = null
                modePill.translationX = 0f
                modePill.translationY = 0f
                modePill.scaleX = 1f
                modePill.scaleY = 1f
                pillBaseBounds = bounds
            }
        }
        pendingPillLayoutListener = listener
        modePill.addOnLayoutChangeListener(listener)
        // Exactly ONE layout-params update, at completion.
        modePill.layoutParams = params
    }

    /** One-time initial anchor + mode→chip mapping. */
    private fun anchorModePill() {
        val row = findViewById<LinearLayout>(R.id.modeRow)
        if (!modeRowIsLaidOut(row)) return
        val values = listOf(MODE_SMART, MODE_REGION, MODE_MANUAL)
        val chips = mutableMapOf<String, TextView>()
        for (i in values.indices) {
            val chip = row.getChildAt(i) as? TextView ?: return
            if (chip.width <= 0 || chip.height <= 0) return
            chips[values[i]] = chip
        }
        modeChipViews = chips
        val selected = modeChipViews[mode] ?: modeChipViews[MODE_SMART] ?: return
        applyModePillBounds(modeChipBoundsInTrack(selected))
        pillAnchored = true
        pillTrackSize = modeTrack.width to modeTrack.height
    }

    /** Re-anchor only on a REAL track size change (rotation). */
    private fun reanchorPillIfTrackResized() {
        if (!pillAnchored) return
        val size = modeTrack.width to modeTrack.height
        if (size.first == 0 || size == pillTrackSize) return
        pillSlideAnimator?.cancel()
        clearPendingPillLayoutListener()
        whenModeRowLaidOut { anchorModePill() }
    }

    /** Slide the pill to [targetMode]. During the slide ONLY
     *  transform properties change (GPU-composited, no layout);
     *  the layout rectangle is rebased once at the end by
     *  commitModePillBoundsAfterTransform. Interrupting a slide
     *  starts the next one from the currently displayed
     *  transform. 300 ms, PathInterpolator(0.2, 0.8, 0.2, 1). */
    /** 1.9.71: animate the mode chips' text/icon/padding swap with the
     *  same transition as the pill slide, so the sizes glide instead of
     *  snapping while the pill moves. Colours, typeface and shadow swap
     *  instantly (set in the click loop). Reduced motion snaps, as
     *  before. A re-tap cancels the in-flight animation and restarts
     *  from the CURRENT values, so rapid taps never jump. Chip
     *  rectangles do not move (fixed 105dp height, equal widths), so
     *  the pill target computed by slideModePill stays valid through
     *  the animation. 1.9.72 (Neon geometry): text 14<->12sp, TOP
     *  padding 10<->14dp (bottom fixed 10dp); 1.9.73: the icon is
     *  a frosted BADGE (TOP drawable, index 1), 48<->40dp, and is
     *  re-applied after setBounds, per Neon's fix. */
    private fun animateModeChipSizes(row: LinearLayout) {
        chipSizeAnimator?.cancel()
        chipSizeAnimator = null
        val density = resources.displayMetrics.density
        // Font scaling is nonlinear on API 34+. Interpolate the actual pixel sizes.
        fun textPx(sp: Float) = android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics
        )
        class ChipSize(
            val view: TextView,
            val icon: android.graphics.drawable.Drawable?,
            val fromTextPx: Float, val toTextPx: Float,
            val fromTopPadDp: Float, val toTopPadDp: Float,
            val fromIconDp: Float, val toIconDp: Float
        )
        val plans = (0 until row.childCount).mapNotNull { i ->
            val c = row.getChildAt(i) as? TextView ?: return@mapNotNull null
            val sel = c.isSelected
            val drawable = c.compoundDrawablesRelative.getOrNull(1)
            val fromIcon =
                if (drawable != null) drawable.bounds.width() / density
                else if (sel) 48f else 40f
            ChipSize(
                c,
                drawable,
                c.textSize, textPx(if (sel) 14f else 12f),
                c.paddingTop / density, if (sel) 10f else 14f,
                fromIcon, if (sel) 48f else 40f
            )
        }
        fun apply(p: ChipSize, f: Float) {
            val textPx = p.fromTextPx + (p.toTextPx - p.fromTextPx) * f
            val topPadDp = p.fromTopPadDp + (p.toTopPadDp - p.fromTopPadDp) * f
            val iconDp = p.fromIconDp + (p.toIconDp - p.fromIconDp) * f
            p.view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textPx)
            p.view.setPadding(
                p.view.paddingLeft, (topPadDp * density).toInt(),
                p.view.paddingRight, dp(10)
            )
            val drawable = p.icon
            val iconPx = (iconDp * density).toInt()
            if (drawable != null && (drawable.bounds.width() != iconPx || drawable.bounds.height() != iconPx)) {
                drawable.setBounds(0, 0, iconPx, iconPx)
                p.view.setCompoundDrawablesRelative(null, drawable, null, null)
            }
        }
        if (reducedMotion()) {
            plans.forEach { apply(it, 1f) }
            return
        }
        val animator = android.animation.ValueAnimator.ofFloat(0f, 1f)
        animator.duration = modeTransitionDuration
        animator.interpolator = modeTransitionInterpolator()
        animator.addUpdateListener { animation ->
            val f = animation.animatedValue as Float
            plans.forEach { apply(it, f) }
        }
        animator.addListener(object : android.animation.AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: android.animation.Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (!cancelled) plans.forEach { apply(it, 1f) }
                if (chipSizeAnimator === animation) chipSizeAnimator = null
            }
        })
        chipSizeAnimator = animator
        animator.start()
    }

    private fun slideModePill(targetMode: String, animate: Boolean) {
        if (!pillAnchored) anchorModePill()
        if (!pillAnchored) return
        val target = modeChipViews[targetMode] ?: return
        if (target.width <= 0 || target.height <= 0) return
        val targetBounds = modeChipBoundsInTrack(target)
        pillSlideAnimator?.cancel()
        clearPendingPillLayoutListener()
        val baseBounds = pillBaseBounds ?: run {
            applyModePillBounds(targetBounds)
            return
        }
        modePill.pivotX = 0f
        modePill.pivotY = 0f
        // RELATIVE deltas between two rectangles in the same
        // coordinate space — padding cannot be double-counted.
        val targetTranslationX = (targetBounds.left - baseBounds.left).toFloat()
        val targetTranslationY = (targetBounds.top - baseBounds.top).toFloat()
        val targetScaleX = targetBounds.width.toFloat() / baseBounds.width.toFloat()
        val targetScaleY = targetBounds.height.toFloat() / baseBounds.height.toFloat()
        val startTranslationX = modePill.translationX
        val startTranslationY = modePill.translationY
        val startScaleX = modePill.scaleX
        val startScaleY = modePill.scaleY
        if (!animate || reducedMotion()) {
            modePill.translationX = targetTranslationX
            modePill.translationY = targetTranslationY
            modePill.scaleX = targetScaleX
            modePill.scaleY = targetScaleY
            commitModePillBoundsAfterTransform(targetBounds)
            return
        }
        val animator = android.animation.ValueAnimator.ofFloat(0f, 1f)
        animator.duration = modeTransitionDuration
        animator.interpolator = modeTransitionInterpolator()
        animator.addUpdateListener { animation ->
            val f = animation.animatedValue as Float
            modePill.translationX =
                startTranslationX + (targetTranslationX - startTranslationX) * f
            modePill.translationY =
                startTranslationY + (targetTranslationY - startTranslationY) * f
            modePill.scaleX = startScaleX + (targetScaleX - startScaleX) * f
            modePill.scaleY = startScaleY + (targetScaleY - startScaleY) * f
        }
        animator.addListener(object : android.animation.AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: android.animation.Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (!cancelled) {
                    // Exact final transform values (no float residue),
                    // then the one-time layout rebase.
                    modePill.translationX = targetTranslationX
                    modePill.translationY = targetTranslationY
                    modePill.scaleX = targetScaleX
                    modePill.scaleY = targetScaleY
                    commitModePillBoundsAfterTransform(targetBounds)
                }
                if (pillSlideAnimator === animation) pillSlideAnimator = null
            }
        })
        pillSlideAnimator = animator
        animator.start()
    }

    // ------------------------------------------------- power animation
    // The power button's animation set comes from the owner's own v5
    // HTML design file (applied 2026-11-09 at his word): connecting =
    // rotating comet ring (1.05 s linear) + the button's slow inhale
    // (scale .97↔1, 1.3 s); connected = spring pop (scale .9→1,
    // overshoot ~1.5) + twin halo rings expanding/fading on a 2.8 s
    // cycle offset by half; a one-shot burst on the connect moment.
    // Enter animations use easeOut; nothing loops except halo/comet/
    // inhale, and every loop is stopped on state change (no leaks).
    private fun startComet() {
        cometRing.visibility = View.VISIBLE
        cometAnimator?.cancel()
        cometAnimator = android.animation.ObjectAnimator.ofFloat(cometRing, View.ROTATION, 0f, 360f).apply {
            duration = 1050
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            start()
        }
        powerBtn.animate().scaleX(0.97f).scaleY(0.97f)
            .setDuration(650)
            .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
            .withEndAction { inhaleLoop() }
            .start()
    }

    private fun inhaleLoop() {
        if (!connecting) return
        powerBtn.animate().scaleX(1f).scaleY(1f)
            .setDuration(650)
            .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
            .withEndAction {
                if (connecting) {
                    powerBtn.animate().scaleX(0.97f).scaleY(0.97f)
                        .setDuration(650)
                        .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
                        .withEndAction { inhaleLoop() }
                        .start()
                }
            }
            .start()
    }

    private fun stopComet() {
        cometAnimator?.cancel(); cometAnimator = null
        cometRing.visibility = View.GONE
        cometRing.rotation = 0f
        powerBtn.animate().cancel()
        powerBtn.scaleX = 1f; powerBtn.scaleY = 1f
    }

    private fun haloLoop(ring: View, startDelay: Long) {
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2800
            this.startDelay = startDelay
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                ring.scaleX = 1f + 0.24f * t
                ring.scaleY = 1f + 0.24f * t
                ring.alpha = 0.85f * (1f - t)
            }
            start()
        }
        haloAnimators = haloAnimators + anim
    }

    private fun startHalos(burst: Boolean) {
        stopHalos()
        haloRing.visibility = View.VISIBLE
        haloRing2.visibility = View.VISIBLE
        if (burst) {
            // One-shot connect burst: a single fast expand before the
            // calm loop takes over (v5: burst 1.2 s easeOut, once).
            val b = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1200
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener {
                    val t = it.animatedValue as Float
                    haloRing.scaleX = 1f + 0.45f * t
                    haloRing.scaleY = 1f + 0.45f * t
                    haloRing.alpha = 0.9f * (1f - t)
                }
                start()
            }
            haloAnimators = haloAnimators + b
            haloLoop(haloRing, 1250)
            haloLoop(haloRing2, 1250 + 1400)
        } else {
            haloLoop(haloRing, 0)
            haloLoop(haloRing2, 1400)
        }
    }

    private fun stopHalos() {
        haloAnimators.forEach { it.cancel() }
        haloAnimators = emptyList()
        // Reset alpha & scale so a delayed halo ring never sits frozen at
        // alpha=1.0 while waiting for its startDelay on the next connect.
        haloRing.alpha = 0f
        haloRing.scaleX = 1f
        haloRing.scaleY = 1f
        haloRing.visibility = View.GONE
        haloRing2.alpha = 0f
        haloRing2.scaleX = 1f
        haloRing2.scaleY = 1f
        haloRing2.visibility = View.GONE
    }

    /** One-shot spring pop on the connect moment (v5: pop .75 s,
     *  spring ease, overshoot). */
    private fun popPower() {
        powerBtn.animate().cancel()
        powerBtn.scaleX = 0.9f; powerBtn.scaleY = 0.9f
        powerBtn.animate().scaleX(1f).scaleY(1f)
            .setDuration(750)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.5f))
            .start()
    }

    // ------------------------------------- mode / selection animation
    // Design: ChatGPT (Thinking) spec, 2026-11-09, reviewed against
    // the Emil Kowalski skills before applying. Adjustments made in
    // review: spring tensions toned down (2.5/3.0 read as sloppy on
    // small elements — chips/badges now 1.7/2.2), the ping pill
    // returns with a plain ease-out instead of an overshoot (tiny
    // views wobble), stagger animations run on at most the first 10
    // cards (animating 40 large cards with hardware layers risks the
    // 60 fps budget), and a card's own press-settle IS its selection
    // spring — no second competing scale animation. Transform+alpha
    // only; vertical motion only (RTL-neutral); worst case ~320 ms.
    private var selectedCardView: View? = null
    // A swap now accepts a completion callback: the fade-in
    // waits until the incremental list build has finished.
    private var pendingModeSwitch: ((() -> Unit) -> Unit)? = null
    private var modeSwitchAnimator: android.animation.ValueAnimator? = null
    // Incremental list-build state (GPT patch, 1.9.16): bumped by
    // every render; posted frame callbacks of a superseded build
    // check their captured generation and attach nothing.
    private var modeListBuildGeneration = 0
    private var modeListBuildInProgress = false
    private var modeListLayoutSuppressed = false
    // A pending animation completion a superseding build inherits.
    private var modeListBuildCompletion: (() -> Unit)? = null

    private fun reducedMotion(): Boolean =
        android.provider.Settings.Global.getFloat(
            contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) == 0f

    /** Immediate press feedback: the view reacts to the finger, not
     *  to the click. Down shrinks fast (easeIn side), release settles
     *  back with a subtle spring. Returns false so clicks still fire. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachPressFeedback(view: View, settleOvershoot: Float, pressScale: Float) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(pressScale).scaleY(pressScale)
                        .setDuration(90)
                        .setInterpolator(android.view.animation.AccelerateInterpolator())
                        .withLayer()
                        .start()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f)
                        .setDuration(180)
                        .setInterpolator(android.view.animation.OvershootInterpolator(settleOvershoot))
                        .withLayer()
                        .start()
                }
            }
            false
        }
    }

    /** Mode-switch transition (GPT smoothness rework, 1.9.13;
     *  asynchronous-swap form, 1.9.16): the swap now takes a
     *  completion callback, because building the new list is
     *  incremental (see renderModeSection) — the fade-in must not
     *  start until the builder reports the list complete and laid
     *  out. Structure otherwise unchanged: ONE ValueAnimator clock
     *  per phase drives list + title + hint + the staggered first
     *  cards; 100 ms fade-out (accelerate, -8dp), 200 ms fade-in
     *  (decelerate), cards 140 ms staggered min(i,6)×12 ms, each to
     *  its OWN resting alpha. Cases: a tap during fade-out applies
     *  the already-pending swap (shipped behavior), a tap during
     *  the incremental build re-swaps immediately (the list is
     *  already invisible), reduced motion swaps without fades. */
    private fun animateModeSwitch(swap: ((() -> Unit) -> Unit)) {
        val density = resources.displayMetrics.density
        val listDecelerate = android.view.animation.DecelerateInterpolator(2f)
        val textDecelerate = android.view.animation.DecelerateInterpolator()
        val cardDecelerate = android.view.animation.DecelerateInterpolator()

        fun restoreEverything() {
            modeList.alpha = 1f
            modeList.translationY = 0f
            tvListTitle.alpha = 1f
            tvModeHint.alpha = 1f
            for (i in 0 until modeList.childCount) {
                val child = modeList.getChildAt(i)
                // A child still at 0 was mid-stagger when the swap
                // was interrupted — restore it; any other value is
                // a resting alpha (dead cards rest at 0.55) and is
                // left exactly as it is.
                if (child.alpha == 0f) child.alpha = 1f
                child.translationY = 0f
            }
        }

        fun startFadeIn() {
            val staggerCount = minOf(modeList.childCount, 10)
            val staggerViews = ArrayList<View>(staggerCount)
            val restingAlphas = FloatArray(staggerCount)
            for (i in 0 until staggerCount) {
                val child = modeList.getChildAt(i)
                staggerViews.add(child)
                restingAlphas[i] = child.alpha
                child.alpha = 0f
                child.translationY = 8f * density
            }
            modeList.alpha = 0f
            modeList.translationY = 12f * density
            tvListTitle.alpha = 0f
            tvModeHint.alpha = 0f
            val lastCardEnd = if (staggerCount > 0) {
                minOf(staggerCount - 1, 6) * 12L + 140L
            } else {
                0L
            }
            val totalDuration = maxOf(200L, lastCardEnd)
            val animator = android.animation.ValueAnimator.ofFloat(0f, totalDuration.toFloat())
            animator.duration = totalDuration
            // Linear master clock; each element applies its own
            // original easing curve to its slice of the timeline.
            animator.interpolator = android.view.animation.LinearInterpolator()
            animator.addUpdateListener { animation ->
                val elapsed = animation.animatedValue as Float
                val listInput = (elapsed / 200f).coerceIn(0f, 1f)
                val listProgress = listDecelerate.getInterpolation(listInput)
                modeList.alpha = listProgress
                modeList.translationY = 12f * density * (1f - listProgress)
                val textProgress = textDecelerate.getInterpolation(listInput)
                tvListTitle.alpha = textProgress
                tvModeHint.alpha = textProgress
                for (i in staggerViews.indices) {
                    val child = staggerViews[i]
                    val startDelay = minOf(i, 6) * 12f
                    val childInput = ((elapsed - startDelay) / 140f).coerceIn(0f, 1f)
                    val childProgress = cardDecelerate.getInterpolation(childInput)
                    child.alpha = restingAlphas[i] * childProgress
                    child.translationY = 8f * density * (1f - childProgress)
                }
            }
            animator.addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!cancelled) {
                        modeList.alpha = 1f
                        modeList.translationY = 0f
                        tvListTitle.alpha = 1f
                        tvModeHint.alpha = 1f
                        for (i in staggerViews.indices) {
                            staggerViews[i].alpha = restingAlphas[i]
                            staggerViews[i].translationY = 0f
                        }
                    }
                    if (modeSwitchAnimator === animation) modeSwitchAnimator = null
                }
            })
            modeSwitchAnimator = animator
            animator.start()
        }

        // Case 1: a previous fade-out owns a pending selection —
        // shipped behavior: apply THAT swap immediately (the new
        // tap's swap is not queued), restoring everything when the
        // asynchronous build completes.
        val previousPending = pendingModeSwitch
        if (previousPending != null) {
            modeSwitchAnimator?.cancel()
            modeSwitchAnimator = null
            modeList.animate().cancel()
            tvListTitle.animate().cancel()
            tvModeHint.animate().cancel()
            pendingModeSwitch = null
            // Invalidate any unfinished list construction.
            modeListBuildGeneration++
            // Run the NEW swap, not the previous pending one: the
            // chip handler has already slid the pill to the newest
            // tab, so applying the old swap desynced the list
            // content from the pill position on a fast third tap.
            swap {
                restoreEverything()
            }
            return
        }

        // Case 2: a selection arrives while the incremental build
        // is underway. The list is already invisible, so no second
        // fade-out: swap now; the new render invalidates the old
        // builder by generation.
        if (modeListBuildInProgress) {
            modeSwitchAnimator?.cancel()
            modeSwitchAnimator = null
            modeList.animate().cancel()
            tvListTitle.animate().cancel()
            tvModeHint.animate().cancel()
            pendingModeSwitch = null
            modeList.alpha = 0f
            tvListTitle.alpha = 0f
            tvModeHint.alpha = 0f
            swap {
                startFadeIn()
            }
            return
        }

        // Case 3: reduced motion — swap instantly, restore on
        // build completion.
        if (reducedMotion()) {
            modeSwitchAnimator?.cancel()
            modeSwitchAnimator = null
            modeList.animate().cancel()
            tvListTitle.animate().cancel()
            tvModeHint.animate().cancel()
            pendingModeSwitch = null
            swap {
                restoreEverything()
            }
            return
        }

        // Case 4: the ordinary animated transition.
        modeSwitchAnimator?.cancel()
        modeSwitchAnimator = null
        modeList.animate().cancel()
        tvListTitle.animate().cancel()
        tvModeHint.animate().cancel()
        pendingModeSwitch = swap
        val startListAlpha = modeList.alpha
        val startListY = modeList.translationY
        val startTitleAlpha = tvListTitle.alpha
        val startHintAlpha = tvModeHint.alpha
        val fadeOut = android.animation.ValueAnimator.ofFloat(0f, 1f)
        fadeOut.duration = 100L
        fadeOut.interpolator = android.view.animation.AccelerateInterpolator()
        fadeOut.addUpdateListener { animation ->
            val f = animation.animatedValue as Float
            val remaining = 1f - f
            modeList.alpha = startListAlpha * remaining
            modeList.translationY = startListY + (-8f * density - startListY) * f
            tvListTitle.alpha = startTitleAlpha * remaining
            tvModeHint.alpha = startHintAlpha * remaining
        }
        fadeOut.addListener(object : android.animation.AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: android.animation.Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (cancelled) {
                    if (modeSwitchAnimator === animation) modeSwitchAnimator = null
                    return
                }
                val pending = pendingModeSwitch
                if (pending == null) {
                    if (modeSwitchAnimator === animation) modeSwitchAnimator = null
                    return
                }
                pendingModeSwitch = null
                // The entrance starts only after the incremental
                // builder reports completion.
                pending {
                    startFadeIn()
                }
                if (modeSwitchAnimator === animation) modeSwitchAnimator = null
            }
        })
        modeSwitchAnimator = fadeOut
        fadeOut.start()
    }

    /** In-place selection: the old card resets instantly (the eye
     *  follows only the new card), the new card's highlight swaps in
     *  at once (its press-settle spring, attached at build time, is
     *  the motion), its ping pill pulses once, and the «بهترین» badge
     *  pops — first selection of that card only. */
    private fun applySelection(card: View, isBestCard: Boolean) {
        selectedCardView?.let { prev ->
            if (prev !== card) {
                prev.animate().cancel()
                prev.scaleX = 1f; prev.scaleY = 1f
                prev.translationY = 0f
                prev.setBackgroundResource(R.drawable.bg_card)
            }
        }
        selectedCardView = card
        card.setBackgroundResource(R.drawable.bg_card_selected)
        if (reducedMotion()) return
        val pill = card.findViewById<TextView>(R.id.tvPing)
        if (pill.visibility == View.VISIBLE) {
            pill.animate().cancel()
            pill.animate()
                .scaleX(1.12f).scaleY(1.12f)
                .setStartDelay(60)
                .setDuration(110)
                .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
                .withLayer()
                .withEndAction {
                    pill.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(160)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .withLayer()
                        .start()
                }
                .start()
        }
        if (isBestCard) {
            val badge = card.findViewById<TextView>(R.id.tvBest)
            if (badge.visibility == View.VISIBLE && badge.tag != true) {
                badge.tag = true
                badge.scaleX = 0.5f; badge.scaleY = 0.5f; badge.alpha = 0f
                badge.animate()
                    .scaleX(1f).scaleY(1f).alpha(1f)
                    .setStartDelay(70)
                    .setDuration(220)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.2f))
                    .withLayer()
                    .start()
            }
        }
    }

    private var powerSubGeneration = 0

    private fun setPowerSubImmediate(text: String) {
        powerSubGeneration++
        tvPowerSub.animate().withEndAction(null).cancel()
        tvPowerSub.alpha = 1f
        tvPowerSub.text = text
    }

    /** Short crossfade for the power subtitle when its text changes
     *  through a selection (cancel-safe). */
    private fun crossfadePowerSub(newText: String) {
        if (reducedMotion()) { setPowerSubImmediate(newText); return }
        val gen = ++powerSubGeneration
        tvPowerSub.animate().withEndAction(null).cancel()
        tvPowerSub.animate()
            .alpha(0f)
            .setDuration(70)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withLayer()
            .withEndAction {
                if (gen != powerSubGeneration) return@withEndAction
                tvPowerSub.text = newText
                tvPowerSub.animate()
                    .alpha(1f)
                    .setDuration(120)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .withLayer()
                    .start()
            }
            .start()
    }

    // --------------------------------------------------------- mode section
    /** Renders the current mode's list INCREMENTALLY (GPT patch,
     *  1.9.16): the render*List functions now only prepare card
     *  FACTORIES (closures capturing data — no Views), and the
     *  cards are inflated/bound/attached in bounded batches of
     *  ~4 ms per frame via postOnAnimation. The old behavior built
     *  all ~31 manual cards in ONE uninterrupted UI-thread burst
     *  inside the swap, which is the frame spike behind the
     *  mode-switch lag. A generation token makes every build
     *  cancellable: a newer render (mode switch, data refresh)
     *  invalidates the old builder, whose posted callbacks then
     *  attach nothing. [onComplete] fires once, at pre-draw of the
     *  finished list; a superseding direct refresh (onComplete =
     *  null) INHERITS a pending completion (modeListBuildCompletion)
     *  so a mode switch's fade-in can never be stranded by a data
     *  refresh landing mid-build. Direct calls (loadConfigs) hide
     *  the list during construction and restore its alpha at
     *  pre-draw — same visible result as before, without the spike. */
    private fun renderModeSection(onComplete: (() -> Unit)? = null) {
        // Cancel every previous build.
        val generation = ++modeListBuildGeneration
        val completion = onComplete ?: modeListBuildCompletion
        modeListBuildCompletion = completion
        modeListBuildInProgress = false
        // Release layout suppression owned by a superseded build.
        if (modeListLayoutSuppressed) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                modeList.suppressLayout(false)
            }
            modeListLayoutSuppressed = false
        }
        // Direct refresh: hide the list while it is rebuilt. The
        // resting alpha is ALWAYS 1f — reading modeList.alpha here
        // could capture the 0f of a still-hidden superseded build
        // and restore the finished list to invisible.
        val restingListAlpha = 1f
        if (onComplete == null) {
            modeList.alpha = 0f
        }
        // Cancel animations belonging to the old card views and
        // reset their transforms before detaching them.
        for (i in 0 until modeList.childCount) {
            val child = modeList.getChildAt(i)
            child.animate().cancel()
            child.translationY = 0f
            child.translationX = 0f
            child.scaleX = 1f
            child.scaleY = 1f
        }
        selectedCardView = null
        // Prepare the factories BEFORE detaching anything: these
        // closures capture data, not Views.
        findViewById<View>(R.id.manualTools).visibility = if (mode == MODE_MANUAL) View.VISIBLE else View.GONE
        if (mode != MODE_MANUAL) {
            searchJob?.cancel()
            if (query.hasFocus()) {
                query.clearFocus()
                getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(query.windowToken, 0)
            }
        }
        showListTop()
        val factories: List<() -> View> = when (mode) {
            MODE_REGION -> renderRegionList()
            MODE_MANUAL -> renderManualList()
            else -> renderSmartSummary()
        }
        modeList.removeAllViews()
        // API 29+: hold layout suppression across ALL batches, so
        // attaching cards one by one never re-measures the list.
        val canSuppressLayout =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
        if (canSuppressLayout) {
            modeList.suppressLayout(true)
            modeListLayoutSuppressed = true
        }
        modeListBuildInProgress = true
        var index = 0

        fun finishBuild() {
            if (generation != modeListBuildGeneration) return
            modeListBuildInProgress = false
            if (modeListLayoutSuppressed) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    modeList.suppressLayout(false)
                }
                modeListLayoutSuppressed = false
            }
            modeList.requestLayout()
            // Fade-in (or the alpha restore) must not run against
            // unmeasured cards: deliver completion at pre-draw.
            val observer = modeList.viewTreeObserver
            if (observer.isAlive) {
                val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        modeList.viewTreeObserver.removeOnPreDrawListener(this)
                        if (generation != modeListBuildGeneration) return true
                        modeListBuildCompletion = null
                        showListTop()
                        if (completion != null) {
                            completion()
                        } else {
                            modeList.alpha = restingListAlpha
                        }
                        return true
                    }
                }
                observer.addOnPreDrawListener(listener)
            } else {
                modeList.post {
                    if (generation != modeListBuildGeneration) return@post
                    modeListBuildCompletion = null
                    if (completion != null) {
                        completion()
                    } else {
                        modeList.alpha = restingListAlpha
                    }
                }
            }
        }

        fun buildNextFrame() {
            if (generation != modeListBuildGeneration) return
            val frameStart = android.os.SystemClock.elapsedRealtimeNanos()
            var createdAtLeastOne = false
            // ~4 ms of construction per frame, but always at least
            // one card, so a single expensive card cannot stall
            // the whole build.
            while (index < factories.size) {
                val card = factories[index]()
                modeList.addView(card)
                index++
                createdAtLeastOne = true
                val elapsed = android.os.SystemClock.elapsedRealtimeNanos() - frameStart
                if (createdAtLeastOne && elapsed >= 4_000_000L) break
            }
            if (generation != modeListBuildGeneration) return
            if (index >= factories.size) {
                finishBuild()
            } else {
                modeList.postOnAnimation { buildNextFrame() }
            }
        }

        if (factories.isEmpty()) {
            finishBuild()
        } else {
            // Start on the next animation frame rather than
            // inflating the first card synchronously in the tap.
            modeList.postOnAnimation { buildNextFrame() }
        }
    }

    private fun emptyText(text: String): TextView = TextView(this).apply {
        this.text = text
        typeface = androidx.core.content.res.ResourcesCompat.getFont(
            this@MainActivity, R.font.vazirmatn
        )
        setTextColor(getColor(R.color.ink_muted))
        textSize = 12f
    }

    private fun isSmartWarpEnabled(): Boolean =
        warpCardEnabled() &&
            getSharedPreferences("ui_prefs", MODE_PRIVATE)
                .getBoolean(SMART_WARP_ENABLED_KEY, false)

    private fun smartWarpPreferenceFactory(): () -> View = {
        val context = this
        val enabled = warpCardEnabled()
        var checked = enabled && getSharedPreferences(
            "ui_prefs",
            MODE_PRIVATE
        ).getBoolean(SMART_WARP_ENABLED_KEY, false)

        // Custom row in the app's own style: rounded card, orange
        // check box right next to its label (the stock CheckBox put
        // the text a screen away in RTL).
        val box = TextView(context).apply {
            gravity = android.view.Gravity.CENTER
            textSize = 13f
            typeface = androidx.core.content.res.ResourcesCompat.getFont(
                context, R.font.vazirmatn
            )
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(24), dp(24))
        }
        val label = TextView(context).apply {
            text = "WARP در حالت هوشمند"
            textSize = 13f
            typeface = androidx.core.content.res.ResourcesCompat.getFont(
                context, R.font.vazirmatn
            )
            setTextColor(getColor(R.color.ink))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) }
        }
        fun renderBox() {
            box.text = if (checked) "✓" else ""
            box.setTextColor(android.graphics.Color.WHITE)
            box.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(7).toFloat()
                if (checked) {
                    colors = intArrayOf(
                        getColor(R.color.orange_3),
                        getColor(R.color.orange)
                    )
                    orientation =
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR
                } else {
                    setColor(getColor(R.color.card_bg))
                    setStroke(dp(2), getColor(R.color.ink_muted))
                }
            }
        }
        renderBox()

        android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(getColor(R.color.card_bg))
            }
            alpha = if (enabled) 1f else 0.45f
            isEnabled = enabled
            addView(box)
            addView(label)
            setOnClickListener {
                if (!enabled) return@setOnClickListener
                checked = !checked
                renderBox()
                getSharedPreferences("ui_prefs", MODE_PRIVATE)
                    .edit()
                    .putBoolean(SMART_WARP_ENABLED_KEY, checked)
                    .apply()
            }
        }
    }

    private fun renderSmartSummary(): List<() -> View> {
        tvListTitle.text = "سریع‌ترین سرور"
        tvModeHint.text = "سرور با کمترین پینگ از بین همه کانفیگ‌ها به‌صورت خودکار انتخاب می‌شود."
        val factories = mutableListOf<() -> View>()
        if (warpCardEnabled()) {
            factories += smartWarpPreferenceFactory()
        }
        val measured = measuredNodes
        if (allNodes.isEmpty()) {
            factories += { emptyText("در حال دریافت کانفیگ‌ها…") }
            return factories
        }
        if (measured == null) {
            factories += {
                emptyText("برای دیدن سریع‌ترین سرور «تست پینگ» را بزنید — یا مستقیم متصل شوید، انتخاب خودکار انجام می‌شود.")
            }
            return factories
        }
        // Chains are never the smart pick (smartOk is always false);
        // the summary card is a single-config display only.
        val best = measured.firstOrNull { !it.isChain && PingPolicy.isAlive(it.measuredDelayMs) }
        if (best == null) {
            factories += { emptyText("در آخرین تست، هیچ سروری پاسخ نداد.") }
            return factories
        }
        // Same presentation as before: the shipped code did NOT
        // mark this card selected (no bg, no selectedCardView) —
        // GPT's draft added selectedCardView; removed to preserve
        // applySelection's previous-card bookkeeping exactly.
        factories += {
            serverCard(best, bestPing = best.measuredDelayMs, isBest = true)
        }
        return factories
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun regionPinPrefKey(poolKey: String) = "pref_region_node_$poolKey"

    private fun pinnedNodeIdForPool(poolKey: String): String? =
        prefs.getString(regionPinPrefKey(poolKey), null)

    private fun isChainId(id: String?): Boolean =
        id?.startsWith("chain:") == true

    private fun isLocalChainId(id: String?): Boolean =
        id?.startsWith("chain:local:") == true

    private fun isQuickHopId(id: String?): Boolean =
        id?.startsWith("chain:quick:") == true

    private fun regionPrevPinPrefKey(poolKey: String) =
        "pref_region_prev_node_$poolKey"

    private fun poolNodesForKey(poolKey: String): List<VpnNode> {
        val source = measuredNodes ?: allNodes.ifEmpty {
            VrayVpnOrchestrator.getInstance(applicationContext)
                .cachedNodesOrNull().orEmpty()
        }
        if (poolKey == POOL_KEY_HOPS) {
            return hopsNodesForDisplay(source)
        }
        if (poolKey == ServerLibrary.FAVORITES) return ServerLibrary.members(source, library.favorites)
        val category = ServerCategories.findById(poolKey)
        return if (category != null) {
            ServerCategories.matchingNodes(category, source)
        } else {
            source.filter { !it.isChain && it.countryCode.equals(poolKey, true) }
        }
    }

    private fun resolvedPinnedNode(
        poolKey: String,
        poolNodes: List<VpnNode>
    ): VpnNode? {
        val pinnedId = pinnedNodeIdForPool(poolKey) ?: return null
        return poolNodes.firstOrNull { it.id == pinnedId }
    }

    /**
     * Panel chains in payload order. Manual chains live in the same
     * hops pool but are ordered separately (newest first).
     */
    private fun orderedChainNodes(source: List<VpnNode>): List<VpnNode> {
        val inSource = source.filter {
            it.isChain && !isLocalChainId(it.id) && !isQuickHopId(it.id)
        }
        if (inSource.isEmpty()) return emptyList()
        val payloadOrder = allNodes
            .filter { it.isChain && !isLocalChainId(it.id) && !isQuickHopId(it.id) }
            .map { it.id }
        if (payloadOrder.isEmpty()) return inSource
        val remaining = inSource.associateByTo(linkedMapOf()) { it.id }
        val ordered = payloadOrder.mapNotNullTo(mutableListOf()) { remaining.remove(it) }
        ordered.addAll(remaining.values)
        return ordered
    }

    private fun manualChainRecords(): List<LocalChainSpec> =
        LocalChainStore(applicationContext).load()

    /**
     * After a manual chain is saved/edited/deleted, rebuild the node
     * lists from the payload cache so the change is visible at once
     * and survives re-entry (the stored record alone never reached
     * allNodes/measuredNodes, so chains looked unsaved).
     */
    private fun refreshManualChainNodes() {
        val orchestrator = VrayVpnOrchestrator.getInstance(applicationContext)
        orchestrator.clearLoadedConfigSession()
        // A pending sweep may still carry an old path with the same id.
        activeSweep.set(null)
        val fresh = orchestrator.cachedNodesOrNull().orEmpty()
        if (allNodes.isNotEmpty()) allNodes = mergeLocalChains(allNodes, fresh)
        measuredNodes?.let { measuredNodes = mergeLocalChains(it, fresh) }
    }

    /** Built manual-chain nodes from [source], newest record first. */
    private fun manualChainNodes(
        source: List<VpnNode>,
        records: List<LocalChainSpec> = manualChainRecords()
    ): List<VpnNode> {
        val byId = source.asSequence().filter { isLocalChainId(it.id) }.associateBy { it.id }
        return records.mapNotNull { byId["chain:local:${it.id}"] }
    }

    private fun hopsNodesForDisplay(source: List<VpnNode>): List<VpnNode> =
        orderedChainNodes(source) + manualChainNodes(source)

    /**
     * One-time upgrade migration: chain pins used to live under the
     * exit country's pool key. Move them to the hops pool and restore
     * each country's previous single pin. Idempotent.
     */
    private fun migrateCountryChainPinsToHops() {
        if (hopPinMigrationDone) return
        hopPinMigrationDone = true

        val editor = prefs.edit()
        val currentRegion = prefs.getString("pref_region", null)
        var migratedSelected = false

        prefs.all.keys
            .filter { it.startsWith("pref_region_node_") }
            .forEach { pinKey ->
                val countryKey = pinKey.removePrefix("pref_region_node_")
                if (countryKey == POOL_KEY_HOPS) return@forEach
                val pinnedId = prefs.getString(pinKey, null) ?: return@forEach
                if (!isChainId(pinnedId)) return@forEach

                if (currentRegion == countryKey) {
                    migratedSelected = true
                    editor.putString("pref_region", POOL_KEY_HOPS)
                    editor.putString(regionPinPrefKey(POOL_KEY_HOPS), pinnedId)
                }
                val previousKey = regionPrevPinPrefKey(countryKey)
                val previousId = prefs.getString(previousKey, null)
                val validPrevious = previousId != null &&
                    !isChainId(previousId) &&
                    allNodes.any {
                        !it.isChain && it.id == previousId &&
                            it.countryCode.equals(countryKey, true)
                    }
                if (validPrevious) editor.putString(pinKey, previousId)
                else editor.remove(pinKey)
                editor.remove(previousKey)
            }
        editor.apply()
        if (migratedSelected) selectedRegion = POOL_KEY_HOPS
    }

    private fun restoreManualChainFallback(display: List<VpnNode>) {
        val selected = manualNodeId ?: return
        if (!isChainId(selected) || display.any { it.id == selected }) return
        val previousId = prefs.getString("manual_prev_node_id", null)
        prefs.edit().remove("manual_prev_node_id").apply()
        if (previousId != null && display.any { it.id == previousId }) {
            manualNodeId = previousId
            prefs.edit().putString("manual_node_id", previousId).apply()
        }
    }

    private fun hopCountryPath(node: VpnNode, source: List<VpnNode>): String {
        if (node.chainHopIds.isEmpty()) return node.protocol
        return node.chainHopIds.mapIndexed { index, hopId ->
            val hop = source.firstOrNull { it.id == hopId }
            if (hop == null) {
                val manual = node.chainHopFlags.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() }
                if (manual != null) "$manual —" else "—"
            } else {
                val flag = VrayVpnOrchestrator.effectiveChainHopFlag(
                    node.chainHopFlags, index, CountryUi.flagEmoji(hop.countryCode)
                )
                "$flag ${CountryUi.nameFa(hop.countryCode)}"
            }
        }.joinToString(" ← ")
    }

    private fun showQuickHopExitPickerDialog() {
        val eligible = allNodes
            .filter { it.chainHopEligible && !it.isChain }
            .distinctBy { it.id }

        if (eligible.isEmpty()) {
            showError("هیچ سرور واجد شرایطی برای مقصد هاپ سریع وجود ندارد")
            return
        }

        val store = LocalChainStore(applicationContext)
        val lastExitId = store.getQuickHopExitId()
        val lastExit = eligible.firstOrNull { it.id == lastExitId }
        val palette = dialogPalette()

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(14), dp(8), dp(14), dp(12))
        }

        var dialog: android.app.AlertDialog? = null

        fun chooseExit(node: VpnNode) {
            dialog?.dismiss()
            useQuickExit(node)
        }

        if (lastExit != null) {
            addHopPickerSectionHeader(root, palette, "مقصد قبلی", isFirst = true)
            addHopPickerNodeRow(
                container = root,
                palette = palette,
                node = lastExit,
                isLastExit = true,
                showFlag = true,
                onClick = { chooseExit(lastExit) }
            )
            if (eligible.any { it.id != lastExit.id }) {
                addDialogDivider(root, palette.divider, horizontalMarginDp = 6, verticalMarginDp = 8)
            }
        }

        val groups = eligible
            .groupBy { it.countryCode.uppercase(java.util.Locale.ROOT) }
            .toSortedMap(compareBy(String.CASE_INSENSITIVE_ORDER) { CountryUi.nameFa(it) })

        var isFirstSection = true
        groups.forEach { (country, nodes) ->
            val visibleNodes = nodes
                .filter { it.id != lastExit?.id }
                .sortedBy { normalizeDialogPingMs(chainPingMs(it)) ?: Long.MAX_VALUE }
            if (visibleNodes.isEmpty()) return@forEach

            addHopPickerSectionHeader(
                container = root,
                palette = palette,
                title = "${CountryUi.flagEmoji(country)}  ${CountryUi.nameFa(country)}",
                isFirst = isFirstSection
            )
            isFirstSection = false

            visibleNodes.forEachIndexed { index, node ->
                addHopPickerNodeRow(
                    container = root,
                    palette = palette,
                    node = node,
                    onClick = { chooseExit(node) }
                )
                if (index < visibleNodes.lastIndex) {
                    addDialogDivider(root, palette.divider, horizontalMarginDp = 10)
                }
            }
        }

        dialog = showStyledDialog(
            title = "انتخاب مقصد هاپ سریع",
            contentView = root,
            palette = palette,
            scrollable = true,
            negativeText = "انصراف"
        )
    }

    private fun showManualHopEditorDialog(existing: LocalChainSpec?) {
        val eligible = allNodes
            .filter { it.chainHopEligible && !it.isChain }
            .distinctBy { it.id }

        if (eligible.size < 2) {
            showError("برای ساخت هاپ دستی حداقل دو سرور واجد شرایط لازم است")
            return
        }

        val store = LocalChainStore(applicationContext)
        val slots: MutableList<String?> = (existing?.configIds ?: emptyList())
            .take(5)
            .map { it as String? }
            .toMutableList()
            .ifEmpty { mutableListOf(null, null) }

        while (slots.size < 2) slots.add(null)

        val nameField = android.widget.EditText(this).apply {
            hint = "نام دلخواه (اختیاری)"
            textSize = 14f
            setText(existing?.takeIf { it.customName }?.name.orEmpty())
            filters = arrayOf(android.text.InputFilter.LengthFilter(LocalChainStore.MAX_NAME_LENGTH))
            typeface = androidx.core.content.res.ResourcesCompat.getFont(
                this@MainActivity,
                R.font.vazirmatn
            )
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = android.view.Gravity.RIGHT
            setSingleLine(true)
        }

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }

        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }

        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(if (existing == null) "ساخت هاپ دستی" else "ویرایش هاپ دستی")
            .setView(scroll)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره", null)
            .create()

        val ink = getColor(R.color.ink)
        val muted = getColor(R.color.ink_muted)
        val font = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.vazirmatn)

        fun selectedNodes(): List<VpnNode>? {
            val ids = slots.filterNotNull()
            if (ids.size != slots.size || ids.size < 2 || ids.distinct().size != ids.size) {
                return null
            }
            val byId = eligible.associateBy { it.id }
            return ids.map { byId[it] ?: return null }
        }

        fun refreshSaveEnabled() {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                ?.isEnabled = selectedNodes() != null
        }

        fun addText(
            parent: android.widget.LinearLayout,
            text: String,
            color: Int = ink,
            bold: Boolean = false
        ) {
            parent.addView(android.widget.TextView(this).apply {
                this.text = text
                textSize = 13f
                setTextColor(color)
                typeface = if (bold) {
                    android.graphics.Typeface.create(font, android.graphics.Typeface.BOLD)
                } else {
                    font
                }
                gravity = android.view.Gravity.RIGHT or android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(7), dp(4), dp(7))
            })
        }

        var pickerDialog: android.app.AlertDialog? = null
        lateinit var renderEditor: () -> Unit

        fun showSlotPicker(slotIndex: Int) {
            val pickerRoot = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }
            val pickerScroll = android.widget.ScrollView(this).apply {
                isFillViewport = true
                addView(pickerRoot)
            }

            val palette = dialogPalette()
            pickerRoot.removeAllViews()
            pickerRoot.setPadding(dp(14), dp(8), dp(14), dp(12))

            val alreadyChosen = slots.filterNotNull().toSet()
            val currentSlotNodeId = slots.getOrNull(slotIndex)
            val groups = eligible
                .groupBy { it.countryCode.uppercase(java.util.Locale.ROOT) }
                .toSortedMap(compareBy(String.CASE_INSENSITIVE_ORDER) { CountryUi.nameFa(it) })

            var isFirstSection = true
            groups.forEach { (country, nodes) ->
                val sortedNodes = nodes.sortedBy {
                    normalizeDialogPingMs(chainPingMs(it)) ?: Long.MAX_VALUE
                }
                if (sortedNodes.isEmpty()) return@forEach

                addHopPickerSectionHeader(
                    container = pickerRoot,
                    palette = palette,
                    title = "${CountryUi.flagEmoji(country)}  ${CountryUi.nameFa(country)}",
                    isFirst = isFirstSection
                )
                isFirstSection = false

                sortedNodes.forEachIndexed { index, node ->
                    val isAlreadyChosen = node.id in alreadyChosen &&
                        currentSlotNodeId != node.id
                    val isCurrentSlot = currentSlotNodeId == node.id

                    addHopPickerNodeRow(
                        container = pickerRoot,
                        palette = palette,
                        node = node,
                        disabled = isAlreadyChosen,
                        selected = isCurrentSlot,
                        onClick = {
                            slots[slotIndex] = node.id
                            pickerDialog?.dismiss()
                            renderEditor()
                        }
                    )
                    if (index < sortedNodes.lastIndex) {
                        addDialogDivider(pickerRoot, palette.divider, horizontalMarginDp = 10)
                    }
                }
            }

            pickerDialog = showStyledDialog(
                title = "انتخاب سرور هاپ",
                contentView = pickerRoot,
                palette = palette,
                scrollable = true,
                negativeText = "انصراف"
            )
        }

        renderEditor = {
            root.removeAllViews()

            addText(root, "مسیر از مبدأ به مقصد ساخته می‌شود.", muted)

            slots.forEachIndexed { index, nodeId ->
                val node = nodeId?.let { id -> eligible.firstOrNull { it.id == id } }
                val slotBox = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    layoutDirection = View.LAYOUT_DIRECTION_RTL
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                }

                addText(
                    slotBox,
                    when {
                        index == 0 -> "مبدأ"
                        index == slots.lastIndex -> "مقصد"
                        else -> "هاپ میانی ${index}"
                    },
                    muted,
                    true
                )

                val choose = android.widget.TextView(this).apply {
                    text = node?.let {
                        "${CountryUi.flagEmoji(it.countryCode)}  ${it.name}" +
                            (chainPingMs(it)?.let { ping -> " • ${ping} ms" } ?: "")
                    } ?: "برای انتخاب سرور لمس کنید"
                    textSize = 14f
                    setTextColor(ink)
                    typeface = font
                    gravity = android.view.Gravity.RIGHT or android.view.Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(12), dp(10), dp(12))
                    setBackgroundResource(android.R.drawable.list_selector_background)
                    setOnClickListener { showSlotPicker(index) }
                }
                slotBox.addView(choose)

                if (index > 0) {
                    val controls = android.widget.LinearLayout(this).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        layoutDirection = View.LAYOUT_DIRECTION_RTL
                    }

                    fun control(label: String, action: () -> Unit) {
                        controls.addView(android.widget.TextView(this).apply {
                            text = label
                            textSize = 12f
                            setTextColor(ink)
                            typeface = font
                            setPadding(dp(10), dp(7), dp(10), dp(7))
                            setOnClickListener { action() }
                        })
                    }

                    control("↑") {
                        val previous = slots[index - 1]
                        slots[index - 1] = slots[index]
                        slots[index] = previous
                        renderEditor()
                    }
                    control("↓") {
                        if (index < slots.lastIndex) {
                            val next = slots[index + 1]
                            slots[index + 1] = slots[index]
                            slots[index] = next
                            renderEditor()
                        }
                    }

                    if (index < slots.lastIndex && slots.size > 2) {
                        control("حذف") {
                            slots.removeAt(index)
                            renderEditor()
                        }
                    }

                    slotBox.addView(controls)
                }

                root.addView(slotBox)
            }

            if (slots.size < 5) {
                root.addView(android.widget.TextView(this).apply {
                    text = "+ افزودن هاپ میانی"
                    textSize = 14f
                    setTextColor(ink)
                    typeface = font
                    gravity = android.view.Gravity.RIGHT
                    setPadding(dp(10), dp(12), dp(10), dp(12))
                    setOnClickListener {
                        slots.add(slots.lastIndex, null)
                        renderEditor()
                    }
                })
            }

            addText(root, "نام دلخواه", muted, true)
            if (nameField.parent is android.view.ViewGroup) {
                (nameField.parent as android.view.ViewGroup).removeView(nameField)
            }
            root.addView(nameField)
            refreshSaveEnabled()
        }

        renderEditor()

        dialog.setOnShowListener {
            dialog.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL

            val saveButton = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            saveButton.typeface = font
            saveButton.isEnabled = selectedNodes() != null
            saveButton.setOnClickListener {
                val chosen = selectedNodes() ?: return@setOnClickListener
                val customName = nameField.text?.toString()?.trim().orEmpty()
                val finalName = if (customName.isNotBlank()) {
                    customName.take(LocalChainStore.MAX_NAME_LENGTH)
                } else {
                    uniqueManualHopName(
                        countryNames = chosen.map { CountryUi.nameFa(it.countryCode) },
                        existingNames = store.load()
                            .filter { it.id != existing?.id }
                            .map { it.name },
                        maxLength = LocalChainStore.MAX_NAME_LENGTH
                    )
                }

                store.upsert(
                    LocalChainSpec(
                        id = existing?.id ?: LocalChainStore.newId(),
                        name = finalName,
                        customName = customName.isNotBlank(),
                        configIds = chosen.map { it.id },
                        createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                        hopSnapshots = chosen.map {
                            LocalChainSpec.HopSnapshot(
                                id = it.id,
                                name = it.name,
                                country = it.countryCode
                            )
                        }
                    )
                )

                dialog.dismiss()
                refreshManualChainNodes()
                renderModeSection()

                if (existing != null &&
                    pinnedNodeIdForPool(POOL_KEY_HOPS) == "chain:local:${existing.id}" &&
                    (connected || connecting)
                ) {
                    startConnect()
                }
            }
        }

        dialog.show()
        dialog.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun showManualChainDetails(record: LocalChainSpec) {
        val lines = mutableListOf<String>()
        lines += "نام زنجیره: ${record.name}"
        lines += "تعداد هاپ: ${record.configIds.size}"
        lines += "مسیر — ورودی ← خروجی:"
        record.configIds.forEachIndexed { index, hopId ->
            val role = when (index) {
                0 -> "ورودی"
                record.configIds.lastIndex -> "خروجی"
                else -> "میانی"
            }
            val snap = record.hopSnapshots.getOrNull(index)
            val live = allNodes.firstOrNull { it.id == hopId }
            lines += when {
                live != null ->
                    "${index + 1}. $role — ${CountryUi.flagEmoji(live.countryCode)} " +
                        "${live.name} • ${CountryUi.nameFa(live.countryCode)} • ${live.protocol}"
                snap != null ->
                    "${index + 1}. $role — هاپ ناموجود در فهرست فعلی " +
                        "(${CountryUi.flagEmoji(snap.country)} ${snap.name})"
                else ->
                    "${index + 1}. $role — هاپ ناموجود در فهرست فعلی (شناسه: $hopId)"
            }
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(record.name)
            .setMessage(lines.joinToString("\n"))
            .setNegativeButton("حذف") { _, _ ->
                android.app.AlertDialog.Builder(this)
                    .setTitle("حذف هاپ دستی")
                    .setMessage("«${record.name}» حذف شود؟ این عملیات قابل بازگشت نیست.")
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("حذف") { _, _ ->
                        val pinId = "chain:local:${record.id}"
                        val wasPinned = pinnedNodeIdForPool(POOL_KEY_HOPS) == pinId
                        val wasActive = selectedRegion == POOL_KEY_HOPS &&
                            wasPinned && (connected || connecting)
                        LocalChainStore(applicationContext).delete(record.id)
                        refreshManualChainNodes()
                        if (wasPinned) {
                            prefs.edit().remove(regionPinPrefKey(POOL_KEY_HOPS)).apply()
                        }
                        if (wasActive) disconnect()
                        renderModeSection()
                    }
                    .show()
            }
            .setPositiveButton("باشه", null)
            .setNeutralButton("ویرایش") { _, _ -> showManualHopEditorDialog(record) }
            .show()
    }

    private fun quickHopExitFromPin(pinId: String?): VpnNode? {
        if (!isQuickHopId(pinId)) return null
        val exitId = pinId!!.removePrefix("chain:quick:")
        return allNodes.firstOrNull { !it.isChain && it.id == exitId }
    }

    private fun chainPingMs(node: VpnNode): Long? =
        measuredNodes?.firstOrNull { it.id == node.id }?.measuredDelayMs
            ?: activeSweep.get()?.delays?.get(node.id)

    private fun hopsGroupFactory(): (() -> View)? {
        val singles = allNodes.count { !it.isChain && it.chainHopEligible }
        val panelChains = orderedChainNodes(allNodes)
        if (singles < 2 && panelChains.isEmpty()) return null
        val records = manualChainRecords()
        val displayNodes = panelChains + manualChainNodes(allNodes, records)
        val totalChains = panelChains.size + records.size
        val bestPing = displayNodes.mapNotNull { chainPingMs(it) }
            .filter { PingPolicy.isAlive(it) }.minOrNull()

        return {
            val wrapper = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val card = LayoutInflater.from(this).inflate(R.layout.item_server, wrapper, false)
            card.tag = regionCardTag(POOL_KEY_HOPS)
            bindEmojiFlag(card, "🔗")
            card.findViewById<TextView>(R.id.tvName).text = "هاپ"
            card.findViewById<TextView>(R.id.tvProto).text =
                if (totalChains > 0) {
                    "$totalChains زنجیره • ${bestPing?.let { "$it ms" } ?: "—"}"
                } else {
                    "هاپ سریع یا ساخت هاپ دستی"
                }
            card.findViewById<TextView>(R.id.tvPing).visibility = View.GONE
            card.findViewById<TextView>(R.id.tvBest).visibility = View.GONE

            val pinId = pinnedNodeIdForPool(POOL_KEY_HOPS)
            val pinnedNode = displayNodes.firstOrNull { it.id == pinId }
            val quickExit = quickHopExitFromPin(pinId)
            val tvPinned = card.findViewById<TextView>(R.id.tvPinnedServer)
            when {
                pinnedNode != null -> {
                    tvPinned.text = "هاپ انتخابی: ${pinnedNode.name}"
                    tvPinned.visibility = View.VISIBLE
                }
                quickExit != null -> {
                    tvPinned.text = "هاپ سریع: مبدا خودکار ← " +
                        "${CountryUi.flagEmoji(quickExit.countryCode)} ${quickExit.name}"
                    tvPinned.visibility = View.VISIBLE
                }
                else -> tvPinned.visibility = View.GONE
            }

            val btnDropdown = card.findViewById<LinearLayout>(R.id.btnDropdown)
            btnDropdown.visibility = View.VISIBLE
            card.findViewById<TextView>(R.id.tvDropdownLabel).text = "زنجیره‌ها"
            val arrow = card.findViewById<TextView>(R.id.tvDropdownArrow)
            val dropdown = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                tag = regionDropdownTag(POOL_KEY_HOPS)
                setPaddingRelative(dp(14), dp(2), 0, dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            if (selectedRegion == POOL_KEY_HOPS) {
                card.setBackgroundResource(R.drawable.bg_card_selected)
                selectedCardView = card
            }
            val expanded = expandedPoolKey == POOL_KEY_HOPS
            (card.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = if (expanded) dp(4) else dp(9)
                card.layoutParams = lp
            }
            if (expanded) {
                arrow.rotation = 180f
                dropdown.visibility = View.VISIBLE
                populateHopsDropdown(dropdown, card)
            } else {
                arrow.rotation = 0f
                dropdown.visibility = View.GONE
            }

            attachPressFeedback(btnDropdown, settleOvershoot = 1.6f, pressScale = 0.94f)
            btnDropdown.setOnClickListener {
                togglePoolDropdown(POOL_KEY_HOPS, false, card, dropdown, arrow)
            }
            // Header tap expands/collapses only; it never connects.
            attachPressFeedback(card, settleOvershoot = 1.7f, pressScale = 0.97f)
            card.setOnClickListener {
                togglePoolDropdown(POOL_KEY_HOPS, false, card, dropdown, arrow)
            }

            wrapper.addView(card)
            wrapper.addView(dropdown)
            wrapper
        }
    }

    private fun populateHopsDropdown(
        dropdownContainer: LinearLayout,
        card: View
    ) {
        dropdownContainer.removeAllViews()
        val records = manualChainRecords()
        val panelChains = orderedChainNodes(allNodes)
        val localById = manualChainNodes(allNodes, records).associateBy { it.id }
        val pinId = pinnedNodeIdForPool(POOL_KEY_HOPS)
        val quickExit = quickHopExitFromPin(pinId)
        if (isQuickHopId(pinId) && quickExit == null) {
            // Saved quick-hop exit vanished: drop the stale pin, never
            // silently switch to another exit.
            prefs.edit().remove(regionPinPrefKey(POOL_KEY_HOPS)).apply()
        }

        fun collapse() {
            collapsePoolDropdown(
                card, dropdownContainer,
                card.findViewById(R.id.tvDropdownArrow)
            )
            expandedPoolKey = null
        }

        fun selectChain(node: VpnNode) {
            if (pinId == node.id && selectedRegion == POOL_KEY_HOPS) {
                showChainDetails(node)
                return
            }
            selectedRegion = POOL_KEY_HOPS
            prefs.edit()
                .putString("conn_mode", MODE_REGION)
                .putString("pref_region", POOL_KEY_HOPS)
                .putString(regionPinPrefKey(POOL_KEY_HOPS), node.id)
                .apply()
            card.findViewById<TextView>(R.id.tvPinnedServer).apply {
                text = "هاپ انتخابی: ${node.name}"
                visibility = View.VISIBLE
            }
            applySelection(card, isBestCard = false)
            collapse()
            if (connected || connecting) startConnect()
            else crossfadePowerSub(defaultModeSub())
        }

        fun addRow(
            emoji: String,
            title: String,
            subtitle: String,
            badge: String? = null,
            pingMs: Long? = null,
            selected: Boolean = false,
            greyed: Boolean = false,
            onClick: () -> Unit
        ): View {
            val row = LayoutInflater.from(this)
                .inflate(R.layout.item_server, dropdownContainer, false)
            bindEmojiFlag(row, emoji)
            row.findViewById<TextView>(R.id.tvName).text = title
            row.findViewById<TextView>(R.id.tvProto).apply {
                text = subtitle
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            row.findViewById<TextView>(R.id.tvPing).text = when {
                pingMs != null && PingPolicy.isAlive(pingMs) -> "$pingMs ms"
                pingMs != null -> "Timeout"
                else -> "—"
            }
            row.findViewById<TextView>(R.id.tvBest).apply {
                text = badge.orEmpty()
                visibility = if (badge != null) View.VISIBLE else View.GONE
            }
            row.findViewById<View>(R.id.btnDropdown).visibility = View.GONE
            row.findViewById<View>(R.id.tvPinnedServer).visibility = View.GONE
            styleDropdownSubRow(row, selected)
            if (greyed || (pingMs != null && !PingPolicy.isAlive(pingMs))) {
                row.alpha = 0.55f
            }
            attachPressFeedback(row, settleOvershoot = 1.6f, pressScale = 0.98f)
            row.setOnClickListener { onClick() }
            dropdownContainer.addView(row)
            return row
        }

        addRow(
            emoji = "⚡",
            title = "حالت هاپ سریع",
            subtitle = quickExit?.let {
                "مبدا هوشمند ← ${CountryUi.flagEmoji(it.countryCode)} ${it.name}"
            } ?: "مبدا هوشمند ← مقصد انتخابی شما",
            selected = isQuickHopId(pinId) && selectedRegion == POOL_KEY_HOPS
        ) { showQuickHopExitPickerDialog() }

        panelChains.forEach { node ->
            addRow(
                emoji = "🔗",
                title = node.name,
                subtitle = hopCountryPath(node, allNodes),
                badge = "${node.chainHopIds.size} هاپ",
                pingMs = chainPingMs(node),
                selected = pinId == node.id && selectedRegion == POOL_KEY_HOPS
            ) { selectChain(node) }
                .setOnLongClickListener { showChainDetails(node); true }
        }

        records.forEach { record ->
            val id = "chain:local:${record.id}"
            val node = localById[id]
            val row = addRow(
                emoji = "🔗",
                title = record.name,
                subtitle = if (node != null) {
                    hopCountryPath(node, allNodes)
                } else {
                    "غیرفعال — یکی از سرورهای مسیر در دسترس نیست"
                },
                badge = "دستی • ${record.configIds.size} هاپ",
                pingMs = node?.let { chainPingMs(it) },
                selected = pinId == id && selectedRegion == POOL_KEY_HOPS,
                greyed = node == null
            ) {
                if (node != null) selectChain(node)
                else showManualChainDetails(record)
            }
            row.setOnLongClickListener { showManualChainDetails(record); true }
            row.findViewById<View>(R.id.btnDropdown).apply {
                visibility = View.VISIBLE
                findViewById<TextView>(R.id.tvDropdownLabel).text = "⋯"
                findViewById<TextView>(R.id.tvDropdownArrow).visibility = View.GONE
                setOnClickListener { showManualChainDetails(record) }
            }
        }

        addRow(
            emoji = "➕",
            title = "ساخت هاپ دستی",
            subtitle = "ترکیب ۲ تا ۵ سرور دلخواه"
        ) { showManualHopEditorDialog(null) }
    }

    private fun showChainDetails(node: VpnNode) {
        val byId = HashMap<String, VpnNode>()
        allNodes.forEach { byId[it.id] = it }
        measuredNodes?.forEach { byId[it.id] = it }
        val lines = mutableListOf<String>()
        lines += "نام زنجیره: ${node.name}"
        lines += "تعداد هاپ: ${node.chainHopIds.size}"
        lines += "مسیر — ورودی ← خروجی:"
        if (node.chainHopIds.isEmpty()) {
            lines += "هاپی برای این زنجیره ثبت نشده است."
        }
        node.chainHopIds.forEachIndexed { index, hopId ->
            val role = when (index) {
                0 -> "ورودی"
                node.chainHopIds.lastIndex -> "خروجی"
                else -> "میانی"
            }
            val hop = byId[hopId]
            lines += if (hop == null) {
                "${index + 1}. $role — هاپ ناموجود در فهرست فعلی (شناسه: $hopId)"
            } else {
                val flag = VrayVpnOrchestrator.effectiveChainHopFlag(
                    node.chainHopFlags, index, CountryUi.flagEmoji(hop.countryCode)
                )
                "${index + 1}. $role — $flag ${hop.name} • ${CountryUi.nameFa(hop.countryCode)} • ${hop.protocol}"
            }
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(node.name)
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton("باشه", null)
            .show()
    }

    /** WARP is shown only when the panel enables it AND this ABI
     *  actually shipped libaether.so. Absent binary = feature hidden,
     *  never a crash (same rule as PattNG's omitted x86 target). */
    private fun warpCardEnabled(): Boolean {
        val orchestrator = VrayVpnOrchestrator.getInstance(applicationContext)
        if (!orchestrator.cachedWarpSettings().enabled) return false
        return com.vray.vpn.service.AetherCoreManager.isBinaryBundled(this)
    }

    private fun isWarpSelected(): Boolean =
        mode == MODE_REGION && selectedRegion == MODE_WARP

    private fun showWarpDetails() {
        val orchestrator = VrayVpnOrchestrator.getInstance(applicationContext)
        val lastGood = orchestrator.cachedWarpLastGood()
        val delay = orchestrator.cachedWarpLastDelayMs()
        val palette = dialogPalette()

        val body = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(14), dp(18), dp(16))
        }

        val infoCard = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(palette.surfaceTint)
                setStroke(dp(1), palette.divider)
            }
            setPadding(dp(14), dp(4), dp(14), dp(4))
        }

        val rows = listOf(
            Triple("موتور", "Cloudflare WARP • MASQUE (Aether)", true),
            Triple(
                "پوشش",
                if (lastGood?.transport == "h2") "MASQUE روی HTTP/2" else "MASQUE روی HTTP/3",
                false
            ),
            Triple("نقطه پایانی آخر", lastGood?.endpoint ?: "—", lastGood?.endpoint != null),
            Triple(
                "آخرین تأیید داده",
                if (delay > 0) "$delay ms" else "هنوز وصل نشده",
                delay > 0
            )
        )

        rows.forEachIndexed { index, (label, value, ltrValue) ->
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                setPadding(0, dp(10), 0, dp(10))
            }
            row.addView(
                android.widget.TextView(this).apply {
                    text = label
                    setTextColor(palette.muted)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = palette.font
                    gravity = android.view.Gravity.RIGHT
                    textDirection = View.TEXT_DIRECTION_RTL
                },
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            row.addView(
                android.widget.TextView(this).apply {
                    text = value
                    setTextColor(palette.ink)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = palette.font
                    gravity = android.view.Gravity.RIGHT
                    textDirection = if (ltrValue) View.TEXT_DIRECTION_LTR else View.TEXT_DIRECTION_RTL
                    setPadding(0, dp(3), 0, 0)
                },
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            infoCard.addView(
                row,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            if (index < rows.lastIndex) {
                addDialogDivider(infoCard, palette.divider, horizontalMarginDp = 0)
            }
        }

        body.addView(
            infoCard,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val noteBox = android.widget.TextView(this).apply {
            text = "در حالت هوشمند، پینگ‌سوییپ یا فیل‌اور خودکار وارد نمی‌شود؛ فقط با انتخاب دستی وصل می‌شود."
            setTextColor(palette.muted)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = palette.font
            gravity = android.view.Gravity.RIGHT
            textDirection = View.TEXT_DIRECTION_RTL
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(dialogColorAlpha(palette.accent, if (palette.isNight) 0x16 else 0x0E))
                setStroke(dp(1), dialogColorAlpha(palette.accent, if (palette.isNight) 0x3A else 0x2A))
            }
        }
        body.addView(
            noteBox,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        )

        showStyledDialog(
            title = "WARP",
            contentView = body,
            palette = palette,
            scrollable = true,
            positiveText = "باشه"
        )
    }

    private class DialogPalette(
        val isNight: Boolean,
        val cardBg: Int,
        val ink: Int,
        val muted: Int,
        val accent: Int,
        val accentFill: Int,
        val accentOnFill: Int,
        val border: Int,
        val divider: Int,
        val surfaceTint: Int,
        val ripple: Int,
        val font: android.graphics.Typeface?
    )

    private fun dialogColorAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

    private fun normalizeDialogPingMs(rawMs: Long?): Long? =
        rawMs?.takeIf { it > 0L }

    private fun dialogPalette(): DialogPalette {
        val isNight = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val cardBg = getColor(R.color.card_bg)
        val ink = getColor(R.color.ink)
        val muted = getColor(R.color.ink_muted)
        val accent = if (isNight) 0xFFFF8A3C.toInt() else 0xFFE65100.toInt()
        val accentFill = 0xFFE65100.toInt()
        val accentOnFill = 0xFFFBF3E4.toInt()
        val border = dialogColorAlpha(muted, if (isNight) 0x45 else 0x33)
        val divider = dialogColorAlpha(muted, if (isNight) 0x2B else 0x22)
        val surfaceTint = if (isNight) {
            dialogColorAlpha(ink, 0x0C)
        } else {
            dialogColorAlpha(muted, 0x0F)
        }
        val ripple = dialogColorAlpha(accent, if (isNight) 0x33 else 0x24)
        val font = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.vazirmatn)
        return DialogPalette(
            isNight = isNight,
            cardBg = cardBg,
            ink = ink,
            muted = muted,
            accent = accent,
            accentFill = accentFill,
            accentOnFill = accentOnFill,
            border = border,
            divider = divider,
            surfaceTint = surfaceTint,
            ripple = ripple,
            font = font
        )
    }

    private fun dialogRippleDrawable(
        fillColor: Int,
        rippleColor: Int,
        radiusDp: Int,
        strokeColor: Int = 0,
        strokeWidthDp: Int = 0
    ): android.graphics.drawable.Drawable {
        val radius = dp(radiusDp).toFloat()
        val content = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fillColor)
            if (strokeWidthDp > 0 && strokeColor != 0) {
                setStroke(dp(strokeWidthDp), strokeColor)
            }
        }
        val mask = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(android.graphics.Color.WHITE)
        }
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(rippleColor),
            content,
            mask
        )
    }

    private fun applyStyledDialogWindow(
        dialog: android.app.AlertDialog,
        cardContainer: View
    ) {
        val win = dialog.window ?: return
        win.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
        )
        win.decorView.setPadding(0, 0, 0, 0)
        win.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        var parent = cardContainer.parent
        while (parent is View) {
            parent.setPadding(0, 0, 0, 0)
            if (parent !== win.decorView) {
                parent.background = null
            }
            parent = parent.parent
        }
        val targetWidth = (resources.displayMetrics.widthPixels * 0.92f).toInt()
        win.setLayout(targetWidth, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        win.setGravity(android.view.Gravity.CENTER)
    }

    private fun addDialogDivider(
        container: android.widget.LinearLayout,
        color: Int,
        horizontalMarginDp: Int = 10,
        verticalMarginDp: Int = 0
    ) {
        container.addView(
            android.view.View(this).apply {
                setBackgroundColor(color)
            },
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1)
            ).apply {
                leftMargin = dp(horizontalMarginDp)
                rightMargin = dp(horizontalMarginDp)
                topMargin = dp(verticalMarginDp)
                bottomMargin = dp(verticalMarginDp)
            }
        )
    }

    private fun showStyledDialog(
        title: String,
        contentView: View,
        palette: DialogPalette = dialogPalette(),
        scrollable: Boolean = true,
        maxContentHeightFraction: Float = 0.58f,
        positiveText: String? = null,
        onPositive: (() -> Unit)? = null,
        negativeText: String? = null,
        onNegative: (() -> Unit)? = null
    ): android.app.AlertDialog {
        var dialogRef: android.app.AlertDialog? = null

        val cardContainer = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(palette.cardBg)
                setStroke(dp(1), palette.border)
            }
            clipToOutline = true
        }

        val header = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(14))
        }
        header.addView(
            android.view.View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(2).toFloat()
                    setColor(palette.accent)
                }
            },
            android.widget.LinearLayout.LayoutParams(dp(4), dp(20)).apply {
                marginEnd = dp(10)
            }
        )
        header.addView(
            android.widget.TextView(this).apply {
                text = title
                setTextColor(palette.ink)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17.5f)
                setTypeface(palette.font, android.graphics.Typeface.BOLD)
                gravity = android.view.Gravity.RIGHT or android.view.Gravity.CENTER_VERTICAL
                textDirection = View.TEXT_DIRECTION_RTL
            },
            android.widget.LinearLayout.LayoutParams(
                0,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
        )
        cardContainer.addView(
            header,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        addDialogDivider(cardContainer, palette.divider, horizontalMarginDp = 0)

        (contentView.parent as? android.view.ViewGroup)?.removeView(contentView)
        if (scrollable) {
            val maxHeight = (resources.displayMetrics.heightPixels * maxContentHeightFraction)
                .toInt()
                .coerceAtLeast(dp(180))
            val boundedScroll = object : android.widget.ScrollView(this) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val parentMode = View.MeasureSpec.getMode(heightMeasureSpec)
                    val parentSize = View.MeasureSpec.getSize(heightMeasureSpec)
                    val limit = if (parentMode != View.MeasureSpec.UNSPECIFIED && parentSize > 0) {
                        minOf(maxHeight, parentSize)
                    } else {
                        maxHeight
                    }
                    val cappedSpec = View.MeasureSpec.makeMeasureSpec(
                        limit,
                        View.MeasureSpec.AT_MOST
                    )
                    super.onMeasure(widthMeasureSpec, cappedSpec)
                }
            }.apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = true
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                addView(
                    contentView,
                    android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            cardContainer.addView(
                boundedScroll,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        } else {
            cardContainer.addView(
                contentView,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        if (positiveText != null || negativeText != null) {
            addDialogDivider(cardContainer, palette.divider, horizontalMarginDp = 0)
            val footer = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(14))
            }

            if (negativeText != null) {
                footer.addView(
                    android.widget.TextView(this).apply {
                        text = negativeText
                        setTextColor(palette.accent)
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                        setTypeface(palette.font, android.graphics.Typeface.BOLD)
                        gravity = android.view.Gravity.CENTER
                        minWidth = dp(84)
                        minHeight = dp(40)
                        setPadding(dp(18), dp(9), dp(18), dp(9))
                        isClickable = true
                        isFocusable = true
                        background = dialogRippleDrawable(
                            fillColor = dialogColorAlpha(
                                palette.accent,
                                if (palette.isNight) 0x16 else 0x0D
                            ),
                            rippleColor = palette.ripple,
                            radiusDp = 12,
                            strokeColor = dialogColorAlpha(
                                palette.accent,
                                if (palette.isNight) 0x52 else 0x42
                            ),
                            strokeWidthDp = 1
                        )
                        setOnClickListener {
                            onNegative?.invoke()
                            dialogRef?.dismiss()
                        }
                    },
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (positiveText != null) marginEnd = dp(8)
                    }
                )
            }

            if (positiveText != null) {
                footer.addView(
                    android.widget.TextView(this).apply {
                        text = positiveText
                        setTextColor(palette.accentOnFill)
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                        setTypeface(palette.font, android.graphics.Typeface.BOLD)
                        gravity = android.view.Gravity.CENTER
                        minWidth = dp(92)
                        minHeight = dp(40)
                        setPadding(dp(22), dp(9), dp(22), dp(9))
                        isClickable = true
                        isFocusable = true
                        background = dialogRippleDrawable(
                            fillColor = palette.accentFill,
                            rippleColor = dialogColorAlpha(android.graphics.Color.WHITE, 0x38),
                            radiusDp = 12
                        )
                        setOnClickListener {
                            onPositive?.invoke()
                            dialogRef?.dismiss()
                        }
                    },
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }

            cardContainer.addView(
                footer,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val dialog = android.app.AlertDialog.Builder(this)
            .setView(cardContainer)
            .create()
        dialogRef = dialog
        dialog.show()
        applyStyledDialogWindow(dialog, cardContainer)
        return dialog
    }

    private fun createDialogPingPill(
        palette: DialogPalette,
        pingMs: Long?
    ): android.widget.TextView {
        val textColor: Int
        val fillColor: Int
        val strokeColor: Int
        val label: String

        when {
            pingMs == null || pingMs <= 0L -> {
                label = "—"
                textColor = palette.muted
                fillColor = dialogColorAlpha(palette.muted, if (palette.isNight) 0x1A else 0x14)
                strokeColor = dialogColorAlpha(palette.muted, if (palette.isNight) 0x3D else 0x33)
            }
            pingMs < 300L -> {
                label = "$pingMs ms"
                val base = if (palette.isNight) 0xFF5CE08E.toInt() else 0xFF1B7A43.toInt()
                val fillBase = if (palette.isNight) 0xFF34C759.toInt() else base
                textColor = base
                fillColor = dialogColorAlpha(fillBase, if (palette.isNight) 0x24 else 0x18)
                strokeColor = dialogColorAlpha(base, if (palette.isNight) 0x52 else 0x44)
            }
            pingMs < 800L -> {
                label = "$pingMs ms"
                val base = if (palette.isNight) 0xFFFF9A4A.toInt() else 0xFFD44E00.toInt()
                val fillBase = if (palette.isNight) 0xFFFF6D00.toInt() else 0xFFE65100.toInt()
                textColor = base
                fillColor = dialogColorAlpha(fillBase, if (palette.isNight) 0x28 else 0x1A)
                strokeColor = dialogColorAlpha(
                    if (palette.isNight) 0xFFFF8A3C.toInt() else 0xFFE65100.toInt(),
                    if (palette.isNight) 0x55 else 0x48
                )
            }
            else -> {
                label = "$pingMs ms"
                val base = if (palette.isNight) 0xFFFF7A85.toInt() else 0xFFC62828.toInt()
                val fillBase = if (palette.isNight) 0xFFFF4D5E.toInt() else base
                textColor = base
                fillColor = dialogColorAlpha(fillBase, if (palette.isNight) 0x28 else 0x18)
                strokeColor = dialogColorAlpha(base, if (palette.isNight) 0x55 else 0x44)
            }
        }

        return android.widget.TextView(this).apply {
            text = label
            setTextColor(textColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(palette.font, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_LTR
            maxLines = 1
            minWidth = dp(58)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(fillColor)
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun addHopPickerSectionHeader(
        container: android.widget.LinearLayout,
        palette: DialogPalette,
        title: String,
        isFirst: Boolean
    ) {
        container.addView(
            android.widget.TextView(this).apply {
                text = title
                setTextColor(palette.muted)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(palette.font, android.graphics.Typeface.BOLD)
                gravity = android.view.Gravity.RIGHT or android.view.Gravity.CENTER_VERTICAL
                textDirection = View.TEXT_DIRECTION_RTL
                setPadding(dp(8), if (isFirst) dp(4) else dp(14), dp(8), dp(6))
            },
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun addHopPickerNodeRow(
        container: android.widget.LinearLayout,
        palette: DialogPalette,
        node: VpnNode,
        isLastExit: Boolean = false,
        showFlag: Boolean = false,
        disabled: Boolean = false,
        selected: Boolean = false,
        onClick: () -> Unit
    ) {
        val highlighted = (isLastExit || selected) && !disabled
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (disabled) {
                isEnabled = false
                isClickable = false
                isFocusable = false
                alpha = 0.42f
                background = null
            } else {
                isEnabled = true
                isClickable = true
                isFocusable = true
                background = dialogRippleDrawable(
                    fillColor = if (highlighted) {
                        dialogColorAlpha(palette.accent, if (palette.isNight) 0x1C else 0x10)
                    } else {
                        android.graphics.Color.TRANSPARENT
                    },
                    rippleColor = palette.ripple,
                    radiusDp = 12,
                    strokeColor = if (highlighted) {
                        dialogColorAlpha(palette.accent, if (palette.isNight) 0x55 else 0x42)
                    } else {
                        0
                    },
                    strokeWidthDp = if (highlighted) 1 else 0
                )
                setOnClickListener { onClick() }
            }
        }

        if (isLastExit) {
            row.addView(
                android.widget.TextView(this).apply {
                    text = "★"
                    setTextColor(palette.accent)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = android.view.Gravity.CENTER
                },
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
            )
        }

        val displayName = if (showFlag) {
            "${CountryUi.flagEmoji(node.countryCode)}  ${node.name}"
        } else {
            node.name
        }

        if (isLastExit) {
            val textColumn = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            textColumn.addView(
                android.widget.TextView(this).apply {
                    text = displayName
                    setTextColor(palette.ink)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTypeface(palette.font, android.graphics.Typeface.BOLD)
                    gravity = android.view.Gravity.RIGHT or android.view.Gravity.CENTER_VERTICAL
                    textDirection = View.TEXT_DIRECTION_RTL
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            textColumn.addView(
                android.widget.TextView(this).apply {
                    text = "آخرین مقصد"
                    setTextColor(palette.accent)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = palette.font
                    gravity = android.view.Gravity.RIGHT
                    textDirection = View.TEXT_DIRECTION_RTL
                    setPadding(0, dp(2), 0, 0)
                },
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            row.addView(
                textColumn,
                android.widget.LinearLayout.LayoutParams(
                    0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginEnd = dp(10)
                }
            )
        } else {
            row.addView(
                android.widget.TextView(this).apply {
                    text = displayName
                    setTextColor(if (disabled) palette.muted else palette.ink)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    if (selected && !disabled) {
                        setTypeface(palette.font, android.graphics.Typeface.BOLD)
                    } else {
                        typeface = palette.font
                    }
                    gravity = android.view.Gravity.RIGHT or android.view.Gravity.CENTER_VERTICAL
                    textDirection = View.TEXT_DIRECTION_RTL
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                android.widget.LinearLayout.LayoutParams(
                    0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginEnd = dp(10)
                }
            )
        }

        val pingPill = createDialogPingPill(
            palette = palette,
            pingMs = normalizeDialogPingMs(chainPingMs(node))
        )
        row.addView(
            pingPill,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        container.addView(
            row,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
            }
        )
    }

    private fun warpCardFactory(): () -> View = {
        val orchestrator = VrayVpnOrchestrator.getInstance(applicationContext)
        val lastDelay = orchestrator.cachedWarpLastDelayMs()
        val node = VpnNode(
            id = "warp",
            name = "WARP",
            countryCode = "WARP",
            protocol = "Cloudflare WARP • MASQUE",
            xrayJsonConfig = ""
        )
        val card = serverCard(
            node,
            bestPing = if (lastDelay > 0L) lastDelay else null,
            isBest = false,
            pingTimeout = false
        )
        bindEmojiFlag(card, "☁")
        card.findViewById<TextView>(R.id.tvProto).text =
            if (lastDelay > 0L) {
                "Cloudflare WARP • MASQUE • $lastDelay ms"
            } else {
                "Cloudflare WARP • MASQUE"
            }
        card.tag = MODE_WARP
        if (isWarpSelected()) {
            card.setBackgroundResource(R.drawable.bg_card_selected)
            selectedCardView = card
        }
        attachPressFeedback(card, settleOvershoot = 1.7f, pressScale = 0.97f)
        card.setOnLongClickListener {
            showWarpDetails()
            true
        }
        card.setOnClickListener {
            if (isWarpSelected()) {
                showWarpDetails()
                return@setOnClickListener
            }
            selectedRegion = MODE_WARP
            prefs.edit()
                .putString("conn_mode", MODE_WARP)
                .putString("pref_region", MODE_WARP)
                .apply()
            applySelection(card, isBestCard = false)
            // Same switch rule as region/manual taps.
            if (connected || connecting) startConnect()
            else crossfadePowerSub(defaultModeSub())
        }
        card
    }

    private fun renderRegionList(): List<() -> View> {
        tvListTitle.text = "مناطق و حالت‌ها"
        tvModeHint.text = "منطقه یا حالت را انتخاب کنید؛ بهترین سرور وصل می‌شود یا از دکمه «سرورها» یکی را پین کنید."
        if (allNodes.isEmpty()) {
            val factories = mutableListOf<() -> View>()
            if (warpCardEnabled()) factories.add(warpCardFactory())
            factories.add { emptyText("در حال دریافت کانفیگ‌ها…") }
            return factories
        }
        migrateCountryChainPinsToHops()
        val measured = measuredNodes
        val sweep = if (measured == null) activeSweep.get() else null
        data class PoolEntry(
            val key: String,
            val icon: String?,
            val title: String,
            val isCategory: Boolean,
            val count: Int,
            val bestPing: Long?
        )

        val favorites = ServerLibrary.members(measured ?: allNodes, library.favorites)
        val favoritePool = PoolEntry(
            ServerLibrary.FAVORITES, "⭐", "علاقه‌مندی‌ها", true, favorites.size,
            favorites.mapNotNull { if (measured == null) sweep?.delays?.get(it.id) else it.measuredDelayMs }
                .filter(PingPolicy::isAlive).minOrNull()
        )
        val categoryPools = ServerCategories.ALL.mapNotNull { cat ->
            val matching = ServerCategories.matchingNodes(cat, allNodes)
            if (matching.isEmpty()) return@mapNotNull null
            val bestPing = measured
                ?.let { nodes ->
                    ServerCategories.matchingNodes(cat, nodes)
                        .filter { PingPolicy.isAlive(it.measuredDelayMs) }
                        .minOfOrNull { it.measuredDelayMs }
                }
                ?: sweep?.regionBestMs?.get(cat.id)
            PoolEntry(
                key = cat.id,
                icon = cat.icon,
                title = cat.titleFa,
                isCategory = true,
                count = matching.size,
                bestPing = bestPing
            )
        }

        val countryPools = allNodes.filter { !it.isChain }.groupBy { it.countryCode.uppercase() }.map { (cc, nodes) ->
            val bestPing = measured
                ?.filter { !it.isChain && it.countryCode.equals(cc, true) && PingPolicy.isAlive(it.measuredDelayMs) }
                ?.minOfOrNull { it.measuredDelayMs }
                // Mid-sweep re-render: seed from the running sweep's
                // partial region bests (the final render re-derives
                // everything from measuredNodes anyway).
                ?: sweep?.regionBestMs?.get(cc)
            PoolEntry(
                key = cc,
                icon = null,
                title = CountryUi.nameFa(cc),
                isCategory = false,
                count = nodes.size,
                bestPing = bestPing
            )
        }

        val pools = (categoryPools + countryPools).sortedWith(
            compareBy(
                { ServerCategories.findById(it.key)?.sortOrder ?: Int.MAX_VALUE },
                { if (ServerCategories.findById(it.key)?.sortOrder != null) it.key else "" },
                { it.bestPing ?: Long.MAX_VALUE },
                { if (it.isCategory) 0 else 1 },
                { it.title }
            )
        )

        // Keep the visible selection valid and in sync with what
        // startConnect() will use.
        val hasHopsGroup =
            allNodes.count { !it.isChain && it.chainHopEligible } >= 2 ||
                orderedChainNodes(allNodes).isNotEmpty()
        val effective = if (selectedRegion == MODE_WARP && warpCardEnabled()) {
            MODE_WARP
        } else {
            selectedRegion?.takeIf { sel ->
                (sel == POOL_KEY_HOPS && hasHopsGroup) ||
                sel == ServerLibrary.FAVORITES ||
                    pools.any { it.key == sel }
            } ?: pools.firstOrNull()?.key
        }
        if (effective != selectedRegion) {
            selectedRegion = effective
            // A BOOTSTRAP (emergency-only) list must not permanently
            // overwrite the user's saved region/category with the
            // bootstrap node's "DE" — only persist the fallback for
            // real lists.
            if (lastSyncSource != SyncSource.BOOTSTRAP) {
                prefs.edit().putString("pref_region", effective).apply()
            }
        }
        if (expandedPoolKey != null &&
            expandedPoolKey != POOL_KEY_HOPS &&
            expandedPoolKey != ServerLibrary.FAVORITES &&
            pools.none { it.key == expandedPoolKey }
        ) {
            expandedPoolKey = null
        }
        if (expandedPoolKey == POOL_KEY_HOPS && !hasHopsGroup) {
            expandedPoolKey = null
        }

        val hopsFactory = hopsGroupFactory()
        val warpFactories = if (warpCardEnabled()) {
            listOf(warpCardFactory())
        } else {
            emptyList()
        }
        val hopsFactories = listOfNotNull(hopsFactory)
        return warpFactories + hopsFactories + (listOf(favoritePool) + pools).map { pool ->
            {
                val wrapper = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                val liveBestPing = if (measured != null) {
                    pool.bestPing
                } else {
                    activeSweep.get()?.regionBestMs?.get(pool.key) ?: pool.bestPing
                }
                val card = LayoutInflater.from(this).inflate(R.layout.item_server, wrapper, false)
                card.tag = regionCardTag(pool.key) // lets the progressive updater find this card
                if (pool.isCategory) {
                    bindEmojiFlag(card, pool.icon.orEmpty())
                    ServerCategories.findById(pool.key)?.let { ModeArt.bind(card, it) }
                } else {
                    bindCountryFlag(card, pool.key)
                }
                card.findViewById<TextView>(R.id.tvName).text = pool.title
                card.findViewById<TextView>(R.id.tvProto).text =
                    "${pool.count} کانفیگ • ${liveBestPing?.let { "$it ms" } ?: "—"}"
                card.findViewById<TextView>(R.id.tvPing).visibility = View.GONE
                card.findViewById<TextView>(R.id.tvBest).visibility = View.GONE

                val poolNodes = poolNodesForKey(pool.key)
                val pinnedNode = resolvedPinnedNode(pool.key, poolNodes)
                val tvPinned = card.findViewById<TextView>(R.id.tvPinnedServer)
                if (pinnedNode != null) {
                    tvPinned.text = "سرور انتخابی: ${pinnedNode.name}"
                    tvPinned.visibility = View.VISIBLE
                } else {
                    tvPinned.visibility = View.GONE
                }

                val btnDropdown = card.findViewById<LinearLayout>(R.id.btnDropdown)
                val tvArrow = card.findViewById<TextView>(R.id.tvDropdownArrow)
                btnDropdown.visibility = View.VISIBLE

                val dropdownContainer = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    tag = regionDropdownTag(pool.key)
                    setPaddingRelative(dp(14), dp(2), 0, dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }

                if (pool.key == effective) {
                    card.setBackgroundResource(R.drawable.bg_card_selected)
                    selectedCardView = card
                }

                val isExpanded = expandedPoolKey == pool.key
                (card.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    lp.bottomMargin = if (isExpanded) dp(4) else dp(9)
                    card.layoutParams = lp
                }
                if (isExpanded) {
                    tvArrow.rotation = 180f
                    dropdownContainer.visibility = View.VISIBLE
                    populatePoolDropdown(dropdownContainer, card, pool.key, pool.isCategory)
                } else {
                    tvArrow.rotation = 0f
                    dropdownContainer.visibility = View.GONE
                }

                attachPressFeedback(btnDropdown, settleOvershoot = 1.6f, pressScale = 0.94f)
                btnDropdown.setOnClickListener {
                    togglePoolDropdown(pool.key, pool.isCategory, card, dropdownContainer, tvArrow)
                }

                attachPressFeedback(card, settleOvershoot = 1.7f, pressScale = 0.97f)
                card.setOnClickListener {
                    if (pool.key == ServerLibrary.FAVORITES && favorites.isEmpty()) {
                        btnDropdown.performClick()
                        return@setOnClickListener
                    }
                    if (selectedRegion == pool.key) return@setOnClickListener
                    selectedRegion = pool.key
                    prefs.edit()
                        .putString("conn_mode", MODE_REGION)
                        .putString("pref_region", pool.key)
                        .apply()
                    applySelection(card, isBestCard = false)
                    // Same switch rule as the manual list: a tap while
                    // connected moves the live session to this region/category.
                    if (connected || connecting) startConnect()
                    else crossfadePowerSub(defaultModeSub())
                }

                wrapper.addView(card)
                wrapper.addView(dropdownContainer)
                wrapper
            }
        }
    }

    private fun togglePoolDropdown(
        poolKey: String,
        isCategory: Boolean,
        card: View,
        dropdownContainer: LinearLayout,
        tvArrow: TextView
    ) {
        val currentExpanded = expandedPoolKey
        if (currentExpanded == poolKey) {
            collapsePoolDropdown(card, dropdownContainer, tvArrow)
            expandedPoolKey = null
            return
        }
        if (currentExpanded != null) {
            val prevCard = findModeCard(regionCardTag(currentExpanded))
            val prevDrop = findModeCard(regionDropdownTag(currentExpanded)) as? LinearLayout
            val prevArrow = prevCard?.findViewById<TextView>(R.id.tvDropdownArrow)
            if (prevCard != null && prevDrop != null && prevArrow != null) {
                collapsePoolDropdown(prevCard, prevDrop, prevArrow)
            }
        }
        expandedPoolKey = poolKey
        if (poolKey == POOL_KEY_HOPS) {
            populateHopsDropdown(dropdownContainer, card)
        } else {
            populatePoolDropdown(dropdownContainer, card, poolKey, isCategory)
        }
        dropdownContainer.visibility = View.VISIBLE
        (card.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = dp(4)
            card.layoutParams = lp
        }
        if (reducedMotion()) {
            tvArrow.rotation = 180f
        } else {
            tvArrow.animate().cancel()
            tvArrow.animate().rotation(180f).setDuration(180L).start()
        }
    }

    private fun collapsePoolDropdown(
        card: View,
        dropdownContainer: LinearLayout,
        tvArrow: TextView
    ) {
        dropdownContainer.visibility = View.GONE
        dropdownContainer.removeAllViews()
        (card.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = dp(9)
            card.layoutParams = lp
        }
        if (reducedMotion()) {
            tvArrow.rotation = 0f
        } else {
            tvArrow.animate().cancel()
            tvArrow.animate().rotation(0f).setDuration(180L).start()
        }
    }

    private fun styleDropdownSubRow(row: View, isSelected: Boolean) {
        row.setBackgroundResource(if (isSelected) R.drawable.bg_card_selected else R.drawable.bg_card)
        row.elevation = dp(2).toFloat()
        row.setPaddingRelative(dp(10), dp(9), dp(10), dp(9))
        (row.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = dp(5)
            row.layoutParams = lp
        }
    }

    private fun populatePoolDropdown(
        dropdownContainer: LinearLayout,
        card: View,
        poolKey: String,
        isCategory: Boolean
    ) {
        dropdownContainer.removeAllViews()
        val allPoolNodes = poolNodesForKey(poolKey)
        val poolNodes = allPoolNodes.filter { !it.isChain }
        if (poolKey == ServerLibrary.FAVORITES && poolNodes.isEmpty()) {
            dropdownContainer.addView(emptyText("در انتخاب دستی روی ستارهٔ کنار سرور بزنید."))
            return
        }
        val measuredMap = measuredNodes?.associate { it.id to it.measuredDelayMs }
        val sweepDelays = if (measuredNodes == null) activeSweep.get()?.delays else null
        fun delayFor(node: VpnNode): Long? = measuredMap?.get(node.id) ?: sweepDelays?.get(node.id)

        // Sort strictly from cached entry measurements — never trigger a new ping sweep.
        val sorted = poolNodes.sortedWith(
            compareBy<VpnNode>(
                { node ->
                    val d = delayFor(node)
                    when {
                        d != null && PingPolicy.isAlive(d) -> 0
                        d == null -> 1
                        else -> 2
                    }
                },
                { node ->
                    val d = delayFor(node)
                    if (d != null && PingPolicy.isAlive(d)) d else Long.MAX_VALUE
                }
            )
        )
        val bestAlivePing = sorted.mapNotNull { delayFor(it) }.firstOrNull { PingPolicy.isAlive(it) }
        val pinnedId = resolvedPinnedNode(poolKey, allPoolNodes)?.id

        val autoRow = LayoutInflater.from(this).inflate(R.layout.item_server, dropdownContainer, false)
        autoRow.tag = dropdownAutoRowTag(poolKey)
        bindEmojiFlag(autoRow, "⚡")
        autoRow.findViewById<TextView>(R.id.tvName).text = "خودکار — بهترین پینگ"
        autoRow.findViewById<TextView>(R.id.tvProto).text = "انتخاب خودکار سریع‌ترین سرور"
        autoRow.findViewById<TextView>(R.id.tvPing).text = bestAlivePing?.let { "$it ms" } ?: "—"
        autoRow.findViewById<TextView>(R.id.tvBest).visibility = View.GONE
        autoRow.findViewById<View>(R.id.btnDropdown).visibility = View.GONE
        autoRow.findViewById<View>(R.id.tvPinnedServer).visibility = View.GONE
        styleDropdownSubRow(autoRow, isSelected = selectedRegion == poolKey && pinnedId == null)
        attachPressFeedback(autoRow, settleOvershoot = 1.6f, pressScale = 0.98f)
        autoRow.setOnClickListener {
            val hadPin = pinnedNodeIdForPool(poolKey) != null
            val regionChanged = selectedRegion != poolKey
            prefs.edit().remove(regionPinPrefKey(poolKey)).apply()
            card.findViewById<TextView>(R.id.tvPinnedServer).apply {
                text = ""
                visibility = View.GONE
            }
            if (regionChanged) {
                selectedRegion = poolKey
                prefs.edit().putString("pref_region", poolKey).apply()
                applySelection(card, isBestCard = false)
            }
            collapsePoolDropdown(card, dropdownContainer, card.findViewById(R.id.tvDropdownArrow))
            expandedPoolKey = null
            if ((hadPin || regionChanged) && (connected || connecting)) {
                startConnect()
            } else {
                crossfadePowerSub(defaultModeSub())
            }
        }
        dropdownContainer.addView(autoRow)

        sorted.forEach { node ->
            val d = delayFor(node)
            val inRange = d != null && PingPolicy.isAlive(d)
            val alive = d == null || inRange
            val row = LayoutInflater.from(this).inflate(R.layout.item_server, dropdownContainer, false)
            row.tag = dropdownRowTag(poolKey, node.id)
            bindCountryFlag(row, node.countryCode)
            row.findViewById<TextView>(R.id.tvName).text = node.name
            row.findViewById<TextView>(R.id.tvProto).text = if (isCategory) {
                "${CountryUi.nameFa(node.countryCode)} • ${node.protocol}"
            } else {
                node.protocol
            }
            row.findViewById<TextView>(R.id.tvPing).text = when {
                inRange -> "$d ms"
                d != null -> "Timeout"
                else -> "—"
            }
            row.findViewById<TextView>(R.id.tvBest).visibility = View.GONE
            row.findViewById<View>(R.id.btnDropdown).visibility = View.GONE
            row.findViewById<View>(R.id.tvPinnedServer).visibility = View.GONE
            styleDropdownSubRow(row, isSelected = selectedRegion == poolKey && node.id == pinnedId)
            if (!alive) row.alpha = 0.55f
            attachPressFeedback(row, settleOvershoot = 1.6f, pressScale = 0.98f)
            row.setOnClickListener {
                val prevPinned = pinnedNodeIdForPool(poolKey)
                val regionChanged = selectedRegion != poolKey
                prefs.edit().putString(regionPinPrefKey(poolKey), node.id).apply()
                card.findViewById<TextView>(R.id.tvPinnedServer).apply {
                    text = "سرور انتخابی: ${node.name}"
                    visibility = View.VISIBLE
                }
                if (regionChanged) {
                    selectedRegion = poolKey
                    prefs.edit().putString("pref_region", poolKey).apply()
                    applySelection(card, isBestCard = false)
                }
                collapsePoolDropdown(card, dropdownContainer, card.findViewById(R.id.tvDropdownArrow))
                expandedPoolKey = null
                if ((prevPinned != node.id || regionChanged) && (connected || connecting)) {
                    startConnect()
                } else {
                    crossfadePowerSub(defaultModeSub())
                }
            }
            dropdownContainer.addView(row)
        }
    }

    private val library by lazy { ServerLibrary(prefs) }
    private var filterSlug: String? = null
    private var manualOrder = ManualOrder.LOW
    private val manualGroups get() = VrayVpnOrchestrator.getInstance(applicationContext).manualGroups
    private var searchJob: kotlinx.coroutines.Job? = null
    private var categorySignature: List<Pair<String, String>>? = null
    private var lastChip: String? = null
    private lateinit var query: android.widget.EditText
    private lateinit var scroll: android.widget.ScrollView
    private lateinit var upButton: View
    private var statusBarTop = 0

    private fun setupServerTools(saved: Bundle?) {
        query = findViewById(R.id.serverSearch)
        manualOrder = ManualOrder.restore(prefs.getString(ManualOrder.PREF, null))
        val control = findViewById<TextView>(R.id.manualSort)
        fun showOrder() {
            control.text = manualOrder.label
            control.contentDescription = "مرتب‌سازی، ${manualOrder.label}"
        }
        showOrder()
        control.setOnClickListener {
            android.app.AlertDialog.Builder(this)
                .setTitle("ترتیب نمایش سرورها")
                .setSingleChoiceItems(ManualOrder.entries.map { it.label }.toTypedArray(), manualOrder.ordinal) { d, i ->
                    manualOrder = ManualOrder.entries[i]
                    prefs.edit().putString(ManualOrder.PREF, manualOrder.name).apply()
                    showOrder()
                    d.dismiss()
                    if (mode == MODE_MANUAL) {
                        renderModeSection()
                        if (measuredNodes == null && activeSweep.get() == null &&
                            (manualOrder == ManualOrder.LOW || manualOrder == ManualOrder.HIGH)) {
                            android.widget.Toast.makeText(this, "برای مرتب‌سازی بر اساس تأخیر، تست پینگ را بزنید.",
                                android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }.setNegativeButton("انصراف", null).show()
        }
        scroll = findViewById(R.id.homeScroll)
        upButton = findViewById(R.id.backToList)
        filterSlug = saved?.getString("manual_filter")
        upButton.setOnClickListener {
            val y = listStart()
            scroll.scrollTo(0, y)
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> showListTop() }
        val clear = findViewById<View>(R.id.clearSearch)
        clear.setOnClickListener { query.text.clear() }
        query.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(query.windowToken, 0)
            query.clearFocus()
            scroll.scrollTo(0, listStart())
            true
        }
        query.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                searchJob?.cancel()
                if (mode == MODE_MANUAL) searchJob = scope.launch {
                    delay(140)
                    if (mode == MODE_MANUAL) renderModeSection()
                }
            }
        })
    }

    private fun listStart(): Int {
        val anchor: View = if (mode == MODE_MANUAL) tvListTitle else modeList
        val rect = android.graphics.Rect()
        anchor.getDrawingRect(rect)
        scroll.offsetDescendantRectToMyCoords(anchor, rect)
        return (rect.top - dp(14) - statusBarTop).coerceAtLeast(0)
    }

    private fun showListTop() {
        upButton.visibility = if ((mode == MODE_MANUAL || mode == MODE_REGION) &&
            scroll.scrollY > listStart() + dp(48)) View.VISIBLE else View.GONE
    }

    private fun renderFilters() {
        val available = allNodes.asSequence().filterNot { it.isChain }.map { it.id }.toHashSet()
        val categories = manualGroups.filter { group -> group.ids.any(available::contains) }
            .map { it.id to it.title }
        if (allNodes.isNotEmpty() && categories.none { it.first == filterSlug }) filterSlug = null
        if (categorySignature == categories && lastChip == filterSlug) return
        val row = findViewById<LinearLayout>(R.id.manualCategories)
        // "All" only clears a selection. With an empty catalog there are no chips.
        (row.parent as View).visibility = if (categories.isEmpty()) View.GONE else View.VISIBLE
        // Keep the same chip views on selection so horizontal scrolling survives.
        if (categorySignature != categories) {
            categorySignature = categories
            row.removeAllViews()
            if (categories.isNotEmpty()) (listOf("" to "همه") + categories).forEach { (key, title) ->
                val chip = TextView(this).apply {
                    tag = key
                    text = title
                    textSize = 12f
                    isFocusable = true
                    gravity = Gravity.CENTER
                    minHeight = dp(44)
                    minWidth = dp(60)
                    setPaddingRelative(dp(15), 0, dp(15), 0)
                    setOnClickListener {
                        val next = key.ifEmpty { null }
                        if (next != filterSlug) {
                            filterSlug = next
                            renderModeSection()
                        }
                    }
                }
                row.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            }
        }
        lastChip = filterSlug
        for (i in 0 until row.childCount) {
            val chip = row.getChildAt(i) as TextView
            chip.isSelected = chip.tag == filterSlug.orEmpty()
            chip.setTextColor(if (chip.isSelected) Color.WHITE else getColor(R.color.ink))
            chip.background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(if (chip.isSelected) Color.rgb(175, 65, 8) else getColor(R.color.card_bg))
                setStroke(dp(1), if (chip.isSelected) Color.rgb(175,65,8) else getColor(R.color.line_light))
            }
        }
    }

    private fun bindServerActions(card: View, node: VpnNode, starred: Boolean, pinned: Boolean) {
        val actions = card.findViewById<LinearLayout>(R.id.serverActions)
        actions.visibility = View.VISIBLE
        fun action(id: Int, drawable: Int, title: String, activeTitle: String, active: Boolean, click: (TextView) -> Unit) {
            val button = TextView(this).apply {
                this.id = id
                isFocusable = true
                minHeight = dp(48)
                textSize = 11f
                gravity = Gravity.CENTER
                compoundDrawablePadding = dp(3)
                setPaddingRelative(dp(4), 0, dp(4), 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                val icon = getDrawable(drawable)!!.mutate()
                icon.setBounds(0, 0, dp(17), dp(17))
                setCompoundDrawablesRelative(icon, null, null, null)
                setOnClickListener { click(this) }
            }
            paintServerAction(button, node, title, activeTitle, active)
            actions.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
        }
        action(R.id.favoriteServer, R.drawable.ic_star, "علاقه‌مندی", "پسندیده", starred) {
            val active = library.toggleFavorite(node.id)
            paintServerAction(it, node, "علاقه‌مندی", "پسندیده", active)
            // Membership can change halfway through a running sweep.
            activeSweep.get()?.let { sweep ->
                val key = ServerLibrary.FAVORITES
                val best = library.favorites.mapNotNull { id -> sweep.delays[id] }
                    .filter(PingPolicy::isAlive).minOrNull()
                if (best == null) sweep.regionBestMs.remove(key) else sweep.regionBestMs[key] = best
            }
        }
        action(R.id.pinServer, R.drawable.ic_pin, "پین", "پین‌شده", pinned) {
            val now = library.togglePin(node.id)
            renderModeSection()
            Toast.makeText(this, if (now) "بالای فهرست پین شد" else "پین برداشته شد", Toast.LENGTH_SHORT).show()
        }
        action(R.id.quickHopServer, R.drawable.ic_quick_hop, "هاپ سریع", "", false) {
            if (!node.chainHopEligible) {
                Toast.makeText(this, "قالب این سرور با هاپ سازگار نیست", Toast.LENGTH_SHORT).show()
            } else {
                useQuickExit(node)
            }
        }
        if (!node.chainHopEligible) {
            actions.findViewById<TextView>(R.id.quickHopServer).apply {
                alpha = 0.55f
                contentDescription = "هاپ سریع برای ${node.name} پشتیبانی نمی‌شود"
            }
        }
    }

    private fun paintServerAction(view: TextView, node: VpnNode, title: String, activeTitle: String, active: Boolean) {
        val color = if (active) {
            if (prefs.getBoolean("ui_night", false)) Color.rgb(255, 166, 99) else Color.rgb(168, 61, 8)
        } else getColor(R.color.ink_muted)
        view.isSelected = active
        view.text = if (active) activeTitle else title
        view.contentDescription = (if (active) "برداشتن $title" else title) + " برای " + node.name
        view.setTextColor(color)
        view.compoundDrawablesRelative[0]?.setTint(color)
        view.background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33e65100), GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (active) 0x20ff7900 else Color.TRANSPARENT)
            }, null)
    }

    private fun useQuickExit(node: VpnNode) {
        if (disconnecting) return
        if (!node.chainHopEligible || node.isChain ||
            allNodes.none { it.id != node.id && !it.isChain && it.smartOk && it.chainHopEligible }) {
            Toast.makeText(this, "برای هاپ سریع یک ورودی مجاز و متفاوت لازم است", Toast.LENGTH_LONG).show()
            return
        }
        LocalChainStore(applicationContext).setQuickHopExitId(node.id)
        selectedRegion = POOL_KEY_HOPS
        expandedPoolKey = null
        prefs.edit()
            .putString("conn_mode", MODE_REGION)
            .putString("pref_region", POOL_KEY_HOPS)
            .putString(regionPinPrefKey(POOL_KEY_HOPS), "chain:quick:${node.id}")
            .apply()
        if (mode == MODE_REGION) renderModeSection()
        else findViewById<LinearLayout>(R.id.modeRow).getChildAt(1).performClick()
        scroll.smoothScrollTo(0, 0)
        val permission = VpnService.prepare(this)
        if (permission != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(permission, REQ_VPN_PERMISSION)
        } else startConnect()
    }

    private fun renderManualList(): List<() -> View> {
        tvListTitle.text = "سرورها"
        tvModeHint.text = "برای انتخاب سرور روی نام آن بزنید. سرورهای پین‌شده بالای فهرست می‌مانند."
        renderFilters()
        val measured = measuredNodes
        val display = measured ?: allNodes
        // Sweep in flight (measuredNodes still null): a re-render (e.g.
        // mode switch mid-sweep) paints the partial results instead of
        // an all-"—" list. measuredNodes is deliberately NOT filled
        // with partial data: "measured != null" means "finished" here
        // (pending nodes would render as Timeout, and the best badge
        // assumes a sorted list).
        val sweep = if (measured == null) activeSweep.get() else null
        if (display.isEmpty()) {
            return listOf { emptyText("در حال دریافت کانفیگ‌ها…") }
        }
        restoreManualChainFallback(display)
        val bestAliveId = measured?.firstOrNull { !it.isChain && PingPolicy.isAlive(it.measuredDelayMs) }?.id
            ?: sweep?.bestId
        val pins = library.pins
        val stars = library.favorites
        val ids = filterSlug?.let { id -> manualGroups.firstOrNull { it.id == id }?.ids.orEmpty() }
        val source = if (manualOrder == ManualOrder.PANEL && measured != null) {
            val byId = measured.associateBy { it.id }
            allNodes.map { byId[it.id] ?: it }
        } else display
        val visible = ServerLibrary.manualRows(source, pins, query.text.toString(), ids, manualOrder) {
            if (measured != null) it.measuredDelayMs else sweep?.delays?.get(it.id)
        }
        tvListTitle.text = "سرورها (${visible.size})"
        if (visible.isEmpty()) return listOf { emptyText("سروری با این جست‌وجو و دسته پیدا نشد.") }
        return visible.map { node ->
            val isSelected = node.id == manualNodeId
            {
                // Read the live sweep inside the factory so progressive
                // pings arriving while earlier batches are inflating are
                // reflected immediately instead of staying "—".
                val liveSweep = if (measured == null) activeSweep.get() ?: sweep else null
                val pingMs: Long? =
                    if (measured != null) node.measuredDelayMs else liveSweep?.delays?.get(node.id)
                val inRange = pingMs != null && PingPolicy.isAlive(pingMs)
                val alive = pingMs == null || inRange
                val bestPing = if (inRange) pingMs else null
                val liveBestId = if (measured != null) bestAliveId else (liveSweep?.bestId ?: bestAliveId)
                val isBest = node.id == liveBestId
                val pingTimeout = pingMs != null && !inRange
                val card = serverCard(
                    node,
                    bestPing = bestPing,
                    isBest = isBest,
                    pingTimeout = pingTimeout
                )
                bindServerActions(card, node, node.id in stars, node.id in pins)
                card.setPaddingRelative(dp(10), dp(12), dp(10), dp(4))
                card.tag = manualCardTag(node.id) // lets the progressive updater find this card
                if (!alive) card.alpha = 0.55f
                if (isSelected) {
                    card.setBackgroundResource(R.drawable.bg_card_selected)
                    selectedCardView = card
                }
                attachPressFeedback(card, settleOvershoot = 1.7f, pressScale = 0.97f)
                card.setOnClickListener {
                    // Timeout servers stay selectable (owner's ruling,
                    // 2026-11-11): "Timeout" only means the probe saw
                    // a high delay or no answer — it is not a ban on
                    // connecting. The pick still has to prove live
                    // data flow in the service before CONNECTED shows;
                    // expect a slow connection, not a refused one.
                    if (manualNodeId == node.id) return@setOnClickListener
                    manualNodeId = node.id
                    prefs.edit().putString("manual_node_id", node.id).apply()
                    val isCurrentlyBest =
                        card.findViewById<TextView>(R.id.tvBest).visibility == View.VISIBLE
                    applySelection(card, isBestCard = isCurrentlyBest)
                    // A tap while connected switches the live
                    // session to this server (1.9.14).
                    if (connected || connecting) startConnect()
                    else crossfadePowerSub(defaultModeSub())
                }
                card
            }
        }
    }

    /**
     * Displays a bundled country flag when available.
     * Falls back to the existing emoji for unknown/unbundled country codes.
     */
    private fun bindCountryFlag(target: View, countryCode: String) {
        val image = target.findViewById<android.widget.ImageView>(R.id.ivFlag)
        val emoji = target.findViewById<TextView>(R.id.tvFlag)
        val flagResId = CountryUi.flagResId(countryCode)

        if (flagResId == null) {
            image.setImageDrawable(null)
            image.visibility = View.GONE
            emoji.text = CountryUi.flagEmoji(countryCode)
            emoji.visibility = View.VISIBLE
            return
        }

        emoji.visibility = View.GONE
        val frame = target.findViewById<View>(R.id.flagContainer)
        frame.background = null
        frame.layoutParams = frame.layoutParams.apply { width = dp(44); height = dp(30) }
        image.layoutParams = image.layoutParams.apply { width = -1; height = -1 }
        image.scaleType = android.widget.ImageView.ScaleType.FIT_XY
        val bitmap = (getDrawable(flagResId) as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if (bitmap != null) image.setImageDrawable(com.vray.vpn.ui.CountryBadge(resources, bitmap))
        else image.setImageResource(flagResId)
        image.contentDescription = CountryUi.nameFa(countryCode)
        image.visibility = View.VISIBLE
    }

    /** Keeps category icons and the automatic-selection lightning bolt as emoji. */
    private fun bindEmojiFlag(target: View, emojiText: String) {
        val image = target.findViewById<android.widget.ImageView>(R.id.ivFlag)
        image.setImageDrawable(null)
        image.visibility = View.GONE

        target.findViewById<TextView>(R.id.tvFlag).apply {
            text = emojiText
            visibility = View.VISIBLE
        }
    }

    private fun serverCard(
        node: VpnNode,
        bestPing: Long?,
        isBest: Boolean,
        pingTimeout: Boolean = false
    ): View {
        val card = LayoutInflater.from(this).inflate(R.layout.item_server, modeList, false)
        bindCountryFlag(card, node.countryCode)
        card.findViewById<TextView>(R.id.tvName).text = node.name
        card.findViewById<TextView>(R.id.tvProto).text =
            "${CountryUi.nameFa(node.countryCode)} • ${node.protocol}"
        card.findViewById<TextView>(R.id.tvPing).text = when {
            bestPing != null -> "$bestPing ms"
            pingTimeout -> "Timeout"
            else -> "—"
        }
        card.findViewById<TextView>(R.id.tvBest).visibility =
            if (isBest) View.VISIBLE else View.GONE
        return card
    }

    // Card tags: manual cards "node:<id>", region/category cards "region:<key>".
    // Distinct prefixes keep the schemes disjoint, so one lookup
    // can never hit another view's card.
    private fun manualCardTag(nodeId: String) = "node:$nodeId"
    private fun regionCardTag(poolKey: String) = "region:$poolKey"
    private fun regionDropdownTag(poolKey: String) = "pool_drop:$poolKey"
    private fun dropdownAutoRowTag(poolKey: String) = "drop_auto:$poolKey"
    private fun dropdownRowTag(poolKey: String, nodeId: String) = "drop_node:$poolKey:$nodeId"

    /**
     * State of ONE measuring sweep; touched on the main thread only.
     * The instance is also the sweep's identity token (compared
     * against [activeSweep]). Region/category keys are uppercase
     * country codes or category ids.
     */
    private class ProgressiveSweep {
        val delays = LinkedHashMap<String, Long>()  // node id -> raw delay, arrival order
        var bestMs = Long.MAX_VALUE                 // running best, only ever decreases
        var bestId: String? = null
        val regionBestMs = HashMap<String, Long>()  // pool key -> best displayed ms
    }

    private val activeSweep =
        java.util.concurrent.atomic.AtomicReference<ProgressiveSweep?>(null)

    // Called from the orchestrator's polling loop — possibly on a
    // background dispatcher.
    private fun onProgressivePing(sweep: ProgressiveSweep, node: VpnNode, delayMs: Long) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (activeSweep.get() !== sweep) return@runOnUiThread // superseded / finished sweep
            applyProgressivePing(sweep, node, delayMs)
        }
    }

    private fun applyProgressivePing(sweep: ProgressiveSweep, node: VpnNode, delayMs: Long) {
        val alive = PingPolicy.isAlive(delayMs)
        sweep.delays[node.id] = delayMs
        if (node.isChain) {
            // Chains paint only their own card: never the smart/manual
            // best badge, region/category bests, or dropdown rows.
            if (mode != MODE_SMART) {
                findModeCard(node.id)?.let { card ->
                    card.findViewById<TextView>(R.id.tvPing).text =
                        if (alive) "$delayMs ms" else "Timeout"
                    card.alpha = if (alive) 1f else 0.55f
                }
            }
            return
        }
        // Bookkeeping always advances (even in SMART, where nothing
        // is painted) so a later render of any mode sees consistent
        // partials. Strict "<": the best only improves.
        val newBest = alive && delayMs < sweep.bestMs
        if (newBest) {
            sweep.bestMs = delayMs
            sweep.bestId = node.id
        }
        val cc = node.countryCode.uppercase()
        val regionImproved = alive &&
            delayMs < (sweep.regionBestMs[cc] ?: Long.MAX_VALUE)
        if (regionImproved) sweep.regionBestMs[cc] = delayMs

        val favoriteIds = library.favorites
        val isFavorite = node.id in favoriteIds
        if (alive && isFavorite && delayMs < (sweep.regionBestMs[ServerLibrary.FAVORITES] ?: Long.MAX_VALUE)) {
            sweep.regionBestMs[ServerLibrary.FAVORITES] = delayMs
            findModeCard(regionCardTag(ServerLibrary.FAVORITES))?.let { card ->
                val count = ServerLibrary.members(allNodes, favoriteIds).size
                card.findViewById<TextView>(R.id.tvProto).text = "$count کانفیگ • ${delayMs} ms"
            }
        }
        val improvedCategories = if (alive) {
            ServerCategories.ALL.filter { cat ->
                cat.matches(node) && delayMs < (sweep.regionBestMs[cat.id] ?: Long.MAX_VALUE)
            }
        } else {
            emptyList()
        }
        improvedCategories.forEach { cat -> sweep.regionBestMs[cat.id] = delayMs }

        if (mode == MODE_SMART) return // summary card is derived at render time

        // MANUAL: update this node's card in place (no-op if it is
        // not in the current list).
        findModeCard(manualCardTag(node.id))?.let { card ->
            card.findViewById<TextView>(R.id.tvPing).text = if (alive) "$delayMs ms" else "Timeout"
            card.alpha = if (alive) 1f else 0.55f
        }
        if (newBest) moveBestBadge(node.id)

        // REGION & CATEGORIES: only an improvement of the pool's displayed best
        // repaints its subtitle ping.
        if (regionImproved) {
            findModeCard(regionCardTag(cc))?.let { card ->
                val count = allNodes.count { !it.isChain && it.countryCode.equals(cc, true) }
                card.findViewById<TextView>(R.id.tvProto).text = "$count کانفیگ • ${delayMs} ms"
            }
        }
        improvedCategories.forEach { cat ->
            findModeCard(regionCardTag(cat.id))?.let { card ->
                val count = ServerCategories.matchingNodes(cat, allNodes).size
                card.findViewById<TextView>(R.id.tvProto).text = "$count کانفیگ • ${delayMs} ms"
            }
        }

        // Open accordion dropdown: update this node's row and the auto row in place
        // without collapsing or rebuilding the drawer mid-sweep.
        val openKey = expandedPoolKey
        if (openKey != null) {
            val belongsToOpen = if (openKey == ServerLibrary.FAVORITES) isFavorite
            else if (CountryUi.isCategory(openKey)) {
                ServerCategories.findById(openKey)?.matches(node) == true
            } else {
                cc.equals(openKey, true)
            }
            if (belongsToOpen) {
                findModeCard(dropdownRowTag(openKey, node.id))?.let { row ->
                    row.findViewById<TextView>(R.id.tvPing).text = if (alive) "$delayMs ms" else "Timeout"
                    row.alpha = if (alive) 1f else 0.55f
                }
                sweep.regionBestMs[openKey]?.let { openBest ->
                    findModeCard(dropdownAutoRowTag(openKey))?.let { autoRow ->
                        autoRow.findViewById<TextView>(R.id.tvPing).text = "$openBest ms"
                    }
                }
                reorderOpenPoolDropdown(openKey, sweep)
            }
        }
    }

    // Re-sort the open dropdown's server rows after an in-place ping update,
    // so the drawer's order keeps matching the rule it was built with (see
    // populatePoolDropdown): the auto row stays at index 0, then alive rows
    // ascending by delay, unmeasured rows in the middle, timeouts last.
    // A view is only moved when it is not already at its target index, so
    // an already-ordered drawer is left untouched.
    private fun reorderOpenPoolDropdown(poolKey: String, sweep: ProgressiveSweep) {
        val container = findModeCard(regionDropdownTag(poolKey)) as? LinearLayout ?: return
        val autoTag = dropdownAutoRowTag(poolKey)
        val rowPrefix = dropdownRowTag(poolKey, "")
        var autoRow: View? = null
        val serverRows = ArrayList<Pair<View, Long?>>()
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            val tag = child.tag as? String ?: continue
            when {
                tag == autoTag -> autoRow = child
                tag.startsWith(rowPrefix) -> {
                    val nodeId = tag.removePrefix(rowPrefix)
                    serverRows.add(child to sweep.delays[nodeId])
                }
            }
        }
        if (serverRows.size <= 1) return
        val sortedRows = serverRows.sortedWith(
            compareBy<Pair<View, Long?>> { row ->
                val d = row.second
                when {
                    d != null && PingPolicy.isAlive(d) -> 0
                    d == null -> 1
                    else -> 2
                }
            }.thenBy { row ->
                val d = row.second
                if (d != null && PingPolicy.isAlive(d)) d else Long.MAX_VALUE
            }
        ).map { it.first }
        val ordered = ArrayList<View>(sortedRows.size + 1)
        autoRow?.let { ordered.add(it) }
        ordered.addAll(sortedRows)
        ordered.forEachIndexed { index, view ->
            if (container.indexOfChild(view) != index) {
                container.removeView(view)
                container.addView(view, index)
            }
        }
    }

    // Looks only inside modeList's current view tree, so cards from a
    // superseded build can't match.
    private fun findModeCard(tag: String): View? = modeList.findViewWithTag(tag)

    // Badge on exactly one manual card: hidden everywhere else,
    // which also clears any stale badge left by an earlier sweep's
    // list.
    private fun moveBestBadge(bestNodeId: String) {
        val bestTag = manualCardTag(bestNodeId)
        for (i in 0 until modeList.childCount) {
            val c = modeList.getChildAt(i)
            val t = c.tag as? String ?: continue
            if (!t.startsWith("node:")) continue
            c.findViewById<TextView>(R.id.tvBest).visibility =
                if (t == bestTag) View.VISIBLE else View.GONE
        }
    }

    private fun defaultModeSub(): String = when (mode) {
        MODE_REGION -> selectedRegion?.let { key ->
            if (key == MODE_WARP) {
                val delay = VrayVpnOrchestrator.getInstance(applicationContext)
                    .cachedWarpLastDelayMs()
                return if (delay > 0L) {
                    "WARP • Cloudflare WARP • MASQUE • $delay ms"
                } else {
                    "WARP • Cloudflare WARP • MASQUE"
                }
            }
            if (key == POOL_KEY_HOPS) {
                val pin = pinnedNodeIdForPool(key)
                val exit = quickHopExitFromPin(pin)
                when {
                    isQuickHopId(pin) && exit != null ->
                        "هاپ سریع: مبدا هوشمند ← ${CountryUi.flagEmoji(exit.countryCode)} ${exit.name}"
                    else -> {
                        val pinned = resolvedPinnedNode(key, poolNodesForKey(key))
                        if (pinned != null) "هاپ: ${pinned.name}"
                        else "هاپ — یک زنجیره یا هاپ سریع انتخاب کنید"
                    }
                }
            } else {
                val kind = if (CountryUi.isCategory(key)) "حالت" else "منطقه"
                val pinned = resolvedPinnedNode(key, poolNodesForKey(key))
                if (pinned != null) {
                    "$kind: ${CountryUi.nameFa(key)} • سرور: ${pinned.name}"
                } else {
                    "$kind: ${CountryUi.nameFa(key)} — بهترین کانفیگ این بخش وصل می‌شود"
                }
            }
        } ?: "مناطق و حالت‌ها — یک منطقه یا حالت از فهرست انتخاب کنید"
        MODE_MANUAL -> allNodes.firstOrNull { it.id == manualNodeId }?.let {
            "سرور انتخابی: ${it.name}"
        } ?: "حالت دستی — یک کانفیگ از فهرست انتخاب کنید"
        else -> "حالت هوشمند — سریع‌ترین سرور خودکار انتخاب می‌شود"
    }

    // ---------------------------------------------------------------- connect
    private fun onPowerTapped() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastPowerTapAtMs != 0L && now - lastPowerTapAtMs < POWER_TAP_DEBOUNCE_MS) return
        if (disconnecting) return
        lastPowerTapAtMs = now

        if (connected || connecting) {
            disconnect()
            return
        }
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(prepareIntent, REQ_VPN_PERMISSION)
        } else {
            startConnect()
        }
    }

    @Deprecated("VPN permission flow")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) {
                if (!connecting && !disconnecting && !connected) startConnect()
            } else {
                Toast.makeText(this, "بدون مجوز VPN اتصال ممکن نیست", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun armConnectTimeout(timeoutMs: Long) {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = scope.launch {
            delay(timeoutMs)
            if (connecting) showError("پاسخی از سرویس VPN نیامد — دوباره تلاش کنید")
        }
    }

    private fun startConnect() {
        // WARP selection whose feature disappeared under the user
        // (panel toggle flipped, or this ABI has no Aether binary)
        // must fail plainly — never silently connect to something else.
        if (isWarpSelected()) {
            if (!com.vray.vpn.service.AetherCoreManager.isBinaryBundled(this)) {
                showError("موتور WARP در این نسخه موجود نیست")
                return
            }
            if (!VrayVpnOrchestrator.getInstance(applicationContext)
                    .cachedWarpSettings().enabled
            ) {
                showError("حالت WARP در تنظیمات غیرفعال است")
                return
            }
        }
        // Manual mode without a chosen server must not silently
        // degrade into a Smart AUTO connect (the service reads a
        // missing node_id as AUTO) — the user would believe they are
        // on their picked server while connected to the fastest one.
        if (mode == MODE_MANUAL && manualNodeId.isNullOrBlank()) {
            showError("لطفاً ابتدا یک سرور را از لیست انتخاب کنید")
            return
        }
        val regionKey = if (mode == MODE_REGION) selectedRegion else null
        val regionPool = regionKey?.let { poolNodesForKey(it) }.orEmpty()
        val pinnedRegionNode = regionKey?.let { resolvedPinnedNode(it, regionPool) }

        if (regionKey == ServerLibrary.FAVORITES && regionPool.isEmpty()) {
            showError("سروری در علاقه‌مندی‌ها در دسترس نیست")
            return
        }
        val selectedCategory = regionKey?.let { ServerCategories.findById(it) }
        if (selectedCategory != null && regionPool.isEmpty()) {
            showError("هیچ سروری برای حالت «${selectedCategory.titleFa}» یافت نشد")
            return
        }

        // One target model for every entry point: an unpinned
        // region/category now goes to the service AS a pool, so the
        // service ranks the whole pool and fails over inside it —
        // previously the activity resolved one node itself and sent
        // it as a manual pick, losing category-wide failover.
        val hopsPin = if (regionKey == POOL_KEY_HOPS) {
            pinnedNodeIdForPool(POOL_KEY_HOPS)
        } else {
            null
        }
        if (mode == MODE_REGION && regionKey == POOL_KEY_HOPS &&
            hopsPin.isNullOrBlank()
        ) {
            // Hops group selected but nothing pinned: ask for the
            // quick-hop exit instead of silently connecting elsewhere.
            showQuickHopExitPickerDialog()
            return
        }

        val target = when (mode) {
            MODE_REGION -> when {
                isWarpSelected() -> ConnectionTarget.Warp
                regionKey == POOL_KEY_HOPS && isQuickHopId(hopsPin) ->
                    ConnectionTarget.QuickHop(hopsPin!!.removePrefix("chain:quick:"))
                regionKey != null ->
                    ConnectionTarget.Pool(regionKey, pinnedRegionNode?.id)
                else -> ConnectionTarget.Smart
            }
            MODE_MANUAL -> ConnectionTarget.Manual(manualNodeId)
            else -> ConnectionTarget.Smart
        }

        when (target) {
            is ConnectionTarget.Pool -> {
                val title = CountryUi.nameFa(target.poolKey)
                if (pinnedRegionNode != null) {
                    showConnecting("در حال اتصال به «${pinnedRegionNode.name}» ($title)…")
                } else {
                    showConnecting("در حال انتخاب بهترین کانفیگ $title…")
                }
            }
            is ConnectionTarget.Manual ->
                showConnecting("در حال اتصال به سرور انتخابی…")
            is ConnectionTarget.QuickHop ->
                showConnecting("در حال یافتن سریع‌ترین مبدأ برای هاپ سریع…")
            ConnectionTarget.Warp ->
                showConnecting("در حال اتصال به WARP…")
            ConnectionTarget.Smart ->
                showConnecting("در حال تست پینگ همه سرورها و انتخاب سریع‌ترین…")
        }

        if (runCatching { androidx.core.content.ContextCompat.startForegroundService(
                this, target.toServiceIntent(this)
            ) }.getOrNull() == null) {
            showError("اندروید اجازهٔ اجرای سرویس را نداد. دوباره تلاش کنید.")
            return
        }
        // Safety net only: if the service never reports back (crashed,
        // killed), don't leave the UI spinning forever. The state itself
        // still comes exclusively from the service's broadcasts. The
        // budget exceeds the service's own 90 s patient verify window
        // for manual picks (and is re-armed on STATE_VERIFYING).
        armConnectTimeout(
            if (mode == MODE_MANUAL || isWarpSelected() ||
                target is ConnectionTarget.QuickHop
            ) 105_000L else 70_000L
        )
    }

    private fun disconnect() {
        if (disconnecting) return
        disconnecting = true
        connected = false
        connecting = false
        stopComet()
        stopHalos()
        powerBtn.setBackgroundResource(R.drawable.bg_power_off)
        powerIcon.setImageResource(R.drawable.ic_power_orange)
        tvStatus.text = "● در حال قطع اتصال…"
        tvStatus.setTextColor(DISCONNECTED_STATUS_COLOR)
        tvPowerLabel.text = "در حال قطع اتصال…"
        setPowerSubImmediate("در حال بستن تونل امن…")

        connectTimeoutJob?.cancel()
        disconnectTimeoutJob?.cancel()
        disconnectTimeoutJob = scope.launch {
            delay(8_000)
            if (!disconnecting) return@launch
            // The tile or widget may have reconnected in the meantime and the
            // receiver ignores those broadcasts while disconnecting: trust the
            // service's live state instead of forcing "disconnected".
            val live = VpnStateStore.state.value
            when (live.state) {
                VrayVpnService.STATE_CONNECTED -> showConnected(live.nodeName, live.pingMs)
                VrayVpnService.STATE_CONNECTING, VrayVpnService.STATE_VERIFYING ->
                    showConnecting("در حال اتصال…")
                else -> applyDisconnectedUi()
            }
        }

        val intent = Intent(this, VrayVpnService::class.java).apply {
            action = VrayVpnService.ACTION_DISCONNECT
        }
        runCatching { startService(intent) }
            .onFailure { applyDisconnectedUi() }
    }

    // ------------------------------------------------------------ state UI
    private fun showConnecting(sub: String) {
        disconnectTimeoutJob?.cancel()
        val wasConnecting = connecting
        connecting = true
        disconnecting = false
        connected = false
        stopHalos()
        if (!wasConnecting) startComet()
        tvStatus.text = "● در حال اتصال…"
        tvStatus.setTextColor(DISCONNECTED_STATUS_COLOR)
        tvPowerLabel.text = "در حال اتصال…"
        setPowerSubImmediate(sub)
    }

    private fun showConnected(nodeName: String?, pingMs: Long) {
        connectTimeoutJob?.cancel()
        disconnectTimeoutJob?.cancel()
        val firstConnect = !connected
        connecting = false
        disconnecting = false
        stopComet()
        if (firstConnect) {
            connected = true
            popPower()
            startHalos(burst = true)
        }
        currentNodeName = nodeName ?: currentNodeName
        powerBtn.setBackgroundResource(R.drawable.bg_power_on)
        powerIcon.setImageResource(R.drawable.ic_power)
        tvStatus.text = "● متصل — تونل امن فعال"
        tvStatus.setTextColor(Color.parseColor("#FFFFFF"))
        tvPowerLabel.text = "متصل شد"
        if (pingMs > 0L) lastRenderedPingMs = pingMs
        setPowerSubImmediate(connectedSubText(pingMs))
    }

    private fun updateLivePing(pingMs: Long) {
        if (!connected || pingMs <= 0) return

        // Avoid rebuilding text and requesting layout for jitter that
        // the user cannot meaningfully distinguish.
        if (lastRenderedPingMs > 0L &&
            kotlin.math.abs(lastRenderedPingMs - pingMs) < 10L
        ) {
            return
        }

        lastRenderedPingMs = pingMs
        setPowerSubImmediate(connectedSubText(pingMs))
    }

    private fun connectedSubText(pingMs: Long): String {
        val name = currentNodeName?.let { "سرور: $it" } ?: "تونل فعال"
        val ping = if (pingMs in 1..PingPolicy.MAX_TIMEOUT_MS) " • پینگ ${pingMs}ms" else ""
        return "$name$ping — برای قطع اتصال دوباره بزنید"
    }

    private fun showError(message: String) {
        applyDisconnectedUi()
        setPowerSubImmediate("⚠ $message")
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun applyDisconnectedUi() {
        connectTimeoutJob?.cancel()
        disconnectTimeoutJob?.cancel()
        lastRenderedPingMs = -1L
        stopComet()
        stopHalos()
        connected = false
        connecting = false
        disconnecting = false
        currentNodeName = null
        powerBtn.setBackgroundResource(R.drawable.bg_power_off)
        powerIcon.setImageResource(R.drawable.ic_power_orange)
        tvStatus.text = "● قطع — آماده اتصال"
        tvStatus.setTextColor(DISCONNECTED_STATUS_COLOR)
        tvPowerLabel.text = "برای اتصال بزنید"
        setPowerSubImmediate(defaultModeSub())
    }

    companion object {
        private const val DISCONNECTED_STATUS_COLOR = 0xFFFFE0CC.toInt()
        private const val REQ_VPN_PERMISSION = 101
        private const val MODE_SMART = "smart"
        private const val SMART_WARP_ENABLED_KEY = "smart_warp_enabled"
        private const val MODE_REGION = "region"
        private const val MODE_MANUAL = "manual"
        private const val MODE_WARP = "warp"
        private const val POOL_KEY_HOPS = "__hops__"
        private const val POWER_TAP_DEBOUNCE_MS = 450L
        private const val STATE_STARTUP_AD_SHOWN = "state_startup_ad_shown"
        private const val STATE_PROMO_AD_COUNTED = "state_promo_ad_counted"
    }
}

/** Auto name for a manual hop: country path, de-duplicated with a
 *  Persian-digit suffix, capped at [maxLength]. */
internal fun uniqueManualHopName(
    countryNames: List<String>,
    existingNames: Collection<String>,
    maxLength: Int = 40
): String {
    val base = countryNames.joinToString(" ← ")
        .ifBlank { "هاپ دستی" }
        .take(maxLength)
    val used = existingNames.toSet()
    if (base !in used) return base
    val persianDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')
    fun persianNumber(value: Int): String =
        value.toString().map { digit ->
            if (digit in '0'..'9') persianDigits[digit - '0'] else digit
        }.joinToString("")
    var suffixNumber = 2
    while (true) {
        val suffix = " (${persianNumber(suffixNumber)})"
        val candidate = base.take((maxLength - suffix.length).coerceAtLeast(1)) + suffix
        if (candidate !in used) return candidate
        suffixNumber++
    }
}
