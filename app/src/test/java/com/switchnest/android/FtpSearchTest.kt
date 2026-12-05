package com.switchnest.android

import org.junit.Assert.*
import org.junit.Test

class FtpSearchTest {
    private fun folder(name: String) = BrowserEntry(name, true, 0)
    private fun file(name: String) = BrowserEntry(name, false, 1)

    @Test fun searchesPlainTextAndSupportsWholeNameWildcards() {
        assertTrue(FtpSearch.matches("GAME.NRO", "ame"))
        assertTrue(FtpSearch.matches("GAME.NRO", "g*?.nro"))
        assertFalse(FtpSearch.matches("GAME.NRO.bak", "*.nro"))
        assertFalse(FtpSearch.matches("app.nro", "app?.nro"))
        assertTrue(FtpSearch.matches("app[1].nro", "app[?].*"))
    }

    @Test fun findsFilesAndFoldersAcrossDirectoriesAndReportsUnreadableFolders() {
        val tree = mapOf(
            "/" to listOf(folder("switch"), folder("private"), file("demo.nro")),
            "/switch" to listOf(file("demo.nro"), folder("matches.nro")),
            "/switch/matches.nro" to emptyList()
        )
        val result = FtpSearch.scan("*.nro", {}) { tree[it] }
        assertEquals(listOf("/switch/demo.nro", "/switch/matches.nro", "/demo.nro"), result.hits.map { it.path })
        assertEquals(listOf(false, true, false), result.hits.map { it.entry.directory })
        assertEquals(1, result.unreadable)
        assertFalse(result.limited)
    }

    @Test fun stopsAtTheResultLimit() {
        val result = FtpSearch.scan("*", {}) { List(201) { file("file-$it") } }
        assertEquals(200, result.hits.size)
        assertTrue(result.limited)
    }
}
