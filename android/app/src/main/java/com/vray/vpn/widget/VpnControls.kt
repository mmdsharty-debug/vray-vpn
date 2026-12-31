package com.vray.vpn.widget

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.vray.vpn.service.ConnectionTarget
import com.vray.vpn.service.VrayVpnService as Service

/** Both entry points live in the service process. Never infer a stop from
 * missing VPN metadata or a rejected Android service command. */
internal object VpnControls {
    private var lastTap: Long? = null

    fun active(state: String) = state == Service.STATE_CONNECTED ||
        state == Service.STATE_VERIFYING || state == Service.STATE_CONNECTING

    fun description(state: String) = when (state) {
        Service.STATE_CONNECTED -> "متصل، برای قطع بزنید"
        Service.STATE_CONNECTING, Service.STATE_VERIFYING -> "در حال اتصال، برای لغو بزنید"
        Service.STATE_ERROR -> "خطای اتصال، برای تلاش دوباره بزنید"
        else -> "قطع، برای اتصال بزنید"
    }

    // The broadcast receiver and Quick Settings callbacks both run on main.
    fun tap(context: Context, openApp: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (lastTap?.let { now - it in 0L until 550L } == true) return
        lastTap = now
        val stopping = active(Service.controlState())
        val result = runCatching {
            if (stopping) {
                context.startService(Intent(context, Service::class.java).setAction(Service.ACTION_DISCONNECT))
            } else {
                val intent = ConnectionTarget.fromPrefs(context).toServiceIntent(context)
                if (ConnectionTarget.isManualWithoutNode(intent) || VpnService.prepare(context) != null) {
                    return@runCatching null
                }
                ContextCompat.startForegroundService(context, intent)
            }
        }
        if (result.getOrNull() == null) {
            if (result.isFailure || stopping) {
                Toast.makeText(context, "درخواست اجرا نشد. از داخل برنامه دوباره امتحان کنید.", Toast.LENGTH_SHORT).show()
            }
            runCatching { openApp() }.onFailure {
                Toast.makeText(context, "برای ادامه Vray VPN را باز کنید.", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
