package com.switchnest.android

import org.junit.Assert.*
import org.junit.Test

class CatalogSortTest {
    @Test fun optionsUseDistinctSignalsAndUnknownsComeLast() {
        val alpha = HomebrewEntry("Alpha", "owner/a", "Tools")
        val bravo = HomebrewEntry("Bravo", "owner/b", "Tools")
        val charlie = HomebrewEntry("Charlie", "owner/c", "Tools")
        val delta = HomebrewEntry("Delta", "Owner/D", "Tools")
        val missing = HomebrewEntry("Unranked", "owner/z", "Tools")
        val entries = listOf(missing, delta, bravo, alpha, charlie)
        val metrics = mapOf(
            "owner/a" to CatalogMetric(starGain = 5, pushed = 20, commits = 1, released = 40),
            "owner/b" to CatalogMetric(starGain = 2, pushed = 50, commits = 2, released = 20),
            "owner/c" to CatalogMetric(starGain = 1, pushed = 10, commits = 9, released = 10),
            "owner/d" to CatalogMetric(starGain = 50, pushed = 2, commits = 1, released = 50),
        )
        assertEquals(listOf(alpha, bravo, charlie, delta, missing), CatalogMetrics.sorted(entries, CatalogSort.NAME, metrics))
        assertEquals(listOf(delta, alpha, bravo, charlie, missing), CatalogMetrics.sorted(entries, CatalogSort.TRENDING, metrics))
        assertEquals(listOf(bravo, alpha, charlie, delta, missing), CatalogMetrics.sorted(entries, CatalogSort.UPDATED, metrics))
        assertEquals(listOf(charlie, bravo, alpha, delta, missing), CatalogMetrics.sorted(entries, CatalogSort.ACTIVE, metrics))
        assertEquals(listOf(delta, alpha, bravo, charlie, missing), CatalogMetrics.sorted(entries, CatalogSort.RELEASES, metrics))
    }

    @Test fun stableReleaseSnapshotDoesNotReplaceNewerKnownVersion() {
        val newest = CatalogMetrics.release(CatalogMetric(), "v2", "2026-12-06T00:00:00Z")
        assertEquals("v2", newest.tag)
        assertEquals(newest, CatalogMetrics.release(newest, "v1", "2026-12-05T00:00:00Z"))
        assertEquals(newest, CatalogMetrics.release(newest, "invalid", "no timestamp"))
    }
}
