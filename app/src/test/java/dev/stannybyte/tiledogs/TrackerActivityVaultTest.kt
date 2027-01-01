package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class TrackerActivityVaultTest {
    @Test fun optionalAcknowledgementsAndCutoffRoundTripWithoutGrantLoss() {
        val now = System.currentTimeMillis()
        val grant = CollarGrant("0123456789abcdef", "Keys", null, ByteArray(16) { 1 }, AccountTrackerRole.OWNER)
        val dog = DogCollar(UUID.randomUUID().toString(), "Keys", grant.id,
            assignmentRevision = 3, acknowledgements = listOf(TrackerAck(TrackerAckKind.STOP, now - 1, true),
                TrackerAck(TrackerAckKind.RING, now - 2)), activityClearedAt = now - 1000)
        val plain = CollarVaultCodec.encode(listOf(EnrolledCollar(dog, grant)))
        try {
            val restored = CollarVaultCodec.decode(plain)
            try { assertEquals(dog, restored.single().dog); assertArrayEquals(ByteArray(16) { 1 }, restored.single().grant.keyCopy()) }
            finally { restored.forEach { it.close() } }
            val malformed = JSONArray(String(plain)).getJSONObject(0).put("acknowledgements",
                JSONArray().put(JSONArray().put("INVALID").put(now)))
            val decoded = CollarVaultCodec.decode(JSONArray().put(malformed).toString().toByteArray())
            try { assertTrue(decoded.single().dog.acknowledgements.isEmpty()); assertEquals(grant.id, decoded.single().grant.id) }
            finally { decoded.forEach { it.close() } }
        } finally { grant.close(); plain.fill(0) }
    }

    @Test fun renameAndReauthorisePreserveHistoryReplaceAndRemoveDoNot() {
        val now = System.currentTimeMillis()
        val grant = CollarGrant("0123456789abcdef", "Keys", null, ByteArray(16), AccountTrackerRole.OWNER)
        val row = EnrolledCollar(DogCollar(UUID.randomUUID().toString(), "Keys", grant.id, assignmentRevision = 7,
            acknowledgements = listOf(TrackerAck(TrackerAckKind.RING, now)), activityClearedAt = now - 5000), grant)
        val same = CollarGrant(grant.id, "Keys", null, ByteArray(16), AccountTrackerRole.OWNER)
        val replacement = CollarGrant("1123456789abcdef", "Other", null, ByteArray(16), AccountTrackerRole.OWNER)
        try {
            val renamed = DogMutations.rename(listOf(row), row.dog.id, "Car keys").single()
            assertEquals(row.dog.acknowledgements, renamed.dog.acknowledgements)
            val refreshed = DogMutations.mergeAuthorised(listOf(renamed), listOf(same)).single()
            assertEquals(row.dog.acknowledgements, refreshed.dog.acknowledgements)
            assertEquals(row.dog.activityClearedAt, refreshed.dog.activityClearedAt)
            val changed = DogMutations.replace(listOf(refreshed), row.dog.id, replacement).single()
            assertEquals(8L, changed.dog.assignmentRevision)
            assertTrue(changed.dog.acknowledgements.isEmpty()); assertNull(changed.dog.activityClearedAt)
            assertFalse(DogMutations.current(listOf(changed), row.dog.id, 7L) {
                throw AssertionError("Retired assignment cannot record")
            }.accepted)
            assertTrue(DogMutations.remove(listOf(changed), row.dog.id).isEmpty())
        } finally { grant.close(); same.close(); replacement.close() }
    }

    @Test fun maxItemsAndBoundedAcknowledgementsFitOriginalProfileEnvelope() {
        val now = System.currentTimeMillis()
        val entries = (1L..AckHistory.MAX_ENTRIES.toLong()).map { TrackerAck(TrackerAckKind.STOP, now - it, true) }
        val rows = (0 until CollarVaultCodec.MAX_ROWS).map { i ->
            val grant = CollarGrant("synthetic-" + i.toString().padStart(2, '0') + "x".repeat(116), "界".repeat(100), null, ByteArray(16), AccountTrackerRole.OWNER)
            EnrolledCollar(DogCollar(UUID.randomUUID().toString(), "界".repeat(100), grant.id,
                acknowledgements = entries), grant)
        }
        val plain = CollarVaultCodec.encode(rows)
        try { assertTrue(plain.size <= CollarVaultCodec.MAX_PLAINTEXT_BYTES) }
        finally { plain.fill(0); rows.forEach { it.close() } }
    }
}
