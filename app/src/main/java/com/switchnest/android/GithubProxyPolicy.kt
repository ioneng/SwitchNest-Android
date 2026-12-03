package com.switchnest.android

import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale

/** Deliberately narrow, experimental CONNECT destination policy; not a firewall. */
object GithubProxyPolicy {
    private val allowed = setOf(
        "github.com", "api.github.com", "raw.githubusercontent.com",
        "objects.githubusercontent.com", "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com", "codeload.github.com"
    )
    private val request = Regex("CONNECT ([A-Za-z0-9.-]+):443 HTTP/1\\.[01]")
    fun target(requestLine: String): String? =
        request.matchEntire(requestLine)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            ?.takeIf { it in allowed }

    // Restrict this prototype to globally routable IPv4; no private, loopback,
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
