package com.switchnest.android

import org.junit.Assert.*
import org.junit.Test

class FtpAddressHistoryTest {
    @Test fun keepsDistinctPortsAndMovesRepeatConnectionsToTheFront() {
        var saved = FtpAddressHistory.record(emptyList(), "192.168.4.2", 5000)
        saved = FtpAddressHistory.record(saved, "192.168.4.2", 1337)
        saved = FtpAddressHistory.record(saved, "192.168.4.2", 5000)
        assertEquals(listOf("192.168.4.2" to 5000, "192.168.4.2" to 1337), saved)
        assertEquals(saved, FtpAddressHistory.decode(FtpAddressHistory.encode(saved)))
    }

    @Test fun restoresValidPairsAndSkipsMalformedEntriesAndDuplicates() {
        val encoded = "192.168.4.002:5000\n192.168.4.2:05000\nbad\n8.8.8.8:21\n192.168.4.3:65536\n10.0.0.3:21"
        assertEquals(listOf("192.168.4.2" to 5000, "10.0.0.3" to 21), FtpAddressHistory.decode(encoded))
    }

    @Test fun acceptsLocalIpv4AddressesForManualConnectionsAndHistory() {
        val addresses = listOf("10.20.30.40", "172.20.10.2", "192.168.4.2", "169.254.12.4")
        addresses.forEach { assertNotNull(it, FtpBrowser.localAddress(it)) }
        assertEquals(addresses.map { it to 1337 }, FtpAddressHistory.decode(addresses.joinToString("\n") { "$it:1337" }))
        listOf("8.8.8.8", "172.32.0.2", "127.0.0.1", "localhost", "192.168.1.256", "192.168.1.1/24")
            .forEach { assertNull(it, FtpBrowser.localAddress(it)) }
    }
}
