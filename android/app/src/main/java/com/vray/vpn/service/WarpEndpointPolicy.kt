package com.vray.vpn.service

/**
 * One concrete way to start Aether: [peer] is a mapped MASQUE
 * "host:port" to pass as --peer, or null to let Aether run its own
 * endpoint scan. [transport] is "h3" (MASQUE/QUIC, default) or
 * "h2" (MASQUE over HTTP/2, --h2).
 */
data class WarpAttempt(
    val peer: String?,
    val transport: String
)

/**
 * Pure endpoint rule shared by the panel-suggested endpoint and the
 * on-device last-good value. Mirrors the backend validator described
 * in the brief: optional host[:port] — hostname, IPv4, or [IPv6] —
 * optional port 1..65535, trimmed, max 255 chars. Anything else
 * (scheme, garbage, blank, over-long) is rejected, never fatal.
 */
object WarpEndpointPolicy {

    const val MAX_ENDPOINT_CHARS = 255
    const val DEFAULT_MASQUE_SNI = "consumer-masque.cloudflareclient.com"
    const val MASQUE_PORT = 443
    const val MASQUE_ALT_PORT = 4500
    const val TRANSPORT_H3 = "h3"
    const val TRANSPORT_H2 = "h2"

    /** Optional TLS name, independent of the endpoint address and port. */
    fun normalizeMasqueSni(raw: String?): String? {
        val name = raw?.trim() ?: return null
        if ('.' !in name || !isValidHost(name)) return null
        if (name.substringAfterLast('.').none { it in 'a'..'z' || it in 'A'..'Z' }) return null
        return name.lowercase()
    }

    fun validate(raw: String?): String? {
        val value = raw?.trim() ?: return null
        if (value.isEmpty() || value.length > MAX_ENDPOINT_CHARS) return null
        if (value.any { it.isWhitespace() || it == '/' || it == '?' || it == '#' || it == '@' || it == '_' }) {
            return null
        }
        if (value.contains("://")) return null

        if (value.startsWith("[")) {
            val close = value.indexOf(']')
            if (close <= 1) return null
            val inside = value.substring(1, close)
            if (!isValidIpv6Literal(inside)) return null
            val rest = value.substring(close + 1)
            if (rest.isEmpty()) return value
            if (!rest.startsWith(":") || rest.length == 1) return null
            val port = rest.substring(1).toIntOrNull() ?: return null
            return if (port in 1..65535) value else null
        }
        if (value.contains('[') || value.contains(']')) return null

        val colonCount = value.count { it == ':' }
        if (colonCount > 1) return null // unbracketed IPv6 must be rejected
        val host = if (colonCount == 1) value.substringBefore(':') else value
        val portText = if (colonCount == 1) value.substringAfter(':') else null
        if (host.isEmpty()) return null
        if (portText != null) {
            if (portText.isEmpty() || !portText.all { it.isDigit() }) return null
            val port = portText.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        }
        if (!isValidHost(host)) return null
        return value
    }

    /**
     * Maps a validated suggested/cached endpoint to the MASQUE peer to
     * hand to Aether. The backend payload carries no protocol field and
     * the app's v1 transport is MASQUE (port 443; 4500 also kept — see
     * Aether v1.5.0 notes). A WireGuard-port suggestion such as
     * 162.159.192.1:2408 therefore keeps its host and normalises to the
     * MASQUE port. The endpoint is a suggestion, never a pin: callers
     * move on when validation/traffic fails.
     */
    fun masquePeer(raw: String?): String? {
        val validated = validate(raw) ?: return null
        val (host, port) = splitHostPort(validated)
        val effectivePort = when (port) {
            null, MASQUE_PORT -> MASQUE_PORT
            MASQUE_ALT_PORT -> MASQUE_ALT_PORT
            else -> MASQUE_PORT
        }
        return formatHostPort(host, effectivePort)
    }

    /**
     * Locked order: suggested -> cached last-good -> Aether scan, for
     * the preferred transport first (the transport that last worked on
     * this device, else h3), then the other transport. Invalid rotten
     * values are dropped here, not retried forever. Duplicates removed.
     */
    fun buildAttempts(
        suggestedRaw: String?,
        lastGoodRaw: String?,
        lastGoodTransport: String?
    ): List<WarpAttempt> {
        val peers = listOfNotNull(masquePeer(suggestedRaw), masquePeer(lastGoodRaw)).distinct()
        val preferred = if (lastGoodTransport == TRANSPORT_H2) TRANSPORT_H2 else TRANSPORT_H3
        val other = if (preferred == TRANSPORT_H2) TRANSPORT_H3 else TRANSPORT_H2
        val attempts = mutableListOf<WarpAttempt>()
        for (transport in listOf(preferred, other)) {
            peers.forEach { attempts += WarpAttempt(peer = it, transport = transport) }
            attempts += WarpAttempt(peer = null, transport = transport)
        }
        return attempts
    }

    private fun splitHostPort(validated: String): Pair<String, Int?> {
        if (validated.startsWith("[")) {
            val close = validated.indexOf(']')
            val host = validated.substring(1, close)
            val rest = validated.substring(close + 1)
            val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() else null
            return host to port
        }
        val colon = validated.indexOf(':')
        return if (colon < 0) {
            validated to null
        } else {
            validated.substring(0, colon) to validated.substring(colon + 1).toIntOrNull()
        }
    }

    private fun formatHostPort(host: String, port: Int): String =
        if (host.contains(':')) "[$host]:$port" else "$host:$port"

    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.all { it.isDigit() || it == '.' }) {
            // Digits-and-dots only: must be a real IPv4 quad, so that
            // e.g. 162.159.999.1 is rejected instead of passing as a
            // "hostname".
            val parts = host.split('.')
            if (parts.size != 4) return false
            return parts.all { part ->
                part.isNotEmpty() && part.all { it.isDigit() } &&
                    (part.toIntOrNull() ?: -1) in 0..255
            }
        }
        if (host.startsWith('.') || host.endsWith('.') ||
            host.startsWith('-') || host.endsWith('-')
        ) {
            return false
        }
        return host.split('.').all { label ->
            label.length in 1..63 &&
                !label.startsWith('-') && !label.endsWith('-') &&
                label.all {
                    it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-'
                }
        }
    }

    private fun isValidIpv6Literal(value: String): Boolean {
        if (!value.contains(':')) return false
        if (value.contains(":::")) return false
        if (!value.all {
                it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
            }) {
            return false
        }
        if (value.startsWith(":") && !value.startsWith("::")) return false
        if (value.endsWith(":") && !value.endsWith("::")) return false
        if (value.count { it == ':' } > 7 && !value.contains("::")) return false
        return true
    }
}

/** Parser for https://www.cloudflare.com/cdn-cgi/trace bodies. */
object WarpTraceParser {

    fun warpValue(body: String?): String? {
        if (body.isNullOrBlank()) return null
        for (line in body.lineSequence()) {
            val parts = line.trim().split('=', limit = 2)
            if (parts.size == 2 && parts[0].trim().equals("warp", ignoreCase = true)) {
                return parts[1].trim().lowercase()
            }
        }
        return null
    }

    fun isWarpOn(body: String?): Boolean = warpValue(body) == "on"
}
