package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class CollarVaultCodecTest {
    private val dogId = "00000000-0000-4000-8000-000000000001"
    private val photoId = "00000000-0000-4000-8000-000000000002"
    private val key = ByteArray(16) { it.toByte() }
    private fun legacyRow() = JSONObject()
        .put("dogId", dogId).put("name", "Synthetic").put("transportId", "0011223344556677")
        .put("title", "Synthetic tracker").put("seenAt", 10_000L).put("rssi", -65)
        .put("authKey", Base64.getEncoder().encodeToString(key))
    private fun rowBytes(row: JSONObject) = JSONArray().put(row).toString().toByteArray(Charsets.UTF_8)

    @Test fun proofV1RecordMigratesWithoutNewLoginOrLosingKey() {
        val rows = CollarVaultCodec.decode(rowBytes(legacyRow()))
        try {
            val record = rows.single()
            assertEquals(dogId, record.dog.id)
            assertEquals("Synthetic", record.dog.name)
            assertEquals(AccountTrackerRole.LEGACY, record.grant.accountRole)
            assertEquals(0L, record.dog.assignmentRevision)
            assertNull(record.dog.photoRevision)
            assertNull(record.dog.phoneSighting)
            assertNull(record.dog.battery)
            assertNull(record.dog.deviceInfo)
            assertEquals(10_000L, record.dog.seenAt)
            assertEquals(-65, record.dog.rssi)
            assertNull(record.dog.signalAt) // pre-split cached signal age is unknown
            val restored = record.grant.keyCopy()
            try { assertArrayEquals(key, restored) } finally { restored.fill(0) }
            val upgraded = CollarVaultCodec.encode(rows)
            try {
                val upgradedRow=JSONArray(String(upgraded, Charsets.UTF_8)).getJSONObject(0)
                assertEquals(2, upgradedRow.getInt("profileVersion"))
                assertEquals("LEGACY",upgradedRow.getString("accountRole"))
                val reopened=CollarVaultCodec.decode(upgraded)
                try {
                    assertEquals(AccountTrackerRole.LEGACY,reopened.single().grant.accountRole)
                    assertArrayEquals(key,reopened.single().grant.keyCopy())
                }finally{reopened.forEach{it.close()}}
            } finally { upgraded.fill(0) }
        } finally { rows.forEach { it.close() } }
    }

    @Test fun photoAndAssignmentMetadataRoundTripInEncryptedPayloadCodec() {
        val dog = DogCollar(dogId, "Synthetic", "0011223344556677", 10_000, -50,
            photoRevision = photoId, assignmentRevision = 4,
            phoneSighting = PhoneSighting(0.0, 0.0, 15f, 9_950L, 10_000L),
            battery = BatteryReading(BatterySource.STANDARD_BLE, 10_100L, percent = 42),
            deviceInfo=TrackerDeviceInfo(1_600_000_000_000L,model="Tile Pro",firmware="1.2"))
        val row = EnrolledCollar(dog, CollarGrant(dog.transportId, "Synthetic tracker", null, key.copyOf(), AccountTrackerRole.OWNER))
        val plain = CollarVaultCodec.encode(listOf(row))
        try {
            val restored = CollarVaultCodec.decode(plain)
            try {
                assertEquals(dog, restored.single().dog)
                assertEquals(AccountTrackerRole.OWNER,restored.single().grant.accountRole)
                val restoredKey = restored.single().grant.keyCopy()
                try { assertArrayEquals(key, restoredKey) } finally { restoredKey.fill(0) }
                assertEquals("TrackerRecord(redacted)", restored.single().dog.toString())
            } finally { restored.forEach { it.close() } }
        } finally { plain.fill(0); row.close() }
    }

    @Test fun optionalBrokenPhotoOrMetadataNeverLosesValidGrant() {
        val broken = legacyRow().put("profileVersion", 2).put("assignmentRevision", 1L)
            .put("photoRevision", "../fixture.jpg").put("rssi", -999)
            .put("metadata", JSONObject().put("battery", JSONObject().put("source", "INVALID")))
            .put("deviceInfo", JSONObject().put("fetchedAt","invalid").put("model","Tile Pro"))
        val restored = CollarVaultCodec.decode(rowBytes(broken))
        try {
            assertNull(restored.single().dog.photoRevision)
            assertNull(restored.single().dog.battery)
            assertNull(restored.single().dog.deviceInfo)
            assertNull(restored.single().dog.rssi)
            val restoredKey = restored.single().grant.keyCopy()
            try { assertArrayEquals(key, restoredKey) } finally { restoredKey.fill(0) }
        } finally { restored.forEach { it.close() } }
    }

    @Test fun legacyRingSoundKeysAreIgnoredWithoutLosingGrantOrProfile() {
        val row=legacyRow().put("profileVersion",2).put("assignmentRevision",2L)
            .put("ringSound","FIVE_BIP")
            .put("verifiedRingSounds",JSONArray().put("ONE_BIP").put("fictional"))
        val decoded=CollarVaultCodec.decode(rowBytes(row))
        try {
            val record=decoded.single()
            assertEquals("Synthetic",record.dog.name)
            assertEquals(2L,record.dog.assignmentRevision)
            val restored=record.grant.keyCopy()
            try { assertArrayEquals(key,restored) } finally { restored.fill(0) }
            val encoded=CollarVaultCodec.encode(decoded)
            try {
                val upgradedRow=JSONArray(String(encoded,Charsets.UTF_8)).getJSONObject(0)
                assertFalse(upgradedRow.has("ringSound"))
                assertFalse(upgradedRow.has("verifiedRingSounds"))
            } finally { encoded.fill(0) }
        }
        finally { decoded.forEach{it.close()} }
    }

    @Test fun malformedLegacyRingSoundFieldsAreIgnoredWithoutLosingGrant() {
        val row=legacyRow().put("profileVersion",2).put("assignmentRevision",2L)
            .put("ringSound",JSONObject().put("unknown",true))
            .put("verifiedRingSounds","fictional")
        val decoded=CollarVaultCodec.decode(rowBytes(row))
        try {
            assertEquals("Synthetic",decoded.single().dog.name)
            val restored=decoded.single().grant.keyCopy()
            try { assertArrayEquals(key,restored) } finally { restored.fill(0) }
        }
        finally { decoded.forEach{it.close()} }
    }

    @Test fun malformedIdentityOrRevisionRejectedWithRedactedError() {
        val invalidRows = listOf(
            legacyRow().put("dogId", "../fixture"),
            legacyRow().put("profileVersion", 99),
            legacyRow().put("profileVersion", 2).put("assignmentRevision", -1L),
            legacyRow().put("profileVersion", 2),
            legacyRow().put("authKey", "synthetic-invalid-key"),
            legacyRow().put("accountRole", "SHARED"),
            legacyRow().put("accountRole", "UNKNOWN"),
            legacyRow().put("accountRole", "unsupported"),
            legacyRow().put("accountRole", JSONObject.NULL),
        )
        for (row in invalidRows) {
            val error = assertThrows(OperationFailure::class.java) { CollarVaultCodec.decode(rowBytes(row)) }
            assertEquals("VAULT_INVALID", error.code)
            assertEquals("Stored authorisation could not be opened.", error.message)
        }
    }
}
