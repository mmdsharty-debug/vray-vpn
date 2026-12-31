package com.vray.vpn.ui

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Carries a snapshot of the old-theme screen across Activity.recreate() and fades it out over
 * the freshly created activity, giving a real crossfade. The toggle's own area is punched out
 * of the snapshot so the live toggle of the new activity can animate in sync with the fade.
 */
object ThemeCrossfade {
    /** Crossfade length; roughly matches the toggle's sky/bezel transition. */
    private const val FADE_MS = 700L

    private var snapshot: android.graphics.Bitmap? = null

    private val expiry = Runnable { snapshot = null }
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun clear() {
        handler.removeCallbacks(expiry)
        snapshot = null
    }

    /**
     * Call right before recreate(). [hole] (the toggle) is cut out of the snapshot as a pill
     * shape, so the new activity's toggle shows through the overlay.
     */
    fun capture(activity: android.app.Activity, hole: View? = null) {
        val decor = activity.window.decorView
        // Drop any stale overlay from a previous capture so a rapid
        // double-toggle cannot stack overlays in the decor.
        (decor as? android.view.ViewGroup)?.let { group ->
            for (i in group.childCount - 1 downTo 0) {
                val child = group.getChildAt(i)
                if (child.tag == OVERLAY_TAG) {
                    child.animate().cancel()
                    (child as? android.widget.ImageView)?.setImageDrawable(null)
                    group.removeView(child)
                }
            }
        }
        clear()
        val manager = activity.getSystemService(android.app.ActivityManager::class.java)
        if (manager?.isLowRamDevice == true ||
            android.app.ActivityManager.MemoryInfo().also { manager?.getMemoryInfo(it) }.lowMemory) return
        snapshot = try {
            if (decor.width <= 0 || decor.height <= 0) null else {
                // Bound the temporary ARGB overlay to about 3 MiB on large screens.
                val scale = kotlin.math.sqrt(786432.0 / decor.width / decor.height).coerceAtMost(1.0)
                val b = android.graphics.Bitmap.createBitmap(
                    (decor.width * scale).toInt().coerceAtLeast(1),
                    (decor.height * scale).toInt().coerceAtLeast(1),
                    android.graphics.Bitmap.Config.ARGB_8888
                )
                val canvas = Canvas(b)
                canvas.scale(b.width.toFloat() / decor.width, b.height.toFloat() / decor.height)
                decor.draw(canvas)
                if (hole != null && hole.width > 0 && hole.height > 0) {
                    val loc = IntArray(2)
                    hole.getLocationInWindow(loc)
                    // getLocationInWindow includes the press-scale; undo it so the hole
                    // matches the view's resting (scale 1) bounds in the new activity.
                    val w = hole.width.toFloat()
                    val h = hole.height.toFloat()
                    val left = loc[0] - w * (1f - hole.scaleX) / 2f
                    val top = loc[1] - h * (1f - hole.scaleY) / 2f
                    val clear = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = android.graphics.PorterDuffXfermode(
                            android.graphics.PorterDuff.Mode.CLEAR
                        )
                    }
                    canvas.drawRoundRect(
                        RectF(left, top, left + w, top + h), h / 2f, h / 2f, clear
                    )
                }
                b
            }
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: RuntimeException) {
            null
        }
        if (snapshot != null) handler.postDelayed(expiry, 2500L)
    }

    /**
     * Call in onCreate after setContentView. Returns false (and does nothing) when there is no
     * pending snapshot. Otherwise returns true and, on the first frame of the new activity,
     * invokes [onStart] and starts the fade together — start the toggle animation in [onStart].
     */
    fun play(activity: android.app.Activity, onStart: () -> Unit = {}): Boolean {
        val b = snapshot ?: return false
        clear()
        val decor = activity.window.decorView as? android.view.ViewGroup ?: return false
        val overlay = android.widget.ImageView(activity)
        overlay.tag = OVERLAY_TAG
        overlay.scaleType = android.widget.ImageView.ScaleType.FIT_XY
        overlay.setImageBitmap(b)
        decor.addView(
            overlay,
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        // Posted so both animations begin once the new window is actually laid out, instead of
        // losing their first frames to activity start-up.
        overlay.post {
            if (activity.isFinishing || activity.isDestroyed || overlay.parent !== decor) {
                decor.removeView(overlay)
                overlay.setImageBitmap(null)
                return@post
            }
            onStart()
            overlay.animate().alpha(0f).setDuration(FADE_MS).withEndAction {
                decor.removeView(overlay)
                // Release the bitmap reference promptly at the end of
                // the fade instead of holding it until GC pressure.
                overlay.setImageBitmap(null)
            }.start()
        }
        return true
    }

    private const val OVERLAY_TAG = "theme_crossfade_overlay"
}

class DayNightToggleView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Current state. */
    var isNight: Boolean = false
        private set

    /** Fired ONLY on user tap, after the state flips and the animation starts. */
    var onNightChanged: ((Boolean) -> Unit)? = null

    /**
     * Fired exactly once per user tap, when the knob slide and the sun/moon eclipse of that tap
     * have completed (~1150 ms). Never fired for programmatic setNight() calls.
     */
    var onToggleAnimationEnd: (() -> Unit)? = null

    private var endSignalPending = false
    private val endSignal = Runnable {
        if (endSignalPending) {
            endSignalPending = false
            if (attached) onToggleAnimationEnd?.invoke()
        }
    }

    private fun cancelEndSignal() {
        endSignalPending = false
        removeCallbacks(endSignal)
    }

    private fun armEndSignal() {
        removeCallbacks(endSignal)
        endSignalPending = true
        postDelayed(endSignal, 1150L)
    }

    // ---------------------------------------------------------------- interpolators

    private class SampledInterpolator(private val points: FloatArray) : TimeInterpolator {
        override fun getInterpolation(input: Float): Float {
            val n = points.size - 1
            if (input <= 0f) return points[0]
            if (input >= 1f) return points[n]
            val pos = input * n
            val i = pos.toInt().coerceIn(0, n - 1)
            val f = pos - i
            return points[i] + (points[i + 1] - points[i]) * f
        }
    }

    private val easeOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val easeIn = PathInterpolator(0.55f, 0f, 0.75f, 0.2f)
    private val linear = LinearInterpolator()
    private val springSoft = SampledInterpolator(
        floatArrayOf(
            0f, 0.0454f, 0.1554f, 0.2976f, 0.4484f, 0.592f, 0.7189f, 0.8242f, 0.9067f, 0.9677f,
            1.0096f, 1.0358f, 1.0495f, 1.0542f, 1.0526f, 1.0471f, 1.0396f, 1.0314f, 1.0235f,
            1.0164f, 1.0105f, 1.0058f, 1.0023f, 0.9998f, 0.9983f, 0.9974f, 0.9971f, 0.9971f,
            0.9974f, 0.9978f, 0.9982f, 0.9986f, 0.999f, 0.9994f, 0.9996f, 0.9998f, 1f, 1.0001f,
            1.0001f, 1.0002f, 1f
        )
    )
    private val springBouncy = SampledInterpolator(
        floatArrayOf(
            0f, 0.0563f, 0.1961f, 0.3793f, 0.5734f, 0.7545f, 0.9073f, 1.024f, 1.1031f, 1.1475f,
            1.1628f, 1.1562f, 1.135f, 1.1058f, 1.0742f, 1.0441f, 1.0184f, 0.9985f, 0.9847f,
            0.9767f, 0.9736f, 0.9742f, 0.9774f, 0.982f, 0.9872f, 0.9921f, 0.9964f, 0.9998f,
            1.0022f, 1.0037f, 1.0043f, 1.0043f, 1.0038f, 1.0031f, 1.0022f, 1.0014f, 1.0007f,
            1.0001f, 0.9997f, 0.9994f, 1f
        )
    )

    // ---------------------------------------------------------------- static scene data

    // x, y, size(s or r), twinkle seconds ; first 5 are sparkles
    private val starX = floatArrayOf(70f, 160f, 232f, 250f, 120f, 48f, 110f, 200f, 296f, 180f, 82f, 288f)
    private val starY = floatArrayOf(70f, 92f, 72f, 160f, 175f, 130f, 40f, 130f, 108f, 205f, 205f, 45f)
    private val starS = floatArrayOf(7f, 5f, 6f, 8f, 5f, 2.4f, 1.8f, 2.2f, 1.6f, 1.8f, 1.6f, 1.4f)
    private val starDur = floatArrayOf(3.2f, 2.6f, 3.8f, 3.1f, 2.9f, 2.2f, 2.7f, 3.4f, 2.4f, 3.0f, 2.5f, 3.6f)

    private val cloud1 = floatArrayOf(
        230f, 232f, 42f, 310f, 205f, 48f, 388f, 172f, 54f, 462f, 110f, 70f,
        528f, 48f, 72f, 480f, 262f, 100f, 540f, 150f, 60f
    )
    private val cloud2 = floatArrayOf(
        180f, 248f, 40f, 262f, 228f, 44f, 345f, 212f, 46f, 428f, 180f, 54f,
        505f, 118f, 66f, 548f, 62f, 58f, 500f, 252f, 90f
    )
    private val cloud3 = floatArrayOf(
        118f, 268f, 42f, 200f, 254f, 42f, 285f, 246f, 44f, 370f, 238f, 46f,
        452f, 208f, 52f, 530f, 150f, 66f, 510f, 262f, 85f
    )
    private val cloudColors = intArrayOf(0xFFA9C8E7.toInt(), 0xFFD2E4F5.toInt(), 0xFFF1F7FC.toInt())
    private val cloudSinkX = floatArrayOf(14f, 10f, 6f) // cqw, index 0 = layer 1
    private val cloudSinkY = floatArrayOf(60f, 54f, 50f)
    private val cloudPeriodMs = longArrayOf(11000L, 9000L, 8000L)
    private val cloudPhaseMs = longArrayOf(4000L, 2000L, 0L)

    private val craterL = floatArrayOf(0.42f, 0.20f, 0.64f)
    private val craterT = floatArrayOf(0.15f, 0.52f, 0.52f)
    private val craterS = floatArrayOf(0.17f, 0.34f, 0.25f)

    private val haloSpread = floatArrayOf(34f, 24f, 15f, 7f)

    private val sqT = floatArrayOf(0f, 0.25f, 0.55f, 0.75f, 1f)
    private val sqX = floatArrayOf(1f, 1.14f, 0.94f, 1.02f, 1f)
    private val sqY = floatArrayOf(1f, 0.88f, 1.06f, 0.98f, 1f)

    // ---------------------------------------------------------------- animated fields

    private var knobT = 0f            // 0 day (left) .. 1 night (right)
    private var squashX = 1f
    private var squashY = 1f
    private var sunRot = 0f
    private var sunAlpha = 1f
    private var moonT = 1f            // 1 = parked outside (day), 0 = covering (night)
    private var skyAlpha = 0f
    private var bezelT = 0f
    private var haloScale = 1f
    private val starT = FloatArray(12)      // 0 hidden .. 1 shown
    private val starA = FloatArray(12)
    private val cloudT = FloatArray(3)      // 0 day .. 1 sunk

    private var timeMs = System.nanoTime() / 1_000_000L
    private var nightStartMs = 0L

    private var transition: ValueAnimator? = null

    // ---------------------------------------------------------------- geometry / paints

    private var inset = 0f
    private var pw = 0f
    private var ph = 0f
    private var c = 1f      // pill-local cqw in px
    private var k = 1f      // design px -> px
    private var cloudShift = 0f // design px, anchors clouds to the right edge
    private var knobD = 0f
    private var knobR = 0f
    private var knobOriginX = 0f
    private var knobTravel = 0f

    private val bezelRect = RectF()
    private val pillRect = RectF()
    private val pillPath = Path()
    private val knobPath = Path()
    private val sparklePath = Path().apply {
        moveTo(0f, -1f)
        quadTo(0.12f, -0.12f, 1f, 0f)
        quadTo(0.12f, 0.12f, 0f, 1f)
        quadTo(-0.12f, 0.12f, -1f, 0f)
        quadTo(-0.12f, -0.12f, 0f, -1f)
        close()
    }

    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bezelHiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3A77B6.toInt() }
    private val nightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1C1E27.toInt() }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val shootPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; alpha = (0.075f * 255).toInt()
    }
    private val knobShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF3C22F.toInt() }
    private val sunHiPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sunShadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sunRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.argb(56, 190, 120, 0)
    }
    private val moonPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val moonLightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val moonShadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val moonRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.argb(31, 0, 0, 0)
    }
    private val craterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8E96AC.toInt() }
    private val craterLipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 255, 255, 255) }
    private val craterShadePaints = Array(3) { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val cloudPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val innerTopPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val innerBottomPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // ---------------------------------------------------------------- ticker

    private var attached = false
    private var lastShadowBezelBucket = -1
    private val visibleBounds = android.graphics.Rect()
    private val scrollListener = android.view.ViewTreeObserver.OnScrollChangedListener { updateTicker() }
    private var ticking = false
    private var allowMotion = true
    var animateOnClick = true

    private fun motionEnabled(): Boolean =
        android.provider.Settings.Global.getFloat(context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f &&
            context.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode != true

    // Slow ambient movement needs no per-vsync callback. The one transition
    // animator schedules its own frames. No idle work when scrolled off screen.
    private val tick = object : Runnable {
        override fun run() {
            ticking = false
            if (!canTick()) return
            invalidate()
            updateTicker()
        }
    }

    private fun canTick() = attached && allowMotion && transition == null &&
        hasWindowFocus() && windowVisibility == VISIBLE && isShown && getLocalVisibleRect(visibleBounds)

    private fun updateTicker() {
        val should = canTick()
        if (should == ticking) return
        ticking = should
        if (should) postDelayed(tick, 80L) else removeCallbacks(tick)
    }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "حالت شب"
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Switch::class.java.name
        info.isCheckable = true
        info.isChecked = isNight
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        allowMotion = motionEnabled()
        viewTreeObserver.addOnScrollChangedListener(scrollListener)
        updateTicker()
    }

    override fun onDetachedFromWindow() {
        attached = false
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnScrollChangedListener(scrollListener)
        downInside = false
        animate().cancel()
        scaleX = 1f
        scaleY = 1f
        cancelEndSignal()
        updateTicker()
        cancelAll()
        snap()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) allowMotion = motionEnabled()
        updateTicker()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateTicker()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateTicker()
    }

    // ---------------------------------------------------------------- measure / size

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val w: Int
        val h: Int
        if (wMode == MeasureSpec.EXACTLY && hMode == MeasureSpec.EXACTLY) {
            w = wSize; h = hSize
        } else if (wMode == MeasureSpec.EXACTLY) {
            w = wSize
            h = resolveSize(w * 243 / 530, heightMeasureSpec)
        } else if (hMode == MeasureSpec.EXACTLY) {
            h = hSize
            w = resolveSize(h * 530 / 243, widthMeasureSpec)
        } else {
            val desired = (160f * resources.displayMetrics.density).toInt()
            w = resolveSize(desired, widthMeasureSpec)
            h = resolveSize(w * 243 / 530, heightMeasureSpec)
        }
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val cqw = w / 100f
        inset = 2.2f * cqw
        pw = (w - 2 * inset).coerceAtLeast(1f)
        ph = (h - 2 * inset).coerceAtLeast(1f)
        // The scene (design 530x243 == 100 x 45.85 cqw) is scaled from the pill height so the
        // knob stays vertically centred; knob travel fills the remaining width (54.14 cqw at
        // the design aspect).
        k = ph / 243f
        c = k * 5.3f
        cloudShift = pw / k - 530f
        knobD = 37.5f * c
        knobR = knobD / 2f
        knobOriginX = 4.18f * c
        knobTravel = (pw - 2 * knobOriginX - knobD).coerceAtLeast(0f)
        lastShadowBezelBucket = -1

        bezelRect.set(0f, 0f, w.toFloat(), h.toFloat())
        pillRect.set(0f, 0f, pw, ph)
        pillPath.reset()
        pillPath.addRoundRect(pillRect, ph / 2f, ph / 2f, Path.Direction.CW)
        knobPath.reset()
        knobPath.addCircle(0f, 0f, knobR, Path.Direction.CW)

        bezelHiPaint.strokeWidth = 0.3f * cqw
        bezelHiPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.3f, Color.argb(230, 255, 255, 255), Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )

        shootPaint.shader = LinearGradient(
            0f, 0f, 12f * c, 0f, Color.argb(242, 255, 255, 255), Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )

        val blur = 2.2f * c
        val sr = knobR + blur
        val inner = ((knobR - blur) / sr).coerceIn(0f, 0.99f)
        knobShadowPaint.shader = RadialGradient(
            0f, 0f, sr,
            intArrayOf(Color.argb(89, 0, 0, 0), Color.argb(89, 0, 0, 0), Color.TRANSPARENT),
            floatArrayOf(0f, inner, 1f), Shader.TileMode.CLAMP
        )

        sunHiPaint.shader = RadialGradient(
            -0.3f * knobR, -0.35f * knobR, knobR,
            Color.argb(140, 255, 240, 170), Color.argb(0, 255, 240, 170), Shader.TileMode.CLAMP
        )
        sunShadePaint.shader = LinearGradient(
            0f, 0f, 0f, knobR, Color.argb(0, 210, 130, 0), Color.argb(89, 210, 130, 0),
            Shader.TileMode.CLAMP
        )
        sunRimPaint.strokeWidth = 0.5f * c
        moonRimPaint.strokeWidth = 0.4f * c

        moonPaint.shader = RadialGradient(
            -0.15f * knobD, -0.2f * knobD, knobD * 0.75f,
            intArrayOf(0xFFE4E5E8.toInt(), 0xFFC7C9CE.toInt(), 0xFFA9ABB2.toInt()),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        moonLightPaint.shader = LinearGradient(
            0f, -knobR, 0f, -knobR * 0.4f, Color.argb(90, 255, 255, 255), Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        moonShadePaint.shader = LinearGradient(
            0f, knobR * 0.2f, 0f, knobR, Color.argb(0, 60, 65, 80), Color.argb(77, 60, 65, 80),
            Shader.TileMode.CLAMP
        )
        for (i in 0 until 3) {
            val r = craterS[i] * knobD / 2f
            val cx = (craterL[i] + craterS[i] / 2f - 0.5f) * knobD
            val cy = (craterT[i] + craterS[i] / 2f - 0.5f) * knobD
            craterShadePaints[i].shader = RadialGradient(
                cx + 0.25f * r, cy + 0.25f * r, r * 1.3f,
                intArrayOf(Color.argb(0, 40, 50, 80), Color.argb(0, 40, 50, 80), Color.argb(115, 40, 50, 80)),
                floatArrayOf(0f, 0.68f, 1f), Shader.TileMode.CLAMP
            )
        }

        innerTopPaint.shader = LinearGradient(
            0f, 0f, 0f, 4f * c, Color.argb(82, 0, 0, 0), Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
        innerBottomPaint.shader = LinearGradient(
            0f, ph - 2f * c, 0f, ph, Color.argb(0, 255, 255, 255), Color.argb(64, 255, 255, 255),
            Shader.TileMode.CLAMP
        )
    }

    // ---------------------------------------------------------------- state

    /** Set the state; animate=true runs the full choreography, false snaps instantly. */
    fun setNight(night: Boolean, animate: Boolean) {
        if (night == isNight && animate) return
        cancelEndSignal()
        isNight = night
        allowMotion = motionEnabled()
        if (animate && allowMotion && attached) startChoreography() else {
            cancelAll()
            snap()
        }
        invalidate()
    }

    private fun cancelAll() {
        transition?.cancel()
        transition = null
    }

    private fun snap() {
        val n = isNight
        knobT = if (n) 1f else 0f
        squashX = 1f; squashY = 1f
        sunRot = if (n) 120f else 0f
        sunAlpha = if (n) 0f else 1f
        moonT = if (n) 0f else 1f
        skyAlpha = if (n) 1f else 0f
        bezelT = if (n) 1f else 0f
        haloScale = 1f
        for (i in 0 until 12) {
            starT[i] = if (n) 1f else 0f
            starA[i] = if (n) 1f else 0f
        }
        for (i in 0 until 3) cloudT[i] = if (n) 1f else 0f
        nightStartMs = System.nanoTime() / 1_000_000L
    }

    // One clock for the entire scene instead of one animator per element.
    private fun startChoreography() {
        cancelAll()
        val n = isNight
        val startKnob = knobT
        val startMoon = moonT
        val startSun = sunRot
        val startSky = skyAlpha
        val startBezel = bezelT
        val startStars = starT.copyOf()
        val startAlpha = starA.copyOf()
        val startClouds = cloudT.copyOf()
        if (n) nightStartMs = System.nanoTime() / 1_000_000L
        val length = if (n) 1745L else 1280L
        val clock = ValueAnimator.ofFloat(0f, 1f)
        transition = clock
        updateTicker()
        clock.duration = length
        clock.interpolator = linear
        clock.addUpdateListener {
            val ms = it.animatedFraction * length
            fun step(dur: Int, offset: Int, curve: TimeInterpolator) =
                curve.getInterpolation(((ms - offset) / dur).coerceIn(0f, 1f))
            fun toMode(from: Float, fraction: Float) = from + ((if (n) 1f else 0f) - from) * fraction
            val slide = step(900, 0, springSoft)
            knobT = toMode(startKnob, slide)
            sunRot = startSun + ((if (n) 120f else 0f) - startSun) * slide
            sunAlpha = if (n && ms >= 1000f) 0f else 1f
            moonT = 1f - toMode(1f - startMoon, if (n) step(1000,80,springSoft) else step(700,0,easeIn))
            skyAlpha = toMode(startSky, step(700,0,easeOut))
            bezelT = toMode(startBezel, step(900,0,easeOut))
            applySquash(step(800,0,linear))
            haloScale = 0.75f + 0.25f * step(1100,150,easeOut)
            for (i in starT.indices) {
                val offset = if (n) 250 + 45 * i else 15 * i
                starT[i] = toMode(startStars[i], if (n) step(1000,offset,springBouncy) else step(450,offset,easeIn))
                starA[i] = toMode(startAlpha[i], step(if (n) 500 else 300,offset,easeOut))
            }
            for (i in cloudT.indices) {
                val lag = 2 - i
                cloudT[i] = toMode(startClouds[i], if (n) step(600+50*lag,60*lag,easeIn)
                    else step(1100,40+70*lag,springBouncy))
            }
            invalidate()
        }
        clock.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                transition = null
                updateTicker()
            }
        })
        clock.start()
    }

    private fun applySquash(p: Float) {
        var seg = 0
        while (seg < 3 && p > sqT[seg + 1]) seg++
        val span = sqT[seg + 1] - sqT[seg]
        val local = ((p - sqT[seg]) / span).coerceIn(0f, 1f)
        val e = easeOut.getInterpolation(local)
        squashX = sqX[seg] + (sqX[seg + 1] - sqX[seg]) * e
        squashY = sqY[seg] + (sqY[seg + 1] - sqY[seg]) * e
    }

    // ---------------------------------------------------------------- touch

    private var downInside = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downInside = true
                animate().scaleX(0.975f).scaleY(0.975f).setDuration(120).start()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val inside = event.x >= 0f && event.x <= width && event.y >= 0f && event.y <= height
                if (downInside && !inside) {
                    downInside = false
                    animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                val inside = event.x >= 0f && event.x <= width && event.y >= 0f && event.y <= height
                if (downInside && inside) performClick()
                downInside = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                downInside = false
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        super.performClick()
        setNight(!isNight, animateOnClick)
        if (onToggleAnimationEnd != null) armEndSignal()
        onNightChanged?.invoke(isNight)
        return true
    }

    // ---------------------------------------------------------------- draw

    private fun lerpColor(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val aa = Color.alpha(a) + ((Color.alpha(b) - Color.alpha(a)) * f).toInt()
        val r = Color.red(a) + ((Color.red(b) - Color.red(a)) * f).toInt()
        val g = Color.green(a) + ((Color.green(b) - Color.green(a)) * f).toInt()
        val bl = Color.blue(a) + ((Color.blue(b) - Color.blue(a)) * f).toInt()
        return Color.argb(aa, r, g, bl)
    }

    private fun alphaInt(a: Float): Int = (a * 255f + 0.5f).toInt().coerceIn(0, 255)

    /** 0 -> 1 -> 0 over one loop, ease-in-out within each half. */
    private fun osc(phase: Float): Float = (0.5 - 0.5 * cos(2.0 * PI * phase)).toFloat()

    private fun loopPhase(offsetMs: Long, periodMs: Long): Float {
        var m = (timeMs + offsetMs) % periodMs
        if (m < 0) m += periodMs
        return m.toFloat() / periodMs.toFloat()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pw <= 0f || ph <= 0f) return
        if (allowMotion) timeMs = System.nanoTime() / 1_000_000L
        val w = width.toFloat()
        val h = height.toFloat()

        // 1. Bezel + pill base
        bezelPaint.color = lerpColor(0xFFF6F6F6.toInt(), 0xFF2C2E37.toInt(), bezelT)
        canvas.drawRoundRect(bezelRect, h / 2f, h / 2f, bezelPaint)
        val hs = bezelHiPaint.strokeWidth / 2f
        bezelHiPaint.alpha = alphaInt(1f - 0.85f * bezelT)
        canvas.drawRoundRect(hs, hs, w - hs, h - hs, h / 2f, h / 2f, bezelHiPaint)

        canvas.save()
        canvas.translate(inset, inset)

        // setShadowLayer re-rasterizes the shadow — only pay for it
        // when the bezel value actually moved a bucket.
        val shadowBucket = (bezelT * 20f).toInt()
        if (shadowBucket != lastShadowBezelBucket) {
            lastShadowBezelBucket = shadowBucket
            pillPaint.setShadowLayer(
                0.8f * c, 0f, 0.4f * c, Color.argb(alphaInt(0.14f + 0.3f * bezelT), 0, 0, 0)
            )
        }
        canvas.drawRoundRect(pillRect, ph / 2f, ph / 2f, pillPaint)
        canvas.clipPath(pillPath)

        // 2. Night sky
        if (skyAlpha > 0f) {
            nightPaint.alpha = alphaInt(skyAlpha)
            canvas.drawRect(0f, 0f, pw, ph, nightPaint)
        }

        // 3. Stars
        for (i in 0 until 12) {
            val a = starA[i]
            if (a <= 0.002f) continue
            val o = osc(loopPhase(370L * i, (starDur[i] * 1000f).toLong()))
            val t = starT[i]
            val scale = ((0.2f + 0.8f * t) * (1f - 0.45f * o)).coerceAtLeast(0f)
            val rot = -90f * (1f - t) + 45f * o
            starPaint.alpha = alphaInt(a * (1f - 0.7f * o))
            canvas.save()
            canvas.translate(starX[i] * k, (starY[i] - 6f * (1f - t)) * k)
            canvas.rotate(rot)
            if (i < 5) {
                val s = starS[i] * k * scale
                canvas.scale(s, s)
                canvas.drawPath(sparklePath, starPaint)
            } else {
                canvas.drawCircle(0f, 0f, starS[i] * k * scale, starPaint)
            }
            canvas.restore()
        }

        // 4. Shooting star
        if (isNight) {
            val el = timeMs - nightStartMs - 1100L
            if (el >= 0L) {
                val p = (el % 7000L).toFloat() / 7000f
                if (p >= 0.02f && p <= 0.09f) {
                    val f = (p - 0.02f) / 0.07f
                    canvas.save()
                    canvas.translate(8f * c, 8f * c)
                    canvas.rotate(16f)
                    canvas.translate((-8f + 36f * f) * c, 0f)
                    canvas.scale(0.3f + 0.7f * f, 1f)
                    canvas.drawRect(0f, -0.2f * c, 12f * c, 0.2f * c, shootPaint)
                    canvas.restore()
                }
            }
        }

        // 5. Halo + knob
        val kx = knobOriginX + knobTravel * knobT + knobR
        val ky = ph / 2f

        canvas.save()
        canvas.scale(haloScale, haloScale, kx, ky)
        for (i in 0 until 4) {
            canvas.drawCircle(kx, ky, knobR + haloSpread[i] * c, haloPaint)
        }
        canvas.restore()

        canvas.save()
        canvas.translate(kx, ky)
        canvas.scale(squashX, squashY)

        canvas.save()
        canvas.translate(0.8f * c, 1.4f * c)
        canvas.drawCircle(0f, 0f, knobR + 2.2f * c, knobShadowPaint)
        canvas.restore()

        canvas.clipPath(knobPath)

        if (sunAlpha > 0f) {
            val sa = alphaInt(sunAlpha)
            sunPaint.alpha = sa
            sunHiPaint.alpha = sa
            sunShadePaint.alpha = sa
            sunRimPaint.alpha = sa
            canvas.save()
            canvas.rotate(sunRot)
            canvas.drawCircle(0f, 0f, knobR, sunPaint)
            canvas.drawCircle(0f, 0f, knobR, sunHiPaint)
            canvas.drawCircle(0f, 0f, knobR, sunShadePaint)
            canvas.drawCircle(0f, 0f, knobR - sunRimPaint.strokeWidth / 2f, sunRimPaint)
            canvas.restore()
        }

        if (moonT < 1.04f) {
            canvas.save()
            canvas.translate(1.05f * knobD * moonT, 0f)
            canvas.rotate(90f * moonT)
            canvas.drawCircle(0f, 0f, knobR, moonPaint)
            canvas.drawCircle(0f, 0f, knobR, moonLightPaint)
            canvas.drawCircle(0f, 0f, knobR, moonShadePaint)
            for (i in 0 until 3) {
                val r = craterS[i] * knobD / 2f
                val cx = (craterL[i] + craterS[i] / 2f - 0.5f) * knobD
                val cy = (craterT[i] + craterS[i] / 2f - 0.5f) * knobD
                canvas.drawCircle(cx, cy + 0.08f * r, r, craterLipPaint)
                canvas.drawCircle(cx, cy, r, craterPaint)
                canvas.drawCircle(cx, cy, r, craterShadePaints[i])
            }
            canvas.drawCircle(0f, 0f, knobR - moonRimPaint.strokeWidth / 2f, moonRimPaint)
            canvas.restore()
        }
        canvas.restore()

        // 6. Clouds (layer 1 -> 3)
        for (l in 0 until 3) {
            val arr = if (l == 0) cloud1 else if (l == 1) cloud2 else cloud3
            val t = cloudT[l]
            val drift = -7f * osc(loopPhase(cloudPhaseMs[l], cloudPeriodMs[l]))
            cloudPaint.color = cloudColors[l]
            canvas.save()
            canvas.translate(cloudSinkX[l] * c * t + drift * k, cloudSinkY[l] * c * t)
            var j = 0
            while (j < arr.size) {
                canvas.drawCircle((arr[j] + cloudShift) * k, arr[j + 1] * k, arr[j + 2] * k, cloudPaint)
                j += 3
            }
            canvas.restore()
        }

        // 7. Inner shadow overlay
        canvas.drawRect(0f, 0f, pw, 4f * c, innerTopPaint)
        canvas.drawRect(0f, ph - 2f * c, pw, ph, innerBottomPaint)

        canvas.restore()
    }
}