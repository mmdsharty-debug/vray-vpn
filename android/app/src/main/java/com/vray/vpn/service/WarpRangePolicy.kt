package com.vray.vpn.service

/**
 * Strict IPv4 WARP scan-range policy.
 *
 * The validation rules and bogon blocks mirror backend validation.
 * Candidate peers are always numeric IPv4 addresses.
 */
class WarpRangePolicy private constructor(
    private val entries: List<Entry>,
    val totalIps: Long
) {
    companion object {
        const val MAX_RANGE_RAW_CHARS = 512
        const val MAX_RANGE_ENTRIES = 8
        const val MIN_IPV4_CIDR_PREFIX = 22
        const val MAX_START_END_SPAN = 1024
        const val MAX_TOTAL_RANGE_IPS = 4096
        const val MAX_CANDIDATES = 64

        const val MASQUE_PORT = 443
        const val MASQUE_ALT_PORT = 4500

        private data class Bogon(val first: Long, val last: Long)

        private val BOGONS = listOf(
            Bogon(0x00000000L, 0x00FFFFFFL),
            Bogon(0x0A000000L, 0x0AFFFFFFL),
            Bogon(0x64400000L, 0x647FFFFFL),
            Bogon(0x7F000000L, 0x7FFFFFFFL),
            Bogon(0xA9FE0000L, 0xA9FEFFFFL),
            Bogon(0xAC100000L, 0xAC1FFFFFL),
            Bogon(0xC0000000L, 0xC00000FFL),
            Bogon(0xC0000200L, 0xC00002FFL),
            Bogon(0xC0586300L, 0xC05863FFL),
            Bogon(0xC0A80000L, 0xC0A8FFFFL),
            Bogon(0xC6120000L, 0xC613FFFFL),
            Bogon(0xC6336400L, 0xC63364FFL),
            Bogon(0xCB007100L, 0xCB0071FFL),
            Bogon(0xE0000000L, 0xEFFFFFFFL),
            Bogon(0xF0000000L, 0xFFFFFFFFL),
            Bogon(0xFFFFFFFFL, 0xFFFFFFFFL)
        )

        private data class ParsedEntry(
            val first: Long,
            val last: Long,
            val port: Int
        )

        /**
         * Parses a range into a canonical policy.
         *
         * Returns null for invalid or empty input.
         * Separators: comma, newline and whitespace.
         */
        fun parse(raw: String?): WarpRangePolicy? {
            if (raw == null || raw.isEmpty() ||
                raw.length > MAX_RANGE_RAW_CHARS
            ) return null

            val tokens = raw.split(Regex("[,\\s]+"))
                .filter { it.isNotEmpty() }

            if (tokens.isEmpty() || tokens.size > MAX_RANGE_ENTRIES) {
                return null
            }

            val parsed = mutableListOf<ParsedEntry>()
            var total = 0L

            for (token in tokens) {
                if (token.length > 1024) return null

                val portSplit = splitPort(token) ?: return null
                val address = portSplit.first
                val port = portSplit.second

                val range = when {
                    address.contains('/') -> parseCidr(address, port)
                    address.contains('-') -> parseStartEnd(address, port)
                    else -> {
                        val ip = parseIpv4(address) ?: return null
                        ParsedEntry(ip, ip, port)
                    }
                } ?: return null

                if (overlapsBogon(range.first, range.last)) {
                    return null
                }

                val count = range.last - range.first + 1L
                if (count <= 0L || count > MAX_START_END_SPAN) {
                    return null
                }

                total += count
                if (total > MAX_TOTAL_RANGE_IPS) return null

                parsed += range
            }

            return WarpRangePolicy(
            parsed.map { Entry(it.first, it.last, it.port) },
            total
        )
        }

        private fun splitPort(token: String): Pair<String, Int>? {
            if (token.count { it == ':' } > 1) return null

            val colon = token.lastIndexOf(':')
            if (colon < 0) return token to MASQUE_PORT

            val address = token.substring(0, colon)
            val portText = token.substring(colon + 1)

            if (address.isEmpty() || portText.isEmpty() ||
                !portText.all { it in '0'..'9' }
            ) return null

            val port = portText.toIntOrNull() ?: return null
            if (port != MASQUE_PORT && port != MASQUE_ALT_PORT) {
                return null
            }

            return address to port
        }

        private fun parseCidr(
            raw: String,
            port: Int
        ): ParsedEntry? {
            val parts = raw.split('/')
            if (parts.size != 2) return null

            val ip = parseIpv4(parts[0]) ?: return null
            if (parts[1].isEmpty() ||
                !parts[1].all { it in '0'..'9' }
            ) return null

            val prefix = parts[1].toIntOrNull() ?: return null
            if (prefix !in MIN_IPV4_CIDR_PREFIX..32) return null

            val hostBits = 32 - prefix
            val blockSize = 1L shl hostBits
            val mask = 0xFFFFFFFFL xor (blockSize - 1L)
            val first = ip and mask
            val last = first + blockSize - 1L

            return ParsedEntry(first, last, port)
        }

        private fun parseStartEnd(
            raw: String,
            port: Int
        ): ParsedEntry? {
            val parts = raw.split('-')
            if (parts.size != 2) return null

            val first = parseIpv4(parts[0]) ?: return null
            val last = parseIpv4(parts[1]) ?: return null

            if (first > last) return null
            if (last - first + 1L > MAX_START_END_SPAN) return null

            return ParsedEntry(first, last, port)
        }

        private fun parseIpv4(raw: String): Long? {
            val parts = raw.split('.')
            if (parts.size != 4) return null

            var result = 0L

            for (part in parts) {
                if (part.isEmpty() ||
                    !part.all { it in '0'..'9' }
                ) return null

                val octet = part.toIntOrNull() ?: return null
                if (octet !in 0..255) return null

                result = (result shl 8) or octet.toLong()
            }

            return result
        }

        private fun overlapsBogon(first: Long, last: Long): Boolean =
            BOGONS.any { first <= it.last && last >= it.first }

        private fun ipv4(value: Long): String =
            "${(value shr 24) and 255}." +
                "${(value shr 16) and 255}." +
                "${(value shr 8) and 255}." +
                "${value and 255}"
    }

    private data class Entry(
        val first: Long,
        val last: Long,
        val port: Int
    )


    /**
     * True only when the numeric IPv4 peer belongs to a configured
     * range and uses that entry's configured MASQUE port.
     */
    fun containsPeer(peer: String): Boolean {
        val split = peer.split(':')
        if (split.size != 2) return false

        val ip = parseIpv4(split[0]) ?: return false
        val port = split[1].toIntOrNull() ?: return false

        if (port != MASQUE_PORT && port != MASQUE_ALT_PORT) {
            return false
        }

        return entries.any {
            port == it.port && ip in it.first..it.last
        }
    }

    /**
     * Returns deterministic, evenly distributed candidate peers.
     *
     * The returned strings are numeric IPv4 host:port values suitable
     * for Aether's --peer argument.
     */
    fun sampleCandidates(
        maxCandidates: Int = MAX_CANDIDATES
    ): List<String> {
        if (maxCandidates <= 0) return emptyList()

        val limit = minOf(maxCandidates, MAX_CANDIDATES, totalIps.toInt())
        if (limit <= 0) return emptyList()

        val result = LinkedHashSet<String>()

        for (i in 0 until limit) {
            val offset = if (limit == 1) {
                0L
            } else {
                (i.toLong() * (totalIps - 1L)) / (limit - 1L)
            }

            var remaining = offset

            for (entry in entries) {
                val size = entry.last - entry.first + 1L

                if (remaining < size) {
                    val address = ipv4(entry.first + remaining)
                    result += "$address:${entry.port}"
                    break
                }

                remaining -= size
            }
        }

        return result.toList()
    }
}
