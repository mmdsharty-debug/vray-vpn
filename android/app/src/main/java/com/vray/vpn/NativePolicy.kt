package com.vray.vpn

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.vray.vpn.network.PingPolicy
import com.vray.vpn.network.VpnNode

/** A conservative default, also available on other devices via Advanced settings. */
internal object NativePolicy {
    const val PREF = "native_low_memory"
    const val MAX_LIGHT_PROBES = 2

    fun automatic(model: String, lowRam: Boolean, totalBytes: Long): Boolean {
        val sku = model.trim().uppercase(java.util.Locale.ROOT)
        return lowRam || totalBytes in 1..(4L shl 30) ||
            listOf("SM-A315", "SM-A325", "SM-A326").any { sku.startsWith(it) }
    }

    private val defaults = java.util.concurrent.atomic.AtomicReference<Boolean>()
    fun defaultFor(context: Context): Boolean {
        defaults.get()?.let { return it }
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(info) }
        return automatic(Build.MODEL.orEmpty(), am?.isLowRamDevice == true, info.totalMem)
            .also { defaults.compareAndSet(null, it) }
    }

    fun light(context: Context) = context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
        .getBoolean(PREF, defaultFor(context))

    // No extra probe cores to build a standby list after connecting.
    // These candidates still require normal verification on failover.
    fun standby(nodes: List<VpnNode>, activeId: String): List<VpnNode> =
        nodes.asSequence().filter { !it.isChain && it.smartOk && it.id != activeId }
            .distinctBy { it.id }.take(4).toList()

    fun verifiedRank(nodes: List<VpnNode>): List<VpnNode> =
        nodes.filter { !it.isChain && it.smartOk && PingPolicy.isAlive(it.measuredDelayMs) }
            .sortedBy { it.measuredDelayMs }
}
