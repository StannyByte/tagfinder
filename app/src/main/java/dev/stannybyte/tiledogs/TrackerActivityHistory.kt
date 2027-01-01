package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject

/** Local activity is a bounded record of verified tracker replies, not a movement log. */
enum class TrackerAckKind { RING, STOP }
data class TrackerAck(val kind: TrackerAckKind, val at: Long, val automatic: Boolean = false) {
    init { require(at > 0 && (!automatic || kind == TrackerAckKind.STOP)) }
    override fun toString() = "TrackerAck(redacted)"
}

internal object ActivityRetention {
    const val WINDOW_MS = 30L * 24 * 60 * 60 * 1000
    const val CLOCK_TOLERANCE_MS = 60_000L
    fun valid(at: Long, now: Long): Boolean = now > 0 && at > 0 &&
        at >= (now - WINDOW_MS).coerceAtLeast(1L) &&
        at <= (now.coerceAtMost(Long.MAX_VALUE - CLOCK_TOLERANCE_MS) + CLOCK_TOLERANCE_MS)
}

internal object AckHistory {
    const val MAX_ENTRIES = 32
    fun retain(entries: List<TrackerAck>, now: Long): List<TrackerAck> = entries.asSequence()
        .filter { ActivityRetention.valid(it.at, now) }.distinct()
        .sortedWith(compareByDescending<TrackerAck> { it.at }.thenBy { it.kind.name }.thenBy { it.automatic })
        .take(MAX_ENTRIES).toList()
    fun append(entries: List<TrackerAck>, clearedAt: Long?, event: TrackerAck, now: Long): List<TrackerAck>? {
        val cutoff = clearedAt?.takeIf { ActivityRetention.valid(it, now) }
        if (!ActivityRetention.valid(event.at, now) || (cutoff != null && event.at <= cutoff)) return null
        return retain(entries + event, now).filter { cutoff == null || it.at > cutoff }
    }
}

/** Additive optional compact profile JSON. Invalid optional history must never
 * destroy otherwise valid owner grants. No transport IDs, keys or locations. */
internal object AckHistoryCodec {
    fun read(raw: JSONArray?): List<TrackerAck> {
        if (raw == null || raw.length() > AckHistory.MAX_ENTRIES) return emptyList()
        return (0 until raw.length()).mapNotNull { i ->
            runCatching {
                val row = raw.getJSONArray(i)
                require(row.length() in 2..3)
                val kind = TrackerAckKind.valueOf(row.get(0) as String)
                val value = row.get(1)
                require(value is Int || value is Long)
                val automatic = if (row.length() == 3) row.get(2) as Boolean else false
                TrackerAck(kind, (value as Number).toLong(), automatic)
            }.getOrNull()
        }.distinct()
    }
    fun write(entries: List<TrackerAck>): JSONArray = JSONArray().apply {
        entries.take(AckHistory.MAX_ENTRIES).forEach { entry ->
            put(JSONArray().put(entry.kind.name).put(entry.at).apply { if (entry.automatic) put(true) })
        }
    }
}

/** Record only genuinely distinct reports already retrieved by the existing
 * authorised explicit Map refresh. No historical endpoint, GPS trail or polling.
 * A report is identified by provider-reported timestamp, not retrieval time.
 * Clearing history does not resurrect an identical current cached report. */
internal object ReportHistory {
    const val MAX_ENTRIES = 12
    fun retain(entries: List<TileNetworkReport>, now: Long): List<TileNetworkReport> = entries.asSequence()
        .filter { ActivityRetention.valid(it.reportedAt, now) &&
            it.fetchedAt <= (now.coerceAtMost(Long.MAX_VALUE - ActivityRetention.CLOCK_TOLERANCE_MS) + ActivityRetention.CLOCK_TOLERANCE_MS) }
        .sortedWith(compareByDescending<TileNetworkReport> { it.reportedAt }.thenByDescending { it.fetchedAt })
        .distinctBy { it.reportedAt }.take(MAX_ENTRIES).toList()

    fun record(entries: List<TileNetworkReport>, current: TileNetworkReport?, fresh: TileNetworkReport,
               now: Long): List<TileNetworkReport> {
        val old = retain(entries, now)
        if (!ActivityRetention.valid(fresh.reportedAt, now) ||
            (current != null && fresh.reportedAt < current.reportedAt)) return old
        // Only a newly reported sighting or an updated version of an already
        // retained report. Do not resurrect a cleared same-timestamp record.
        if (current != null && fresh.reportedAt == current.reportedAt &&
            old.none { it.reportedAt == fresh.reportedAt }) return old
        val sameTime = old.firstOrNull { it.reportedAt == fresh.reportedAt }
        if (sameTime != null && sameTime.fetchedAt > fresh.fetchedAt) return old
        return retain(old.filterNot { it.reportedAt == fresh.reportedAt } + fresh, now)
    }
}

/** Stored only inside the existing encrypted Map cache, erased with Map opt-out. */
internal object ReportHistoryCodec {
    fun read(raw: JSONArray?, now: Long): List<TileNetworkReport> {
        if (raw == null || raw.length() > ReportHistory.MAX_ENTRIES) return emptyList()
        return ReportHistory.retain((0 until raw.length()).mapNotNull { i ->
            raw.optJSONObject(i)?.let(TileNetworkCodec::parse)
        }, now)
    }
    fun write(entries: List<TileNetworkReport>): JSONArray = JSONArray().apply {
        entries.take(ReportHistory.MAX_ENTRIES).forEach { put(TileNetworkCodec.reportJson(it)) }
    }
    fun filter(raw: JSONObject?, allowedKeys: List<String>, now: Long): JSONObject = JSONObject().apply {
        allowedKeys.forEach { key ->
            val retained = read(raw?.optJSONArray(key), now)
            if (retained.isNotEmpty()) put(key, write(retained))
        }
    }
}

/** UI-only, already scoped to the selected local assignment. Location report
 * data stays separate from the local ACK history and is never logged. */
internal enum class TrackerActivityKind { RING_ACK, STOP_ACK, NEARBY_SEEN, TILE_NETWORK_REPORT }
internal data class TrackerActivityEntry(
    val kind: TrackerActivityKind,
    val occurredAt: Long,
    val automatic: Boolean = false,
    val report: TileNetworkReport? = null,
) {
    val accuracyMetres: Double? get() = report?.accuracyMetres
    override fun toString() = "TrackerActivityEntry(redacted)"
}
