package com.example.weaknetlimiter

object IpPacket {
    enum class Version { IPV4, IPV6, UNKNOWN }
    fun version(packet: ByteArray, length: Int): Version = when ((packet.firstOrNull()?.toInt()?.ushr(4) ?: -1)) {
        4 -> Version.IPV4
        6 -> Version.IPV6
        else -> Version.UNKNOWN
    }

    fun chunks(packet: ByteArray, length: Int, block: (ByteArray, Int) -> Unit) {
        var offset = 0
        while (offset < length) {
            val n = minOf(512, length - offset)
            block(packet.copyOfRange(offset, offset + n), n)
            offset += n
        }
    }
}
