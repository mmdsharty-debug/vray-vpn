package com.vray.vpn.service

import java.io.InputStream

/**
 * Android 12+ ApplicationExitInfo native traces use debuggerd/proto/tombstone.proto.
 * Read only the signal and basename of known libraries on the faulting thread.
 * Never print, persist or transmit paths, memory, messages, addresses or symbols.
 */
internal object NativeExitDetails {
    private const val MAX = 2 * 1024 * 1024
    private val libraries = setOf("libgojni.so", "libv2ray.so", "libhev-socks5-tunnel.so",
        "libsecret_vault.so", "libc.so", "libart.so", "libandroid_runtime.so", "libhwui.so",
        "libGLES_mali.so", "libEGL.so", "libwebviewchromium.so", "libmonochrome.so", "libc++_shared.so")
    private val signals = mapOf(4 to "SIGILL", 5 to "SIGTRAP", 6 to "SIGABRT", 7 to "SIGBUS",
        8 to "SIGFPE", 9 to "SIGKILL", 11 to "SIGSEGV", 31 to "SIGSYS")

    fun summary(input: InputStream): String? = runCatching {
        val bytes = ByteArray(MAX)
        var end = 0
        while (end < MAX) {
            val count = input.read(bytes, end, MAX - end)
            if (count <= 0) break
            end += count
        }
        val root = Block(bytes, 0, end)
        var tid = -1
        var signal: String? = null
        val threads = ArrayList<Block>()
        root.fields { key, num, block ->
            when (key) {
                6 -> tid = num
                10 -> block?.fields { k, n, _ -> if (k == 1) signal = signals[n] }
                16 -> if (block != null && threads.size < 512) threads.add(block)
            }
        }
        val frames = linkedSetOf<String>()
        for (entry in threads) {
            var number = -1
            var thread: Block? = null
            entry.fields { k, n, value -> if (k == 1) number = n else if (k == 2) thread = value }
            if (number <= 0 || number != tid) continue
            thread?.fields { k, _, frame ->
                if (k == 4 && frames.size < 4) frame?.fields { field, _, file ->
                    if (field == 6 && file != null && file.end - file.pos in 1..512) {
                        val base = String(bytes, file.pos, file.end - file.pos, Charsets.UTF_8).substringAfterLast('/')
                        if (base in libraries) frames.add(base)
                    }
                }
            }
            break
        }
        (listOfNotNull(signal) + frames).joinToString(" · ").ifBlank { null }
    }.getOrNull()

    private class Block(val data: ByteArray, var pos: Int, val end: Int) {
        private fun number(): Int {
            var value = 0
            for (shift in 0..63 step 7) {
                check(pos < end)
                val b = data[pos++].toInt() and 255
                if (shift < 32) value = value or ((b and 127) shl shift)
                if (b < 128) return value
            }
            error("varint")
        }

        fun fields(consume: (Int, Int, Block?) -> Unit) {
            while (pos < end) {
                val tag = number()
                if (tag <= 0) return
                val key = tag ushr 3
                when (tag and 7) {
                    0 -> consume(key, number(), null)
                    1 -> pos += 8
                    2 -> {
                        val len = number()
                        if (len !in 0..(end - pos)) return
                        if (key == 2 || key == 4 || key == 6 || key == 10 || key == 16)
                            consume(key, -1, Block(data, pos, pos + len))
                        pos += len
                    }
                    5 -> pos += 4
                    else -> return
                }
            }
        }
    }
}
