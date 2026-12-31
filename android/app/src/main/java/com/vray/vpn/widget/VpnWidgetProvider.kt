package com.vray.vpn.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.vray.vpn.MainActivity
import com.vray.vpn.R
import com.vray.vpn.service.VrayVpnService

/** A single 1×1 layout and a single RemoteViews transaction for all instances. */
class VpnWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        render(context, appWidgetManager, appWidgetIds, VrayVpnService.controlState())
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_CLICK) {
            VpnControls.tap(context) {
                context.startActivity(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
    }

    companion object {
        const val ACTION_CLICK = "com.vray.vpn.WIDGET_CLICK"

        private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
        private val pendingRefresh = java.util.concurrent.atomic.AtomicBoolean()

        fun scheduleUpdate(context: Context) {
            if (!pendingRefresh.compareAndSet(false, true)) return
            main.post {
                pendingRefresh.set(false)
                runCatching { updateAll(context, VrayVpnService.controlState()) }
            }
        }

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
                if (VpnControls.active(state)) R.drawable.bg_widget_active else R.drawable.bg_widget_inactive
            )
            views.setContentDescription(R.id.layout_switch, "Vray VPN، " + VpnControls.description(state))
            manager.updateAppWidget(ids, views)
        }
    }
}