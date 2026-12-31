package com.vray.vpn

import com.vray.vpn.service.HevSocksGuard
import com.vray.vpn.service.WarpAttempt
import com.vray.vpn.service.WarpEndpointPolicy
import com.vray.vpn.service.WarpPayloadParser
import com.vray.vpn.service.WarpSettings
import com.vray.vpn.service.WarpSocksProbe
import com.vray.vpn.service.WarpTraceParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Pure-JVM WARP logic tests (org.json + java.net loopback only),
 * following HevSocksGuardTest's pattern. Process lifecycle, TUN and
 * SharedPreferences paths need Android and are covered by the
 * device checklist in the delivery report, not here.
 */
class WarpLogicTest {

    @Test
    fun masqueSniIsOptionalAndIndependentOfEndpoint() {
        val warp = JSONObject().put("enabled", false).put("endpoint", "192.0.2.1:443")
        val root = JSONObject().put("warp", warp)
        assertNull(WarpPayloadParser.parse(root).masqueSni)
        warp.put("masque_sni", " Edge-1.Example.ORG ")
        val saved = WarpPayloadParser.parse(root)
        assertEquals("edge-1.example.org", saved.masqueSni)
        assertFalse(saved.enabled)
        assertEquals("192.0.2.1:443", saved.endpoint)
        for (invalid in listOf(
            JSONObject.NULL, false, 42, JSONObject(), "", "   ", "localhost",
            "https://a.org", "edge.org:443", "127.0.0.1", "[::1]", "name.123",
            "*.a.org", "x..org", "a.org.", "a_b.org", "-a.org", "a-.org",
            "a.org/path", "a b.org", "a\nb.org", "مثال.ایران"
        )) {
            warp.put("masque_sni", invalid)
            assertEquals("invalid SNI must not discard other settings: $invalid",
                saved.copy(masqueSni = null), WarpPayloadParser.parse(root))
        }
    }

    @Test
    fun masqueSniChecksDnsLengthLimitsAndAsciiLabels() {
        val label = "a".repeat(63)
        val max = "$label.$label.$label." + "t".repeat(61)
        assertEquals(253, max.length)
        assertEquals(max, WarpEndpointPolicy.normalizeMasqueSni(max))
        assertNull(WarpEndpointPolicy.normalizeMasqueSni(max + "a"))
        assertNull(WarpEndpointPolicy.normalizeMasqueSni("${label}a.example"))
        assertEquals("xn--bcher-kva.example",
            WarpEndpointPolicy.normalizeMasqueSni("xn--bcher-kva.example"))
    }

    // ------------------------------------------------ endpoint validation

    @Test
    fun validatorAcceptsValidEndpoints() {
        val valid = listOf(
            "engage.cloudflareclient.com",
            "engage.cloudflareclient.com:443",
            "162.159.192.1:2408",
            "162.159.192.1:65535",
            "162.159.192.1",
            "[2606:4700:100::1]:443",
            "[2606:4700:100::1]",
            "[::1]:1819",
            "localhost:443",
            "a-b.example.com:4500"
        )
        valid.forEach { input ->
            assertEquals("expected valid: $input", input, WarpEndpointPolicy.validate(input))
        }
        assertEquals(
            "162.159.192.1:2408",
            WarpEndpointPolicy.validate("  162.159.192.1:2408  ")
        )
    }

    @Test
    fun validatorRejectsInvalidEndpoints() {
        val invalid: List<String?> = listOf(
            null,
            "",
            "   ",
            "https://162.159.192.1:2408",
            "162.159.192.1:0",
            "162.159.192.1:65536",
            "162.159.192.1:abc",
            "162.159.192.1:",
            ":443",
            "host:443:extra",
            "2606:4700:100::1:443",
            "[2606:4700:100::1",
            "[]:443",
            "[127.0.0.1]:443",
            "bad_host.example.com",
            "bad..example.com",
            "-bad.example.com",
            "bad-.example.com",
            ".example.com",
            "example.com.",
            "162.159.999.1:443",
            "162.159.192:443",
            "exa mple.com",
            "example.com/path",
            "a".repeat(256)
        )
        invalid.forEach { input ->
            assertNull("expected invalid: $input", WarpEndpointPolicy.validate(input))
        }
    }

    // ------------------------------------------------ endpoint mapping/order

    @Test
    fun masquePeerMapsWireGuardPortToMasquePort() {
        assertEquals(
            "162.159.192.1:443",
            WarpEndpointPolicy.masquePeer("162.159.192.1:2408")
        )
        assertEquals(
            "162.159.196.1:443",
            WarpEndpointPolicy.masquePeer("162.159.196.1:443")
        )
        assertEquals(
            "162.159.196.1:443",
            WarpEndpointPolicy.masquePeer("162.159.196.1")
        )
        assertEquals(
            "[2606:4700:100::1]:443",
            WarpEndpointPolicy.masquePeer("[2606:4700:100::1]:2408")
        )
        assertEquals(
            "162.159.193.5:4500",
            WarpEndpointPolicy.masquePeer("162.159.193.5:4500")
        )
        assertNull(WarpEndpointPolicy.masquePeer("https://bad.example.com"))
        assertNull(WarpEndpointPolicy.masquePeer(null))
    }

    @Test
    fun attemptOrderIsSuggestedThenCachedThenScanPerTransport() {
        val attempts = WarpEndpointPolicy.buildAttempts(
            suggestedRaw = "162.159.192.1:2408",
            lastGoodRaw = "162.159.196.2:443",
            lastGoodTransport = "h3"
        )
        assertEquals(
            listOf(
                WarpAttempt("162.159.192.1:443", "h3"),
                WarpAttempt("162.159.196.2:443", "h3"),
                WarpAttempt(null, "h3"),
                WarpAttempt("162.159.192.1:443", "h2"),
                WarpAttempt("162.159.196.2:443", "h2"),
                WarpAttempt(null, "h2")
            ),
            attempts
        )
    }

    @Test
    fun invalidSuggestedAndRottenCacheAreSkippedNotFatal() {
        val attempts = WarpEndpointPolicy.buildAttempts(
            suggestedRaw = "https://not-an-endpoint",
            lastGoodRaw = "999.999.999.999:0",
            lastGoodTransport = "h3"
        )
        assertEquals(
            listOf(WarpAttempt(null, "h3"), WarpAttempt(null, "h2")),
            attempts
        )
    }

    @Test
    fun duplicateSuggestedAndCacheAreDeduplicated() {
        val attempts = WarpEndpointPolicy.buildAttempts(
            suggestedRaw = "162.159.192.1:2408",
            lastGoodRaw = "162.159.192.1:443",
            lastGoodTransport = "h3"
        )
        assertEquals(
            listOf(
                WarpAttempt("162.159.192.1:443", "h3"),
                WarpAttempt(null, "h3"),
                WarpAttempt("162.159.192.1:443", "h2"),
                WarpAttempt(null, "h2")
            ),
            attempts
        )
    }

    @Test
    fun lastGoodTransportIsPreferred() {
        val attempts = WarpEndpointPolicy.buildAttempts(
            suggestedRaw = null,
            lastGoodRaw = "162.159.196.2:443",
            lastGoodTransport = "h2"
        )
        assertEquals(
            listOf(
                WarpAttempt("162.159.196.2:443", "h2"),
                WarpAttempt(null, "h2"),
                WarpAttempt("162.159.196.2:443", "h3"),
                WarpAttempt(null, "h3")
            ),
            attempts
        )
    }

    @Test
    fun noSuggestionNoCacheGoesStraightToScan() {
        val attempts = WarpEndpointPolicy.buildAttempts(null, null, null)
        assertEquals(
            listOf(WarpAttempt(null, "h3"), WarpAttempt(null, "h2")),
            attempts
        )
    }

    // ------------------------------------------------ payload parsing

    @Test
    fun payloadParsesEnabledAndEndpoint() {
        val root = JSONObject("""{"warp":{"enabled":false,"endpoint":" 162.159.192.1:2408 "}}""")
        assertEquals(
            WarpSettings(enabled = false, endpoint = "162.159.192.1:2408"),
            WarpPayloadParser.parse(root)
        )
    }

    @Test
    fun payloadDefaultsWhenWarpAbsent() {
        assertEquals(WarpSettings(), WarpPayloadParser.parse(JSONObject("{}")))
        assertEquals(WarpSettings(), WarpPayloadParser.parse(null))
    }

    @Test
    fun malformedWarpNeverThrowsAndDefaults() {
        assertEquals(
            WarpSettings(),
            WarpPayloadParser.parse(JSONObject("""{"warp":"yes"}"""))
        )
        assertEquals(
            WarpSettings(),
            WarpPayloadParser.parse(JSONObject("""{"warp":123}"""))
        )
        assertEquals(
            WarpSettings(enabled = true, endpoint = null),
            WarpPayloadParser.parse(
                JSONObject("""{"warp":{"enabled":true,"endpoint":"https://bad"}}""")
            )
        )
    }

    @Test
    fun blankAndNullEndpointsBecomeNull() {
        assertEquals(
            WarpSettings(enabled = false, endpoint = null),
            WarpPayloadParser.parse(
                JSONObject("""{"warp":{"enabled":false,"endpoint":"   "}}""")
            )
        )
        assertEquals(
            WarpSettings(enabled = true, endpoint = null),
            WarpPayloadParser.parse(
                JSONObject("""{"warp":{"enabled":true,"endpoint":null}}""")
            )
        )
    }

    // ------------------------------------------------ trace parser

    @Test
    fun traceParserRequiresWarpOn() {
        val onBody = "fl=1f1\nip=203.0.113.7\nloc=NL\ncolo=AMS\nwarp=on\n"
        val offBody = "fl=1f1\nip=203.0.113.7\nloc=NL\ncolo=AMS\nwarp=off\n"
        assertTrue(WarpTraceParser.isWarpOn(onBody))
        assertEquals("on", WarpTraceParser.warpValue(onBody))
        assertFalse(WarpTraceParser.isWarpOn(offBody))
        assertFalse(WarpTraceParser.isWarpOn("colo=AMS\n"))
        assertFalse(WarpTraceParser.isWarpOn(null))
        assertFalse(WarpTraceParser.isWarpOn(""))
    }

    // ------------------------------------------------ HEV WARP YAML

    @Test
    fun warpHevYamlHasFixedLoopbackUpstreamAndNoCredentials() {
        val yaml = HevSocksGuard.buildHevYamlWarp(
            mtu = 1500,
            ipv4 = "10.26.26.1",
            ipv6 = "fd26:26:26::2"
        )
        assertTrue(yaml.contains("port: 1819"))
        assertTrue(yaml.contains("address: 127.0.0.1"))
        assertTrue(yaml.contains("ipv6: 'fd26:26:26::2'"))
        assertFalse(yaml.contains("username"))
        assertFalse(yaml.contains("password"))
    }

    @Test
    fun warpHevYamlOmitsIpv6WhenDisabled() {
        val yaml = HevSocksGuard.buildHevYamlWarp(1500, "10.26.26.1", null)
        assertFalse(yaml.contains("ipv6:"))
    }

    // ------------------------------------------------ SOCKS greeting probe

    @Test
    fun socksGreetingAnsweredCountsAsReady() {
        assertTrue(runFakeSocksServer(byteArrayOf(0x05, 0x00)))
    }

    @Test
    fun socksSilentListenerDoesNotCountAsReady() {
        assertFalse(runFakeSocksServer(null))
        assertFalse(runFakeSocksServer(byteArrayOf(0x04, 0x00)))
    }

    // NOTE (sandbox): Java IPv4 loopback is broken here — a connection
    // to 127.0.0.1 does not reach the local ServerSocket (the probe
    // reads foreign bytes instead), while ::1 works. The greeting logic
    // under test is host-agnostic, so the fake server binds ::1.
    // Production still probes Aether on 127.0.0.1:1819; the device
    // checklist covers that path.
    private fun runFakeSocksServer(response: ByteArray?): Boolean {
        val server = ServerSocket(0, 50, InetAddress.getByName("::1"))
        try {
            val port = server.localPort
            val responder = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val request = ByteArray(3)
                        var read = 0
                        val input = socket.getInputStream()
                        while (read < 3) {
                            val n = input.read(request, read, 3 - read)
                            if (n < 0) break
                            read += n
                        }
                        if (read == 3 && response != null) {
                            socket.getOutputStream().write(response)
                            socket.getOutputStream().flush()
                        }
                        Thread.sleep(50L)
                    }
                }
            }
            val answered = WarpSocksProbe.answersSocksGreeting(
                host = "::1",
                port = port,
                connectTimeoutMs = 1000,
                readTimeoutMs = 1000
            )
            responder.join(2_000L)
            return answered
        } finally {
            runCatching { server.close() }
        }
    }
}
