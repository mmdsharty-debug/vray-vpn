package com.vray.vpn.service

import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL

/** SOCKS5 greeting probe: a listener that merely accepts into its
 *  backlog (bound before the tunnel is up) must NOT count as ready. */
object WarpSocksProbe {

    fun answersSocksGreeting(
        host: String,
        port: Int,
        connectTimeoutMs: Int = 500,
        readTimeoutMs: Int = 500
    ): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val out = socket.getOutputStream()
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val input = socket.getInputStream()
            val version = input.read()
            val method = input.read()
            // Aether has no SOCKS authentication: it must select 0x00.
            version == 0x05 && method == 0x00
        }
    } catch (_: Throwable) {
        false
    }
}

/** Real data-plane check through the Aether SOCKS (no Xray core). */
object WarpTraceProbe {

    data class Result(val warpOn: Boolean, val elapsedMs: Long)

    fun fetch(timeoutMs: Int = 8_000): Result {
        val startedNanos = System.nanoTime()
        fun elapsedMs(): Long =
            ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(1L)
        try {
            val socksProxy = Proxy(
                Proxy.Type.SOCKS,
                InetSocketAddress("127.0.0.1", HevSocksGuard.WARP_PORT)
            )
            val connection = (URL("https://www.cloudflare.com/cdn-cgi/trace")
                .openConnection(socksProxy) as? HttpURLConnection)
                ?: return Result(warpOn = false, elapsedMs = elapsedMs())
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", "VrayVPN/WARP-verify")
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    return Result(warpOn = false, elapsedMs = elapsedMs())
                }
                val body = connection.inputStream.bufferedReader().use { reader ->
                    val sb = StringBuilder()
                    val buffer = CharArray(1024)
                    var total = 0
                    var read = reader.read(buffer)
                    while (read > 0 && total < 8192) {
                        val take = minOf(read, 8192 - total)
                        sb.append(buffer, 0, take)
                        total += take
                        read = reader.read(buffer)
                    }
                    sb.toString()
                }
                return Result(warpOn = WarpTraceParser.isWarpOn(body), elapsedMs = elapsedMs())
            } finally {
                connection.disconnect()
            }
        } catch (_: Throwable) {
            return Result(warpOn = false, elapsedMs = elapsedMs())
        }
    }
}
