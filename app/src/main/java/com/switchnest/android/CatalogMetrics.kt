package com.switchnest.android

import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

enum class CatalogSort(val label: String, val detail: String) {
    NAME("A–Z", "Project name"),
    TRENDING("Trending", "Stars gained since the previous daily snapshot"),
    UPDATED("Recently updated", "Most recent GitHub push"),
    ACTIVE("Most active", "Share of the 100 most recent catalog commits in the last 30 days"),
    RELEASES("Latest releases", "Most recent stable release");
}

data class CatalogMetric(
    val stars: Int? = null,
    val starGain: Int? = null,
    val pushed: Long? = null,
    val commits: Int? = null,
    val tag: String = "",
    val released: Long? = null,
)

internal object CatalogMetrics {
    private const val MAX_REPOSITORIES = 360
    private const val SNAPSHOT_INTERVAL = 86_400_000L
    private const val COMMIT_SAMPLE = 100
    private const val releaseFeed = "https://switch2homebrew.com/github-sync.json"

    fun key(repo: String): String = repo.lowercase(Locale.ROOT)

    fun parseTime(raw: String): Long? =
        runCatching { Instant.parse(raw).toEpochMilli().takeIf { it > 0 } }.getOrNull()

    fun sorted(entries: List<HomebrewEntry>, sort: CatalogSort, metrics: Map<String, CatalogMetric>): List<HomebrewEntry> {
        val byName = compareBy<HomebrewEntry> { it.name.lowercase(Locale.ROOT) }.thenBy { key(it.repository) }
        fun score(entry: HomebrewEntry): Long? {
            val metric = metrics[key(entry.repository)] ?: return null
            return when (sort) {
                CatalogSort.NAME -> null
                CatalogSort.TRENDING -> metric.starGain?.toLong()
                CatalogSort.UPDATED -> metric.pushed
                CatalogSort.ACTIVE -> metric.commits?.toLong()
                CatalogSort.RELEASES -> metric.released
            }
        }
        return if (sort == CatalogSort.NAME) entries.sortedWith(byName)
        else entries.sortedWith(compareByDescending<HomebrewEntry> { score(it) ?: Long.MIN_VALUE }.then(byName))
    }

    fun release(metric: CatalogMetric, tag: String, published: String): CatalogMetric {
        val time = parseTime(published) ?: return metric
        if (tag.isBlank() || time < (metric.released ?: 0)) return metric
        return metric.copy(tag = tag.take(128), released = time)
    }

    fun fromJson(obj: JSONObject?): Map<String, CatalogMetric> {
        if (obj == null) return emptyMap()
        return obj.keys().asSequence().filter(HomebrewCatalog::validRepository).take(1250).mapNotNull { repo ->
            val row = obj.optJSONObject(repo) ?: return@mapNotNull null
            fun number(field: String) = row.optInt(field, -1).takeIf { it >= 0 }
            key(repo) to CatalogMetric(number("stars"), number("gain"), row.optLong("pushed").takeIf { it > 0 },
                number("commits"), row.optString("tag").take(128), row.optLong("released").takeIf { it > 0 })
        }.toMap()
    }

    fun toJson(metrics: Map<String, CatalogMetric>) = JSONObject().apply {
        metrics.forEach { (repo, m) ->
            put(repo, JSONObject().put("stars", m.stars).put("gain", m.starGain).put("pushed", m.pushed)
                .put("commits", m.commits).put("tag", m.tag).put("released", m.released))
        }
    }

    fun refresh(
        repositories: List<String>, previous: Map<String, CatalogMetric>, lastStats: Long, now: Long, warnings: MutableList<String>,
    ): Pair<Map<String, CatalogMetric>, Long> {
        val supported = repositories.filter(HomebrewCatalog::validRepository).map(::key).distinct().take(MAX_REPOSITORIES)
        val keys = supported.toSet()
        val metrics = previous.toMutableMap()
        fun metric(repo: String) = metrics[repo] ?: CatalogMetric()
        runCatching {
            val feed = JSONObject(CommunityDiscovery.fetch(releaseFeed))
            check(feed.getInt("schemaVersion") == 1)
            val projects = feed.getJSONObject("projects")
            for (project in projects.keys()) {
                val releases = projects.optJSONObject(project)?.optJSONArray("releases") ?: continue
                for (i in 0 until releases.length()) {
                    val row = releases.getJSONObject(i)
                    val repo = key(row.optString("repository"))
                    if (repo in keys) metrics[repo] = release(metric(repo), row.optString("tag"), row.optString("publishedAt"))
                }
            }
        }.onFailure { warnings.add("GitHub release snapshot unavailable") }
        if (now - lastStats in 0 until SNAPSHOT_INTERVAL || supported.isEmpty()) return metrics to lastStats
        val batches = supported.chunked(90)
        val repoStats = runCatching {
            batches.flatMap { batch ->
                val items = search("repositories", batch, "fork:true")
                (0 until items.length()).map { items.getJSONObject(it) }
            }
        }.getOrElse {
            warnings.add("GitHub repository activity unavailable")
            return metrics to lastStats
        }
        for (row in repoStats) {
            val repo = key(row.optString("full_name"))
            val stars = row.optInt("stargazers_count", -1)
            if (repo !in keys || stars < 0) continue
            val old = metric(repo)
            metrics[repo] = old.copy(stars = stars, starGain = old.stars?.let { (stars - it).coerceAtLeast(0) },
                pushed = parseTime(row.optString("pushed_at")) ?: old.pushed)
        }
        runCatching {
            val since = Instant.ofEpochMilli(now).minus(30, ChronoUnit.DAYS)
            val commits = batches.flatMap { batch ->
                val items = search("commits", batch, "committer-date:>=$since fork:true", "&sort=committer-date&order=desc")
                (0 until items.length()).mapNotNull { i ->
                    val row = items.getJSONObject(i)
                    val repo = key(row.optJSONObject("repository")?.optString("full_name").orEmpty())
                    val time = parseTime(row.optJSONObject("commit")?.optJSONObject("committer")?.optString("date").orEmpty())
                    val sha = row.optString("sha")
                    if (repo in keys && time != null && sha.isNotBlank()) Triple(repo, sha, time) else null
                }
            }
            val counts = commits.distinctBy { it.first to it.second }.sortedByDescending { it.third }
                .take(COMMIT_SAMPLE).groupingBy { it.first }.eachCount()
            for (repo in keys) metrics[repo] = metric(repo).copy(commits = counts[repo])
        }.onFailure { warnings.add("GitHub commit activity unavailable") }
        return metrics to now
    }

    private fun search(kind: String, repos: List<String>, filter: String, options: String = ""): org.json.JSONArray {
        val query = repos.joinToString(" ") { "repo:$it" } + " " + filter
        val encoded = URLEncoder.encode(query, "UTF-8")
        val result = JSONObject(CommunityDiscovery.fetch("https://api.github.com/search/$kind?q=$encoded&per_page=100$options"))
        check(!result.getBoolean("incomplete_results")) { "GitHub returned partial search results" }
        return result.getJSONArray("items")
    }
}
