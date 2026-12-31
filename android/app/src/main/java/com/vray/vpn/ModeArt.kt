package com.vray.vpn

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.Base64
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import org.json.JSONArray

internal object ModeArt {
    private const val PREFIX = "data:image/png;base64,"
    private val colors = Regex("#[a-fA-F0-9]{6}")

    fun parse(array: JSONArray): List<ServerCategory> = (0 until array.length()).mapNotNull { i ->
        val item = array.optJSONObject(i) ?: return@mapNotNull null
        val slug = item.optString("slug").trim()
        val title = item.optString("title").trim()
        if (slug.isEmpty() || title.isEmpty()) return@mapNotNull null
        ServerCategory(
            id = "cat_$slug", titleFa = title,
            icon = item.optString("icon").trim().ifEmpty { "⭐" },
            keywords = listOf(slug, title),
            imageData = item.optString("image_data").takeIf { it.startsWith(PREFIX) && it.length <= 43714 }.orEmpty(),
            subtitle = item.optString("subtitle").trim().take(90),
            accent = item.optString("accent").takeIf { colors.matches(it) }.orEmpty(),
            iconShape = item.optString("icon_shape", "rounded"),
            sortOrder = if (item.has("sort_order")) item.optInt("sort_order", Int.MAX_VALUE) else null
        )
    }

    private val images = object : android.util.LruCache<String, Bitmap>(512 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount + key.length * 2
    }

    fun trim() = images.evictAll()

    private fun thumbnail(data: String): Bitmap? {
        if (!data.startsWith(PREFIX) || data.length > 43714) return null
        images.get(data)?.let { return it }
        return runCatching {
            val bytes = Base64.decode(data.substring(PREFIX.length), Base64.DEFAULT)
            if (bytes.size > 32768) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outMimeType != "image/png" || bounds.outWidth !in 1..96 || bounds.outHeight !in 1..96) return null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { images.put(data, it) }
        }.getOrNull()
    }

    /** The caller binds the emoji first, so an unavailable bitmap is harmless. */
    fun bind(card: View, category: ServerCategory) {
        val tile = card.findViewById<View>(R.id.flagContainer)
        val density = tile.resources.displayMetrics.density
        fun dp(n: Int) = (n * density).toInt()
        val radius = when (category.iconShape) { "square" -> 0f; "circle" -> 20 * density; else -> 10 * density }
        val accent = if (colors.matches(category.accent)) Color.parseColor(category.accent)
            else card.context.getColor(R.color.orange)
        tile.layoutParams = tile.layoutParams.apply { width = dp(38); height = dp(38) }
        tile.background = GradientDrawable().apply {
            cornerRadius = radius
            setColor((accent and 0xffffff) or 0x21000000)
            setStroke(dp(2), accent)
        }
        tile.outlineProvider = ViewOutlineProvider.BACKGROUND
        tile.clipToOutline = true
        thumbnail(category.imageData)?.let { bmp ->
            card.findViewById<View>(R.id.tvFlag).visibility = View.GONE
            card.findViewById<ImageView>(R.id.ivFlag).apply {
                layoutParams = layoutParams.apply { width = dp(34); height = dp(34) }
                // Clip bitmap pixels as well as the frame. Software canvases
                // and some hardware renderers do not honor view outlines.
                val side = minOf(bmp.width, bmp.height)
                val square = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
                scaleType = ImageView.ScaleType.FIT_XY
                setImageDrawable(RoundedBitmapDrawableFactory.create(resources, square).apply {
                    when (category.iconShape) {
                        "circle" -> isCircular = true
                        "square" -> cornerRadius = 0f
                        else -> cornerRadius = side * (8f / 34f)
                    }
                })
                visibility = View.VISIBLE
            }
        }
        card.findViewById<android.widget.TextView>(R.id.tvModeSubtitle).apply {
            text = category.subtitle
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }
    }
}
