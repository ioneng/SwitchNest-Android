package com.switchnest.android

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class ProxyDebugLogTest {
    @Test fun countsAttemptsAndTheirResultsUntilEachAttemptExpires() {
        var now = 0L
        val log = ProxyDebugLog(clock = { now })
        assertNull(log.begin("192.168.49.2"))
        log.enable(true)
        log.update(log.begin("192.168.49.2"), target = "github.com", result = ProxyDebugLog.Result.PASS)
        now = 30_000
        log.update(log.begin("192.168.49.2"), target = "github.com", result = ProxyDebugLog.Result.BLOCK)
        log.update(log.begin("192.168.49.2"), target = "192.168.1.139", result = ProxyDebugLog.Result.ERROR)
        assertEquals(ProxyDebugLog.Hits(2, 1, 1, 0), log.view().hits["github.com"])
        assertEquals(ProxyDebugLog.Hits(1, 0, 0, 1), log.view().hits["192.168.1.139"])

        now = 600_000
        assertEquals(ProxyDebugLog.Hits(1, 0, 1, 0), log.view().hits["github.com"])
        now = 630_000
        assertTrue(log.view().hits.isEmpty())
        assertTrue(log.view().hasFile)
        now = 1_200_000
        assertFalse(log.view().hasFile)
    }

    @Test fun keepsCurrentAndPreviousSegmentsAndExportsPlainResults() {
        var now = 0L
        val instant = Instant.parse("2026-12-12T14:15:13Z")
        val log = ProxyDebugLog({ now }, { instant })
        val date = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(instant)
        log.enable(true)
        log.update(log.begin("192.168.49.2"), target = "github.com", upstream = "140.82.121.4",
            result = ProxyDebugLog.Result.PASS, detail = "Tunnel established")
        now = 610_000
        log.update(log.begin("192.168.49.3"), target = "example.com", result = ProxyDebugLog.Result.BLOCK)
        assertTrue(log.export().contains("github.com $date pass\t192.168.49.2\t140.82.121.4"))
        assertTrue(log.export().contains("example.com $date block\t192.168.49.3\t"))
        now = 1_200_000
        assertFalse(log.export().contains("github.com"))
        assertTrue(log.export().contains("example.com"))
        log.enable(false)
        assertNull(log.begin("192.168.49.2"))
        assertTrue(log.view().hasFile)
    }

    @Test fun recordsDeniedDestinationsWithoutStoringPathsOrCredentials() {
        assertEquals("github.com", proxyLogDestination("CONNECT GITHUB.COM:443 HTTP/1.1\r\n\r\n"))
        assertEquals("2606:4700::1111", proxyLogDestination("CONNECT [2606:4700::1111]:443 HTTP/1.1\r\n\r\n"))
        assertEquals("example.org", proxyLogDestination("GET http://example.org/path?key=secret HTTP/1.1\r\n\r\n"))
        assertEquals("example.org", proxyLogDestination("GET /path HTTP/1.1\r\nHost: example.org:80\r\n\r\n"))
        assertNull(proxyLogDestination("GET http://user:secret@example.org/path HTTP/1.1\r\n\r\n"))
        assertNull(proxyLogDestination("invalid"))
    }
}
