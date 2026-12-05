package com.switchnest.android

import java.net.InetAddress

internal object FtpAddressHistory {
    fun decode(value: String): List<Pair<String, Int>> =
        value.lineSequence().mapNotNull(::parse).distinct().toList()

    fun encode(addresses: List<Pair<String, Int>>) =
        addresses.joinToString("\n") { (host, port) -> "$host:$port" }

    fun record(addresses: List<Pair<String, Int>>, host: String, port: Int): List<Pair<String, Int>> {
        val endpoint = parse("$host:$port") ?: return addresses
        if (addresses.firstOrNull() == endpoint) return addresses
        return listOf(endpoint) + addresses.filterNot { it == endpoint }
    }

    private fun parse(value: String): Pair<String, Int>? {
        val host = value.substringBefore(':')
        val rawPort = value.substringAfter(':', "")
        if (rawPort.any { it !in '0'..'9' }) return null
        val port = rawPort.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
            bytes[index] = part.toInt().takeIf { it in 0..255 }?.toByte() ?: return null
        }
        val address = InetAddress.getByAddress(bytes)
        if (!address.isSiteLocalAddress) return null
        return address.hostAddress to port
    }
}
