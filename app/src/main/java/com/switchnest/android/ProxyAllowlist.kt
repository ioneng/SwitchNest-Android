package com.switchnest.android

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InterfaceAddress
import java.util.Locale

internal class ProxyAllowlist private constructor(
    private val hosts: List<String>,
    private val ranges: List<AddressRange>,
) {
    data class Target(val host: String, val address: InetAddress? = null)

    private data class AddressRange(val address: InetAddress, val prefix: Int) {
        fun contains(candidate: InetAddress, privateLan: Boolean): Boolean =
            (!privateLan || (ProxyDestination.privateLanPrefix(address)?.let { prefix >= it } == true)) &&
                samePrefix(address.address, candidate.address, prefix)
    }

    fun target(requestLine: String): Target? {
        val authority = request.matchEntire(requestLine)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return null
        val literal = parseIp(authority.removeSurrounding("[", "]"))
        if (literal != null) {
            if (authority.startsWith('[') != (literal is Inet6Address)) return null
            val privateLan = ProxyDestination.privateLanAddress(literal)
            if (!privateLan && !ProxyDestination.publicAddress(literal)) return null
            return Target(authority, literal).takeIf { ranges.any { it.contains(literal, privateLan) } }
        }

        if (!validHost(authority)) return null
        return Target(authority).takeIf {
            hosts.any { rule ->
                if (rule.startsWith("*.")) authority.endsWith(rule.drop(1)) else authority == rule
            }
        }
    }

    companion object {
        val defaultRules = listOf(
            "github.com", "api.github.com", "raw.githubusercontent.com",
            "objects.githubusercontent.com", "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com", "codeload.github.com",
        ).joinToString("\n")
        private val request = Regex("""CONNECT (\[[0-9A-Fa-f:.]+]|[A-Za-z0-9.-]+):443 HTTP/1\.[01]""")
        private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

        private fun validHost(host: String): Boolean {
            val labels = host.split('.')
            return host.length <= 253 && labels.size >= 2 && labels.last().any { it in 'a'..'z' } &&
                labels.all(label::matches)
        }

        private fun parseIp(value: String): InetAddress? {
            if (':' in value) {
                if (value.any { it !in "0123456789abcdef:." }) return null
                return runCatching { InetAddress.getByName(value) }.getOrNull() as? Inet6Address
            }
            val parts = value.split('.')
            if (parts.size != 4 || parts.any { part ->
                    part.length !in 1..3 || part.any { it !in '0'..'9' } ||
                        (part.length > 1 && part.startsWith('0')) || part.toInt() > 255
                }) {
                return null
            }
            return InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
        }

        fun parse(text: String): ProxyAllowlist {
            require(text.length <= 8192) { "Enter at most 8,192 characters" }
            val rules = text.lineSequence().map { it.trim().lowercase(Locale.ROOT) }
                .filter(String::isNotEmpty).distinct().toList()
            require(rules.size <= 64) { "Enter up to 64 allowlist entries" }
            val hosts = mutableListOf<String>()
            val ranges = mutableListOf<AddressRange>()
            for (rule in rules) {
                val address = parseIp(rule.substringBefore('/'))
                if (address == null) {
                    require(validHost(rule.removePrefix("*."))) { "Invalid hostname, IP address or CIDR range: $rule" }
                    hosts.add(rule)
                } else {
                    val size = address.address.size * 8
                    val rawPrefix = rule.substringAfter('/', "")
                    val prefix = if ('/' !in rule) size else rawPrefix.takeIf { it.all { ch -> ch in '0'..'9' } }?.toIntOrNull()
                    require(prefix != null && prefix in 0..size) { "Invalid CIDR prefix: $rule" }
                    ranges.add(AddressRange(address, prefix))
                }
            }
            return ProxyAllowlist(hosts, ranges)
        }
    }
}

private fun samePrefix(first: ByteArray, second: ByteArray, prefix: Int): Boolean {
    if (first.size != second.size || prefix !in 0..(first.size * 8)) return false
    val bytes = prefix / 8
    for (i in 0 until bytes) {
        if (first[i] != second[i]) return false
    }
    val bits = prefix % 8
    return bits == 0 || ((first[bytes].toInt() xor second[bytes].toInt()) and (0xff shl (8 - bits))) == 0
}

internal object ProxyDestination {
    fun overlaps(first: InterfaceAddress, second: InterfaceAddress): Boolean {
        if (first.address !is Inet4Address || second.address !is Inet4Address) return false
        return overlaps(first.address, first.networkPrefixLength.toInt(), second.address, second.networkPrefixLength.toInt())
    }

    internal fun overlaps(first: InetAddress, firstPrefix: Int, second: InetAddress, secondPrefix: Int): Boolean {
        if (first !is Inet4Address || second !is Inet4Address) return false
        return samePrefix(first.address, second.address, minOf(firstPrefix, secondPrefix))
    }

    fun privateLanAddress(address: InetAddress): Boolean = privateLanPrefix(address) != null

    fun privateLanPrefix(address: InetAddress): Int? = when {
        address is Inet4Address && address.isSiteLocalAddress -> when (address.address[0].toInt() and 0xff) {
            10 -> 8
            172 -> 12
            else -> 16
        }
        address is Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc -> 7
        else -> null
    }

    fun publicAddress(address: InetAddress): Boolean {
        if (address is Inet4Address) return publicIpv4(address)
        val bytes = address.address
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        val third = bytes[2].toInt() and 0xff
        val fourth = bytes[3].toInt() and 0xff
        return first in 0x20..0x3f &&
            !(first == 0x20 && second == 0x01 && (third <= 1 || (third == 0x0d && fourth == 0xb8))) &&
            !(first == 0x20 && second == 0x02) &&
            !(first == 0x3f && second == 0xff && third < 0x10)
    }

    // Restrict upstream connections to globally routable IPv4; no private, loopback,
    // link-local, shared, documentation, benchmarking or reserved addresses.
    fun publicIpv4(address: InetAddress): Boolean {
        if (address !is Inet4Address || address.isAnyLocalAddress ||
            address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val a = address.address.map { it.toInt() and 255 }
        val x = a[0]; val y = a[1]; val z = a[2]
        return !(x == 0 || x >= 224 || x == 127 || x == 10 ||
            (x == 100 && y in 64..127) || (x == 169 && y == 254) ||
            (x == 172 && y in 16..31) || (x == 192 && (y == 168 ||
                (y == 0 && z in setOf(0, 2)) || (y == 88 && z == 99))) ||
            (x == 198 && (y in 18..19 || (y == 51 && z == 100))) ||
            (x == 203 && y == 0 && z == 113))
    }
}
