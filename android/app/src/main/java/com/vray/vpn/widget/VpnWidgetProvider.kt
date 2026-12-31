package com.vray.vpn.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.vray.vpn.MainActivity
import com.vray.vpn.R
import com.vray.vpn.service.VrayVpnService

/**
 * Home-screen widget, modelled on v2rayNG's: one tappable tile that
 * toggles the tunnel and mirrors its state (orange while the tunnel is
 * up or coming up, plum while off). The service pushes every state
 * change here through [updateAll] and persists it in ui_prefs, so the
 * widget also renders correctly when the system asks for an update
 * while the service is not running.
 */
class VpnWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        render(context, appWidgetManager, appWidgetIds, persistedState(context))
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_CLICK) handleClick(context)
    }

    private fun handleClick(context: Context) {
        if (persistedState(context) in ON_STATES) {
            // Stop: plain startService works while the service is running; if
            // it throws (e.g. service just died in background), clear persisted
            // state so the widget never gets stuck ON.
            val stopped = runCatching {
                context.startService(
                    Intent(context, VrayVpnService::class.java)
                        .setAction(VrayVpnService.ACTION_DISCONNECT)
                )
            }.isSuccess
            if (!stopped) {
                VrayVpnService.clearPersistedState(context)
                updateAll(context, VrayVpnService.STATE_DISCONNECTED)
                VpnTileService.requestUpdate(context)
            }
            return
        }
        // VPN consent is a one-time system dialog that only an activity
        // can show; until it is granted, a widget tap opens the app
        // (where the power button runs the same flow). After consent,
        // widget taps connect directly.
        if (VpnService.prepare(context) != null) {
            runCatching {
                context.startActivity(
                    Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        // Mirror the in-app power button through the single target
        // resolver: honours the persisted mode, the region/category
        // key AND its pinned node (the widget previously sent the
        // raw region key and never read the pin, so categories
        // failed 100% from here).
        val intent = com.vray.vpn.service.ConnectionTarget
            .fromPrefs(context)
            .toServiceIntent(context)
        // Widget taps are an exempt user interaction for starting a
        // foreground service from the background; the service promotes
        // itself immediately in onStartCommand.
        runCatching { ContextCompat.startForegroundService(context, intent) }
    }

    companion object {
        const val ACTION_CLICK = "com.vray.vpn.WIDGET_CLICK"

        private val ON_STATES = setOf(
            VrayVpnService.STATE_CONNECTED,
            VrayVpnService.STATE_CONNECTING,
            VrayVpnService.STATE_VERIFYING
        )

        fun persistedState(context: Context): String =
            // Same ground-truth reconciliation as the shade tile:
            // never render or act on a stale "on" for a dead tunnel.
            VrayVpnService.reconcilePersistedState(context)

        /** Called by the service on every state change. */
        fun updateAll(context: Context, state: String) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, VpnWidgetProvider::class.java))
            if (ids.isEmpty()) return
            render(context, manager, ids, state)
        }

        private fun render(
            context: Context,
            manager: AppWidgetManager,
            ids: IntArray,
            state: String
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_switch)
            val clickIntent = Intent(context, VpnWidgetProvider::class.java)
                .setAction(ACTION_CLICK)
            val pending = PendingIntent.getBroadcast(
                context, 0, clickIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            views.setOnClickPendingIntent(R.id.layout_switch, pending)
            views.setInt(
                R.id.layout_background, "setBackgroundResource",
                if (state in ON_STATES) R.drawable.bg_widget_active else R.drawable.bg_widget_inactive
            )
            for (id in ids) manager.updateAppWidget(id, views)
        }
    }
}