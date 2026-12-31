package com.vray.vpn.network

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class AdsFrequencyCap(
    val maxTotalShows: Int? = null,
    val windowSeconds: Int? = null,
    val maxShowsPerWindow: Int? = null,
    val capEpoch: Int = 1
) {
    fun hasLimits(): Boolean =
        maxTotalShows != null || (windowSeconds != null && maxShowsPerWindow != null)
}

data class AdsSettings(
    val startup: StartupAd = StartupAd(),
    val promoButtons: List<PromoButtonAd> = emptyList()
) {
    /** Backward-compatible view of the primary promo button. */
    val promoButton: PromoButtonAd
        get() = promoButtons.firstOrNull { it.isUsable() }
            ?: promoButtons.firstOrNull()
            ?: PromoButtonAd()

    data class StartupAd(
        val enabled: Boolean = false,
        val mediaType: String? = null,
        val mediaUrl: String? = null,
        val durationSeconds: Int = 5,
        val closeAfterSeconds: Int = 3,
        val clickUrl: String? = null,
        val showCountdown: Boolean = true,
        val frequency: AdsFrequencyCap = AdsFrequencyCap()
    ) {
        fun isUsable(): Boolean {
            val type = mediaType?.lowercase()
            return enabled &&
                (type == "image" || type == "video") &&
                isValidHttpUrl(mediaUrl)
        }
    }

    data class PromoButtonAd(
        val id: String = LEGACY_PROMO_ID,
        val enabled: Boolean = false,
        val colored: Boolean = false,
        val color: String? = null,
        val imageUrl: String? = null,
        val text: String? = null,
        val clickUrl: String? = null,
        val widthDp: Int? = null,
        val heightDp: Int? = null,
        val shape: String = "rounded",
        val cornerRadiusDp: Int = 16,
        val frequency: AdsFrequencyCap = AdsFrequencyCap()
    ) {
        fun hasText(): Boolean = !text.isNullOrBlank()
        fun hasValidImage(): Boolean = isValidHttpUrl(imageUrl)
        fun hasValidColor(): Boolean = colored && isValidHexColor(color)
        fun hasValidClickUrl(): Boolean = isValidHttpUrl(clickUrl)

        fun isUsable(): Boolean {
            val hasVisual = hasText() || hasValidImage() || hasValidColor()
            val clickOk = clickUrl.isNullOrBlank() || hasValidClickUrl()
            return enabled && hasVisual && clickOk
        }
    }

    companion object {
        const val LEGACY_PROMO_ID = "legacy-promo"

        fun isValidHttpUrl(url: String?): Boolean {
            val u = url?.trim().orEmpty()
            return u.startsWith("https://") || u.startsWith("http://")
        }

        fun isValidHexColor(color: String?): Boolean {
            val s = color?.trim().orEmpty()
            if ((s.length != 7 && s.length != 9) || !s.startsWith('#')) return false
            for (i in 1 until s.length) {
                val c = s[i]
                val isHex = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
                if (!isHex) return false
            }
            return true
        }
    }
}

object AdsSettingsStore {
    private const val PREF = "ads_settings_cache"
    private const val KEY_JSON = "ads_json"

    @Volatile
    var latest: AdsSettings = AdsSettings()
        private set

    fun load(context: Context): AdsSettings {
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null)
            ?: return latest

        return runCatching {
            parse(JSONObject(raw))
        }.getOrDefault(latest).also {
            latest = it
        }
    }

    fun save(context: Context, json: JSONObject?) {
        if (json == null) return

        val parsed = runCatching { parse(json) }.getOrNull() ?: return
        latest = parsed

        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, json.toString())
            .apply()
    }

    fun parse(obj: JSONObject): AdsSettings {
        val duration = obj.optInt("startup_duration_seconds", 5).coerceIn(1, 300)
        val closeAfter = obj.optInt("startup_close_after_seconds", 3)
            .coerceIn(0, duration)

        val startupCap = parseFrequencyCap(
            maxTotal = obj.optPositiveIntOrNull("startup_max_total_shows"),
            windowSec = obj.optPositiveIntOrNull("startup_window_seconds"),
            perWindow = obj.optPositiveIntOrNull("startup_max_shows_per_window"),
            epoch = obj.optInt("startup_cap_epoch", 1).coerceAtLeast(1)
        )

        val startup = AdsSettings.StartupAd(
            enabled = obj.optBoolean("startup_enabled", false),
            mediaType = obj.optStringOrNull("startup_media_type"),
            mediaUrl = obj.optStringOrNull("startup_media_url"),
            durationSeconds = duration,
            closeAfterSeconds = closeAfter,
            clickUrl = obj.optStringOrNull("startup_click_url"),
            showCountdown = if (obj.has("startup_show_countdown") && !obj.isNull("startup_show_countdown")) {
                obj.optBoolean("startup_show_countdown", true)
            } else {
                true
            },
            frequency = startupCap
        )

        val buttons: List<AdsSettings.PromoButtonAd> =
            if (obj.has("promo_buttons") && !obj.isNull("promo_buttons")) {
                val arr = obj.optJSONArray("promo_buttons")
                buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            add(parsePromoButton(item, fallbackId = "promo-$i"))
                        }
                    }
                }
            } else {
                val legacy = AdsSettings.PromoButtonAd(
                    id = AdsSettings.LEGACY_PROMO_ID,
                    enabled = obj.optBoolean("promo_enabled", false),
                    colored = obj.optBoolean("promo_colored", false),
                    color = obj.optStringOrNull("promo_color"),
                    imageUrl = obj.optStringOrNull("promo_image_url"),
                    text = obj.optStringOrNull("promo_text"),
                    clickUrl = obj.optStringOrNull("promo_click_url")
                )
                if (legacy.enabled || legacy.hasText() || legacy.hasValidImage() || legacy.hasValidColor()) {
                    listOf(legacy)
                } else {
                    emptyList()
                }
            }

        return AdsSettings(startup = startup, promoButtons = buttons)
    }

    private fun parsePromoButton(item: JSONObject, fallbackId: String): AdsSettings.PromoButtonAd {
        val cap = parseFrequencyCap(
            maxTotal = item.optPositiveIntOrNull("max_total_shows"),
            windowSec = item.optPositiveIntOrNull("window_seconds"),
            perWindow = item.optPositiveIntOrNull("max_shows_per_window"),
            epoch = item.optInt("cap_epoch", 1).coerceAtLeast(1)
        )
        return AdsSettings.PromoButtonAd(
            id = item.optStringOrNull("id") ?: fallbackId,
            enabled = item.optBoolean("enabled", false),
            colored = item.optBoolean("colored", false),
            color = item.optStringOrNull("color"),
            imageUrl = item.optStringOrNull("image_url"),
            text = item.optStringOrNull("text"),
            clickUrl = item.optStringOrNull("click_url"),
            widthDp = item.optPositiveIntOrNull("width_dp")?.coerceIn(24, 600),
            heightDp = item.optPositiveIntOrNull("height_dp")?.coerceIn(24, 300),
            shape = item.optString("shape", "rounded").takeIf {
                it == "square" || it == "rounded" || it == "pill" || it == "circle"
            } ?: "rounded",
            cornerRadiusDp = item.optInt("corner_radius_dp", 16).coerceIn(0, 150),
            frequency = cap
        )
    }

    private fun parseFrequencyCap(
        maxTotal: Int?,
        windowSec: Int?,
        perWindow: Int?,
        epoch: Int
    ): AdsFrequencyCap {
        val validWindow = windowSec != null && perWindow != null
        return AdsFrequencyCap(
            maxTotalShows = maxTotal,
            windowSeconds = if (validWindow) windowSec else null,
            maxShowsPerWindow = if (validWindow) perWindow else null,
            capEpoch = epoch.coerceAtLeast(1)
        )
    }

    private fun JSONObject.optStringOrNull(name: String): String? {
        if (!has(name) || isNull(name)) return null
        return optString(name, "").trim().takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.optPositiveIntOrNull(name: String): Int? {
        if (!has(name) || isNull(name)) return null
        val v = optInt(name, -1)
        return if (v > 0) v else null
    }
}

data class AdsFrequencyRecord(
    val epoch: Int = 1,
    val totalShows: Int = 0,
    val timestampsMs: List<Long> = emptyList()
)

/** Pure JVM frequency-cap evaluator (no Android dependency; unit-tested directly). */
object AdsFrequencyEvaluator {
    private const val DEFAULT_RETENTION_MS = 30L * 86_400_000L
    private const val MAX_FUTURE_SKEW_MS = 60_000L
    private const val MIN_TIMESTAMPS_TO_KEEP = 500

    fun canShow(
        record: AdsFrequencyRecord?,
        cap: AdsFrequencyCap,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!cap.hasLimits()) return true
        val effective = if (record == null || record.epoch != cap.capEpoch) {
            AdsFrequencyRecord(epoch = cap.capEpoch)
        } else {
            record
        }

        if (cap.maxTotalShows != null && effective.totalShows >= cap.maxTotalShows) {
            return false
        }

        val winSec = cap.windowSeconds
        val perWin = cap.maxShowsPerWindow
        if (winSec != null && perWin != null) {
            val windowMs = winSec.toLong() * 1000L
            val inWindow = effective.timestampsMs.count { ts ->
                val age = nowMs - ts
                age in 0 until windowMs
            }
            if (inWindow >= perWin) return false
        }

        return true
    }

    fun recordShown(
        record: AdsFrequencyRecord?,
        cap: AdsFrequencyCap,
        nowMs: Long = System.currentTimeMillis()
    ): AdsFrequencyRecord {
        val base = if (record == null || record.epoch != cap.capEpoch) {
            AdsFrequencyRecord(epoch = cap.capEpoch)
        } else {
            record
        }
        val windowMs = (cap.windowSeconds?.toLong() ?: 0L) * 1000L
        val retentionMs = maxOf(windowMs, DEFAULT_RETENTION_MS)
        val maxKeep = maxOf(MIN_TIMESTAMPS_TO_KEEP, cap.maxShowsPerWindow ?: 0)
        val updatedTs = base.timestampsMs.filter { ts ->
            ts <= nowMs + MAX_FUTURE_SKEW_MS && (nowMs - ts) < retentionMs
        } + nowMs

        return AdsFrequencyRecord(
            epoch = cap.capEpoch,
            totalShows = base.totalShows + 1,
            timestampsMs = updatedTs.takeLast(maxKeep)
        )
    }

    fun encode(record: AdsFrequencyRecord): String {
        val arr = JSONArray()
        record.timestampsMs.forEach { arr.put(it) }
        return JSONObject()
            .put("epoch", record.epoch)
            .put("total", record.totalShows)
            .put("ts", arr)
            .toString()
    }

    fun decode(raw: String?): AdsFrequencyRecord? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            val epoch = obj.optInt("epoch", 1).coerceAtLeast(1)
            val total = obj.optInt("total", 0).coerceAtLeast(0)
            val arr = obj.optJSONArray("ts")
            val ts = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val v = arr.optLong(i, -1L)
                        if (v > 0L) add(v)
                    }
                }
            }
            AdsFrequencyRecord(epoch = epoch, totalShows = total, timestampsMs = ts)
        }.getOrNull()
    }
}

object AdsFrequencyStore {
    private const val PREF = "ads_frequency_prefs"
    private const val KEY_PREFIX = "cap_"

    fun startupKey(): String = "startup"
    fun promoKey(buttonId: String): String = "promo:$buttonId"

    @Synchronized
    fun canShow(
        context: Context,
        key: String,
        cap: AdsFrequencyCap,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!cap.hasLimits()) return true
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val rec = AdsFrequencyEvaluator.decode(prefs.getString(KEY_PREFIX + key, null))
        return AdsFrequencyEvaluator.canShow(rec, cap, nowMs)
    }

    @Synchronized
    fun recordShown(
        context: Context,
        key: String,
        cap: AdsFrequencyCap,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!cap.hasLimits()) return
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val prev = AdsFrequencyEvaluator.decode(prefs.getString(KEY_PREFIX + key, null))
        val next = AdsFrequencyEvaluator.recordShown(prev, cap, nowMs)
        prefs.edit().putString(KEY_PREFIX + key, AdsFrequencyEvaluator.encode(next)).apply()
    }
}

object AdsImageCache {
    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    // Count pixels, not URLs. Sixteen full-screen images could retain over 100 MiB.
    private val cache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount.coerceAtLeast(1)
    }
    fun trim() = cache.evictAll()

    fun getCached(url: String): Bitmap? = synchronized(cache) { cache.get(url) }

    fun loadBitmap(
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxDimPx: Int
    ): Bitmap? {
        getCached(url)?.let { if (!it.isRecycled) return it }
        val bytes = runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_IMAGE_BYTES) return@runCatching null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull() ?: return null

        val bmp = decodeBoundedBitmap(bytes, maxDimPx) ?: return null
        if (bmp.allocationByteCount <= cache.maxSize()) synchronized(cache) { cache.put(url, bmp) }
        return bmp
    }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxDimPx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return@runCatching null

        var sample = 1
        while (w / sample > maxDimPx || h / sample > maxDimPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull()
}
