package com.switchnest.android

import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.assertThrows
import org.junit.Test

class UploadedSizeTest {
    private val name = "switchnest-test.part"
    private fun entry(filename: String, bytes: Long) = FTPFile().apply {
        this.name = filename
        type = FTPFile.FILE_TYPE
        size = bytes
    }

    @Test fun verifiesWithSizeOrAnExactDirectoryEntry() {
        FtpBrowser.verifyUploadedSize(42, "42", emptyArray(), name) { error("Unexpected readback") }
        FtpBrowser.verifyUploadedSize(42, null, arrayOf(entry(name, 42)), name) { error("Unexpected readback") }
    }

    @Test fun nonemptyUploadReportingZeroRequiresMatchingReadback() {
        FtpBrowser.verifyUploadedSize(788677, "0", emptyArray(), name) { 788677 }
        assertThrows(IllegalStateException::class.java) {
            FtpBrowser.verifyUploadedSize(788677, null, arrayOf(entry(name, 0)), name) { 0 }
        }
        FtpBrowser.verifyUploadedSize(0, "0", emptyArray(), name) { error("Unexpected readback") }
    }

    @Test fun exactDirectorySizeAvoidsReadbackWhenSizeReturnsZero() {
        val sent = 23_860_000_000L
        FtpBrowser.verifyUploadedSize(sent, "0", arrayOf(entry(name, sent)), name) {
            error("Exact listing already verified size")
        }
        assertThrows(IllegalStateException::class.java) {
            FtpBrowser.verifyUploadedSize(sent, "0", arrayOf(entry(name, sent - 1), entry("other", sent)), name) { 0 }
        }
    }

    @Test fun rejectsTruncationAndUnidentifiedFiles() {
        assertThrows(IllegalStateException::class.java) {
            FtpBrowser.verifyUploadedSize(42, "41", arrayOf(entry(name, 42)), name) { error("Unexpected readback") }
        }
        assertThrows(IllegalStateException::class.java) {
            FtpBrowser.verifyUploadedSize(42, null, arrayOf(entry("other", 42)), name) { error("Unexpected readback") }
        }
    }
}
