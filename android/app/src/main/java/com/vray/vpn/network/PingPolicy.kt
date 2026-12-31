package com.vray.vpn.network

import android.content.Context

/** Single source of truth for the "what counts as Timeout" ping
 *  threshold. Server-driven via the configs payload
 *  (ping_timeout_ms), persisted across restarts, default 4000 ms. */
object PingPolicy {
    const val DEFAULT_TIMEOUT_MS = 4_000L
    const val MIN_TIMEOUT_MS = 1_000L
    const val MAX_TIMEOUT_MS = 600_000L

    const val DEFAULT_TEST_MAX_MS = 18_000L
    const val MIN_TEST_MAX_MS = 5_000L
    const val MAX_TEST_MAX_MS = 600_000L

    private const val PREFS_NAME = "ui_prefs"
    private const val KEY = "ping_timeout_ms"
    private const val TEST_MAX_KEY = "ping_test_max_ms"

    @Volatile
    var timeoutMs: Long = DEFAULT_TIMEOUT_MS
        private set

    @Volatile
    var testMaxMs: Long = DEFAULT_TEST_MAX_MS
        private set

    internal fun clampTimeoutMs(valueMs: Long): Long =
        valueMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

    internal fun clampTestMaxMs(valueMs: Long): Long =
        valueMs.coerceIn(MIN_TEST_MAX_MS, MAX_TEST_MAX_MS)

    fun isAlive(delayMs: Long): Boolean = delayMs in 1..timeoutMs

    fun loadFromPrefs(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        timeoutMs = if (prefs.contains(KEY)) {
            clampTimeoutMs(prefs.getLong(KEY, DEFAULT_TIMEOUT_MS))
        } else {
            DEFAULT_TIMEOUT_MS
        }

        testMaxMs = if (prefs.contains(TEST_MAX_KEY)) {
            clampTestMaxMs(prefs.getLong(TEST_MAX_KEY, DEFAULT_TEST_MAX_MS))
        } else {
            DEFAULT_TEST_MAX_MS
        }
    }

    fun updateFromServer(context: Context, valueMs: Long) {
        val clamped = clampTimeoutMs(valueMs)
        if (clamped != timeoutMs) {
            timeoutMs = clamped
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY, clamped)
                .apply()
        }
    }

    fun updateTestMaxFromServer(context: Context, valueMs: Long) {
        val clamped = clampTestMaxMs(valueMs)
        if (clamped != testMaxMs) {
            testMaxMs = clamped
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(TEST_MAX_KEY, clamped)
                .apply()
        }
    }
}
