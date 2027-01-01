package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrackerActivityHistoryTest {
    private val now = 1_800_000_000_000L
    private fun ack(at: Long, kind: TrackerAckKind = TrackerAckKind.RING) = TrackerAck(kind, at)
    private fun report(at: Long, fetch: Long = now, lat: Double = 1.0) =
        TileNetworkReport(lat, 2.0, 35.0, at, fetch)

    @Test fun acknowledgementsAreDistinctNewestFirstAndBounded() {
        val entries = (1L..50L).map { ack(now - it) } + ack(now - 1) +
            ack(now - ActivityRetention.WINDOW_MS - 1) + ack(now + ActivityRetention.CLOCK_TOLERANCE_MS + 1)
        val retained = AckHistory.retain(entries, now)
        assertEquals(AckHistory.MAX_ENTRIES, retained.size)
        assertEquals(ack(now - 1), retained.first())
        assertEquals(ack(now - AckHistory.MAX_ENTRIES), retained.last())
        assertEquals(retained, AckHistory.retain(retained, now))
    }

    @Test fun acknowledgementQueuedBeforeClearCannotResurrectHistory() {
        val clearAt = now - 100
        assertNull(AckHistory.append(emptyList(), clearAt, ack(clearAt - 1), now))
        assertNull(AckHistory.append(emptyList(), clearAt, ack(clearAt), now))
        val new = ack(clearAt + 1, TrackerAckKind.STOP)
        assertEquals(listOf(new), AckHistory.append(listOf(ack(clearAt - 2)), clearAt, new, now))
    }

    @Test fun verifiedStopAndRingAtSameTimeAreDifferentEvents() {
        val entries = AckHistory.retain(listOf(ack(now), ack(now, TrackerAckKind.STOP), ack(now)), now)
        assertEquals(setOf(TrackerAckKind.RING, TrackerAckKind.STOP), entries.map { it.kind }.toSet())
        assertEquals(2, entries.size)
    }

    @Test fun optionalHistoryMalformedDataCannotBecomeAnAcknowledgement() {
        val raw = JSONArray().put(JSONArray().put("RING").put(now)).put(JSONArray().put("BAD").put(now))
            .put(JSONArray().put("STOP").put("$now")).put(JSONArray().put("STOP").put(-1L))
            .put(JSONArray().put("STOP").put(now - 1).put(true))
        assertEquals(listOf(ack(now), TrackerAck(TrackerAckKind.STOP, now - 1, true)), AckHistoryCodec.read(raw))
        assertEquals(AckHistoryCodec.read(raw), AckHistoryCodec.read(AckHistoryCodec.write(AckHistoryCodec.read(raw))))
    }

    @Test fun repeatedMapRefreshIsNotNewHistoryAndClearDoesNotResurrectCurrentReport() {
        val current = report(now - 1000)
        val duplicate = report(now - 1000, now + 100)
        assertTrue(ReportHistory.record(emptyList(), current, duplicate, now).isEmpty())
        val first = ReportHistory.record(emptyList(), null, current, now)
        val corrected = ReportHistory.record(first, current, duplicate, now)
        assertEquals(listOf(duplicate), corrected)
        val fresh = report(now - 500, now + 200)
        assertEquals(listOf(fresh, duplicate), ReportHistory.record(corrected, duplicate, fresh, now))
        assertEquals(listOf(fresh), ReportHistory.record(emptyList(), duplicate, fresh, now))
        assertEquals(listOf(fresh), ReportHistory.record(listOf(fresh), fresh, current, now))
    }

    @Test fun retiredAssignmentsCannotRetainOrExposeHistory() {
        val old = JSONObject().put("profile:0:old", ReportHistoryCodec.write(listOf(report(now - 100))))
            .put("profile:1:new", ReportHistoryCodec.write(listOf(report(now - 200))))
        val kept = ReportHistoryCodec.filter(old, listOf("profile:1:new"), now)
        assertFalse(kept.has("profile:0:old"))
        assertEquals(1, kept.length())
        assertEquals(now - 200, ReportHistoryCodec.read(kept.getJSONArray("profile:1:new"), now).single().reportedAt)
        assertEquals(0, ReportHistoryCodec.filter(old, emptyList(), now).length())
    }

    @Test fun worstBoundedMapHistoryFitsExistingEncryptedVault() {
        val history = JSONObject(); val latest = JSONObject()
        repeat(16) { index ->
            val key = "00000000-0000-4000-8000-${index.toString().padStart(12,'0')}:9223372036854775807:0123456789abcdef"
            val records = (1L..ReportHistory.MAX_ENTRIES.toLong()).map {
                TileNetworkReport(89.12345678901234, -179.12345678901234, Double.MAX_VALUE, now - it, now)
            }
            history.put(key, ReportHistoryCodec.write(records))
            latest.put(key, TileNetworkCodec.reportJson(records.first()))
        }
        val state = JSONObject().put("reports", latest).put("history", history).put("session", JSONObject()
            .put("clientUuid", "00000000-0000-4000-8000-000000000001").put("cookie", "\\".repeat(8192))
            .put("expiresAt", now + 1000))
        assertTrue(state.toString().toByteArray().size <= 64_000)
    }

    @Test fun mapHistoryPrunesExpiredAndBoundsPerAssignment() {
        val candidates = (1L..40L).map { report(now - it) } + report(now - ActivityRetention.WINDOW_MS - 1)
        val retained = ReportHistory.retain(candidates, now)
        assertEquals(ReportHistory.MAX_ENTRIES, retained.size)
        assertEquals(now - 1, retained.first().reportedAt)
        assertEquals(now - ReportHistory.MAX_ENTRIES, retained.last().reportedAt)
        assertEquals(retained, ReportHistoryCodec.read(ReportHistoryCodec.write(retained), now))
    }
}
