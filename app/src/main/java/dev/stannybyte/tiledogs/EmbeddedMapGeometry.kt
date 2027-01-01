package dev.stannybyte.tiledogs

import kotlin.math.*

/** Geometry only; no SDK/runtime dependency and no exact GPS assertions. */
internal data class MapCoordinate(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
    }
    override fun toString() = "MapCoordinate(redacted)"
}

internal data class LocalMapPin(val id: String, val point: MapCoordinate, val radiusMetres: Double?) {
    override fun toString() = "LocalMapPin(redacted)"
}

internal object MapGeometry {
    private const val EARTH_RADIUS = 6_371_008.8

    /** An approximation of the reported accuracy radius, not a geofence or
     * collar's exact position. Suppress circles across the date line or poles
     * rather than drawing a misleading global polygon. */
    fun accuracyCircle(center: MapCoordinate, metres: Double?): List<MapCoordinate> {
        if (metres == null || !metres.isFinite() || metres <= 0 || metres > 100_000) return emptyList()
        val phi = Math.toRadians(center.latitude)
        val lambda = Math.toRadians(center.longitude)
        val delta = metres / EARTH_RADIUS
        if (abs(phi) + delta >= Math.toRadians(85.0)) return emptyList()
        val points = (0 until 48).map { index ->
            val bearing = 2 * PI * index / 48
            val lat = asin(sin(phi) * cos(delta) + cos(phi) * sin(delta) * cos(bearing))
            val lng = lambda + atan2(sin(bearing) * sin(delta) * cos(phi),
                cos(delta) - sin(phi) * sin(lat))
            val lonDegrees = Math.toDegrees(lng)
            if (lonDegrees !in -180.0..180.0) return emptyList()
            MapCoordinate(Math.toDegrees(lat), lonDegrees)
        }
        return points + points.first()
    }

    /** A unique accurate pin camera should be close; coarse reports need a wider view.
     * Cap maximum map zoom to avoid over-stating precision. */
    fun zoomForAccuracy(metres: Double?): Double = when {
        metres == null || !metres.isFinite() || metres <= 0 -> 13.0
        else -> (15.0 - log2(metres.coerceAtLeast(25.0) / 25.0)).coerceIn(4.0,16.0)
    }

    fun reportAge(reportedAt: Long, now: Long): String {
        if (reportedAt <= 0) return "No location reported"
        val seconds = ((now - reportedAt).coerceAtLeast(0L)) / 1000
        return when {
            seconds < 60 -> "Reported just now"
            seconds < 3600 -> "Reported ${seconds / 60}m ago"
            seconds < 86400 -> "Reported ${seconds / 3600}h ago"
            else -> "Reported ${seconds / 86400}d ago"
        }
    }
}

internal object MapTileOriginPolicy {
    fun permits(scheme: String, host: String, port: Int, method: String, hasUserInfo: Boolean): Boolean =
        scheme == "https" && host == "tiles.openfreemap.org" && port == 443 &&
            method == "GET" && !hasUserInfo
}
