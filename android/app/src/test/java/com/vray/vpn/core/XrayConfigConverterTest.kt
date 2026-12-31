package com.vray.vpn.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import com.vray.vpn.network.VpnNode

class XrayConfigConverterTest {

    private fun parseOutbounds(json: String): List<JSONObject> {
        val arr = JSONObject(json).getJSONArray("outbounds")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun b64(s: String): String =
        Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

    @Test(expected = IllegalArgumentException::class)
    fun malformedJsonThrowsInsteadOfRoutingDirect() {
        XrayConfigConverter.toFullXrayJson("{ not valid json", "json")
    }

    @Test(expected = IllegalArgumentException::class)
    fun emptyOutboundsJsonThrowsInsteadOfRoutingDirect() {
        XrayConfigConverter.toFullXrayJson("""{"outbounds":[]}""", "json")
    }

    @Test(expected = IllegalArgumentException::class)
    fun plainFreedomOnlyJsonThrowsInsteadOfRoutingDirect() {
        val json = """
            {
              "outbounds": [
                { "tag": "direct", "protocol": "freedom", "settings": {} },
                { "tag": "block", "protocol": "blackhole", "settings": {} }
              ]
            }
        """.trimIndent()
        XrayConfigConverter.toFullXrayJson(json, "json")
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankHostVlessThrows() {
        XrayConfigConverter.toFullXrayJson("vless://11111111-1111-1111-1111-111111111111@:443#bad", "vless")
    }

    @Test
    fun jsonCustomFragmentDialerIsPreservedAndRewrittenWhenTagCollides() {
        val raw = """
            {
              "outbounds": [
                {
                  "tag": "proxy",
                  "protocol": "vless",
                  "settings": {
                    "vnext": [{ "address": "example.com", "port": 443, "users": [{ "id": "uuid-1", "encryption": "none" }] }]
                  },
                  "streamSettings": {
                    "network": "ws",
                    "security": "tls",
                    "sockopt": { "dialerProxy": "fragment-out" }
                  }
                },
                {
                  "tag": "fragment-out",
                  "protocol": "freedom",
                  "settings": {
                    "fragment": { "packets": "tlshello", "length": "10-20", "interval": "5-15" }
                  }
                }
              ]
            }
        """.trimIndent()

        for (inject in listOf(false, true)) {
            val full = XrayConfigConverter.toFullXrayJson(raw, "json", bypassIranSites = true, injectTlsFragment = inject)
            val outbounds = parseOutbounds(full)
            val proxy = outbounds[0]
            assertEquals("proxy", proxy.getString("tag"))
            assertEquals("vless", proxy.getString("protocol"))
            val dialer = proxy.getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy")
            assertEquals("proxy-1", dialer)

            val hop = outbounds.firstOrNull { it.getString("tag") == "proxy-1" }
            assertNotNull("Custom fragment-out must be preserved as proxy-1", hop)
            assertEquals("freedom", hop!!.getString("protocol"))
            assertEquals("10-20", hop.getJSONObject("settings").getJSONObject("fragment").getString("length"))
            assertFalse("Auto fragment-out must not override existing dialerProxy",
                outbounds.any { it.getString("tag") == "fragment-out" })
        }
    }

    @Test
    fun jsonWithFreedomFragmentBeforeVlessPromotesVlessToIndexZero() {
        val raw = """
            {
              "outbounds": [
                {
                  "tag": "frag",
                  "protocol": "freedom",
                  "settings": { "fragment": { "packets": "tlshello", "length": "50-100", "interval": "10-20" } }
                },
                {
                  "tag": "vless-main",
                  "protocol": "vless",
                  "settings": {
                    "vnext": [{ "address": "1.2.3.4", "port": 443, "users": [{ "id": "u1", "encryption": "none" }] }]
                  },
                  "streamSettings": { "network": "tcp", "security": "tls", "sockopt": { "dialerProxy": "frag" } }
                }
              ]
            }
        """.trimIndent()

        val full = XrayConfigConverter.toFullXrayJson(raw, "json")
        val outbounds = parseOutbounds(full)
        assertEquals("proxy", outbounds[0].getString("tag"))
        assertEquals("vless", outbounds[0].getString("protocol"))
        assertEquals("frag", outbounds[0].getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        assertTrue(outbounds.any { it.getString("tag") == "frag" && it.getString("protocol") == "freedom" })
    }

    @Test
    fun jsonDirectFragmentOnlyConfigIsStillSupported() {
        val raw = """
            {
              "outbounds": [
                {
                  "tag": "frag-only",
                  "protocol": "freedom",
                  "settings": { "fragment": { "packets": "tlshello", "length": "20-40", "interval": "5-10" } }
                }
              ]
            }
        """.trimIndent()

        val full = XrayConfigConverter.toFullXrayJson(raw, "json")
        val outbounds = parseOutbounds(full)
        assertEquals("proxy", outbounds[0].getString("tag"))
        assertEquals("freedom", outbounds[0].getString("protocol"))
    }

    @Test
    fun vlessRawWithFragmentBlankParamsAndTlsPinParsesCleanlyWithoutAllowInsecure() {
        val uri = "vless://11111111-2222-3333-4444-555555555555@vpn.example.com:8443" +
            "?type=raw&security=tls&sni=&host=cdn.example.com&fp=chrome&alpn=h2,http/1.1" +
            "&pinSHA256=AA:BB:CC&vcn=verify.example.com&encryption=&flow=&headerType=http&path=/api#RawNode"
        val full = XrayConfigConverter.toFullXrayJson(uri, "vless", bypassIranSites = false, injectTlsFragment = true)
        val root = JSONObject(full)
        val outbounds = parseOutbounds(full)
        val proxy = outbounds[0]

        assertEquals("vless", proxy.getString("protocol"))
        val user = proxy.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals("none", user.getString("encryption"))
        assertFalse(user.has("flow"))

        val ss = proxy.getJSONObject("streamSettings")
        assertEquals("raw", ss.getString("network"))
        assertEquals("tls", ss.getString("security"))
        val tls = ss.getJSONObject("tlsSettings")
        assertEquals("cdn.example.com", tls.getString("serverName"))
        assertEquals("chrome", tls.getString("fingerprint"))
        assertEquals("AABBCC", tls.getString("pinnedPeerCertSha256"))
        assertEquals("verify.example.com", tls.getString("verifyPeerCertByName"))
        assertFalse("allowInsecure must never be emitted", tls.has("allowInsecure"))

        // raw is fragmentable -> dialerProxy and fragment-out attached
        assertEquals("fragment-out", ss.getJSONObject("sockopt").getString("dialerProxy"))
        assertTrue(outbounds.any { it.getString("tag") == "fragment-out" })

        // HTTP header masquerading on raw/tcp
        val header = ss.getJSONObject("rawSettings").getJSONObject("header")
        assertEquals("http", header.getString("type"))
        assertEquals("/api", header.getJSONObject("request").getJSONArray("path").getString(0))

        // Private LAN bypass rule must exist even when bypassIranSites=false
        val rules = root.getJSONObject("routing").getJSONArray("rules")
        val hasPrivateDirect = (0 until rules.length()).any { i ->
            val r = rules.getJSONObject(i)
            r.optString("outboundTag") == "direct" &&
                r.optJSONArray("ip")?.let { ips -> (0 until ips.length()).any { ips.getString(it) == "geoip:private" } } == true
        }
        assertTrue("geoip:private must route direct even when Iran bypass is disabled", hasPrivateDirect)

        // DNS is the single Cloudflare DoH (1.9.30 shape) and no localhost
        val dnsServers = root.getJSONObject("dns").getJSONArray("servers")
        val dnsList = (0 until dnsServers.length()).map { dnsServers.getString(it) }
        assertEquals(listOf("https://1.1.1.1/dns-query"), dnsList)
        assertFalse(dnsList.contains("https://dns.google/dns-query"))
        assertFalse(dnsList.contains("https://8.8.8.8/dns-query"))
        assertFalse(dnsList.contains("localhost"))
    }

    @Test
    fun vlessSplithttpNormalizesToXhttpAndRealityAcceptsCamelCaseParams() {
        val uri = "vless://aaaa-bbbb@198.51.100.10:443" +
            "?type=splithttp&security=reality&sni=www.google.com&publicKey=PUBKEY123&shortId=abcd&spiderX=/x&path=/xh&mode=auto"
        val full = XrayConfigConverter.toFullXrayJson(uri, "vless")
        val ss = parseOutbounds(full)[0].getJSONObject("streamSettings")
        assertEquals("xhttp", ss.getString("network"))
        assertEquals("reality", ss.getString("security"))
        val reality = ss.getJSONObject("realitySettings")
        assertEquals("PUBKEY123", reality.getString("publicKey"))
        assertEquals("abcd", reality.getString("shortId"))
        assertEquals("/x", reality.getString("spiderX"))
        val xhttp = ss.getJSONObject("xhttpSettings")
        assertEquals("/xh", xhttp.getString("path"))
        assertEquals("auto", xhttp.getString("mode"))
    }

    @Test
    fun vlessGrpcMultiModeAndAuthorityWork() {
        val uri = "vless://uuid@example.com:443?type=grpc&security=tls&serviceName=mySvc&mode=multi&authority=auth.example.com"
        val full = XrayConfigConverter.toFullXrayJson(uri, "vless")
        val grpc = parseOutbounds(full)[0].getJSONObject("streamSettings").getJSONObject("grpcSettings")
        assertEquals("mySvc", grpc.getString("serviceName"))
        assertTrue(grpc.getBoolean("multiMode"))
        assertEquals("auth.example.com", grpc.getString("authority"))
    }

    @Test
    fun vmessHandlesJsonNullFieldsAndModernTransportsAndTlsOptions() {
        val vmessJson = """
            {
              "v": "2",
              "ps": "NullFieldTest",
              "add": "vm.example.com",
              "port": "443",
              "id": "11111111-1111-1111-1111-111111111111",
              "aid": "0",
              "scy": null,
              "net": "splithttp",
              "type": null,
              "host": "cdn.vm.example.com",
              "path": "/vm-path",
              "tls": "tls",
              "sni": null,
              "fp": "chrome",
              "alpn": "h2, http/1.1",
              "pinSHA256": "11:22:33"
            }
        """.trimIndent()
        val uri = "vmess://${b64(vmessJson)}"
        val full = XrayConfigConverter.toFullXrayJson(uri, "vmess", injectTlsFragment = true)
        val proxy = parseOutbounds(full)[0]
        assertEquals("vmess", proxy.getString("protocol"))
        val user = proxy.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals("auto", user.getString("security"))

        val ss = proxy.getJSONObject("streamSettings")
        assertEquals("xhttp", ss.getString("network"))
        val tls = ss.getJSONObject("tlsSettings")
        assertEquals("cdn.vm.example.com", tls.getString("serverName"))
        assertEquals("chrome", tls.getString("fingerprint"))
        assertEquals("112233", tls.getString("pinnedPeerCertSha256"))
        assertFalse(tls.has("allowInsecure"))
        // XHTTP runs its own HTTP framing (and switches to QUIC/UDP when
        // alpn=h3): a TCP fragment dialerProxy must NOT be attached.
        assertFalse(ss.has("sockopt"))
        // h2 stays allowed on xhttp (only ws/httpupgrade are pinned to
        // http/1.1), and the ws-style default alpn is preserved.
        val alpn = tls.getJSONArray("alpn")
        assertEquals(listOf("h2", "http/1.1"), (0 until alpn.length()).map { alpn.getString(it) })
    }

    // ------------------------------------------------------------------
    // Regression tests for the 1.9.40 connection failures
    // ------------------------------------------------------------------

    @Test
    fun realityNeverGetsTheFragmentDialer() {
        val uri = "vless://uuid-1@example.com:443" +
            "?type=tcp&security=reality&sni=cdn.example.com&fp=chrome&pbk=PUBKEY&sid=abcd"
        val ss = parseOutbounds(
            XrayConfigConverter.toFullXrayJson(uri, "vless", injectTlsFragment = true)
        )[0].getJSONObject("streamSettings")
        assertEquals("reality", ss.getString("security"))
        // Splitting the ClientHello breaks the REALITY handshake outright
        // (the probe, which used to drop the dialer, still answered — so
        // the node looked alive and then failed to connect).
        assertFalse("REALITY must not be chained through fragment-out", ss.has("sockopt"))
        val all = parseOutbounds(
            XrayConfigConverter.toFullXrayJson(uri, "vless", injectTlsFragment = true)
        )
        assertFalse(all.any { it.getString("tag") == "fragment-out" })
    }

    @Test
    fun plainTlsTcpStillGetsTheFragmentDialerWhenEnabled() {
        val uri = "vless://uuid-1@example.com:443?type=tcp&security=tls&sni=example.com"
        val outbounds = parseOutbounds(
            XrayConfigConverter.toFullXrayJson(uri, "vless", injectTlsFragment = true)
        )
        assertEquals(
            "fragment-out",
            outbounds[0].getJSONObject("streamSettings")
                .getJSONObject("sockopt").getString("dialerProxy")
        )
        assertTrue(outbounds.any { it.getString("tag") == "fragment-out" })
    }

    @Test
    fun wsStripsH2FromAlpnButKeepsHttp11() {
        // 3x-ui/Marzban default: alpn=h2,http/1.1 on a WebSocket link.
        val uri = "vless://uuid-1@panel.example.com:443" +
            "?type=ws&security=tls&sni=panel.example.com&alpn=h2,http/1.1&path=%2Fws&host=cdn.example.com"
        val tls = parseOutbounds(XrayConfigConverter.toFullXrayJson(uri, "vless"))[0]
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        val alpn = tls.getJSONArray("alpn")
        assertEquals(listOf("http/1.1"), (0 until alpn.length()).map { alpn.getString(it) })

        // Only h2 offered: drop alpn entirely so Xray's ws default applies.
        val h2Only = "vless://uuid-1@panel.example.com:443" +
            "?type=ws&security=tls&sni=panel.example.com&alpn=h2"
        val tls2 = parseOutbounds(XrayConfigConverter.toFullXrayJson(h2Only, "vless"))[0]
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertFalse(tls2.has("alpn"))
    }

    @Test
    fun vmessWsAlsoStripsH2Alpn() {
        val cfg = """
            {
              "v": "2", "ps": "ws", "add": "vm.example.com", "port": "443",
              "id": "11111111-1111-1111-1111-111111111111", "aid": "0",
              "net": "ws", "host": "cdn.example.com", "path": "/w",
              "tls": "tls", "alpn": "h2, http/1.1"
            }
        """.trimIndent()
        val tls = parseOutbounds(
            XrayConfigConverter.toFullXrayJson("vmess://${b64(cfg)}", "vmess")
        )[0].getJSONObject("streamSettings").getJSONObject("tlsSettings")
        val alpn = tls.getJSONArray("alpn")
        assertEquals(listOf("http/1.1"), (0 until alpn.length()).map { alpn.getString(it) })
    }

    @Test
    fun legacyH2AndHttpTransportsMigrateToXhttp() {
        for (type in listOf("h2", "http")) {
            val uri = "vless://uuid-1@example.com:443" +
                "?type=$type&security=tls&sni=example.com&path=%2Fh2&host=example.com"
            val ss = parseOutbounds(XrayConfigConverter.toFullXrayJson(uri, "vless"))[0]
                .getJSONObject("streamSettings")
            // network:"h2"/"http" makes the bundled core refuse to start
            // (PrintRemovedFeatureError) — it must never be emitted.
            assertEquals("xhttp", ss.getString("network"))
            assertFalse("httpSettings is a removed feature", ss.has("httpSettings"))
            val xhttp = ss.getJSONObject("xhttpSettings")
            assertEquals("/h2", xhttp.getString("path"))
            assertEquals("stream-one", xhttp.getString("mode"))
        }

        // The same rule for vmess links.
        val cfg = """
            { "v": "2", "add": "vm.example.com", "port": "443",
              "id": "11111111-1111-1111-1111-111111111111",
              "net": "h2", "host": "vm.example.com", "path": "/h2", "tls": "tls" }
        """.trimIndent()
        val ss = parseOutbounds(
            XrayConfigConverter.toFullXrayJson("vmess://${b64(cfg)}", "vmess")
        )[0].getJSONObject("streamSettings")
        assertEquals("xhttp", ss.getString("network"))
        assertFalse(ss.has("httpSettings"))
    }

    @Test
    fun tlsIsImpliedByHintsAndByTlsOnlyTransportsOn443() {
        // sni/alpn present, security= omitted entirely (common in panels).
        val hinted = "vless://uuid-1@example.com:443?type=ws&sni=example.com&path=%2Fw"
        val hintedSs = parseOutbounds(XrayConfigConverter.toFullXrayJson(hinted, "vless"))[0]
            .getJSONObject("streamSettings")
        assertEquals("tls", hintedSs.getString("security"))

        // No hints at all, but xhttp on 443 is TLS in practice.
        val bare = "vless://uuid-1@example.com:443?type=xhttp&path=%2Fx"
        val bareSs = parseOutbounds(XrayConfigConverter.toFullXrayJson(bare, "vless"))[0]
            .getJSONObject("streamSettings")
        assertEquals("tls", bareSs.getString("security"))

        // Even a hint-less link on a plaintext-looking transport defaults
        // to TLS (the 1.9.30 rule): an omitted security= means TLS unless
        // the link explicitly says security=none.
        val plain = "vless://uuid-1@example.com:8080?type=tcp"
        val plainSs = parseOutbounds(XrayConfigConverter.toFullXrayJson(plain, "vless"))[0]
            .getJSONObject("streamSettings")
        assertEquals("tls", plainSs.getString("security"))
    }

    @Test
    fun port53IsAnsweredByTheCoreDnsBeforeTheLanRule() {
        val uri = "vless://uuid-1@example.com:443?type=tcp&security=tls"
        val root = JSONObject(XrayConfigConverter.toFullXrayJson(uri, "vless", bypassIranSites = true))
        val rules = root.getJSONObject("routing").getJSONArray("rules")
        val first = rules.getJSONObject(0)
        assertEquals("dns-out", first.getString("outboundTag"))
        // LAN/private space must be direct in BOTH bypass modes, and it must
        // come right after the DNS rule.
        val second = rules.getJSONObject(1)
        assertEquals("direct", second.getString("outboundTag"))
        assertEquals("geoip:private", second.getJSONArray("ip").getString(0))

        val off = JSONObject(XrayConfigConverter.toFullXrayJson(uri, "vless", bypassIranSites = false))
        val offRules = off.getJSONObject("routing").getJSONArray("rules")
        val hasPrivate = (0 until offRules.length()).any { i ->
            val r = offRules.getJSONObject(i)
            r.optString("outboundTag") == "direct" &&
                r.optJSONArray("ip")?.let { ips ->
                    (0 until ips.length()).any { ips.getString(it) == "geoip:private" }
                } == true
        }
        assertTrue(hasPrivate)
    }

    @Test
    fun hevConfigRetargetsEveryTunPinnedRuleToStringSocks() {
        val uri = "vless://uuid-1@example.com:443?type=tcp&security=tls"
        val hev = JSONObject(XrayConfigConverter.toHevXrayJson(uri, "vless"))
        val inbound = hev.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("socks", inbound.getString("tag"))
        assertTrue(inbound.getJSONObject("settings").getBoolean("udp"))
        val rules = hev.getJSONObject("routing").getJSONArray("rules")
        assertEquals("socks", rules.getJSONObject(0).getJSONArray("inboundTag").getString(0))
    }

    @Test
    fun autoInjectedFragmentIsOnlyAddedWhenActuallyReferenced() {
        // injectTlsFragment with a transport that cannot be fragmented must
        // not leave an orphan freedom outbound behind (Xray would treat it
        // as a duplicate/unused default outbound).
        val uri = "vless://uuid-1@example.com:443" +
            "?type=xhttp&security=tls&sni=example.com&path=%2Fx"
        val outbounds = parseOutbounds(
            XrayConfigConverter.toFullXrayJson(uri, "vless", injectTlsFragment = true)
        )
        assertFalse(outbounds.any { it.getString("tag") == "fragment-out" })
        assertEquals("proxy", outbounds[0].getString("tag"))
    }

    @Test
    fun shadowsocksLegacyWithQueryAndIpv6ParsesCorrectly() {
        val legacy = "ss://${b64("chacha20-ietf-poly1305:secretPass@[2001:db8::1]:8388")}?plugin=obfs#SSv6"
        val full = XrayConfigConverter.toFullXrayJson(legacy, "ss")
        val server = parseOutbounds(full)[0].getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("2001:db8::1", server.getString("address"))
        assertEquals(8388, server.getInt("port"))
        assertEquals("chacha20-ietf-poly1305", server.getString("method"))
        assertEquals("secretPass", server.getString("password"))
    }

    @Test
    fun wireguardUriAndConfHandleCamelCaseKeepaliveAndIpv6() {
        val uri = "wireguard://PRIVKEY%3D@wg.example.com:51820" +
            "?publicKey=PUBKEY%3D&preSharedKey=PSK%3D&address=10.0.0.2/32&mtu=1280&keepalive=25&reserved=1,2,3#WG"
        val fullUri = XrayConfigConverter.toFullXrayJson(uri, "wireguard")
        val wgSettings = parseOutbounds(fullUri)[0].getJSONObject("settings")
        assertEquals("PRIVKEY=", wgSettings.getString("secretKey"))
        assertEquals(1280, wgSettings.getInt("mtu"))
        val peer = wgSettings.getJSONArray("peers").getJSONObject(0)
        assertEquals("PUBKEY=", peer.getString("publicKey"))
        assertEquals("PSK=", peer.getString("preSharedKey"))
        assertEquals("wg.example.com:51820", peer.getString("endpoint"))
        assertEquals(25, peer.getInt("keepAlive"))

        val conf = """
            [interface]
            PrivateKey = CONFPRIV=
            Address = 10.7.0.2/32, fd00::2/128
            MTU = 1320
            [peer]
            PublicKey = CONFPUB=
            Endpoint = [2001:db8::9]:51820
            PersistentKeepalive = 20
        """.trimIndent()
        val fullConf = XrayConfigConverter.toFullXrayJson(conf, "wireguard")
        val confSettings = parseOutbounds(fullConf)[0].getJSONObject("settings")
        assertEquals("CONFPRIV=", confSettings.getString("secretKey"))
        assertEquals("[2001:db8::9]:51820", confSettings.getJSONArray("peers").getJSONObject(0).getString("endpoint"))
        assertEquals(20, confSettings.getJSONArray("peers").getJSONObject(0).getInt("keepAlive"))
    }

    @Test
    fun hysteria2SupportsSalamanderMportAndCertPinWithoutAllowInsecure() {
        val uri = "hy2://auth-token@hy.example.com:443?sni=hy.example.com&obfs=salamander&obfs-password=obfspw&mport=20000-30000&pinSHA256=DE:AD:BE:EF"
        val full = XrayConfigConverter.toFullXrayJson(uri, "hysteria2")
        val ss = parseOutbounds(full)[0].getJSONObject("streamSettings")
        assertEquals("hysteria", ss.getString("network"))
        val tls = ss.getJSONObject("tlsSettings")
        assertEquals("DEADBEEF", tls.getString("pinnedPeerCertSha256"))
        assertFalse(tls.has("allowInsecure"))
        val udpMasks = ss.getJSONObject("finalmask").getJSONArray("udp")
        assertEquals(2, udpMasks.length())
        assertEquals("salamander", udpMasks.getJSONObject(0).getString("type"))
        assertEquals("udphop", udpMasks.getJSONObject(1).getString("type"))
    }

    @Test
    fun socksSupportsBase64UserInfo() {
        val uri = "socks://${b64("alice:pa:ss")}@198.51.100.5:1080#Socks"
        val full = XrayConfigConverter.toFullXrayJson(uri, "socks")
        val server = parseOutbounds(full)[0].getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("198.51.100.5", server.getString("address"))
        assertEquals(1080, server.getInt("port"))
        val user = server.getJSONArray("users").getJSONObject(0)
        assertEquals("alice", user.getString("user"))
        assertEquals("pa:ss", user.getString("pass"))
    }

    @Test
    fun probePreservesChainHopsAndHevSwapsInboundConsistentlyInBundle() {
        val chainJson = """
            {
              "outbounds": [
                {
                  "tag": "proxy",
                  "protocol": "vless",
                  "settings": {
                    "vnext": [{ "address": "dest.example.com", "port": 443, "users": [{ "id": "u1", "encryption": "none" }] }]
                  },
                  "streamSettings": {
                    "network": "tcp",
                    "security": "tls",
                    "sockopt": { "dialerProxy": "relay-hop" }
                  }
                },
                {
                  "tag": "relay-hop",
                  "protocol": "socks",
                  "settings": { "servers": [{ "address": "relay.example.com", "port": 1080 }] }
                }
              ]
            }
        """.trimIndent()

        val bundle = XrayConfigConverter.toConfigBundle(chainJson, "json", bypassIranSites = true, injectTlsFragment = true)
        val probeRoot = JSONObject(bundle.probeJson)
        assertFalse("Probe must drop routing section", probeRoot.has("routing"))
        val probeOutbounds = parseOutbounds(bundle.probeJson)
        val probeTags = probeOutbounds.map { it.getString("tag") }
        assertTrue(probeTags.containsAll(listOf("proxy", "relay-hop", "direct", "dns-out")))
        assertFalse(probeTags.contains("fragment-out"))
        assertEquals("relay-hop", probeOutbounds[0].getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))

        val hevRoot = JSONObject(bundle.hevJson)
        val hevInbound = hevRoot.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("socks", hevInbound.getString("tag"))
        assertEquals("127.0.0.1", hevInbound.getString("listen"))
        assertEquals(10808, hevInbound.getInt("port"))
        val dnsRule = (0 until hevRoot.getJSONObject("routing").getJSONArray("rules").length())
            .map { hevRoot.getJSONObject("routing").getJSONArray("rules").getJSONObject(it) }
            .firstOrNull { it.optString("outboundTag") == "dns-out" }
        assertNotNull(dnsRule)
        assertEquals("socks", dnsRule!!.getJSONArray("inboundTag").getString(0))

        // Standalone toProbeXrayJson must also keep chain hops
        val standaloneProbeTags = parseOutbounds(XrayConfigConverter.toProbeXrayJson(chainJson, "json"))
            .map { it.getString("tag") }
        assertTrue(standaloneProbeTags.contains("relay-hop"))

        // Auto-injected fragment-out IS stripped in probe config
        val vlessBundle = XrayConfigConverter.toConfigBundle(
            "vless://uuid@example.com:443?type=tcp&security=tls",
            "vless",
            bypassIranSites = true,
            injectTlsFragment = true
        )
        // The probe must measure the SAME path the tunnel uses, so the
        // fragment dialer stays in it (1.9.40 stripped it, which made the
        // ping test vouch for a path the connection never took).
        val vlessProbeOutbounds = parseOutbounds(vlessBundle.probeJson)
        assertTrue(vlessProbeOutbounds.any { it.getString("tag") == "fragment-out" })
        assertEquals(
            "fragment-out",
            vlessProbeOutbounds[0].getJSONObject("streamSettings")
                .getJSONObject("sockopt").getString("dialerProxy")
        )
    }
    private fun vlessAddress(ob: JSONObject): String =
        ob.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address")

    @Test
    fun singleVmessTlsTcpFragmentRegressionAfterExtraction() {
        val cfg = """
            {
              "v": "2", "ps": "vm-tcp", "add": "vm.example.com", "port": "443",
              "id": "11111111-1111-1111-1111-111111111111", "aid": "0",
              "scy": "auto", "net": "tcp", "type": "none", "host": "",
              "path": "", "tls": "tls", "sni": "vm.example.com", "fp": "chrome"
            }
        """.trimIndent()
        val outbounds = parseOutbounds(
            XrayConfigConverter.toFullXrayJson("vmess://${b64(cfg)}", "vmess", injectTlsFragment = true)
        )
        assertEquals(listOf("proxy", "fragment-out", "direct", "dns-out"),
            outbounds.map { it.getString("tag") })
        val proxy = outbounds[0]
        assertEquals("vmess", proxy.getString("protocol"))
        val user = proxy.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals("11111111-1111-1111-1111-111111111111", user.getString("id"))
        assertEquals("fragment-out", proxy.getJSONObject("streamSettings")
            .getJSONObject("sockopt").getString("dialerProxy"))
    }

    @Test
    fun singleShadowsocksRegressionAfterExtraction() {
        val uri = "ss://${b64("aes-256-gcm:secret@ss.example.com:8388")}#SS"
        val outbounds = parseOutbounds(XrayConfigConverter.toFullXrayJson(uri, "ss", injectTlsFragment = true))
        assertEquals(listOf("proxy", "direct", "dns-out"), outbounds.map { it.getString("tag") })
        val proxy = outbounds[0]
        assertEquals("shadowsocks", proxy.getString("protocol"))
        assertFalse(proxy.has("streamSettings"))
        val server = proxy.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("ss.example.com", server.getString("address"))
        assertEquals(8388, server.getInt("port"))
        assertEquals("aes-256-gcm", server.getString("method"))
        assertEquals("secret", server.getString("password"))
    }

    @Test
    fun chainTwoHopsLinksExitToEntryAndFragmentsOnlyEntry() {
        val entry = "vless://uuid-entry@entry.example.com:443?type=tcp&security=tls&sni=entry.example.com"
        val exit = "vless://uuid-exit@exit.example.com:443?type=tcp&security=tls&sni=exit.example.com"
        val bundle = XrayConfigConverter.toChainConfigBundle(
            listOf(
                XrayConfigConverter.ChainHopInput(entry, "vless"),
                XrayConfigConverter.ChainHopInput(exit, "vless")
            ),
            bypassIranSites = true,
            injectTlsFragment = true
        )
        val outbounds = parseOutbounds(bundle.fullJson)
        assertEquals(
            listOf("proxy", "chain-hop-1", "fragment-out", "direct", "dns-out"),
            outbounds.map { it.getString("tag") }
        )
        val proxy = outbounds[0]
        val entryOb = outbounds.first { it.getString("tag") == "chain-hop-1" }
        assertEquals("exit.example.com", vlessAddress(proxy))
        assertEquals("entry.example.com", vlessAddress(entryOb))
        assertEquals("chain-hop-1", proxy.getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        assertFalse(entryOb.has("proxySettings"))
        assertEquals("fragment-out", entryOb.getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        val probeTags = parseOutbounds(bundle.probeJson).map { it.getString("tag") }
        assertTrue(probeTags.containsAll(listOf("proxy", "chain-hop-1", "fragment-out", "direct", "dns-out")))
        assertFalse(JSONObject(bundle.probeJson).has("routing"))
        val hevOutbounds = parseOutbounds(bundle.hevJson)
        assertTrue(hevOutbounds.map { it.getString("tag") }.containsAll(listOf("proxy", "chain-hop-1")))
        assertEquals("chain-hop-1", hevOutbounds[0].getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        assertEquals("socks", JSONObject(bundle.hevJson).getJSONArray("inbounds").getJSONObject(0).getString("tag"))
    }

    @Test
    fun chainThreeHopsReversesUserOrderAndLinksEveryHop() {
        val entry = "vless://uuid-entry@entry.example.com:443?type=tcp&security=tls&sni=entry.example.com"
        val middle = "vless://uuid-middle@middle.example.com:443?type=tcp&security=tls&sni=middle.example.com"
        val exit = "vless://uuid-exit@exit.example.com:443?type=tcp&security=tls&sni=exit.example.com"
        val bundle = XrayConfigConverter.toChainConfigBundle(
            listOf(
                XrayConfigConverter.ChainHopInput(entry, "vless"),
                XrayConfigConverter.ChainHopInput(middle, "vless"),
                XrayConfigConverter.ChainHopInput(exit, "vless")
            ),
            bypassIranSites = true,
            injectTlsFragment = false
        )
        val outbounds = parseOutbounds(bundle.fullJson)
        assertEquals(
            listOf("proxy", "chain-hop-1", "chain-hop-2", "direct", "dns-out"),
            outbounds.map { it.getString("tag") }
        )
        assertEquals("exit.example.com", vlessAddress(outbounds[0]))
        assertEquals("middle.example.com", vlessAddress(outbounds[1]))
        assertEquals("entry.example.com", vlessAddress(outbounds[2]))
        assertEquals("chain-hop-1", outbounds[0].getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        assertEquals("chain-hop-2", outbounds[1].getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        assertFalse(outbounds[2].has("proxySettings"))
    }

    @Test
    fun chainWithoutEligibleEntryHopHasNoFragment() {
        val entry = "vless://uuid-entry@entry.example.com:443?type=ws&security=tls&sni=entry.example.com&path=%2Fentry&host=entry.example.com"
        val exit = "vless://uuid-exit@exit.example.com:443?type=tcp&security=tls&sni=exit.example.com"
        val bundle = XrayConfigConverter.toChainConfigBundle(
            listOf(
                XrayConfigConverter.ChainHopInput(entry, "vless"),
                XrayConfigConverter.ChainHopInput(exit, "vless")
            ),
            bypassIranSites = true,
            injectTlsFragment = true
        )
        val outbounds = parseOutbounds(bundle.fullJson)
        assertEquals(
            listOf("proxy", "chain-hop-1", "direct", "dns-out"),
            outbounds.map { it.getString("tag") }
        )
        assertFalse(outbounds.any { it.getString("tag") == "fragment-out" })
        assertEquals("chain-hop-1", outbounds[0].getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        assertFalse(outbounds[1].getJSONObject("streamSettings").has("sockopt"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun chainWithSingleHopThrows() {
        XrayConfigConverter.toChainConfigBundle(
            listOf(XrayConfigConverter.ChainHopInput("vless://uuid@a.example.com:443?type=tcp&security=tls", "vless"))
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun chainWithSixHopsThrows() {
        val hops = (1..6).map { i ->
            XrayConfigConverter.ChainHopInput("vless://uuid@h$i.example.com:443?type=tcp&security=tls", "vless")
        }
        XrayConfigConverter.toChainConfigBundle(hops)
    }

    @Test(expected = IllegalArgumentException::class)
    fun chainHopJsonWithProxySettingsThrows() {
        val jsonHop = """
            {"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"h.example.com","port":443,"users":[{"id":"u","encryption":"none"}]}]},"proxySettings":{"tag":"other"}}]}
        """.trimIndent()
        XrayConfigConverter.toChainConfigBundle(
            listOf(
                XrayConfigConverter.ChainHopInput("vless://uuid@entry.example.com:443?type=tcp&security=tls", "vless"),
                XrayConfigConverter.ChainHopInput(jsonHop, "json")
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun chainWithUnconvertibleHopThrowsWithoutPartialChain() {
        XrayConfigConverter.toChainConfigBundle(
            listOf(
                XrayConfigConverter.ChainHopInput("vless://uuid@entry.example.com:443?type=tcp&security=tls", "vless"),
                XrayConfigConverter.ChainHopInput("vless://uuid@:443?type=tcp&security=tls", "vless"),
                XrayConfigConverter.ChainHopInput("vless://uuid@exit.example.com:443?type=tcp&security=tls", "vless")
            )
        )
    }

    @Test
    fun chainNodeReportingIdIsExitHopAndSingleNodeReportingIdIsItself() {
        val single = VpnNode(id = "cfg-1", name = "Single", countryCode = "DE", protocol = "VLESS", xrayJsonConfig = "{}")
        val chain = VpnNode(
            id = "chain:abc", name = "Chain", countryCode = "NL", protocol = "VLESS",
            xrayJsonConfig = "{}", smartOk = false,
            chainHopIds = listOf("entry-id", "exit-id"), isChain = true
        )
        assertEquals("cfg-1", single.reportingConfigId)
        assertEquals("exit-id", chain.reportingConfigId)
        assertFalse(chain.smartOk)
    }

    @Test
    fun chainBundlesKeepAllReferencesInFullProbeAndHev() {
        val entry =
            "vless://uuid-entry@entry.example.com:443?type=tcp&security=tls&sni=entry.example.com"
        val middle =
            "vless://uuid-middle@middle.example.com:443?type=tcp&security=tls&sni=middle.example.com"
        val exit =
            "vless://uuid-exit@exit.example.com:443?type=tcp&security=tls&sni=exit.example.com"

        val cases = listOf(
            listOf(entry, exit) to false,
            listOf(entry, exit) to true,
            listOf(entry, middle, exit) to false,
            listOf(entry, middle, exit) to true
        )

        for ((rawHops, fragment) in cases) {
            val bundle = XrayConfigConverter.toChainConfigBundle(
                rawHops.map {
                    XrayConfigConverter.ChainHopInput(it, "vless")
                },
                bypassIranSites = true,
                injectTlsFragment = fragment
            )

            val variants = listOf(
                bundle.fullJson,
                bundle.probeJson,
                bundle.hevJson
            )

            for (json in variants) {
                assertTrue(json.isNotBlank())
                val root = JSONObject(json)
                val outbounds = root.getJSONArray("outbounds")
                val tags = (0 until outbounds.length()).map {
                    outbounds.getJSONObject(it).getString("tag")
                }.toSet()

                assertEquals(outbounds.length(), tags.size)

                for (i in 0 until outbounds.length()) {
                    val outbound = outbounds.getJSONObject(i)
                    val proxyTag = outbound.optJSONObject("proxySettings")
                        ?.optString("tag")
                        ?.takeIf { it.isNotBlank() }

                    if (outbound.has("proxySettings")) {
                        assertNotNull(proxyTag)
                        assertTrue(tags.contains(requireNotNull(proxyTag)))
                    }

                    val dialerTag = outbound.optJSONObject("streamSettings")
                        ?.optJSONObject("sockopt")
                        ?.optString("dialerProxy")
                        ?.takeIf { it.isNotBlank() }

                    if (dialerTag != null) {
                        assertTrue(tags.contains(dialerTag))
                    }
                }
            }

            assertFalse(JSONObject(bundle.probeJson).has("routing"))
            assertTrue(
                JSONObject(bundle.hevJson)
                    .getJSONArray("inbounds")
                    .getJSONObject(0)
                    .getString("tag") == "socks"
            )
        }
    }

    @Test
    fun chainLinksUseDialerProxyNotProxySettings() {
        // Real failing chain: Shadowsocks entry -> Hysteria2 exit.
        // Bundled Xray removed JSON proxySettings (config load fails),
        // so the chain must link via streamSettings.sockopt.dialerProxy.
        val entry = "ss://YWVzLTI1Ni1nY206cGFzc3dvcmQ@entry.example.com:8388"
        val exit = "hysteria2://password@exit.example.com:443?sni=exit.example.com"
        val cases = listOf(
            listOf(entry to "ss", exit to "hysteria2") to false,
            listOf(entry to "ss", exit to "hysteria2") to true
        )
        for ((rawHops, fragment) in cases) {
            val bundle = XrayConfigConverter.toChainConfigBundle(
                rawHops.map { (raw, type) -> XrayConfigConverter.ChainHopInput(raw, type) },
                bypassIranSites = true,
                injectTlsFragment = fragment
            )
            for (json in listOf(bundle.fullJson, bundle.probeJson, bundle.hevJson)) {
                assertTrue(json.isNotBlank())
                assertFalse(json.contains("\"proxySettings\""))
                val outbounds = parseOutbounds(json)
                val byTag = outbounds.associateBy { it.getString("tag") }
                assertTrue(byTag.containsKey("proxy"))
                assertTrue(byTag.containsKey("chain-hop-1"))
                val exitOb = byTag.getValue("proxy")
                assertEquals("hysteria", exitOb.getString("protocol"))
                assertEquals(
                    "chain-hop-1",
                    exitOb.optJSONObject("streamSettings")
                        ?.optJSONObject("sockopt")
                        ?.optString("dialerProxy")
                )
                val entryOb = byTag.getValue("chain-hop-1")
                assertEquals("shadowsocks", entryOb.getString("protocol"))
                assertTrue(
                    entryOb.optJSONObject("streamSettings")
                        ?.optJSONObject("sockopt")
                        ?.optString("dialerProxy").isNullOrBlank()
                )
            }
        }
    }
}
