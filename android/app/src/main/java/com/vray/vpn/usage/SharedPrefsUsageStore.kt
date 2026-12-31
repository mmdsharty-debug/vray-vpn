package com.vray.vpn.usage

import android.content.SharedPreferences

/** Thin [UsageStore] over a dedicated SharedPreferences file so the
 *  accounting logic never touches the encrypted config cache. */
class SharedPrefsUsageStore(private val prefs: SharedPreferences) : UsageStore {
    override fun read(key: String): String? = prefs.getString(key, null)

    override fun write(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    /** One editor, one apply: all keys live in the same prefs file, so the
     *  batch is persisted by a single file write (no partial state). */
    override fun writeAll(entries: Map<String, String>) {
        val editor = prefs.edit()
        entries.forEach { (key, value) -> editor.putString(key, value) }
        editor.apply()
    }
}
