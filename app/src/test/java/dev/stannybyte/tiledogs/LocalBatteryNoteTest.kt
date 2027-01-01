package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class LocalBatteryNoteTest {
    private val oldNote = TrackerDeviceInfoCodec.MIN_DATE_MS + 1_000L
    private val newNote = TrackerDeviceInfoCodec.MIN_DATE_MS + 2_000L

    private fun row(configure: (DogCollar) -> DogCollar = { it }) = EnrolledCollar(
        configure(DogCollar("dog-1", "Keys", "grant-1", seenAt = 1000L, rssi = -50,
            assignmentRevision = 3L)),
        CollarGrant("grant-1", "Keys", null, ByteArray(16) { 1 }, AccountTrackerRole.OWNER),
    )

    @Test fun settingAndClearingLocalNoteLeavesBatteryRadioAndAssignmentUntouched() {
        val low = BatteryReading(BatterySource.STANDARD_BLE, 1100L, percent = 12)
        val original = row { it.copy(battery = low, localBatteryReplacedAt = null) }
        try {
            val rows = listOf(original)

            val noted = DogMutations.current(rows, original.dog.id, 3L) {
                it.copy(localBatteryReplacedAt = oldNote)
            }
            assertTrue(noted.accepted)
            assertTrue(noted.changed)
            val notedDog = noted.rows.single().dog
            assertEquals(oldNote, notedDog.localBatteryReplacedAt)
            assertEquals(low, notedDog.battery)
            assertEquals(3L, notedDog.assignmentRevision)
            assertEquals(original.dog.seenAt, notedDog.seenAt)
            assertEquals(original.dog.rssi, notedDog.rssi)
            assertEquals(original.dog.signalAt, notedDog.signalAt)
            assertFalse(notedDog.hiddenLocally)

            val unchanged = DogMutations.current(noted.rows, original.dog.id, 3L) {
                it.copy(localBatteryReplacedAt = oldNote)
            }
            assertTrue(unchanged.accepted)
            assertFalse(unchanged.changed)
            assertSame(noted.rows, unchanged.rows)

            val cleared = DogMutations.current(noted.rows, original.dog.id, 3L) {
                it.copy(localBatteryReplacedAt = null)
            }
            assertTrue(cleared.accepted)
            assertTrue(cleared.changed)
            assertNull(cleared.rows.single().dog.localBatteryReplacedAt)
            assertEquals(low, cleared.rows.single().dog.battery)
        } finally {
            original.close()
        }
    }

    @Test fun localNoteDoesNotAffectRadioSightingsOrBatteryReadings() {
        val low = BatteryReading(BatterySource.STANDARD_BLE, 1100L, percent = 12)
        val original = row { it.copy(battery = low, localBatteryReplacedAt = oldNote) }
        try {
            val rows = listOf(original)
            val radio = DogMutations.radioSightings(rows, listOf(
                RadioSightingUpdate(original.dog.id, 3L, 2000L, -60, 2000L),
                RadioSightingUpdate(original.dog.id, 2L, 9000L, -20, 9000L),
            ))
            assertTrue(radio.accepted.contains(original.dog.id))
            assertTrue(radio.changed)
            val radioDog = radio.rows.single().dog
            assertEquals(2000L, radioDog.seenAt)
            assertEquals(-60, radioDog.rssi)
            assertEquals(2000L, radioDog.signalAt)
            assertEquals(oldNote, radioDog.localBatteryReplacedAt)
            assertEquals(low, radioDog.battery)
            assertEquals(3L, radioDog.assignmentRevision)

            // A fresher battery reading still lands normally while the note stays.
            val healthy = BatteryReading(BatterySource.STANDARD_BLE, 1200L, percent = 85)
            val batteryUpdate = DogMutations.current(radio.rows, original.dog.id, 3L) {
                it.copy(battery = healthy)
            }
            assertTrue(batteryUpdate.accepted)
            assertTrue(batteryUpdate.changed)
            assertEquals(healthy, batteryUpdate.rows.single().dog.battery)
            assertEquals(oldNote, batteryUpdate.rows.single().dog.localBatteryReplacedAt)

            // The existing battery alert policy still sees the reading and can notify.
            val alertState = BatteryAlertState(1000L, AccountTrackerRole.OWNER, lastObservedAt = 1100L)
            val transition = BatteryAlertPolicy.observe(
                alertState, AccountTrackerRole.OWNER,
                BatteryReading(BatterySource.STANDARD_BLE, 1200L, percent = 12),
                1200L, canNotify = true)
            assertTrue(transition.notify)
            assertEquals(BatterySource.STANDARD_BLE, transition.next.notifiedSource)
        } finally {
            original.close()
        }
    }

    @Test fun noteUpdatesAreScopedToCurrentRevisionAndVisibleRows() {
        val visible = row { it.copy(localBatteryReplacedAt = oldNote) }
        val hidden = EnrolledCollar(
            DogCollar("hidden-dog", "Hidden", "grant-hidden", seenAt = 1000L, rssi = -50,
                assignmentRevision = 4L, hiddenLocally = true, localBatteryReplacedAt = oldNote),
            CollarGrant("grant-hidden", "Hidden", null, ByteArray(16) { 2 }, AccountTrackerRole.OWNER),
        )
        try {
            val stale = DogMutations.current(listOf(visible), visible.dog.id, 2L) {
                throw AssertionError("Stale note update must not run")
            }
            assertFalse(stale.accepted)
            assertFalse(stale.changed)
            assertEquals(oldNote, visible.dog.localBatteryReplacedAt)

            val hiddenUpdate = DogMutations.current(listOf(hidden), hidden.dog.id, 4L) {
                throw AssertionError("Hidden note update must not run")
            }
            assertFalse(hiddenUpdate.accepted)
            assertFalse(hiddenUpdate.changed)
            assertEquals(oldNote, hidden.dog.localBatteryReplacedAt)
            assertTrue(hidden.dog.hiddenLocally)
        } finally {
            visible.close(); hidden.close()
        }
    }

    @Test fun noteSurvivesRestoreAndReauthorisationButNotPhysicalReplacement() {
        val original = row { it.copy(localBatteryReplacedAt = oldNote) }
        val sameGrantRefresh = CollarGrant("grant-1", "Refreshed", null, ByteArray(16) { 2 },
            AccountTrackerRole.OWNER, TrackerDeviceInfo(TrackerDeviceInfoCodec.MIN_DATE_MS, model = "Tile Pro"))
        val replacement = CollarGrant("grant-new", "New tracker", null, ByteArray(16) { 3 },
            AccountTrackerRole.OWNER)
        try {
            val hidden = DogMutations.visibility(listOf(original), original.dog.id, 3L, true)
            val restored = DogMutations.visibility(hidden, original.dog.id, 4L, false)
            assertFalse(restored.single().dog.hiddenLocally)
            assertEquals(oldNote, restored.single().dog.localBatteryReplacedAt)
            assertEquals(5L, restored.single().dog.assignmentRevision)

            val refreshed = DogMutations.replace(restored, original.dog.id, sameGrantRefresh)
            assertEquals(oldNote, refreshed.single().dog.localBatteryReplacedAt)
            assertFalse(refreshed.single().dog.hiddenLocally)

            val replaced = DogMutations.replace(refreshed, original.dog.id, replacement)
            assertNull(replaced.single().dog.localBatteryReplacedAt)
            assertNull(replaced.single().dog.battery)
            assertNull(replaced.single().dog.seenAt)
            assertNull(replaced.single().dog.rssi)
            assertEquals(6L, replaced.single().dog.assignmentRevision)
            assertFalse(replaced.single().dog.hiddenLocally)
            assertEquals("grant-new", replaced.single().dog.transportId)
        } finally {
            original.close(); sameGrantRefresh.close(); replacement.close()
        }
    }

    @Test fun newNoteDoesNotHideOrRestoreTracker() {
        val visible = row { it.copy(localBatteryReplacedAt = oldNote) }
        val hidden = row { it.copy(hiddenLocally = true, assignmentRevision = 1L) }
        try {
            assertEquals(listOf(visible), DogMutations.active(listOf(visible)))
            assertTrue(DogMutations.active(listOf(hidden)).isEmpty())
            val notedHidden = DogMutations.current(listOf(visible), visible.dog.id, 3L) {
                it.copy(localBatteryReplacedAt = newNote)
            }
            assertTrue(notedHidden.accepted)
            assertEquals(listOf(newNote), notedHidden.rows.map { it.dog.localBatteryReplacedAt })
            assertFalse(notedHidden.rows.single().dog.hiddenLocally)
        } finally {
            visible.close(); hidden.close()
        }
    }
}
