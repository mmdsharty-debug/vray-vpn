package com.vray.vpn.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.drawable.Drawable

/**
 * Busy indicator for the Ping / Update buttons (owner request,
 * reworked in 1.9.8): two gradient lines with a bright highlight
 * travelling AROUND the button's border while its action runs.
 *
 * Implementation notes:
 * - Drawn as the button's FOREGROUND, so it has zero layout impact
 *   (the 1.9.7 overlay-view version sized itself against the button
 *   and visibly shoved the layout around — removed).
 * - Each line is a rounded-rect stroke painted with a SweepGradient
 *   centred on the button; rotating the gradient's matrix moves the
 *   highlight along the border. The outer line and the inner line
 *   are phase-shifted by 180°, so the two highlights chase each
 *   other on opposite sides.
 * - Only the gradient matrix rotates — the strokes themselves are
 *   static rounded rects, so nothing clips or distorts at any angle.
 */
class BusyBorderDrawable(
    private val density: Float = android.content.res.Resources.getSystem().displayMetrics.density
) : Drawable() {

    /** Current rotation of the highlight, degrees. Driven by an
     *  external ValueAnimator; invalidates on change. */
    var angle: Float = 0f
        set(value) {
            field = value
            invalidateSelf()
        }

    private fun dp(v: Float) = v * density

    private val paintOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val paintInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val matrix = Matrix()

    // The two SweepGradients are built ONCE per bounds change (they
    // only depend on the centre); draw() then just rotates their
    // matrices. Previously draw() allocated two new native shaders
    // on every frame.
    private var outerShader: SweepGradient? = null
    private var innerShader: SweepGradient? = null
    private var cachedCx = 0f
    private var cachedCy = 0f
    private val outerRect = RectF()
    private val innerRect = RectF()
    private var outerRadius = 0f
    private var innerRadius = 0f

    // Sweep stops: mostly transparent, a rising orange segment, one
    // bright highlight peak, then a fall back to transparent.
    private val colors = intArrayOf(
        0x00E64A19, // transparent
        0x59E64A19, // faint orange
        0xFFE64A19.toInt(), // solid burnt orange
        0xFFFFCCBC.toInt(), // the highlight
        0xFFE64A19.toInt(),
        0x59E64A19,
        0x00E64A19
    )
    private val stops = floatArrayOf(0f, 0.52f, 0.68f, 0.75f, 0.82f, 0.93f, 1f)

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            outerShader = null
            innerShader = null
            return
        }
        cachedCx = bounds.exactCenterX()
        cachedCy = bounds.exactCenterY()
        outerRadius = dp(13f)
        innerRadius = (outerRadius - dp(4f)).coerceAtLeast(0f)
        paintOuter.strokeWidth = dp(2.5f)
        paintInner.strokeWidth = dp(2f)
        // Outer line (inset by half its stroke so it sits ON the edge)
        outerRect.set(
            bounds.left + dp(1.5f), bounds.top + dp(1.5f),
            bounds.right - dp(1.5f), bounds.bottom - dp(1.5f)
        )
        // Inner line, phase-shifted: its highlight is opposite.
        innerRect.set(
            bounds.left + dp(5.5f), bounds.top + dp(5.5f),
            bounds.right - dp(5.5f), bounds.bottom - dp(5.5f)
        )
        outerShader = SweepGradient(cachedCx, cachedCy, colors, stops)
            .also { paintOuter.shader = it }
        innerShader = SweepGradient(cachedCx, cachedCy, colors, stops)
            .also { paintInner.shader = it }
    }

    override fun draw(canvas: Canvas) {
        val os = outerShader ?: return
        val ins = innerShader ?: return

        matrix.reset()
        matrix.postRotate(angle, cachedCx, cachedCy)
        os.setLocalMatrix(matrix)
        canvas.drawRoundRect(outerRect, outerRadius, outerRadius, paintOuter)

        matrix.reset()
        matrix.postRotate(angle + 180f, cachedCx, cachedCy)
        ins.setLocalMatrix(matrix)
        canvas.drawRoundRect(innerRect, innerRadius, innerRadius, paintInner)
    }

    override fun setAlpha(alpha: Int) {
        paintOuter.alpha = alpha
        paintInner.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paintOuter.colorFilter = colorFilter
        paintInner.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}