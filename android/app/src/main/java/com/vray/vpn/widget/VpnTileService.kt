package com.vray.vpn.widget

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.vray.vpn.MainActivity
import com.vray.vpn.service.VpnStateStore
import com.vray.vpn.service.VrayVpnService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** A regular, non-active QS tile. Collect only while the shade is listening.
 * requestListeningState() is for active tiles and cannot refresh this one. */
class VpnTileService : TileService() {
    private var listener: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        listener?.cancel()
        listener = CoroutineScope(Dispatchers.Main.immediate).launch {
            VpnStateStore.state.map { it.state to it.nodeName }
                .distinctUntilChanged().collect { (state, name) ->
                    syncTile(state, name)
                }
        }
    }

    override fun onStopListening() {
        listener?.cancel()
        listener = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listener?.cancel()
        listener = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        VpnControls.tap(this) {
            val intent = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(
                    this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                ))
            } else {
                startActivityAndCollapse(intent)
            }
        }
    }

    private fun syncTile(state: String, name: String?) {
        // SystemUI can detach the tile while a state change is in flight.
        runCatching {
            val tile = qsTile ?: return
            tile.state = if (VpnControls.active(state)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            tile.label = if (state == VrayVpnService.STATE_CONNECTED) name ?: "Vray VPN" else "Vray VPN"
            val hint = VpnControls.description(state)
            tile.contentDescription = "Vray VPN، $hint"
            if (Build.VERSION.SDK_INT >= 29) tile.subtitle = hint.substringBefore('،')
            tile.updateTile()
        }
    }
}
