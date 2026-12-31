package com.vray.vpn.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

object XrayConfigConverter {
    /** Safe string read from org.json: treats JSON null as empty instead of literal "null". */
    private fun JSONObject.optCleanString(key: String): String =
        if (isNull(key)) "" else optString(key, "").trim()

    /**
     * Transports on which the auto TLS-fragment dialer may be attached.
     *
     * ONLY plain TCP-based transports are listed on purpose:
     *  - REALITY is deliberately absent. Xray's REALITY handshake breaks
     *    completely when the ClientHello is split with
     *    packets:"tlshello" (v2rayNG maps REALITY fragment to "1-3" for
     *    exactly this reason, 2dust/v2rayNG#4246 / v2rayN#10407). Every
     *    REALITY config that dialled through fragment-out failed the
     *    handshake, yet the probe config (which strips fragment-out)
     *    answered — so the node was "alive" in the list and dead on
     *    connect.
     *  - XHTTP / HTTPUpgrade / WS / gRPC are absent: they run their own
     *    framing over HTTP (XHTTP even switches to QUIC/UDP when
     *    alpn=h3), so a TCP-level dialerProxy on them either does
     *    nothing useful or breaks the connection (EOF).
     */
    private val FRAGMENTABLE_NETWORKS = setOf("tcp", "raw")

    /**
     * WS/HTTPUpgrade run over HTTP/1.1 and Xray's upgrade handshake
     * cannot speak h2/h3. 3x-ui and Marzban panels ship
     * alpn=h2,http/1.1 in their ws links by default; copying that
     * verbatim made TLS negotiate h2 and every ws config died with
     * `websocket: protocol "h2" was given but is not supported`.
     * Keep only http/1.1 (or drop alpn entirely = Xray's ws default).
     */
    private fun alpnForTransport(alpn: String?, network: String): List<String> {
        val raw = alpn?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        if (network != "ws" && network != "httpupgrade") return raw
        val h1 = raw.filter { it.equals("http/1.1", ignoreCase = true) }
        // Unknown/custom values are kept when nothing h2-ish is present.
        if (h1.isNotEmpty()) return h1
        return raw.filterNot {
            it.equals("h2", ignoreCase = true) || it.equals("h3", ignoreCase = true)
        }
    }

    /** The `network` value the core actually understands (h2/http are
     *  gone from this Xray generation — see the migration logic). */
    private fun normalizeNetwork(raw: String?): String {
        val net = raw?.lowercase()?.ifBlank { null } ?: "tcp"
        return when (net) {
            "splithttp" -> "xhttp"
            // transport_internet.go: h2/h3/http and quic are removed and
            // hard-reject the whole config; the documented replacement is
            // XHTTP stream-one H2 & H3.
            "h2", "http" -> "xhttp"
            // A few panels still label plain TCP as "none"/"tcp".
            "none" -> "tcp"
            else -> net
        }
    }

    /** True when the raw link still used one of the removed transports,
     *  so the h2 redirect can be reported/kept consistent. */
    private fun wasRemovedHttpTransport(raw: String?): Boolean {
        val net = raw?.lowercase()?.trim() ?: return false
        return net == "h2" || net == "http"
    }

    fun toFullXrayJson(
        rawInput: String,
        inputType: String,
        bypassIranSites: Boolean = true,
        injectTlsFragment: Boolean = false
    ): String {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "Empty config input" }

        // اگر ادمین کانفیگ پیچیده Fragment را به صورت JSON خام وارد کرده باشد
        if (inputType.equals("json", ignoreCase = true) || trimmed.startsWith("{")) {
            return wrapJsonConfigWithRouting(trimmed, bypassIranSites, injectTlsFragment)
        }
        val outbound = buildSingleOutbound(trimmed, inputType, injectTlsFragment)
        return wrapRawOutboundWithRouting(
            JSONObject().put("outbounds", JSONArray().put(outbound)).toString(),
            bypassIranSites,
            injectTlsFragment
        )
    }

    /**
     * Builds the single outbound (tag "proxy") for every non-JSON input.
     * Extracted from the former toFullXrayJson body without changing
     * any parser logic, so single-config output is unchanged; chain
     * assembly reuses it per hop with injectTlsFragment = false.
     */
    private fun buildSingleOutbound(
        rawInput: String,
        inputType: String,
        injectTlsFragment: Boolean
    ): JSONObject {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "Empty config input" }

        // WireGuard config file ([Interface]/[Peer]) — admins often
        // paste the whole .conf instead of a wireguard:// link.
        if (trimmed.contains("[Interface]", ignoreCase = true) &&
            trimmed.contains("[Peer]", ignoreCase = true)
        ) {
            val outbound = parseWireguardConf(trimmed)
            return outbound
        }

        // Shadowsocks (ss://) — قالبش کاملاً با vless/trojan فرق دارد و قبلاً
        // پشتیبانی نمی‌شد؛ هر لینک SS به یک outbound نامعتبر تبدیل و تست
        // پینگش همیشه fail می‌شد.
        if (trimmed.startsWith("ss://", ignoreCase = true)) {
            val outbound = parseShadowsocksOutbound(trimmed)
            return outbound
        }

        // VMess (vmess://) — بدنه‌اش JSON کدشده با Base64 است، نه URI معمولی.
        if (trimmed.startsWith("vmess://", ignoreCase = true)) {
            val outbound = parseVmessOutbound(trimmed)
            if (injectTlsFragment) attachFragmentDialer(outbound)
            return outbound
        }

        // WireGuard (wireguard://)
        if (trimmed.startsWith("wireguard://", ignoreCase = true)) {
            val outbound = parseWireguardUri(trimmed)
            return outbound
        }

        // Hysteria2 (hysteria2:// or hy2://)
        if (trimmed.startsWith("hysteria2://", ignoreCase = true) ||
            trimmed.startsWith("hy2://", ignoreCase = true)
        ) {
            val outbound = parseHysteria2Outbound(trimmed)
            return outbound
        }

        // SOCKS (socks://)
        if (trimmed.startsWith("socks://", ignoreCase = true)) {
            val outbound = parseSocksOutbound(trimmed)
            return outbound
        }

        val scheme = trimmed.substringBefore("://", "").lowercase().ifBlank { "vless" }
        val authority = splitAuthority(trimmed)
        val queryParams = parseQueryParams(authority.rawQuery)
        val uuidOrPass = percentDecode(authority.rawUserInfo)
        val host = authority.host.trim()
        require(host.isNotBlank()) { "Invalid $scheme:// host" }
        val port = authority.port.takeIf { it in 1..65535 } ?: 443
        // "splithttp" was renamed "xhttp" upstream, and h2/http were
        // REMOVED from the bundled core generation (it refuses to start a
        // config carrying network:"h2"/"http"); every legacy name is
        // normalised onto the xhttp path (xhttpSettings, mode, extra).
        val netType = normalizeNetwork(queryParams["type"])
        val legacyHttpTransport = wasRemovedHttpTransport(queryParams["type"])
        // A link without security= is TLS by default (the 1.9.30 rule):
        // panels routinely omit security=tls while keeping sni/fp/alpn/
        // pin, every TLS-only transport (ws/xhttp/httpupgrade/grpc) on
        // 443 is TLS in practice, and even a hint-less link is far more
        // likely to face a TLS server than a plaintext one. Only an
        // explicit security=none/reality in the link itself opts out.
        // (Every branch of the former `when` — trojan, TLS hints, TLS-only
        // transports on 443 — resolved to "tls" as well as its `else`, so
        // the whole decision is simply: explicit security= wins, else TLS.)
        val security = queryParams["security"]?.lowercase()?.ifBlank { null } ?: "tls"
        val sni = queryParams["sni"]?.ifBlank { null }
            ?: queryParams["host"]?.ifBlank { null }
            ?: host
        val tlsAlpn = alpnForTransport(queryParams["alpn"], netType)

        val proxyOutbound = JSONObject().apply {
            put("tag", "proxy")
            put("protocol", scheme)
            put("settings", JSONObject().apply {
                if (scheme == "trojan") {
                    put("servers", JSONArray().put(JSONObject().apply {
                        put("address", host)
                        put("port", port)
                        put("password", uuidOrPass)
                    }))
                } else {
                    put("vnext", JSONArray().put(JSONObject().apply {
                        put("address", host)
                        put("port", port)
                        put("users", JSONArray().put(JSONObject().apply {
                            put("id", uuidOrPass)
                            put("encryption", queryParams["encryption"]?.ifBlank { null } ?: "none")
                            queryParams["flow"]?.takeIf { it.isNotBlank() }?.let { put("flow", it) }
                        }))
                    }))
                }
            })
            put("streamSettings", JSONObject().apply {
                put("network", netType)
                put("security", security)
                if (security == "tls") {
                    put("tlsSettings", JSONObject().apply {
                        put("serverName", sni)
                        queryParams["fp"]?.takeIf { it.isNotBlank() }?.let { put("fingerprint", it) }
                        tlsAlpn.takeIf { it.isNotEmpty() }?.let { put("alpn", JSONArray(it)) }
                        // NOTE: no allowInsecure here — this Xray
                        // generation REMOVED it (a config carrying
                        // allowInsecure:true is rejected outright; see
                        // infra/conf/transport_security.go). Its
                        // replacements are the pinned cert hash and
                        // verify-by-name, mapped from the link's
                        // pinSHA256/pcs and vcn parameters.
                        val pin = queryParams["pinsha256"]?.ifBlank { null }
                            ?: queryParams["pcs"]?.ifBlank { null }
                        pin?.let {
                            put("pinnedPeerCertSha256", it.replace(":", "").replace(" ", ""))
                        }
                        queryParams["vcn"]?.takeIf { it.isNotBlank() }?.let {
                            put("verifyPeerCertByName", it)
                        }
                    })
                }
                if (security == "reality") {
                    put("realitySettings", JSONObject().apply {
                        put("serverName", sni)
                        put("fingerprint", queryParams["fp"]?.ifBlank { null } ?: "chrome")
                        put("publicKey", queryParams["pbk"]?.ifBlank { null } ?: queryParams["publickey"] ?: "")
                        put("shortId", queryParams["sid"]?.ifBlank { null } ?: queryParams["shortid"] ?: "")
                        val spx = queryParams["spx"]?.ifBlank { null } ?: queryParams["spiderx"]?.ifBlank { null }
                        spx?.let { put("spiderX", it) }
                    })
                }
                if ((netType == "tcp" || netType == "raw") &&
                    queryParams["headertype"].equals("http", ignoreCase = true)
                ) {
                    val headerKey = if (netType == "raw") "rawSettings" else "tcpSettings"
                    val headerHost = (queryParams["host"]?.ifBlank { null } ?: sni)
                        .split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    val headerPath = (queryParams["path"]?.ifBlank { null } ?: "/")
                        .split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    put(headerKey, JSONObject().put("header", JSONObject().apply {
                        put("type", "http")
                        put("request", JSONObject().apply {
                            put("path", JSONArray(headerPath))
                            if (headerHost.isNotEmpty()) {
                                put("headers", JSONObject().put("Host", JSONArray(headerHost)))
                            }
                        })
                    }))
                }
                if (netType == "ws") {
                    put("wsSettings", JSONObject().apply {
                        put("path", queryParams["path"]?.ifBlank { null } ?: "/")
                        put("headers", JSONObject().put("Host", queryParams["host"]?.ifBlank { null } ?: sni))
                    })
                }
                if (netType == "httpupgrade") {
                    // Without this the path/host from the link are dropped
                    // and the outbound dials "/" on the bare server, so a
                    // valid link never answers.
                    put("httpupgradeSettings", JSONObject().apply {
                        put("path", queryParams["path"]?.ifBlank { null } ?: "/")
                        put("host", queryParams["host"]?.ifBlank { null } ?: sni)
                    })
                }
                // NOTE: no httpSettings/h2Settings branch — the bundled
                // core generation REMOVED the h2/http transports
                // (errors.PrintRemovedFeatureError("HTTP transport ...")),
                // so emitting httpSettings made the core refuse the whole
                // config. Legacy h2/http links were mapped onto xhttp
                // above; stream-one is what the legacy transport did.
                if (legacyHttpTransport && netType == "xhttp") {
                    put("xhttpSettings", JSONObject().apply {
                        put("path", queryParams["path"]?.ifBlank { null } ?: "/")
                        put("host", queryParams["host"]?.ifBlank { null } ?: sni)
                        put("mode", "stream-one")
                    })
                } else if (netType == "xhttp") {
                    put("xhttpSettings", JSONObject().apply {
                        put("path", queryParams["path"]?.ifBlank { null } ?: "/")
                        put("host", queryParams["host"]?.ifBlank { null } ?: sni)
                        put("mode", queryParams["mode"]?.ifBlank { null } ?: "auto")
                        queryParams["extra"]
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { rawExtra ->
                                runCatching { JSONObject(rawExtra) }
                                    .getOrNull()
                                    ?.let { put("extra", it) }
                            }
                    })
                }
                if (netType == "grpc") {
                    put("grpcSettings", JSONObject().apply {
                        put("serviceName", queryParams["servicename"] ?: "")
                        if (queryParams["mode"].equals("multi", ignoreCase = true)) {
                            put("multiMode", true)
                        }
                        queryParams["authority"]?.takeIf { it.isNotBlank() }?.let {
                            put("authority", it)
                        }
                    })
                }
                // Fragment only makes sense on plain TCP transports with
                // TLS — see FRAGMENTABLE_NETWORKS: attaching the
                // fragment-out dialer to REALITY killed the handshake and
                // to XHTTP/WS/HTTPUpgrade it either did nothing or broke
                // the connection.
                val canFragment = injectTlsFragment &&
                    security == "tls" &&
                    netType in FRAGMENTABLE_NETWORKS
                if (canFragment) {
                    put("sockopt", JSONObject().put("dialerProxy", "fragment-out"))
                }
            })
        }

        return proxyOutbound
    }

    /**
     * JSON configs arrive as free-form admin paste: full client configs,
     * a single outbound, or {"outbounds":[...]}, often with // or /* */
     * comments and trailing commas. Preprocess tolerantly, keep only the
     * real proxy outbounds (freedom/blackhole/dns are re-added by the
     * wrapper), put the primary proxy first, then hand the container to
     * the same routing wrapper the URI paths use.
     */
    private fun wrapJsonConfigWithRouting(
        rawInput: String,
        bypassIran: Boolean,
        addFragment: Boolean = false
    ): String {
        val normalized = normalizeJsonText(rawInput)
        val root = try {
            JSONObject(normalized)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid JSON config", e)
        }
        val outbounds = extractProxyOutbounds(root)
        require(outbounds != null && outbounds.length() > 0) {
            "No usable proxy outbound in JSON config"
        }
        if (addFragment) attachFragmentDialer(outbounds.optJSONObject(0))
        return wrapRawOutboundWithRouting(
            JSONObject().put("outbounds", outbounds).toString(),
            bypassIran,
            addFragment
        )
    }

    /** Points [ob] at the wrapper's "fragment-out" dialer when its
     *  transport can carry a fragmented TLS ClientHello and it does not
     *  already dial through another outbound. */
    private fun attachFragmentDialer(ob: JSONObject?) {
        val stream = ob?.optJSONObject("streamSettings") ?: return
        val security = stream.optCleanString("security").lowercase()
        val network = stream.optCleanString("network").lowercase().ifBlank { "tcp" }
        // Plain TLS over TCP only — REALITY with a split ClientHello does
        // not handshake at all, and XHTTP/WS/HTTPUpgrade must not be
        // chained through a TCP fragment dialer.
        val canFragment = security == "tls" && network in FRAGMENTABLE_NETWORKS
        if (!canFragment) return
        val sockopt = stream.optJSONObject("sockopt")
            ?: JSONObject().also { stream.put("sockopt", it) }
        if (sockopt.optCleanString("dialerProxy").isBlank()) sockopt.put("dialerProxy", "fragment-out")
    }

    /**
     * Returns the outbounds worth keeping: everything except the
     * auxiliary protocols the wrapper supplies itself. The first kept
     * outbound is tagged "proxy" (and moved to the front) so it is the
     * config's default outbound, the one the app measures and connects
     * with — the wrapper's direct/dns-out entries follow it.
     * Null when the object carries no usable outbound.
     */
    private fun extractProxyOutbounds(root: JSONObject): JSONArray? {
        val source = when {
            root.optJSONArray("outbounds") != null -> root.optJSONArray("outbounds")!!
            root.has("protocol") -> JSONArray().put(root)
            else -> return null
        }
        // First collect every tag referenced through dialerProxy, so
        // a freedom outbound that exists ONLY to serve as a
        // fragment/noise dialer for another outbound is not dropped
        // (dropping it made Xray fail with "dialerProxy not found").
        val referencedDialerTags = mutableSetOf<String>()
        for (i in 0 until source.length()) {
            val ob = source.optJSONObject(i) ?: continue
            ob.optJSONObject("streamSettings")
                ?.optJSONObject("sockopt")
                ?.optCleanString("dialerProxy")
                ?.takeIf { it.isNotBlank() }
                ?.let { referencedDialerTags.add(it) }
        }
        val kept = mutableListOf<JSONObject>()
        for (i in 0 until source.length()) {
            val ob = source.optJSONObject(i) ?: continue
            val protocol = ob.optCleanString("protocol").lowercase()
            // A blank protocol is rejected by the core with an
            // "unknown protocol" error — never keep such an outbound.
            if (protocol.isBlank()) continue
            val tag = ob.optCleanString("tag")
            if (protocol == "blackhole" || protocol == "dns") continue
            if (protocol == "freedom") {
                val settings = ob.optJSONObject("settings")
                val isSpecialFreedom = (settings?.has("fragment") == true) ||
                    (settings?.has("noises") == true) ||
                    (tag.isNotBlank() && tag in referencedDialerTags)
                if (!isSpecialFreedom) continue
            }
            kept.add(ob)
        }
        if (kept.isEmpty()) return null

        // If a JSON config lists a helper freedom outbound (e.g. fragment/noises)
        // before the actual proxy outbound, promote the first non-freedom proxy to
        // index 0 so it becomes the default "proxy" outbound. Direct-fragment-only
        // configs (only freedom outbounds) naturally keep index 0.
        val firstProxyIdx = kept.indexOfFirst {
            it.optCleanString("protocol").lowercase() != "freedom"
        }
        if (firstProxyIdx > 0) {
            val chosen = kept.removeAt(firstProxyIdx)
            kept.add(0, chosen)
        }

        val originalTags = kept.map { it.optCleanString("tag") }
        val originalTagCounts = mutableMapOf<String, Int>()
        originalTags.filter { it.isNotBlank() }.forEach { t ->
            originalTagCounts[t] = (originalTagCounts[t] ?: 0) + 1
        }
        val tagRenames = mutableMapOf<String, String>()

        val primary = kept.first()
        val primaryTag = originalTags[0]
        if (primaryTag != "proxy") {
            if (primaryTag.isNotBlank() && originalTagCounts[primaryTag] == 1) {
                tagRenames[primaryTag] = "proxy"
            }
            primary.put("tag", "proxy")
        }

        // The wrapper reserves these tags for the entries it appends;
        // rename any other outbound that already claims one, and record
        // unambiguous renames so dialerProxy chains stay intact.
        val reserved = setOf("proxy", "direct", "dns-out", "fragment-out")
        val usedTags = mutableSetOf<String>()
        usedTags.addAll(reserved)
        for (i in 1 until kept.size) {
            val oldTag = originalTags[i]
            var tag = oldTag
            if (tag.isBlank() || tag in reserved || usedTags.contains(tag)) {
                // Find a unique name: proxy-i, proxy-i-1, proxy-i-2, ...
                var candidate = "proxy-$i"
                var suffix = 0
                while (usedTags.contains(candidate)) {
                    suffix++
                    candidate = "proxy-$i-$suffix"
                }
                kept[i].put("tag", candidate)
                if (oldTag.isNotBlank() && originalTagCounts[oldTag] == 1) {
                    tagRenames[oldTag] = candidate
                }
                tag = candidate
            }
            usedTags.add(tag)
        }

        // Rewrite every dialerProxy reference across ALL kept outbounds when its
        // target outbound was renamed (e.g. custom "fragment-out" -> "proxy-1" or
        // primary tag -> "proxy").
        if (tagRenames.isNotEmpty()) {
            for (ob in kept) {
                val sockopt = ob.optJSONObject("streamSettings")?.optJSONObject("sockopt") ?: continue
                val ref = sockopt.optCleanString("dialerProxy")
                val mapped = tagRenames[ref]
                if (mapped != null) {
                    sockopt.put("dialerProxy", mapped)
                }
            }
        }

        val result = JSONArray()
        kept.forEach { result.put(it) }
        return result
    }

    /** Strips UTF-8 BOM, comments and trailing commas outside strings. */
    private fun normalizeJsonText(text: String): String {
        var src = text.trimStart('\uFEFF')
        val noComments = StringBuilder(src.length)
        var i = 0
        var inString = false
        var escaped = false
        while (i < src.length) {
            val c = src[i]
            if (inString) {
                noComments.append(c)
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                i++
            } else {
                when {
                    c == '"' -> {
                        inString = true
                        noComments.append(c)
                        i++
                    }
                    c == '/' && i + 1 < src.length && src[i + 1] == '/' -> {
                        i += 2
                        while (i < src.length && src[i] != '\n') i++
                    }
                    c == '/' && i + 1 < src.length && src[i + 1] == '*' -> {
                        i += 2
                        while (i + 1 < src.length && !(src[i] == '*' && src[i + 1] == '/')) i++
                        i = minOf(i + 2, src.length)
                    }
                    else -> {
                        noComments.append(c)
                        i++
                    }
                }
            }
        }
        src = noComments.toString()
        val out = StringBuilder(src.length)
        inString = false
        escaped = false
        for (idx in src.indices) {
            val c = src[idx]
            if (inString) {
                out.append(c)
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            if (c == '"') {
                inString = true
                out.append(c)
                continue
            }
            if (c == ',') {
                var j = idx + 1
                while (j < src.length && src[j].isWhitespace()) j++
                if (j < src.length && (src[j] == '}' || src[j] == ']')) continue
            }
            out.append(c)
        }
        return out.toString().trim()
    }

    private fun wrapRawOutboundWithRouting(
        outboundContainerJson: String,
        bypassIran: Boolean,
        addFragment: Boolean = false
    ): String {
        val parsed = JSONObject(outboundContainerJson)
        val outbounds = parsed.optJSONArray("outbounds") ?: JSONArray().put(parsed)
        // Security invariant: never let the wrapper's appended "direct"
        // outbound become outbounds[0] (the default route), which would
        // silently pass traffic unencrypted while reporting CONNECTED.
        require(outbounds.length() > 0) { "Cannot build Xray config without a proxy outbound" }
        if (addFragment) {
            // Append the standard fragment-out only when some
            // outbound actually dials through it and it is not
            // already defined — an unreferenced duplicate/orphan
            // freedom outbound is dead weight (and a duplicate tag
            // is a core error).
            var fragmentExists = false
            var fragmentReferenced = false
            for (i in 0 until outbounds.length()) {
                val ob = outbounds.optJSONObject(i) ?: continue
                if (ob.optCleanString("tag") == "fragment-out") fragmentExists = true
                if (ob.optJSONObject("streamSettings")
                        ?.optJSONObject("sockopt")
                        ?.optCleanString("dialerProxy") == "fragment-out"
                ) {
                    fragmentReferenced = true
                }
            }
            if (!fragmentExists && fragmentReferenced) {
                outbounds.put(JSONObject().apply {
                    put("tag", "fragment-out")
                    put("protocol", "freedom")
                    put("settings", JSONObject().put("fragment", JSONObject().apply {
                        put("packets", "tlshello")
                        put("length", "100-200")
                        put("interval", "10-20")
                    }))
                })
            }
        }
        // Direct resolves through the core's own DNS (DoH), matching the
        // answers the routing engine used, not the system resolver.
        // Happy Eyeballs on the direct dialer (same values v2rayNG
        // ships): on dual-stack Iranian networks the v4/v6 race removes
        // the long serial fallback stall when one family is broken.
        outbounds.put(JSONObject().apply {
            put("tag", "direct")
            put("protocol", "freedom")
            // domainStrategy lives in the sockopt (v2rayNG's template
            // does the same; this core version deprecates the freedom
            // settings placement and auto-migrates it there anyway).
            put("streamSettings", JSONObject().put("sockopt", JSONObject()
                .put("domainStrategy", "UseIP")
                .put("happyEyeballs", JSONObject()
                    .put("tryDelayMs", 250)
                    .put("interleave", 2))))
        })
        // DNS outbound: TUN-captured queries are answered by the core's
        // DNS module (DoH through the tunnel) — never plain UDP through
        // the proxy, which some servers (TCP-only Shadowsocks) cannot
        // relay at all.
        outbounds.put(JSONObject().put("tag", "dns-out").put("protocol", "dns"))
        return JSONObject().apply {
            put("outbounds", outbounds)
            // TUN inbound — the entry point for device traffic. Without
            // it the core starts and even measures delays, but packets
            // from the Android TUN interface have nowhere to go: the app
            // shows "connected" while no traffic flows. StartLoop hands
            // the VpnService fd to this inbound via xray.tun.fd.
            put("inbounds", JSONArray().put(JSONObject().apply {
                put("tag", "tun")
                put("port", 0)
                put("protocol", "tun")
                put("settings", JSONObject().apply {
                    put("name", "xray0")
                    // Must match VrayVpnService.VPN_MTU / the VpnService
                    // builder: a TUN MTU larger than the tunnel's usable
                    // payload fragments every TLS record.
                    put("mtu", 1500)
                    put("gateway", JSONArray().put("10.26.26.1/24"))
                })
                put("sniffing", JSONObject().apply {
                    put("enabled", true)
                    put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                    put("routeOnly", false)
                })
            }))
            // Single DoH resolver (Cloudflare), exactly as in 1.9.30:
            // one resolver, one failure mode. The geoip:private rule
            // below keeps this address out of the proxy, so it is
            // dialled directly through the tunnel's own freedom
            // outbound, before any routing decision.
            put("dns", JSONObject().apply {
                put("servers", JSONArray()
                    .put("https://1.1.1.1/dns-query"))
                put("queryStrategy", "UseIPv4")
            })
            put("routing", JSONObject().apply {
                put("domainStrategy", "IPIfNonMatch")
                val rules = JSONArray()
                // DNS FIRST: every port-53 query leaving the TUN is answered
                // by the core's DNS module (DoH over the tunnel). Doing this
                // before the LAN rule matters on Iranian networks, where the
                // router/ISP resolver is hijacked or slow — a LAN DNS that
                // was answered "direct" gave poisoned answers and made the
                // tunnel look connected while nothing resolved.
                rules.put(JSONObject().put("type", "field")
                    .put("inboundTag", JSONArray().put("tun"))
                    .put("port", "53")
                    .put("outboundTag", "dns-out"))
                // LAN / router / loopback address space: ALWAYS direct, in
                // BOTH branches below (it used to exist only when the Iran
                // bypass was off). Without it, a phone on a 192.168.1.x
                // Wi-Fi pushed its router's web UI, NAS and printer into the
                // proxy, so those requests hung and the tunnel looked "dead".
                rules.put(JSONObject().put("type", "field")
                    .put("ip", JSONArray().put("geoip:private"))
                    .put("outboundTag", "direct"))
                if (bypassIran) {
                    // The Iran domain list is "geosite:category-ir" —
                    // plain "geosite:ir" does not exist in ANY geosite.dat
                    // (verified against the libv2ray-bundled file and
                    // Loyalsoldier's: both fail with "failed to check
                    // code IR"), which is why this rule used to carry
                    // ONLY the "domain:ir" suffix match — every Iranian
                    // site on a .com/.net domain (most banks, shops and
                    // government services) then went through the proxy.
                    // v2rayNG's own Iran preset (custom_routing_white_iran)
                    // and Exclave's IR preset both use category-ir; the
                    // combined rule below was verified to load and match
                    // with the bundled dats (xray run -test + live rig).
                    // "domain:ir" stays as a suffix safety net.
                    rules.put(JSONObject().put("type", "field")
                        .put("domain", JSONArray().put("domain:ir").put("geosite:category-ir"))
                        .put("outboundTag", "direct"))
                    rules.put(JSONObject().put("type", "field")
                        .put("ip", JSONArray().put("geoip:ir"))
                        .put("outboundTag", "direct"))
                    // Multicast / link-local (mDNS, UPnP, Chromecast,
                    // DHCP renewal): never proxied, exactly like v2rayNG.
                    rules.put(JSONObject().put("type", "field")
                        .put("ip", JSONArray()
                            .put("224.0.0.0/4")
                            .put("255.255.255.255/32")
                            .put("169.254.0.0/16"))
                        .put("outboundTag", "direct"))
                }
                put("rules", rules)
            })
            // Same session policy v2rayNG ships (level 0 here): idle
            // connections are recycled on the reference client's timings
            // instead of lingering with one-sided traffic.
            put("policy", JSONObject().put("levels", JSONObject().put("0", JSONObject()
                .put("handshake", 4)
                .put("connIdle", 300)
                .put("uplinkOnly", 1)
                .put("downlinkOnly", 1))))
        }.toString()
    }

    // ------------------------------------------------------------------
    // HEV (tun2socks) variant
    // ------------------------------------------------------------------
    /**
     * The fast-path variant used with hev-socks5-tunnel (the same
     * packet path v2rayNG enables by default): identical outbounds,
     * DNS and routing as the full config, but the entry point is a
     * loopback SOCKS inbound instead of the Xray TUN inbound. The
     * native hev forwarder owns the Android TUN fd and feeds packets
     * to this inbound; Xray's own lightweight TUN stack — whose fixed
     * 256 KB TCP windows cap throughput — is bypassed entirely.
     * The port-53 routing rule is retargeted from "tun" to "socks".
     */
    fun toHevXrayJson(
        rawInput: String,
        inputType: String,
        bypassIranSites: Boolean = true,
        injectTlsFragment: Boolean = false
    ): String {
        val fullStr = toFullXrayJson(rawInput, inputType, bypassIranSites, injectTlsFragment)
        return deriveHevObject(fullStr).toString(2)
    }

    private fun deriveHevObject(fullJson: String): JSONObject {
        val hevObj = JSONObject(fullJson)
        hevObj.put("inbounds", JSONArray().put(JSONObject().apply {
            put("tag", "socks")
            put("listen", "127.0.0.1")
            put("port", 10808)
            put("protocol", "socks")
            put("settings", JSONObject().apply {
                put("auth", "noauth")
                put("udp", true)
                put("userLevel", 0)
            })
            put("sniffing", JSONObject().apply {
                put("enabled", true)
                put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                put("routeOnly", false)
            })
        }))
        val rules = hevObj.optJSONObject("routing")?.optJSONArray("rules")
        if (rules != null) {
            for (i in 0 until rules.length()) {
                val rule = rules.getJSONObject(i)
                // The fast path has no "tun" inbound: the port-53 rule (and
                // any other rule pinned to the TUN inbound) must point at
                // the loopback SOCKS inbound, otherwise every DNS query
                // arriving from hev-socks5-tunnel falls to the default
                // outbound and lookups stall — the "connected but YouTube
                // never loads" symptom.
                val ports = rule.opt("port")?.toString() ?: ""
                val tags = rule.optJSONArray("inboundTag")
                val pinnedToTun = tags != null && (0 until tags.length())
                    .any { tags.optString(it) == "tun" }
                if (ports.split(",").any { it.trim() == "53" } || pinnedToTun) {
                    rule.put("inboundTag", JSONArray().put("socks"))
                }
            }
        }
        return hevObj
    }

    /**
     * The delay-measurement variant: the FULL config minus the routing
     * section (a bare outbound test, like other clients' URL tests).
     *
     * It deliberately keeps EVERY outbound the proxy dials through,
     * including the auto-injected fragment-out dialer. Version 1.9.40
     * stripped that dialer from the probe while the real connection used
     * it, so a node whose fragmented path is the only one that passes the
     * DPI box measured "alive" (or "dead") on a completely different
     * path than the one the tunnel then used. The probe now measures
     * exactly what the user's traffic will use: same outbound, same
     * transport, same sockopt.
     */
    private fun deriveProbeObject(fullJson: String): JSONObject {
        val probeObj = JSONObject(fullJson)
        probeObj.remove("routing")
        val outbounds = probeObj.optJSONArray("outbounds") ?: return probeObj
        // Keep the proxy, the wrapper's own outbounds and every outbound
        // the proxy dials through (a chain hop, or the fragment dialer).
        // Dropping a hop measured a path the real connection never uses,
        // which is why chained configs used to always show "Timeout".
        val keepTags = mutableSetOf("proxy", "direct", "dns-out")
        var added = true
        while (added) {
            added = false
            for (i in 0 until outbounds.length()) {
                val ob = outbounds.optJSONObject(i) ?: continue
                if (ob.optCleanString("tag") !in keepTags) continue
                val dialer = ob.optJSONObject("streamSettings")
                    ?.optJSONObject("sockopt")?.optCleanString("dialerProxy")
                if (!dialer.isNullOrBlank() && keepTags.add(dialer)) added = true
                val chainedTag = ob.optJSONObject("proxySettings")
                    ?.optCleanString("tag")
                if (!chainedTag.isNullOrBlank() && keepTags.add(chainedTag)) added = true
            }
        }
        val kept = JSONArray()
        for (i in 0 until outbounds.length()) {
            val ob = outbounds.optJSONObject(i) ?: continue
            if (ob.optCleanString("tag") in keepTags) kept.put(ob)
        }
        if (kept.length() > 0) probeObj.put("outbounds", kept)
        return probeObj
    }

    // ------------------------------------------------------------------
    // Shadowsocks
    // ------------------------------------------------------------------
    /**
     * Parses an ss:// URI (SIP002 and the legacy fully-encoded form) into
     * a proper Xray shadowsocks outbound:
     *   ss://base64url(method:password)@host:port#name
     *   ss://base64(method:password@host:port)#name   (legacy)
     * Plain `method:password` userinfo (unencoded) is also accepted.
     */
    private fun parseShadowsocksOutbound(raw: String): JSONObject {
        val rest = raw.substringAfter("://").substringBefore("#")
        val userInfo: String
        val hostPort: String

        val atIdx = rest.lastIndexOf('@')
        if (atIdx >= 0) {
            userInfo = rest.substring(0, atIdx)
            hostPort = rest.substring(atIdx + 1).substringBefore("?").substringBefore("/")
        } else {
            // Legacy: the whole rest (before any optional ?query) is base64(method:password@host:port)
            val b64Part = rest.substringBefore("?").substringBefore("/")
            val decoded = decodeBase64Flexible(b64Part) ?: ""
            val innerAt = decoded.lastIndexOf('@')
            require(innerAt > 0) { "Invalid ss:// link" }
            userInfo = decoded.substring(0, innerAt)
            hostPort = decoded.substring(innerAt + 1).substringBefore("?").substringBefore("/")
        }

        val methodPass = run {
            val ui = percentDecode(userInfo)
            if (ui.contains(":")) ui else (decodeBase64Flexible(ui) ?: ui)
        }
        val sep = methodPass.indexOf(':')
        require(sep > 0) { "Invalid ss:// credentials" }
        val method = methodPass.substring(0, sep).trim()
        val password = methodPass.substring(sep + 1)
        require(method.isNotEmpty()) { "Invalid ss:// method" }

        // Bracketed IPv6 first: trimming the brackets and then splitting on
        // the last ':' turned "[2001:db8::1]" (no port) into host
        // "2001:db8:" and port 1.
        val hp = hostPort.trim()
        val host: String
        val port: Int
        if (hp.startsWith("[")) {
            val close = hp.indexOf(']')
            require(close > 0) { "Invalid ss:// host" }
            host = hp.substring(1, close).trim()
            port = hp.substring(close + 1).removePrefix(":").toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
        } else {
            val portSep = hp.lastIndexOf(':')
            require(portSep > 0) { "Invalid ss:// host:port" }
            host = hp.substring(0, portSep).trim()
            port = hp.substring(portSep + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
        }
        require(host.isNotBlank()) { "Invalid ss:// host" }

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "shadowsocks")
            put("settings", JSONObject().apply {
                put("servers", JSONArray().put(JSONObject().apply {
                    put("address", host)
                    put("port", port)
                    put("method", method)
                    put("password", password)
                }))
            })
        }
    }

    // ------------------------------------------------------------------
    // VMess
    // ------------------------------------------------------------------
    /** Parses a vmess:// link (base64-encoded JSON) into an Xray outbound. */
    private fun parseVmessOutbound(raw: String): JSONObject {
        val body = raw.substringAfter("://").substringBefore("#").trim()
        val jsonText = decodeBase64Flexible(body) ?: throw IllegalArgumentException("Invalid vmess:// link")
        val cfg = JSONObject(jsonText)

        val host = cfg.optCleanString("add")
        require(host.isNotBlank()) { "Invalid vmess:// host" }
        val port = cfg.optCleanString("port").toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
        val uuid = cfg.optCleanString("id")
        val alterId = cfg.optCleanString("aid").toIntOrNull() ?: 0
        val security = cfg.optCleanString("scy").ifBlank { "auto" }
        val rawNet = cfg.optCleanString("net")
        val netType = normalizeNetwork(rawNet)
        val legacyHttpTransport = wasRemovedHttpTransport(rawNet)
        val headerType = cfg.optCleanString("type")
        val wsHost = cfg.optCleanString("host")
        val wsPath = cfg.optCleanString("path")
        val sni = cfg.optCleanString("sni").ifBlank { wsHost.ifBlank { host } }
        // Same rule as the URI path: an omitted `tls` field on a TLS-only
        // transport (443) or with TLS hints present is still TLS.
        val tlsOn = cfg.optCleanString("tls").equals("tls", ignoreCase = true) ||
            (cfg.optCleanString("tls").isBlank() && (
                cfg.optCleanString("fp").isNotBlank() ||
                    cfg.optCleanString("alpn").isNotBlank() ||
                    cfg.optCleanString("pinSHA256").isNotBlank() ||
                    (port == 443 && netType in setOf("ws", "xhttp", "httpupgrade", "grpc"))
                ))
        val tlsAlpn = alpnForTransport(cfg.optCleanString("alpn"), netType)

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "vmess")
            put("settings", JSONObject().apply {
                put("vnext", JSONArray().put(JSONObject().apply {
                    put("address", host)
                    put("port", port)
                    put("users", JSONArray().put(JSONObject().apply {
                        put("id", uuid)
                        put("alterId", alterId)
                        put("security", security)
                    }))
                }))
            })
            put("streamSettings", JSONObject().apply {
                put("network", netType)
                put("security", if (tlsOn) "tls" else "none")
                if (tlsOn) {
                    put("tlsSettings", JSONObject().apply {
                        put("serverName", sni)
                        cfg.optCleanString("fp").takeIf { it.isNotBlank() }?.let { put("fingerprint", it) }
                        tlsAlpn.takeIf { it.isNotEmpty() }?.let { put("alpn", JSONArray(it)) }
                        val pin = cfg.optCleanString("pinSHA256").ifBlank { cfg.optCleanString("pcs") }
                        if (pin.isNotBlank()) {
                            put("pinnedPeerCertSha256", pin.replace(":", "").replace(" ", ""))
                        }
                        cfg.optCleanString("vcn").takeIf { it.isNotBlank() }?.let {
                            put("verifyPeerCertByName", it)
                        }
                    })
                }
                if ((netType == "tcp" || netType == "raw") && headerType.equals("http", ignoreCase = true)) {
                    val headerKey = if (netType == "raw") "rawSettings" else "tcpSettings"
                    val hosts = wsHost.ifBlank { sni }.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    val paths = wsPath.ifBlank { "/" }.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    put(headerKey, JSONObject().put("header", JSONObject().apply {
                        put("type", "http")
                        put("request", JSONObject().apply {
                            put("path", JSONArray(paths))
                            if (hosts.isNotEmpty()) put("headers", JSONObject().put("Host", JSONArray(hosts)))
                        })
                    }))
                }
                if (netType == "ws") {
                    put("wsSettings", JSONObject().apply {
                        put("path", wsPath.ifBlank { "/" })
                        put("headers", JSONObject().put("Host", wsHost.ifBlank { sni }))
                    })
                }
                if (netType == "httpupgrade") {
                    put("httpupgradeSettings", JSONObject().apply {
                        put("path", wsPath.ifBlank { "/" })
                        put("host", wsHost.ifBlank { sni })
                    })
                }
                // No httpSettings: h2/http were removed from this core
                // generation; the legacy name was mapped onto xhttp above.
                if (netType == "grpc") {
                    put("grpcSettings", JSONObject().apply {
                        put("serviceName", wsPath)
                        if (headerType.equals("multi", ignoreCase = true)) {
                            put("multiMode", true)
                        }
                    })
                }
                if (netType == "xhttp") {
                    put("xhttpSettings", JSONObject().apply {
                        put("path", wsPath.ifBlank { "/" })
                        put("host", wsHost.ifBlank { sni })
                        // headerType ("type") is the header/obfs mode in a
                        // v2rayN link, not an XHTTP mode; stream-one is what
                        // a legacy h2 link used, otherwise let the core pick.
                        put("mode", if (legacyHttpTransport) "stream-one"
                            else headerType.takeIf {
                                it in setOf("auto", "packet-up", "stream-up", "stream-one")
                            } ?: "auto")
                    })
                }
            })
        }
    }

    /**
     * Strips the fragment (#remark) BEFORE URI parsing, so a server
     * name containing spaces, emoji or Persian characters cannot throw
     * URISyntaxException and silently drop the whole config.
     */
    private data class RawUriParts(
        val rawUserInfo: String,
        val host: String,
        val port: Int,
        val rawQuery: String
    )

    /**
     * Splits "scheme://userinfo@host:port/path?query" by hand. java.net.URI
     * ends the authority at the first '/' or '?' and splits the userinfo at
     * the FIRST '@', so a password — or a base64 WireGuard private key —
     * that contains '/', '?' or '@' yields host == null and userInfo == null
     * and the node silently gets an empty address; a raw space anywhere makes
     * URI() throw and the node is dropped. The host never contains '/' or
     * '@', so the userinfo is everything before the LAST '@' in front of the
     * query. port is -1 when the link carries none.
     */
    private fun splitAuthority(raw: String): RawUriParts {
        val afterScheme = raw.trim().substringBefore("#").substringAfter("://")
        val q = afterScheme.indexOf('?')
        val beforeQuery = if (q == -1) afterScheme else afterScheme.substring(0, q)
        val rawQuery = if (q == -1) "" else afterScheme.substring(q + 1)
        val lastAt = beforeQuery.lastIndexOf('@')
        val rawUserInfo = if (lastAt >= 0) beforeQuery.substring(0, lastAt) else ""
        val hostPort = (if (lastAt >= 0) beforeQuery.substring(lastAt + 1) else beforeQuery)
            .substringBefore('/')
        val host: String
        val port: Int
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            host = if (close > 0) hostPort.substring(1, close) else hostPort.trim('[', ']')
            port = if (close > 0) {
                hostPort.substring(close + 1).removePrefix(":").toIntOrNull() ?: -1
            } else -1
        } else {
            val sep = hostPort.lastIndexOf(':')
            host = if (sep >= 0) hostPort.substring(0, sep) else hostPort
            port = if (sep >= 0) hostPort.substring(sep + 1).toIntOrNull() ?: -1 else -1
        }
        return RawUriParts(rawUserInfo, host, port, rawQuery)
    }

    /**
     * Decodes only %XX sequences WITHOUT turning '+' into a space
     * (URLDecoder's form semantics corrupt Base64 keys/passwords that
     * legitimately contain '+'). A literal '+' is preserved by
     * shielding it as %2B before the decode.
     */
    private fun percentDecode(value: String): String {
        if (!value.contains('%') && !value.contains('+')) return value
        // A stray '%' that is not a valid %XX escape makes URLDecoder throw,
        // which would drop the whole node: escape it and decode the rest.
        val safe = value.replace("+", "%2B").replace(Regex("%(?![0-9A-Fa-f]{2})"), "%25")
        return URLDecoder.decode(safe, "UTF-8")
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> =
        rawQuery.split("&")
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx > 0) {
                    percentDecode(part.substring(0, idx)).trim().lowercase() to
                        percentDecode(part.substring(idx + 1))
                } else null
            }
            .toMap()

    /**
     * 1.9.30 semantics for Hysteria credentials: form decoding
     * ('+' -> space). Auth was URLDecoder.decode(URI.userInfo) — the
     * userinfo percent-decoded once, then form-decoded; query values
     * were URLDecoder.decode of the raw text. Stray '%' is shielded
     * so a malformed link cannot throw the node away.
     *
     * Used ONLY by the Hysteria parser: its credentials are free-text
     * passwords that link generators form-encode. The shared
     * [percentDecode]/[parseQueryParams] keep percent semantics —
     * WireGuard Base64 keys legitimately contain '+' and '/'.
     */
    private fun formDecode1930(value: String, preDecoded: Boolean): String {
        val once = if (preDecoded) percentDecode(value) else value
        val safe = once.replace(Regex("%(?![0-9A-Fa-f]{2})"), "%25")
        return runCatching { URLDecoder.decode(safe, "UTF-8") }.getOrDefault(once)
    }

    /** Query params with 1.9.30 form semantics; Hysteria parser only.
     *  Keys keep this tree's trim/lowercase normalisation. */
    private fun parseQueryParamsForm1930(rawQuery: String): Map<String, String> =
        rawQuery.split("&")
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx > 0) {
                    formDecode1930(part.substring(0, idx), preDecoded = false).trim().lowercase() to
                        formDecode1930(part.substring(idx + 1), preDecoded = false)
                } else null
            }
            .toMap()

    // ------------------------------------------------------------------
    // WireGuard
    // ------------------------------------------------------------------
    private fun buildWireguardOutbound(
        secretKey: String,
        addresses: List<String>,
        mtu: Int,
        reserved: List<Int>,
        peerPublicKey: String,
        preSharedKey: String?,
        endpoint: String,
        allowedIPs: List<String>,
        keepAlive: Int,
        remoteDns: List<String>
    ): JSONObject {
        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "wireguard")
            put("settings", JSONObject().apply {
                put("secretKey", secretKey)
                put("address", JSONArray(addresses))
                put("mtu", mtu)
                put("reserved", JSONArray(reserved))
                // Userspace device: never a kernel TUN for the
                // outbound — no root on the phone, and our own
                // VpnService owns the device interface.
                put("noKernelTun", true)
                if (remoteDns.isNotEmpty()) put("remoteDNS", JSONArray(remoteDns))
                put("peers", JSONArray().put(JSONObject().apply {
                    put("publicKey", peerPublicKey)
                    if (!preSharedKey.isNullOrBlank()) put("preSharedKey", preSharedKey)
                    put("endpoint", endpoint)
                    put("keepAlive", keepAlive)
                    put("allowedIPs", JSONArray(allowedIPs))
                }))
            })
        }
    }

    /** wireguard:// link — the dialect v2rayNG parses and exports. */
    private fun parseWireguardUri(raw: String): JSONObject {
        val authority = splitAuthority(raw)
        val params = parseQueryParams(authority.rawQuery)
        val host = authority.host.trim()
        require(host.isNotBlank()) { "Invalid wireguard:// host" }
        val port = authority.port.takeIf { it in 1..65535 } ?: 51820
        val endpoint =
            if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
        val addresses = (params["address"]?.ifBlank { null } ?: "172.16.0.2/32")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("172.16.0.2/32") }
        val reserved = (params["reserved"] ?: "0,0,0")
            .split(",").mapNotNull { it.trim().toIntOrNull() }
            .ifEmpty { listOf(0, 0, 0) }
        return buildWireguardOutbound(
            secretKey = percentDecode(authority.rawUserInfo),
            addresses = addresses,
            mtu = params["mtu"]?.toIntOrNull() ?: 1420,
            reserved = reserved,
            peerPublicKey = params["publickey"] ?: "",
            preSharedKey = params["presharedkey"],
            endpoint = endpoint,
            allowedIPs = listOf("0.0.0.0/0", "::/0"),
            keepAlive = (params["keepalive"] ?: params["persistentkeepalive"])?.toIntOrNull() ?: 0,
            remoteDns = (params["dns"] ?: "")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }
        )
    }

    /** A whole WireGuard .conf file ([Interface] + [Peer] sections). */
    private fun parseWireguardConf(text: String): JSONObject {
        val iface = mutableMapOf<String, String>()
        val peer = mutableMapOf<String, String>()
        var section: MutableMap<String, String>? = null
        for (line in text.lines()) {
            val t = line.trim()
            when {
                t.isEmpty() || t.startsWith("#") || t.startsWith(";") -> Unit
                t.startsWith("[Interface]", ignoreCase = true) -> section = iface
                t.startsWith("[Peer]", ignoreCase = true) -> section = peer
                else -> {
                    val parts = t.split("=", limit = 2).map { it.trim() }
                    if (parts.size == 2 && section != null) {
                        section[parts[0].lowercase()] = parts[1]
                    }
                }
            }
        }
        val endpointRaw = (peer["endpoint"] ?: "").trim()
        val epHost: String
        val epPort: Int
        if (endpointRaw.startsWith("[")) {
            val close = endpointRaw.indexOf(']')
            require(close > 1) { "Invalid WireGuard endpoint" }
            epHost = endpointRaw.substring(1, close).trim()
            epPort = endpointRaw.substring(close + 1).removePrefix(":")
                .toIntOrNull()?.takeIf { it in 1..65535 } ?: 51820
        } else {
            val sep = endpointRaw.lastIndexOf(':')
            require(sep > 0) { "Invalid WireGuard endpoint" }
            epHost = endpointRaw.substring(0, sep).trim()
            epPort = endpointRaw.substring(sep + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: 51820
        }
        require(epHost.isNotBlank()) { "Invalid WireGuard endpoint host" }
        val endpoint = if (epHost.contains(':')) "[$epHost]:$epPort" else "$epHost:$epPort"
        val allowed = (peer["allowedips"] ?: "0.0.0.0/0, ::/0")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("0.0.0.0/0", "::/0") }
        return buildWireguardOutbound(
            secretKey = iface["privatekey"] ?: "",
            addresses = (iface["address"] ?: "172.16.0.2/32")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }
                .ifEmpty { listOf("172.16.0.2/32") },
            mtu = iface["mtu"]?.toIntOrNull() ?: 1420,
            reserved = listOf(0, 0, 0),
            peerPublicKey = peer["publickey"] ?: "",
            preSharedKey = peer["presharedkey"],
            endpoint = endpoint,
            allowedIPs = allowed,
            keepAlive = peer["persistentkeepalive"]?.toIntOrNull() ?: 0,
            remoteDns = (iface["dns"] ?: "")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }
        )
    }

    // ------------------------------------------------------------------
    // Hysteria2
    // ------------------------------------------------------------------
    /**
     * hysteria2:// / hy2:// link (the standard dialect): the userinfo is
     * the auth password; obfs (salamander) and port hopping (mport) are
     * expressed through streamSettings.finalmask, the mechanism this
     * Xray generation uses for UDP masks — verified against the core
     * source (infra/conf/transport_finalmask.go).
     */
    private fun parseHysteria2Outbound(raw: String): JSONObject {
        val authority = splitAuthority(raw)
        // Hysteria credentials are form-decoded (1.9.30 semantics):
        // panel/link generators write a space in the password as '+',
        // and percent-decoding alone would send the wrong password.
        val params = parseQueryParamsForm1930(authority.rawQuery)
        val auth = formDecode1930(authority.rawUserInfo, preDecoded = true)
        val host = authority.host.trim()
        require(host.isNotBlank()) { "Invalid hysteria2:// host" }
        val port = authority.port.takeIf { it in 1..65535 } ?: 443
        val sni = params["sni"]?.ifBlank { null } ?: host
        // The link's insecure=1 is intentionally NOT honoured: this
        // Xray generation removed allowInsecure entirely (emitting it
        // makes the core reject the whole config). Servers that need
        // it must pin their cert via pinSHA256/pcs instead, below.
        val alpn = (params["alpn"]?.ifBlank { null } ?: "h3")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("h3") }
        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "hysteria")
            put("settings", JSONObject().apply {
                put("version", 2)
                put("address", host)
                put("port", port)
            })
            put("streamSettings", JSONObject().apply {
                put("network", "hysteria")
                put("security", "tls")
                put("tlsSettings", JSONObject().apply {
                    put("serverName", sni)
                    put("alpn", JSONArray(alpn))
                    val pin = params["pinsha256"]?.ifBlank { null }
                        ?: params["pcs"]?.ifBlank { null }
                    pin?.let {
                        put("pinnedPeerCertSha256", it.replace(":", "").replace(" ", ""))
                    }
                    params["vcn"]?.takeIf { it.isNotBlank() }?.let {
                        put("verifyPeerCertByName", it)
                    }
                })
                put("hysteriaSettings", JSONObject().apply {
                    put("version", 2)
                    put("auth", auth)
                })
                val udpMasks = JSONArray()
                params["obfs-password"]?.takeIf { it.isNotBlank() }?.let { pw ->
                    udpMasks.put(
                        JSONObject().put("type", "salamander")
                            .put("settings", JSONObject().put("password", pw))
                    )
                }
                params["mport"]?.takeIf { it.isNotBlank() }?.let { mport ->
                    udpMasks.put(
                        JSONObject().put("type", "udphop")
                            .put(
                                "settings", JSONObject()
                                    .put("mode", "intervalremote")
                                    .put("remotePorts", mport)
                            )
                    )
                }
                if (udpMasks.length() > 0) {
                    put("finalmask", JSONObject().put("udp", udpMasks))
                }
            })
        }
    }

    // ------------------------------------------------------------------
    // SOCKS
    // ------------------------------------------------------------------
    /** socks:// link; userinfo is user:pass, plain or base64-encoded. */
    private fun parseSocksOutbound(raw: String): JSONObject {
        val authority = splitAuthority(raw)
        val host = authority.host.trim()
        require(host.isNotBlank()) { "Invalid socks:// host" }
        val port = authority.port.takeIf { it in 1..65535 } ?: 1080
        var user: String? = null
        var pass: String? = null
        val ui = authority.rawUserInfo
        if (ui.isNotEmpty()) {
            val decoded = percentDecode(ui)
            val pair = if (decoded.contains(":")) decoded
                else decodeBase64Flexible(decoded) ?: decoded
            val idx = pair.indexOf(':')
            if (idx >= 0) {
                user = pair.substring(0, idx)
                pass = pair.substring(idx + 1)
            } else {
                user = pair
                pass = ""
            }
        }
        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "socks")
            put("settings", JSONObject().apply {
                put("servers", JSONArray().put(JSONObject().apply {
                    put("address", host)
                    put("port", port)
                    if (user != null) {
                        put(
                            "users", JSONArray().put(
                                JSONObject().put("user", user).put("pass", pass ?: "")
                            )
                        )
                    }
                }))
            })
        }
    }

    private fun decodeBase64Flexible(value: String): String? {
        val cleaned = value.trim().replace("\n", "").replace("\r", "").replace(" ", "")
        if (cleaned.isEmpty()) return null
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        for (flags in intArrayOf(Base64.URL_SAFE or Base64.NO_WRAP, Base64.DEFAULT)) {
            val bytes = runCatching { Base64.decode(padded, flags) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) return String(bytes, Charsets.UTF_8)
        }
        // Pure-Kotlin RFC 4648 fallback (standard + URL-safe) so decoding also works in JVM unit tests.
        return decodeBase64Pure(cleaned)?.let { String(it, Charsets.UTF_8) }
    }

    private fun decodeBase64Pure(input: String): ByteArray? {
        val stripped = input.trimEnd('=')
        val out = java.io.ByteArrayOutputStream((stripped.length * 3) / 4)
        var acc = 0
        var bits = 0
        for (ch in stripped) {
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> return null
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------
    // Single-pass conversion bundle
    // ------------------------------------------------------------------
    data class ConvertedConfigs(
        val fullJson: String,
        val probeJson: String,
        val hevJson: String
    )

    // ------------------------------------------------------------------
    // Proxy chains (backend-defined, ordered entry -> exit)
    // ------------------------------------------------------------------
    const val MIN_CHAIN_HOPS = 2
    const val MAX_CHAIN_HOPS = 5

    /** One hop in user order: first is entry, last is exit. */
    data class ChainHopInput(
        val rawInput: String,
        val inputType: String
    )

    /**
     * True when this input can be used as an individual hop in a chain.
     * Keep this check aligned with toChainConfigBundle: JSON inputs and
     * outbounds carrying proxySettings or dialerProxy are not eligible.
     */
    fun isChainHopInputEligible(
        rawInput: String,
        inputType: String
    ): Boolean = runCatching {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty())
        require(
            !inputType.equals("json", ignoreCase = true) &&
                !trimmed.startsWith("{")
        )

        val outbound = buildSingleOutbound(
            trimmed,
            inputType,
            injectTlsFragment = false
        )

        !outbound.has("proxySettings") &&
            outbound.optJSONObject("streamSettings")
                ?.optJSONObject("sockopt")
                ?.optCleanString("dialerProxy")
                .isNullOrBlank()
    }.getOrDefault(false)

    /**
     * Builds a full/probe/hev bundle for an ordered chain from ONE
     * assembly (same pattern as [toConfigBundle]). The exit hop keeps
     * tag "proxy"; every other hop gets tag "chain-hop-<n>" and a
     * dialerProxy link to the next hop towards the entry. The entry
     * hop (directly dialled) carries no chain dialerProxy. Fragment is
     * attached only to that entry hop; if it is ineligible the chain
     * is built without fragment. JSON hops and hops whose outbound
     * already carries proxySettings or dialerProxy are rejected
     * (all-or-nothing: this function throws instead of returning
     * a partial chain).
     */
    fun toChainConfigBundle(
        hops: List<ChainHopInput>,
        bypassIranSites: Boolean = true,
        injectTlsFragment: Boolean = false
    ): ConvertedConfigs {
        require(hops.size in MIN_CHAIN_HOPS..MAX_CHAIN_HOPS) {
            "Proxy chain must have between $MIN_CHAIN_HOPS and $MAX_CHAIN_HOPS hops"
        }
        val userOrder = hops.map { hop ->
            val trimmedHop = hop.rawInput.trim()
            require(trimmedHop.isNotEmpty()) { "Empty chain hop input" }
            require(
                !hop.inputType.equals("json", ignoreCase = true) &&
                    !trimmedHop.startsWith("{")
            ) { "JSON hops are not supported in proxy chains (MVP)" }
            val outbound = buildSingleOutbound(
                trimmedHop, hop.inputType, injectTlsFragment = false
            )
            require(!outbound.has("proxySettings")) {
                "Chain hop outbound already carries proxySettings"
            }
            require(
                outbound.optJSONObject("streamSettings")
                    ?.optJSONObject("sockopt")
                    ?.optCleanString("dialerProxy")
                    .isNullOrBlank()
            ) {
                "Chain hop outbound already carries dialerProxy"
            }
            outbound
        }
        // User order is entry -> ... -> exit. Xray order is exit
        // first: outbound[0] keeps tag "proxy" and each hop dials
        // through the next hop towards the entry via dialerProxy.
        val reversed = userOrder.reversed()
        reversed.forEachIndexed { index, outbound ->
            if (index > 0) outbound.put("tag", "chain-hop-$index")
        }
        for (index in 0 until reversed.size - 1) {
            val streamSettings = reversed[index].optJSONObject("streamSettings")
                ?: JSONObject().also { reversed[index].put("streamSettings", it) }
            val sockopt = streamSettings.optJSONObject("sockopt")
                ?: JSONObject().also { streamSettings.put("sockopt", it) }
            sockopt.put(
                "dialerProxy",
                reversed[index + 1].optCleanString("tag")
            )
        }
        // Fragment only on the entry hop (last after reversing): it
        // is the only hop dialled directly. attachFragmentDialer is
        // a no-op for ineligible transports, so such a chain simply
        // has no fragment-out (the wrapper adds it only if referenced).
        if (injectTlsFragment) attachFragmentDialer(reversed.last())
        val container = JSONObject().put(
            "outbounds",
            JSONArray().apply { reversed.forEach { put(it) } }
        ).toString()
        val fullStr = wrapRawOutboundWithRouting(
            container, bypassIranSites, injectTlsFragment
        )
        val compactFull = JSONObject(fullStr).toString()
        val hevJson = runCatching { deriveHevObject(compactFull).toString() }.getOrDefault("")
        val probeJson = runCatching { deriveProbeObject(compactFull).toString() }.getOrDefault(compactFull)
        validateOutboundReferences(compactFull)
        validateOutboundReferences(probeJson)
        if (hevJson.isNotBlank()) validateOutboundReferences(hevJson)
        return ConvertedConfigs(compactFull, probeJson, hevJson)
    }

    /**
     * اعتبارسنجی لینک‌های داخلی باندل زنجیره پیش از تحویل به هسته.
     */
    private fun validateOutboundReferences(configJson: String) {
        val root = JSONObject(configJson)
        val outbounds = root.optJSONArray("outbounds")
            ?: error("Chain config has no outbounds")

        val tags = mutableSetOf<String>()

        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i)
                ?: error("Invalid outbound at index $i")
            val tag = outbound.optCleanString("tag")
            require(!tag.isNullOrBlank()) {
                "Chain outbound at index $i has no tag"
            }
            require(tags.add(tag)) {
                "Duplicate chain outbound tag: $tag"
            }
        }

        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.getJSONObject(i)
            val tag = outbound.optCleanString("tag")

            val proxyTag = outbound.optJSONObject("proxySettings")
                ?.optCleanString("tag")

            if (outbound.has("proxySettings")) {
                require(!proxyTag.isNullOrBlank()) {
                    "Outbound $tag has an empty proxySettings tag"
                }
                require(proxyTag in tags) {
                    "Outbound $tag references missing proxySettings tag $proxyTag"
                }
            }

            val dialerTag = outbound.optJSONObject("streamSettings")
                ?.optJSONObject("sockopt")
                ?.optCleanString("dialerProxy")

            if (!dialerTag.isNullOrBlank()) {
                require(dialerTag in tags) {
                    "Outbound $tag references missing dialerProxy tag $dialerTag"
                }
            }
        }
    }

    /**
     * Single-pass conversion: the Full, Probe and HEV variants are
     * derived from ONE parse of the raw input instead of three
     * independent toFullXrayJson runs (each of which re-parsed the
     * URI/JSON and re-serialized with indentation). Outputs are
     * compact (.toString() without indent). The probe/hev derivations
     * mirror toProbeXrayJson / toHevXrayJson exactly: probe drops the
     * routing section while preserving chain hops AND the fragment
     * dialer (it must measure the same path the tunnel uses); hev swaps
     * the TUN inbound for the loopback SOCKS inbound and retargets the
     * port-53 DNS rule at it.
     */
    fun toConfigBundle(
        rawInput: String,
        inputType: String,
        bypassIranSites: Boolean = true,
        injectTlsFragment: Boolean = false
    ): ConvertedConfigs {
        val fullStr = toFullXrayJson(rawInput, inputType, bypassIranSites, injectTlsFragment)
        val compactFull = JSONObject(fullStr).toString()
        val hevJson = runCatching { deriveHevObject(compactFull).toString() }.getOrDefault("")
        val probeJson = runCatching { deriveProbeObject(compactFull).toString() }.getOrDefault(compactFull)
        return ConvertedConfigs(compactFull, probeJson, hevJson)
    }

    // ------------------------------------------------------------------
    // Probe config for delay measurement
    // ------------------------------------------------------------------
    /**
     * A variant of the full config with no routing section: used for
     * Libv2ray.measureOutboundDelay (bare outbound, like other clients'
     * URL tests) and as the VpnService startLoop fallback if the full
     * config ever refuses to start. It deliberately keeps the TUN
     * inbound, DNS section, and any real chain hops, while stripping
     * only the auto-injected fragment-out dialer.
     */
    fun toProbeXrayJson(
        rawInput: String,
        inputType: String,
        injectTlsFragment: Boolean = false
    ): String {
        // Same fragment setting as the connection: a probe that skips the
        // fragment dialer measures a different path than the tunnel uses.
        val fullStr = toFullXrayJson(
            rawInput, inputType,
            bypassIranSites = false,
            injectTlsFragment = injectTlsFragment
        )
        return deriveProbeObject(fullStr).toString(2)
    }
}