package com.switchnest.android

import org.junit.Assert.*
import org.junit.Test

class WifiDirectBandTest {
    @Test fun upgradesKeepTheExistingBandAndExplicitChoicesRoundTrip() {
        assertSame(WifiDirectBand.TWO_GHZ, WifiDirectBand.fromPreference(null))
        assertSame(WifiDirectBand.TWO_GHZ, WifiDirectBand.fromPreference("unknown"))
        WifiDirectBand.entries.forEach { assertSame(it, WifiDirectBand.fromPreference(it.name)) }
    }

    @Test fun fiveGhzRequiresAConfirmedFiveGhzFrequency() {
        assertTrue(WifiDirectBand.FIVE_GHZ.acceptsFrequency(5180))
        assertTrue(WifiDirectBand.FIVE_GHZ.acceptsFrequency(5805))
        assertFalse(WifiDirectBand.FIVE_GHZ.acceptsFrequency(2412))
        assertFalse(WifiDirectBand.FIVE_GHZ.acceptsFrequency(5955))
        assertFalse(WifiDirectBand.FIVE_GHZ.acceptsFrequency(0))
        assertTrue(WifiDirectBand.AUTO.acceptsFrequency(2412))
    }
}
