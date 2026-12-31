package com.vray.vpn.ui

import android.content.res.Resources
import android.graphics.*
import android.graphics.drawable.Drawable

/** Full-bleed flag with a fine inset rim. Shares the resource bitmap across cards. */
internal class CountryBadge(resources: Resources, bitmap: Bitmap) : Drawable() {
    private val box = RectF()
    private val radius = 7f * resources.displayMetrics.density
    private val flag = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x44ffffff
        strokeWidth = resources.displayMetrics.density
    }
    private val texture = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val src = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
    override fun onBoundsChange(bounds: Rect) {
        box.set(bounds)
        if (box.isEmpty) return
        texture.setLocalMatrix(Matrix().apply { setRectToRect(src, box, Matrix.ScaleToFit.FILL) })
        flag.shader = texture
        shade.shader = LinearGradient(box.left, box.top, box.left, box.bottom,
            intArrayOf(0x35ffffff, 0x00ffffff, 0x00000000, 0x28000000),
            floatArrayOf(0f, .38f, .62f, 1f), Shader.TileMode.CLAMP)
    }
    override fun draw(canvas: Canvas) {
        canvas.drawRoundRect(box, radius, radius, flag)
        canvas.drawRoundRect(box, radius, radius, shade)
        val edge = rim.strokeWidth / 2
        canvas.drawRoundRect(box.left + edge, box.top + edge, box.right - edge, box.bottom - edge,
            radius - edge, radius - edge, rim)
    }
    override fun setAlpha(alpha: Int) {
        flag.alpha = alpha
        shade.alpha = alpha
        rim.alpha = 68 * alpha / 255
        invalidateSelf()
    }
    override fun setColorFilter(filter: ColorFilter?) { flag.colorFilter = filter; invalidateSelf() }
    @Deprecated("Android no longer uses this value")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
