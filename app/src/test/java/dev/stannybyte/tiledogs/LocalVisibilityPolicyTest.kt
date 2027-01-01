package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class LocalVisibilityPolicyTest {
    private val photoId = "00000000-0000-4000-8000-000000000002"
    private val oldNote = TrackerDeviceInfoCodec.MIN_DATE_MS + 1_000L
    private val hiddenAddress = "02:00:00:00:00:01"

    private fun row(id: String, title: String, transport: String,
                    address: String? = null,
                    configure: (DogCollar) -> DogCollar = { it }) = EnrolledCollar(
        configure(DogCollar(id, title, transport, seenAt = 1000L, rssi = -50)),
        CollarGrant(transport, title, address, ByteArray(16) { 1 }, AccountTrackerRole.OWNER),
    )

    @Test fun hideAndRestoreBumpRevisionAndPreserveRetainedProfile() {
        val rich = row("dog-1", "Keys", "grant-1") { dog ->
            dog.copy(
                photoRevision = photoId,
                assignmentRevision = 3L,
                phoneSighting = PhoneSighting(0.0, 0.0, 15f, 950L, 1000L),
                battery = BatteryReading(BatterySource.STANDARD_BLE, 1100L, percent = 63),
                acknowledgements = listOf(TrackerAck(TrackerAckKind.RING, 1000L)),
                activityClearedAt = 900L,
                deviceInfo = TrackerDeviceInfo(TrackerDeviceInfoCodec.MIN_DATE_MS, model = "Tile Pro"),
                localBatteryReplacedAt = oldNote,
            )
        }
        val other = row("dog-2", "Wallet", "grant-2")
        try {
            val rows = listOf(other, rich)

            val hidden = DogMutations.visibility(rows, rich.dog.id, 3L, true)
            assertEquals(2, hidden.size)
            assertSame(other, hidden[0])
            assertSame(rich, rows[1])
            val hiddenDog = hidden[1].dog
            assertTrue(hiddenDog.hiddenLocally)
            assertEquals(4L, hiddenDog.assignmentRevision)
            assertEquals(rich.dog.name, hiddenDog.name)
            assertEquals(rich.dog.transportId, hiddenDog.transportId)
            assertEquals(photoId, hiddenDog.photoRevision)
            assertEquals(rich.dog.phoneSighting, hiddenDog.phoneSighting)
            assertEquals(rich.dog.battery, hiddenDog.battery)
            assertEquals(rich.dog.deviceInfo, hiddenDog.deviceInfo)
            assertEquals(rich.dog.acknowledgements, hiddenDog.acknowledgements)
            assertEquals(rich.dog.seenAt, hiddenDog.seenAt)
            assertEquals(rich.dog.rssi, hiddenDog.rssi)
            assertEquals(oldNote, hiddenDog.localBatteryReplacedAt)
            assertSame(rich.grant, hidden[1].grant)

            val restored = DogMutations.visibility(hidden, rich.dog.id, 4L, false)
            val restoredDog = restored[1].dog
            assertFalse(restoredDog.hiddenLocally)
            assertEquals(5L, restoredDog.assignmentRevision)
            assertEquals(hiddenDog.copy(hiddenLocally = false, assignmentRevision = 5L), restoredDog)
            assertSame(rich.grant, restored[1].grant)

            for (stale in listOf(3L, 4L, 6L)) {
                val error = assertThrows(OperationFailure::class.java) {
                    DogMutations.visibility(restored, rich.dog.id, stale, true)
                }
                assertEquals("STALE_ASSIGNMENT", error.code)
            }
            val missing = assertThrows(OperationFailure::class.java) {
                DogMutations.visibility(rows, "unknown-dog", 0L, true)
            }
            assertEquals("STALE_ASSIGNMENT", missing.code)
        } finally {
            rich.close(); other.close()
        }
    }

    @Test fun duplicateIdWithWrongRevisionIsStaleRatherThanAmbiguous() {
        val first = row("same-dog", "One", "grant-a")
        val second = row("same-dog", "Two", "grant-b")
        try {
            val rows = listOf(first, second)
            val error = assertThrows(OperationFailure::class.java) {
                DogMutations.visibility(rows, "same-dog", 0L, true)
            }
            assertEquals("STALE_ASSIGNMENT", error.code)
            assertFalse(rows.any { it.dog.hiddenLocally })
            assertEquals(listOf(0L, 0L), rows.map { it.dog.assignmentRevision })
        } finally {
            first.close(); second.close()
        }
    }

    @Test fun visibilityIsIdempotentWithoutBumpingRevision() {
        val visible = row("dog-1", "Keys", "grant-1")
        try {
            val rows = listOf(visible)
            assertSame(rows, DogMutations.visibility(rows, visible.dog.id, 0L, false))
            val hidden = DogMutations.visibility(rows, visible.dog.id, 0L, true)
            assertEquals(1L, hidden.single().dog.assignmentRevision)
            assertSame(hidden, DogMutations.visibility(hidden, visible.dog.id, 1L, true))
            assertEquals(1L, hidden.single().dog.assignmentRevision)
        } finally {
            visible.close()
        }
    }

    @Test fun activeFiltersHiddenRowsAndRetainsOrder() {
        val a = row("a", "A", "grant-a")
        val b = row("b", "B", "grant-b") { it.copy(hiddenLocally = true, assignmentRevision = 1L) }
        val c = row("c", "C", "grant-c")
        try {
            val rows = listOf(a, b, c)
            val active = DogMutations.active(rows)
            assertEquals(listOf(a, c), active)
            assertSame(a, active[0])
            assertSame(c, active[1])
            assertEquals(3, rows.size)
            assertTrue(rows[1].dog.hiddenLocally)
        } finally {
            a.close(); b.close(); c.close()
        }
    }

    @Test fun reorderMovesOnlyActiveRowsAndKeepsHiddenSlots() {
        val a = row("a", "A", "grant-a")
        val hidden = row("hidden", "Hidden", "grant-hidden") {
            it.copy(hiddenLocally = true, assignmentRevision = 1L)
        }
        val b = row("b", "B", "grant-b")
        val c = row("c", "C", "grant-c")
        try {
            val rows = listOf(a, hidden, b, c)
            val reordered = DogMutations.reorder(rows, listOf("c", "a", "b"))
            assertEquals(listOf(c, hidden, a, b), reordered)
            assertSame(hidden, reordered[1])
            assertSame(hidden.grant, reordered[1].grant)
            assertEquals(rows, listOf(a, hidden, b, c))

            for (invalid in listOf(
                listOf("a", "b"),
                listOf("a", "a", "b"),
                listOf("a", "b", "unknown"),
                listOf("a", "hidden", "b", "c"),
                listOf("c", "a", "hidden"),
            )) {
                assertThrows(IllegalArgumentException::class.java) {
                    DogMutations.reorder(rows, invalid)
                }
            }

            val allHidden = listOf(hidden)
            assertEquals(allHidden, DogMutations.reorder(allHidden, emptyList()))
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.reorder(allHidden, listOf("hidden"))
            }
        } finally {
            a.close(); hidden.close(); b.close(); c.close()
        }
    }

    @Test fun moveSkipsHiddenRowsAndRejectsHiddenTargets() {
        val a = row("a", "A", "grant-a")
        val hidden = row("hidden", "Hidden", "grant-hidden") {
            it.copy(hiddenLocally = true, assignmentRevision = 1L)
        }
        val b = row("b", "B", "grant-b")
        val c = row("c", "C", "grant-c")
        try {
            val rows = listOf(a, hidden, b, c)
            assertEquals(listOf(b, hidden, a, c), DogMutations.move(rows, "a", 1))
            assertEquals(listOf(b, hidden, a, c), DogMutations.move(rows, "b", -1))
            assertEquals(listOf(a, hidden, c, b), DogMutations.move(rows, "c", -1))
            assertSame(rows, DogMutations.move(rows, "a", -1))
            assertSame(rows, DogMutations.move(rows, "c", 1))
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.move(rows, "hidden", 1)
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.move(rows, "hidden", -1)
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.move(rows, "unknown", 1)
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.move(rows, "a", 2)
            }
        } finally {
            a.close(); hidden.close(); b.close(); c.close()
        }
    }

    @Test fun hiddenAssignmentCannotReceiveRadioOrCurrentUpdates() {
        val hidden = row("dog-1", "Keys", "grant-1") {
            it.copy(hiddenLocally = true, assignmentRevision = 4L, localBatteryReplacedAt = oldNote)
        }
        try {
            val rows = listOf(hidden)
            val radio = DogMutations.radioSightings(rows, listOf(
                RadioSightingUpdate(hidden.dog.id, 4L, 9000L, -40),
                RadioSightingUpdate(hidden.dog.id, 3L, 9000L, -40),
            ))
            assertFalse(radio.changed)
            assertTrue(radio.accepted.isEmpty())
            assertSame(hidden, radio.rows.single())

            val current = DogMutations.current(rows, hidden.dog.id, 4L) {
                throw AssertionError("Callback must not run for a hidden assignment")
            }
            assertFalse(current.accepted)
            assertFalse(current.changed)
            assertSame(rows, current.rows)
        } finally {
            hidden.close()
        }
    }

    @Test fun currentCallbackCannotChangeIdentityVisibilityOrRevision() {
        val visible = row("dog-1", "Keys", "grant-1")
        try {
            val rows = listOf(visible)
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.current(rows, visible.dog.id, 0L) { it.copy(hiddenLocally = true) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.current(rows, visible.dog.id, 0L) { it.copy(assignmentRevision = 1L) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.current(rows, visible.dog.id, 0L) { it.copy(transportId = "other-grant") }
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.current(rows, visible.dog.id, 0L) { it.copy(id = "other-dog") }
            }
            val rejected = DogMutations.current(rows, visible.dog.id, 1L) {
                throw AssertionError("Callback must not run for a stale assignment")
            }
            assertFalse(rejected.accepted)
            assertFalse(rejected.changed)
            assertSame(rows, rejected.rows)
        } finally {
            visible.close()
        }
    }

    @Test fun replaceRejectsHiddenTargetAndHiddenGrantReservation() {
        val visible = row("visible-dog", "Visible", "grant-visible")
        val hidden = row("hidden-dog", "Hidden", "grant-hidden", address = hiddenAddress) {
            it.copy(hiddenLocally = true, assignmentRevision = 1L)
        }
        val fresh = CollarGrant("grant-fresh", "Fresh", null, ByteArray(16) { 2 }, AccountTrackerRole.OWNER)
        val reusingHiddenId = CollarGrant("grant-hidden", "Reuse", null, ByteArray(16) { 3 }, AccountTrackerRole.OWNER)
        val hiddenAddressGrant = CollarGrant("grant-other", "Address reuse", hiddenAddress,
            ByteArray(16) { 4 }, AccountTrackerRole.OWNER)
        try {
            val rows = listOf(visible, hidden)

            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.replace(rows, hidden.dog.id, fresh)
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.replace(rows, visible.dog.id, reusingHiddenId)
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.replace(rows, visible.dog.id, hiddenAddressGrant)
            }

            val replaced = DogMutations.replace(rows, visible.dog.id, fresh)
            val replacedDog = replaced.first { it.dog.id == visible.dog.id }.dog
            assertEquals("grant-fresh", replacedDog.transportId)
            assertEquals(1L, replacedDog.assignmentRevision)
            assertFalse(replacedDog.hiddenLocally)
            assertNull(replacedDog.localBatteryReplacedAt)
            assertSame(fresh, replaced.first { it.dog.id == visible.dog.id }.grant)
            assertSame(hidden, replaced.first { it.dog.id == hidden.dog.id })
            assertTrue(replaced.first { it.dog.id == hidden.dog.id }.dog.hiddenLocally)
        } finally {
            visible.close(); hidden.close(); fresh.close(); reusingHiddenId.close()
            hiddenAddressGrant.close()
        }
    }

    @Test fun replaceRejectsAddressUsedByHiddenAssignment() {
        val hiddenGrant = CollarGrant("grant-hidden", "Hidden", hiddenAddress, ByteArray(16) { 1 }, AccountTrackerRole.OWNER)
        val visibleGrant = CollarGrant("grant-visible", "Visible", null, ByteArray(16) { 2 }, AccountTrackerRole.OWNER)
        val hidden = EnrolledCollar(DogCollar("hidden-dog", "Hidden", hiddenGrant.id,
            hiddenLocally = true, assignmentRevision = 1L), hiddenGrant)
        val visible = EnrolledCollar(DogCollar("visible-dog", "Visible", visibleGrant.id), visibleGrant)
        val collision = CollarGrant("grant-fresh", "Fresh", hiddenAddress, ByteArray(16) { 3 }, AccountTrackerRole.OWNER)
        try {
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.replace(listOf(visible, hidden), visible.dog.id, collision)
            }
        } finally {
            hidden.close(); visible.close(); collision.close()
        }
    }

    @Test fun mergeAuthorisedPreservesHiddenRowAndBlocksHiddenCollision() {
        val hiddenGrant = CollarGrant("grant-hidden", "Hidden", hiddenAddress, ByteArray(16) { 1 }, AccountTrackerRole.OWNER)
        val oldInfo = TrackerDeviceInfo(TrackerDeviceInfoCodec.MIN_DATE_MS, model = "Tile Mate")
        val freshInfo = TrackerDeviceInfo(TrackerDeviceInfoCodec.MIN_DATE_MS + 5_000L, model = "Tile Pro")
        val hidden = EnrolledCollar(DogCollar("hidden-dog", "Hidden", hiddenGrant.id,
            assignmentRevision = 2L, localBatteryReplacedAt = oldNote, hiddenLocally = true,
            deviceInfo = oldInfo), hiddenGrant)
        val refresh = CollarGrant(hiddenGrant.id, "Refreshed", hiddenAddress, ByteArray(16) { 1 },
            AccountTrackerRole.OWNER, freshInfo)
        val collision = CollarGrant("grant-collision", "Collision", hiddenAddress, ByteArray(16) { 2 }, AccountTrackerRole.OWNER)
        val duplicateOne = CollarGrant("grant-one", "One", null, ByteArray(16) { 3 }, AccountTrackerRole.OWNER)
        val duplicateTwo = CollarGrant("grant-one", "Two", null, ByteArray(16) { 4 }, AccountTrackerRole.OWNER)
        val addedGrant = CollarGrant("grant-added", "Added", null, ByteArray(16) { 5 }, AccountTrackerRole.OWNER)
        try {
            val rows = listOf(hidden)
            val merged = DogMutations.mergeAuthorised(rows, listOf(refresh))
            assertEquals(1, merged.size)
            val dog = merged.single().dog
            assertTrue(dog.hiddenLocally)
            assertEquals(2L, dog.assignmentRevision)
            assertEquals(oldNote, dog.localBatteryReplacedAt)
            assertEquals(freshInfo, dog.deviceInfo)
            assertEquals("Hidden", dog.name)

            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.mergeAuthorised(rows, listOf(collision))
            }
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.mergeAuthorised(rows, listOf(duplicateOne, duplicateTwo))
            }
            val added = DogMutations.mergeAuthorised(rows, listOf(addedGrant))
            assertEquals(2, added.size)
            val newDog = added.last().dog
            assertFalse(newDog.hiddenLocally)
            assertNull(newDog.localBatteryReplacedAt)
        } finally {
            hidden.close(); refresh.close(); collision.close(); duplicateOne.close()
            duplicateTwo.close(); addedGrant.close()
        }
    }

    @Test fun hiddenRowsRemainManageableAndPruningKeepsVisibilityAndNote() {
        val hidden = row("hidden-dog", "Hidden", "grant-hidden") {
            it.copy(hiddenLocally = true, assignmentRevision = 2L, localBatteryReplacedAt = oldNote)
        }
        val other = row("other-dog", "Other", "grant-other")
        try {
            val renamed = DogMutations.rename(listOf(hidden, other), hidden.dog.id, "Renamed")
            val renamedHidden = renamed.first { it.dog.id == hidden.dog.id }.dog
            assertEquals("Renamed", renamedHidden.name)
            assertTrue(renamedHidden.hiddenLocally)
            assertEquals(2L, renamedHidden.assignmentRevision)
            assertEquals(oldNote, renamedHidden.localBatteryReplacedAt)

            val rephotographed = DogMutations.photo(renamed, hidden.dog.id, photoId)
            assertTrue(rephotographed.first { it.dog.id == hidden.dog.id }.dog.hiddenLocally)

            val pruned = DogMutations.pruneAcknowledgements(rephotographed, System.currentTimeMillis())
            val prunedHidden = pruned.first { it.dog.id == hidden.dog.id }.dog
            assertTrue(prunedHidden.hiddenLocally)
            assertEquals(oldNote, prunedHidden.localBatteryReplacedAt)

            val removed = DogMutations.remove(renamed, hidden.dog.id)
            assertEquals(listOf(other), removed)
        } finally {
            hidden.close(); other.close()
        }
    }
}
