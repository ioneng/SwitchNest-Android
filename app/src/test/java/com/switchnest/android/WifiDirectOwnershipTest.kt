package com.switchnest.android

import org.junit.Assert.*
import org.junit.Test

class WifiDirectOwnershipTest {
    @Test fun recoveryRequiresLocalOwnershipAndMatchingCredentials() {
        val name = "DIRECT-SN-Example"
        val passphrase = "test-passphrase"
        fun matches(owner: Boolean = true, iface: String? = "p2p0", ssid: String? = name, password: String? = passphrase) =
            matchesDirectGroup(name, passphrase, owner, iface, ssid, password)

        assertTrue(matches())
        assertFalse(matches(owner = false))
        assertFalse(matches(iface = null))
        assertFalse(matches(iface = ""))
        assertFalse(matches(ssid = "DIRECT-OT-Other"))
        assertFalse(matches(password = "another-passphrase"))
        assertFalse(matches(password = null))
        assertFalse(matchesDirectGroup(name, "", true, "p2p0", name, ""))
    }
}
