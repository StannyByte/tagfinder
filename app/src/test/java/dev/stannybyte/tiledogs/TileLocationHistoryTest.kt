package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TileLocationHistoryTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private val start = now - day
    private val target = NetworkMapTarget("00000000-0000-4000-8000-000000000001", 2, "0123456789abcdef")
    private fun point(at: Any = now - 1000, id: String = target.tileId, lat: Any = 1.25) = JSONObject()
        .put("id", id).put("latitude", lat).put("longitude", -2.5).put("reportedAt", at)
    private fun response(
        rows: JSONArray = JSONArray().put(point()),
        rangeStart: Long = start,
        rangeEnd: Long = now,
        fetchedAt: Long = now + 1,
        truncated: Boolean = false,
        providerPoints: Int? = null,
        providerComplete: Boolean? = null,
    ) = JSONObject().apply {
        put("status", "ok").put("rangeStart", rangeStart).put("rangeEnd", rangeEnd)
        put("fetchedAt", fetchedAt).put("history", rows).put("truncated", truncated)
        providerPoints?.let { put("providerPoints", it) }
        providerComplete?.let { put("providerComplete", it) }
    }

    @Test fun requestWindowsCover24h7dAnd30dOnly() {
        val end = now
        assertEquals(day, TileHistoryRange.LAST_24_HOURS.windowMs)
        assertEquals(7 * day, TileHistoryRange.LAST_7_DAYS.windowMs)
        assertEquals(30 * day, TileHistoryRange.LAST_30_DAYS.windowMs)
        assertEquals(TileHistoryCodec.MAX_QUERY_WINDOW_MS, TileHistoryRange.LAST_30_DAYS.windowMs)
        TileHistoryRange.entries.forEach { range ->
            val (windowStart, windowEnd) = TileHistoryCodec.requestWindow(range, end)
            assertEquals(end - range.windowMs, windowStart)
            assertEquals(end, windowEnd)
            assertEquals(range.windowMs, windowEnd - windowStart)
        }
        assertEquals(TileHistoryRange.DEFAULT, TileHistoryRange.LAST_24_HOURS)
        assertTrue(runCatching { TileHistoryCodec.requestWindow(TileHistoryRange.LAST_30_DAYS, 30 * day) }.isFailure)
    }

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

    @Test fun acceptsSevenAndThirtyDayWindowsAndRejectsWiderOrMismatchedRanges() {
        val weekStart = now - TileHistoryRange.LAST_7_DAYS.windowMs
        val monthStart = now - TileHistoryRange.LAST_30_DAYS.windowMs
        val week = response(rangeStart = weekStart).let {
            TileHistoryCodec.parseResponse(it, target, weekStart, now, now + 1)
        }!!
        assertEquals(TileHistoryRange.LAST_7_DAYS, week.range)
        assertEquals(weekStart, week.rangeStart)
        assertEquals(week, TileHistoryCodec.decode(TileHistoryCodec.encode(week), now + 1))
        val boundary = TileHistoryCodec.parseResponse(
            response(JSONArray().put(point(at = monthStart)), rangeStart = monthStart),
            target, monthStart, now, now + 1)!!
        assertEquals(listOf(monthStart), boundary.points.map { it.reportedAt })
        val month = response(JSONArray().put(point(at = monthStart + 1000)).put(point(at = now - 1)),
            rangeStart = monthStart).let {
            TileHistoryCodec.parseResponse(it, target, monthStart, now, now + 1)
        }!!
        assertEquals(TileHistoryRange.LAST_30_DAYS, month.range)
        assertEquals(listOf(now - 1, monthStart + 1000), month.points.map { it.reportedAt })
        assertEquals(month, TileHistoryCodec.decode(TileHistoryCodec.encode(month), now + 1))

        val tooWideStart = now - TileHistoryCodec.MAX_QUERY_WINDOW_MS - 1
        assertNull(TileHistoryCodec.parseResponse(response(rangeStart = tooWideStart),
            target, tooWideStart, now, now + 1))
        assertNull(TileHistoryCodec.parseResponse(response(rangeStart = weekStart), target, monthStart, now, now + 1))
        assertNull(TileHistoryCodec.decode(TileHistoryCodec.encode(
            TileHistorySnapshot(tooWideStart, now, now + 1, emptyList(), false)), now + 1))
    }

    @Test fun providerCountsAndPartialCompletionAreHonestAndPreserved() {
        val exact = TileHistoryCodec.parseResponse(
            response(providerPoints = 1, providerComplete = true), target, start, now, now + 1)!!
        assertEquals(1, exact.providerPoints)
        assertEquals(true, exact.providerComplete)
        assertEquals(exact, TileHistoryCodec.decode(TileHistoryCodec.encode(exact), now + 1))

        val partial = TileHistoryCodec.parseResponse(
            response(JSONArray().put(point(at = now - 1)), providerPoints = 1, providerComplete = false),
            target, start, now, now + 1)!!
        assertEquals(false, partial.providerComplete)
        val decodedPartial = TileHistoryCodec.decode(TileHistoryCodec.encode(partial), now + 1)!!
        assertEquals(false, decodedPartial.providerComplete)

        val unknown = TileHistoryCodec.parseResponse(response(), target, start, now, now + 1)!!
        assertNull(unknown.providerPoints)
        assertNull(unknown.providerComplete)
        assertEquals(unknown, TileHistoryCodec.decode(TileHistoryCodec.encode(unknown), now + 1))

        val rows = JSONArray().apply {
            repeat(TileHistoryCodec.MAX_POINTS) { i -> put(point(at = now - 1000 - i)) }
        }
        val capped = TileHistoryCodec.parseResponse(response(rows, truncated = true,
            providerPoints = 500, providerComplete = false), target, start, now, now + 1)!!
        assertEquals(TileHistoryCodec.MAX_POINTS, capped.points.size)
        assertTrue(capped.truncated)
        assertEquals(500, capped.providerPoints)
        assertEquals(false, capped.providerComplete)
        val decodedCapped = TileHistoryCodec.decode(TileHistoryCodec.encode(capped), now + 1)!!
        assertEquals(500, decodedCapped.providerPoints)
        assertEquals(capped.points, decodedCapped.points)

        val malformedCount = JSONObject(response().toString()).put("providerPoints", 0)
        assertNull(TileHistoryCodec.parseResponse(malformedCount, target, start, now, now + 1))
        val oversizedCount = JSONObject(response().toString()).put("providerPoints", TileHistoryCodec.MAX_PROVIDER_POINTS + 1)
        assertNull(TileHistoryCodec.parseResponse(oversizedCount, target, start, now, now + 1))
        val stringCount = JSONObject(response().toString()).put("providerPoints", "1")
        assertNull(TileHistoryCodec.parseResponse(stringCount, target, start, now, now + 1))
        val stringComplete = JSONObject(response().toString()).put("providerComplete", "Y")
        assertNull(TileHistoryCodec.parseResponse(stringComplete, target, start, now, now + 1))
    }

    @Test fun boundedDeduplicatedAndEmptyHistoryHonest() {
        val rows = JSONArray().put(point()).put(point()).put(point(at = now - 10))
        val parsed = TileHistoryCodec.parseResponse(response(rows), target, start, now, now + 1)!!
        assertEquals(listOf(now - 10, now - 1000), parsed.points.map { it.reportedAt })
        val empty = TileHistoryCodec.parseResponse(response(JSONArray(), providerPoints = 0,
            providerComplete = true), target, start, now, now + 1)!!
        assertTrue(empty.points.isEmpty())
        assertEquals(0, empty.providerPoints)
        assertEquals(true, empty.providerComplete)
        val oversized = JSONArray().apply { repeat(TileHistoryCodec.MAX_POINTS + 1) { put(point()) } }
        assertNull(TileHistoryCodec.parseResponse(response(oversized), target, start, now, now + 1))
    }

    @Test fun sixteenMaximumPointSnapshotsFitDedicatedEncryptedCache() {
        val points = (1L..TileHistoryCodec.MAX_POINTS.toLong()).map {
            TileHistoryPoint(89.12345678901234, -179.12345678901234, now - it)
        }
        val snapshot = TileHistorySnapshot(now - TileHistoryRange.LAST_30_DAYS.windowMs, now, now + 1,
            points, true, 500, false)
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
