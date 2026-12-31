package com.vray.vpn

import android.app.Application
import android.content.Context
import libv2ray.Libv2ray

/**
 * One-time, process-wide initialization of the Xray core environment.
 *
 * This MUST happen before any Libv2ray call — including
 * [libv2ray.Libv2ray.measureOutboundDelay] used by the server-list ping
 * test in MainActivity. Previously initCoreEnv was only called from
 * VrayVpnService.onCreate(), so every ping test in the UI ran against an
 * uninitialized core and failed (all servers showed "Timeout").
 */
object CoreRuntime {
    /** Set ONLY after initCoreEnv actually returned without throwing.
     *  Marking it true on failure (the old behaviour) poisoned the
     *  whole process: every later caller short-circuited on a core
     *  that was never initialized, so every ping read "Timeout" and
     *  no connection could ever succeed until the app data was wiped. */
    @Volatile
    private var initialized = false

    /** Returns true when the core env is ready to be used. Safe to call
     *  from any thread; the first caller does the work, the rest block
     *  on the monitor. Never call it from the main thread — it does
     *  file I/O (see VrayApp.onCreate). */
    fun ensureInitialized(context: Context): Boolean {
        if (initialized) return true
        val appCtx = context.applicationContext
        synchronized(this) {
            if (initialized) return true
            // Starting the core without complete geo databases would
            // make category-ir routing fail later with a misleading
            // connection error. Keep initialized=false so the next
            // caller can retry after storage becomes available.
            if (!copyGeoAssetsIfNeeded(appCtx)) return false
            val ok = runCatching {
                Libv2ray.initCoreEnv(appCtx.filesDir.absolutePath, "")
            }.isSuccess
            initialized = ok
            return ok
        }
    }

    /**
     * The routing rules reference geosite:/geoip: categories, and the
     * core resolves those data files relative to its asset location.
     * The files ship inside the APK assets (merged from the libv2ray
     * AAR); copy them next to the core's working directory so the
     * file-based lookup always finds them.
     *
     * Written through a .tmp file and renamed into place: a process
     * killed mid-copy must never leave a truncated geoip.dat behind,
     * and the version marker is written ONLY when BOTH files landed
     * completely (the previous version wrote the marker even when the
     * copy had thrown, which froze a broken database in place forever).
     */
    private fun copyGeoAssetsIfNeeded(appCtx: Context): Boolean {
        val dir = appCtx.filesDir
        val marker = java.io.File(dir, "geo_assets_version.txt")
        // A matching version marker alone is not enough: if a previous
        // copy was interrupted after the marker landed (or the .dat
        // files were later deleted/truncated), trusting the marker
        // would freeze a broken database in place. Require both files
        // to actually exist and be non-empty.
        val filesPresent = java.io.File(dir, "geoip.dat").length() > 0L &&
            java.io.File(dir, "geosite.dat").length() > 0L
        val upToDate = filesPresent && runCatching {
            marker.readText().trim() == GEO_ASSETS_VERSION
        }.getOrDefault(false)
        if (upToDate) return true

        var allOk = true
        for (name in listOf("geoip.dat", "geosite.dat")) {
            val target = java.io.File(dir, name)
            val tmp = java.io.File(dir, "$name.tmp")
            val ok = runCatching {
                appCtx.assets.open(name).use { input ->
                    java.io.FileOutputStream(tmp).use { raw ->
                        raw.channel.truncate(0L)
                        input.copyTo(raw, DEFAULT_COPY_BUFFER)
                        raw.flush()
                        raw.fd.sync()
                    }
                }
                if (!tmp.renameTo(target)) {
                    target.delete()
                    if (!tmp.renameTo(target)) {
                        throw java.io.IOException("could not move $name into place")
                    }
                }
                true
            }.getOrDefault(false)
            if (!ok) {
                runCatching { tmp.delete() }
                allOk = false
            }
        }

        if (allOk) {
            runCatching { marker.writeText(GEO_ASSETS_VERSION) }
        } else {
            // Leave no marker: the next launch retries the copy instead
            // of trusting a half-written database.
            runCatching { marker.delete() }
        }
        return allOk
    }

    private const val DEFAULT_COPY_BUFFER = 64 * 1024
    private const val GEO_ASSETS_VERSION = "loyalsoldier-2026-11-09"
}

class VrayApp : Application() {
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            com.vray.vpn.network.AdsImageCache.trim()
            ModeArt.trim()
            com.vray.vpn.ui.ThemeCrossfade.clear()
        }
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
    }

    override fun onCreate() {
        super.onCreate()
        if (com.vray.vpn.service.VpnStopReport.checkInterrupted(this)) {
            com.vray.vpn.widget.VpnWidgetProvider.scheduleUpdate(this)
        }
        com.vray.vpn.network.PingPolicy.loadFromPrefs(this)
        // Core init copies two multi-megabyte geo databases and loads a
        // native library. On the main thread that is a visible freeze on
        // the first launch after every upgrade (the version marker
        // changes), and an ANR risk on slow devices. Warm it up on a
        // background thread; ensureInitialized() is synchronized, so any
        // caller that gets there first simply blocks until it is ready.
        Thread({ CoreRuntime.ensureInitialized(this) }, "vray-core-init").apply {
            priority = Thread.NORM_PRIORITY - 1
            isDaemon = true
            start()
        }
    }
}