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
}
