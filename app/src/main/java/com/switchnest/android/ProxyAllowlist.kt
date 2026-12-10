package com.switchnest.android

import java.net.Inet4Address
import java.net.InetAddress
import java.net.InterfaceAddress
import java.util.Locale

internal class ProxyAllowlist private constructor(private val rules: List<String>) {
    fun target(requestLine: String): String? {
        val host = request.matchEntire(requestLine)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return null
        if (!validHost(host)) return null
        return host.takeIf {
            rules.any { rule ->
                if (rule.startsWith("*.")) host.endsWith(rule.drop(1)) else host == rule
            }
        }
    }

    companion object {
        val defaultRules = listOf(
            "github.com", "api.github.com", "raw.githubusercontent.com",
            "objects.githubusercontent.com", "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com", "codeload.github.com",
        ).joinToString("\n")
        private val request = Regex("CONNECT ([A-Za-z0-9.-]+):443 HTTP/1\\.[01]")
        private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

        private fun validHost(host: String): Boolean {
            val labels = host.split('.')
            return host.length <= 253 && labels.size >= 2 && labels.last().any { it in 'a'..'z' } &&
                labels.all(label::matches)
        }

        fun parse(text: String): ProxyAllowlist {
            require(text.length <= 8192) { "Enter at most 8,192 characters" }
            val rules = text.lineSequence().map { it.trim().lowercase(Locale.ROOT) }
                .filter(String::isNotEmpty).distinct().toList()
            require(rules.size <= 64 && rules.all { validHost(it.removePrefix("*.")) }) {
                "Enter up to 64 hostnames, one per line. Use *.example.com for subdomains."
            }
            return ProxyAllowlist(rules)
        }
    }
}

internal object ProxyDestination {
    fun overlaps(first: InterfaceAddress, second: InterfaceAddress): Boolean {
        if (first.address !is Inet4Address || second.address !is Inet4Address) return false
        return overlaps(first.address, first.networkPrefixLength.toInt(), second.address, second.networkPrefixLength.toInt())
    }

    internal fun overlaps(first: InetAddress, firstPrefix: Int, second: InetAddress, secondPrefix: Int): Boolean {
        val prefix = minOf(firstPrefix, secondPrefix)
        if (prefix !in 0..32 || first !is Inet4Address || second !is Inet4Address) return false
        val a = first.address
        val b = second.address
        val mask = if (prefix == 0) 0 else -1 shl (32 - prefix)
        return ((java.nio.ByteBuffer.wrap(a).int xor java.nio.ByteBuffer.wrap(b).int) and mask) == 0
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
