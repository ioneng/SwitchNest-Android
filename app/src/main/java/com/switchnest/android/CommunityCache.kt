package com.switchnest.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object CommunityCache {
    private val sources = setOf("BrewStore", "i2zs", CommunityDiscovery.directorySource)
    data class Snapshot(
        val result: CommunityDiscovery.Result,
        val checked: Long,
        val metrics: Map<String, CatalogMetric> = emptyMap(),
        val metricsChecked: Long = 0,
    )
    private fun empty() = Snapshot(CommunityDiscovery.Result(emptyList(),emptyList(),emptyList()),0)
    fun read(context:Context):Snapshot = runCatching {
        val raw=context.getSharedPreferences("community_cache",Context.MODE_PRIVATE).getString("snapshot","").orEmpty()
        require(raw.length<=1024*1024)
        val obj=JSONObject(raw)
        val entries=obj.getJSONArray("entries")
        val posts=obj.getJSONArray("posts")
        val rows=(0 until minOf(entries.length(),1250)).mapNotNull { i ->
            val p=entries.getJSONObject(i)
            val repo=p.getString("repo")
            val source=p.getString("source")
            val name=p.getString("name").take(100)
            if(source in sources && HomebrewCatalog.validRepository(repo) && name.isNotBlank()) HomebrewEntry(name,repo,CommunityDiscovery.category(p.getString("category"),name+" "+repo),source) else null
        }
        val announcements=(0 until minOf(posts.length(),15)).mapNotNull { i ->
            val p=posts.getJSONObject(i)
            val url=p.getString("url")
            if(url.matches(Regex("https://www\\.reddit\\.com/r/switch2hacks/comments/[A-Za-z0-9]+/[^?#]*",RegexOption.IGNORE_CASE)) && !url.contains("..")) CommunityDiscovery.Announcement(p.getString("title").take(140),url) else null
        }
        Snapshot(CommunityDiscovery.Result(rows,announcements,emptyList()), obj.optLong("checked"),
            CatalogMetrics.fromJson(obj.optJSONObject("metrics")), obj.optLong("metricsChecked"))
    }.getOrElse { empty() }
    fun merge(old:CommunityDiscovery.Result,fresh:CommunityDiscovery.Result):CommunityDiscovery.Result {
        val rows=sources.flatMap { source ->
            val incoming=fresh.entries.filter { it.source==source }
            val failed=fresh.warnings.any { it.startsWith(source,true) }
            if(failed || incoming.isEmpty()) incoming+old.entries.filter { it.source==source } else incoming
        }.distinctBy { it.repository.lowercase(java.util.Locale.ROOT) }.take(1250)
        val posts=if(fresh.warnings.any { it.startsWith("Reddit",true) }) old.posts else fresh.posts
        return CommunityDiscovery.Result(rows,posts,fresh.warnings)
    }
    @Synchronized fun refresh(context:Context):Snapshot {
        val old = read(context)
        val fresh = CommunityDiscovery.discover()
        val result = merge(old.result, fresh)
        val checked = System.currentTimeMillis()
        val warnings = result.warnings.toMutableList()
        val repositories = (HomebrewCatalog.starter + result.entries).map { it.repository }
        val (metrics, metricsChecked) = CatalogMetrics.refresh(repositories, old.metrics, old.metricsChecked, checked, warnings)
        return write(context, Snapshot(result.copy(warnings = warnings), checked, metrics, metricsChecked))
    }

    @Synchronized fun recordReleases(context: Context, releases: Map<String, HomebrewRelease>): Snapshot {
        val snapshot = read(context)
        val metrics = snapshot.metrics.toMutableMap()
        for ((repo, release) in releases) {
            if (release.prerelease || !HomebrewCatalog.validRepository(repo)) continue
            val key = CatalogMetrics.key(repo)
            val before = metrics[key] ?: CatalogMetric()
            val after = CatalogMetrics.release(before, release.tag, release.published)
            if (after != before) metrics[key] = after
        }
        return if (metrics == snapshot.metrics) snapshot else write(context, snapshot.copy(metrics = metrics))
    }

    private fun write(context: Context, snapshot: Snapshot): Snapshot {
        val result = snapshot.result
        val entries=JSONArray()
        result.entries.forEach { entries.put(JSONObject().put("name",it.name).put("repo",it.repository).put("category",it.category).put("source",it.source)) }
        val posts=JSONArray()
        result.posts.forEach { posts.put(JSONObject().put("title",it.title).put("url",it.url)) }
        val raw=JSONObject().put("entries",entries).put("posts",posts).put("checked", snapshot.checked)
            .put("metrics", CatalogMetrics.toJson(snapshot.metrics)).put("metricsChecked", snapshot.metricsChecked).toString()
        check(raw.length<=1024*1024)
        check(context.getSharedPreferences("community_cache",Context.MODE_PRIVATE).edit().putString("snapshot",raw).commit()) { "Unable to save catalog cache" }
        return snapshot
    }
}
