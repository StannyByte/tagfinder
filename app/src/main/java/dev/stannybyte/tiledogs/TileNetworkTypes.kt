package dev.stannybyte.tiledogs

import org.json.JSONObject
import java.util.UUID

/** Caller obtains these targets solely from the currently enrolled dog repository. */
internal data class NetworkMapTarget(val dogId: String, val assignmentRevision: Long, val tileId: String) {
    init {
        require(UUID.fromString(dogId).toString() == dogId && assignmentRevision >= 0)
        require(Regex("[0-9a-f]{16}").matches(tileId))
    }
    override fun toString() = "NetworkMapTarget(redacted)"
}

internal data class TileNetworkReport(
    val latitude: Double, val longitude: Double, val accuracyMetres: Double?,
    val reportedAt: Long, val fetchedAt: Long,
) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
        require(accuracyMetres == null || (accuracyMetres.isFinite() && accuracyMetres > 0))
        require(fetchedAt > 0 && reportedAt > 0 && reportedAt <= fetchedAt + 60_000L)
    }
    override fun toString() = "TileNetworkReport(redacted)"
}

/** Pure validation + monotonic result merge. Cached records bind to the assignment
 * revision and tile ID, never appear after a replacement. */
internal object TileNetworkCodec {
    fun parse(obj: JSONObject): TileNetworkReport? = runCatching {
        TileNetworkReport(obj.getDouble("latitude"), obj.getDouble("longitude"),
            if (obj.isNull("accuracyMetres")) null else obj.getDouble("accuracyMetres"),
            obj.getLong("reportedAt"), obj.getLong("fetchedAt"))
    }.getOrNull()

    fun reportJson(report: TileNetworkReport) = JSONObject()
        .put("latitude", report.latitude).put("longitude", report.longitude)
        .put("accuracyMetres", report.accuracyMetres ?: JSONObject.NULL)
        .put("reportedAt", report.reportedAt).put("fetchedAt", report.fetchedAt)

    fun newer(old: TileNetworkReport?, fresh: TileNetworkReport): TileNetworkReport =
        if (old == null || fresh.reportedAt > old.reportedAt ||
            (fresh.reportedAt == old.reportedAt && fresh.fetchedAt >= old.fetchedAt)) fresh else old

    fun enrolledIntersection(requested: List<NetworkMapTarget>, current: List<NetworkMapTarget>) =
        requested.filter { it in current }

    fun retainSession(obj: JSONObject?, now: Long, enabled: Boolean,
                      remember: Boolean, hasTargets: Boolean, replacing: Boolean = false): Boolean =
        enabled && remember && hasTargets && !replacing && sessionValid(obj, now)

    fun sessionValid(obj: JSONObject?, now: Long): Boolean {
        if (obj == null) return false
        return runCatching {
            val id = obj.get("clientUuid") as? String ?: return@runCatching false
            val cookie = obj.get("cookie") as? String ?: return@runCatching false
            val expiry = when (val value = obj.get("expiresAt")) {
                is Long -> value
                is Int -> value.toLong()
                else -> return@runCatching false
            }
            // The provider issues epoch milliseconds, which Python also
            // bounds by actual cookie expiry. Never apply an artificial TTL
            // or extend a previous preview's already-truncated expiry.
            UUID.fromString(id).toString() == id &&
                cookie.length in 1..8192 && cookie.none { it.code < 32 || it.code == 127 } &&
                now >= 0L && expiry > now
        }.getOrDefault(false)
    }
}
