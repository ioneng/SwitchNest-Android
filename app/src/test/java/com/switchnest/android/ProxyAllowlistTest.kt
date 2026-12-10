package com.switchnest.android

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class ProxyAllowlistTest {
    @Test fun defaultRulesAllowGitHubHttps() {
        val rules = ProxyAllowlist.parse(ProxyAllowlist.defaultRules)
        assertEquals("github.com", rules.target("CONNECT GITHUB.COM:443 HTTP/1.1")?.host)
        assertEquals("api.github.com", rules.target("CONNECT api.github.com:443 HTTP/1.0")?.host)
        assertNull(rules.target("CONNECT www.youtube.com:443 HTTP/1.1"))
    }

    @Test fun onlyConfiguredHostsAndSubdomainsAreAllowed() {
        val rules = ProxyAllowlist.parse("www.youtube.com\n*.googlevideo.com")
        assertEquals("www.youtube.com", rules.target("CONNECT www.youtube.com:443 HTTP/1.1")?.host)
        assertEquals("a.googlevideo.com", rules.target("CONNECT a.googlevideo.com:443 HTTP/1.1")?.host)
        listOf("googlevideo.com", "badgooglevideo.com", "a.googlevideo.com.example.org", "youtube.com", "1.1.1.1")
            .forEach { assertNull(it, rules.target("CONNECT $it:443 HTTP/1.1")) }
        listOf("CONNECT www.youtube.com:80 HTTP/1.1", "CONNECT www.youtube.com.:443 HTTP/1.1",
            "GET https://www.youtube.com/ HTTP/1.1", "CONNECT www.youtube.com:443 HTTP/2")
            .forEach { assertNull(it, rules.target(it)) }
        assertNull(ProxyAllowlist.parse("").target("CONNECT github.com:443 HTTP/1.0"))
    }

    @Test fun matchesExactIpsAndNonByteAlignedCidrs() {
        val rules = ProxyAllowlist.parse("1.1.1.1\n8.8.8.128/25\n192.168.1.0/24\n2001:4860:4860::8888\nfd12:3456:789a::/48")
        fun target(authority: String) = rules.target("CONNECT $authority:443 HTTP/1.1")?.address
        listOf("1.1.1.1", "8.8.8.128", "8.8.8.255", "192.168.1.70", "[2001:4860:4860:0:0:0:0:8888]", "[fd12:3456:789a::c]")
            .forEach { assertNotNull(it, target(it)) }
        listOf("1.1.1.2", "8.8.8.127", "192.168.2.70", "[fd12:3456:789b::c]", "2001:4860:4860::8888",
            "[1.1.1.1]", "[::ffff:1.1.1.1]", "[fd12:3456:789a::c%eth0]", "unlisted.example")
            .forEach { assertNull(it, target(it)) }
    }

    @Test fun broadIpRulesDoNotOpenPrivateOrSpecialUseAddresses() {
        val rules = ProxyAllowlist.parse("0.0.0.0/0\n::/0\n127.0.0.1\n::1")
        fun target(authority: String) = rules.target("CONNECT $authority:443 HTTP/1.1")
        assertNotNull(target("1.1.1.1"))
        assertNotNull(target("[2606:4700::1111]"))
        listOf("192.168.1.10", "100.64.0.1", "127.0.0.1", "169.254.1.1", "203.0.113.1",
            "[fd12:3456:789a::c]", "[fe80::1]", "[::1]", "[2001:db8::1]", "[ff02::1]")
            .forEach { assertNull(it, target(it)) }
    }

    @Test fun malformedRulesAreRejectedInsteadOfPartiallyApplied() {
        listOf("https://github.com", "github.com/api", "github.com:443", "10.0.0.1/33", "2001:4860::/129", "010.0.0.1",
            "*", "*.com", "example..org", "foo.*.example.org")
            .forEach { assertThrows(it, IllegalArgumentException::class.java) { ProxyAllowlist.parse(it) } }
    }

    @Test fun restrictsTheUpstreamToPublicIpv4() {
        listOf("0.0.0.0", "127.0.0.1", "10.0.0.1", "192.168.1.1", "172.16.1.1",
            "169.254.1.1", "100.64.0.1", "192.0.2.1", "198.18.0.1", "198.51.100.1",
            "203.0.113.1", "224.0.0.1", "240.1.1.1", "::1", "2001:db8::1")
            .forEach { assertFalse(it, ProxyDestination.publicIpv4(InetAddress.getByName(it))) }
        assertTrue(ProxyDestination.publicIpv4(InetAddress.getByName("1.1.1.1")))
    }

    @Test fun detectsOtherInterfacesThatCoverTheHotspotSubnet() {
        val hotspot = InetAddress.getByName("192.168.49.1")
        fun overlaps(other: String, prefix: Int) =
            ProxyDestination.overlaps(hotspot, 24, InetAddress.getByName(other), prefix)
        assertTrue(overlaps("192.168.49.2", 24))
        assertTrue(overlaps("192.168.49.129", 25))
        assertTrue(overlaps("192.168.10.1", 16))
        assertFalse(overlaps("192.168.48.1", 24))
        assertFalse(overlaps("2001:db8::1", 64))
    }
}
