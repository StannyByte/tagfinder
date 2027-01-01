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
        .put("title", "Synthetic collar").put("seenAt", 10_000L).put("rssi", -65)
        .put("authKey", Base64.getEncoder().encodeToString(key))
    private fun rowBytes(row: JSONObject) = JSONArray().put(row).toString().toByteArray(Charsets.UTF_8)

    @Test fun proofV1RecordMigratesWithoutNewLoginOrLosingKey() {
        val rows = CollarVaultCodec.decode(rowBytes(legacyRow()))
        try {
            val record = rows.single()
            assertEquals(dogId, record.dog.id)
            assertEquals("Synthetic", record.dog.name)
            assertEquals(0L, record.dog.assignmentRevision)
            assertEquals(RingSound.FIND,record.dog.ringSound)
            assertNull(record.dog.photoRevision)
            assertNull(record.dog.phoneSighting)
            assertNull(record.dog.battery)
            assertEquals(10_000L, record.dog.seenAt)
            assertEquals(-65, record.dog.rssi)
            assertNull(record.dog.signalAt) // pre-split cached signal age is unknown
            val restored = record.grant.keyCopy()
            try { assertArrayEquals(key, restored) } finally { restored.fill(0) }
            val upgraded = CollarVaultCodec.encode(rows)
            try {
                assertEquals(2, JSONArray(String(upgraded, Charsets.UTF_8)).getJSONObject(0).getInt("profileVersion"))
            } finally { upgraded.fill(0) }
        } finally { rows.forEach { it.close() } }
    }

    @Test fun photoAndAssignmentMetadataRoundTripInEncryptedPayloadCodec() {
        val dog = DogCollar(dogId, "Synthetic", "0011223344556677", 10_000, -50,
            photoRevision = photoId, assignmentRevision = 4, ringSound=RingSound.ONE_BIP, verifiedRingSounds=setOf(RingSound.ONE_BIP,RingSound.TWO_BIP),
            phoneSighting = PhoneSighting(0.0, 0.0, 15f, 9_950L, 10_000L),
            battery = BatteryReading(BatterySource.STANDARD_BLE, 10_100L, percent = 42))
        val row = EnrolledCollar(dog, CollarGrant(dog.transportId, "Synthetic collar", null, key.copyOf()))
        val plain = CollarVaultCodec.encode(listOf(row))
        try {
            val restored = CollarVaultCodec.decode(plain)
            try {
                assertEquals(dog, restored.single().dog)
                val restoredKey = restored.single().grant.keyCopy()
                try { assertArrayEquals(key, restoredKey) } finally { restoredKey.fill(0) }
                assertEquals("DogCollar(redacted)", restored.single().dog.toString())
            } finally { restored.forEach { it.close() } }
        } finally { plain.fill(0); row.close() }
    }

    @Test fun optionalBrokenPhotoOrMetadataNeverLosesValidGrant() {
        val broken = legacyRow().put("profileVersion", 2).put("assignmentRevision", 1L)
            .put("photoRevision", "../fixture.jpg").put("rssi", -999)
            .put("metadata", JSONObject().put("battery", JSONObject().put("source", "INVALID")))
        val restored = CollarVaultCodec.decode(rowBytes(broken))
        try {
            assertNull(restored.single().dog.photoRevision)
            assertNull(restored.single().dog.battery)
            assertNull(restored.single().dog.rssi)
            val restoredKey = restored.single().grant.keyCopy()
            try { assertArrayEquals(key, restoredKey) } finally { restoredKey.fill(0) }
        } finally { restored.forEach { it.close() } }
    }

    @Test fun unknownOptionalRingSoundFallsBackToFindWithoutLosingGrant() {
        val row=legacyRow().put("profileVersion",2).put("assignmentRevision",2L).put("ringSound","fictional")
        val decoded=CollarVaultCodec.decode(rowBytes(row))
        try {
            assertEquals(RingSound.FIND,decoded.single().dog.ringSound)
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
        )
        for (row in invalidRows) {
            val error = assertThrows(OperationFailure::class.java) { CollarVaultCodec.decode(rowBytes(row)) }
            assertEquals("VAULT_INVALID", error.code)
            assertEquals("Stored authorisation could not be opened.", error.message)
        }
    }
    @Test fun unverifiedStoredSoundNeverBecomesRoutineRing() {
        val row=legacyRow().put("profileVersion",2).put("assignmentRevision",2L)
            .put("ringSound",RingSound.FIVE_BIP.name)
            .put("verifiedRingSounds",JSONArray().put(RingSound.ONE_BIP.name).put("fictional"))
        val restored=CollarVaultCodec.decode(JSONArray().put(row).toString().toByteArray())
        try{
            assertEquals(RingSound.FIND,restored.single().dog.ringSound)
            assertEquals(setOf(RingSound.ONE_BIP),restored.single().dog.verifiedRingSounds)
        }finally{restored.forEach{it.close()}}
    }
}
