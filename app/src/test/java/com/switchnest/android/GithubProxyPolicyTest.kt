package com.switchnest.android

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class GithubProxyPolicyTest {
    @Test fun acceptsExplicitGithubHttpsHosts() {
        assertEquals("github.com", GithubProxyPolicy.target("CONNECT github.com:443 HTTP/1.1"))
        assertEquals("api.github.com", GithubProxyPolicy.target("CONNECT API.GITHUB.COM:443 HTTP/1.0"))
        assertEquals("release-assets.githubusercontent.com", GithubProxyPolicy.target("CONNECT release-assets.githubusercontent.com:443 HTTP/1.1"))
    }
    @Test fun deniesEverythingElse() {
        listOf("nintendo.com:443", "example.com:443", "github.com.evil.example:443",
            "evilgithub.com:443", "github.com.:443", "github.com:80", "127.0.0.1:443",
            "[::1]:443", "github.com@evil.example:443", "github.com:443/extra",
            "gist.github.com:443", "github.com:0443").forEach {
            assertNull(it, GithubProxyPolicy.target("CONNECT $it HTTP/1.1"))
        }
        assertNull(GithubProxyPolicy.target("GET https://github.com/ HTTP/1.1"))
        assertNull(GithubProxyPolicy.target("CONNECT github.com:443 HTTP/2"))
    }
    @Test fun deniesNonpublicAddresses() {
        listOf("0.0.0.0", "127.0.0.1", "10.0.0.1", "192.168.1.1", "172.16.1.1",
            "169.254.1.1", "100.64.0.1", "192.0.2.1", "198.18.0.1", "198.51.100.1",
            "203.0.113.1", "224.0.0.1", "240.1.1.1", "::1", "2001:db8::1").forEach {
            assertFalse(it, GithubProxyPolicy.publicIpv4(InetAddress.getByName(it)))
        }
        assertTrue(GithubProxyPolicy.publicIpv4(InetAddress.getByName("1.1.1.1")))
    }
}
