package com.example.weaknetlimiter

import java.io.*
import java.net.*
import java.util.concurrent.Executors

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
                val input = socket.getInputStream(); val out = socket.getOutputStream()
                if (input.read() != 5) return
                val n = input.read(); if (n <= 0) return
                readExactly(input, n); out.write(byteArrayOf(5, 0)); out.flush()
                if (input.read() != 5) return
                val cmd = input.read(); input.read(); val atyp = input.read()
                val host = when (atyp) {
                    1 -> InetAddress.getByAddress(readExactly(input, 4)).hostAddress
                    3 -> { val l = input.read(); String(readExactly(input, l), Charsets.UTF_8) }
                    4 -> InetAddress.getByAddress(readExactly(input, 16)).hostAddress
                    else -> return
                }
                val port = (input.read() shl 8) or input.read()
                if (cmd == 1) {
                    val upstream = Socket()
                    try {
                        if (!protect(upstream)) throw IOException("無法保護對外 TCP Socket")
                        upstream.connect(InetSocketAddress(host, port), 10000)
                        out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()
                        socket.soTimeout = 0; upstream.soTimeout = 0
                        relay(socket, upstream)
                    } catch (_: Exception) {
                        try { out.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0)) } catch (_: Exception) {}
                    } finally {
                        try { upstream.close() } catch (_: Exception) {}
                    }
                } else if (cmd == 3) {
                    handleUdp(socket, out)
                }
            }
        } catch (_: IOException) {
        } catch (_: Exception) {
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun handleUdp(control: Socket, out: OutputStream) {
        val relay = DatagramSocket(0)
        try {
            if (!protectDatagram(relay)) throw IOException("無法保護對外 UDP Socket")
            out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, (relay.localPort ushr 8).toByte(), relay.localPort.toByte())); out.flush()
            relay.soTimeout = 1000
            val buf = ByteArray(65535); var client: SocketAddress? = null
            while (running && !control.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size); relay.receive(packet)
                    if (packet.length < 10) continue
                    if (packet.data[0].toInt() != 0 || packet.data[1].toInt() != 0 || packet.data[2].toInt() != 0) continue
                    var p = 4
                    val atyp = packet.data[p++].toInt() and 255
                    val host = when (atyp) {
                        1 -> InetAddress.getByAddress(packet.data.copyOfRange(p, p + 4)).hostAddress.also { p += 4 }
                        3 -> (packet.data[p++].toInt() and 255).let { len -> String(packet.data.copyOfRange(p, p + len), Charsets.UTF_8).also { p += len } }
                        4 -> InetAddress.getByAddress(packet.data.copyOfRange(p, p + 16)).hostAddress.also { p += 16 }
                        else -> continue
                    }
                    val port = ((packet.data[p++].toInt() and 255) shl 8) or (packet.data[p++].toInt() and 255)
                    client = packet.socketAddress
                    val target = DatagramPacket(packet.data, p, packet.length - p, InetSocketAddress(host, port))
                    bucket.awaitPermit(target.length); if (bucket.blocked) continue; relay.send(target)
                    val reply = DatagramPacket(buf, buf.size); relay.receive(reply)
                    bucket.awaitPermit(reply.length); if (bucket.blocked) continue
                    val addressBytes = reply.address.address
                    val head = byteArrayOf(0, 0, 0, if (addressBytes.size == 16) 4 else 1) + addressBytes + byteArrayOf((reply.port ushr 8).toByte(), reply.port.toByte())
                    val payload = head + reply.data.copyOfRange(reply.offset, reply.offset + reply.length)
                    client?.let { relay.send(DatagramPacket(payload, payload.size, it)) }
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: SocketException) {
                    if (!running) break
                    continue
                } catch (_: IOException) {
                    if (!running) break
                    continue
                }
            }
        } finally { relay.close() }
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val result = ByteArray(count); var offset = 0
        while (offset < count) { val n = input.read(result, offset, count - offset); if (n < 0) throw EOFException(); offset += n }
        return result
    }

    private fun relay(a: Socket, b: Socket) {
        val f1 = pool.submit { copy(a.getInputStream(), b.getOutputStream()) }
        val f2 = pool.submit { copy(b.getInputStream(), a.getOutputStream()) }
        try { f1.get(); f2.get() } catch (_: Exception) {}
        finally {
            try { a.close() } catch (_: Exception) {}
            try { b.close() } catch (_: Exception) {}
        }
    }
    private fun copy(input: InputStream, output: OutputStream) {
        val buf = ByteArray(512)
        try {
            while (running) {
                val n = input.read(buf); if (n < 0) break; if (n == 0) continue
                bucket.awaitPermit(n); if (bucket.blocked) continue
                output.write(buf, 0, n); output.flush()
            }
        } catch (_: IOException) {
        } catch (_: Exception) {
        }
    }
}
