package com.vray.vpn.service

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Stage-one WARP range scanner.
 *
 * This is only a candidate-ranking stage. A successful pre-probe is
 * never treated as proof that a working WARP tunnel exists.
 */
object WarpRangeScanner {

    const val CONNECT_TIMEOUT_MS = 1_200
    const val MAX_CONCURRENCY = 8
    const val MAX_INITIAL_CANDIDATES = 64
    const val REPROBE_TOP_K = 8
    const val DEFAULT_STAGE_BUDGET_MS = 12_000L

    data class Candidate(
        val peer: String,
        val transport: String,
        val elapsedMs: Long
    )

    /**
     * Scans one transport.
     *
     * The supplied budget includes both initial probes and top-eight
     * re-probes.
     */
    fun scan(
        policy: WarpRangePolicy,
        transport: String,
        budgetMs: Long = DEFAULT_STAGE_BUDGET_MS,
        masqueSni: String? = null
    ): List<Candidate> {
        if (transport != WarpEndpointPolicy.TRANSPORT_H3 &&
            transport != WarpEndpointPolicy.TRANSPORT_H2
        ) return emptyList()

        if (budgetMs <= 0L) return emptyList()

        val candidates = policy.sampleCandidates(
            MAX_INITIAL_CANDIDATES
        )

        if (candidates.isEmpty()) return emptyList()

        val serverName = WarpEndpointPolicy.normalizeMasqueSni(masqueSni)
            ?: WarpEndpointPolicy.DEFAULT_MASQUE_SNI
        val deadline = System.nanoTime() +
            TimeUnit.MILLISECONDS.toNanos(budgetMs)

        val executor = Executors.newFixedThreadPool(MAX_CONCURRENCY)

        try {
            val initial = runBatch(
                executor = executor,
                peers = candidates,
                transport = transport,
                serverName = serverName,
                deadlineNanos = deadline
            )

            val top = initial
                .sortedBy { it.elapsedMs }
                .take(REPROBE_TOP_K)

            if (top.isEmpty()) return emptyList()

            val reprobed = runBatch(
                executor = executor,
                peers = top.map { it.peer },
                transport = transport,
                serverName = serverName,
                deadlineNanos = deadline
            )

            return reprobed
                .sortedBy { it.elapsedMs }
                .take(REPROBE_TOP_K)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun runBatch(
        executor: java.util.concurrent.ExecutorService,
        peers: List<String>,
        transport: String,
        serverName: String,
        deadlineNanos: Long
    ): List<Candidate> {
        val completion = ExecutorCompletionService<Candidate?>(
            executor
        )

        peers.forEach { peer ->
            completion.submit {
                val started = System.nanoTime()

                val success = when (transport) {
                    WarpEndpointPolicy.TRANSPORT_H3 ->
                        probeQuicVersionNegotiation(peer)

                    WarpEndpointPolicy.TRANSPORT_H2 ->
                        probeTlsClientHello(peer, serverName)

                    else -> false
                }

                if (!success) {
                    null
                } else {
                    val elapsed = (
                        (System.nanoTime() - started) / 1_000_000L
                    ).coerceAtLeast(1L)

                    Candidate(
                        peer = peer,
                        transport = transport,
                        elapsedMs = elapsed
                    )
                }
            }
        }

        val results = mutableListOf<Candidate>()

        repeat(peers.size) {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0L) return@repeat

            val future = completion.poll(
                remaining,
                TimeUnit.NANOSECONDS
            ) ?: return@repeat

            runCatching {
                future.get()
            }.getOrNull()?.let { candidate ->
                results += candidate
            }
        }

        return results
    }

    /**
     * Sends an unsupported-version QUIC long-header packet and accepts
     * only a structurally valid Version Negotiation response whose
     * connection IDs match the request.
     */
    private fun probeQuicVersionNegotiation(peer: String): Boolean {
        val parsed = splitPeer(peer) ?: return false
        val host = parsed.first
        val port = parsed.second

        return try {
            val random = SecureRandom()
            val dcid = ByteArray(8).also(random::nextBytes)
            val scid = ByteArray(8).also(random::nextBytes)

            val packet = ByteArray(1200)
            var offset = 0

            packet[offset++] = 0xC0.toByte()

            // Unsupported QUIC version, provoking Version Negotiation.
            packet[offset++] = 0xFA.toByte()
            packet[offset++] = 0xCE.toByte()
            packet[offset++] = 0xB0.toByte()
            packet[offset++] = 0x0C.toByte()

            packet[offset++] = dcid.size.toByte()
            dcid.copyInto(packet, offset)
            offset += dcid.size

            packet[offset++] = scid.size.toByte()
            scid.copyInto(packet, offset)
            offset += scid.size

            val padding = ByteArray(packet.size - offset)
            random.nextBytes(padding)
            padding.copyInto(packet, offset)

            DatagramSocket().use { socket ->
                socket.soTimeout = CONNECT_TIMEOUT_MS
                socket.connect(InetSocketAddress(host, port))

                socket.send(
                    DatagramPacket(packet, packet.size)
                )

                val response = ByteArray(1500)
                val datagram = DatagramPacket(
                    response,
                    response.size
                )

                socket.receive(datagram)

                validateVersionNegotiation(
                    response,
                    datagram.length,
                    dcid,
                    scid
                )
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun validateVersionNegotiation(
        packet: ByteArray,
        length: Int,
        dcid: ByteArray,
        scid: ByteArray
    ): Boolean {
        if (length < 7 + dcid.size + scid.size + 4) return false

        val first = packet[0].toInt() and 0xFF

        // Long header and fixed bit.
        if ((first and 0x80) == 0) return false

        val version =
            ((packet[1].toInt() and 0xFF) shl 24) or
            ((packet[2].toInt() and 0xFF) shl 16) or
            ((packet[3].toInt() and 0xFF) shl 8) or
            (packet[4].toInt() and 0xFF)

        if (version != 0) return false

        var offset = 5

        val responseDcidLength = packet[offset++].toInt() and 0xFF
        if (responseDcidLength != scid.size) return false
        if (offset + responseDcidLength > length) return false

        for (i in scid.indices) {
            if (packet[offset + i] != scid[i]) return false
        }
        offset += responseDcidLength

        if (offset >= length) return false

        val responseScidLength = packet[offset++].toInt() and 0xFF
        if (responseScidLength != dcid.size) return false
        if (offset + responseScidLength > length) return false

        for (i in dcid.indices) {
            if (packet[offset + i] != dcid[i]) return false
        }
        offset += responseScidLength

        val versionsLength = length - offset

        if (versionsLength < 4 || versionsLength % 4 != 0) {
            return false
        }

        var foundSupportedVersion = false

        while (offset + 4 <= length) {
            val supported =
                ((packet[offset].toInt() and 0xFF) shl 24) or
                ((packet[offset + 1].toInt() and 0xFF) shl 16) or
                ((packet[offset + 2].toInt() and 0xFF) shl 8) or
                (packet[offset + 3].toInt() and 0xFF)

            if (supported != 0) foundSupportedVersion = true
            offset += 4
        }

        return foundSupportedVersion
    }

    /**
     * Sends a real TLS ClientHello carrying the session’s MASQUE SNI
     * and h2 ALPN. A ServerHello is required for a successful probe.
     */
    private fun probeTlsClientHello(peer: String, serverName: String): Boolean {
        val parsed = splitPeer(peer) ?: return false
        val host = parsed.first
        val port = parsed.second

        return try {
            Socket().use { socket ->
                socket.connect(
                    InetSocketAddress(host, port),
                    CONNECT_TIMEOUT_MS
                )
                socket.soTimeout = CONNECT_TIMEOUT_MS

                val hello = buildClientHello(serverName)
                socket.getOutputStream().write(hello)
                socket.getOutputStream().flush()

                val input = socket.getInputStream()

                val contentType = input.read()
                val majorVersion = input.read()
                val minorVersion = input.read()
                val lengthHigh = input.read()
                val lengthLow = input.read()

                if (contentType != 22 ||
                    majorVersion != 3 ||
                    minorVersion !in 1..4 ||
                    lengthHigh < 0 ||
                    lengthLow < 0
                ) {
                    return false
                }

                // First TLS handshake message must be ServerHello.
                input.read() == 2
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildClientHello(host: String): ByteArray {
        val extensions = ByteArrayOutputStream()

        // SNI extension.
        val hostname = host.toByteArray(Charsets.US_ASCII)
        val serverName = ByteArrayOutputStream().apply {
            write(0)
            writeU16(hostname.size)
            write(hostname)
        }.toByteArray()

        val serverNameList = ByteArrayOutputStream().apply {
            writeU16(serverName.size)
            write(serverName)
        }.toByteArray()

        extensions.writeExtension(0, serverNameList)

        // ALPN: h2.
        extensions.writeExtension(
            16,
            byteArrayOf(0, 3, 2, 'h'.code.toByte(), '2'.code.toByte())
        )

        // Supported versions: TLS 1.3 and TLS 1.2.
        extensions.writeExtension(
            43,
            byteArrayOf(2, 3, 4, 3, 3)
        )

        // Supported groups: X25519 and secp256r1.
        extensions.writeExtension(
            10,
            byteArrayOf(0, 4, 0, 29, 0, 23)
        )

        // Signature algorithms.
        extensions.writeExtension(
            13,
            byteArrayOf(0, 6, 8, 4, 4, 3, 8, 7)
        )

        val ext = extensions.toByteArray()
        val random = ByteArray(32).also {
            SecureRandom().nextBytes(it)
        }

        val body = ByteArrayOutputStream().apply {
            write(byteArrayOf(3, 3))
            write(random)

            // Empty legacy session ID.
            write(0)

            // Cipher suites.
            writeU16(8)
            write(byteArrayOf(
                0x13, 0x01,
                0x13, 0x02,
                0x13, 0x03,
                0xC0.toByte(), 0x2F
            ))

            // Null compression.
            write(1)
            write(0)

            writeU16(ext.size)
            write(ext)
        }.toByteArray()

        val handshake = ByteArrayOutputStream().apply {
            write(1)
            writeU24(body.size)
            write(body)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(22)
            write(3)
            write(1)
            writeU16(handshake.size)
            write(handshake)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeU16(value: Int) {
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeU24(value: Int) {
        write((value ushr 16) and 0xFF)
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeExtension(
        type: Int,
        data: ByteArray
    ) {
        writeU16(type)
        writeU16(data.size)
        write(data)
    }

    private fun splitPeer(peer: String): Pair<String, Int>? {
        val colon = peer.lastIndexOf(':')
        if (colon <= 0) return null

        val host = peer.substring(0, colon)
        val port = peer.substring(colon + 1).toIntOrNull()
            ?: return null

        if (port != WarpRangePolicy.MASQUE_PORT &&
            port != WarpRangePolicy.MASQUE_ALT_PORT
        ) return null

        if (host.split('.').size != 4) return null

        return host to port
    }
}
