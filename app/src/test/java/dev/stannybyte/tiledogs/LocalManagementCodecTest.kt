package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class LocalManagementCodecTest {
    private val dogId = "00000000-0000-4000-8000-000000000001"
    private val photoId = "00000000-0000-4000-8000-000000000002"
    private val transportId = "0011223344556677"
    private val key = ByteArray(16) { it.toByte() }

    private fun legacyRow() = JSONObject()
        .put("dogId", dogId).put("name", "Synthetic").put("transportId", transportId)
        .put("title", "Synthetic tracker").put("seenAt", 10_000L).put("rssi", -65)
        .put("authKey", Base64.getEncoder().encodeToString(key))
    private fun v2Row() = legacyRow().put("profileVersion", 2).put("assignmentRevision", 0L)
    private fun decodeRow(row: JSONObject) = CollarVaultCodec.decode(
        JSONArray().put(row).toString().toByteArray(Charsets.UTF_8))
    private fun encodedRow(rows: List<EnrolledCollar>): JSONObject {
        val bytes = CollarVaultCodec.encode(rows)
        try {
            return JSONArray(String(bytes, Charsets.UTF_8)).getJSONObject(0)
        } finally {
            bytes.fill(0)
        }
    }
    private fun assertKeyPreserved(record: EnrolledCollar) {
        val restored = record.grant.keyCopy()
        try { assertArrayEquals(key, restored) } finally { restored.fill(0) }
    }

    @Test fun legacyRowsDefaultToVisibleWithoutLocalNote() {
        // Missing fields mean older vaults were all visible with no local note.
        val rows = decodeRow(legacyRow())
        try {
            assertFalse(rows.single().dog.hiddenLocally)
            assertNull(rows.single().dog.localBatteryReplacedAt)
            assertKeyPreserved(rows.single())
        } finally {
            rows.forEach { it.close() }
        }
        val visibleRow = decodeRow(legacyRow())
        try {
            val encoded = encodedRow(visibleRow)
            assertFalse(encoded.has("hiddenLocally"))
            assertFalse(encoded.has("localBatteryReplacedAt"))
        } finally {
            visibleRow.forEach { it.close() }
        }
    }

    @Test fun explicitVisibleAndHiddenRoundTripWithLocalNote() {
        val note = System.currentTimeMillis() - 60_000L
        val info = TrackerDeviceInfo(TrackerDeviceInfoCodec.MIN_DATE_MS, model = "Tile Pro")
        val visibleDog = DogCollar(dogId, "Synthetic", transportId, 10_000L, -65,
            photoRevision = photoId, assignmentRevision = 2L)
        val visibleRow = EnrolledCollar(visibleDog,
            CollarGrant(transportId, "Synthetic tracker", null, key.copyOf(), AccountTrackerRole.OWNER))
        try {
            val rawVisible = encodedRow(listOf(visibleRow))
            assertFalse(rawVisible.has("hiddenLocally"))
            assertFalse(rawVisible.has("localBatteryReplacedAt"))
        } finally {
            visibleRow.close()
        }

        // Explicit false written by a future/older writer still means visible.
        val explicitFalse = decodeRow(v2Row().put("hiddenLocally", false))
        try {
            assertFalse(explicitFalse.single().dog.hiddenLocally)
            assertFalse(encodedRow(explicitFalse).has("hiddenLocally"))
        } finally {
            explicitFalse.forEach { it.close() }
        }

        val hiddenDog = DogCollar(dogId, "Synthetic", transportId, 10_000L, -65,
            photoRevision = photoId, assignmentRevision = 4L,
            deviceInfo = info, hiddenLocally = true, localBatteryReplacedAt = note)
        val hiddenRow = EnrolledCollar(hiddenDog,
            CollarGrant(transportId, "Synthetic tracker", null, key.copyOf(), AccountTrackerRole.OWNER))
        try {
            val rawHidden = encodedRow(listOf(hiddenRow))
            assertEquals(true, rawHidden.getBoolean("hiddenLocally"))
            assertEquals(note, rawHidden.getLong("localBatteryReplacedAt"))
            val decoded = CollarVaultCodec.decode(
                JSONArray().put(rawHidden).toString().toByteArray(Charsets.UTF_8))
            try {
                val restored = decoded.single()
                assertTrue(restored.dog.hiddenLocally)
                assertEquals(note, restored.dog.localBatteryReplacedAt)
                assertEquals(hiddenDog, restored.dog)
                assertEquals("Synthetic", restored.dog.name)
                assertKeyPreserved(restored)
            } finally {
                decoded.forEach { it.close() }
            }
        } finally {
            hiddenRow.close()
        }
    }

    @Test fun malformedVisibilityFailsClosedAsHiddenWithoutLosingGrant() {
        val malformed = listOf<Any>(
            "false", 1L, 0, JSONObject.NULL, JSONObject(), JSONArray(), true,
        )
        for (value in malformed) {
            val rows = decodeRow(v2Row().put("hiddenLocally", value))
            try {
                val record = rows.single()
                assertTrue("hiddenLocally=$value must fail closed", record.dog.hiddenLocally)
                assertEquals("Synthetic", record.dog.name)
                assertKeyPreserved(record)
            } finally {
                rows.forEach { it.close() }
            }
        }
    }

    @Test fun batteryReplacementNoteRejectsInvalidTypesAndBoundsWithoutLosingGrant() {
        val now = System.currentTimeMillis()
        val valid = listOf(now - 1_000L, TrackerDeviceInfoCodec.MIN_DATE_MS, now - 1L)
        for (at in valid) {
            val rows = decodeRow(v2Row().put("localBatteryReplacedAt", at))
            try {
                assertEquals(at, rows.single().dog.localBatteryReplacedAt)
                assertFalse(rows.single().dog.hiddenLocally)
                assertKeyPreserved(rows.single())
            } finally {
                rows.forEach { it.close() }
            }
        }
        val invalid = listOf<Any>(
            TrackerDeviceInfoCodec.MIN_DATE_MS - 1L,
            now + 86_400_000L,
            "123", 123.5, true, JSONObject.NULL, JSONObject(),
        )
        for (value in invalid) {
            val rows = decodeRow(v2Row().put("localBatteryReplacedAt", value))
            try {
                assertNull("localBatteryReplacedAt=$value must be ignored", rows.single().dog.localBatteryReplacedAt)
                assertEquals("Synthetic", rows.single().dog.name)
                assertFalse(rows.single().dog.hiddenLocally)
                assertKeyPreserved(rows.single())
            } finally {
                rows.forEach { it.close() }
            }
        }
    }

    @Test fun malformedOptionalNoteNeverDisturbsHiddenStateOrRadioMetadata() {
        val row = v2Row()
            .put("assignmentRevision", 3L)
            .put("hiddenLocally", true)
            .put("localBatteryReplacedAt", "not-a-timestamp")
            .put("ringSound", "ONE_BIP")
            .put("verifiedRingSounds", JSONArray().put("ONE_BIP"))
        val rows = decodeRow(row)
        try {
            val record = rows.single()
            assertTrue(record.dog.hiddenLocally)
            assertNull(record.dog.localBatteryReplacedAt)
            assertEquals(3L, record.dog.assignmentRevision)
            assertEquals("Synthetic", record.dog.name)
            assertKeyPreserved(record)
        } finally {
            rows.forEach { it.close() }
        }
    }

    @Test fun unrepresentableLocalNoteIsOmittedRatherThanFailingOrCorruptingGrant() {
        val old = DogCollar(dogId, "Old note", transportId, 10_000L, -65,
            localBatteryReplacedAt = TrackerDeviceInfoCodec.MIN_DATE_MS - 1L)
        val future = DogCollar("00000000-0000-4000-8000-000000000003", "Future note",
            "0011223344556603", 10_000L, -60,
            localBatteryReplacedAt = System.currentTimeMillis() + 86_400_000L)
        val rows = listOf(
            EnrolledCollar(old, CollarGrant(transportId, "Old note", null, key.copyOf(), AccountTrackerRole.OWNER)),
            EnrolledCollar(future, CollarGrant(future.transportId, "Future note", null, key.copyOf(), AccountTrackerRole.OWNER)),
        )
        try {
            val bytes = CollarVaultCodec.encode(rows)
            try {
                val array = JSONArray(String(bytes, Charsets.UTF_8))
                for (index in 0 until array.length()) {
                    assertFalse(array.getJSONObject(index).has("localBatteryReplacedAt"))
                }
            } finally {
                bytes.fill(0)
            }
            val decoded = CollarVaultCodec.decode(
                CollarVaultCodec.encode(rows))
            try {
                assertEquals(2, decoded.size)
                assertTrue(decoded.all { it.dog.localBatteryReplacedAt == null })
                decoded.forEach { assertKeyPreserved(it) }
            } finally {
                decoded.forEach { it.close() }
            }
        } finally {
            rows.forEach { it.close() }
        }
    }
}
