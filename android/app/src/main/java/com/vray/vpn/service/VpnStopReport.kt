package com.vray.vpn.service

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.text.DateFormat
import java.util.Date

/** One local event. Never store node names, error strings, network addresses or traffic. */
internal object VpnStopReport {
    enum class Reason(val fa: String) {
        USER("قطع با فرمان کاربر"),
        REVOKED("مجوز VPN لغو شد یا VPN دیگری جایگزین شد"),
        WATCHDOG("پایشگر پس از چند بررسی ناموفق نتوانست اتصال را بازیابی کند"),
        WARP("مسیر WARP از دسترس خارج شد"),
        FOREGROUND("اندروید اجازهٔ آغاز سرویس پیش‌زمینه را نداد یا اعلان ساخته نشد"),
        ENGINE("خطای داخلی سرویس اتصال"),
        FAILED("برقراری یا تأیید اتصال ناموفق بود"),
        DESTROYED("سرویس بدون فرمان قطع بسته شد"),
        INTERRUPTED("اجرای قبلی برنامه بدون پایان عادی سرویس متوقف شد")
    }

    private const val REASON = "last_vpn_stop_kind"
    private const val TIME = "last_vpn_stop_time"
    private const val SINCE = "last_vpn_stop_since"
    private fun prefs(context: Context) = context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)

    fun record(context: Context, reason: Reason) {
        val store = prefs(context)
        store.edit().putString(REASON, reason.name).putLong(TIME, System.currentTimeMillis())
            .putLong(SINCE, store.getLong("vpn_state_at_ms", 0L))
            .putString("vpn_state", VrayVpnService.STATE_DISCONNECTED)
            .remove("vpn_node").apply()
    }

    /** Called once at process creation, before any component can start a new session. */
    fun checkInterrupted(context: Context): Boolean {
        val old = prefs(context).getString("vpn_state", null)
        if (old != VrayVpnService.STATE_CONNECTED && old != VrayVpnService.STATE_CONNECTING &&
            old != VrayVpnService.STATE_VERIFYING) return false
        record(context, Reason.INTERRUPTED)
        return true
    }

    /** Reads exit history only on demand, off the UI thread, for this package and session. */
    fun describe(context: Context): String? {
        val store = prefs(context)
        val reason = Reason.entries.find { it.name == store.getString(REASON, null) } ?: return null
        val at = store.getLong(TIME, 0L)
        val since = store.getLong(SINCE, 0L)
        val exit = if (reason == Reason.INTERRUPTED && Build.VERSION.SDK_INT >= 30 && since > 0) {
            runCatching {
                context.getSystemService(ActivityManager::class.java)
                    ?.getHistoricalProcessExitReasons(context.packageName, 0, 6)
                    ?.firstOrNull { it.processName == context.packageName && it.timestamp in since..at }
            }.getOrNull()
        } else null
        if (Build.VERSION.SDK_INT >= 30 && exit != null) {
            val why = when (exit.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> "کمبود حافظه"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "خرابی کتابخانهٔ بومی"
                ApplicationExitInfo.REASON_CRASH -> "خطای برنامه"
                ApplicationExitInfo.REASON_ANR -> "پاسخ ندادن برنامه"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "توقف به درخواست کاربر"
                else -> "کد خروج اندروید ${exit.reason}"
            }
            val details = if (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                val frames = if (Build.VERSION.SDK_INT >= 31) runCatching {
                    exit.traceInputStream?.use { NativeExitDetails.summary(it) }
                }.getOrNull() else null
                // Android reports the last sampled process RSS in KiB, not free device RAM.
                val memory = if (exit.rss > 0) "آخرین نمونهٔ حافظهٔ فرایند ${exit.rss / 1024} MiB" else null
                listOfNotNull(frames, memory).joinToString("\n")
            } else ""
            return "آخرین توقف • ${date(exit.timestamp)}\n$why" + if (details.isBlank()) "" else "\n$details"
        }
        if (reason == Reason.INTERRUPTED) return "در اجرای قبلی • ${reason.fa}"
        return "آخرین توقف • ${date(at)}\n${reason.fa}"
    }

    private fun date(ms: Long) =
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))
}
