package com.switchnest.android

import org.junit.Test
import org.junit.Assert.*

class CommunityCatalogTest {
    @Test fun repositoryValidation() {
        assertEquals("owner/project",CommunityDiscovery.repo("https://github.com/owner/project"))
        listOf("http://github.com/owner/project","https://github.com.evil.example/owner/project","https://github.com/owner/project/releases","https://github.com/owner/project?x=1","https://user@github.com/owner/project").forEach {
            assertEquals("",CommunityDiscovery.repo(it))
        }
    }
    @Test fun directoryLinksNormalizeOnlySupportedGitHubRoutes() {
        val eligible = listOf(
            "https://github.com/Owner/Project",
            "https://github.com/Owner/Project/releases/",
            "https://github.com/Owner/Project/releases/latest",
            "https://github.com/Owner/Project/releases/tag/v2.0",
            "https://github.com/Owner/Project/releases/download/v2.0/Switch%20App.nro",
            "https://github.com/Owner/Project/releases/download/v2.0/game.ZIP"
        )
        eligible.forEach { assertEquals(it, "Owner/Project", CommunityDiscovery.directoryRepo(it)) }
        val ineligible = listOf(
            "http://github.com/Owner/Project",
            "https://github.com.evil.example/Owner/Project",
            "https://user@github.com/Owner/Project",
            "https://github.com:8443/Owner/Project",
            "https://github.com/Owner/Project?x=1",
            "https://github.com/Owner/Project#readme",
            "https://github.com/Owner/Project/blob/main/README.md",
            "https://github.com/Owner/Project/releases/download/v2/game.iza",
            "https://github.com/Owner/Project/releases/tag/%2e%2e",
            "https://github.com/Owner%2fProject/releases",
            "https://gitlab.com/Owner/Project"
        )
        ineligible.forEach { assertNull(it, CommunityDiscovery.directoryRepo(it)) }
    }

    @Test fun switch2HomebrewCacheSurvivesIndividualFeedFailure() {
        val entry = HomebrewEntry("Example", "owner/project", "Games", CommunityDiscovery.directorySource)
        val old = CommunityDiscovery.Result(listOf(entry), emptyList(), emptyList())
        val failed = CommunityDiscovery.Result(emptyList(), emptyList(), listOf("Switch2Homebrew unavailable"))
        assertEquals(listOf(entry), CommunityCache.merge(old, failed).entries)
    }

    @Test fun curatedCatalog() {
        assertEquals(35,HomebrewCatalog.starter.size)
        assertEquals(2,HomebrewCatalog.starter.count { it.repository.isBlank() })
        val repos=HomebrewCatalog.starter.map { it.repository }.filter { it.isNotBlank() }
        assertTrue(repos.all { HomebrewCatalog.validRepository(it) })
        assertEquals(repos.size,repos.map { it.lowercase(java.util.Locale.ROOT) }.distinct().size)
    }
    @Test fun parseCatalog() {
        val rows=CommunityDiscovery.parseIz("IZSTORE2\napp\ta\tb\tc\tExample\td\temulators\nrepository\thttps://github.com/owner/project\nrepository\thttps://evil.example/owner/project")
        assertEquals(1,rows.size)
        assertEquals(HomebrewEntry("Example","owner/project","Emulation","i2zs"),rows.first())
    }
    @Test fun preserveFailedSource() {
        val a=HomebrewEntry("A","owner/a","Tools","BrewStore")
        val b=HomebrewEntry("B","owner/b","Games","i2zs")
        val c=HomebrewEntry("C","owner/c","Games","i2zs")
        val post=CommunityDiscovery.Announcement("Example","https://www.reddit.com/r/switch2hacks/comments/abc/example/")
        val old=CommunityDiscovery.Result(listOf(a,b),listOf(post),emptyList())
        val fresh=CommunityDiscovery.Result(listOf(c),emptyList(),listOf("BrewStore unavailable","Reddit unavailable"))
        val merged=CommunityCache.merge(old,fresh)
        assertEquals(setOf(a,c),merged.entries.toSet())
        assertEquals(listOf(post),merged.posts)
    }
    @Test fun duplicateRepositories() {
        val a=HomebrewEntry("A","owner/project","Tools","BrewStore")
        val b=HomebrewEntry("B","Owner/Project","Tools","i2zs")
        val empty=CommunityDiscovery.Result(emptyList(),emptyList(),emptyList())
        assertEquals(1,CommunityCache.merge(empty,empty.copy(entries=listOf(a,b))).entries.size)
    }
}
