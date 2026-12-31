package com.vray.vpn.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VpnSnapshot(
    val state: String = VrayVpnService.STATE_DISCONNECTED,
    val nodeName: String? = null,
    val pingMs: Long = -1L,
    val message: String? = null,
    val eventId: Long = 0L
)

/**
 * منبع وضعیت درون‌پروسه‌ای بین VrayVpnService و MainActivity.
 * چون سرویس و اکتیویتی در یک پروسس هستند، MainActivity می‌تواند بدون
 * راه‌اندازی بی‌دلیل سرویس، وضعیت لحظه‌ای را جمع‌آوری (collect) کند.
 */
object VpnStateStore {
    private val _state = MutableStateFlow(VpnSnapshot())
    val state: StateFlow<VpnSnapshot> = _state.asStateFlow()

    fun update(
        state: String,
        nodeName: String? = null,
        pingMs: Long = -1L,
        message: String? = null
    ) {
        while (true) {
            val prev = _state.value
            val next = VpnSnapshot(
                state = state,
                nodeName = nodeName,
                pingMs = pingMs,
                message = message,
                eventId = prev.eventId + 1L
            )
            if (_state.compareAndSet(prev, next)) return
        }
    }

    fun updatePing(pingMs: Long) {
        // compareAndSet, not read-then-set: the watchdog can be between the
        // read and the write when the command thread publishes DISCONNECTED,
        // and the stale copy would put the store back on CONNECTED.
        while (true) {
            val prev = _state.value
            if (prev.state != VrayVpnService.STATE_CONNECTED) return
            if (_state.compareAndSet(prev, prev.copy(pingMs = pingMs, eventId = prev.eventId + 1L))) return
        }
    }
}