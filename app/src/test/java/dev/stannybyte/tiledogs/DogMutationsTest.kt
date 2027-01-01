package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class DogMutationsTest {
    private fun fixture(id: String, title: String, transport: String) = EnrolledCollar(
        DogCollar(id,title,transport,seenAt = 1000L,rssi = -50),
        CollarGrant(transport,title,null,ByteArray(16){1}, AccountTrackerRole.OWNER)
    )

    @Test fun deviceInfoFollowsAssignmentAndNeverTransfersToAnotherTracker(){
        val info=TrackerDeviceInfo(1_600_000_000_000L,model="Tile Pro")
        val grant=CollarGrant("0000000000000001","Example",null,ByteArray(16),AccountTrackerRole.OWNER,info)
        val existing=EnrolledCollar.new(grant)
        val refreshed=CollarGrant(grant.id,"Example",null,ByteArray(16),AccountTrackerRole.OWNER,
            TrackerDeviceInfo(info.fetchedAt+1,model="Tile Mate"))
        val replacement=CollarGrant("0000000000000002","Replacement",null,ByteArray(16),AccountTrackerRole.OWNER)
        try {
            val same=DogMutations.mergeAuthorised(listOf(existing),listOf(refreshed)).single()
            assertEquals(existing.dog.assignmentRevision,same.dog.assignmentRevision)
            assertEquals("Tile Mate",same.dog.deviceInfo?.model)
            val changed=DogMutations.replace(listOf(same),same.dog.id,replacement).single()
            assertEquals(same.dog.assignmentRevision+1,changed.dog.assignmentRevision)
            assertNull(changed.dog.deviceInfo)
        }finally{existing.close();refreshed.close();replacement.close()}
    }
    @Test fun reorderIsAtomicAndPreservesIdentity() {
        val a=fixture("a","A","tag-a")
        val b=fixture("b","B","tag-b")
        val c=fixture("c","C","tag-c")
        val original=listOf(a,b,c)
        try {
            val reordered=DogMutations.reorder(original,listOf("c","a","b"))
            assertEquals(listOf(c,a,b),reordered)
            assertSame(c,reordered.first())
            assertSame(a.grant,reordered[1].grant)
            assertEquals(listOf(a,b,c),original)
            for(invalid in listOf(listOf("a","c"),listOf("a","a","b"),listOf("a","b","unknown"))) {
                assertThrows(IllegalArgumentException::class.java){ DogMutations.reorder(original,invalid) }
            }
        } finally { original.forEach{it.close()} }
    }
    @Test fun genericKeysWalletAndLuggageAssignmentsRemainIndependent() {
        val keys=EnrolledCollar.new(CollarGrant("0000000000000001","Keys",null,ByteArray(16){1}, AccountTrackerRole.OWNER))
        val wallet=EnrolledCollar.new(CollarGrant("0000000000000002","Wallet",null,ByteArray(16){2}, AccountTrackerRole.OWNER))
        val luggage=EnrolledCollar.new(CollarGrant("0000000000000003","Luggage",null,ByteArray(16){3}, AccountTrackerRole.OWNER))
        val replacement=CollarGrant("0000000000000004","New tracker",null,ByteArray(16){4}, AccountTrackerRole.OWNER)
        try {
            val renamed=DogMutations.rename(listOf(keys,wallet,luggage),keys.dog.id,"Car keys")
            val replaced=DogMutations.replace(renamed,keys.dog.id,replacement)
            val currentKeys=replaced.single{it.dog.id==keys.dog.id}
            assertEquals("Car keys",currentKeys.dog.name)
            assertEquals(1L,currentKeys.dog.assignmentRevision)
            assertEquals(replacement.id,currentKeys.grant.id)
            val retained=DogMutations.remove(replaced,wallet.dog.id)
            assertEquals(setOf("Car keys","Luggage"),retained.map{it.dog.name}.toSet())
            assertEquals(luggage.grant.id,retained.single{it.dog.id==luggage.dog.id}.grant.id)
        }finally{keys.close();wallet.close();luggage.close();replacement.close()}
    }

    @Test fun renamePreservesStableDogAndAuthorisation() {
        val first=fixture("synthetic-item","Before","synthetic-old")
        val result=DogMutations.rename(listOf(first),"synthetic-item","After").single()
        assertEquals("synthetic-item",result.dog.id)
        assertEquals("After",result.dog.name)
        assertSame(first.grant,result.grant)
        assertEquals(1000L,result.dog.seenAt)
        first.close()
    }

    @Test fun replacingPreservesDogIdButNotRetiredObservations() {
        val old=fixture("synthetic-item","Item","synthetic-old")
        val new=CollarGrant("synthetic-new","New",null,ByteArray(16){2}, AccountTrackerRole.OWNER)
        val row=DogMutations.replace(listOf(old),old.dog.id,new).single()
        assertEquals(old.dog.id,row.dog.id)
        assertEquals(old.dog.name,row.dog.name)
        assertEquals(new.id,row.dog.transportId)
        assertNull(row.dog.seenAt)
        assertNull(row.dog.rssi)
        assertSame(new,row.grant)
        old.close();new.close()
    }

    @Test fun rejectAccidentalReassignmentInsteadOfSilentlyMovingAnotherDog() {
        val one=fixture("synthetic-one","One","synthetic-old")
        val two=fixture("synthetic-two","Two","synthetic-occupied")
        val incoming=CollarGrant("synthetic-occupied","Two",null,ByteArray(16){2}, AccountTrackerRole.OWNER)
        assertThrows(IllegalArgumentException::class.java) {
            DogMutations.replace(listOf(one,two),one.dog.id,incoming)
        }
        assertEquals(listOf(two),DogMutations.remove(listOf(one,two),one.dog.id))
        one.close();two.close();incoming.close()
    }

    @Test fun photoAndIdentityPreservedOnReplacementAndReauthButOldObservationsNeverSurvive() {
        val old = fixture("synthetic-item", "Item", "synthetic-old")
        val photo = "00000000-0000-4000-8000-000000000002"
        val profile = old.dog.copy(photoRevision = photo, assignmentRevision = 7L,
            phoneSighting = PhoneSighting(0.0, 0.0, 10f, 1000L, 1000L),
            battery = BatteryReading(BatterySource.STANDARD_BLE, 1100L, percent = 63))
        val row = EnrolledCollar(profile, old.grant)
        val same = CollarGrant(old.grant.id, "Refreshed", null, ByteArray(16) { 2 }, AccountTrackerRole.OWNER)
        val merged = DogMutations.mergeAuthorised(listOf(row), listOf(same)).single()
        assertEquals(profile, merged.dog)
        val fresh = CollarGrant("different", "Fresh", null, ByteArray(16) { 3 }, AccountTrackerRole.OWNER)
        val replaced = DogMutations.replace(listOf(merged), row.dog.id, fresh).single()
        assertEquals(row.dog.id, replaced.dog.id)
        assertEquals(row.dog.name, replaced.dog.name)
        assertEquals(photo, replaced.dog.photoRevision)
        assertEquals(8L, replaced.dog.assignmentRevision)
        assertNull(replaced.dog.seenAt)
        assertNull(replaced.dog.rssi)
        assertNull(replaced.dog.phoneSighting)
        assertNull(replaced.dog.battery)
        old.close(); same.close(); fresh.close()
    }

    @Test fun staleAssignmentAndOutOfOrderRadioUpdatesAreRejected() {
        val fixture = fixture("synthetic-item", "Item", "synthetic")
        val row = EnrolledCollar(fixture.dog.copy(assignmentRevision = 4L), fixture.grant)
        try {
            val stale = DogMutations.radioSightings(listOf(row), listOf(
                RadioSightingUpdate(row.dog.id, 3L, 9000L, -20),
                RadioSightingUpdate(row.dog.id, 4L, 900L, -30),
                RadioSightingUpdate(row.dog.id, 4L, 8000L, 0),
                RadioSightingUpdate("other", 4L, 9999L, -21)
            ))
            assertFalse(stale.changed)
            assertTrue(stale.accepted.isEmpty())
            val fresh = DogMutations.radioSightings(listOf(row), listOf(
                RadioSightingUpdate(row.dog.id, 4L, 1001L, -30),
                RadioSightingUpdate(row.dog.id, 4L, 1005L, -44),
                RadioSightingUpdate(row.dog.id, 3L, 9999L, -10)
            ))
            assertTrue(fresh.changed)
            assertEquals(setOf(row.dog.id), fresh.accepted)
            assertEquals(1005L, fresh.rows.single().dog.seenAt)
            assertEquals(-44, fresh.rows.single().dog.rssi)
            // Authenticated sighting is valid even when the OS does not expose
            // usable RSSI. Never carry an old negative signal into this sighting.
            val unknownSignal=DogMutations.radioSightings(fresh.rows,listOf(
                RadioSightingUpdate(row.dog.id,4L,1010L,null)))
            assertTrue(unknownSignal.changed)
            assertEquals(1010L,unknownSignal.rows.single().dog.seenAt)
            assertNull(unknownSignal.rows.single().dog.rssi)
            val staleFix = DogMutations.current(fresh.rows, row.dog.id, 3L) {
                throw AssertionError("Callback must never run on a retired assignment")
            }
            assertFalse(staleFix.accepted)
        } finally { fixture.close() }
    }

    @Test fun authenticatedObservationDoesNotRefreshOrEraseActualSignalTimestamp() {
        val original=fixture("synthetic", "Keys", "synthetic-id")
        try {
            val initial=EnrolledCollar(original.dog.copy(assignmentRevision=5),original.grant)
            val noRssi=DogMutations.radioSightings(listOf(initial),listOf(
                RadioSightingUpdate(initial.dog.id,5,5000,null,null,preserveSignalWhenUnknown=true)))
            val first=noRssi.rows.single().dog
            assertEquals(5000L,first.seenAt);assertEquals(-50,first.rssi);assertEquals(1000L,first.signalAt)
            val cachedSample=DogMutations.radioSightings(noRssi.rows,listOf(
                RadioSightingUpdate(initial.dog.id,5,6000,-60,900,preserveSignalWhenUnknown=true)))
            assertEquals(6000L,cachedSample.rows.single().dog.seenAt)
            assertEquals(1000L,cachedSample.rows.single().dog.signalAt)
            assertEquals(-50,cachedSample.rows.single().dog.rssi)
            val fresh=DogMutations.radioSightings(cachedSample.rows,listOf(
                RadioSightingUpdate(initial.dog.id,5,7000,-68,6500,preserveSignalWhenUnknown=true)))
            assertEquals(7000L,fresh.rows.single().dog.seenAt)
            assertEquals(6500L,fresh.rows.single().dog.signalAt)
            assertEquals(-68,fresh.rows.single().dog.rssi)
        }finally{original.close()}
    }

    @Test fun addressCollisionCannotSilentlyReplaceAnotherTracker() {
        val first = CollarGrant("tracker-a", "One", "02:00:00:00:00:01", ByteArray(16), AccountTrackerRole.OWNER)
        val second = CollarGrant("tracker-b", "Two", first.address, ByteArray(16), AccountTrackerRole.OWNER)
        val current = EnrolledCollar.new(first)
        try {
            assertThrows(IllegalArgumentException::class.java) {
                DogMutations.mergeAuthorised(listOf(current), listOf(second))
            }
        } finally { first.close(); second.close() }
    }
}
