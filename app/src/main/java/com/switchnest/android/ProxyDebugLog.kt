package com.switchnest.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class ProxyDebugLog(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val timestamp: () -> Instant = Instant::now,
) {
    companion object {
        const val WINDOW = 600_000L
        private const val SEGMENT_CAPACITY = 20_000
        const val UNKNOWN = "No destination received"
    }

    enum class Result { PENDING, PASS, BLOCK, ERROR, LOCAL }

    class Attempt internal constructor(val client: String, val time: Long, val date: Instant, internal val session: Long) {
        var target: String? = null
            internal set
        var upstream: String? = null
            internal set
        var result = Result.PENDING
            internal set
        var detail = ""
            internal set
    }

    data class Hits(val attempts: Int, val passed: Int, val blocked: Int, val errors: Int, val local: Int = 0)
    data class View(val hits: Map<String, Hits>, val expiresIn: Long?, val hasFile: Boolean, val omitted: Long)

    private val changed = MutableStateFlow(0L)
    val updates = changed.asStateFlow()
    private data class Segment(val entries: ArrayList<Attempt> = ArrayList(), var omitted: Long = 0)
    private val segments = linkedMapOf<Long, Segment>()
    @Volatile var enabled = false
        private set
    private var origin = 0L
    private var session = 0L

    @Synchronized fun enable(value: Boolean) {
        if (enabled == value) return
        if (value) {
            segments.clear()
            origin = clock()
            session++
        }
        enabled = value
        changed.value++
    }

    @Synchronized fun begin(client: String): Attempt? {
        if (!enabled) return null
        val now = clock()
        val segment = segments.getOrPut(rotate(now)) { Segment() }
        if (segment.entries.size >= SEGMENT_CAPACITY) {
            segment.omitted++
            changed.value++
            return null
        }
        return Attempt(client, now, timestamp(), session).also {
            segment.entries.add(it)
            changed.value++
        }
    }

    @Synchronized fun update(
        attempt: Attempt?,
        target: String? = null,
        upstream: String? = null,
        result: Result? = null,
        detail: String = "",
    ) {
        if (!enabled || attempt == null || attempt.session != session) return
        target?.let { attempt.target = it }
        upstream?.let { attempt.upstream = it }
        result?.let { attempt.result = it; attempt.detail = detail }
        changed.value++
    }

    private fun rotate(now: Long): Long {
        val current = (now - origin) / WINDOW
        segments.keys.removeAll { it < current - 1 }
        return current
    }

    @Synchronized fun view(): View {
        val now = clock()
        val current = rotate(now)
        val counts = linkedMapOf<String, IntArray>()
        var expiry: Long? = null
        for (segment in segments.values) {
            for (attempt in segment.entries) {
                val remaining = attempt.time + WINDOW - now
                if (remaining <= 0) continue
                expiry = minOf(expiry ?: remaining, remaining)
                val count = counts.getOrPut(attempt.target ?: UNKNOWN) { IntArray(Result.entries.size + 1) }
                count[0]++
                count[attempt.result.ordinal + 1]++
            }
        }
        val hits = counts.mapValues { (_, count) -> Hits(count[0], count[Result.PASS.ordinal + 1], count[Result.BLOCK.ordinal + 1], count[Result.ERROR.ordinal + 1], count[Result.LOCAL.ordinal + 1]) }
        val rotation = if (segments.isEmpty()) null else origin + (current + 1) * WINDOW - now
        return View(hits, listOfNotNull(expiry, rotation).minOrNull(), segments.isNotEmpty(),
            segments.values.sumOf { it.omitted })
    }

    @Synchronized fun export(): String {
        rotate(clock())
        val zone = ZoneId.systemDefault()
        val date = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(zone)
        return buildString {
            appendLine("# Destination Time ($zone) Result\tClient IP\tUpstream IP\tDetail")
            for (segment in segments.values) {
                for (attempt in segment.entries) {
                    append(attempt.target ?: "unknown").append(' ')
                    append(date.format(attempt.date)).append(' ')
                    append(attempt.result.name.lowercase(Locale.ROOT)).append('\t')
                    append(attempt.client).append('\t').append(attempt.upstream.orEmpty()).append('\t')
                    appendLine(attempt.detail)
                }
                if (segment.omitted > 0) appendLine("# Buffer full. Omitted attempts: ${segment.omitted}")
            }
        }
    }
}
