package dev.stannybyte.tiledogs

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TileNetworkCodecTest {
    @Test fun olderReportsNeverReplaceNewerObservation() {
        val older = TileNetworkReport(1.0, 2.0, 20.0, 100, 300)
        val newer = TileNetworkReport(2.0, 3.0, 10.0, 200, 250)
        assertEquals(newer, TileNetworkCodec.newer(newer, older))
        assertEquals(newer, TileNetworkCodec.newer(older, newer))
        assertEquals(newer, TileNetworkCodec.parse(TileNetworkCodec.reportJson(newer)))
        assertFalse(newer.toString().contains("2.0"))
    }

    @Test fun rejectsBadCoordinatesAndFutureTimestamp() {
        assertNull(TileNetworkCodec.parse(JSONObject("""{"latitude":100,"longitude":2,"reportedAt":1,"fetchedAt":1}""")))
        assertNull(TileNetworkCodec.parse(JSONObject("""{"latitude":2,"longitude":2,"reportedAt":100001,"fetchedAt":1}""")))
    }

    @Test fun retiredTargetIsExcludedBeforeNetwork() {
        val dog = "00000000-0000-4000-8000-000000000001"
        val old = NetworkMapTarget(dog, 1L, "0123456789abcdef")
        val replacement = NetworkMapTarget(dog, 2L, "0000000000000000")
        assertTrue(TileNetworkCodec.enrolledIntersection(listOf(old), listOf(replacement)).isEmpty())
        assertTrue(TileNetworkCodec.enrolledIntersection(listOf(old), emptyList()).isEmpty())
        assertEquals(listOf(replacement), TileNetworkCodec.enrolledIntersection(listOf(old,replacement), listOf(replacement)))
    }

    @Test fun disablingOrReplacingSessionRevokesEvenBeforeExpiry() {
        val now = 1_000L
        val session = JSONObject().put("clientUuid", "00000000-0000-4000-8000-000000000001")
            .put("cookie", "session=synthetic").put("expiresAt", 2_000)
        assertTrue(TileNetworkCodec.retainSession(session, now, true,true,true))
        assertFalse(TileNetworkCodec.retainSession(session, now, false,true,true))
        assertFalse(TileNetworkCodec.retainSession(session, now, true,false,true))
        assertFalse(TileNetworkCodec.retainSession(session, now, true,true,false))
        assertFalse(TileNetworkCodec.retainSession(session, now, true,true,true,true))
        assertFalse(TileNetworkCodec.retainSession(session, 2_000, true,true,true))
    }

    @Test fun providerSessionSurvivesBeyondOneDayUntilItsActualExpiry() {
        val now = 1_800_000_000_000L
        val expires = now + 30 * 86_400_000L
        val original = JSONObject().put("clientUuid", "00000000-0000-4000-8000-000000000001")
            .put("cookie", "session=synthetic").put("expiresAt", expires)
        val restored = JSONObject(original.toString())
        assertTrue(TileNetworkCodec.sessionValid(restored, now))
        assertTrue(TileNetworkCodec.sessionValid(restored, now + 14 * 86_400_000L))
        assertTrue(TileNetworkCodec.retainSession(restored, now + 14 * 86_400_000L, true,true,true))
        assertFalse(TileNetworkCodec.retainSession(restored, now + 14 * 86_400_000L, true,false,true))
        assertFalse(TileNetworkCodec.sessionValid(restored, expires))
        // A legacy preview's clipped expiry is authoritative; no invented extension.
        val previousExpiry = now + 86_400_000L
        assertFalse(TileNetworkCodec.sessionValid(JSONObject(original.toString()).put("expiresAt", previousExpiry), previousExpiry))
        assertFalse(TileNetworkCodec.sessionValid(JSONObject(original.toString()).put("expiresAt", expires.toString()), now))
        assertFalse(TileNetworkCodec.sessionValid(JSONObject(original.toString()).put("expiresAt", expires.toDouble() + 0.5), now))
    }

    @Test fun expiredOrMalformedSessionIsInvalid() {
        val now = 1_000L
        val session = JSONObject().put("clientUuid", "00000000-0000-4000-8000-000000000001")
            .put("cookie", "session=synthetic").put("expiresAt", 2_000)
        assertTrue(TileNetworkCodec.sessionValid(session, now))
        assertFalse(TileNetworkCodec.sessionValid(session, 2_000))
        assertFalse(TileNetworkCodec.sessionValid(session.put("cookie", "a\nb"), now))
    }
}
