package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject

/** Actual provider-reported points, not a route, movement trace, GPS promise
 * or estimated accuracy. Never print coordinates in diagnostics. */
internal data class TileHistoryPoint(val latitude: Double, val longitude: Double, val reportedAt: Long) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
        require(reportedAt > 0)
    }
    fun asReport(fetchedAt: Long) = TileNetworkReport(latitude, longitude, null, reportedAt, fetchedAt)
    override fun toString() = "TileHistoryPoint(redacted)"
}

internal data class TileHistorySnapshot(
    val rangeStart: Long, val rangeEnd: Long, val fetchedAt: Long,
    val points: List<TileHistoryPoint>, val truncated: Boolean,
) {
    override fun toString() = "TileHistorySnapshot(redacted)"
}

internal data class TileHistoryResult(val status: Status, val snapshot: TileHistorySnapshot? = null) {
    enum class Status { OK, SIGN_IN_REQUIRED, NOT_AVAILABLE, UNAVAILABLE, STALE_ASSIGNMENT }
    override fun toString() = "TileHistoryResult($status)"
}

/** Independently validate the normal owner read result. The Python layer also
 * validates exact same-origin request, membership and per-point tile UUID.
 * Milliseconds only, explicit requested 24h window, at most 128 points/item. */
internal object TileHistoryCodec {
    const val QUERY_WINDOW_MS = 24L * 60 * 60 * 1000
    const val MAX_POINTS = 128
    private fun integer(obj: JSONObject, key: String): Long {
        val value = obj.get(key)
        require(value is Long || value is Int)
        return (value as Number).toLong()
    }
    private fun number(obj: JSONObject, key: String): Double {
        val value = obj.get(key)
        require(value is Number)
        return value.toDouble()
    }
    private fun validRange(start: Long, end: Long, fetchedAt: Long, now: Long): Boolean =
        start > 0 && end >= start && end - start <= QUERY_WINDOW_MS && fetchedAt >= end &&
            ActivityRetention.valid(fetchedAt, now)

    fun parseResponse(obj: JSONObject, target: NetworkMapTarget, requestedStart: Long,
                      requestedEnd: Long, now: Long): TileHistorySnapshot? = runCatching {
        require(obj.optString("status") == "ok")
        val start = integer(obj, "rangeStart"); val end = integer(obj, "rangeEnd"); val fetched = integer(obj, "fetchedAt")
        require(start == requestedStart && end == requestedEnd && validRange(start, end, fetched, now))
        val truncated = obj.get("truncated") as Boolean
        val raw = obj.getJSONArray("history")
        require(raw.length() <= MAX_POINTS)
        val points = (0 until raw.length()).map { i ->
            val row = raw.getJSONObject(i)
            require(row.get("id") == target.tileId)
            TileHistoryPoint(number(row, "latitude"), number(row, "longitude"), integer(row, "reportedAt"))
                .also { require(it.reportedAt in start..end) }
        }.distinct().sortedByDescending { it.reportedAt }
        TileHistorySnapshot(start, end, fetched, points, truncated)
    }.getOrNull()

    /** Compact tuples bound worst-case encrypted history storage for 16 items.
     * The assignment key is held outside this snapshot, not exposed to UI. */
    fun encode(value: TileHistorySnapshot): JSONObject = JSONObject()
        .put("start", value.rangeStart).put("end", value.rangeEnd).put("fetched", value.fetchedAt)
        .put("truncated", value.truncated).put("points", JSONArray().apply {
            value.points.take(MAX_POINTS).forEach { point ->
                put(JSONArray().put(point.latitude).put(point.longitude).put(point.reportedAt))
            }
        })
    fun decode(obj: JSONObject?, now: Long): TileHistorySnapshot? = runCatching {
        requireNotNull(obj)
        val start = integer(obj, "start"); val end = integer(obj, "end"); val fetched = integer(obj, "fetched")
        require(validRange(start, end, fetched, now))
        val truncated = obj.get("truncated") as Boolean
        val raw = obj.getJSONArray("points")
        require(raw.length() <= MAX_POINTS)
        val points = (0 until raw.length()).map { i ->
            val tuple = raw.getJSONArray(i); require(tuple.length() == 3)
            val lat = tuple.get(0) as Number; val lon = tuple.get(1) as Number
            val ts = tuple.get(2); require(ts is Int || ts is Long)
            TileHistoryPoint(lat.toDouble(), lon.toDouble(), (ts as Number).toLong())
                .also { require(it.reportedAt in start..end) }
        }.distinct().filter { ActivityRetention.valid(it.reportedAt, now) }.sortedByDescending { it.reportedAt }
        TileHistorySnapshot(start, end, fetched, points, truncated)
    }.getOrNull()

    fun filter(raw: JSONObject, allowedKeys: List<String>, now: Long): JSONObject = JSONObject().apply {
        allowedKeys.forEach { key -> decode(raw.optJSONObject(key), now)?.let { put(key, encode(it)) } }
    }
}

internal data class SelectedMapHistory(
    val savedReports: List<TileNetworkReport> = emptyList(),
    val vendor: TileHistorySnapshot? = null,
) {
    override fun toString() = "SelectedMapHistory(redacted)"
}
