package com.vray.vpn.network

import com.vray.vpn.ServerLibrary
import com.vray.vpn.NativePolicy
import android.content.Context
import com.vray.vpn.CoreRuntime
import com.vray.vpn.core.XrayConfigConverter
import com.vray.vpn.security.NativeKeyVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.vray.vpn.service.WarpEndpointPolicy
import com.vray.vpn.service.WarpLastGood
import com.vray.vpn.service.WarpPayloadParser
import com.vray.vpn.service.WarpSettings
import com.vray.vpn.service.WarpScanRangeState
import com.vray.vpn.usage.ConfigUsageTracker
import com.vray.vpn.usage.SendDisposition
import com.vray.vpn.usage.SharedPrefsUsageStore
import com.vray.vpn.usage.dispositionForHttpStatus
import libv2ray.Libv2ray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.dnsoverhttps.DnsOverHttps
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class VpnNode(
    val id: String,
    val name: String,
    val countryCode: String,
    val protocol: String,
    val xrayJsonConfig: String,
    val measuredDelayMs: Long = -1L,
    /** Panel flag (2026-11-09): may SMART mode use this config?
     *  Excluded configs stay visible/selectable in region & manual
     *  lists; only the smart auto-selection pools filter them out.
     *  Defaults to true so an older backend payload keeps working. */
    val smartOk: Boolean = true,
    /** Peer group (همتا) this config belongs to, if any — configs in
     *  the same group are interchangeable equivalents bought from the
     *  same source; when one is exhausted the service fails over to
     *  the next peer in [peerOrder] order. Null for ungrouped configs
     *  and for older backend payloads without the peer fields. */
    val peerGroupId: String? = null,
    val peerGroupName: String? = null,
    val peerOrder: Int? = null,
    /** Panel-assigned modes (gaming/streaming/ai/trade). */
    val modes: List<String> = emptyList(),
    /** Routing-free variant of the config, used only for delay tests. */
    val probeJsonConfig: String = xrayJsonConfig,
    /** SOCKS-inbound variant for the hev-socks5-tunnel fast path.
     *  Blank when its construction failed — the service then uses the
     *  classic Xray TUN path for this node. */
    val hevJsonConfig: String = "",
    /** Hysteria2 uses UDP/QUIC; its half-dead stall and restart
     *  thresholds differ because a fresh QUIC/NAT session can help. */
    val udpBased: Boolean = false,
    /** Ordered hop config ids for a proxy chain (entry first, exit
     *  last); empty for a single config. */
    val chainHopIds: List<String> = emptyList(),
    /** True only for a synthetic chain node built from [chainHopIds]. */
    val isChain: Boolean = false,
    /** Manual per-hop flag overrides, parallel to [chainHopIds]
     *  (entry first, exit last); an empty or missing entry means derive
     *  that hop's flag from its country. Empty for single configs. */
    val chainHopFlags: List<String> = emptyList(),
    /** True only when this single config can be used as a manual/quick hop. */
    val chainHopEligible: Boolean = false
) {
    /** Config id usage is attributed to: the exit hop for a chain,
     *  the node itself for a single config. Internal node identity
     *  (selection, patient-node checks) always stays [id]. */
    val reportingConfigId: String
        get() = if (isChain && chainHopIds.isNotEmpty()) chainHopIds.last() else id
}

/** Where a sync result actually came from — the UI shows this so a stale
 *  cache is never presented to the user as a fresh server list. */
enum class SyncSource { FRESH, CACHE, BOOTSTRAP }

internal data class SyncResult(
    val nodes: List<VpnNode>,
    val source: SyncSource,
    val error: String? = null,
    val catalog: NodeCatalog? = null
)

/** Config-list state retained across MainActivity recreation. */
data class LoadedConfigSession(
    val nodes: List<VpnNode>,
    val measuredNodes: List<VpnNode>?,
    val isp: String?,
    val coreFlagsKey: String = "",
    val source: SyncSource,
    /** Wall-clock time the session was stored; drives the freshness TTL. */
    val createdAtMs: Long = System.currentTimeMillis()
)

class VrayVpnOrchestrator private constructor(private val context: Context) {

    private val prefs = context.getSharedPreferences("xray_encrypted_cache", Context.MODE_PRIVATE)

    // Aggregated per-config traffic accounting (v1.9.52): deltas only,
    // never per-user data, never cumulative counters. Pending reports
    // are persisted in their own prefs file (NOT the encrypted config
    // cache) so a kill between flushes cannot lose acknowledged-state
    // tracking. See ConfigUsageTracker for the privacy contract.
    val usageTracker = ConfigUsageTracker(
        SharedPrefsUsageStore(
            context.getSharedPreferences("usage_pending", Context.MODE_PRIVATE)
        )
    )

    // Serializes flushes so the post-sync flush and a disconnect flush
    // can never race each other and double-POST the same report body.
    private val usageFlushMutex = Mutex()

    // Process-scoped session: survives Activity recreation but resets
    // naturally when the application process is restarted.
    @Volatile
    private var loadedSession: LoadedConfigSession? = null

    fun loadedConfigSession(): LoadedConfigSession? = loadedSession

    /**
     * True when the process-held session is still inside the session TTL.
     * A recreated Activity restores instantly only within this window; past
     * it (or with no session) the normal entry sync runs. The TTL exists
     * because the session otherwise lived as long as the process, so every
     * entry for hours showed the old list with no refresh.
     */
    fun isLoadedSessionFresh(session: LoadedConfigSession): Boolean =
        System.currentTimeMillis() - session.createdAtMs in 0..SESSION_TTL_MS

    fun storeLoadedConfigSession(
        nodes: List<VpnNode>,
        measuredNodes: List<VpnNode>?,
        isp: String?,
        source: SyncSource,
        coreFlagsKey: String = ""
    ) {
        loadedSession = LoadedConfigSession(
            nodes = nodes,
            measuredNodes = measuredNodes,
            isp = isp,
            coreFlagsKey = coreFlagsKey,
            source = source,
            createdAtMs = System.currentTimeMillis()
        )
    }

    fun clearLoadedConfigSession() {
        loadedSession = null
    }

    @Volatile
    internal var manualGroups: List<com.vray.vpn.ManualGroup> = emptyList()
        private set

    init {
        runCatching {
            prefs.getString(com.vray.vpn.ManualGroup.PREF, null)?.let {
                manualGroups = com.vray.vpn.ManualGroup.parse(org.json.JSONArray(it))
            }
        }
        // Load the persisted threshold before any measurement can run.
        PingPolicy.loadFromPrefs(context)
        runCatching {
            prefs.getString("panel_modes_json", null)?.let {
                com.vray.vpn.ServerCategories.panelModes =
                    parsePanelModes(org.json.JSONArray(it))
            }
        }
    }

    /** Plain client on system DNS — fallback when DoH (1.1.1.1) is blocked
     *  or unreachable on the user's network, which silently starved the
     *  app of new configs before (it fell back to the stale cache). */
    private val plainClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            // Defense in depth: a DPI box that trickles single bytes
            // can keep resetting the per-read timeout. callTimeout is
            // the total ceiling for the whole call and cannot be reset.
            .callTimeout(ATTEMPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            // The sync race enqueues up to 4 calls at the same host
            // (2 clients x ISP-filtered + plain URL); OkHttp's default of
            // 5 per host leaves too little headroom once DoH lookups share
            // this dispatcher.
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
            .build()
    }

    private val dohClient: OkHttpClient by lazy {
        // Derived from plainClient so both clients share ONE
        // ConnectionPool/Dispatcher instead of building separate ones.
        // The bootstrap client (which makes the actual call to
        // 1.1.1.1) previously had NO callTimeout at all: a DPI box
        // trickling single bytes could keep resetting its read
        // timeout and stall the lookup — that stall, repeated per
        // URL, is what starved the sync and dropped the app to its
        // disk cache even though the plain route worked (owner's
        // phone browser loaded the same URL instantly, 2026-11-06).
        val bootstrap = plainClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
        val doh = DnsOverHttps.Builder()
            .client(bootstrap)
            .url("https://1.1.1.1/dns-query".toHttpUrl())
            .bootstrapDnsHosts(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1"))
            .build()
        plainClient.newBuilder()
            .dns(doh)
            .build()
    }

    // Bounded, isolated dispatcher for the native delay probes: at
    // most PROBE_CONCURRENCY concurrent measurements, so a 50-node
    // sweep no longer launches 50 simultaneous native core probes on
    // the shared Dispatchers.IO pool.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val probeDispatcher = Dispatchers.IO.limitedParallelism(PROBE_CONCURRENCY)

    // Probes run in a scope that is NOT a child of the caller. A probe that
    // is already inside the blocking JNI call cannot be cancelled, and as a
    // child it keeps the caller's coroutineScope suspended until it returns
    // — past the sweep's deadline. Detached, the sweep returns on time; the
    // orphan writes into its AtomicLong slot, which nobody reads any more.
    private val normalProbes =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + probeDispatcher)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val compactProbes = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + probeDispatcher.limitedParallelism(NativePolicy.MAX_LIGHT_PROBES)
    )
    /** Bound both native concurrency and the number of queued coroutines. Even a
     * large catalog holds just one cursor, one result array and 2 or 12 workers.
     * Each worker yields between blocking calls so an interactive request can
     * make progress alongside an older UI ping test. */
    private fun startProbes(
        nodes: List<VpnNode>,
        compact: Boolean,
        closed: java.util.concurrent.atomic.AtomicBoolean,
        record: (index: Int, delay: Long) -> Unit
    ): List<Job> {
        val scope = if (compact) compactProbes else normalProbes
        val width = if (compact) NativePolicy.MAX_LIGHT_PROBES else PROBE_CONCURRENCY
        val cursor = java.util.concurrent.atomic.AtomicInteger()
        return List(minOf(width, nodes.size)) {
            scope.launch {
                while (isActive && !closed.get()) {
                    val index = cursor.getAndIncrement()
                    if (index >= nodes.size) break
                    val value = runCatching {
                        Libv2ray.measureOutboundDelay(nodes[index].probeJsonConfig, "https://www.google.com/gen_204")
                    }.getOrDefault(-1L)
                    if (closed.get() || !isActive) break
                    record(index, value)
                    kotlinx.coroutines.yield()
                }
            }
        }
    }

    private fun emptyResults(count: Int) = java.util.concurrent.atomic.AtomicLongArray(count).apply {
        repeat(count) { set(it, Long.MIN_VALUE) }
    }


    // Sync attempts run in a detached scope for the same reason: OkHttp's
    // plain system DNS (InetAddress.getAllByName) is non-interruptible by
    // call.cancel(). Inside a structured coroutineScope, a single hung
    // system-DNS loser blocked the whole sync for 15–30 s even after a
    // DoH attempt had already won in 300 ms.
    private val syncScope =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    // Three routes to the same encrypted payload, tried in order.
    // Primary is a Cloudflare Worker (workers.dev) that reverse-proxies
    // the backend: the direct domain is intermittently filtered at
    // connection level on Iranian networks (2026-11-16: during episodes
    // every live request to arrow.qd.je fails from the owner's phone,
    // browser included, while the panel only appeared to work from
    // the browser cache). Second is a static copy of the same encrypted
    // payload that the backend publishes to GitHub on every admin
    // change (raw.githubusercontent.com — a different network from both
    // the Worker and the origin, so an episode that blocks those two
    // can still sync). The direct domain stays as the last live route;
    // below them, the on-disk cache + bootstrap nodes are the
    // degraded paths.
    private val endpoints = listOf(
        "https://arrow-api.aliamoouu.workers.dev/api/v1/configs",
        "https://raw.githubusercontent.com/mmdsharty-debug/vray-vpn/main/configs.enc",
        "https://arrow.qd.je/api/v1/configs"
    )

    private val hardcodedBootstrapUris = listOf(
        "vless://bootstrap-node-01@185.199.108.153:443?security=reality&sni=github.com&fp=chrome#Bootstrap-Emergency-1"
    )

    suspend fun syncConfigsWithFallback(): List<VpnNode> = syncConfigsWithReport().nodes

    /** Result of one racing (url × client) attempt. A null [parsed] means
     *  the attempt failed; [error] then carries the reason. */
    private data class SyncAttemptOutcome(
        val preferred: Boolean,
        val url: String,
        val parsed: ParsedPayload? = null,
        val error: String? = null
    )

    /**
     * Sync with an honest report of where the list came from.
     * Every endpoint is tried over DoH AND over plain system DNS — a
     * single blocked resolver must not silently freeze the server list.
     */
    internal suspend fun syncConfigsWithReport(): SyncResult = withContext(Dispatchers.IO) {
        var lastError: String? = null
        // Operator filter chosen in Advanced settings: the backend
        // returns only configs whose isp_tags contain that operator.
        // An ISP-filtered EMPTY result must never starve the app (an
        // operator may have no tagged configs yet), so the unfiltered
        // URL is queued right behind the filtered one, and an empty
        // response falls through instead of being accepted or cached.
        val isp = context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
            .getString("isp", null)?.takeIf { it.isNotBlank() }
        val encodedIsp = isp?.let { android.net.Uri.encode(it) }
        val primary = endpoints.first()
        val directApi = endpoints.getOrNull(2)
        // Each entry is (url, preferred). Both API endpoints (Cloudflare Worker
        // and direct origin) honor ?isp=; the static GitHub copy is unfiltered.
        val targets: List<Pair<String, Boolean>> = buildList {
            if (encodedIsp != null) {
                add("$primary?isp=$encodedIsp" to true)
                if (directApi != null) add("$directApi?isp=$encodedIsp" to true)
            }
            add(primary to false)
            endpoints.drop(1).forEach { add(it to false) }
        }
        // elapsedRealtime is monotonic: unlike System.currentTimeMillis
        // it is never reset by NTP sync, timezone change or the user
        // adjusting the clock — all three of which can happen during a
        // sync (NTP in particular fires right after the first VPN
        // connection) and would otherwise break the race deadlines.
        val raceStartedAt = android.os.SystemClock.elapsedRealtime()
        val totalAttempts = targets.size * 2
        val totalPreferred = targets.count { it.second } * 2

        val batch = CatalogBatch(snapshot?.catalog)
        val results = Channel<SyncAttemptOutcome>(Channel.UNLIMITED)
        val attemptJobs = mutableListOf<Job>()
        val winner: SyncAttemptOutcome? = try {
            targets.forEach { (url, preferred) ->
                // Plain (system DNS) and DoH are TWO separate attempts
                // that race side by side on detached syncScope so a hung
                // system-DNS lookup cannot hold syncConfigsWithReport open
                // once a winner has already succeeded.
                for (client in listOf(plainClient, dohClient)) {
                    attemptJobs += syncScope.launch {
                        val outcome = try {
                            SyncAttemptOutcome(preferred, url, fetchAttempt(url, client, batch))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            // Errors too: a missing or ABI-mismatched
                            // libsecret_vault.so makes NativeKeyVault's
                            // initializer throw UnsatisfiedLinkError /
                            // ExceptionInInitializerError, which would
                            // otherwise cancel the whole race and skip the
                            // disk-cache and bootstrap fallbacks below.
                            SyncAttemptOutcome(
                                preferred = preferred,
                                url = url,
                                error = if (e is java.util.concurrent.TimeoutException) {
                                    e.message ?: "Timeout from $url"
                                } else {
                                    "${e.javaClass.simpleName}: ${e.message}".take(140)
                                }
                            )
                        }
                        results.trySend(outcome)
                    }
                }
            }

            var preferredFinished = 0
            var received = 0
            var pendingSuccess: SyncAttemptOutcome? = null
            var raceWinner: SyncAttemptOutcome? = null
            while (raceWinner == null && received < totalAttempts) {
                // While a non-preferred success is held back, wake up
                // when the head-start window ends (or a result arrives).
                val waitingOnHeadStart =
                    pendingSuccess != null && preferredFinished < totalPreferred
                val outcome: SyncAttemptOutcome? = if (waitingOnHeadStart) {
                    val remaining = raceStartedAt + ISP_HEAD_START_MS - android.os.SystemClock.elapsedRealtime()
                    if (remaining <= 0L) null else withTimeoutOrNull(remaining) { results.receive() }
                } else {
                    results.receive()
                }
                if (outcome == null) {
                    // Head start elapsed without a preferred success.
                    raceWinner = pendingSuccess
                    break
                }
                received++
                if (outcome.parsed == null) {
                    lastError = outcome.error
                    if (outcome.preferred) preferredFinished++
                } else if (outcome.preferred) {
                    raceWinner = outcome
                } else {
                    if (pendingSuccess == null) pendingSuccess = outcome
                    val headStartElapsed =
                        android.os.SystemClock.elapsedRealtime() - raceStartedAt >= ISP_HEAD_START_MS
                    if (preferredFinished >= totalPreferred || headStartElapsed) {
                        raceWinner = pendingSuccess
                    }
                }
                // All preferred attempts failed: the held success is the
                // best we have and may be accepted now.
                if (raceWinner == null && pendingSuccess != null &&
                    preferredFinished >= totalPreferred
                ) {
                    raceWinner = pendingSuccess
                }
            }
            raceWinner
        } finally {
            attemptJobs.forEach { it.cancel() }
            results.close()
        }

        if (winner != null) {
            val parsed = checkNotNull(winner.parsed)
            val plainJson = parsed.catalog.inputs.payload
            val job = currentCoroutineContext()
            val published = synchronized(snapshotLock) {
                job.ensureActive()
                val next = resolveLocalChains(parsed.catalog)
                // Only a usable (non-empty) payload may replace the cached
                // one — an empty response must not wipe the last good list.
                // Persist the ISP the sync was performed for so switching
                // operator invalidates the freshness window immediately.
                prefs.edit()
                    .putString("last_valid_payload", plainJson)
                    .putLong("last_sync_at_ms", System.currentTimeMillis())
                    .putString("last_sync_isp", isp ?: "")
                    .apply()
                // Ads / ping-timeout settings of the WINNING payload, applied
                // once (the racing attempts parse without side effects).
                runCatching { applyPayloadSettings(parsed.root) }
                // The payload also carries the panel's update / announcement
                // settings (see AppUpdate.kt). They ride along with every
                // successful sync; a failed parse must never fail the sync.
                runCatching {
                    val info = parseAppUpdateInfo(parsed.root)
                    prefs.edit()
                        .putString("upd_min_version", info.minRequiredVersion)
                        .putBoolean("upd_force", info.forceUpdate)
                        .putString("upd_store_url", info.storeUrl)
                        .putString("upd_popup_title", info.popupTitle)
                        .putString("upd_popup_message", info.popupMessage)
                        .putString("upd_latest_version", info.latestVersion)
                        .putBoolean("upd_popup_only_older", info.popupOnlyForOlderVersions)
                        .apply()
                }
                snapshot = next
                next
            }
            // Best-effort flush of queued per-config usage reports right
            // after a successful sync: the network is provably up, and
            // the report route (POST /api/v1/usage) mirrors this exact
            // host. Detached from the sync: it used to run inline, so a
            // slow usage endpoint (up to the 8 s call timeout) delayed
            // the server list the user was waiting for, and its
            // catch-Throwable also swallowed coroutine cancellation.
            syncScope.launch {
                runCatching { flushPendingUsageReports() }
            }
            return@withContext SyncResult(published.nodes, SyncSource.FRESH, catalog = published.catalog)
        }

        // مسیر ۳: خواندن از کش داخلی در صورت قطعی کامل اینترنت/فیلتر شدن تمام مسیرها
        cachedSnapshotOrNull()?.let { cached ->
            return@withContext SyncResult(cached.nodes, SyncSource.CACHE, lastError, cached.catalog)
        }

        // مسیر ۴: کانفیگ‌های اضطراری Hardcoded داخل کدهای اپ
        // Bootstrap nodes are the emergency path: all three variants
        // (full / probe / hev) come from ONE conversion with the TLS
        // fragment on, so the delay probe measures exactly the path the
        // tunnel will use (it previously took the fragment flag from the
        // user's Advanced toggle while the tunnel forced it on). A URI
        // that fails to convert is skipped instead of throwing out of
        // the sync and taking the cache/bootstrap fallback down with it.
        val bootstrap = hardcodedBootstrapUris.mapIndexedNotNull { idx, uri ->
            runCatching {
                val bundle = XrayConfigConverter.toConfigBundle(
                    uri, "uri", bypassIranSites = true, injectTlsFragment = true
                )
                VpnNode(
                    id = "bootstrap-$idx",
                    name = "Emergency Bootstrap #${idx + 1}",
                    countryCode = "DE",
                    protocol = "VLESS + Reality",
                    xrayJsonConfig = bundle.fullJson,
                    probeJsonConfig = bundle.probeJson,
                    hevJsonConfig = bundle.hevJson
                )
            }.getOrNull()
        }
        SyncResult(bootstrap, SyncSource.BOOTSTRAP, lastError)
    }

    /**
     * One sync attempt: fetch [url] over [client], decrypt the envelope
     * and parse the payload. Returns the decrypted payload together with
     * its non-empty node list; anything else throws (and is recorded as
     * a failed attempt by the caller). The call is cancelled when this
     * coroutine is cancelled, which is how the race stops the losers.
     */
    private suspend fun fetchAttempt(
        url: String,
        client: OkHttpClient,
        batch: CatalogBatch
    ): ParsedPayload {
        val req = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .build()
        val body = withTimeoutOrNull(ATTEMPT_TIMEOUT_MS) {
            awaitBody(client.newCall(req), url)
        } ?: throw java.util.concurrent.TimeoutException("Timeout from $url")
        val env = JSONObject(body)
        val plainJson = NativeKeyVault.decryptApiEnvelope(
            context,
            env.getString("iv"),
            env.getString("payload")
        )
        // No side effects here: every racing attempt parses its payload,
        // and a losing (possibly older, e.g. the static GitHub copy)
        // payload must not overwrite the ads / ping-timeout settings of
        // the winner. The winner's settings are applied once in
        // syncConfigsWithReport.
        currentCoroutineContext().ensureActive()
        val parsed = batch.parse(catalogInputs(plainJson))
        if (parsed.catalog.panelNodes.isEmpty()) {
            throw IllegalStateException("Empty config list from $url")
        }
        return parsed
    }

    /**
     * Runs [call] and returns its body text. Unlike a blocking
     * `execute()` guarded by `invokeOnCompletion` (which only fires once
     * the coroutine has already finished, so it never interrupted a hung
     * call), this cancels the OkHttp call the moment the coroutine is
     * cancelled — by the race winner or by the attempt timeout — so
     * losing attempts stop using the network immediately.
     */
    private suspend fun awaitBody(call: Call, url: String): String =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                throw IllegalStateException("HTTP ${resp.code} from $url")
                            }
                            resp.body?.string()
                                ?: throw IllegalStateException("Empty body from $url")
                        }
                    }
                    if (!cont.isActive) return
                    outcome.fold(
                        onSuccess = { cont.resume(it) },
                        onFailure = { cont.resumeWithException(it) }
                    )
                }
            })
        }

    private val snapshotLock = Any()
    @Volatile private var snapshot: NodeSnapshot? = null
    private val nodePrefs = context.getSharedPreferences(LocalChainStore.PREFS_NAME, Context.MODE_PRIVATE)

    private fun catalogInputs(raw: String) = CatalogInputs(
        raw,
        nodePrefs.getBoolean("bypass_iran", true),
        nodePrefs.getBoolean("auto_fragment", false)
    )

    private fun diskInputs(): CatalogInputs? =
        prefs.getString("last_valid_payload", null)?.let(::catalogInputs)

    private fun resolveLocalChains(catalog: NodeCatalog): NodeSnapshot {
        val previous = snapshot?.takeIf { it.catalog === catalog } ?: NodeSnapshot(catalog)
        return previous.withLocalChains(nodePrefs.getString(LocalChainStore.KEY_MANUAL_CHAINS, null).orEmpty())
    }

    /** Do the expensive cold conversion outside the publication lock. A sync
     *  that finishes meanwhile takes precedence over this disk read. */
    private fun cachedSnapshotOrNull(): NodeSnapshot? {
        while (true) {
            val inputs = diskInputs() ?: return null
            val cached = snapshot?.catalog?.takeIf { it.inputs == inputs }
            val parsed = if (cached == null) {
                runCatching { CatalogBatch(null).parse(inputs) }.getOrNull()
            } else null
            synchronized(snapshotLock) {
                if (diskInputs() == inputs) {
                    val current = snapshot?.catalog?.takeIf { it.inputs == inputs }
                    val catalog = current ?: cached ?: parsed?.catalog ?: return null
                    if (catalog.panelNodes.isEmpty()) return null
                    if (current == null && parsed != null) {
                        runCatching { applyPayloadSettings(parsed.root) }
                    }
                    return resolveLocalChains(catalog).also { snapshot = it }
                }
            }
        }
    }

    fun cachedNodesOrNull(): List<VpnNode>? = cachedSnapshotOrNull()?.nodes

    /**
     * The panel's update / announcement settings as of the last
     * successful sync (persisted alongside the payload cache by
     * [syncConfigsWithReport]). All-null when no sync ever succeeded —
     * the UI then simply shows nothing.
     */
    fun cachedAppUpdateInfo(): AppUpdateInfo = AppUpdateInfo(
        minRequiredVersion = prefs.getString("upd_min_version", null),
        forceUpdate = prefs.getBoolean("upd_force", false),
        storeUrl = prefs.getString("upd_store_url", null),
        popupTitle = prefs.getString("upd_popup_title", null),
        popupMessage = prefs.getString("upd_popup_message", null),
        // New 1.9.50 fields: missing key (old prefs) → legacy behaviour,
        // i.e. latest = min (via effectiveLatestVersion) and the popup
        // stays version-blind. Do NOT default to true here.
        latestVersion = prefs.getString("upd_latest_version", null),
        popupOnlyForOlderVersions = prefs.getBoolean("upd_popup_only_older", false)
    )

    /**
     * Freshness window: how long a successful sync stays "fresh". The
     * main screen syncs on open; a connect seconds later re-syncing the
     * identical list was pure delay, so the connect path may reuse the
     * cache inside this window and refresh in the background instead —
     * the same pattern manual mode got in 1.8.1. Outside the window
     * (or with no sync ever recorded) the connect path syncs first,
     * exactly as before.
     */
    private fun freshSnapshotOrNull(): NodeSnapshot? {
        val age = System.currentTimeMillis() - prefs.getLong("last_sync_at_ms", 0L)
        if (age !in 0..FRESH_WINDOW_MS) return null
        val currentIsp = context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
            .getString("isp", null)?.takeIf { it.isNotBlank() } ?: ""
        val cachedIsp = prefs.getString("last_sync_isp", null)
        if (cachedIsp != null && cachedIsp != currentIsp) return null
        return cachedSnapshotOrNull()
    }

    fun freshCachedNodesOrNull(): List<VpnNode>? = freshSnapshotOrNull()?.nodes

    internal suspend fun quickHopCatalog(): NodeCatalog? =
        freshSnapshotOrNull()?.catalog ?: syncConfigsWithReport().catalog

    /**
     * Best-effort push of the queued per-config usage reports. Called
     * inline right after a SUCCESSFUL sync (the network is provably up
     * then) and — when the underlying network is online — right after
     * teardown on disconnect. Uses the existing plainClient so no new
     * TLS session is opened and the request always goes directly to the
     * API host (never through the VPN tunnel; the app excludes itself
     * from the tunnel).
     *
     * Contract: delta-only bodies ({ report_id, config_id, up_bytes,
     * down_bytes, connects, install_id? }; connects = 0 for byte reports;
     * install_id omitted on pre-upgrade queued reports), open
     * connect counters are sealed into reports first (see
     * ConfigUsageTracker.sealConnects), one POST per pending report,
     * never a retry loop
     * inside one flush. 2xx ⇒ report ACKed and removed from pending;
     * permanent 4xx ⇒ report dropped; anything else ⇒
     * kept for the NEXT flush. Never throws; safe to call anywhere.
     */
    suspend fun flushPendingUsageReports() {
        usageFlushMutex.withLock {
            withContext(Dispatchers.IO) {
                // Seal open connect counters into stable-id reports first
                // (one atomic batch), so they ride the same POST loop.
                runCatching { usageTracker.sealConnects() }
                val pending = usageTracker.reportsForFlush()
                if (pending.isEmpty()) return@withContext
                val url = endpoints.first().substringBeforeLast("/") + "/usage"
                val settled = HashSet<String>()
                for (report in pending) {
                    val disposition = try {
                        val req = Request.Builder()
                            .url(url)
                            .header("Accept", "application/json")
                            .post(report.toJsonString().toRequestBody("application/json".toMediaType()))
                            .build()
                        plainClient.newCall(req).execute().use { resp ->
                            dispositionForHttpStatus(resp.code)
                        }
                    } catch (_: Throwable) {
                        SendDisposition.RETRY
                    }
                    when (disposition) {
                        SendDisposition.ACK, SendDisposition.DROP -> settled += report.reportId
                        SendDisposition.RETRY -> break // leave the rest for the next flush
                    }
                }
                if (settled.isNotEmpty()) usageTracker.removeReported(settled)
            }
        }
    }

    /**
     * Parallel real-delay measurement (HTTP 204 through the core) with
     * a hard deadline. The old implementation awaited EVERY node, so a
     * single dead server held the whole test hostage for the core's
     * full internal timeout. Now measurement returns as soon as ANY of
     * these happens: every node answered, the deadline passes, or (when
     * [earlyAcceptMs] is set) a node answers at or under that delay —
     * waiting longer could only find a marginally better server while
     * the user stares at a spinner. Nodes still unmeasured at the
     * deadline keep -1 and count as no-answer. (Cancelling a coroutine
     * stuck in the native call cannot kill the native call itself; it
     * finishes orphaned in the background and writes into a discarded
     * slot — harmless.)
     */
    private suspend fun measureDelays(
        nodes: List<VpnNode>,
        deadlineMs: Long,
        earlyAcceptMs: Long? = null,
        compact: Boolean = NativePolicy.light(context),
        // Optional per-node callback, fired EXACTLY ONCE per node (see the polling loop).
        // It runs on the caller's coroutine context, NOT necessarily Main: the UI must hop itself.
        onNodeMeasured: ((node: VpnNode, delayMs: Long) -> Unit)? = null
    ): List<VpnNode> {
        if (nodes.isEmpty()) return emptyList()
        // The native core must be initialized before any measurement —
        // without initCoreEnv every measurement throws and is swallowed
        // into -1 (the original "no ping test" bug). ensureInitialized does
        // multi-megabyte file I/O and blocks on its monitor, so it must not
        // run on the caller's dispatcher (Main, from MainActivity); a false
        // return would turn every probe below into a silent -1.
        val coreReady = withContext(Dispatchers.IO) { CoreRuntime.ensureInitialized(context) }
        if (!coreReady) throw IllegalStateException("Xray core environment unavailable")
        val results = emptyResults(nodes.size)
        val sweepClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val jobs = startProbes(nodes, compact, sweepClosed) { index, value ->
            results.set(index, value)
            // Close admission immediately. Waiting for the polling loop here
            // could launch a second wave even after a successful response.
            if (earlyAcceptMs != null && value in 1..earlyAcceptMs) sweepClosed.set(true)
        }
        // One-shot guard for onNodeMeasured. Only the coroutine body (poll loop + tail) touches it.
        val notified = BooleanArray(nodes.size)
        val deadline = android.os.SystemClock.elapsedRealtime() + deadlineMs
        // Inline scan: no per-iteration list allocation. The three
        // observations (early accept, all-done, per-node notify) share
        // one pass over the atomics. The notify still runs BEFORE the
        // break checks so the answer that triggers an early exit is
        // delivered with its real value. Wrapped in try/finally so
        // cancelling the caller also closes the sweep and prevents
        // queued probes from entering JNI.
        try {
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                var allDone = true
                var earlyHit = false
                val n = results.length()
                var i = 0
                while (i < n) {
                    val d = results.get(i)
                    if (d == Long.MIN_VALUE) {
                        allDone = false
                    } else {
                        if (!notified[i] && onNodeMeasured != null) {
                            notified[i] = true
                            // A throwing UI callback must never change the sweep's timing or result.
                            runCatching { onNodeMeasured(nodes[i], d) }
                        }
                        if (earlyAcceptMs != null && d in 1..earlyAcceptMs) {
                            earlyHit = true
                        }
                    }
                    i++
                }
                if (allDone || earlyHit) break
                // 100 ms is enough: measureOutboundDelay itself takes at
                // least one TLS handshake, nothing finishes in under 100 ms
                // that could not wait another 50 ms to be reported.
                delay(100)
            }
        } finally {
            // Close the sweep before cancelling so probes still queued on
            // the bounded dispatcher never enter the JNI call at all.
            sweepClosed.set(true)
            jobs.forEach { it.cancel() }
        }
        return nodes.mapIndexed { idx, node ->
            val d = results.get(idx)
            val measured = if (d == Long.MIN_VALUE) -1L else d
            // Not yet reported (no answer by deadline / early exit, or it answered between the
            // last poll and the cancel): report now, with exactly the value in the return list.
            if (onNodeMeasured != null && !notified[idx]) {
                notified[idx] = true
                runCatching { onNodeMeasured(node, measured) }
            }
            node.copy(measuredDelayMs = measured)
        }
    }

    /** Unified target filter: plain country codes (DE, NL, ...) AND
     *  declarative categories (cat_gaming, cat_streaming, ...). Before
     *  this existed, every caller filtered by countryCode only, so a
     *  category key produced an empty pool and the connect failed. */
    fun filterNodesForTarget(nodes: List<VpnNode>, target: String): List<VpnNode> {
        if (target.equals("AUTO", ignoreCase = true)) return nodes
        if (target == ServerLibrary.FAVORITES) return ServerLibrary.members(nodes, ServerLibrary(nodePrefs).favorites)
        val category = com.vray.vpn.ServerCategories.findById(target)
        return if (category != null) {
            com.vray.vpn.ServerCategories.matchingNodes(category, nodes)
        } else {
            nodes.filter { it.countryCode.equals(target, ignoreCase = true) }
        }
    }

    suspend fun rankConfigsByRealDelay(nodes: List<VpnNode>, targetCountry: String): List<VpnNode> {
        // Chains are never ranked for smart/pool auto-selection;
        // their ping is measured only for display (measureAllDelays).
        val filtered = filterNodesForTarget(nodes, targetCountry)
            .filter { !it.isChain }
        if (filtered.isEmpty()) return emptyList()
        // No early accept here. The caller turns ranked.drop(1) into the
        // verified failover pool. Scale the bound mildly for larger pools
        // (> PROBE_CONCURRENCY) so dead servers in wave 1 don't starve wave 2+.
        val width = if (NativePolicy.light(context)) NativePolicy.MAX_LIGHT_PROBES else PROBE_CONCURRENCY
        val waves = ((filtered.size + width - 1) / width).coerceIn(1, 3)
        val deadlineMs = 3_500L + (waves - 1) * 1_500L
        return measureDelays(filtered, deadlineMs = deadlineMs, earlyAcceptMs = null)
            .filter { PingPolicy.isAlive(it.measuredDelayMs) }
            .sortedBy { it.measuredDelayMs }
    }

    /**
     * Streaming variant of the connect-path measurement, for the
     * smart two-phase connect (owner's spec, 2026-11-06): the moment
     * ANY node's real delay lands under [FAST_CONNECT_MAX_MS],
     * [onFirstFast] fires exactly once with that node — the service
     * starts connecting to it immediately, without waiting for the
     * sweep to finish. The sweep keeps running regardless and this
     * function returns the full ranked list (alive only, ascending)
     * once every node has answered or [deadlineMs] passes, so the
     * caller can then move the session to the true best server.
     *
     * The internal deadline is longer than rankConfigsByRealDelay's
     * bound: this sweep has to cover ALL servers "to the end", not cut
     * early — the user is already connected by then, so its length
     * costs nothing. Nodes still silent at the deadline count as dead.
     */
    suspend fun measureWithFirstFast(
        nodes: List<VpnNode>,
        targetCountry: String,
        deadlineMs: Long = 12_000L,
        compact: Boolean = NativePolicy.light(context),
        onFirstFast: (VpnNode) -> Unit
    ): List<VpnNode> {
        // Chains never win the first-fast race (see rankConfigsByRealDelay).
        val filtered = filterNodesForTarget(nodes, targetCountry)
            .filter { !it.isChain }
        if (filtered.isEmpty()) return emptyList()
        if (compact) {
            // Decide once, after closing the sweep. Do not start the live core
            // from an in-flight probe or switch a working tunnel for a few ms.
            val eligible = filtered.filter { it.smartOk }
            val ranked = NativePolicy.verifiedRank(
                measureDelays(eligible, deadlineMs, earlyAcceptMs = FAST_CONNECT_MAX_MS, compact = true)
            )
            return ranked
        }
        val coreReady = withContext(Dispatchers.IO) { CoreRuntime.ensureInitialized(context) }
        if (!coreReady) throw IllegalStateException("Xray core environment unavailable")
        val results = emptyResults(filtered.size)
        val fastFired = java.util.concurrent.atomic.AtomicBoolean(false)
        val sweepClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val jobs = startProbes(filtered, compact, sweepClosed) { index, value ->
            results.set(index, value)
            if (!sweepClosed.get() && value in 1..FAST_CONNECT_MAX_MS &&
                fastFired.compareAndSet(false, true)) {
                runCatching { onFirstFast(filtered[index].copy(measuredDelayMs = value)) }
            }
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + deadlineMs
        try {
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                if (filtered.indices.all { results.get(it) != Long.MIN_VALUE }) break
                delay(50)
            }
        } finally {
            // Close the sweep BEFORE cancelling: a probe still inside the
            // non-cancellable JNI call can return after the deadline, and
            // without this gate its late result could still fire
            // onFirstFast over the finished phase-2 result. In a finally, so
            // the gate also closes when this sweep is cancelled.
            sweepClosed.set(true)
            fastFired.set(true)
            jobs.forEach { it.cancel() }
        }
        return filtered.mapIndexed { idx, node ->
            val d = results.get(idx)
            node.copy(measuredDelayMs = if (d == Long.MIN_VALUE) -1L else d)
        }.filter { PingPolicy.isAlive(it.measuredDelayMs) }
            .sortedBy { it.measuredDelayMs }
    }

    /**
     * Measure EVERY node and return them all — alive ones first, sorted
     * by lowest ping, dead ones (no answer) at the bottom. The manual
     * and region lists on the main screen show the full picture,
     * including servers that did not answer.
     *
     * [onNodeMeasured] (optional) fires exactly once per node as soon as its
     * result is seen: the raw delay for answered nodes, -1 for nodes still
     * unmeasured when the sweep ends. It may run on a background dispatcher —
     * the caller must hop to Main itself.
     */
    suspend fun measureAllDelays(
        nodes: List<VpnNode>,
        onNodeMeasured: ((node: VpnNode, delayMs: Long) -> Unit)? = null
    ): List<VpnNode> {
        if (nodes.isEmpty()) return emptyList()
        // The panel controls the total ping-test sweep deadline. The sweep
        // still exits immediately once allDone; concurrency waves are unchanged.
        return measureDelays(
            nodes,
            deadlineMs = PingPolicy.testMaxMs,
            onNodeMeasured = onNodeMeasured
        ).sortedWith(
            compareBy(
                { if (PingPolicy.isAlive(it.measuredDelayMs)) 0 else 1 },
                { if (PingPolicy.isAlive(it.measuredDelayMs)) it.measuredDelayMs else Long.MAX_VALUE }
            )
        )
    }

    /**
     * Panel-managed ads ("ads" root key) and the server-driven ping
     * timeout ride in the same decrypted payload as the config list.
     */
    private fun parsePanelModes(arr: org.json.JSONArray) = com.vray.vpn.ModeArt.parse(arr)

    private fun applyPayloadSettings(root: JSONObject) {
        val groups = root.optJSONArray("manual_categories")
        manualGroups = com.vray.vpn.ManualGroup.parse(groups)
        prefs.edit().putString(com.vray.vpn.ManualGroup.PREF, groups?.toString()).apply()
        AdsSettingsStore.save(context, root.optJSONObject("ads"))
        // Panel-defined modes (gaming/streaming/custom…): persist and
        // publish to ServerCategories for the region/mode list.
        root.optJSONArray("modes")?.let { arr ->
            prefs.edit().putString("panel_modes_json", arr.toString()).apply()
            com.vray.vpn.ServerCategories.panelModes = parsePanelModes(arr)
        }
        val timeoutMs = root.optLong("ping_timeout_ms", -1L)
        if (timeoutMs > 0) PingPolicy.updateFromServer(context, timeoutMs)

        val pingTestMaxMs = root.optLong("ping_test_max_ms", -1L)
        if (pingTestMaxMs > 0) {
            PingPolicy.updateTestMaxFromServer(context, pingTestMaxMs)
        }
        // WARP panel settings ride in the same payload. Parsing is
        // total (defaults on any malformation) and the whole call is
        // already wrapped in runCatching at both call sites (sync
        // winner and cachedSnapshotOrNull), so a bad "warp" value can
        // never fail the sync or drop the node list.
        val warp = WarpPayloadParser.parse(root)
        prefs.edit()
            .putBoolean("warp_enabled", warp.enabled)
            .putString("warp_endpoint", warp.endpoint)
            .putString("warp_scan_range", warp.scanRange.raw)
            .putString("warp_masque_sni", warp.masqueSni)
            .apply()
    }

    /** Cached WARP panel settings. Absent keys (old backend, or a
     *  payload that never carried "warp") mean the locked defaults:
     *  enabled=true, endpoint=null. Modelled on the upd_* readers. */
    fun cachedWarpSettings(): WarpSettings {
        if (!prefs.contains("warp_enabled") &&
            !prefs.contains("warp_endpoint") &&
            !prefs.contains("warp_scan_range") &&
            !prefs.contains("warp_masque_sni")
        ) {
            return WarpSettings()
        }

        val endpoint = prefs.getString("warp_endpoint", null)
            ?.let { WarpEndpointPolicy.validate(it) }

        val scanRange = WarpScanRangeState.fromRaw(
            prefs.getString("warp_scan_range", null)
        )

        return WarpSettings(
            enabled = prefs.getBoolean("warp_enabled", true),
            endpoint = endpoint,
            scanRange = scanRange,
            masqueSni = WarpEndpointPolicy.normalizeMasqueSni(
                prefs.getString("warp_masque_sni", null)
            )
        )
    }

    /** Last endpoint/transport verified with real traffic on this
     *  device. A stored endpoint that no longer validates is dropped
     *  (removed) here instead of being retried forever. */
    fun cachedWarpLastGood(): WarpLastGood? {
        val hasAny = prefs.contains("warp_last_endpoint") ||
            prefs.contains("warp_last_transport")
        if (!hasAny) return null
        val rawEndpoint = prefs.getString("warp_last_endpoint", null)
        val endpoint = rawEndpoint?.let { WarpEndpointPolicy.validate(it) }
        if (rawEndpoint != null && endpoint == null) {
            prefs.edit().remove("warp_last_endpoint").apply()
        }
        val transport = if (prefs.getString("warp_last_transport", null) == "h2") {
            "h2"
        } else {
            "h3"
        }
        return WarpLastGood(endpoint = endpoint, transport = transport)
    }

    fun cachedWarpLastDelayMs(): Long = prefs.getLong("warp_last_delay_ms", -1L)

    /** Records a verified WARP session. [endpoint] is the explicit
     *  MASQUE peer that passed traffic, or null for an Aether-scan
     *  success (chosen endpoint unknown to the app): then only the
     *  working transport is kept. */
    fun saveWarpLastGood(endpoint: String?, transport: String, delayMs: Long) {
        val validated = endpoint?.let { WarpEndpointPolicy.validate(it) }
        val editor = prefs.edit()
            .putString("warp_last_transport", if (transport == "h2") "h2" else "h3")
            .putLong("warp_last_delay_ms", delayMs)
        if (validated != null) {
            editor.putString("warp_last_endpoint", validated)
        } else {
            editor.remove("warp_last_endpoint")
        }
        editor.apply()
    }

    /**
     * Removes all cached last-good WARP information.
     *
     * Used when the saved endpoint is no longer applicable to the
     * configured scan range.
     */
    fun clearWarpLastGood() {
        prefs.edit()
            .remove("warp_last_endpoint")
            .remove("warp_last_transport")
            .remove("warp_last_delay_ms")
            .apply()
    }

    /**
     * Explicit-action-only quick-hop ranking. The exit is excluded from
     * candidates, and only SMART-eligible, chain-compatible singles pass.
     */
    suspend fun rankQuickHopEntries(
        nodes: List<VpnNode>,
        excludeExitId: String
    ): List<VpnNode> {
        val filtered = quickHopCandidates(nodes, excludeExitId)
        if (filtered.isEmpty()) return emptyList()

        val width = if (NativePolicy.light(context)) NativePolicy.MAX_LIGHT_PROBES else PROBE_CONCURRENCY
        val waves = ((filtered.size + width - 1) / width)
            .coerceIn(1, 3)
        val deadlineMs = 3_500L + (waves - 1) * 1_500L

        return measureDelays(
            filtered,
            deadlineMs = deadlineMs,
            earlyAcceptMs = null
        )
            .filter { PingPolicy.isAlive(it.measuredDelayMs) }
            .sortedBy { it.measuredDelayMs }
    }

    companion object {

        internal fun buildChainNode(
            id: String,
            name: String,
            hopIds: List<String>,
            singlesById: Map<String, VpnNode>,
            rawById: Map<String, Pair<String, String>>,
            bypassIran: Boolean,
            autoFragment: Boolean,
            chainHopFlags: List<String> = emptyList(),
            requireHopEligibility: Boolean = false
        ): VpnNode? {
            if (hopIds.size !in XrayConfigConverter.MIN_CHAIN_HOPS..
                XrayConfigConverter.MAX_CHAIN_HOPS
            ) return null

            if (hopIds.any { it.isBlank() }) return null
            if (hopIds.distinct().size != hopIds.size) return null
            if (hopIds.any { it !in singlesById || it !in rawById }) return null

            val hops = hopIds.map { singlesById.getValue(it) }
            if (requireHopEligibility && hops.any { !it.chainHopEligible }) return null

            val exitHop = hops.last()
            val chainInputs = hopIds.map { hopId ->
                val raw = rawById.getValue(hopId)
                XrayConfigConverter.ChainHopInput(raw.first, raw.second)
            }

            val bundle = runCatching {
                XrayConfigConverter.toChainConfigBundle(
                    chainInputs,
                    bypassIranSites = bypassIran,
                    injectTlsFragment = autoFragment
                )
            }.getOrNull() ?: return null

            return VpnNode(
                id = id,
                name = name,
                countryCode = exitHop.countryCode,
                protocol = exitHop.protocol,
                xrayJsonConfig = bundle.fullJson,
                probeJsonConfig = bundle.probeJson,
                hevJsonConfig = bundle.hevJson,
                smartOk = false,
                peerGroupId = null,
                peerGroupName = null,
                peerOrder = null,
                udpBased = hops.any { it.udpBased },
                chainHopIds = hopIds.toList(),
                isChain = true,
                chainHopFlags = chainHopFlags.toList(),
                chainHopEligible = false
            )
        }

        internal fun quickHopCandidates(
            nodes: List<VpnNode>,
            excludeExitId: String
        ): List<VpnNode> = nodes.filter {
            it.smartOk &&
                !it.isChain &&
                it.chainHopEligible &&
                it.id != excludeExitId
        }

        /** Tolerant parse of the payload's per-chain `flags` array: missing/null
         *  field yields an empty list; present positions are preserved (empty
         *  strings are NOT filtered, that would shift later flags); non-string
         *  entries become empty at their index; extras beyond [hopCount] are
         *  ignored. Malformed flag data never affects hop ids. */
        internal fun parseChainHopFlags(chainItem: JSONObject, hopCount: Int): List<String> {
            val raw = chainItem.optJSONArray("flags") ?: return emptyList()
            if (hopCount <= 0) return emptyList()
            val size = minOf(raw.length(), hopCount)
            return List(size) { index -> (raw.opt(index) as? String) ?: "" }
        }

        /** Effective flag for hop [index]: the trimmed manual override when
         *  nonempty, otherwise [derivedFlag] (CountryUi.flagEmoji of that hop). */
        internal fun effectiveChainHopFlag(
            manualFlags: List<String>,
            index: Int,
            derivedFlag: String
        ): String =
            manualFlags.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() } ?: derivedFlag
        private const val PROBE_CONCURRENCY = 12

        /** How long a successful sync stays fresh — see freshCachedNodesOrNull. */
        const val FRESH_WINDOW_MS = 5 * 60 * 1000L

        /** How long a process-held LoadedConfigSession may be restored
         *  without re-syncing on entry (owner's rule: 10 minutes). */
        const val SESSION_TTL_MS = 10 * 60 * 1000L

        /** Smart two-phase connect: the first server measured under
         *  this delay is connected to immediately (owner's threshold,
         *  2026-11-06); the sweep then continues for the true best. */
        const val FAST_CONNECT_MAX_MS = 800L

        /** Hard cap for ONE sync attempt (one URL × one client).
         *  Without it, a route that stalls at the TCP/DNS level —
         *  e.g. a filtered DoH resolver — held the whole sync until
         *  OkHttp's long defaults gave up, and the app fell back to
         *  its disk cache while the working route was never reached
         *  in time. Attempts now race, so 8 s is ample. */
        const val ATTEMPT_TIMEOUT_MS = 8_000L

        /** How long the ISP-filtered (preferred) URL gets to produce a
         *  success before a non-preferred success may be accepted. */
        const val ISP_HEAD_START_MS = 2_500L

        @android.annotation.SuppressLint("StaticFieldLeak")
        @Volatile private var instance: VrayVpnOrchestrator? = null
        fun getInstance(ctx: Context): VrayVpnOrchestrator =
            instance ?: synchronized(this) { instance ?: VrayVpnOrchestrator(ctx.applicationContext).also { instance = it } }
    }
}
