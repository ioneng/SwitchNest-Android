package com.switchnest.android

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class ProxyAllowlistTest {
    @Test fun defaultRulesAllowGitHubHttps() {
        val rules = ProxyAllowlist.parse(ProxyAllowlist.defaultRules)
        assertEquals("github.com", rules.target("CONNECT GITHUB.COM:443 HTTP/1.1"))
        assertEquals("api.github.com", rules.target("CONNECT api.github.com:443 HTTP/1.0"))
        assertNull(rules.target("CONNECT www.youtube.com:443 HTTP/1.1"))
    }

    @Test fun onlyConfiguredHostsAndSubdomainsAreAllowed() {
        val rules = ProxyAllowlist.parse("www.youtube.com\n*.googlevideo.com")
        assertEquals("www.youtube.com", rules.target("CONNECT www.youtube.com:443 HTTP/1.1"))
        assertEquals("a.googlevideo.com", rules.target("CONNECT a.googlevideo.com:443 HTTP/1.1"))
        listOf("googlevideo.com", "badgooglevideo.com", "a.googlevideo.com.example.org", "youtube.com", "1.1.1.1")
            .forEach { assertNull(it, rules.target("CONNECT $it:443 HTTP/1.1")) }
        listOf("CONNECT www.youtube.com:80 HTTP/1.1", "CONNECT www.youtube.com.:443 HTTP/1.1",
            "GET https://www.youtube.com/ HTTP/1.1", "CONNECT www.youtube.com:443 HTTP/2")
            .forEach { assertNull(it, rules.target(it)) }
        assertNull(ProxyAllowlist.parse("").target("CONNECT github.com:443 HTTP/1.0"))
    }

    @Test fun malformedRulesAreRejectedInsteadOfPartiallyApplied() {
        listOf("https://github.com", "github.com/api", "github.com:443", "10.0.0.1",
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
