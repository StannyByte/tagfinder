package dev.stannybyte.tiledogs

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class OwnerCardTest {
    private val dogId = "00000000-0000-4000-8000-000000000001"
    private val transportId = "0011223344556677"
    private val key = ByteArray(16) { it.toByte() }
    private val ownerNote = "Found this? Contact Sam · sam@example.com · 07700 900123\nReward offered 🐕"

    private fun grant(id: String = transportId, title: String = "Keys") =
        CollarGrant(id, title, null, key.copyOf(), AccountTrackerRole.OWNER)

    private fun row(note: String? = null, configure: (DogCollar) -> DogCollar = { it }): EnrolledCollar {
        val g = grant()
        return EnrolledCollar(configure(DogCollar(dogId, "Keys", transportId,
            seenAt = 10_000L, rssi = -55, assignmentRevision = 3L, ownerContactNote = note)), g)
    }

    private fun v2Row(extra: (JSONObject) -> JSONObject = { it }) = extra(JSONObject()
        .put("profileVersion", 2).put("dogId", dogId).put("name", "Keys")
        .put("transportId", transportId).put("title", "Keys").put("address", JSONObject.NULL)
        .put("seenAt", 10_000L).put("rssi", -55).put("assignmentRevision", 3L)
        .put("accountRole", "OWNER").put("authKey", Base64.getEncoder().encodeToString(key)))

    private fun decodeRows(vararg rows: JSONObject): List<EnrolledCollar> =
        CollarVaultCodec.decode(JSONArray().put(rows[0]).also { array ->
            rows.drop(1).forEach { array.put(it) }
        }.toString().toByteArray(Charsets.UTF_8))

    private fun encodedJson(rows: List<EnrolledCollar>): JSONObject {
        val plain = CollarVaultCodec.encode(rows)
        try { return JSONArray(String(plain, Charsets.UTF_8)).getJSONObject(0) }
        finally { plain.fill(0) }
    }

    @Test fun noteValidationCleansAndBoundsOwnerText() {
        assertNull(OwnerCard.normalizeNote(null))
        assertNull(OwnerCard.normalizeNote("  \r\n\t \u0000 \uFEFF "))
        assertEquals("Found this? Contact Sam\nCall 07700 900123",
            OwnerCard.normalizeNote("  Found this? Contact Sam  \r\n\tCall\t07700 900123\u0007  "))
        assertEquals("Line\none\ntwo", OwnerCard.normalizeNote("Line\u2028one\u2029two"))

        val max = "A".repeat(OwnerCard.MAX_NOTE_LENGTH)
        assertEquals(max, OwnerCard.validatedNote(max))
        val over = assertThrows(OperationFailure::class.java) {
            OwnerCard.validatedNote("A".repeat(OwnerCard.MAX_NOTE_LENGTH + 1))
        }
        assertEquals("OWNER_NOTE_INVALID", over.code)
        assertNull(OwnerCard.validatedNote("   "))

        // Emoji count as single characters and are never split when limiting input.
        val emoji = "🐕".repeat(OwnerCard.MAX_NOTE_LENGTH)
        assertEquals(emoji, OwnerCard.validatedNote(emoji))
        assertThrows(OperationFailure::class.java) {
            OwnerCard.validatedNote(emoji + "🐕")
        }
        val limited = OwnerCard.limitInput("🐕".repeat(OwnerCard.MAX_NOTE_LENGTH + 5))
        assertEquals(OwnerCard.MAX_NOTE_LENGTH, OwnerCard.lengthOf(limited))
        assertFalse(Character.isHighSurrogate(limited.last()))
        assertTrue(OwnerCard.isStoredNoteValid("Sam · sam@example.com"))
        assertFalse(OwnerCard.isStoredNoteValid(" Sam"))
        assertFalse(OwnerCard.isStoredNoteValid("Sam\u0001"))
        assertFalse(OwnerCard.isStoredNoteValid("A".repeat(OwnerCard.MAX_NOTE_LENGTH + 1)))
        assertEquals("Tag Finder owner note — not Tile Lost & Found registry", OwnerCard.LABEL)
    }

    @Test fun qrPayloadContainsOnlyOwnerNoteAndDecodesOffline() {
        val payload = OwnerCard.qrPayload("  $ownerNote  ")
        assertEquals(ownerNote, payload)
        assertFalse(payload.contains(dogId))
        assertFalse(payload.contains(transportId))
        assertFalse(payload.contains(Base64.getEncoder().encodeToString(key)))
        assertFalse(payload.contains("authKey"))
        assertFalse(payload.contains(OwnerCard.LABEL))

        val matrix = OwnerCard.matrix(payload)
        assertEquals(matrix.width, matrix.height)
        assertTrue(matrix.width >= 21)
        // Scale the raw module matrix for the test decoder, like the UI/card renderer does.
        val scale = 6
        val w = matrix.width * scale; val h = matrix.height * scale
        val pixels = IntArray(w * h) { index ->
            if (matrix.get((index % w) / scale, (index / w) / scale)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, pixels))))
        assertEquals(ownerNote, decoded.text)
        assertEquals(decoded.text, payload)

        val share = OwnerCard.shareText(payload)
        assertTrue(share.contains(ownerNote))
        assertTrue(share.contains(OwnerCard.LABEL))
        assertFalse(share.contains(dogId))
        assertFalse(share.contains(transportId))
    }

    @Test fun noteRoundTripsInVaultCodecAndClearOmitsOptionalField() {
        val noted = row(note = ownerNote)
        try {
            val raw = encodedJson(listOf(noted))
            assertEquals(ownerNote, raw.getString("ownerNote"))
            val plain = CollarVaultCodec.encode(listOf(noted))
            val restored = try { CollarVaultCodec.decode(plain) } finally { plain.fill(0) }
            try {
                val dog = restored.single().dog
                assertEquals(ownerNote, dog.ownerContactNote)
                assertEquals(3L, dog.assignmentRevision)
                assertEquals(transportId, dog.transportId)
                assertArrayEquals(key, restored.single().grant.keyCopy())
            } finally { restored.forEach { it.close() } }
        } finally { noted.close() }

        val cleared = row(note = null)
        try {
            assertFalse(encodedJson(listOf(cleared)).has("ownerNote"))
            val decoded = decodeRows(v2Row())
            try {
                assertNull(decoded.single().dog.ownerContactNote)
                assertArrayEquals(key, decoded.single().grant.keyCopy())
            } finally { decoded.forEach { it.close() } }
        } finally { cleared.close() }
    }

    @Test fun malformedOptionalStoredNoteNeverLosesValidGrant() {
        val cases = listOf(
            v2Row().put("ownerNote", JSONObject.NULL),
            v2Row().put("ownerNote", 42),
            v2Row().put("ownerNote", JSONArray().put("note")),
            v2Row().put("ownerNote", "A".repeat(OwnerCard.MAX_NOTE_LENGTH + 1)),
            v2Row().put("ownerNote", ""),
        )
        for (case in cases) {
            val decoded = decodeRows(case)
            try {
                assertNull(decoded.single().dog.ownerContactNote)
                assertArrayEquals(key, decoded.single().grant.keyCopy())
            } finally { decoded.forEach { it.close() } }
        }
        // Stored text is cleaned on read rather than failing the vault.
        val legacyRaw = decodeRows(v2Row().put("ownerNote", "  Sam  \r\n Call 07700 900123 "))
        try {
            assertEquals("Sam\nCall 07700 900123", legacyRaw.single().dog.ownerContactNote)
        } finally { legacyRaw.forEach { it.close() } }

        val invalid = row(note = "A".repeat(OwnerCard.MAX_NOTE_LENGTH + 1))
        try {
            assertThrows(OperationFailure::class.java) { CollarVaultCodec.encode(listOf(invalid)) }
        } finally { invalid.close() }
    }

    @Test fun setAndClearNoteKeepsAssignmentAndRejectsStaleOrHiddenRows() {
        val battery = BatteryReading(BatterySource.STANDARD_BLE, 10_100L, percent = 80)
        val original = row(configure = { it.copy(battery = battery) })
        try {
            val rows = listOf(original)
            val saved = DogMutations.current(rows, dogId, 3L) { it.copy(ownerContactNote = ownerNote) }
            assertTrue(saved.accepted); assertTrue(saved.changed)
            val savedDog = saved.rows.single().dog
            assertEquals(ownerNote, savedDog.ownerContactNote)
            assertEquals(3L, savedDog.assignmentRevision)
            assertEquals(battery, savedDog.battery)
            assertEquals(10_000L, savedDog.seenAt)
            assertEquals(-55, savedDog.rssi)
            assertEquals(transportId, savedDog.transportId)

            val unchanged = DogMutations.current(saved.rows, dogId, 3L) { it.copy(ownerContactNote = ownerNote) }
            assertTrue(unchanged.accepted); assertFalse(unchanged.changed)

            val cleared = DogMutations.current(saved.rows, dogId, 3L) { it.copy(ownerContactNote = null) }
            assertTrue(cleared.accepted); assertTrue(cleared.changed)
            assertNull(cleared.rows.single().dog.ownerContactNote)
            assertEquals(3L, cleared.rows.single().dog.assignmentRevision)

            val stale = DogMutations.current(saved.rows, dogId, 2L) {
                throw AssertionError("Stale note update must not run")
            }
            assertFalse(stale.accepted); assertFalse(stale.changed)
            assertEquals(ownerNote, saved.rows.single().dog.ownerContactNote)

            val hidden = row(configure = { it.copy(hiddenLocally = true, ownerContactNote = ownerNote) })
            try {
                val hiddenUpdate = DogMutations.current(listOf(hidden), dogId, 3L) {
                    throw AssertionError("Hidden note update must not run")
                }
                assertFalse(hiddenUpdate.accepted); assertFalse(hiddenUpdate.changed)
                assertEquals(ownerNote, hidden.dog.ownerContactNote)
            } finally { hidden.close() }
        } finally { original.close() }
    }

    @Test fun renameHideAndSameTrackerReauthPreserveNoteButReplacementClearsIt() {
        val noted = row(note = ownerNote, configure = { it.copy(deviceInfo = TrackerDeviceInfo(
            TrackerDeviceInfoCodec.MIN_DATE_MS, model = "Tile Mate")) })
        val freshGrant = grant(id = "grant-2", title = "Replacement")
        val sameGrant = grant(id = transportId, title = "Keys")
        try {
            val renamed = DogMutations.rename(listOf(noted), dogId, "New name")
            assertEquals("New name", renamed.single().dog.name)
            assertEquals(ownerNote, renamed.single().dog.ownerContactNote)

            val visibility = DogMutations.visibility(listOf(noted), dogId, 3L, hidden = true)
            assertEquals(ownerNote, visibility.single().dog.ownerContactNote)
            val restored = DogMutations.visibility(visibility, dogId, 4L, hidden = false)
            assertEquals(ownerNote, restored.single().dog.ownerContactNote)

            val reauthed = DogMutations.replace(listOf(noted), dogId, sameGrant)
            assertEquals(ownerNote, reauthed.single().dog.ownerContactNote)
            assertEquals(3L, reauthed.single().dog.assignmentRevision)

            val replaced = DogMutations.replace(listOf(noted), dogId, freshGrant)
            val newDog = replaced.single().dog
            assertNull(newDog.ownerContactNote)
            assertEquals("grant-2", newDog.transportId)
            assertEquals(4L, newDog.assignmentRevision)
            assertEquals("Keys", newDog.name)

            val merged = DogMutations.mergeAuthorised(listOf(noted), listOf(sameGrant))
            assertEquals(ownerNote, merged.single().dog.ownerContactNote)
        } finally {
            noted.close(); freshGrant.close(); sameGrant.close()
        }
    }
}
