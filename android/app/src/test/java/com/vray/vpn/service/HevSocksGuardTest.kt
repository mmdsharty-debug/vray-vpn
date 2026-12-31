package com.vray.vpn.service

import com.vray.vpn.core.XrayConfigConverter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Per-session loopback SOCKS port + credentials for the hev fast path. */
class HevSocksGuardTest {

    private val params = HevSocksParams(port = 43210, username = "user1", password = "pass1")

    private fun realHevConfig(): String = XrayConfigConverter.toHevXrayJson(
        "vless://11111111-2222-3333-4444-555555555555@198.51.100.7:443" +
            "?type=tcp&security=tls&sni=example.com#t",
        "uri"
    )

    @Test
    fun patchesPortAndSwitchesInboundToPasswordAuth() {
        val patched = JSONObject(HevSocksGuard.applyToXrayConfig(realHevConfig(), params))
        val inbound = patched.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("socks", inbound.getString("tag"))
        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(43210, inbound.getInt("port"))
        val settings = inbound.getJSONObject("settings")
        assertEquals("password", settings.getString("auth"))
        val account = settings.getJSONArray("accounts").getJSONObject(0)
        assertEquals("user1", account.getString("user"))
        assertEquals("pass1", account.getString("pass"))
        // UDP relay must stay on: hev forwards UDP through the same inbound.
        assertTrue(settings.getBoolean("udp"))
    }

    @Test
    fun keepsOutboundsAndRoutingUntouched() {
        val before = JSONObject(realHevConfig())
        val after = JSONObject(HevSocksGuard.applyToXrayConfig(realHevConfig(), params))
        // Structural equality ignoring key order (org.json objects are
        // hash-ordered, so a string comparison could be flaky).
        // NOTE (A-S1): the original used JSONObject.similar(), which does
        // not exist in Android's bundled org.json — in unit tests the
        // android.jar classes shadow the real org.json:json dependency —
        // so this compares canonical forms instead. Same intent.
        assertEquals(canonical(before.getJSONArray("outbounds")), canonical(after.getJSONArray("outbounds")))
        assertEquals(canonical(before.getJSONObject("routing")), canonical(after.getJSONObject("routing")))
    }

    /** Canonical form of a JSON value: object keys sorted, so two
     *  structurally equal values compare equal regardless of key order. */
    private fun canonical(value: Any?): String {
        return when {
            value == null || value === JSONObject.NULL -> "null"
            value is JSONObject -> value.keys().asSequence().sorted()
                .joinToString(",", "{", "}") { k -> JSONObject.quote(k) + ":" + canonical(value.opt(k)) }
            value is JSONArray -> (0 until value.length())
                .joinToString(",", "[", "]") { canonical(value.opt(it)) }
            value is String -> JSONObject.quote(value)
            else -> value.toString()
        }
    }

    @Test
    fun failsLoudlyWhenThereIsNoSocksInbound() {
        val noSocks = """{"inbounds":[{"tag":"tun","protocol":"tun","port":0}]}"""
        try {
            HevSocksGuard.applyToXrayConfig(noSocks, params)
            fail("expected IllegalStateException")
        } catch (_: IllegalStateException) {
            // expected: the caller falls back to the classic TUN path
        }
    }

    @Test
    fun yamlCarriesSessionPortAndCredentials() {
        val yaml = HevSocksGuard.buildHevYaml(1500, "10.26.26.1", null, params)
        assertTrue(yaml.contains("port: 43210"))
        assertTrue(yaml.contains("username: 'user1'"))
        assertTrue(yaml.contains("password: 'pass1'"))
        assertTrue(yaml.contains("address: 127.0.0.1"))
        assertTrue(yaml.contains("mtu: 1500"))
        assertFalse(yaml.contains("ipv6"))
        assertFalse(yaml.contains("10808"))
    }

    @Test
    fun yamlAddsIpv6OnlyWhenRequested() {
        val yaml = HevSocksGuard.buildHevYaml(1500, "10.26.26.1", "fd26:26:26::2", params)
        assertTrue(yaml.contains("ipv6: 'fd26:26:26::2'"))
    }

    @Test
    fun newParamsAreRandomPerCallAndPortIsValidated() {
        val a = HevSocksGuard.newParams { 40000 }
        val b = HevSocksGuard.newParams { 40000 }
        assertEquals(40000, a.port)
        assertEquals(32, a.username.length)
        assertEquals(32, a.password.length)
        assertNotEquals(a.username, b.username)
        assertNotEquals(a.password, b.password)
        assertNotEquals(a.username, a.password)
        // A bogus port from the picker falls back to the legacy default.
        assertEquals(HevSocksGuard.DEFAULT_PORT, HevSocksGuard.newParams { 80 }.port)
    }
}
