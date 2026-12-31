package com.vray.vpn.service

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom

/**
 * Per-session parameters of the loopback SOCKS5 hop between
 * hev-socks5-tunnel and the Xray core.
 *
 * Why this exists: the fast path used a FIXED, UNAUTHENTICATED
 * 127.0.0.1:10808 SOCKS inbound. Any app on the phone (no permission
 * needed, loopback is always reachable) could
 *  - use it as a free proxy into the user's VPN exit, and
 *  - probe that port to detect that a V2Ray-style VPN is running, which
 *    is a well-known de-anonymisation vector.
 * Now every tunnel session gets a random free port and a random
 * username/password that only hev and the core know.
 */
data class HevSocksParams(
    val port: Int,
    val username: String,
    val password: String
)

/** Pure JVM helper (org.json only) so it can be unit-tested without Android. */
object HevSocksGuard {

    /** Placeholder port baked into the stored hev configs; replaced per session. */
    const val DEFAULT_PORT = 10808

    /** Aether's fixed unauthenticated SOCKS5 listener (loopback only). */
    const val WARP_PORT = 1819

    private const val SOCKS_INBOUND_TAG = "socks"
    private const val CREDENTIAL_BYTES = 16

    private val secureRandom = SecureRandom()

    /**
     * Fresh parameters. [portPicker] is injectable for tests; the default
     * asks the OS for a free loopback port and falls back to
     * [DEFAULT_PORT] if that is impossible.
     */
    fun newParams(portPicker: () -> Int = { pickFreeLoopbackPort() }): HevSocksParams =
        HevSocksParams(
            port = portPicker().takeIf { it in 1024..65535 } ?: DEFAULT_PORT,
            username = randomHex(CREDENTIAL_BYTES),
            password = randomHex(CREDENTIAL_BYTES)
        )

    /**
     * Rewrites the "socks" inbound of an hev-variant Xray config to the
     * session's port and password authentication.
     *
     * @throws IllegalStateException when the config has no socks inbound.
     */
    fun applyToXrayConfig(configJson: String, params: HevSocksParams): String {
        val root = JSONObject(configJson)
        val inbounds = root.optJSONArray("inbounds")
            ?: throw IllegalStateException("hev config has no inbounds")
        var patched = false
        for (i in 0 until inbounds.length()) {
            val inbound = inbounds.optJSONObject(i) ?: continue
            if (inbound.optString("tag") != SOCKS_INBOUND_TAG) continue
            inbound.put("listen", "127.0.0.1")
            inbound.put("port", params.port)
            val settings = inbound.optJSONObject("settings")
                ?: JSONObject().also { inbound.put("settings", it) }
            settings.put("auth", "password")
            settings.put(
                "accounts",
                JSONArray().put(
                    JSONObject()
                        .put("user", params.username)
                        .put("pass", params.password)
                )
            )
            patched = true
        }
        if (!patched) throw IllegalStateException("hev config has no socks inbound")
        return root.toString()
    }

    /**
     * hev-socks5-tunnel YAML for this session. [ipv6] is the tunnel-side
     * IPv6 address, or null to leave IPv6 unconfigured.
     */
    fun buildHevYaml(
        mtu: Int,
        ipv4: String,
        ipv6: String?,
        params: HevSocksParams
    ): String = buildString {
        append("tunnel:\n")
        append("  mtu: ").append(mtu).append('\n')
        append("  ipv4: ").append(ipv4).append('\n')
        if (ipv6 != null) append("  ipv6: '").append(ipv6).append("'\n")
        append("socks5:\n")
        append("  port: ").append(params.port).append('\n')
        append("  address: 127.0.0.1\n")
        append("  udp: 'udp'\n")
        append("  username: '").append(params.username).append("'\n")
        append("  password: '").append(params.password).append("'\n")
        append("misc:\n")
        append("  tcp-read-write-timeout: 300000\n")
        append("  udp-read-write-timeout: 60000\n")
        append("  log-level: warn\n")
    }

    /**
     * hev-socks5-tunnel YAML for a WARP session: upstream is Aether's
     * unauthenticated loopback SOCKS5. Deliberately NO username/password
     * lines — Aether has no SOCKS authentication, and the per-session
     * Xray credentials must never be reused here.
     */
    fun buildHevYamlWarp(
        mtu: Int,
        ipv4: String,
        ipv6: String?
    ): String = buildString {
        append("tunnel:\n")
        append("  mtu: ").append(mtu).append('\n')
        append("  ipv4: ").append(ipv4).append('\n')
        if (ipv6 != null) append("  ipv6: '").append(ipv6).append("'\n")
        append("socks5:\n")
        append("  port: ").append(WARP_PORT).append('\n')
        append("  address: 127.0.0.1\n")
        append("  udp: 'udp'\n")
        append("misc:\n")
        append("  tcp-read-write-timeout: 300000\n")
        append("  udp-read-write-timeout: 60000\n")
        append("  log-level: warn\n")
    }

    private fun pickFreeLoopbackPort(): Int = runCatching {
        ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    }.getOrDefault(DEFAULT_PORT)

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(byteCount * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }
}
