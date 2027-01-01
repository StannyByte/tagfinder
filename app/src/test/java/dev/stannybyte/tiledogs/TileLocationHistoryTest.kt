package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TileLocationHistoryTest {
    private val now = 1_800_000_000_000L
    private val start = now - TileHistoryCodec.QUERY_WINDOW_MS
    private val target = NetworkMapTarget("00000000-0000-4000-8000-000000000001", 2, "0123456789abcdef")
    private fun point(at: Any = now - 1000, id: String = target.tileId, lat: Any = 1.25) = JSONObject()
        .put("id", id).put("latitude", lat).put("longitude", -2.5).put("reportedAt", at)
    private fun response(rows: JSONArray = JSONArray().put(point())) = JSONObject()
        .put("status", "ok").put("rangeStart", start).put("rangeEnd", now).put("fetchedAt", now + 1)
        .put("history", rows).put("truncated", false)

    @Test fun acceptsOnlyRequestedWindowAndExactOwnedIdentityNoAccuracyInference() {
        val parsed = TileHistoryCodec.parseResponse(response(), target, start, now, now + 1)!!
        assertEquals(1, parsed.points.size)
        assertNull(parsed.points.single().asReport(parsed.fetchedAt).accuracyMetres)
        assertEquals(parsed, TileHistoryCodec.decode(TileHistoryCodec.encode(parsed), now + 1))
        assertNull(TileHistoryCodec.parseResponse(response(JSONArray().put(point(id = "deadbeefdeadbeef"))), target, start, now, now + 1))
        assertNull(TileHistoryCodec.parseResponse(response(JSONArray().put(point(at = now / 1000))), target, start, now, now + 1))
        assertNull(TileHistoryCodec.parseResponse(response(JSONArray().put(point(at = "$now"))), target, start, now, now + 1))
        assertNull(TileHistoryCodec.parseResponse(response(JSONArray().put(point(lat = "1.25"))), target, start, now, now + 1))
        assertNull(TileHistoryCodec.parseResponse(response(JSONArray().put(point(lat = 91.0))), target, start, now, now + 1))
        assertNull(TileHistoryCodec.parseResponse(response(JSONArray().put(point(at = start - 1))), target, start, now, now + 1))
        assertNull(TileHistoryCodec.parseResponse(response(), target, start + 1, now, now + 1))
    }

    @Test fun boundedDeduplicatedAndEmptyHistoryHonest() {
        val rows = JSONArray().put(point()).put(point()).put(point(at = now - 10))
        val parsed = TileHistoryCodec.parseResponse(response(rows), target, start, now, now + 1)!!
        assertEquals(listOf(now - 10, now - 1000), parsed.points.map { it.reportedAt })
        assertTrue(TileHistoryCodec.parseResponse(response(JSONArray()), target, start, now, now + 1)!!.points.isEmpty())
        val oversized = JSONArray().apply { repeat(TileHistoryCodec.MAX_POINTS + 1) { put(point()) } }
        assertNull(TileHistoryCodec.parseResponse(response(oversized), target, start, now, now + 1))
    }

    @Test fun sixteenMaximumPointSnapshotsFitDedicatedEncryptedCache() {
        val points = (1L..TileHistoryCodec.MAX_POINTS.toLong()).map {
            TileHistoryPoint(89.12345678901234, -179.12345678901234, now - it)
        }
        val snapshot = TileHistorySnapshot(start, now, now + 1, points, true)
        val rows = JSONObject()
        repeat(16) { i -> rows.put("00000000-0000-4000-8000-${i.toString().padStart(12, '0')}:9223372036854775807:0123456789abcdef",
            TileHistoryCodec.encode(snapshot)) }
        assertTrue(rows.toString().toByteArray().size <= 256_000)
    }

    @Test fun removedOrReplacedAssignmentAndExpiredCachePruned() {
        val snapshot = TileHistoryCodec.parseResponse(response(), target, start, now, now + 1)!!
        val raw = JSONObject().put("item:1:retired", TileHistoryCodec.encode(snapshot))
            .put("item:2:current", TileHistoryCodec.encode(snapshot))
        assertFalse(TileHistoryCodec.filter(raw, listOf("item:2:current"), now + 1).has("item:1:retired"))
        assertEquals(0, TileHistoryCodec.filter(raw, emptyList(), now + 1).length())
        assertNull(TileHistoryCodec.decode(TileHistoryCodec.encode(snapshot), now + ActivityRetention.WINDOW_MS + 2))
    }
}
