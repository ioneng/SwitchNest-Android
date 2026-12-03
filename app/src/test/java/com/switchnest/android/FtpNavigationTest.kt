package com.switchnest.android
import org.apache.commons.net.ftp.FTPFile
import org.junit.Test
import org.junit.Assert.*
class FtpNavigationTest {
 @Test fun navigation() {
  assertEquals("/switch",FtpBrowser.childPath("/","switch"))
  assertEquals("/switch/apps",FtpBrowser.childPath("/switch","apps"))
  assertEquals("/switch",FtpBrowser.parentPath("/switch/apps"))
  assertEquals("/",FtpBrowser.parentPath("/switch"))
  assertEquals("/",FtpBrowser.parentPath("/"))
  assertTrue(FtpBrowser.validPath(FtpBrowser.childPath("/","folder with spaces")))
  assertFalse(FtpBrowser.validPath("/switch/"))
  assertTrue(runCatching { FtpBrowser.childPath("/","..") }.isFailure)
 }
 @Test fun onlyCivappPackagesInTheInstallerInboxUseDirectSubmission() {
  val marker = FTPFile().apply {
   name = "drop civapp here"
   type = FTPFile.FILE_TYPE
  }
  assertTrue(FtpBrowser.isCivappInbox("/Install civapp", "app.civapp", arrayOf(marker)))
  assertFalse(FtpBrowser.isCivappInbox("/Install civapp", "app.nro", arrayOf(marker)))
  assertFalse(FtpBrowser.isCivappInbox("/Install civapp", "app.civapp", emptyArray()))
  assertFalse(FtpBrowser.isCivappInbox("/Root", "app.civapp", arrayOf(marker)))
  marker.type = FTPFile.DIRECTORY_TYPE
  assertFalse(FtpBrowser.isCivappInbox("/Install civapp", "app.civapp", arrayOf(marker)))
 }
}
