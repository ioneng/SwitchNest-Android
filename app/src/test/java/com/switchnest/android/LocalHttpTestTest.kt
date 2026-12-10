package com.switchnest.android

import org.junit.Assert.*
import org.junit.Test

class LocalHttpTestTest {
    @Test fun setupRequestsAndGatewayPageHaveLocalReplies() {
        val gateway = "192.168.49.1"
        val request = "GET http://ctest.p01.ctest.srv.nintendo.net/ HTTP/1.1\r\nHost: ctest.p01.ctest.srv.nintendo.net\r\n\r\n"
        val reply = checkNotNull(LocalHttpTest.reply(request, gateway))
        assertTrue(reply.compatibility)
        assertEquals("ok", reply.body)

        val local = checkNotNull(LocalHttpTest.reply("GET / HTTP/1.1\r\nHost: $gateway:8080\r\n\r\n", gateway))
        assertFalse(local.compatibility)
        assertTrue(local.body.contains("SwitchNest local HTTP test passed."))
    }

    @Test fun httpsTunnelsAndOtherHttpDestinationsAreNeverLocalReplies() {
        val gateway = "192.168.49.1"
        val requests = listOf(
            "CONNECT ctest.p01.ctest.srv.nintendo.net:443 HTTP/1.1\r\nHost: ctest.p01.ctest.srv.nintendo.net\r\n\r\n",
            "CONNECT github.com:443 HTTP/1.1\r\nHost: github.com\r\n\r\n",
            "GET http://github.com/ HTTP/1.1\r\nHost: github.com\r\n\r\n",
        )
        requests.forEach { assertNull(it, LocalHttpTest.reply(it, gateway)) }
    }
}
