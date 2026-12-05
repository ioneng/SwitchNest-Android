package com.switchnest.android
import org.junit.Test
import org.junit.Assert.*
class BrowserPresentationTest {
    @Test fun searchAndSort() {
        val entries = listOf(BrowserEntry("z.nro", false, 1), BrowserEntry("A.nro", false, 100), BrowserEntry("apps", true, 0))
        assertEquals(listOf("apps","A.nro","z.nro"), BrowserPresentation.entries(entries,"",false).map { it.name })
        assertEquals(listOf("A.nro","z.nro"), BrowserPresentation.entries(entries,"NRO",true).map { it.name })
    }
    @Test fun largeDirectories() {
        assertEquals(501, BrowserPresentation.entries((0..500).map { BrowserEntry("file$it",false,0) },"",false).size)
    }
    @Test fun sizeFormatting() {
        assertEquals("0 B", BrowserPresentation.size(0))
        assertEquals("1.0 KiB", BrowserPresentation.size(1024))
        assertEquals("1.0 MiB", BrowserPresentation.size(1048576))
        assertEquals("Unknown size", BrowserPresentation.size(-1))
    }
    @Test fun metadataShowsSizeAndUsesOnlyProvidedModifiedTime() {
        assertEquals("0 B • Modified time unavailable", BrowserPresentation.metadata(BrowserEntry("empty", false, 0)))
        val millis = 1764547200000L
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.MEDIUM)
            .format(java.util.Date(millis))
        assertEquals("1.0 KiB • $date", BrowserPresentation.metadata(BrowserEntry("app", false, 1024, modifiedMillis = millis)))
        assertEquals("Folder • $date", BrowserPresentation.metadata(BrowserEntry("apps", true, 0, modifiedMillis = millis)))
    }
    @Test fun unsafeNames() {
        assertFalse(FtpBrowser.validName(".."))
        assertFalse(FtpBrowser.validName("a/b"))
        assertFalse(FtpBrowser.validName("a\nb"))
        assertTrue(FtpBrowser.validName("homebrew.nro"))
    }
}
