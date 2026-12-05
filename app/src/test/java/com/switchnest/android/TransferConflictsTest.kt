package com.switchnest.android

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class TransferConflictsTest {
    @Test fun skipsOneItemAndRemembersOverwriteOnlyForTheCurrentOperation() {
        var prompts = 0
        val policy = TransferConflicts { if (++prompts == 1) TransferChoice.SKIP to false else TransferChoice.OVERWRITE to true }
        val existing = BrowserEntry("switch", true, 0)
        fun match(choice: Lazy<TransferChoice>, entries: List<BrowserEntry> = listOf(existing)) =
            destinationMatch("Switch", true, entries, choice, BrowserEntry::name, BrowserEntry::directory)
        assertNull(match(policy.forItem("missing"), emptyList()))
        assertThrows(ExistingItemSkipped::class.java) { match(policy.forItem("first")) }
        assertEquals(existing, match(policy.forItem("second")))
        assertEquals(existing, match(policy.forItem("third")))
        assertEquals(2, prompts)
        assertThrows(IllegalStateException::class.java) { match(TransferConflicts().forItem("other operation")) }
    }

    @Test fun cancelStopsAndOverwriteRejectsAFileFolderConflict() {
        val file = BrowserEntry("switch", false, 0)
        val cancel = TransferConflicts { TransferChoice.CANCEL to true }
        assertThrows(TransferCancelled::class.java) { cancel.forItem("switch").value }
        val overwrite = TransferConflicts { TransferChoice.OVERWRITE to false }
        assertThrows(IllegalStateException::class.java) {
            destinationMatch("switch", true, listOf(file), overwrite.forItem("switch"), BrowserEntry::name, BrowserEntry::directory)
        }
    }

    @Test fun restoresTheOriginalIfPublishingFails() {
        val files = mutableMapOf("name" to "original", "part" to "new")
        assertThrows(IOException::class.java) {
            replaceStagedFile("backup",
                park = { files["backup"] = files.remove("name")!! },
                publish = { throw IOException("Server rejected rename") },
                restore = { files["name"] = files.remove("backup")!!; true },
                discard = { error("Must keep backup until publish") }
            )
        }
        assertEquals("original", files["name"])
        assertFalse(files.containsKey("backup"))
    }
}
