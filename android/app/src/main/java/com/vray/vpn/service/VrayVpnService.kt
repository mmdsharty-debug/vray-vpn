package com.vray.vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.ParcelFileDescriptor
import android.util.Log
import com.vray.vpn.CoreRuntime
import com.vray.vpn.MainActivity
import com.vray.vpn.R
import com.vray.vpn.network.PingPolicy
import com.vray.vpn.network.VpnNode
import com.vray.vpn.network.VrayVpnOrchestrator
import hev.htproxy.TProxyService
import com.vray.vpn.widget.VpnTileService
import com.vray.vpn.widget.VpnWidgetProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

/**
 * VPN service with HONEST connection state.
 *
 * The UI is only told CONNECTED after the running core demonstrably
 * passes data: a live URL test (generate_204) through the started core
 * must succeed. Starting the core process alone is never reported as a
 * connection — a dead/unreachable node ends in ERROR (after trying the
 * standby nodes), never in a fake "connected".
 */
class VrayVpnService : VpnService(), CoreCallbackHandler {

    private enum class ServiceCommand {
        CONNECT,
        DISCONNECT,
        QUERY_STATE,
        REVOKE,
        FAIL_AND_STOP
    }

    private data class ConnectRequest(
        val targetCountry: String,
        val preferredNodeId: String?,
        val startId: Int,
        val targetKind: String = ConnectionTarget.KIND_SMART
    )

    private data class FailRequest(
        val message: String,
        val generation: Int?
    )

    private inner class CommandHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                ServiceCommand.CONNECT.ordinal -> {
                    val req = msg.obj as? ConnectRequest ?: return
                    handleConnectCommand(req.targetCountry, req.preferredNodeId, req.targetKind)
                }
                ServiceCommand.DISCONNECT.ordinal -> handleDisconnectCommand(msg.arg1)
                ServiceCommand.QUERY_STATE.ordinal -> rebroadcastCurrentState(msg.arg1)
                ServiceCommand.REVOKE.ordinal -> handleRevokeCommand()
                ServiceCommand.FAIL_AND_STOP.ordinal -> {
                    val req = msg.obj as? FailRequest ?: return
                    handleFailAndStopCommand(req.message, req.generation)
                }
            }
        }
    }

    // Safety net: a workflow job that dies on an unexpected exception would
    // otherwise leave CONNECTING persisted, the service in the foreground
    // and an open TUN with no core. Fail the session instead.
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e ->
                failAndStop("خطای داخلی سرویس: ${e.javaClass.simpleName}", null)
            }
    )
    private val stateLock = Any()
    private val coreMutex = Mutex()
    private var commandThread: HandlerThread? = null
    @Volatile
    private var commandHandler: CommandHandler? = null
    private var latestStartId: Int = 0

    private var tunInterface: ParcelFileDescriptor? = null
    private var coreController: CoreController? = null
    private var rankedStandbyNodes: MutableList<VpnNode> = mutableListOf()
    /** Node ids already tried in the current peer-failover round, so a
     *  group walk never loops back to a peer that just failed. Guarded
     *  by stateLock. */
    private val triedPeerIdsInRound = mutableSetOf<String>()
    private var currentNode: VpnNode? = null

    /** One tracker per service session. Node transitions reset its
     *  node-local state while retaining the session switch budget. */
    private val halfDeadTracker = HalfDeadTracker()

    /** F7: at most one «همتای سالمی برای سوییچ یافت نشد» notice per
     *  peer group per connect session; re-armed at the resetSession()
     *  hook in startSmartTunnelWorkflow. */
    private val peerFailoverNoticeThrottle = PeerFailoverNoticeThrottle()

    /** Set once the HEV-stats parse failure has been logged, so a
     *  broken/unexpected native layout warns once per process instead
     *  of on every watchdog tick. */
    @Volatile
    private var hevStatsFailureLogged = false

    private enum class PeerFailoverReason {
        HARD,
        HALF_DEAD
    }

    /** True while hev-socks5-tunnel owns the TUN fd (the fast path —
     *  the core then runs the SOCKS-inbound config variant). */
    @Volatile
    private var hevActive = false

    /** Random loopback port + credentials shared by hev-socks5-tunnel and
     *  the core's SOCKS inbound for THIS tunnel session (see
     *  [HevSocksGuard]). Created with the first hev start, kept across
     *  hev/core restarts inside the session so both sides always agree,
     *  and dropped when the tunnel is torn down. */
    @Volatile
    private var hevSocks: HevSocksParams? = null

    /** True while the live/connecting session is WARP (Aether), not
     *  Xray. Guarded for cross-thread reads by @Volatile; transitions
     *  that reset it happen under stateLock. */
    @Volatile
    private var warpSessionActive = false

    @Volatile
    private var warpGeneration = -1

    /** Which upstream the currently running HEV instance dials:
     *  false = per-session Xray SOCKS, true = Aether 127.0.0.1:1819. */
    @Volatile
    private var hevUpstreamIsWarp = false

    /** Synthetic node so existing broadcast/UI plumbing carries the
     *  WARP label without touching the (unseen) broadcastState body.
     *  Never passed to startCoreForNode and never put in any ranked
     *  list: WARP has no standby pool, watchdog or failover. */
    private val warpNode = VpnNode(
        id = "warp",
        name = "WARP",
        countryCode = "WARP",
        protocol = "Cloudflare WARP • MASQUE",
        xrayJsonConfig = ""
    )

    private val aetherManager: AetherCoreManager by lazy {
        AetherCoreManager(applicationContext).also { manager ->
            manager.onUnexpectedExit = { generation ->
                handleAetherUnexpectedExit(generation)
            }
        }
    }

    /** True when the session runs on the routing-free probe config because
     *  the full config refused to start (see startCoreForNode). */
    @Volatile
    private var routingDegraded = false

    /** The coroutine running the blocking native TProxyStartService
     *  call, so stopHevTunnel can cancel it instead of only signalling
     *  the native side. */
    @Volatile
    private var hevJob: Job? = null

    private var notificationBuilder: Notification.Builder? = null
    private var watchdogJob: Job? = null
    private var verifyJob: Job? = null
    private var workflowJob: Job? = null
    private var twoPhaseJob: Job? = null
    private var poolRefreshJob: Job? = null

    /** Incremented on every new connect/disconnect/revoke transition.
     *  All coroutines capture their generation and compare against
     *  [connectGeneration] before touching TUN, HEV, or Xray core. */
    @Volatile
    private var connectGeneration: Int = 0

    @Volatile
    private var activeTargetCountry: String? = null

    @Volatile
    private var activePreferredNodeId: String? = null

    @Volatile
    private var currentState: String = STATE_DISCONNECTED

    @Volatile
    private var lastPingMs: Long = -1L

    /** Smart two-phase connect: id of the phase-1 (first under
     *  800 ms) server once the sweep has fired it, so phase 2 knows
     *  whether a session is already running and on which node. */
    @Volatile
    private var phaseOneNodeId: String? = null

    /** True while the phase-2 sweep of a smart two-phase connect is
     *  still running, and whether the phase-1 node already failed
     *  during it — together they stop onNodeFailed from killing the
     *  whole sweep (via failAndStop) when only the phase-1 node died. */
    @Volatile
    private var twoPhaseRunning: Boolean = false

    @Volatile
    private var phaseOneFailed: Boolean = false

    /** True only while a connect came through the 2h smart-memory
     *  fast path — its verified success re-arms the memory, and its
     *  failure drops the memory and falls back to the full flow. */
    @Volatile
    private var smartFastReconnect: Boolean = false

    /** The node id the user picked by hand in manual mode for the
     *  current workflow (null for smart/region). A manual pick gets
     *  the lenient aliveness rule in verification and the watchdog
     *  (owner's ruling, 2026-11-11): any positive live answer counts
     *  as alive, however slow — "Timeout" in the list is a ping
     *  label, not a connection ban. Ranked sessions keep the strict
     *  bands, where failing over to a better standby is the design. */
    @Volatile
    private var manualChosenNodeId: String? = null

    @Volatile
    private var bestEffortNodeId: String? = null

    override fun onCreate() {
        super.onCreate()
        isServiceAlive = true
        ensureCommandHandler()
        // F2: purge legacy 30-day peer_exhausted_ marks before any
        // CONNECT command can be handled (onStartCommand runs after
        // onCreate), so no failover decision can ever observe one.
        migrateLegacyPeerExhaustedMarks()
        // CoreRuntime.ensureInitialized does multi-megabyte file I/O
        // and must never run on the main thread (CoreRuntime's own
        // contract — VrayApp warms it on a background thread at
        // process start). The controller is therefore created lazily
        // under coreMutex on first use: see ensureCoreControllerLocked.
    }

    /** Creates the core controller on first use. Call ONLY with
     *  [coreMutex] held (runStartLoop), i.e. on a background thread. */
    private fun ensureCoreControllerLocked(): CoreController? {
        coreController?.let { return it }
        if (!CoreRuntime.ensureInitialized(applicationContext)) return null
        return runCatching { Libv2ray.newCoreController(this) }.getOrNull()
            ?.also { coreController = it }
    }

    private fun ensureCommandHandler(): CommandHandler {
        commandHandler?.let { return it }
        synchronized(stateLock) {
            commandHandler?.let { return it }
            val thread = HandlerThread("VrayVpnCommand").apply { start() }
            commandThread = thread
            return CommandHandler(thread.looper).also { commandHandler = it }
        }
    }

    private fun cancelActiveJobsLocked() {
        workflowJob?.cancel()
        workflowJob = null
        twoPhaseJob?.cancel()
        twoPhaseJob = null
        verifyJob?.cancel()
        verifyJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        poolRefreshJob?.cancel()
        poolRefreshJob = null
    }

    private fun stopSelfSafely(commandStartId: Int = -1) {
        val hasPendingConnect = commandHandler?.hasMessages(ServiceCommand.CONNECT.ordinal) == true
        if (hasPendingConnect) return
        // Stop with the startId of the command that is finishing, not
        // the newest one: a fresh CONNECT may already have bumped
        // latestStartId, and stopSelfResult(newId) would kill the
        // service out from under it.
        val targetId = if (commandStartId > 0) commandStartId else synchronized(stateLock) { latestStartId }
        if (targetId > 0) {
            stopSelfResult(targetId)
        } else {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(stateLock) {
            latestStartId = startId
        }
        val handler = ensureCommandHandler()
        when (intent?.action) {
            ACTION_SMART_CONNECT -> {
                // Honour the startForegroundService deadline
                // immediately instead of waiting for the command
                // queue to reach handleConnectCommand.
                startForegroundNotification()
                val targetCountry = intent.getStringExtra("country") ?: "AUTO"
                // Manual mode: the user picked one specific config on the
                // main screen. It becomes the primary candidate; the rest
                // of the ranked list stays as verified failover standby.
                val nodeId = intent.getStringExtra("node_id")
                val targetKind = intent.getStringExtra(ConnectionTarget.EXTRA_TARGET_KIND)
                    ?: ConnectionTarget.KIND_SMART
                if (ConnectionTarget.isManualWithoutNode(intent)) {
                    // Widget / tile / always-on have no MainActivity guard:
                    // without a picked server a manual connect must fail,
                    // never silently become a Smart AUTO connect.
                    handler.obtainMessage(
                        ServiceCommand.FAIL_AND_STOP.ordinal,
                        FailRequest("در حالت دستی هیچ سروری انتخاب نشده است", null)
                    ).sendToTarget()
                    return START_NOT_STICKY
                }
                handler.obtainMessage(
                    ServiceCommand.CONNECT.ordinal,
                    ConnectRequest(targetCountry, nodeId, startId, targetKind)
                ).sendToTarget()
            }
            SERVICE_INTERFACE -> {
                // Always-on VPN: the system starts us with no extras —
                // connect with the user's saved target.
                startForegroundNotification()
                val mapped = ConnectionTarget.fromPrefs(applicationContext)
                    .toServiceIntent(applicationContext)
                if (ConnectionTarget.isManualWithoutNode(mapped)) {
                    handler.obtainMessage(
                        ServiceCommand.FAIL_AND_STOP.ordinal,
                        FailRequest("در حالت دستی هیچ سروری انتخاب نشده است", null)
                    ).sendToTarget()
                    return START_NOT_STICKY
                }
                handler.obtainMessage(
                    ServiceCommand.CONNECT.ordinal,
                    ConnectRequest(
                        mapped.getStringExtra("country") ?: "AUTO",
                        mapped.getStringExtra("node_id"),
                        startId
                        , mapped.getStringExtra(ConnectionTarget.EXTRA_TARGET_KIND)
                            ?: ConnectionTarget.KIND_SMART
                    )
                ).sendToTarget()
            }
            ACTION_DISCONNECT -> {
                handler.obtainMessage(ServiceCommand.DISCONNECT.ordinal, startId, 0).sendToTarget()
            }
            ACTION_QUERY_STATE -> {
                handler.obtainMessage(ServiceCommand.QUERY_STATE.ordinal, startId, 0).sendToTarget()
            }
            else -> {
                // intent == null (system restart) or an unknown
                // action: report the current state; if no tunnel is
                // live, rebroadcastCurrentState stops the service
                // instead of leaving it running for nothing.
                handler.obtainMessage(ServiceCommand.QUERY_STATE.ordinal, startId, 0).sendToTarget()
            }
        }
        return START_NOT_STICKY
    }

    /** A peer counts as exhausted for [EXHAUSTED_TTL_MS] after it last
     *  failed; stale or future timestamps are dropped and count as
     *  not exhausted. */
    private fun isPeerExhausted(nodeId: String, now: Long = System.currentTimeMillis()): Boolean {
        val prefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
        val markedAt = prefs.getLong("$PEER_EXHAUSTED_PREFIX$nodeId", 0L)
        if (markedAt <= 0L) return false
        val age = now - markedAt
        if (age !in 0..EXHAUSTED_TTL_MS) {
            prefs.edit().remove("$PEER_EXHAUSTED_PREFIX$nodeId").apply()
            return false
        }
        return true
    }

    /** F2 one-time migration: delete EVERY legacy `peer_exhausted_`
     *  key from ui_prefs. Those marks were written under the retired
     *  "any ordinary failure = 30 days" semantics and must not block
     *  failover for a month on upgraded installs (they even survive
     *  APK upgrades, so every start must sweep them). Idempotent —
     *  the second run finds nothing — cheap (one prefs pass, no-op
     *  when no keys remain) and placed in onCreate, which always runs
     *  before onStartCommand can dispatch a CONNECT, i.e. strictly
     *  before any failover decision can be taken. */
    private fun migrateLegacyPeerExhaustedMarks() {
        runCatching {
            val prefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
            val legacyKeys = prefs.all.keys.filter { it.startsWith(PEER_EXHAUSTED_PREFIX) }
            if (legacyKeys.isEmpty()) return@runCatching
            val editor = prefs.edit()
            legacyKeys.forEach { editor.remove(it) }
            editor.apply()
        }
    }

    private fun clearPeerExhausted(nodeId: String) {
        val prefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
        val key = "$PEER_EXHAUSTED_PREFIX$nodeId"
        if (prefs.contains(key)) {
            prefs.edit().remove(key).apply()
        }
    }

    /** Half-death is transient; it must never inherit the 30-day
     *  exhaustion semantics reserved for spent-volume failures. */
    private fun isPeerSuspect(
        nodeId: String,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        val prefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
        val key = "$PEER_SUSPECT_PREFIX$nodeId"
        val markedAt = prefs.getLong(key, 0L)
        if (markedAt <= 0L) return false
        if (!HalfDeadTracker.timestampActive(
                markedAt, now, PEER_SUSPECT_TTL_MS
            )
        ) {
            prefs.edit().remove(key).apply()
            return false
        }
        return true
    }

    private fun markPeerSuspect(nodeId: String) {
        getSharedPreferences("ui_prefs", MODE_PRIVATE).edit()
            .putLong(
                "$PEER_SUSPECT_PREFIX$nodeId",
                System.currentTimeMillis()
            )
            .apply()
    }

    private fun clearPeerSuspect(nodeId: String) {
        val prefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
        val key = "$PEER_SUSPECT_PREFIX$nodeId"
        if (prefs.contains(key)) {
            prefs.edit().remove(key).apply()
        }
    }

    /** True while the device has any non-VPN network with internet
     *  capability. Used to distinguish "this peer just failed" from
     *  "the phone itself lost signal": the latter must not mark a
     *  whole peer group while the device is offline. Defaults to
     *  true when the check itself cannot be performed. */
    private fun hasUnderlyingNetwork(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return true
        return runCatching {
            cm.allNetworks.any { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@any false
                !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        }.getOrDefault(true)
    }

    /** Peer-group failover. Both HARD and HALF_DEAD write only the
     *  short-lived suspect mark (F2 retired the 30-day exhaustion
     *  write); when a group exists but no candidate survives the
     *  filter, the F7 notice is surfaced — throttled to once per
     *  group per connect session. */
    private fun tryPeerFailover(
        failedNode: VpnNode,
        generation: Int,
        reason: PeerFailoverReason = PeerFailoverReason.HARD
    ): Boolean {
        // A proxy chain is never a substitutable peer: even if a
        // chain node ever carried a peerGroupId, failover must not
        // replace it with a single (or skip a hop).
        if (failedNode.isChain) return false
        val groupId = failedNode.peerGroupId ?: return false
        val deviceOnline = hasUnderlyingNetwork()
        val groupPeers = VrayVpnOrchestrator.getInstance(applicationContext)
            .cachedNodesOrNull().orEmpty()
            .filter { it.peerGroupId == groupId && !it.isChain }
            .sortedWith(compareBy<VpnNode>({ it.peerOrder ?: Int.MAX_VALUE }, { it.id }))
        val nextPeer = synchronized(stateLock) {
            if (generation != connectGeneration) return false
            triedPeerIdsInRound.add(failedNode.id)
            // Both failure kinds record only the 30-minute suspect
            // mark now (F2): the payload carries no spent-volume
            // signal, so the old 30-day exhaustion write only ever
            // punished ordinary failures. A brief total signal loss
            // (elevator, tunnel) still marks nothing while offline.
            if (reason == PeerFailoverReason.HALF_DEAD || deviceOnline) {
                markPeerSuspect(failedNode.id)
            }
            val candidate = groupPeers.firstOrNull {
                it.id != failedNode.id &&
                    it.id !in triedPeerIdsInRound &&
                    !isPeerExhausted(it.id) &&
                    !isPeerSuspect(it.id)
            }
            if (candidate != null) {
                triedPeerIdsInRound.add(candidate.id)
                activePreferredNodeId = candidate.id
                // The replacement peer inherits the manual/best-effort pick,
                // so it keeps the lenient verification the user chose.
                if (manualChosenNodeId == failedNode.id) {
                    manualChosenNodeId = candidate.id
                }
                if (bestEffortNodeId == failedNode.id) {
                    bestEffortNodeId = candidate.id
                }
            }
            candidate
        }
        if (nextPeer == null) {
            // F7: a node that HAS a peer group must never fail
            // silently — surface the no-candidate notice (throttled
            // to once per group per session). The generation-mismatch
            // return above stays silent: that session is already gone.
            if (peerFailoverNoticeThrottle.shouldNotify(groupId)) {
                updateNotification("Vray VPN", "همتای سالمی برای سوییچ یافت نشد")
            }
            return false
        }
        connectToNode(nextPeer, generation)
        return true
    }

    /** F2: ids whose peer marks a manual pick must clear — every
     *  member of the tapped node's peer group (resolved from the
     *  cached nodes filtered by peerGroupId, the same source
     *  tryPeerFailover builds its group list from), or just the
     *  tapped id when it has no group / the cache carries no group
     *  information for it. */
    private fun peerGroupIdsForClear(preferredNodeId: String): List<String> {
        val nodes = VrayVpnOrchestrator.getInstance(applicationContext)
            .cachedNodesOrNull().orEmpty()
        val groupId = nodes.firstOrNull { it.id == preferredNodeId }?.peerGroupId
            ?: return listOf(preferredNodeId)
        val members = nodes.filter { it.peerGroupId == groupId }
            .map { it.id }
            .distinct()
        return if (preferredNodeId in members) members else listOf(preferredNodeId)
    }

    private fun handleConnectCommand(
        targetCountry: String,
        preferredNodeId: String?,
        targetKind: String = ConnectionTarget.KIND_SMART
    ) {
        // F2: resolve the tapped node's peer group BEFORE taking
        // stateLock — cachedNodesOrNull() may parse the cached payload
        // (prefs + JSON) and must not run under the lock. Same source
        // tryPeerFailover uses. Null result ⇒ today's single-node clear.
        val groupIdsToClear: List<String> = if (preferredNodeId != null) {
            peerGroupIdsForClear(preferredNodeId)
        } else {
            emptyList()
        }
        val shouldSkip = synchronized(stateLock) {
            // Quick-hop re-ranks entry candidates on every explicit
            // connect, even when the exit did not change.
            val sameTarget = targetKind != ConnectionTarget.KIND_QUICK_HOP &&
                activeTargetCountry == targetCountry &&
                activePreferredNodeId == preferredNodeId
            val activeOrTransitioning = currentState == STATE_CONNECTING ||
                currentState == STATE_VERIFYING ||
                currentState == STATE_CONNECTED
            if (sameTarget && activeOrTransitioning) {
                true
            } else {
                activeTargetCountry = targetCountry
                activePreferredNodeId = preferredNodeId
                markSessionEndIfLeavingConnected(currentState, STATE_CONNECTING)
                currentState = STATE_CONNECTING
                triedPeerIdsInRound.clear()
                if (preferredNodeId != null) {
                    // F2: a manual pick clears the suspect AND legacy
                    // exhausted marks of EVERY member of its peer
                    // group, not just the tapped node.
                    for (nodeId in groupIdsToClear) {
                        clearPeerExhausted(nodeId)
                        clearPeerSuspect(nodeId)
                    }
                }
                cancelActiveJobsLocked()
                false
            }
        }
        if (shouldSkip) {
            // Restore notification text and UI state if a duplicate connect
            // arrived while already connecting/connected.
            rebroadcastCurrentState(-1)
            return
        }
        startForegroundNotification()
        startSmartTunnelWorkflow(targetCountry, preferredNodeId, targetKind)
    }

    private fun handleDisconnectCommand(commandStartId: Int) {
        val maybeIdle = synchronized(stateLock) {
            val noJobs = workflowJob == null &&
                twoPhaseJob == null &&
                verifyJob == null &&
                watchdogJob == null &&
                poolRefreshJob == null
            val noTunnel = tunInterface == null && !hevActive
            val noWarp = !warpSessionActive
            currentState == STATE_DISCONNECTED && noJobs && noTunnel && noWarp
        }
        val coreStopped = if (maybeIdle) {
            runCatching { coreController?.isRunning != true }.getOrDefault(true)
        } else {
            false
        }
        if (maybeIdle && coreStopped) {
            broadcastState(STATE_DISCONNECTED)
            stopSelfSafely(commandStartId)
            return
        }
        synchronized(stateLock) {
            connectGeneration++
            activeTargetCountry = null
            activePreferredNodeId = null
            smartFastReconnect = false
            phaseOneNodeId = null
            twoPhaseRunning = false
            phaseOneFailed = false
            triedPeerIdsInRound.clear()
            cancelActiveJobsLocked()
        }
        stopTunnelCleanly(commandStartId)
    }

    private fun handleRevokeCommand() {
        synchronized(stateLock) {
            connectGeneration++
            activeTargetCountry = null
            activePreferredNodeId = null
            // Clear the whole per-session failover state, not just
            // the peer round: a revoked session must not leak its
            // standby list or smart flags into the next connect.
            rankedStandbyNodes = mutableListOf()
            smartFastReconnect = false
            phaseOneNodeId = null
            twoPhaseRunning = false
            phaseOneFailed = false
            triedPeerIdsInRound.clear()
            cancelActiveJobsLocked()
        }
        stopTunnelCleanly()
    }

    private fun rebroadcastCurrentState(commandStartId: Int) {
        val stateSnapshot: String
        val nodeSnapshot: VpnNode?
        val pingSnapshot: Long
        val warpSnapshot: Boolean
        synchronized(stateLock) {
            stateSnapshot = currentState
            nodeSnapshot = currentNode
            pingSnapshot = lastPingMs
            warpSnapshot = warpSessionActive
        }
        val running = warpSnapshot ||
            runCatching { coreController?.isRunning == true }.getOrDefault(false)
        if (running && stateSnapshot == STATE_CONNECTED) {
            broadcastState(STATE_CONNECTED, nodeSnapshot, pingSnapshot)
        } else if (stateSnapshot == STATE_CONNECTING || stateSnapshot == STATE_VERIFYING) {
            broadcastState(stateSnapshot, nodeSnapshot)
        } else {
            broadcastState(STATE_DISCONNECTED)
            // A state query must not keep an otherwise-idle service
            // alive: with no live tunnel there is nothing to serve.
            stopSelfSafely(commandStartId)
        }
    }

    private fun startSmartTunnelWorkflow(
        targetCountry: String,
        preferredNodeId: String? = null,
        targetKind: String = ConnectionTarget.KIND_SMART
    ) {
        val generation: Int
        synchronized(stateLock) {
            cancelActiveJobsLocked()
            generation = ++connectGeneration
            halfDeadTracker.resetSession()
            // F7: a new connect session re-arms the per-group
            // no-candidate notice throttle.
            peerFailoverNoticeThrottle.reset()
            activeTargetCountry = targetCountry
            activePreferredNodeId = preferredNodeId
            manualChosenNodeId = preferredNodeId
            bestEffortNodeId = null
            // No per-session flag may leak in from the previous
            // workflow (a stale smartFastReconnect in particular
            // rerouted later manual failures into the AUTO flow).
            smartFastReconnect = false
            phaseOneNodeId = null
            twoPhaseRunning = false
            phaseOneFailed = false
            // A new workflow supersedes any previous session kind.
            // connectWarp re-arms these under the same lock; an Xray
            // workflow must never inherit a stale WARP flag (it would
            // suppress the usage commit / connected rebroadcast).
            warpSessionActive = false
            warpGeneration = -1
        }
        broadcastState(STATE_CONNECTING)
        val job = serviceScope.launch {
            val orchestrator = VrayVpnOrchestrator.getInstance(applicationContext)

            // WARP branch: entirely separate, BEFORE any Xray ranking,
            // fetch-measure or core start. No Xray core starts here.
            if (targetKind == ConnectionTarget.KIND_WARP) {
                connectWarp(generation)
                return@launch
            }
            // An Xray workflow replacing a WARP session must leave no
            // Aether process behind. stopBlocking is a fast no-op when
            // no WARP session was ever started. serviceScope is IO.
            aetherManager.stopBlocking()

            // Quick-hop: rank fresh entry candidates for the chosen
            // exit and chain entry -> exit. Never a direct fallback.
            if (targetKind == ConnectionTarget.KIND_QUICK_HOP) {
                // Keep one catalog across the suspended ranking and chain creation.
                val catalog = orchestrator.quickHopCatalog()
                val nodes = catalog?.panelNodes.orEmpty()
                if (generation != connectGeneration || !isActive) return@launch
                val exit = nodes.firstOrNull {
                    it.id == preferredNodeId && !it.isChain
                }
                if (exit == null) {
                    failAndStop(
                        "سرور مقصد هاپ سریع در فهرست فعلی نیست؛ لطفاً مقصد دیگری انتخاب کنید",
                        generation
                    )
                    return@launch
                }
                val entries = orchestrator.rankQuickHopEntries(nodes, exit.id).take(3)
                if (generation != connectGeneration || !isActive) return@launch
                if (entries.isEmpty()) {
                    failAndStop(
                        "هیچ سرور مبدأ فعالی برای هاپ سریع پاسخ نداد — اتصال مستقیم انجام نشد",
                        generation
                    )
                    return@launch
                }
                val variants = entries.mapNotNull { entry ->
                    catalog?.buildCustomChainNode(
                        id = "chain:quick:${exit.id}",
                        name = "هاپ سریع (${entry.name} ← ${exit.name})",
                        configIds = listOf(entry.id, exit.id)
                    )
                }
                if (generation != connectGeneration || !isActive) return@launch
                if (variants.isEmpty()) {
                    failAndStop(
                        "ساخت مسیر هاپ سریع ممکن نشد؛ اتصال مستقیم انجام نشد",
                        generation
                    )
                    return@launch
                }
                synchronized(stateLock) {
                    if (generation != connectGeneration) return@launch
                    rankedStandbyNodes = variants.drop(1).toMutableList()
                }
                val tun = ensureTunAndHev(generation)
                if (generation != connectGeneration || !isActive) return@launch
                if (tun == null) {
                    failAndStop("ایجاد رابط VPN ممکن نشد", generation)
                    return@launch
                }
                connectToNode(variants.first(), generation)
                return@launch
            }

            // Manual fast path: the user already picked this exact
            // server on the main screen — connect to it NOW from the
            // cached list.
            val cachedChosen: VpnNode? = if (preferredNodeId != null) {
                orchestrator.cachedNodesOrNull()?.firstOrNull { it.id == preferredNodeId }
            } else null

            // Smart-mode two-hour memory.
            if (preferredNodeId == null && targetCountry == "AUTO") {
                val uiPrefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
                val bestId = uiPrefs.getString(SMART_BEST_ID_KEY, null)
                val bestAt = uiPrefs.getLong(SMART_BEST_AT_KEY, 0L)
                val age = System.currentTimeMillis() - bestAt
                if (bestId != null && age in 0..SMART_BEST_TTL_MS) {
                    val remembered = orchestrator.cachedNodesOrNull()
                        ?.firstOrNull { it.id == bestId && it.smartOk }
                    if (remembered != null) {
                        synchronized(stateLock) {
                            if (generation != connectGeneration) return@launch
                            // Inside the lock, after the generation check: a
                            // newer workflow has already reset this flag, and
                            // setting it here would reroute its manual
                            // failures into the AUTO flow.
                            smartFastReconnect = true
                            rankedStandbyNodes = mutableListOf()
                        }
                        val tun = ensureTunAndHev(generation)
                        if (generation != connectGeneration || !isActive) return@launch
                        if (tun == null) {
                            failAndStop("ایجاد رابط VPN ممکن نشد", generation)
                            return@launch
                        }
                        connectToNode(remembered, generation)
                        return@launch
                    }
                }
            }

            // Smart two-phase connect (Smart AUTO mode only).
            if (preferredNodeId == null && targetCountry == "AUTO") {
                // Fresh-window cache only, and ONE fetch: previously
                // a null cache with every node smartOk=false ran the
                // network sync twice back to back.
                val cached = orchestrator.freshCachedNodesOrNull()
                val fetched = cached ?: orchestrator.syncConfigsWithFallback()
                val allNodes = fetched.filter { it.smartOk }.ifEmpty { fetched }
                if (generation != connectGeneration || !isActive) return@launch
                if (allNodes.isEmpty()) {
                    failAndStop("هیچ سروری پاسخ نداد — اتصال اینترنت یا در دسترس بودن سرورها را بررسی کنید", generation)
                    return@launch
                }
                if (cached != null) {
                    serviceScope.launch {
                        runCatching { orchestrator.syncConfigsWithFallback() }
                    }
                }
                val tun = ensureTunAndHev(generation)
                if (generation != connectGeneration || !isActive) return@launch
                if (tun == null) {
                    failAndStop("ایجاد رابط VPN ممکن نشد", generation)
                    return@launch
                }
                startSmartTwoPhase(allNodes, targetCountry, generation)
                return@launch
            }

            var usedCache = false
            val ranked: List<VpnNode> = if (cachedChosen != null) {
                listOf(cachedChosen)
            } else {
                val cached = if (preferredNodeId == null) {
                    orchestrator.freshCachedNodesOrNull()
                } else null
                val allNodes = cached ?: orchestrator.syncConfigsWithFallback()
                if (cached != null) usedCache = true
                if (generation != connectGeneration || !isActive) return@launch

                val rankedRaw = orchestrator.rankConfigsByRealDelay(allNodes, targetCountry)
                if (generation != connectGeneration || !isActive) return@launch
                val r = if (preferredNodeId != null) {
                    val chosen = rankedRaw.firstOrNull { it.id == preferredNodeId }
                        ?: allNodes.firstOrNull { it.id == preferredNodeId }
                    if (chosen != null) listOf(chosen) + rankedRaw.filterNot { it.id == preferredNodeId }
                    else if (targetCountry == "AUTO") {
                        // Manual mode ("AUTO" + a node id) and the picked node
                        // is gone from the list: rankedRaw is the global
                        // ranking, so connecting to it would be a silent
                        // Smart connect. A pinned region node may still fall
                        // back to its own pool.
                        failAndStop("سرور انتخابی در فهرست فعلی نیست", generation)
                        return@launch
                    } else rankedRaw
                } else rankedRaw
                if (r.isEmpty() && targetCountry != "AUTO" && preferredNodeId == null) {
                    val countryNodesAll = orchestrator.filterNodesForTarget(allNodes, targetCountry)
                    // Best-effort region fallback: prefer singles exactly as
                    // before; a chain (countryCode = its exit hop) is used
                    // only when this region has no single config at all,
                    // never as a silent standby behind a single. Usage is
                    // still attributed to the exit hop (reportingConfigId).
                    val countryNodes = countryNodesAll.filter { !it.isChain }.ifEmpty { countryNodesAll }
                    if (countryNodes.isNotEmpty()) {
                        bestEffortNodeId = countryNodes.first().id
                        countryNodes
                    } else {
                        failAndStop("هیچ سروری پاسخ نداد — اتصال اینترنت یا در دسترس بودن سرورها را بررسی کنید", generation)
                        return@launch
                    }
                } else if (r.isEmpty()) {
                    failAndStop("هیچ سروری پاسخ نداد — اتصال اینترنت یا در دسترس بودن سرورها را بررسی کنید", generation)
                    return@launch
                } else {
                    r
                }
            }

            if (generation != connectGeneration || !isActive) return@launch
            synchronized(stateLock) {
                if (generation != connectGeneration) return@launch
                rankedStandbyNodes = ranked.drop(1).toMutableList()
            }

            val tun = ensureTunAndHev(generation)
            if (generation != connectGeneration || !isActive) return@launch
            if (tun == null) {
                failAndStop("ایجاد رابط VPN ممکن نشد", generation)
                return@launch
            }

            connectToNode(ranked.first(), generation)

            if (cachedChosen != null || usedCache) {
                val anchorId = ranked.first().id
                val refreshJob = serviceScope.launch {
                    runCatching {
                        val all = orchestrator.syncConfigsWithFallback()
                        if (generation != connectGeneration || !isActive) return@runCatching
                        val pool = orchestrator.rankConfigsByRealDelay(all, targetCountry)
                            .filterNot { it.id == anchorId }
                        synchronized(stateLock) {
                            if (generation == connectGeneration &&
                                pool.isNotEmpty() &&
                                currentState == STATE_CONNECTED &&
                                currentNode?.id == anchorId
                            ) {
                                rankedStandbyNodes = pool.toMutableList()
                            }
                        }
                    }
                }
                synchronized(stateLock) {
                    if (generation == connectGeneration) {
                        poolRefreshJob?.cancel()
                        poolRefreshJob = refreshJob
                    } else {
                        refreshJob.cancel()
                    }
                }
            }
        }
        synchronized(stateLock) {
            if (generation == connectGeneration) {
                workflowJob = job
            } else {
                job.cancel()
            }
        }
    }

    /** Creates the TUN interface once per session and starts the HEV
     *  forwarder on it, serialized under [coreMutex] and guarded by [generation]. */
    private suspend fun ensureTunAndHev(
        generation: Int,
        warp: Boolean = false
    ): ParcelFileDescriptor? =
        coreMutex.withLock {
            if (generation != connectGeneration || !currentCoroutineContext().isActive) {
                return@withLock null
            }
            var createdTun = false
            if (tunInterface == null) {
                val builder = Builder()
                    .setSession("Vray VPN Smart Tunnel")
                    // 1500, identical in all three places (this builder,
                    // the hev tunnel yaml and the core's tun inbound) —
                    // the value 1.9.30 shipped; the three sides agreeing
                    // is what keeps full-size segments intact.
                    .setMtu(VPN_MTU)
                    .addAddress("10.26.26.1", 24)
                    // Quad9/Cloudflare as the SYSTEM resolver: the core's
                    // DoH answers anything that reaches port 53 through the
                    // tunnel, and this one is only used before the core is
                    // up (or if it ever needs to answer directly).
                    .addDnsServer("1.1.1.1")
                    .addRoute("0.0.0.0", 0)
                // IPv6 leak fix: with an IPv4-only tunnel, any IPv6
                // traffic (literal-v6 destinations, apps with their own
                // DoH resolver) stays on the underlying network and
                // exposes the real address. Routing ::/0 into the TUN
                // captures it; hev (ipv6 in its yaml) forwards it, and
                // the classic Xray TUN path simply drops it. Wrapped so
                // a ROM that rejects the v6 address still connects (v4).
                if (ENABLE_IPV6_TUNNEL) {
                    runCatching {
                        builder.addAddress(VPN_IPV6_CLIENT, 126)
                        builder.addRoute("::", 0)
                    }
                }
                // VpnService.Builder forbids mixing: once
                // addDisallowedApplication has been called, every
                // addAllowedApplication throws. So the own-package
                // exclusion must be decided per split mode, not
                // applied unconditionally up front (the old order
                // silently rejected every SPLIT_ONLY app and routed
                // the whole device through the VPN).
                val uiPrefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
                val splitMode = uiPrefs.getString(
                    com.vray.vpn.AdvancedActivity.SPLIT_MODE_KEY,
                    com.vray.vpn.AdvancedActivity.SPLIT_OFF
                ) ?: com.vray.vpn.AdvancedActivity.SPLIT_OFF
                val splitApps = uiPrefs.getStringSet(
                    com.vray.vpn.AdvancedActivity.SPLIT_APPS_KEY, emptySet()
                ) ?: emptySet()
                when (splitMode) {
                    com.vray.vpn.AdvancedActivity.SPLIT_ONLY -> {
                        var allowedAdded = 0
                        splitApps.forEach { pkg ->
                            if (pkg != packageName &&
                                runCatching { builder.addAllowedApplication(pkg) }.isSuccess
                            ) {
                                allowedAdded++
                            }
                        }
                        // No valid app selected (or all removed):
                        // fall back to excluding at least ourselves
                        // so our own traffic cannot loop.
                        if (allowedAdded == 0) {
                            runCatching { builder.addDisallowedApplication(packageName) }
                        }
                    }
                    com.vray.vpn.AdvancedActivity.SPLIT_BYPASS -> {
                        runCatching { builder.addDisallowedApplication(packageName) }
                        splitApps.forEach { pkg ->
                            if (pkg != packageName) runCatching { builder.addDisallowedApplication(pkg) }
                        }
                    }
                    else -> {
                        runCatching { builder.addDisallowedApplication(packageName) }
                    }
                }
                tunInterface = runCatching { builder.establish() }.getOrNull()
                createdTun = tunInterface != null
            }
            val tun = tunInterface ?: return@withLock null
            if (generation != connectGeneration || !currentCoroutineContext().isActive) {
                if (createdTun) {
                    runCatching { tunInterface?.close() }
                    tunInterface = null
                }
                return@withLock null
            }
            if (hevActive && hevUpstreamIsWarp != warp) {
                // Upstream is changing (Xray SOCKS <-> Aether SOCKS):
                // fully stop the old HEV instance and wait before
                // starting the new one on the same TUN fd.
                stopHevTunnelAndAwait()
            }
            if (!hevActive) {
                hevActive = startHevTunnel(tun.fd, generation, warp)
            }
            if (generation != connectGeneration || !currentCoroutineContext().isActive) {
                return@withLock null
            }
            tun
        }

    /**
     * Smart two-phase connect (owner's spec, 2026-11-06).
     */
        private data class SmartWarpCandidate(
            val peer: String?,
            val transport: String,
            val delayMs: Long
        )
    
        /**
         * Runs a bounded WARP data-plane probe without attaching Aether to the
         * device TUN. Xray can therefore continue measuring/connecting while
         * Aether tests its own SOCKS path.
         *
         * A successful candidate deliberately leaves Aether running for adoption.
         * Every unsuccessful/cancelled attempt stops it.
         */
        private suspend fun probeSmartWarpForSmart(
            generation: Int
        ): SmartWarpCandidate? {
            val orchestrator =
                VrayVpnOrchestrator.getInstance(applicationContext)
            val settings = orchestrator.cachedWarpSettings()
    
            if (!settings.enabled || !aetherManager.isBinaryAvailable()) {
                return null
            }
    
            val lastGood = orchestrator.cachedWarpLastGood()
            val deadline =
                android.os.SystemClock.elapsedRealtime() + 12_000L
    
            var keepAetherRunning = false
    
            try {
                suspend fun tryAttempt(
                    peer: String?,
                    transport: String
                ): SmartWarpCandidate? {
                    if (generation != connectGeneration ||
                        !currentCoroutineContext().isActive
                    ) {
                        return null
                    }
    
                    val remaining =
                        deadline - android.os.SystemClock.elapsedRealtime()
                    if (remaining < 1_000L) return null
    
                    val started = aetherManager.start(
                        masqueSni = settings.masqueSni,
                        peer = resolveWarpPeerNumeric(peer),
                        useH2 = transport == WarpEndpointPolicy.TRANSPORT_H2,
                        generation = generation
                    )
    
                    if (!started) {
                        aetherManager.stopBlocking()
                        return null
                    }
    
                    if (generation != connectGeneration ||
                        !currentCoroutineContext().isActive
                    ) {
                        aetherManager.stopBlocking()
                        return null
                    }
    
                    val readyTimeout = if (peer == null) {
                        AetherCoreManager.SOCKS_READY_SCAN_TIMEOUT_MS
                    } else {
                        AetherCoreManager.SOCKS_READY_TIMEOUT_MS
                    }
    
                    val ready = aetherManager.awaitSocksReady(
                        timeoutMs = minOf(readyTimeout, remaining),
                        generation = generation
                    )
    
                    if (!ready ||
                        generation != connectGeneration ||
                        !currentCoroutineContext().isActive
                    ) {
                        aetherManager.stopBlocking()
                        return null
                    }
    
                    val traceRemaining =
                        deadline - android.os.SystemClock.elapsedRealtime()
    
                    if (traceRemaining < 1_000L) {
                        aetherManager.stopBlocking()
                        return null
                    }
    
                    val trace = withContext(Dispatchers.IO) {
                        WarpTraceProbe.fetch(
                            minOf(8_000L, traceRemaining).toInt()
                        )
                    }
    
                    if (generation != connectGeneration ||
                        !currentCoroutineContext().isActive
                    ) {
                        aetherManager.stopBlocking()
                        return null
                    }
    
                    if (!trace.warpOn) {
                        aetherManager.stopBlocking()
                        return null
                    }
    
                    val candidate = SmartWarpCandidate(
                        peer = peer,
                        transport = transport,
                        delayMs = trace.elapsedMs.coerceAtLeast(1L)
                    )
    
                    // Save even if Xray ultimately wins. In that case Aether is
                    // stopped, but its verified endpoint remains available for
                    // a later manual or Smart WARP connection.
                    orchestrator.saveWarpLastGood(
                        candidate.peer,
                        candidate.transport,
                        candidate.delayMs
                    )
    
                    keepAetherRunning = true
                    return candidate
                }
    
                val rangeState = settings.scanRange
    
                if (rangeState.configured) {
                    val policy = rangeState.policy ?: return null
    
                    val preferredTransport =
                        if (lastGood?.transport == WarpEndpointPolicy.TRANSPORT_H2) {
                            WarpEndpointPolicy.TRANSPORT_H2
                        } else {
                            WarpEndpointPolicy.TRANSPORT_H3
                        }
    
                    val transports = listOf(
                        preferredTransport,
                        if (preferredTransport == WarpEndpointPolicy.TRANSPORT_H2) {
                            WarpEndpointPolicy.TRANSPORT_H3
                        } else {
                            WarpEndpointPolicy.TRANSPORT_H2
                        }
                    )
    
                    val lastGoodPeer = lastGood?.endpoint
                    if (lastGoodPeer != null &&
                        policy.containsPeer(lastGoodPeer)
                    ) {
                        val candidate = tryAttempt(
                            lastGoodPeer,
                            preferredTransport
                        )
                        if (candidate != null) return candidate
                    }
    
                    for (transport in transports) {
                        if (generation != connectGeneration ||
                            !currentCoroutineContext().isActive
                        ) {
                            return null
                        }
    
                        val remaining =
                            deadline - android.os.SystemClock.elapsedRealtime()
                        if (remaining < 1_000L) break
    
                        val candidates = withContext(Dispatchers.IO) {
                            WarpRangeScanner.scan(
                                masqueSni = settings.masqueSni,
                                policy = policy,
                                transport = transport,
                                budgetMs = minOf(
                                    WarpRangeScanner.DEFAULT_STAGE_BUDGET_MS,
                                    remaining
                                )
                            )
                        }
    
                        for (candidate in candidates.take(3)) {
                            if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                                break
                            }
    
                            val verified = tryAttempt(
                                candidate.peer,
                                transport
                            )
                            if (verified != null) return verified
                        }
                    }
                } else {
                    val attempts = WarpEndpointPolicy.buildAttempts(
                        settings.endpoint,
                        lastGood?.endpoint,
                        lastGood?.transport
                    )
    
                    for (attempt in attempts) {
                        if (generation != connectGeneration ||
                            !currentCoroutineContext().isActive
                        ) {
                            return null
                        }
    
                        if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                            break
                        }
    
                        val candidate = tryAttempt(
                            attempt.peer,
                            attempt.transport
                        )
                        if (candidate != null) return candidate
                    }
                }
    
                return null
            } finally {
                if (!keepAetherRunning && generation == connectGeneration) {
                    aetherManager.stopBlocking()
                }
            }
        }

        /**
         * Adopts an already-running, verified Aether process into the existing
         * Smart TUN session. Does not increment connectGeneration and does not
         * start a second Aether process.
         */
        private suspend fun adoptSmartWarp(
            candidate: SmartWarpCandidate,
            rankedXrayNodes: List<VpnNode>,
            generation: Int
        ): Boolean {
            if (generation != connectGeneration ||
                !currentCoroutineContext().isActive
            ) {
                return false
            }
    
            val orchestrator =
                VrayVpnOrchestrator.getInstance(applicationContext)
    
            // WARP has no config_id. Close attribution to the outgoing Xray
            // config before stopHevTunnelAndAwait resets its counters.
            val usageCounters = if (hevActive) readHevCounters() else null
            orchestrator.usageTracker.onUnattributedSessionActivated(
                usageCounters?.tx,
                usageCounters?.rx
            )
    
            val smartWarpNode = warpNode.copy(name = "هوشمند • WARP")
    
            synchronized(stateLock) {
                if (generation != connectGeneration) return false
    
                verifyJob?.cancel()
                verifyJob = null
                watchdogJob?.cancel()
                watchdogJob = null
    
                twoPhaseRunning = false
                phaseOneFailed = false
                rankedStandbyNodes = rankedXrayNodes.toMutableList()
    
                warpSessionActive = true
                warpGeneration = generation
                currentNode = smartWarpNode
                lastPingMs = candidate.delayMs
            }
    
            broadcastState(
                STATE_VERIFYING,
                smartWarpNode,
                generation = generation
            )
    
            // Stop only the Xray core. Aether must remain running while
            // ensureTunAndHev changes the HEV upstream to the WARP SOCKS.
            val stoppedCore = coreMutex.withLock {
                if (generation != connectGeneration ||
                    !currentCoroutineContext().isActive
                ) {
                    false
                } else {
                    runCatching { coreController?.stopLoop() }
                    true
                }
            }
    
            if (!stoppedCore ||
                generation != connectGeneration ||
                !currentCoroutineContext().isActive
            ) {
                synchronized(stateLock) {
                    if (generation == connectGeneration) {
                        warpSessionActive = false
                        warpGeneration = -1
                    }
                }
                return false
            }
    
            // Existing TUN FD is retained. ensureTunAndHev stops the old
            // Xray-upstream HEV instance, waits for it, then starts WARP HEV.
            val tun = ensureTunAndHev(generation, warp = true)
    
            if (generation != connectGeneration ||
                !currentCoroutineContext().isActive
            ) {
                return false
            }
    
            if (tun == null) {
                synchronized(stateLock) {
                    if (generation == connectGeneration) {
                        warpSessionActive = false
                        warpGeneration = -1
                    }
                }
                return false
            }
    
            orchestrator.saveWarpLastGood(
                candidate.peer,
                candidate.transport,
                candidate.delayMs
            )
    
            synchronized(stateLock) {
                if (generation != connectGeneration) return false
                lastPingMs = candidate.delayMs
                currentNode = smartWarpNode
                warpSessionActive = true
                warpGeneration = generation
            }
    
            broadcastState(
                STATE_CONNECTED,
                smartWarpNode,
                candidate.delayMs,
                generation = generation
            )
    
            // WARP's watchdog has its own trace + RX-delta branch.
            startBackgroundFailoverWatchdog(generation)
            return true
        }
    
        /**
         * Leaves the current generation intact while moving from Smart WARP
         * to the next ranked Xray standby.
         */
        private suspend fun switchSmartWarpToXray(
            generation: Int,
            reason: String
        ) {
            if (generation != connectGeneration) return
    
            val next = synchronized(stateLock) {
                if (generation != connectGeneration) {
                    null
                } else if (rankedStandbyNodes.isNotEmpty()) {
                    rankedStandbyNodes.removeAt(0)
                } else {
                    null
                }
            }
    
            // Stop Aether before connectToNode can start Xray on the same TUN.
            aetherManager.stopBlocking()
    
            if (generation != connectGeneration) return
    
            if (next == null) {
                failAndStop(reason, generation)
                return
            }
    
            synchronized(stateLock) {
                if (generation != connectGeneration) return
                warpSessionActive = false
                warpGeneration = -1
            }
    
            connectToNode(next, generation)
        }

        private fun startSmartTwoPhase(
            allNodes: List<VpnNode>,
            targetCountry: String,
            generation: Int
        ) {
            synchronized(stateLock) {
                if (generation != connectGeneration) return
                phaseOneNodeId = null
                phaseOneFailed = false
                twoPhaseRunning = true
            }
    
            val job = serviceScope.launch {
                var adoptedWarp = false
    
                try {
                    val orchestrator =
                        VrayVpnOrchestrator.getInstance(applicationContext)
    
                    val uiPrefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
                    val smartWarpEnabled =
                        orchestrator.cachedWarpSettings().enabled &&
                            AetherCoreManager.isBinaryBundled(this@VrayVpnService) &&
                            uiPrefs.getBoolean("smart_warp_enabled", false)
    
                    val warpResult =
                        kotlinx.coroutines.CompletableDeferred<SmartWarpCandidate?>()
    
                    // This is a child of the two-phase job. Cancelling/replacing
                    // the Smart workflow also cancels the sidecar WARP probe.
                    val warpProbeJob = if (smartWarpEnabled) {
                        launch {
                            try {
                                warpResult.complete(
                                    probeSmartWarpForSmart(generation)
                                )
                            } catch (ce: CancellationException) {
                                warpResult.complete(null)
                                throw ce
                            } catch (_: Throwable) {
                                warpResult.complete(null)
                            }
                        }
                    } else {
                        warpResult.complete(null)
                        null
                    }
    
                    // Xray phase one starts as soon as the first fast result is
                    // available. The WARP probe runs concurrently in its own
                    // SOCKS process and does not touch the device TUN.
                    val ranked = orchestrator.measureWithFirstFast(
                        allNodes,
                        targetCountry
                    ) { firstFast ->
                        val shouldStartP1 = synchronized(stateLock) {
                            if (generation != connectGeneration ||
                                !twoPhaseRunning
                            ) {
                                false
                            } else {
                                phaseOneNodeId = firstFast.id
                                rankedStandbyNodes = mutableListOf()
                                true
                            }
                        }
    
                        if (shouldStartP1) {
                            connectToNode(firstFast, generation)
                        }
                    }
    
                    if (generation != connectGeneration || !isActive) {
                        return@launch
                    }
    
                    // Allow up to five additional seconds for the already-running
                    // WARP probe to finish. A completed null result returns at once.
                    val warpCandidate =
                        kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                            warpResult.await()
                        }
    
                    if (generation != connectGeneration || !isActive) {
                        return@launch
                    }
    
                    val bestXray = ranked.firstOrNull()
    
                    // WARP must beat Xray by MORE than the 100 ms bias.
                    // Equality is deliberately an Xray win.
                    val warpWins = warpCandidate != null &&
                        (
                            bestXray == null ||
                                warpCandidate.delayMs + 100L <
                                    bestXray.measuredDelayMs
                            )
    
                    if (warpWins) {
                        synchronized(stateLock) {
                            if (generation != connectGeneration) return@launch
                            twoPhaseRunning = false
                            phaseOneFailed = false
                            // Every ranked Xray candidate remains available as
                            // the Smart WARP watchdog's failover ladder.
                            rankedStandbyNodes = ranked.toMutableList()
                        }
    
                        adoptedWarp = adoptSmartWarp(
                            candidate = warpCandidate!!,
                            rankedXrayNodes = ranked,
                            generation = generation
                        )
    
                        if (adoptedWarp) {
                            return@launch
                        }
                    }
    
                    // Xray won, WARP did not finish in time, or WARP adoption
                    // failed. Do not leave a losing Aether process alive.
                    warpProbeJob?.cancel()
                    warpProbeJob?.join()
    
                    if (generation == connectGeneration) {
                        aetherManager.stopBlocking()
                    }
    
                    if (generation != connectGeneration || !isActive) {
                        return@launch
                    }
    
                    if (ranked.isEmpty()) {
                        val shouldFail = synchronized(stateLock) {
                            if (generation != connectGeneration) {
                                false
                            } else {
                                twoPhaseRunning = false
                                phaseOneNodeId == null || phaseOneFailed
                            }
                        }
    
                        if (shouldFail) {
                            failAndStop(
                                "هیچ سروری پاسخ نداد — اتصال اینترنت یا در دسترس بودن سرورها را بررسی کنید",
                                generation
                            )
                        }
                        return@launch
                    }
    
                    val best = ranked.first()
                    persistSmartBest(best)
                    val rest = ranked.drop(1)
    
                    // Preserve the existing phase-two decision atomically.
                    val nodeToConnect: VpnNode? = synchronized(stateLock) {
                        if (generation != connectGeneration) return@launch
    
                        val p1Id = phaseOneNodeId
                        val p1Failed = phaseOneFailed
                        twoPhaseRunning = false
    
                        when {
                            p1Id == null -> {
                                rankedStandbyNodes = rest.toMutableList()
                                best
                            }
    
                            p1Failed -> {
                                val candidates =
                                    ranked.filterNot { it.id == p1Id }
                                        .ifEmpty { ranked }
    
                                rankedStandbyNodes =
                                    candidates.drop(1).toMutableList()
                                candidates.first()
                            }
    
                            best.id == p1Id -> {
                                if (currentNode?.id == best.id &&
                                    (
                                        currentState == STATE_CONNECTED ||
                                            currentState == STATE_VERIFYING
                                        )
                                ) {
                                    rankedStandbyNodes = rest.toMutableList()
                                }
                                null
                            }
    
                            else -> {
                                // Keep the proven phase-one node at the END
                                // of the standby list instead of dropping it.
                                val phaseOneBackup =
                                    rest.firstOrNull { it.id == p1Id }
    
                                val orderedRest =
                                    rest.filterNot { it.id == p1Id }.toMutableList()
    
                                if (phaseOneBackup != null) {
                                    orderedRest.add(phaseOneBackup)
                                }
    
                                rankedStandbyNodes = orderedRest
    
                                if (currentNode?.id == p1Id &&
                                    (
                                        currentState == STATE_CONNECTED ||
                                            currentState == STATE_VERIFYING
                                        )
                                ) {
                                    best
                                } else {
                                    null
                                }
                            }
                        }
                    }
    
                    if (nodeToConnect != null) {
                        connectToNode(nodeToConnect, generation)
                    }
                } finally {
                    // If this generation did not adopt WARP, make sure a probe
                    // that completed successfully cannot leave Aether running.
                    if (!adoptedWarp && generation == connectGeneration) {
                        aetherManager.stopBlocking()
                    }
    
                    synchronized(stateLock) {
                        if (generation == connectGeneration) {
                            twoPhaseRunning = false
                        }
                    }
                }
            }
    
            synchronized(stateLock) {
                if (generation == connectGeneration) {
                    twoPhaseJob?.cancel()
                    twoPhaseJob = job
                } else {
                    job.cancel()
                }
            }
        }

    private fun persistSmartBest(node: VpnNode) {
        runCatching {
            getSharedPreferences("ui_prefs", MODE_PRIVATE).edit()
                .putString(SMART_BEST_ID_KEY, node.id)
                .putLong(SMART_BEST_AT_KEY, System.currentTimeMillis())
                .apply()
        }
    }

    /** Aether process died on its own: end the session as an error
     *  through the same fail path as a dead Xray node. Never a silent
     *  CONNECTED. The manager suppresses this for app-initiated stops. */
    private fun handleAetherUnexpectedExit(generation: Int) {
        serviceScope.launch {
            synchronized(stateLock) {
                if (generation != connectGeneration ||
                    !warpSessionActive ||
                    warpGeneration != generation
                ) {
                    return@launch
                }
            }
            failAndStop("اتصال WARP قطع شد", generation)
        }
    }

    /**
     * WARP session: TUN + HEV are reused unchanged, but HEV's upstream
     * is Aether's loopback SOCKS and NO Xray core is started. Honest
     * state applies: CONNECTED is broadcast only after the Aether
     * SOCKS greeting is answered AND real traffic through Aether
     * returns warp=on from Cloudflare's trace endpoint. No usage
     * accounting, no half-dead tracker, no watchdog/failover:
     * WARP has no config_id and Aether reconnects internally.
     */
    /** Aether's --peer expects a numeric address; the panel endpoint
     *  may be a hostname. Resolve hostnames to an IP before spawning
     *  (last-good storage keeps the original peer string). Resolution
     *  failure passes the original through — Aether then fails the
     *  attempt and the scan attempt still runs. */
    private suspend fun resolveWarpPeerNumeric(peer: String?): String? {
        if (peer == null) return null
        val host: String
        val port: String
        if (peer.startsWith("[")) {
            val close = peer.indexOf(']')
            if (close <= 1) return peer
            host = peer.substring(1, close)
            port = peer.substring(close + 1).removePrefix(":")
            return peer // bracketed IPv6 is already numeric
        }
        val colon = peer.lastIndexOf(':')
        if (colon <= 0) return peer
        host = peer.substring(0, colon)
        port = peer.substring(colon + 1)
        if (host.all { it.isDigit() || it == '.' }) return peer // IPv4 literal
        val resolved = withContext(Dispatchers.IO) {
            runCatching { java.net.InetAddress.getByName(host).hostAddress }
                .getOrNull()
        } ?: return peer
        return if (resolved.contains(':')) "[$resolved]:$port" else "$resolved:$port"
    }

    private suspend fun connectWarp(generation: Int) {
        val orchestrator = VrayVpnOrchestrator.getInstance(applicationContext)
        if (!orchestrator.cachedWarpSettings().enabled) {
            failAndStop("حالت WARP در تنظیمات غیرفعال است", generation)
            return
        }
        if (!aetherManager.isBinaryAvailable()) {
            failAndStop("موتور WARP در این نسخه موجود نیست", generation)
            return
        }
        synchronized(stateLock) {
            if (generation != connectGeneration) return
            warpSessionActive = true
            warpGeneration = generation
            currentNode = warpNode
            rankedStandbyNodes = mutableListOf()
            lastPingMs = -1L
            // Deliberately absent: usageTracker.onConfigActivated,
            // halfDeadTracker.beginNode, watchdog start.
        }
        broadcastState(STATE_VERIFYING, warpNode, generation = generation)

        // Stop any Xray core left by a previous session. Nothing in
        // this function starts one.
        val stoppedCore = coreMutex.withLock {
            if (generation != connectGeneration ||
                !currentCoroutineContext().isActive
            ) {
                false
            } else {
                runCatching { coreController?.stopLoop() }
                true
            }
        }
        if (!stoppedCore || generation != connectGeneration ||
            !currentCoroutineContext().isActive
        ) {
            return
        }

        val tun = ensureTunAndHev(generation, warp = true)
        if (generation != connectGeneration || !currentCoroutineContext().isActive) return
        if (tun == null) {
            failAndStop("ایجاد رابط VPN ممکن نشد", generation)
            return
        }

        val settings = orchestrator.cachedWarpSettings()
        val lastGood = orchestrator.cachedWarpLastGood()

        val rangeState = settings.scanRange
        val rangeConfigured = rangeState.configured

        val budgetDeadline =
            android.os.SystemClock.elapsedRealtime() +
                if (rangeConfigured) 150_000L
                else WARP_VERIFY_BUDGET_MS

        var usedPeer: String? = null
        var usedTransport = WarpEndpointPolicy.TRANSPORT_H3
        var verifiedDelay = -1L

        /**
         * Explicit-peer attempt only.
         *
         * Unlike the old unrestricted scan attempt, this helper never
         * starts Aether with peer=null.
         */
        suspend fun tryExplicitWarpPeer(
            peer: String,
            transport: String,
            deadline: Long
        ): Boolean {
            if (generation != connectGeneration ||
                !currentCoroutineContext().isActive
            ) return false

            val now = android.os.SystemClock.elapsedRealtime()
            val remaining = minOf(
                deadline,
                budgetDeadline
            ) - now

            if (remaining < 3_000L) return false

            val started = aetherManager.start(
                masqueSni = settings.masqueSni,
                peer = resolveWarpPeerNumeric(peer),
                useH2 = transport == WarpEndpointPolicy.TRANSPORT_H2,
                generation = generation
            )

            if (!started) {
                if (generation == connectGeneration) delay(250L)
                return false
            }

            if (generation != connectGeneration ||
                !currentCoroutineContext().isActive
            ) {
                aetherManager.stopBlocking()
                return false
            }

            val ready = aetherManager.awaitSocksReady(
                timeoutMs = minOf(
                    AetherCoreManager.SOCKS_READY_TIMEOUT_MS,
                    remaining
                ),
                generation = generation
            )

            var trace: WarpTraceProbe.Result? = null

            if (ready && generation == connectGeneration) {
                val traceRemaining =
                    minOf(deadline, budgetDeadline) -
                        android.os.SystemClock.elapsedRealtime()

                if (traceRemaining >= 3_000L) {
                    trace = withContext(Dispatchers.IO) {
                        WarpTraceProbe.fetch(
                            minOf(
                                WARP_TRACE_TIMEOUT_MS,
                                traceRemaining
                            ).toInt()
                        )
                    }
                }
            }

            val verified = trace

            if (verified != null && verified.warpOn &&
                generation == connectGeneration
            ) {
                usedPeer = peer
                usedTransport = transport
                verifiedDelay = verified.elapsedMs.coerceAtLeast(1L)
                return true
            }

            if (generation != connectGeneration ||
                !currentCoroutineContext().isActive
            ) return false

            aetherManager.stopBlocking()
            delay(250L)
            return false
        }

        if (rangeConfigured) {
            // Invalid configured ranges must fail honestly. Never
            // fall through to Aether's unrestricted endpoint scan.
            val policy = rangeState.policy

            if (policy == null) {
                failAndStop(
                    "بازه اسکن WARP نامعتبر است",
                    generation
                )
                return
            }

            val preferredTransport =
                if (lastGood?.transport == WarpEndpointPolicy.TRANSPORT_H2)
                    WarpEndpointPolicy.TRANSPORT_H2
                else
                    WarpEndpointPolicy.TRANSPORT_H3

            val otherTransport =
                if (preferredTransport == WarpEndpointPolicy.TRANSPORT_H2)
                    WarpEndpointPolicy.TRANSPORT_H3
                else
                    WarpEndpointPolicy.TRANSPORT_H2

            val transports = listOf(
                preferredTransport,
                otherTransport
            )

            // Maximum 65 seconds for each transport. The complete
            // range workflow has a separate 150-second deadline.
            val preferredDeadline = minOf(
                budgetDeadline,
                android.os.SystemClock.elapsedRealtime() + 65_000L
            )

            // A previously verified endpoint is only a seed when it
            // remains inside the newly configured range.
            val lastGoodPeer = lastGood?.endpoint

            if (lastGood != null &&
                (lastGoodPeer == null ||
                    !policy.containsPeer(lastGoodPeer))
            ) {
                orchestrator.clearWarpLastGood()
            }

            if (lastGoodPeer != null &&
                policy.containsPeer(lastGoodPeer)
            ) {
                tryExplicitWarpPeer(
                    peer = lastGoodPeer,
                    transport = preferredTransport,
                    deadline = preferredDeadline
                )
            }

            // The panel-suggested endpoint, when inside the range, is
            // tried directly before scanning: the operator picked it
            // deliberately, and pre-probes may yield nothing on some
            // carriers even when the endpoint itself works.
            val suggestedPeer = WarpEndpointPolicy.masquePeer(settings.endpoint)
            if (verifiedDelay < 1L &&
                suggestedPeer != null &&
                suggestedPeer != lastGoodPeer &&
                policy.containsPeer(suggestedPeer)
            ) {
                tryExplicitWarpPeer(
                    peer = suggestedPeer,
                    transport = preferredTransport,
                    deadline = preferredDeadline
                )
            }

            // Strict order: preferred transport, then other transport.
            for ((index, transport) in transports.withIndex()) {
                if (verifiedDelay > 0L) break

                if (generation != connectGeneration ||
                    !currentCoroutineContext().isActive
                ) return

                val transportDeadline = if (index == 0) {
                    preferredDeadline
                } else {
                    minOf(
                        budgetDeadline,
                        android.os.SystemClock.elapsedRealtime() +
                            65_000L
                    )
                }

                val remaining =
                    transportDeadline -
                        android.os.SystemClock.elapsedRealtime()

                if (remaining < 3_000L) continue

                // Stage 1: QUIC VN or TLS ClientHello probes, concurrency
                // 8, 1200 ms per probe, top-eight re-probe.
                val candidates = withContext(Dispatchers.IO) {
                    WarpRangeScanner.scan(
                        masqueSni = settings.masqueSni,
                        policy = policy,
                        transport = transport,
                        budgetMs = minOf(
                            WarpRangeScanner.DEFAULT_STAGE_BUDGET_MS,
                            remaining
                        )
                    )
                }

                if (generation != connectGeneration ||
                    !currentCoroutineContext().isActive
                ) return

                // Stage 2: only the three best candidates reach Aether.
                // When pre-probes found nothing (carrier filtering),
                // still try a few sampled in-range peers directly.
                val stage2Peers = if (candidates.isNotEmpty()) {
                    candidates.take(3).map { it.peer }
                } else {
                    policy.sampleCandidates(3)
                }
                for (peer in stage2Peers) {
                    if (verifiedDelay > 0L) break

                    if (android.os.SystemClock.elapsedRealtime() >=
                        transportDeadline
                    ) break

                    tryExplicitWarpPeer(
                        peer = peer,
                        transport = transport,
                        deadline = transportDeadline
                    )
                }
            }

            // Tiny-range direct fallback: when the entire configured
            // range has four or fewer addresses, attempt its actual
            // addresses directly after both pre-probe stages.
            //
            // This remains strict: no peer=null attempt is permitted.
            if (verifiedDelay < 1L && policy.totalIps <= 4L) {
                val directPeers = policy.sampleCandidates(4)

                for (peer in directPeers) {
                    if (verifiedDelay > 0L) break

                    for (transport in transports) {
                        if (verifiedDelay > 0L) break

                        if (android.os.SystemClock.elapsedRealtime() >=
                            budgetDeadline
                        ) break

                        tryExplicitWarpPeer(
                            peer = peer,
                            transport = transport,
                            deadline = budgetDeadline
                        )
                    }
                }
            }
        } else {
            // No configured range: preserve the existing behavior.
            val attempts = WarpEndpointPolicy.buildAttempts(
                settings.endpoint,
                lastGood?.endpoint,
                lastGood?.transport
            )

            for (attempt in attempts) {
                if (generation != connectGeneration ||
                    !currentCoroutineContext().isActive
                ) return

                val remaining =
                    budgetDeadline -
                        android.os.SystemClock.elapsedRealtime()

                if (remaining < 3_000L) break

                val started = aetherManager.start(
                    masqueSni = settings.masqueSni,
                    peer = resolveWarpPeerNumeric(attempt.peer),
                    useH2 = attempt.transport ==
                        WarpEndpointPolicy.TRANSPORT_H2,
                    generation = generation
                )

                if (!started) {
                    if (generation != connectGeneration) return
                    delay(500L)
                    continue
                }

                if (generation != connectGeneration) {
                    aetherManager.stopBlocking()
                    return
                }

                val readyTimeoutMs = if (attempt.peer == null) {
                    AetherCoreManager.SOCKS_READY_SCAN_TIMEOUT_MS
                } else {
                    AetherCoreManager.SOCKS_READY_TIMEOUT_MS
                }

                val ready = aetherManager.awaitSocksReady(
                    timeoutMs = minOf(
                        readyTimeoutMs,
                        remaining
                    ),
                    generation = generation
                )

                var trace: WarpTraceProbe.Result? = null

                if (ready && generation == connectGeneration) {
                    val traceRemaining =
                        budgetDeadline -
                            android.os.SystemClock.elapsedRealtime()

                    if (traceRemaining >= 3_000L) {
                        trace = withContext(Dispatchers.IO) {
                            WarpTraceProbe.fetch(
                                minOf(
                                    WARP_TRACE_TIMEOUT_MS,
                                    traceRemaining
                                ).toInt()
                            )
                        }
                    }
                }

                val verifiedTrace = trace

                if (verifiedTrace != null && verifiedTrace.warpOn) {
                    usedPeer = attempt.peer
                    usedTransport = attempt.transport
                    verifiedDelay =
                        verifiedTrace.elapsedMs.coerceAtLeast(1L)
                    break
                }

                if (generation != connectGeneration ||
                    !currentCoroutineContext().isActive
                ) return

                aetherManager.stopBlocking()
                delay(500L)
            }
        }

        if (verifiedDelay < 1L) {
            failAndStop("WARP پاسخ نداد — داده‌ای از تونل رد نشد", generation)
            return
        }

        synchronized(stateLock) {
            if (generation != connectGeneration) return
            lastPingMs = verifiedDelay
        }
        if (generation != connectGeneration || !currentCoroutineContext().isActive) return

        orchestrator.saveWarpLastGood(usedPeer, usedTransport, verifiedDelay)
        broadcastState(STATE_CONNECTED, warpNode, verifiedDelay, generation = generation)
        // No watchdog, no peer failover, no usage flush scheduling:
        // transient drops are Aether's internal reconnection job.
    }

    private fun connectToNode(node: VpnNode, generation: Int) {
        val job: Job
        // Usage accounting (aggregated per-config only, never per-user):
        // snapshot the HEV counters BEFORE the switch is committed, so
        // the bytes since the last baseline are attributed to the config
        // that actually carried them. connectToNode is invoked on every
        // config switch (initial connect, peer failover, smart best-effort,
        // user pick). The snapshot runs outside the lock; activation is
        // applied only when the generation check passes below.
        val usageCounters = if (hevActive) readHevCounters() else null
        synchronized(stateLock) {
            if (generation != connectGeneration) return
            if (warpSessionActive && warpGeneration == generation) {
                warpSessionActive = false
                warpGeneration = -1
            }
            // Chain usage is attributed to its exit hop (reportingConfigId).
            VrayVpnOrchestrator.getInstance(applicationContext)
                .usageTracker
                .onConfigActivated(node.reportingConfigId, usageCounters?.tx, usageCounters?.rx)
            halfDeadTracker.beginNode(
                android.os.SystemClock.elapsedRealtime()
            )
            watchdogJob?.cancel()
            watchdogJob = null
            verifyJob?.cancel()
            currentNode = node
            job = serviceScope.launch {
                if (generation != connectGeneration || !isActive) return@launch
                broadcastState(STATE_VERIFYING, node, generation = generation)

                val effectiveStarted = startCoreForNode(node, generation)
                if (generation != connectGeneration || !isActive) return@launch

                if (!effectiveStarted) {
                    onNodeFailed("خطا در راه‌اندازی هسته Xray", node.id, generation)
                    return@launch
                }

                val patientNode = node.id == manualChosenNodeId || node.id == bestEffortNodeId
                var attemptIndex = 0
                suspend fun attemptOnce(): Long {
                    // The core is ready to pass traffic within a few
                    // hundred ms; the first probe previously slept
                    // the full 2 s interval before even trying.
                    val waitMs = if (attemptIndex++ == 0) 250L else VERIFY_INTERVAL_MS
                    delay(waitMs)
                    if (generation != connectGeneration || !currentCoroutineContext().isActive) return -1L
                    val running = runCatching { coreController?.isRunning == true }.getOrDefault(false)
                    return if (running) {
                        runCatching { coreController?.measureDelay(TEST_URL) ?: -1L }.getOrDefault(-1L)
                    } else -1L
                }

                var verifiedDelay = -1L
                if (patientNode) {
                    // Monotonic clock: immune to NTP wall-clock jumps right after tunnel bring-up.
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    var coreRestarted = false
                    while (isActive && generation == connectGeneration &&
                        android.os.SystemClock.elapsedRealtime() - startedAt < PATIENT_VERIFY_BUDGET_MS
                    ) {
                        val delayMs = attemptOnce()
                        if (delayMs >= 1L) {
                            verifiedDelay = delayMs
                            break
                        }
                        if (!coreRestarted &&
                            generation == connectGeneration &&
                            android.os.SystemClock.elapsedRealtime() - startedAt >= PATIENT_VERIFY_BUDGET_MS / 2
                        ) {
                            coreRestarted = true
                            if (!startCoreForNode(node, generation)) break
                        }
                    }
                } else {
                    for (attempt in 0 until VERIFY_ATTEMPTS) {
                        if (!isActive || generation != connectGeneration) return@launch
                        val delayMs = attemptOnce()
                        val verifyLimit = PingPolicy.timeoutMs + 1_000L
                        if (delayMs in 1..verifyLimit) {
                            verifiedDelay = delayMs
                            break
                        }
                    }
                }

                if (generation != connectGeneration || !isActive) return@launch

                if (verifiedDelay >= 1L) {
                    val wasSmartFast = synchronized(stateLock) {
                        if (generation != connectGeneration) return@launch
                        lastPingMs = verifiedDelay
                        val fast = smartFastReconnect
                        smartFastReconnect = false
                        fast
                    }
                    // F1: a verified-successful connect ends the
                    // failover round — a later failure in this session
                    // may walk the whole peer group again (initial,
                    // failover and standby connects all land here).
                    synchronized(stateLock) {
                        if (generation == connectGeneration) {
                            triedPeerIdsInRound.clear()
                        }
                    }
                    halfDeadTracker.onConnected(
                        android.os.SystemClock.elapsedRealtime()
                    )
                    recordVerifiedConnection(node, generation)
                    broadcastState(STATE_CONNECTED, node, verifiedDelay, generation = generation)
                    scheduleUsageFlushAfterConnect()
                    if (wasSmartFast) {
                        persistSmartBest(node)
                        val anchorId = node.id
                        val refreshJob = serviceScope.launch {
                            runCatching {
                                val orch = VrayVpnOrchestrator.getInstance(applicationContext)
                                val all = orch.syncConfigsWithFallback()
                                if (generation != connectGeneration || !isActive) return@runCatching
                                val pool = orch.rankConfigsByRealDelay(all, "AUTO")
                                    .filterNot { it.id == anchorId }
                                synchronized(stateLock) {
                                    if (generation == connectGeneration &&
                                        pool.isNotEmpty() &&
                                        currentState == STATE_CONNECTED &&
                                        currentNode?.id == anchorId
                                    ) {
                                        rankedStandbyNodes = pool.toMutableList()
                                    }
                                }
                            }
                        }
                        synchronized(stateLock) {
                            if (generation == connectGeneration) {
                                poolRefreshJob?.cancel()
                                poolRefreshJob = refreshJob
                            } else {
                                refreshJob.cancel()
                            }
                        }
                    }
                    startBackgroundFailoverWatchdog(generation)
                    return@launch
                }
                onNodeFailed("سرور «${node.name}» پاسخ نداد — داده‌ای از تونل رد نشد", node.id, generation)
            }
            verifyJob = job
        }
    }

    /**
     * Starts the core for [node] on the best available packet path.
     */
    private suspend fun startCoreForNode(node: VpnNode, generation: Int): Boolean {
        if (generation != connectGeneration) return false
        routingDegraded = false
        if (hevActive && node.hevJsonConfig.isNotBlank()) {
            // The stored hev config carries a placeholder SOCKS inbound
            // (fixed port, no auth). Patch in this session's port and
            // credentials; if that fails the core must NOT start on the
            // placeholder (hev would not be able to reach it and the
            // session would look connected with no traffic) — fall
            // through to the classic Xray TUN path instead.
            val hevConfig = hevSocks?.let { params ->
                runCatching { HevSocksGuard.applyToXrayConfig(node.hevJsonConfig, params) }
                    .getOrNull()
            }
            if (hevConfig != null && runStartLoop(hevConfig, 0, generation)) return true
            if (generation != connectGeneration) return false
        }
        // Before switching to the Xray TUN path, stop HEV and WAIT for its
        // native loop to exit whenever it is still active — including when
        // this node simply has no hev config (blank). Otherwise
        // hev-socks5-tunnel and Xray would both read the same TUN fd and
        // corrupt each other's packets.
        val tunFd = coreMutex.withLock {
            if (generation != connectGeneration) return false
            if (hevActive || hevJob != null) {
                stopHevTunnelAndAwait()
            }
            tunInterface?.fd ?: -1
        }
        if (tunFd <= 0 || generation != connectGeneration) return false
        if (runStartLoop(node.xrayJsonConfig, tunFd, generation)) return true
        if (generation != connectGeneration) return false
        // A failed start is often a core that is still unwinding, not a
        // broken config: retry the SAME full config once before degrading.
        delay(250)
        if (runStartLoop(node.xrayJsonConfig, tunFd, generation)) return true
        if (generation != connectGeneration) return false
        // Last resort: the probe config has no routing section at all, so
        // bypass_iran and the port-53 rule are silently gone. That means
        // DNS leaves the tunnel through the proxy outbound, which a
        // TCP-only server cannot carry — the session shows CONNECTED while
        // every lookup stalls. Start it, but say so in the notification
        // instead of reporting a normal tunnel.
        if (runStartLoop(node.probeJsonConfig, tunFd, generation)) {
            routingDegraded = true
            return true
        }
        return false
    }

    private suspend fun runStartLoop(config: String, fd: Int, generation: Int): Boolean =
        coreMutex.withLock {
            if (generation != connectGeneration || !currentCoroutineContext().isActive) {
                return@withLock false
            }
            try {
                val controller = ensureCoreControllerLocked() ?: return@withLock false
                val wasRunning = controller.isRunning
                if (wasRunning) {
                    controller.stopLoop()
                    // Only a restart needs a settle delay; a cold
                    // start previously waited the full 300 ms for
                    // nothing.
                    delay(120)
                }
                if (generation != connectGeneration || !currentCoroutineContext().isActive) {
                    return@withLock false
                }
                controller.startLoop(config, fd)
                true
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                Log.e(
                    "VrayVpnService",
                    "Xray startLoop failed: ${error.javaClass.simpleName}: ${error.message}"
                )
                false
            }
        }

    // ------------------------------------------------------------------
    // hev-socks5-tunnel — the native packet forwarder.
    // ------------------------------------------------------------------
    private suspend fun startHevTunnel(
        fd: Int,
        generation: Int,
        warp: Boolean = false
    ): Boolean {
        if (fd <= 0 || generation != connectGeneration) return false
        // Wait briefly if a previous native hev instance is still unwinding.
        if (runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)) {
            stopHevTunnelAndAwait()
        }
        if (generation != connectGeneration) return false
        // One upstream per tunnel session. Xray: one parameter set per
        // session, kept across hev restarts so port/credentials always
        // match the running core. WARP: fixed unauthenticated Aether
        // loopback SOCKS, no session credentials at all (hevSocks is
        // not even created). Reading hevUpstreamIsWarp here makes any
        // in-session hev restart revive the correct upstream — but
        // note recoverPacketPath's body was not in the package; the
        // builder must confirm it routes through startHevTunnel.
        val hevYaml = if (warp) {
            HevSocksGuard.buildHevYamlWarp(
                mtu = VPN_MTU,
                ipv4 = "10.26.26.1",
                ipv6 = if (ENABLE_IPV6_TUNNEL) VPN_IPV6_HEV else null
            )
        } else {
            val socksParams = hevSocks
                ?: HevSocksGuard.newParams().also { hevSocks = it }
            HevSocksGuard.buildHevYaml(
                mtu = VPN_MTU,
                ipv4 = "10.26.26.1",
                ipv6 = if (ENABLE_IPV6_TUNNEL) VPN_IPV6_HEV else null,
                params = socksParams
            )
        }
        val configFile = runCatching {
            java.io.File(filesDir, "hev-socks5-tunnel.yaml").apply {
                writeText(hevYaml)
                // The file now holds the session's SOCKS password:
                // readable by this app only (filesDir already is, this
                // makes the intent explicit).
                setReadable(false, false)
                setReadable(true, true)
                setWritable(false, false)
                setWritable(true, true)
            }
        }.getOrNull() ?: return false
        if (generation != connectGeneration) return false
        val tproxyJob = serviceScope.launch {
            runCatching { TProxyService.TProxyStartService(configFile.absolutePath, fd) }
        }
        hevJob = tproxyJob
        // Poll for readiness instead of a blind 600 ms sleep: HEV is
        // normally up within 30–80 ms, so the poll saves ~500 ms of
        // connect time; 600 ms stays as the ceiling.
        var running = false
        try {
            val deadline = android.os.SystemClock.elapsedRealtime() + 600L
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                if (generation != connectGeneration) break
                if (runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)) {
                    running = true
                    break
                }
                delay(40)
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) { stopHevTunnelAndAwait() }
            throw ce
        }
        if (generation != connectGeneration) {
            stopHevTunnelAndAwait()
            return false
        }
        if (!running) {
            running = runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)
        }
        if (!running) {
            stopHevTunnelAndAwait()
        } else {
            hevUpstreamIsWarp = warp
        }
        return running
    }

    /** True when the packet path that carries device traffic is up:
     *  either the HEV forwarder is still running (fast path) or the core
     *  owns the TUN fd itself (classic path). A session whose core is
     *  "running" but whose forwarder silently died passes the delay test
     *  (it measures the outbound through a temporary core) while nothing
     *  flows — that was the "connected but nothing loads" shape. */
    private fun packetPathAlive(): Boolean {
        if (tunInterface == null) return false
        if (!hevActive) return true
        return runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)
    }

    /**
     * TProxyGetStats() is an AAR/JNI boundary whose long[] layout —
     * [tx_packets, tx_bytes, rx_packets, rx_bytes] — is verified (see
     * [HevStats]). A parse failure means the counters cannot be
     * trusted: log once and return null, which the watchdog treats
     * as "no flow evidence this tick" (probe scoring continues, the
     * flow term abstains).
     */
    private fun readHevCounters(): HalfDeadTracker.FlowCounters? {
        if (!hevActive) return null
        val raw = runCatching {
            TProxyService.TProxyGetStats()
        }.getOrNull()
        val stats = HevStats.parse(raw)
        if (stats == null) {
            logHevStatsFailureOnce()
            return null
        }
        return HalfDeadTracker.FlowCounters(
            tx = stats.txBytes,
            rx = stats.rxBytes
        )
    }

    /** Warns once per process when HEV stats are unusable, so a
     *  native-layout surprise is visible in logcat without spamming
     *  every watchdog tick. */
    private fun logHevStatsFailureOnce() {
        if (hevStatsFailureLogged) return
        hevStatsFailureLogged = true
        Log.w(
            "VrayVpnService",
            "HEV stats unavailable or unexpected layout; flow scoring disabled"
        )
    }

    /**
     * Repairs a silently-dead HEV forwarder on the live session: restarts
     * tun2socks on the same TUN fd, and if that fails degrades the session
     * to the classic Xray TUN path. Returns true when the path is usable
     * afterwards. Never moves the user to another server — the node itself
     * may be perfectly healthy.
     */
    private suspend fun recoverPacketPath(node: VpnNode?, generation: Int): Boolean {
        if (generation != connectGeneration) return false
        if (packetPathAlive()) return true
        if (!hevActive) return false
        hevActive = false
        val tun = tunInterface ?: return false
        if (startHevTunnel(tun.fd, generation)) return true
        // Fast path cannot be restored: rebuild the core on the TUN fd.
        if (node != null) {
            if (startCoreForNode(node, generation)) return true
        }
        return false
    }

    /** Signals native hev-socks5-tunnel to stop and waits (bounded) for its
     *  blocking native loop to exit before the caller closes or reuses the TUN fd. */
    private suspend fun stopHevTunnelAndAwait() {
        val job = hevJob
        hevJob = null
        val wasRunning = hevActive || job != null ||
            runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)
        // Usage accounting: the HEV counters are about to be zeroed by
        // the teardown / core switch. Commit whatever the active config
        // accumulated since the last baseline while hevActive is still
        // true (after this line readHevCounters() returns null).
        // WARP has no config_id: its bytes must never be committed to
        // whatever Xray config the tracker last activated. Switching
        // Xray->WARP still commits here, because the flag still
        // describes the OLD (Xray) upstream at this moment.
        if (hevActive && !hevUpstreamIsWarp) {
            runCatching {
                readHevCounters()?.let { c ->
                    VrayVpnOrchestrator.getInstance(applicationContext)
                        .usageTracker
                        .commitCurrent(c.tx, c.rx)
                }
            }
        }
        hevActive = false
        hevUpstreamIsWarp = false
        if (!wasRunning) return
        runCatching { TProxyService.TProxyStopService() }
        if (job != null) {
            withTimeoutOrNull(1_500L) { job.join() }
            if (job.isActive) job.cancel()
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + 500L
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (!runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)) break
            delay(25)
        }
    }

    private fun onNodeFailed(reason: String, failedNodeId: String? = null, generation: Int = connectGeneration) {
        if (generation != connectGeneration) return
        val cur = synchronized(stateLock) { currentNode }
        val failedNode = when {
            cur != null && (failedNodeId == null || cur.id == failedNodeId) -> cur
            failedNodeId != null -> VrayVpnOrchestrator.getInstance(applicationContext).cachedNodesOrNull()?.firstOrNull { it.id == failedNodeId }
            else -> null
        }
        if (failedNode?.peerGroupId != null && tryPeerFailover(failedNode, generation)) {
            return
        }
        val retryFromSmartFast = synchronized(stateLock) {
            if (generation != connectGeneration) return
            if (smartFastReconnect) {
                smartFastReconnect = false
                true
            } else {
                false
            }
        }
        if (retryFromSmartFast) {
            runCatching {
                getSharedPreferences("ui_prefs", MODE_PRIVATE).edit()
                    .remove(SMART_BEST_ID_KEY)
                    .remove(SMART_BEST_AT_KEY)
                    .apply()
            }
            startSmartTunnelWorkflow("AUTO", null)
            return
        }
        if (failedNodeId != null && failedNodeId == manualChosenNodeId) {
            failAndStop(reason, generation)
            return
        }
        var waitForPhaseTwo = false
        val next = synchronized(stateLock) {
            if (generation != connectGeneration) return
            if (rankedStandbyNodes.isNotEmpty()) {
                rankedStandbyNodes.removeAt(0)
            } else {
                if (twoPhaseRunning && failedNodeId != null && failedNodeId == phaseOneNodeId) {
                    // The phase-2 sweep is still measuring healthy servers;
                    // failing here would cancel it and throw away the whole
                    // ranked list. Mark phase 1 failed atomically under
                    // stateLock so phase 2 always picks up a replacement.
                    phaseOneFailed = true
                    waitForPhaseTwo = true
                }
                null
            }
        }
        if (next != null) {
            connectToNode(next, generation)
        } else if (waitForPhaseTwo) {
            broadcastState(STATE_CONNECTING, generation = generation)
        } else {
            failAndStop(reason, generation)
        }
    }

    /**
     * Always serialized through the CommandHandler, so a failure
     * raised by an older generation's coroutine can never tear down
     * a NEWER generation's tunnel/foreground state off-queue. When
     * already running on the handler thread it executes inline.
     */
    private fun failAndStop(message: String, generation: Int? = null) {
        val handler = commandHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.obtainMessage(
                ServiceCommand.FAIL_AND_STOP.ordinal,
                FailRequest(message, generation)
            ).sendToTarget()
            return
        }
        handleFailAndStopCommand(message, generation)
    }

    private fun handleFailAndStopCommand(message: String, generation: Int?) {
        val shouldFail = synchronized(stateLock) {
            if (generation != null && generation != connectGeneration) {
                false
            } else {
                connectGeneration++
                activeTargetCountry = null
                activePreferredNodeId = null
                smartFastReconnect = false
                phaseOneNodeId = null
                twoPhaseRunning = false
                phaseOneFailed = false
                triedPeerIdsInRound.clear()
                cancelActiveJobsLocked()
                true
            }
        }
        if (!shouldFail) return
        broadcastState(STATE_ERROR, message = message)
        teardownTunnel()
        stopSelfSafely()
    }

    private fun notifyHalfDead(
        generation: Int,
        backoff: Boolean = false,
        keepPeerNotice: Boolean = false
    ) {
        val node = synchronized(stateLock) {
            if (generation != connectGeneration ||
                currentState != STATE_CONNECTED
            ) return
            currentNode
        } ?: return

        if (backoff) {
            halfDeadTracker.startSwitchBackoff(
                android.os.SystemClock.elapsedRealtime()
            )
        } else {
            // No peer exists for this manual node. Repeated detector
            // notifications would not help; wait for user action.
            halfDeadTracker.suppress()
        }

        // keepPeerNotice (F7): the F7 no-candidate notice is the text
        // that must stay visible for this event — still suppress the
        // detector and broadcast the ping, but do not overwrite the
        // notification with the generic "server slowed" text.
        broadcastPingUpdate(
            lastPingMs,
            generation,
            if (keepPeerNotice) {
                null
            } else {
                "سرور «${node.name}» کند شده است — اتصال برقرار است"
            }
        )
    }

    /**
     * Process one scored half-dead trigger. A fresh same-node core
     * session gets the first chance to repair session/NAT rot.
     */
    private suspend fun handleHalfDead(
        node: VpnNode,
        generation: Int
    ): Boolean {
        if (generation != connectGeneration) return false

        val now = android.os.SystemClock.elapsedRealtime()
        val manual = node.id == manualChosenNodeId
        val maxRestarts = if (node.udpBased) 2 else 1

        if (halfDeadTracker.restartAllowed(now, maxRestarts)) {
            if (startCoreForNode(node, generation)) {
                if (generation != connectGeneration) return false
                halfDeadTracker.recordRestart(
                    android.os.SystemClock.elapsedRealtime()
                )
                updateNotification(
                    node.name,
                    "در حال بازسازی نشست اتصال…"
                )
                return true
            }
        }

        // A third switch inside the 10-minute budget is not allowed.
        // Stay connected and evaluate only once per minute for 10 min.
        if (!halfDeadTracker.canSwitch(now)) {
            notifyHalfDead(generation, backoff = true)
            return true
        }

        if (node.peerGroupId != null) {
            if (tryPeerFailover(
                    node,
                    generation,
                    PeerFailoverReason.HALF_DEAD
                )
            ) {
                halfDeadTracker.recordSwitch(now)
                return true
            }
        }

        if (manual) {
            // D2: no peer for a manually selected node means notify-only.
            // A group member whose failover found no candidate already
            // surfaced the F7 notice (subject to its per-session
            // throttle): keep THAT text visible instead of
            // overwriting it with the generic "server slowed" text.
            notifyHalfDead(
                generation,
                keepPeerNotice = node.peerGroupId != null
            )
            return true
        }

        // Smart/pool mode: preserve the existing standby ladder.
        val next = synchronized(stateLock) {
            if (generation != connectGeneration) return false
            if (rankedStandbyNodes.isNotEmpty()) {
                rankedStandbyNodes.removeAt(0)
            } else null
        }
        if (next != null) {
            connectToNode(next, generation)
            return true
        }

        failAndStop(
            "اتصال به سرور ناپایدار است و سرور جایگزینی پاسخ نداد",
            generation
        )
        return true
    }

    /**
     * پایشگر هوشمند پس‌زمینه: هر ۱۲ ثانیه سلامت تانل را بررسی می‌کند.
     */
    private fun startBackgroundFailoverWatchdog(generation: Int) {
        synchronized(stateLock) {
            if (generation != connectGeneration) return
            watchdogJob?.cancel()
            watchdogJob = serviceScope.launch {
                var consecutiveFailures = 0
                val uiPrefs = getSharedPreferences("ui_prefs", MODE_PRIVATE)
                val powerManager = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                while (isActive && generation == connectGeneration) {
                    // The Advanced screen's watchdog toggle is a real
                    // switch: while off, no periodic ping and no
                    // automatic failover — just re-check the toggle
                    // every 10 s so turning it back on takes effect.
                    if (!uiPrefs.getBoolean("watchdog", true)) {
                        delay(10_000L)
                        continue
                    }
                    // Screen off: poll every 60 s instead of 12 s so
                    // the radio is not kept awake for the watchdog.
                    val smartWarpSession = synchronized(stateLock) {
                        generation == connectGeneration &&
                            warpSessionActive &&
                            warpGeneration == generation &&
                            activeTargetCountry == "AUTO" &&
                            activePreferredNodeId == null
                    }
                    val pollDelayMs = when {
                        smartWarpSession -> 30_000L
                        powerManager?.isInteractive == false -> 60_000L
                        else -> 12_000L
                    }
                    delay(pollDelayMs)
                    if (!isActive || generation != connectGeneration) return@launch
                    if (!uiPrefs.getBoolean("watchdog", true)) continue
                    val stillSmartWarp = synchronized(stateLock) {
                        generation == connectGeneration &&
                            warpSessionActive &&
                            warpGeneration == generation &&
                            activeTargetCountry == "AUTO" &&
                            activePreferredNodeId == null &&
                            currentNode?.id == warpNode.id
                    }
                    if (stillSmartWarp) {
                        if (!hasUnderlyingNetwork()) {
                            consecutiveFailures = 0
                            continue
                        }
                        val before = readHevCounters()
                        val trace = withContext(Dispatchers.IO) {
                            WarpTraceProbe.fetch()
                        }
                        if (!isActive || generation != connectGeneration) {
                            return@launch
                        }
                        val after = readHevCounters()
                        val rxAdvanced =
                            before != null &&
                                after != null &&
                                after.rx > before.rx
                        if (trace.warpOn && rxAdvanced) {
                            consecutiveFailures = 0
                            val liveDelay = trace.elapsedMs.coerceAtLeast(1L)
                            synchronized(stateLock) {
                                if (generation == connectGeneration &&
                                    warpSessionActive &&
                                    warpGeneration == generation
                                ) {
                                    lastPingMs = liveDelay
                                }
                            }
                            broadcastPingUpdate(liveDelay, generation)
                        } else {
                            consecutiveFailures++
                            if (consecutiveFailures >= 2) {
                                switchSmartWarpToXray(
                                    generation,
                                    "اتصال WARP ناپایدار شد و سرور جایگزینی پاسخ نداد"
                                )
                                return@launch
                            }
                        }
                        continue
                    }
                    val liveDelay = runCatching {
                        val ctrl = coreController
                        if (ctrl?.isRunning == true) ctrl.measureDelay(TEST_URL) else -1L
                    }.getOrDefault(-1L)
                    if (!isActive || generation != connectGeneration) return@launch

                    // Captured BEFORE the packet-path repair inside the
                    // alive branch below: a tick that starts with a dead
                    // local forwarder is never scored against the node.
                    val packetPathWasDead = !packetPathAlive()

                    val aliveLimit = if (currentNode?.id == manualChosenNodeId || currentNode?.id == bestEffortNodeId) {
                        Long.MAX_VALUE
                    } else {
                        PingPolicy.timeoutMs
                    }
                    if (liveDelay in 1..aliveLimit) {
                        consecutiveFailures = 0
                        broadcastPingUpdate(liveDelay, generation)
                        // The delay test proves the OUTBOUND works; it does
                        // not prove the local packet path does. Check the
                        // forwarder and rebuild it in place when it died,
                        // instead of failing over to another server.
                        if (!packetPathAlive()) {
                            val liveNode = synchronized(stateLock) {
                                if (generation != connectGeneration) return@launch
                                currentNode
                            }
                            if (!recoverPacketPath(liveNode, generation)) {
                                consecutiveFailures++
                            }
                        }
                    } else if (!hasUnderlyingNetwork()) {
                        // The phone itself has no network right now —
                        // a dead tunnel measurement says nothing about
                        // the node. Don't count it, don't fail over.
                        consecutiveFailures = 0
                        halfDeadTracker.onNetworkLost()
                    } else {
                        consecutiveFailures++
                        if (consecutiveFailures >= 2) {
                            val activeNode = synchronized(stateLock) {
                                if (generation != connectGeneration) return@launch
                                currentNode
                            }
                            if (activeNode?.peerGroupId != null && tryPeerFailover(activeNode, generation)) {
                                return@launch
                            }
                            val next = synchronized(stateLock) {
                                if (generation != connectGeneration) return@launch
                                if (rankedStandbyNodes.isNotEmpty()) rankedStandbyNodes.removeAt(0) else null
                            }
                            if (next != null) {
                                connectToNode(next, generation)
                                return@launch
                            }
                            failAndStop("اتصال قطع شد و سرور جایگزینی پاسخ نداد", generation)
                            return@launch
                        }
                    }

                    // Half-dead detector: scoring runs only after the
                    // hard-death logic above has had its opportunity to
                    // handle the same probe, and never on a tick that
                    // started with a dead local packet path.
                    val activeNode = synchronized(stateLock) {
                        if (generation != connectGeneration) return@launch
                        if (currentState != STATE_CONNECTED) null else currentNode
                    }
                    if (activeNode != null && !packetPathWasDead && hasUnderlyingNetwork()) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val counters = readHevCounters()
                        // A returning network is a new path: install its
                        // baseline and skip scoring for this tick.
                        val networkReturned = halfDeadTracker.onNetworkReturned(counters)
                        if (!networkReturned) {
                            if (halfDeadTracker.inGrace(now)) {
                                if (counters != null) {
                                    halfDeadTracker.refreshCounters(counters)
                                }
                            } else if (halfDeadTracker.shouldEvaluate(now)) {
                                val patient =
                                    activeNode.id == manualChosenNodeId ||
                                        activeNode.id == bestEffortNodeId
                                halfDeadTracker.addProbe(
                                    liveDelay,
                                    patient,
                                    PingPolicy.timeoutMs
                                )
                                // Classic TUN has no flow term in this rollout.
                                if (hevActive) {
                                    if (counters != null) {
                                        val delta = halfDeadTracker.refreshCounters(counters)
                                        if (delta != null) {
                                            halfDeadTracker.addFlow(
                                                delta,
                                                activeNode.udpBased
                                            )
                                        }
                                    } else {
                                        // An unavailable native snapshot is
                                        // not evidence of stalled remote
                                        // traffic: drop only the baseline.
                                        halfDeadTracker.resetFlowBaseline()
                                    }
                                }
                                if (halfDeadTracker.triggered()) {
                                    handleHalfDead(activeNode, generation)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun teardownTunnel() {
        synchronized(stateLock) {
            cancelActiveJobsLocked()
        }
        runBlocking {
            coreMutex.withLock {
                runCatching { coreController?.stopLoop() }
                stopHevTunnelAndAwait()
                // No Aether process may survive teardown. Expected
                // exits are suppressed inside the manager, so this
                // cannot re-enter failAndStop.
                runCatching { aetherManager.stopBlocking() }
                runCatching { tunInterface?.close() }
                tunInterface = null
                // New tunnel session = new loopback port + credentials.
                hevSocks = null
                hevUpstreamIsWarp = false
                runCatching { java.io.File(filesDir, "hev-socks5-tunnel.yaml").delete() }
            }
        }
        synchronized(stateLock) {
            currentNode = null
            lastPingMs = -1L
            warpSessionActive = false
            warpGeneration = -1
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationBuilder = null
    }

    private fun stopTunnelCleanly(commandStartId: Int = -1) {
        teardownTunnel()
        // Usage accounting: the tunnel is down. Push any queued reports
        // only if the underlying network is actually reachable (never
        // through a dead tunnel), on the same direct path the sync flush
        // uses. One-shot; failures stay queued for the next flush.
        if (hasUnderlyingNetwork()) {
            serviceScope.launch {
                runCatching {
                    VrayVpnOrchestrator.getInstance(applicationContext).flushPendingUsageReports()
                }
            }
        }
        broadcastState(STATE_DISCONNECTED)
        stopSelfSafely(commandStartId)
    }

    override fun onDestroy() {
        isServiceAlive = false
        val wasNotDisconnected: Boolean
        synchronized(stateLock) {
            wasNotDisconnected = currentState != STATE_DISCONNECTED
            markSessionEndIfLeavingConnected(currentState, STATE_DISCONNECTED)
            currentState = STATE_DISCONNECTED
            connectGeneration++
            activeTargetCountry = null
            activePreferredNodeId = null
            cancelActiveJobsLocked()
        }
        commandHandler?.removeCallbacksAndMessages(null)
        // Capture BEFORE nulling: the cleanup thread joins this thread, and
        // a snapshot taken after `commandThread = null` would always be
        // null, silently skipping the join.
        val threadSnapshot = commandThread
        commandThread?.quitSafely()
        commandHandler = null
        commandThread = null
        serviceScope.cancel()
        // Native teardown on a background thread: stopLoop on the
        // main thread (onDestroy) both risks an ANR and races an
        // in-flight startLoop that the scope cancel has not reached.
        val controllerSnapshot = coreController
        val tunSnapshot = tunInterface
        tunInterface = null
        Thread({
            // Let the command thread finish first: quitSafely() lets the
            // message it is running (often teardownTunnel) complete, and two
            // concurrent stopLoop()/TProxyStopService()/close() calls are
            // not safe.
            runCatching { threadSnapshot?.join(3_000L) }
            // Under coreMutex: a startLoop that has not observed the scope
            // cancellation yet must not run concurrently with this teardown.
            runBlocking {
                coreMutex.withLock {
                    runCatching { controllerSnapshot?.stopLoop() }
                    stopHevTunnelAndAwait()
                    runCatching { tunSnapshot?.close() }
                }
            }
        }, "vray-destroy-cleanup").start()
        // The in-process store lives as long as the process and MainActivity
        // reads it on every (re)creation: without this the screen keeps
        // showing CONNECTED after the system destroyed the service.
        VpnStateStore.update(STATE_DISCONNECTED)
        if (wasNotDisconnected) {
            runCatching {
                getSharedPreferences("ui_prefs", MODE_PRIVATE).edit()
                    .putString("vpn_state", STATE_DISCONNECTED)
                    .putString("vpn_node", null)
                    .putLong("vpn_state_at_ms", System.currentTimeMillis())
                    .apply()
                VpnWidgetProvider.updateAll(this, STATE_DISCONNECTED)
                VpnTileService.requestUpdate(this)
                sendBroadcast(
                    Intent(BROADCAST_ACTION).apply {
                        setPackage(packageName)
                        putExtra(EXTRA_STATE, STATE_DISCONNECTED)
                    }
                )
            }
        }
        super.onDestroy()
    }

    /**
     * The system revoked our VPN — bump generation immediately and route
     * teardown serially through CommandHandler via [handleRevokeCommand].
     */
    override fun onRevoke() {
        synchronized(stateLock) {
            connectGeneration++
            activeTargetCountry = null
            activePreferredNodeId = null
            cancelActiveJobsLocked()
        }
        ensureCommandHandler().obtainMessage(ServiceCommand.REVOKE.ordinal).sendToTarget()
        super.onRevoke()
    }

    override fun startup(): Long = 0
    override fun shutdown(): Long = 0
    override fun onEmitStatus(code: Long, status: String?): Long = 0

    // ------------------------------------------------------------------
    // State broadcasts — the single source of truth for the UI.
    // ------------------------------------------------------------------
    /** Usage accounting: counts ONE successful connection. Called only on the
     *  verified-success path (never on a rebroadcast, never at
     *  onConfigActivated). Failures here must never affect the connection. */
    private fun recordVerifiedConnection(node: VpnNode, generation: Int) {
        synchronized(stateLock) {
            if (generation != connectGeneration) return
            // Chains count (and attribute) via their exit hop: a
            // "chain:<uuid>" id is non-UUID and the tracker drops it.
            runCatching {
                VrayVpnOrchestrator.getInstance(applicationContext).usageTracker
                    .recordVerifiedConnect(node.reportingConfigId, android.os.SystemClock.elapsedRealtime())
            }
        }
    }

    /** Usage accounting: a tunnel session ends whenever the published state
     *  leaves CONNECTED. Must be called under stateLock, right before the
     *  state field is overwritten. */
    private fun markSessionEndIfLeavingConnected(previous: String, next: String) {
        if (previous != STATE_CONNECTED || next == STATE_CONNECTED) return
        runCatching {
            VrayVpnOrchestrator.getInstance(applicationContext).usageTracker
                .markSessionEnded(android.os.SystemClock.elapsedRealtime())
        }
    }

    /** Usage accounting: push the new connect soon after it is verified
     *  instead of waiting for the next sync or disconnect. A plain coroutine
     *  delay on the service scope — no WorkManager, no new dependency. */
    private fun scheduleUsageFlushAfterConnect() {
        serviceScope.launch {
            delay(USAGE_FLUSH_AFTER_CONNECT_MS)
            if (!hasUnderlyingNetwork()) return@launch
            runCatching {
                VrayVpnOrchestrator.getInstance(applicationContext).flushPendingUsageReports()
            }
        }
    }

    private fun broadcastState(
        state: String,
        node: VpnNode? = null,
        pingMs: Long = -1L,
        message: String? = null,
        generation: Int? = null
    ) {
        // A superseded workflow must not publish: checking the generation
        // and setting currentState under stateLock makes the transition
        // atomic against a disconnect landing in between (the old
        // check-then-broadcast could leave CONNECTED persisted after the
        // tunnel was already torn down).
        synchronized(stateLock) {
            if (generation != null && generation != connectGeneration) return
            markSessionEndIfLeavingConnected(currentState, state)
            currentState = state
        }
        // Mirror into the in-process store so the UI can read the
        // current state without starting this service (QUERY_STATE).
        VpnStateStore.update(state, node?.name, pingMs, message)
        // The home-screen widget mirrors this state: persist it (so the
        // widget renders right even with the service dead) and push a
        // live refresh. Direct AppWidgetManager calls, not a broadcast —
        // manifest receivers cannot reliably receive implicit
        // broadcasts from the background.
        runCatching {
            getSharedPreferences("ui_prefs", MODE_PRIVATE).edit()
                .putString("vpn_state", state)
                .putString("vpn_node", node?.name)
                .putLong("vpn_state_at_ms", System.currentTimeMillis())
                .apply()
            VpnWidgetProvider.updateAll(this, state)
            VpnTileService.requestUpdate(this)
        }
        // Notification text follows the state too.
        when (state) {
            STATE_CONNECTING, STATE_VERIFYING ->
                updateNotification("Vray VPN", "در حال اتصال…")
            STATE_CONNECTED ->
                updateNotification(
                    node?.name ?: "Vray VPN",
                    if (routingDegraded) "متصل است — مسیریابی مستقیم ایران غیرفعال" else "متصل است"
                )
            STATE_ERROR ->
                updateNotification("Vray VPN", message ?: "خطا در اتصال")
        }
        val intent = Intent(BROADCAST_ACTION).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            node?.let { putExtra(EXTRA_NODE_NAME, it.name) }
            if (pingMs > 0) putExtra(EXTRA_PING_MS, pingMs)
            message?.let { putExtra(EXTRA_MESSAGE, it) }
        }
        sendBroadcast(intent)
    }

    private fun broadcastPingUpdate(
        pingMs: Long,
        generation: Int,
        message: String? = null
    ) {
        val nodeName = synchronized(stateLock) {
            if (generation != connectGeneration || currentState != STATE_CONNECTED) return
            lastPingMs = pingMs
            currentNode?.name
        }
        if (message != null) {
            updateNotification(nodeName ?: "Vray VPN", message)
        }
        VpnStateStore.updatePing(pingMs)
        val intent = Intent(BROADCAST_ACTION).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, STATE_PING)
            putExtra(EXTRA_PING_MS, pingMs)
            nodeName?.let { putExtra(EXTRA_NODE_NAME, it) }
            message?.let { putExtra(EXTRA_MESSAGE, it) }
        }
        sendBroadcast(intent)
    }

    private fun startForegroundNotification() {
        val channelId = "vray_vpn_tunnel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(channelId) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(channelId, "VPN Tunnel", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val existingBuilder = notificationBuilder
        val notification = if (existingBuilder != null && currentState == STATE_CONNECTED) {
            // Preserve the live connected server title/text when a duplicate
            // startForegroundService intent arrives while already connected.
            existingBuilder.build()
        } else {
            @Suppress("DEPRECATION")
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, channelId)
            } else {
                Notification.Builder(this)
            }
            // Like v2rayNG's notification: tapping opens the app, and a
            // disconnect action sits right in the notification shade.
            val openApp = PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val stopTunnel = PendingIntent.getService(
                this, 1,
                Intent(this, VrayVpnService::class.java).setAction(ACTION_DISCONNECT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            notificationBuilder = builder
                .setContentTitle("Vray VPN")
                .setContentText("در حال اتصال…")
                .setSmallIcon(R.drawable.ic_v_logo)
                .setOngoing(true)
                .setContentIntent(openApp)
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_widget_power),
                        "قطع اتصال",
                        stopTunnel
                    ).build()
                )
            notificationBuilder!!.build()
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    /** Reposts the foreground notification with a new title/text. */
    private fun updateNotification(title: String, text: String) {
        val builder = notificationBuilder ?: return
        runCatching {
            builder.setContentTitle(title).setContentText(text)
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, builder.build())
        }
    }


    companion object {
        const val ACTION_SMART_CONNECT = "com.vray.vpn.START_SMART"
        const val ACTION_DISCONNECT = "com.vray.vpn.STOP"
        const val ACTION_QUERY_STATE = "com.vray.vpn.QUERY_STATE"

        const val BROADCAST_ACTION = "com.vray.vpn.STATE"
        const val EXTRA_STATE = "state"
        const val EXTRA_NODE_NAME = "node_name"
        const val EXTRA_PING_MS = "ping_ms"
        const val EXTRA_MESSAGE = "message"

        const val STATE_CONNECTING = "CONNECTING"
        const val STATE_VERIFYING = "VERIFYING"
        const val STATE_CONNECTED = "CONNECTED"
        const val STATE_PING = "PING"
        const val STATE_ERROR = "ERROR"
        const val STATE_DISCONNECTED = "DISCONNECTED"

        /** Usage accounting: delay before the flush that follows a verified
         *  connect, so the new connect reaches the server without waiting for
         *  the next sync or disconnect. */
        const val USAGE_FLUSH_AFTER_CONNECT_MS = 60_000L

        /** Smart-best memory (owner's spec, 2026-11-06): the
         *  lowest-ping server of the last successful smart connection
         *  is reused directly — no fetch, no sweep — for this long. */
        private const val SMART_BEST_ID_KEY = "smart_best_node_id"
        private const val SMART_BEST_AT_KEY = "smart_best_at_ms"
        private const val SMART_BEST_TTL_MS = 2 * 60 * 60 * 1000L
        private const val PEER_EXHAUSTED_PREFIX = "peer_exhausted_"
        private const val EXHAUSTED_TTL_MS = 30L * 24 * 60 * 60 * 1000L
        private const val PEER_SUSPECT_PREFIX = "peer_suspect_"
        private const val PEER_SUSPECT_TTL_MS = 30L * 60 * 1000L

        private const val TEST_URL = "https://www.google.com/gen_204"
        private const val VERIFY_ATTEMPTS = 10
        private const val VERIFY_INTERVAL_MS = 2_000L
        private const val PATIENT_VERIFY_BUDGET_MS = 90_000L
        /** WARP verification total budget (all endpoint/transport
         *  attempts): SOCKS-greeting readiness + warp=on trace. */
        private const val WARP_VERIFY_BUDGET_MS = 150_000L
        private const val WARP_TRACE_TIMEOUT_MS = 8_000L
        private const val NOTIFICATION_ID = 1001

        /** TUN + tun2socks MTU. Both sides must agree: a mismatch makes
         *  hev-socks5-tunnel drop or re-fragment full-size segments. */
        private const val VPN_MTU = 1500

        /** Route IPv6 into the tunnel so it cannot bypass it (see
         *  ensureTunAndHev). Flip to false to restore the IPv4-only tunnel
         *  if a device/ROM misbehaves with the extra address. */
        private const val ENABLE_IPV6_TUNNEL = true

        /** Client-side (VpnService.Builder) and hev-side addresses of the
         *  tunnel's private IPv6 /126 — same client/router split v2rayNG
         *  uses for its hev setup. ULA space, never routed outside. */
        private const val VPN_IPV6_CLIENT = "fd26:26:26::1"
        private const val VPN_IPV6_HEV = "fd26:26:26::2"

        /** CONNECTING/VERIFYING older than this with no live tunnel counts as dead. */
        private const val TRANSIENT_STATE_TTL_MS = 60_000L

        /**
         * Ground-truth check for the persisted state, used by the
         * shade tile, the home-screen widget and MainActivity before
         * they render or act: because the service runs in the same
         * process, any persisted ON state while [isServiceAlive] is
         * false is immediately dead; when the service IS alive we also
         * cross-check the live system VPN network.
         */
        fun reconcilePersistedState(context: Context): String {
            val prefs = context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
            val state = prefs.getString("vpn_state", STATE_DISCONNECTED) ?: STATE_DISCONNECTED
            val dead = when (state) {
                STATE_CONNECTED -> !isServiceAlive || !hasLiveOwnVpn(context)
                STATE_CONNECTING, STATE_VERIFYING -> {
                    val at = prefs.getLong("vpn_state_at_ms", 0L)
                    val age = System.currentTimeMillis() - at
                    !isServiceAlive || (age !in 0..TRANSIENT_STATE_TTL_MS && !hasLiveOwnVpn(context))
                }
                else -> false
            }
            if (!dead) return state
            clearPersistedState(context)
            return STATE_DISCONNECTED
        }

        fun clearPersistedState(context: Context) {
            runCatching {
                context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE).edit()
                    .putString("vpn_state", STATE_DISCONNECTED)
                    .putString("vpn_node", null)
                    .putLong("vpn_state_at_ms", System.currentTimeMillis())
                    .apply()
            }
        }

        /** True between the service's onCreate and onDestroy. */
        @Volatile
        @JvmStatic
        var isServiceAlive: Boolean = false
            private set

        /** True while a VPN network owned by THIS app exists at system level. */
        private fun hasLiveOwnVpn(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager ?: return false
            return runCatching {
                cm.allNetworks.any { network ->
                    val caps = cm.getNetworkCapabilities(network) ?: return@any false
                    if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                        return@any false
                    }
                    // getOwnerUid() only exists on API 30 (R)+; reading
                    // it under a Q (29) guard threw NoSuchMethodError
                    // on Android 10, which runCatching then turned into
                    // a false "no live VPN" and flipped the widget/tile
                    // to DISCONNECTED during a real connection.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        caps.ownerUid == android.os.Process.myUid()
                    } else {
                        // No owner uid before API 30: "any VPN" would count
                        // another VPN app's tunnel as ours. Fall back to
                        // "our service is running in this process".
                        isServiceAlive
                    }
                }
            }.getOrDefault(false)
        }
    }
}
