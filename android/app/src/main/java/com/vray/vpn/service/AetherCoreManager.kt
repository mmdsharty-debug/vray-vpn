package com.vray.vpn.service

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.delay
import java.io.File

/**
 * Owner of the single live Aether (WARP) core process.
 *
 * Written for this app from the PattNG lifecycle pattern (binary in
 * nativeLibraryDir, ProcessBuilder spawn, SOCKS-greeting readiness,
 * destroy -> bounded wait -> destroyForcibly -> /proc orphan reap).
 * No PattNG source is copied.
 *
 * TUN bypass: the child inherits the app UID, and this app's TUN
 * builder never routes its own UID into the tunnel (see
 * VrayVpnService.ensureTunAndHev), so Aether's sockets bypass the TUN
 * without any per-socket protect() — which could not reach sockets
 * opened inside the child anyway.
 */
class AetherCoreManager(private val context: Context) {

    private val lock = Any()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var sessionGeneration = -1

    @Volatile
    private var sessionToken = 0

    @Volatile
    private var expectedExit = false

    @Volatile
    private var hasLiveHelpers = false

    /** Invoked only for unexpected exits (not for app-initiated stops). */
    @Volatile
    var onUnexpectedExit: ((generation: Int) -> Unit)? = null

    /** Persisted identity directory. Never deleted on disconnect. */
    val workDir: File = File(context.filesDir, IDENTITY_DIR_NAME).apply { mkdirs() }

    val binaryFile: File =
        File(context.applicationInfo.nativeLibraryDir, LIB_NAME)

    fun isBinaryAvailable(): Boolean =
        binaryFile.exists() && binaryFile.length() > 0L

    /**
     * Stops any previous session first, then spawns Aether.
     * Call from a background (IO) context; stopBlocking may wait up
     * to DESTROY_WAIT_MS + FORCIBLE_WAIT_MS.
     *
     * @param masqueSni optional DNS name for the MASQUE TLS handshake.
     * @param peer mapped MASQUE "host:port" (--peer), or null for
     *             Aether's own endpoint scan.
     */
    suspend fun start(
        peer: String?,
        useH2: Boolean,
        generation: Int,
        masqueSni: String?
    ): Boolean {
        stopBlocking()
        if (!isBinaryAvailable()) {
            Log.w(TAG, "libaether.so not bundled for this ABI; WARP unavailable")
            return false
        }
        expectedExit = false

        val args = mutableListOf(
            binaryFile.absolutePath,
            ARG_BIND, SOCKS_ENDPOINT
        )
        if (peer != null) {
            args += ARG_PEER
            args += peer
        }
        if (useH2) {
            args += ARG_H2
        }
        Log.i(TAG, "starting aether peer=${peer ?: "scan"} h2=$useH2 gen=$generation")

        val builder = ProcessBuilder(args)
            .directory(workDir)
            .redirectErrorStream(true)
        builder.environment().apply {
            put(ENV_HOME, workDir.absolutePath)
            put(ENV_TMPDIR, context.cacheDir.absolutePath)
            put(ENV_OWNER, android.os.Process.myPid().toString())
            put(ENV_SESSION, generation.toString())
            put(ENV_CONFIG, File(workDir, CONFIG_FILE).absolutePath)
            put(ENV_MASQUE_CONFIG, File(workDir, MASQUE_IDENTITY_FILE).absolutePath)
            put(ENV_WG_CONFIG, File(workDir, WG_IDENTITY_FILE).absolutePath)
            put("AETHER_SOCKS", SOCKS_ENDPOINT)
            put("AETHER_PROTOCOL", "masque")
            // A cleared override must also remove an inherited setting.
            val serverName = WarpEndpointPolicy.normalizeMasqueSni(masqueSni)
            if (serverName == null) remove(ENV_MASQUE_SNI) else put(ENV_MASQUE_SNI, serverName)
            val certDir = listOf(
                "/apex/com.android.conscrypt/cacerts",
                "/system/etc/security/cacerts"
            ).firstOrNull { File(it).isDirectory }
            if (certDir != null) put("SSL_CERT_DIR", certDir)
        }

        val proc = try {
            builder.start()
        } catch (t: Throwable) {
            Log.w(TAG, "aether spawn failed: ${t.javaClass.simpleName}: ${t.message}")
            return false
        }

        val token = synchronized(lock) {
            process = proc
            sessionGeneration = generation
            hasLiveHelpers = true
            ++sessionToken
        }

        Thread({
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) Log.i(TAG, line.take(MAX_LOG_LINE_CHARS))
                }
            }
        }, "aether-output").apply {
            isDaemon = true
            start()
        }

        Thread({
            runCatching { proc.waitFor() }
            val unexpected = synchronized(lock) {
                if (process === proc) process = null
                !expectedExit && sessionToken == token
            }
            if (unexpected) {
                onUnexpectedExit?.invoke(generation)
            }
        }, "aether-exit").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun isRunningFor(generation: Int): Boolean {
        val proc = synchronized(lock) {
            if (sessionGeneration == generation) process else null
        } ?: return false
        return isAlive(proc)
    }

    /** Polls the SOCKS listener the PattNG way: a greeting that gets
     *  the no-auth reply counts; a bare accept does not. */
    suspend fun awaitSocksReady(timeoutMs: Long, generation: Int): Boolean {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (!isRunningFor(generation)) return false
            if (WarpSocksProbe.answersSocksGreeting(SOCKS_HOST, SOCKS_PORT)) return true
            delay(SOCKS_POLL_INTERVAL_MS)
        }
        return isRunningFor(generation) &&
            WarpSocksProbe.answersSocksGreeting(SOCKS_HOST, SOCKS_PORT)
    }

    /** destroy() -> bounded wait -> destroyForcibly() (API 26+) ->
     *  reap helpers by owner marker in /proc. Idempotent. */
    fun stopBlocking() {
        val proc: Process?
        synchronized(lock) {
            proc = process
            process = null
        }
        if (proc == null && !hasLiveHelpers) return
        expectedExit = true
        if (proc != null) {
            runCatching { proc.destroy() }
            if (!waitForExit(proc, DESTROY_WAIT_MS)) {
                if (Build.VERSION.SDK_INT >= 26) {
                    runCatching { proc.destroyForcibly() }
                } else {
                    runCatching { proc.destroy() }
                }
                waitForExit(proc, FORCIBLE_WAIT_MS)
            }
        }
        reapOrphanedHelpers()
        synchronized(lock) {
            if (process == null) hasLiveHelpers = false
        }
    }

    private fun reapOrphanedHelpers() {
        val ownerMarker = "$ENV_OWNER=${android.os.Process.myPid()}"
        val pids = mutableListOf<String>()
        val procDir = File("/proc")
        procDir.listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid == android.os.Process.myPid()) return@forEach
            val environ = runCatching {
                File(dir, "environ").readBytes().toString(Charsets.UTF_8)
            }.getOrNull() ?: return@forEach
            if (environ.contains(ownerMarker)) pids += pid.toString()
        }
        if (pids.isEmpty()) return
        signalPids(pids, "-TERM")
        runCatching { Thread.sleep(300L) }
        signalPids(pids, "-KILL")
    }

    private fun signalPids(pids: List<String>, signal: String) {
        val killBin = if (File("/system/bin/kill").exists()) "/system/bin/kill" else "kill"
        runCatching {
            ProcessBuilder(listOf(killBin, signal) + pids)
                .redirectErrorStream(true)
                .start()
                .waitFor()
        }
    }

    private fun waitForExit(proc: Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isAlive(proc)) return true
            try {
                Thread.sleep(25L)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                return !isAlive(proc)
            }
        }
        return !isAlive(proc)
    }

    private fun isAlive(proc: Process): Boolean = try {
        proc.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    } catch (_: Throwable) {
        false
    }

    companion object {
        const val TAG = "AetherCore"
        const val LIB_NAME = "libaether.so"
        const val IDENTITY_DIR_NAME = "aether"
        const val CONFIG_FILE = "aether.conf"
        const val MASQUE_IDENTITY_FILE = "masque.identity"
        const val WG_IDENTITY_FILE = "wg.identity"

        const val SOCKS_HOST = "127.0.0.1"
        const val SOCKS_PORT = 1819
        const val SOCKS_ENDPOINT = "127.0.0.1:1819"

        const val ARG_BIND = "--bind"
        const val ARG_PEER = "--peer"
        const val ARG_H2 = "--h2"

        const val ENV_HOME = "HOME"
        const val ENV_TMPDIR = "TMPDIR"
        const val ENV_OWNER = "VRAY_AETHER_OWNER"
        const val ENV_SESSION = "VRAY_AETHER_SESSION"
        const val ENV_CONFIG = "AETHER_CONFIG"
        const val ENV_MASQUE_SNI = "AETHER_MASQUE_SNI"
        const val ENV_MASQUE_CONFIG = "AETHER_MASQUE_CONFIG"
        const val ENV_WG_CONFIG = "AETHER_WG_CONFIG"

        const val SOCKS_POLL_INTERVAL_MS = 500L
        // Aether opens its SOCKS listener only AFTER gateway
        // selection and tunnel validation (Astra 6.3 finding,
        // 2026-12-13): a fixed-peer attempt needs ~20 s headroom and
        // Aether's own endpoint scan can spend ~20 s comparing
        // gateways, so the old flat 8 s killed every attempt before
        // SOCKS ever opened — WARP hung on "connecting" until the UI
        // timeout. Scan attempts get the longer budget.
        const val SOCKS_READY_TIMEOUT_MS = 20_000L
        const val SOCKS_READY_SCAN_TIMEOUT_MS = 35_000L
        const val DESTROY_WAIT_MS = 2_000L
        const val FORCIBLE_WAIT_MS = 500L
        const val MAX_LOG_LINE_CHARS = 512

        fun binaryFile(context: Context): File =
            File(context.applicationInfo.nativeLibraryDir, LIB_NAME)

        fun isBinaryBundled(context: Context): Boolean =
            binaryFile(context).let { it.exists() && it.length() > 0L }
    }
}
