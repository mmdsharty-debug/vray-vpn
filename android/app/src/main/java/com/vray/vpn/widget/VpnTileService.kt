package com.vray.vpn.widget

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.vray.vpn.MainActivity
import com.vray.vpn.R
import com.vray.vpn.service.VrayVpnService

/**
 * Quick Settings tile in the notification shade, modelled on
 * v2rayNG's QSTileService: one tile that shows the tunnel state and
 * toggles it from the shade, without opening the app.
 *
 * This is what Theo meant by "widget in the notification bar" —
 * the home-screen widget (1.6.1) lives on the launcher; this tile
 * lives in the shade's Quick Settings panel. The user adds it once:
 * pull the shade down twice → tap the edit/pencil icon → drag
 * "Vray VPN" up into the active tiles.
 *
 * State comes from ui_prefs, the same store the service and the
 * home-screen widget share: the service persists vpn_state (and the
 * connected node name) on every state change and asks the system to
 * re-run onStartListening, so the tile refreshes live while the
 * shade is open. A tap honours the persisted connection mode
 * (smart / region / manual) exactly like the in-app power button
 * and the home-screen widget.
 */
class VpnTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        if (isOnState(persistedState(this))) {
            val stopped = runCatching {
                startService(
                    Intent(this, VrayVpnService::class.java)
                        .setAction(VrayVpnService.ACTION_DISCONNECT)
                )
            }.isSuccess
            if (!stopped) {
                VrayVpnService.clearPersistedState(this)
                VpnWidgetProvider.updateAll(this, VrayVpnService.STATE_DISCONNECTED)
                syncTile()
            }
            return
        }
        // VPN consent is a one-time system dialog that only an
        // activity can show; until it is granted, a tile tap opens
        // the app (and collapses the shade) instead of connecting.
        if (VpnService.prepare(this) != null) {
            val openIntent = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    // The Intent overload throws
                    // UnsupportedOperationException for targetSdk 34+
                    // — the tile tap silently did nothing on
                    // Android 14+ without VPN consent.
                    val pending = android.app.PendingIntent.getActivity(
                        this,
                        0,
                        openIntent,
                        android.app.PendingIntent.FLAG_IMMUTABLE or
                            android.app.PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    startActivityAndCollapse(pending)
                } else {
                    startActivityAndCollapseLegacy(openIntent)
                }
            }
            return
        }
        // Single source of truth for the connect target: honours the
        // persisted mode, the region/category key AND its pinned node
        // (the tile previously sent the raw region key and never read
        // the pin, so categories failed 100% from here).
        val intent = com.vray.vpn.service.ConnectionTarget
            .fromPrefs(this)
            .toServiceIntent(this)
        runCatching { ContextCompat.startForegroundService(this, intent) }
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val state = persistedState(this)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_v_logo)
        tile.state = if (isOnState(state)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        // Like v2rayNG, the label names the running server while
        // connected, so the shade itself says where you are.
        tile.label = if (state == VrayVpnService.STATE_CONNECTED) {
            persistedNode(this) ?: "Vray VPN"
        } else {
            "Vray VPN"
        }
        tile.updateTile()
    }

    companion object {
        private val ON_STATES = setOf(
            VrayVpnService.STATE_CONNECTED,
            VrayVpnService.STATE_CONNECTING,
            VrayVpnService.STATE_VERIFYING
        )

        private fun isOnState(state: String) = state in ON_STATES

        private fun persistedState(context: Context): String =
            // Reconcile against the live system VPN state first: a
            // tunnel killed without cleanup must not render as "on".
            VrayVpnService.reconcilePersistedState(context)

        private fun persistedNode(context: Context): String? =
            context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
                .getString("vpn_node", null)

        /** Called by the service on every state change so a visible tile refreshes live. */
        fun requestUpdate(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, VpnTileService::class.java)
                )
            }
        }
    }
}