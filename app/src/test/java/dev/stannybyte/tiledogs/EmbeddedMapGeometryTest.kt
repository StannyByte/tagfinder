package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class EmbeddedMapGeometryTest {
    @Test fun accuracyCircleClosesAtApproximateRadius() {
        val center = MapCoordinate(50.0, 5.0) // synthetic only
        val points = MapGeometry.accuracyCircle(center, 100.0)
        assertEquals(49, points.size)
        assertEquals(points.first(), points.last())
        val north = points.first()
        assertEquals(5.0, north.longitude, 1e-6)
        assertTrue(abs((north.latitude - center.latitude) * 111_195.0 - 100.0) < 1.0)
    }

    @Test fun unsupportedAccuracyDoesNotDrawMisleadingCircle() {
        assertTrue(MapGeometry.accuracyCircle(MapCoordinate(0.0, 0.0), null).isEmpty())
        assertTrue(MapGeometry.accuracyCircle(MapCoordinate(0.0, 179.999), 5_000.0).isEmpty())
        assertTrue(MapGeometry.accuracyCircle(MapCoordinate(84.99, 0.0), 5_000.0).isEmpty())
        assertTrue(MapGeometry.accuracyCircle(MapCoordinate(0.0, 0.0), 100_001.0).isEmpty())
    }

    @Test fun reportAgeAndCameraAreHonest() {
        assertTrue(MapGeometry.zoomForAccuracy(1_000.0) < MapGeometry.zoomForAccuracy(25.0))
        assertEquals("No location reported", MapGeometry.reportAge(0, 1000))
        assertEquals("Reported 2m ago", MapGeometry.reportAge(1000, 121_000))
        assertEquals("Reported just now", MapGeometry.reportAge(2000, 1000))
        assertFalse(MapCoordinate(2.0, 3.0).toString().contains("2.0"))
    }

    @Test fun onlyExpectedProviderHttpsGetsArePermitted() {
        assertTrue(MapTileOriginPolicy.permits("https", "tiles.openfreemap.org", 443, "GET", false))
        assertFalse(MapTileOriginPolicy.permits("http", "tiles.openfreemap.org", 80, "GET", false))
        assertFalse(MapTileOriginPolicy.permits("https", "tiles.openfreemap.org.evil.test", 443, "GET", false))
        assertFalse(MapTileOriginPolicy.permits("https", "tiles.openfreemap.org", 443, "POST", false))
        assertFalse(MapTileOriginPolicy.permits("https", "tiles.openfreemap.org", 443, "GET", true))
    }
}
