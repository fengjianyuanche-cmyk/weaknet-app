package com.example.weaknetlimiter

import java.io.*
import java.net.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Direct, local-only SOCKS5 server used as HevSocks5Tunnel's upstream. */
class LocalSocks5Proxy(
    private val protect: (Socket) -> Boolean,
    private val protectDatagram: (DatagramSocket) -> Boolean,
    private val bucket: TokenBucket
) {
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    @Volatile private var running = false
    val port: Int get() = server?.localPort ?: 0

    fun start() {
        synchronized(this) {
            if (running) return
            val listener = ServerSocket()
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32)
            listener.soTimeout = 1000
            if (listener.localPort <= 0) {
                listener.close()
                throw IOException("本機 SOCKS5 代理未取得有效連接埠")
            }
            server = listener
            running = true
            pool.execute {
                while (running) {
                    try {
                        val client = listener.accept()
                        pool.execute {
                            try {
                                handle(client)
                            } catch (_: Throwable) {
                                try { client.close() } catch (_: Exception) {}
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: SocketException) {
                        if (!running) break
                        continue
                    } catch (_: IOException) {
                        if (!running) break
                    }
                }
            }
        }
    }
    fun stop() { running = false; try { server?.close() } catch (_: Exception) {}; pool.shutdownNow() }

    private fun handle(s: Socket) {
        try {
            s.use { socket ->
                socket.soTimeout = 15000
                val input = socket.getInputStream()
                val out = socket.getOutputStream()
                if (input.read() != 5) return
                val n = input.read()
                if (n <= 0) return
                val methods = readExactly(input, n)
                if (!methods.contains(0.toByte())) {
                    out.write(byteArrayOf(5, 255.toByte()))
                    out.flush()
                    return
                }
                out.write(byteArrayOf(5, 0))
                out.flush()

                if (input.read() != 5) return
                val cmd = input.read()
                input.read() // RSV
                val atyp = input.read()
                val requestAddress = readSocksAddress(input, atyp) ?: return
                val host = requestAddress.host
                val port = requestAddress.port
                interceptedRequests.incrementAndGet()
                if (cmd == 1) {
                    val upstream = Socket()
                    try {
                        if (!protect(upstream)) throw IOException("無法保護對外 TCP Socket")
                        upstream.connect(InetSocketAddress(host, port), 10000)
                        out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()
                        socket.soTimeout = 0; upstream.soTimeout = 0
                        relay(socket, upstream)
                    } catch (error: Exception) {
                        try { out.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0)) } catch (_: Exception) {}
                        if (error is InterruptedException) Thread.currentThread().interrupt()
                    } finally {
                        try { upstream.close() } catch (_: Exception) {}
                    }
                } else if (cmd == 5) {
                    handleUdpTcp(socket, input, out)
                }
            }
        } catch (_: IOException) {
        } catch (_: Exception) {
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private data class SocksAddress(val host: String, val port: Int)

    private fun readSocksAddress(input: InputStream, atyp: Int): SocksAddress? {
        val host = when (atyp) {
            1 -> InetAddress.getByAddress(readExactly(input, 4)).hostAddress
            3 -> {
                val length = input.read()
                if (length <= 0) return null
                String(readExactly(input, length), Charsets.UTF_8)
            }
            4 -> InetAddress.getByAddress(readExactly(input, 16)).hostAddress
            else -> return null
        }
        val port = (input.read() shl 8) or input.read()
        if (port < 0) return null
        return SocksAddress(host, port)
    }

    private fun handleUdpTcp(control: Socket, input: InputStream, out: OutputStream) {
        out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        out.flush()
        val relay = DatagramSocket()
        try {
            if (!protectDatagram(relay)) throw IOException("無法保護對外 UDP Socket")
            relay.soTimeout = 10000
            val prefix = ByteArray(3)
            while (running && !control.isClosed) {
                readExactly(input, 3, prefix)
                val dataLength = ((prefix[0].toInt() and 255) shl 8) or (prefix[1].toInt() and 255)
                val headerLength = prefix[2].toInt() and 255
                if (headerLength < 3) throw IOException("無效 UDP-in-TCP 標頭")
                val addressBytes = readExactly(input, headerLength - 3)
                val payload = readExactly(input, dataLength)
                val address = parseUdpAddress(addressBytes) ?: continue
                bucket.awaitPermit(payload.size)
                if (bucket.blocked) continue
                relay.send(DatagramPacket(payload, payload.size, InetSocketAddress(address.host, address.port)))
                forwardedBytes.addAndGet(payload.size.toLong())
                val reply = DatagramPacket(ByteArray(65535), 65535)
                relay.receive(reply)
                bucket.awaitPermit(reply.length)
                if (bucket.blocked) continue
                val replyAddress = encodeAddress(reply.address.address, reply.port)
                val replyData = ByteArray(3) + replyAddress + reply.data.copyOfRange(reply.offset, reply.offset + reply.length)
                replyData[0] = ((reply.length ushr 8) and 255).toByte()
                replyData[1] = (reply.length and 255).toByte()
                replyData[2] = (3 + replyAddress.size).toByte()
                out.write(replyData)
                out.flush()
                forwardedBytes.addAndGet(reply.length.toLong())
            }
        } finally {
            relay.close()
        }
    }

    private fun parseUdpAddress(bytes: ByteArray): SocksAddress? {
        if (bytes.isEmpty()) return null
        return when (bytes[0].toInt() and 255) {
            1 -> if (bytes.size < 7) null else SocksAddress(InetAddress.getByAddress(bytes.copyOfRange(1, 5)).hostAddress,
                ((bytes[5].toInt() and 255) shl 8) or (bytes[6].toInt() and 255))
            3 -> {
                val length = bytes[1].toInt() and 255
                if (bytes.size < length + 4) null else SocksAddress(String(bytes.copyOfRange(2, 2 + length), Charsets.UTF_8),
                    ((bytes[2 + length].toInt() and 255) shl 8) or (bytes[3 + length].toInt() and 255))
            }
            4 -> if (bytes.size < 19) null else SocksAddress(InetAddress.getByAddress(bytes.copyOfRange(1, 17)).hostAddress,
                ((bytes[17].toInt() and 255) shl 8) or (bytes[18].toInt() and 255))
            else -> null
        }
    }

    private fun encodeAddress(address: ByteArray, port: Int): ByteArray {
        val type = if (address.size == 16) 4 else 1
        return byteArrayOf(type.toByte()) + address + byteArrayOf((port ushr 8).toByte(), port.toByte())
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val result = ByteArray(count); var offset = 0
        while (offset < count) { val n = input.read(result, offset, count - offset); if (n < 0) throw EOFException(); offset += n }
        return result
    }

    private fun readExactly(input: InputStream, count: Int, target: ByteArray) {
        var offset = 0
        while (offset < count) {
            val n = input.read(target, offset, count - offset)
            if (n < 0) throw EOFException()
            offset += n
        }
    }

    private fun relay(a: Socket, b: Socket) {
        val f1 = pool.submit { copy(a.getInputStream(), b.getOutputStream(), a, b) }
        val f2 = pool.submit { copy(b.getInputStream(), a.getOutputStream(), b, a) }
        try {
            try { f1.get() } catch (_: Exception) {
                try { f2.get() } catch (_: Exception) {}
            }
        } finally {
            try { a.close() } catch (_: Exception) {}
            try { b.close() } catch (_: Exception) {}
        }
    }
    private fun copy(input: InputStream, output: OutputStream, local: Socket, remote: Socket) {
        val buf = ByteArray(512)
        try {
            while (running) {
                val n = input.read(buf); if (n < 0) break; if (n == 0) continue
                bucket.awaitPermit(n); if (bucket.blocked) continue
                output.write(buf, 0, n); output.flush()
                forwardedBytes.addAndGet(n.toLong())
            }
        } catch (_: IOException) {
        } catch (_: Exception) {
        } finally {
            try { local.close() } catch (_: Exception) {}
            try { remote.close() } catch (_: Exception) {}
        }
    }

    companion object {
        private val interceptedRequests = AtomicLong()
        private val forwardedBytes = AtomicLong()
        fun stats(): Pair<Long, Long> = Pair(interceptedRequests.get(), forwardedBytes.get())
    }
}
