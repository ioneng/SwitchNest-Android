package com.switchnest.android

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class HomebrewStagingTest {
    @Test fun anotherAppCanDownloadWhileTheFirstPackageIsWaitingForRetry() {
        val staging = HomebrewStaging()
        val first = Triple("owner/90DNS-Tester", "v1", "tester.nro")
        val second = Triple("owner/Cheeky-NANDs", "v2", "cheeky.nro")
        fun packageFor(name: String) = StagedHomebrew(File(name), "", false, 1)

        staging.stage(packageFor(first.third), first)
        assertNull(staging.forRepository(second.first))
        staging.stage(packageFor(second.third), second)
        assertEquals(second, staging.forRepository(second.first)?.identity)
        staging.clear(second.first)
        assertNull(staging.forRepository(second.first))
        assertEquals(first, staging.forRepository(first.first.lowercase())?.identity)
        staging.clear(first.first)
        assertNull(staging.forRepository(first.first))
    }
}
