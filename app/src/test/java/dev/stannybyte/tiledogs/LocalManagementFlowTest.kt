package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

/**
 * Management-flow regression coverage for the local-only management diff:
 * adopting already-owned grants, removing, hiding/restoring, preserving
 * rename/order/photo, resetting retired observations on replacement, and the
 * independent local battery-replacement note.
 */
class LocalManagementFlowTest {
    private val photo = "00000000-0000-4000-8000-000000000002"
    private val newPhoto = "00000000-0000-4000-8000-000000000003"
    private val oldNote = TrackerDeviceInfoCodec.MIN_DATE_MS + 1_000L
    private val newNote = TrackerDeviceInfoCodec.MIN_DATE_MS + 2_000L
    private val oldInfo = TrackerDeviceInfo(TrackerDeviceInfoCodec.MIN_DATE_MS + 10_000L,
        model = "Tile Pro", firmware = "1.2.3")
    private val refreshedInfo = TrackerDeviceInfo(TrackerDeviceInfoCodec.MIN_DATE_MS + 20_000L,
        model = "Tile Mate", batteryReplacedAt = TrackerDeviceInfoCodec.MIN_DATE_MS + 15_000L)
    private val replacementInfo = TrackerDeviceInfo(TrackerDeviceInfoCodec.MIN_DATE_MS + 30_000L,
        model = "Tile Slim", firmware = "2.0")

    private fun id(index: Int) = "00000000-0000-4000-8000-" + index.toString().padStart(12, '0')
    private fun address(index: Int) = "02:00:00:00:00:" + index.toString().padStart(2, '0').uppercase()

    private fun fixture(dogIndex: Int, name: String, grantIndex: Int,
                        configure: (DogCollar) -> DogCollar = { it },
                        grantInfo: TrackerDeviceInfo? = null,
                        grantAddress: String? = null): EnrolledCollar {
        val grant = CollarGrant("grant-$grantIndex", name, grantAddress,
            ByteArray(16) { (grantIndex and 0xff).toByte() }, AccountTrackerRole.OWNER, grantInfo)
        return EnrolledCollar(
            configure(DogCollar(id(dogIndex), name, grant.id, seenAt = 1_000L, rssi = -50)),
            grant,
        )
    }

    private fun rich(dogIndex: Int, name: String, grantIndex: Int,
                     configure: (DogCollar) -> DogCollar = { it },
                     grantInfo: TrackerDeviceInfo? = oldInfo,
                     grantAddress: String? = null) =
        fixture(dogIndex, name, grantIndex, { dog ->
            configure(dog.copy(
                photoRevision = photo,
                assignmentRevision = 7L,
                phoneSighting = PhoneSighting(0.0, 0.0, 15f, 950L, 1_000L),
                battery = BatteryReading(BatterySource.STANDARD_BLE, 1_100L, percent = 12),
                acknowledgements = listOf(TrackerAck(TrackerAckKind.RING, 1_000L)),
                activityClearedAt = 900L,
                deviceInfo = oldInfo,
                localBatteryReplacedAt = oldNote,
            ))
        }, grantInfo, grantAddress)

    private fun encodeDecode(rows: List<EnrolledCollar>): List<EnrolledCollar> {
        val bytes = CollarVaultCodec.encode(rows)
        try {
            return CollarVaultCodec.decode(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    @Test fun adoptingAlreadyOwnedGrantUpdatesInPlaceWithoutDuplicatesOrLostProfile() {
        val existing = rich(1, "Keys", 1, grantAddress = address(1))
        val hidden = fixture(2, "Hidden", 2, { it.copy(photoRevision = photo, hiddenLocally = true,
            assignmentRevision = 4L, localBatteryReplacedAt = oldNote) }, grantAddress = address(2))
        val refresh = CollarGrant("grant-1", "Refreshed title", address(1),
            ByteArray(16) { 3 }, AccountTrackerRole.OWNER, refreshedInfo)
        val refreshAgain = CollarGrant("grant-1", "Refreshed again", address(1),
            ByteArray(16) { 4 }, AccountTrackerRole.OWNER, refreshedInfo)
        val duplicateA = CollarGrant("grant-dup", "One", null, ByteArray(16) { 5 }, AccountTrackerRole.OWNER)
        val duplicateB = CollarGrant("grant-dup", "Two", null, ByteArray(16) { 6 }, AccountTrackerRole.OWNER)
        val addressCollision = CollarGrant("grant-collision", "Collision", address(2),
            ByteArray(16) { 7 }, AccountTrackerRole.OWNER)
        try {
            val rows = listOf(existing, hidden)
            val merged = DogMutations.mergeAuthorised(rows, listOf(refresh))
            assertEquals(2, merged.size)
            assertEquals(existing.dog.id, merged[0].dog.id)
            assertSame(hidden, merged[1])
            val dog = merged[0].dog
            assertEquals(existing.dog.id, dog.id)
            assertEquals("Keys", dog.name)
            assertEquals(photo, dog.photoRevision)
            assertEquals(7L, dog.assignmentRevision)
            assertEquals(existing.dog.phoneSighting, dog.phoneSighting)
            assertEquals(existing.dog.battery, dog.battery)
            assertEquals(existing.dog.acknowledgements, dog.acknowledgements)
            assertEquals(existing.dog.activityClearedAt, dog.activityClearedAt)
            assertEquals(oldNote, dog.localBatteryReplacedAt)
            assertFalse(dog.hiddenLocally)
            assertEquals(refreshedInfo, dog.deviceInfo)
            assertSame(refresh, merged[0].grant)

            // Repeated adoption remains one row and does not disturb hidden rows or local data.
            val mergedAgain = DogMutations.mergeAuthorised(merged, listOf(refreshAgain))
            assertEquals(2, mergedAgain.size)
            assertEquals(listOf(id(1), id(2)), mergedAgain.map { it.dog.id })
            assertEquals("Keys", mergedAgain[0].dog.name)
            assertEquals(photo, mergedAgain[0].dog.photoRevision)
            assertEquals(oldNote, mergedAgain[0].dog.localBatteryReplacedAt)
            assertTrue(mergedAgain[1].dog.hiddenLocally)
            assertEquals(oldNote, mergedAgain[1].dog.localBatteryReplacedAt)

            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.mergeAuthorised(rows, listOf(duplicateA, duplicateB))
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.mergeAuthorised(rows, listOf(addressCollision))
            }
        } finally {
            existing.close(); hidden.close(); refresh.close(); refreshAgain.close()
            duplicateA.close(); duplicateB.close(); addressCollision.close()
        }
    }

    @Test fun removalFromTagFinderKeepsSurvivorOrderIdentityPhotoAndGrant() {
        val a = fixture(1, "Keys", 1, { it.copy(photoRevision = photo, localBatteryReplacedAt = oldNote) })
        val b = fixture(2, "Wallet", 2, { it.copy(photoRevision = newPhoto) })
        val c = fixture(3, "Luggage", 3)
        val rows = listOf(a, b, c)
        try {
            val removed = DogMutations.remove(rows, b.dog.id)
            assertEquals(listOf(id(1), id(3)), removed.map { it.dog.id })
            assertSame(a, removed[0])
            assertSame(c, removed[1])
            assertEquals(rows, listOf(a, b, c))
            assertEquals(photo, removed[0].dog.photoRevision)
            assertEquals(oldNote, removed[0].dog.localBatteryReplacedAt)
            assertEquals(a.grant.id, removed[0].grant.id)
            val reopened = encodeDecode(removed)
            try {
                assertEquals(removed.map { it.dog }, reopened.map { it.dog })
                assertEquals(listOf(a.grant.id, c.grant.id), reopened.map { it.grant.id })
            } finally {
                reopened.forEach { it.close() }
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.remove(rows, id(99))
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.remove(listOf(a, a), a.dog.id)
            }
        } finally {
            rows.forEach { it.close() }
        }
    }

    @Test fun renameReorderPhotoAndVisibilityPreserveRetainedProfile() {
        val a = fixture(1, "Keys", 1)
        val hidden = fixture(2, "Hidden", 2, { it.copy(photoRevision = photo, assignmentRevision = 4L,
            localBatteryReplacedAt = oldNote, hiddenLocally = true) })
        val b = fixture(3, "Wallet", 3, { it.copy(photoRevision = photo, localBatteryReplacedAt = oldNote) })
        val c = fixture(4, "Luggage", 4)
        try {
            val rows = listOf(a, hidden, b, c)
            val renamed = DogMutations.rename(rows, b.dog.id, "Everyday wallet")
            assertEquals("Everyday wallet", renamed.first { it.dog.id == id(3) }.dog.name)
            assertEquals(0L, renamed.first { it.dog.id == id(3) }.dog.assignmentRevision)
            assertSame(b.grant, renamed.first { it.dog.id == id(3) }.grant)

            val rephotographed = DogMutations.photo(renamed, b.dog.id, newPhoto)
            assertEquals(newPhoto, rephotographed.first { it.dog.id == id(3) }.dog.photoRevision)
            assertSame(b.grant, rephotographed.first { it.dog.id == id(3) }.grant)
            assertFalse(rephotographed.first { it.dog.id == id(3) }.dog.hiddenLocally)
            assertSame(hidden, rephotographed[1])
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.photo(rephotographed, b.dog.id, "not-a-valid-profile-id")
            }

            // Active reordering never moves the hidden slot or exposes it as an active ID.
            val reordered = DogMutations.reorder(rephotographed, listOf(id(4), id(1), id(3)))
            assertEquals(listOf(id(4), id(2), id(1), id(3)), reordered.map { it.dog.id })
            assertSame(hidden, reordered[1])
            assertEquals("Everyday wallet", reordered.last().dog.name)
            assertEquals(newPhoto, reordered.last().dog.photoRevision)
            assertEquals(oldNote, reordered.last().dog.localBatteryReplacedAt)
            assertEquals(0L, reordered.last().dog.assignmentRevision)

            val hiddenB = DogMutations.visibility(reordered, id(3), 0L, true)
            val hiddenDog = hiddenB.last().dog
            assertTrue(hiddenDog.hiddenLocally)
            assertEquals(1L, hiddenDog.assignmentRevision)
            assertEquals("Everyday wallet", hiddenDog.name)
            assertEquals(newPhoto, hiddenDog.photoRevision)
            assertEquals(oldNote, hiddenDog.localBatteryReplacedAt)

            val restored = DogMutations.visibility(hiddenB, id(3), 1L, false)
            val restoredDog = restored.last().dog
            assertFalse(restoredDog.hiddenLocally)
            assertEquals(2L, restoredDog.assignmentRevision)
            assertEquals("Everyday wallet", restoredDog.name)
            assertEquals(newPhoto, restoredDog.photoRevision)
            assertEquals(oldNote, restoredDog.localBatteryReplacedAt)
            assertSame(hidden, restored[1])
            assertEquals(listOf(id(4), id(2), id(1), id(3)), restored.map { it.dog.id })

            val reopened = encodeDecode(restored)
            try {
                assertEquals(restored.map { it.dog }, reopened.map { it.dog })
                assertTrue(reopened[1].dog.hiddenLocally)
                assertEquals(oldNote, reopened[1].dog.localBatteryReplacedAt)
                assertEquals("Everyday wallet", reopened.last().dog.name)
                assertEquals(newPhoto, reopened.last().dog.photoRevision)
            } finally {
                reopened.forEach { it.close() }
            }
        } finally {
            listOf(a, hidden, b, c).forEach { it.close() }
        }
    }

    @Test fun replacementResetsRetiredTrackerStateWhilePreservingItemIdentityAndPhoto() {
        val old = rich(1, "Keys", 1, grantAddress = address(1))
        val other = fixture(2, "Wallet", 2, { it.copy(photoRevision = newPhoto, localBatteryReplacedAt = newNote) },
            grantAddress = address(2))
        val sameGrant = CollarGrant("grant-1", "Refreshed", address(1),
            ByteArray(16) { 9 }, AccountTrackerRole.OWNER, refreshedInfo)
        val freshGrant = CollarGrant("grant-new", "New tracker", null,
            ByteArray(16) { 10 }, AccountTrackerRole.OWNER, replacementInfo)
        try {
            val rows = listOf(old, other)
            val refreshed = DogMutations.replace(rows, old.dog.id, sameGrant)
            assertEquals(listOf(id(1), id(2)), refreshed.map { it.dog.id })
            val refreshedDog = refreshed[0].dog
            assertEquals(7L, refreshedDog.assignmentRevision)
            assertEquals(old.dog.name, refreshedDog.name)
            assertEquals(photo, refreshedDog.photoRevision)
            assertEquals(old.dog.seenAt, refreshedDog.seenAt)
            assertEquals(old.dog.rssi, refreshedDog.rssi)
            assertEquals(old.dog.battery, refreshedDog.battery)
            assertEquals(old.dog.phoneSighting, refreshedDog.phoneSighting)
            assertEquals(old.dog.acknowledgements, refreshedDog.acknowledgements)
            assertEquals(oldNote, refreshedDog.localBatteryReplacedAt)
            assertEquals(refreshedInfo, refreshedDog.deviceInfo)
            assertSame(sameGrant, refreshed[0].grant)
            assertSame(other, refreshed[1])

            val replaced = DogMutations.replace(refreshed, old.dog.id, freshGrant)
            assertEquals(listOf(id(1), id(2)), replaced.map { it.dog.id })
            val dog = replaced[0].dog
            assertEquals(id(1), dog.id)
            assertEquals(old.dog.name, dog.name)
            assertEquals(photo, dog.photoRevision)
            assertEquals(8L, dog.assignmentRevision)
            assertEquals(freshGrant.id, dog.transportId)
            assertNull(dog.seenAt)
            assertNull(dog.rssi)
            assertNull(dog.signalAt)
            assertNull(dog.phoneSighting)
            assertNull(dog.battery)
            assertTrue(dog.acknowledgements.isEmpty())
            assertNull(dog.activityClearedAt)
            assertEquals(replacementInfo, dog.deviceInfo)
            assertNull(dog.localBatteryReplacedAt)
            assertFalse(dog.hiddenLocally)
            assertSame(freshGrant, replaced[0].grant)
            assertSame(other, replaced[1])
            assertFalse(DogMutations.current(replaced, old.dog.id, 7L) {
                throw AssertionError("Retired assignment must not accept metadata callbacks")
            }.accepted)

            val reopened = encodeDecode(replaced)
            try {
                assertEquals(replaced.map { it.dog }, reopened.map { it.dog })
            } finally {
                reopened.forEach { it.close() }
            }
        } finally {
            old.close(); other.close(); sameGrant.close(); freshGrant.close()
        }
    }

    @Test fun batteryReplacementNoteUpdatesAndClearsWithoutChangingBatteryHealth() {
        val low = BatteryReading(BatterySource.STANDARD_BLE, 1_100L, percent = 12)
        val original = rich(1, "Keys", 1, { dog ->
            dog.copy(
                battery = low,
                deviceInfo = oldInfo.copy(batteryReplacedAt = TrackerDeviceInfoCodec.MIN_DATE_MS + 900L),
                localBatteryReplacedAt = null,
            )
        })
        val other = fixture(2, "Wallet", 2, { it.copy(localBatteryReplacedAt = oldNote) })
        try {
            val rows = listOf(original, other)

            val noted = DogMutations.current(rows, original.dog.id, 7L) {
                it.copy(localBatteryReplacedAt = oldNote)
            }
            assertTrue(noted.accepted)
            assertTrue(noted.changed)
            assertSame(other, noted.rows[1])
            val notedDog = noted.rows[0].dog
            assertEquals(oldNote, notedDog.localBatteryReplacedAt)
            assertEquals(low, notedDog.battery)
            assertEquals(original.dog.deviceInfo, notedDog.deviceInfo)
            assertEquals(7L, notedDog.assignmentRevision)
            assertEquals(photo, notedDog.photoRevision)
            assertEquals(original.dog.acknowledgements, notedDog.acknowledgements)
            assertFalse(notedDog.hiddenLocally)

            val updated = DogMutations.current(noted.rows, original.dog.id, 7L) {
                it.copy(localBatteryReplacedAt = newNote)
            }
            assertTrue(updated.accepted)
            assertTrue(updated.changed)
            assertEquals(newNote, updated.rows[0].dog.localBatteryReplacedAt)
            assertEquals(low, updated.rows[0].dog.battery)
            assertEquals(original.dog.deviceInfo, updated.rows[0].dog.deviceInfo)
            assertEquals(7L, updated.rows[0].dog.assignmentRevision)

            val unchanged = DogMutations.current(updated.rows, original.dog.id, 7L) {
                it.copy(localBatteryReplacedAt = newNote)
            }
            assertTrue(unchanged.accepted)
            assertFalse(unchanged.changed)
            assertSame(updated.rows, unchanged.rows)

            val cleared = DogMutations.current(updated.rows, original.dog.id, 7L) {
                it.copy(localBatteryReplacedAt = null)
            }
            assertTrue(cleared.accepted)
            assertTrue(cleared.changed)
            assertNull(cleared.rows[0].dog.localBatteryReplacedAt)
            assertEquals(low, cleared.rows[0].dog.battery)
            assertEquals(original.dog.deviceInfo, cleared.rows[0].dog.deviceInfo)
            assertEquals(7L, cleared.rows[0].dog.assignmentRevision)

            // Clearing the local note does not reset the independently armed
            // battery alert episode; a genuine healthy reading is still required.
            val state = BatteryAlertState(1_050L, AccountTrackerRole.OWNER)
            val alert = BatteryAlertPolicy.observe(state, AccountTrackerRole.OWNER, low, 1_100L, true)
            assertTrue(alert.notify)
            assertEquals(BatterySource.STANDARD_BLE, alert.next.notifiedSource)
            val duplicateLow = BatteryAlertPolicy.observe(alert.next, AccountTrackerRole.OWNER,
                low, 1_100L, true)
            assertFalse(duplicateLow.notify)
            assertEquals(alert.next.notifiedSource, duplicateLow.next.notifiedSource)

            // Stale/hidden rows cannot update a note; their battery data stays intact.
            assertFalse(DogMutations.current(cleared.rows, original.dog.id, 6L) {
                throw AssertionError("Stale note callback must not run")
            }.accepted)
            val hidden = rich(3, "Hidden", 3, { it.copy(hiddenLocally = true, assignmentRevision = 8L) })
            try {
                assertFalse(DogMutations.current(listOf(hidden), hidden.dog.id, 8L) {
                    throw AssertionError("Hidden note callback must not run")
                }.accepted)
                assertEquals(oldNote, hidden.dog.localBatteryReplacedAt)
                assertTrue(hidden.dog.hiddenLocally)
            } finally {
                hidden.close()
            }
        } finally {
            original.close(); other.close()
        }
    }

    @Test fun replacementClearsLocalNoteButDoesNotAlterProviderReplacementDate() {
        val original = rich(1, "Keys", 1, { it.copy(localBatteryReplacedAt = oldNote) },
            grantInfo = oldInfo)
        val sameGrant = CollarGrant("grant-1", "Refreshed", null, ByteArray(16) { 2 },
            AccountTrackerRole.OWNER, refreshedInfo)
        val freshGrant = CollarGrant("grant-new", "New", null, ByteArray(16) { 3 },
            AccountTrackerRole.OWNER, refreshedInfo)
        try {
            val refreshed = DogMutations.replace(listOf(original), original.dog.id, sameGrant).single()
            assertEquals(oldNote, refreshed.dog.localBatteryReplacedAt)
            assertNull(oldInfo.batteryReplacedAt)
            assertEquals(refreshedInfo.batteryReplacedAt, refreshed.dog.deviceInfo?.batteryReplacedAt)

            val replaced = DogMutations.replace(listOf(refreshed), original.dog.id, freshGrant).single()
            assertNull(replaced.dog.localBatteryReplacedAt)
            assertEquals(refreshedInfo.batteryReplacedAt, replaced.dog.deviceInfo?.batteryReplacedAt)
        } finally {
            original.close(); sameGrant.close(); freshGrant.close()
        }
    }
}
