package com.vray.vpn.network

import com.vray.vpn.core.XrayConfigConverter
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Compare actual inputs. A hash plus a length is not a cache identity. */
internal data class CatalogInputs(
    val payload: String,
    val bypassIran: Boolean,
    val autoFragment: Boolean
)

/** One response owns both the displayed servers and the inputs for their chains. */
internal class NodeCatalog(
    val inputs: CatalogInputs,
    val panelNodes: List<VpnNode>,
    private val singlesById: Map<String, VpnNode>,
    private val rawById: Map<String, Pair<String, String>>
) {
    fun buildCustomChainNode(
        id: String,
        name: String,
        configIds: List<String>
    ): VpnNode? {
        if (id.isBlank() || name.isBlank()) return null

        return VrayVpnOrchestrator.buildChainNode(
            id = id,
            name = name.take(LocalChainStore.MAX_NAME_LENGTH),
            hopIds = configIds,
            singlesById = singlesById,
            rawById = rawById,
            bypassIran = inputs.bypassIran,
            autoFragment = inputs.autoFragment,
            chainHopFlags = emptyList(),
            requireHopEligibility = true
        )
    }
}

/** Only a sync in progress needs the JSON tree, never the long-lived cache. */
internal class ParsedPayload(val root: JSONObject, val catalog: NodeCatalog)

/** Share identical responses within one sync only. No attempt publishes to global state. */
internal class CatalogBatch(private val cached: NodeCatalog?) {
    private val results = ConcurrentHashMap<CatalogInputs, ParsedPayload>()

    fun parse(inputs: CatalogInputs): ParsedPayload = results.computeIfAbsent(inputs) {
        val root = JSONObject(it.payload)
        val catalog = cached?.takeIf { old -> old.inputs == it } ?: parseCatalog(it, root)
        ParsedPayload(root, catalog)
    }
}

internal class NodeSnapshot(
    val catalog: NodeCatalog,
    private val chainsJson: String = "",
    val nodes: List<VpnNode> = catalog.panelNodes
) {
    fun withLocalChains(json: String): NodeSnapshot {
        if (chainsJson == json) return this
        val records = LocalChainStore.parse(json)
        if (records.isEmpty()) return NodeSnapshot(catalog, json)
        val previous = nodes.subList(catalog.panelNodes.size, nodes.size).associateBy { it.id }
        val updated = records.mapNotNull { record ->
            val id = "chain:local:${record.id}"
            val old = previous[id]
            when {
                old == null || old.chainHopIds != record.configIds ->
                    catalog.buildCustomChainNode(id, record.name, record.configIds)
                old.name != record.name -> old.copy(name = record.name)
                else -> old
            }
        }
        return NodeSnapshot(catalog, json, catalog.panelNodes + updated)
    }
}

/** Ignore obsolete measurements after a local edit, keeping delays for unchanged paths. */
internal fun mergeLocalChains(source: List<VpnNode>, current: List<VpnNode>): List<VpnNode> {
    val old = mutableMapOf<String, VpnNode>()
    return buildList(source.size) {
        for (node in source) {
            if (node.id.startsWith("chain:local:")) old[node.id] = node else add(node)
        }
        for (node in current) {
            if (!node.id.startsWith("chain:local:")) continue
            val prior = old[node.id]
            if (prior != null && prior.chainHopIds == node.chainHopIds &&
                prior.probeJsonConfig == node.probeJsonConfig && prior.measuredDelayMs != node.measuredDelayMs
            ) {
                add(node.copy(measuredDelayMs = prior.measuredDelayMs))
            } else add(node)
        }
    }
}

private fun JSONObject.optNonNullString(key: String): String? =
    if (isNull(key)) null else optString(key, "").takeIf { it.isNotBlank() }

private fun parseCatalog(inputs: CatalogInputs, root: JSONObject): NodeCatalog {
    val bypassIran = inputs.bypassIran
    val autoFragment = inputs.autoFragment
    val arr = root.optJSONArray("configs") ?: JSONArray()
    val list = ArrayList<VpnNode>(arr.length())
    // Successfully converted single configs by id, plus their raw
    // inputs, for all-or-nothing chain resolution after the loop.
    val singlesById = mutableMapOf<String, VpnNode>()
    val rawById = mutableMapOf<String, Pair<String, String>>()
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i) ?: continue
        val nodeId = item.optNonNullString("id") ?: "cfg-$i"
        if (nodeId in singlesById) continue
        val rawContent = (item.optNonNullString("raw_content") ?: item.optNonNullString("data"))?.trim()
            ?: continue
        val inputType = item.optNonNullString("input_type") ?: item.optNonNullString("type") ?: "uri"
        // A single malformed config must not poison the whole list:
        // items whose conversion throws are skipped below (continue).
        // The panel's protocol label is free text and can be wrong
        // (e.g. an ss:// link labelled "VLESS + Reality") — for ss and
        // vmess links, trust the link itself.
        val schemeLabel = when {
            rawContent.startsWith("ss://", ignoreCase = true) -> "Shadowsocks"
            rawContent.startsWith("vmess://", ignoreCase = true) -> "VMess"
            rawContent.startsWith("wireguard://", ignoreCase = true) ||
                rawContent.contains("[Interface]", ignoreCase = true) -> "WireGuard"
            rawContent.startsWith("hysteria2://", ignoreCase = true) ||
                rawContent.startsWith("hy2://", ignoreCase = true) -> "Hysteria2"
            rawContent.startsWith("trojan://", ignoreCase = true) -> "Trojan"
            rawContent.startsWith("socks://", ignoreCase = true) -> "SOCKS"
            else -> null
        }
        // Derive transport from the link itself, not the panel's
        // free-text protocol label, which can be incorrect.
        val udpBased =
            rawContent.startsWith("hysteria2://", ignoreCase = true) ||
                rawContent.startsWith("hy2://", ignoreCase = true)
        val peerGroupId = item.optNonNullString("peer_group_id")
        val peerGroupName = item.optNonNullString("peer_group_name")
        val peerOrder = if (item.isNull("peer_order")) null else runCatching { item.getInt("peer_order") }.getOrNull()
        runCatching {
            // Single-pass conversion: full + probe + hev from one
            // parse of the raw config (previously three full
            // conversions per node, each re-running the others).
            val bundle = XrayConfigConverter.toConfigBundle(
                rawContent, inputType,
                bypassIranSites = bypassIran,
                injectTlsFragment = autoFragment
            )
            val nodeName = item.optNonNullString("name") ?: nodeId
            val node = VpnNode(
                id = nodeId,
                name = nodeName,
                smartOk = item.optBoolean("smart_ok", true),
                peerGroupId = peerGroupId,
                peerGroupName = peerGroupName,
                peerOrder = peerOrder,
                modes = item.optString("modes", "")
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() },
                countryCode = item.optNonNullString("country_code")
                    ?: item.optNonNullString("country")
                    ?: "DE",
                protocol = schemeLabel ?: item.optNonNullString("protocol") ?: "VLESS",
                xrayJsonConfig = bundle.fullJson,
                probeJsonConfig = bundle.probeJson,
                hevJsonConfig = bundle.hevJson,
                udpBased = udpBased,
                chainHopEligible = XrayConfigConverter.isChainHopInputEligible(
                    rawContent,
                    inputType
                )
            )
            list.add(node)
            singlesById[nodeId] = node
            rawById[nodeId] = rawContent to inputType
        }
    }
    // Backend-defined proxy chains (root key "chains"): resolve
    // only after every single config has been converted, and only
    // when EVERY hop converted successfully (all-or-nothing). A
    // chain with a missing/duplicate/out-of-range or unconvertible
    // hop is skipped entirely; no partial chain is ever built.
    val chainIds = mutableSetOf<String>()
    val chainsArr = root.optJSONArray("chains")
    if (chainsArr != null) {
        for (j in 0 until chainsArr.length()) {
            val chainItem = chainsArr.optJSONObject(j) ?: continue
            val chainUuid = chainItem.optNonNullString("id") ?: continue
            val configIdsArr = chainItem.optJSONArray("config_ids") ?: continue
            val hopIds = (0 until configIdsArr.length()).map {
                (configIdsArr.opt(it) as? String).orEmpty().trim()
            }
            if (hopIds.size !in XrayConfigConverter.MIN_CHAIN_HOPS..XrayConfigConverter.MAX_CHAIN_HOPS) continue
            if (hopIds.any { it.isBlank() } || hopIds.distinct().size != hopIds.size) continue
            if (hopIds.any { it !in singlesById }) continue
            val chainNode = VrayVpnOrchestrator.buildChainNode(
                id = "chain:$chainUuid",
                name = chainItem.optNonNullString("name") ?: chainUuid,
                hopIds = hopIds,
                singlesById = singlesById,
                rawById = rawById,
                bypassIran = bypassIran,
                autoFragment = autoFragment,
                chainHopFlags = VrayVpnOrchestrator.parseChainHopFlags(chainItem, hopIds.size)
            ) ?: continue

            if (chainIds.add(chainNode.id)) list.add(chainNode)
        }
    }
    return NodeCatalog(inputs, list, singlesById, rawById)
}
