package com.switchnest.android

internal data class FtpSearchHit(val path: String, val entry: BrowserEntry)
internal data class FtpSearchResult(val hits: List<FtpSearchHit>, val limited: Boolean, val unreadable: Int)

internal object FtpSearch {
    private const val MAX_DIRECTORIES = 1024
    private const val MAX_ENTRIES = 50_000
    private const val MAX_HITS = 200
    private const val MAX_DEPTH = 64

    fun matches(name: String, pattern: String): Boolean {
        if ('*' !in pattern && '?' !in pattern) return name.contains(pattern, ignoreCase = true)

        var index = 0
        var token = 0
        var star = -1
        var consumedByStar = 0
        while (index < name.length) {
            val next = pattern.getOrNull(token)
            when {
                next == '*' -> { star = token++; consumedByStar = index }
                next == '?' || next?.equals(name[index], ignoreCase = true) == true -> { index++; token++ }
                star >= 0 -> { token = star + 1; index = ++consumedByStar }
                else -> return false
            }
        }
        while (pattern.getOrNull(token) == '*') token++
        return token == pattern.length
    }

    fun scan(pattern: String, check: () -> Unit, list: (String) -> List<BrowserEntry>?): FtpSearchResult {
        require(pattern.isNotBlank() && pattern.length <= 255) { "Enter a search of up to 255 characters" }
        val hits = mutableListOf<FtpSearchHit>()
        var directories = 0
        var entries = 0
        var limited = false
        var unreadable = 0
        fun visit(parent: String, depth: Int) {
            check()
            if (depth == MAX_DEPTH || directories == MAX_DIRECTORIES) {
                limited = true
                return
            }
            directories++
            val children = list(parent)
            if (children == null) {
                unreadable++
                return
            }
            for (entry in children) {
                check()
                if (hits.size == MAX_HITS || entries == MAX_ENTRIES) {
                    limited = true
                    return
                }
                entries++
                val path = FtpBrowser.childPath(parent, entry.name)
                if (matches(entry.name, pattern)) hits += FtpSearchHit(path, entry)
                if (entry.directory) visit(path, depth + 1)
            }
        }
        visit("/", 0)
        return FtpSearchResult(hits, limited, unreadable)
    }
}
