package dev.stannybyte.tiledogs

import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Single repository boundary for dog profiles and owner grants. UI and widgets
 * receive safe profile metadata; the BLE session receives a grant only in a
 * scoped block. No account password, key, address or transport ID enters UI.
 */
internal data class DogProfile(
    val id: String,
    val name: String,
    val seenAt: Long?,
    val rssi: Int?,
    val photoRevision: String? = null,
    val assignmentRevision: Long = 0L,
    val phoneSighting: PhoneSighting? = null,
    val battery: BatteryReading? = null,
    val signalAt: Long? = null,
    val accountRole: AccountTrackerRole = AccountTrackerRole.LEGACY,
    val deviceInfo: TrackerDeviceInfo? = null,
    val hiddenLocally:Boolean = false,
    val localBatteryReplacedAt:Long? = null,
    val ownerContactNote:String? = null,
) {
    override fun toString() = "TrackerProfile(redacted)"
}

internal data class RadioSightingUpdate(
    val dogId: String,
    val assignmentRevision: Long,
    val seenAt: Long,
    val rssi: Int?,
    val signalAt: Long? = if (rssi != null) seenAt else null,
    val preserveSignalWhenUnknown: Boolean = false,
) {
    override fun toString() = "RadioSightingUpdate(redacted)"
}

internal class DogRepository(
    private val store: SecureCollarStore,
    private val photos: DogPhotoStore? = null,
    private val onBatteryRecorded: suspend (ReadyAssignment,BatteryReading)->Unit = {_,_->},
) {
    /** Serialize photo actions while expensive decoding happens outside the vault monitor. */
    private val photoActions = Mutex()

    /** Radio, alerts, widgets and Map always see active rows unless the
     * management UI explicitly asks for the whole retained archive. */
    suspend fun profiles(includeHidden:Boolean=false): List<DogProfile> = withContext(Dispatchers.IO) {
        synchronized(store) {
            val rows = store.load()
            try {
                prunePhotos(rows)
                // Expired optional activity is hidden immediately and pruned on
                // startup/normal profile reads. A retention-write failure must
                // not block authorised Ring/Stop or discard owner grants.
                val pruned = DogMutations.pruneAcknowledgements(rows, System.currentTimeMillis())
                if (pruned != rows) runCatching { store.save(pruned) }
                (if(includeHidden)rows else DogMutations.active(rows)).map { DogProfile(
                    it.dog.id, it.dog.name, it.dog.seenAt, it.dog.rssi,
                    it.dog.photoRevision, it.dog.assignmentRevision, it.dog.phoneSighting, it.dog.battery, it.dog.signalAt, it.grant.accountRole, it.dog.deviceInfo,
                    it.dog.hiddenLocally,it.dog.localBatteryReplacedAt,it.dog.ownerContactNote,
                ) }
            } finally { rows.forEach { it.close() } }
        }
    }

    suspend fun <T> withOwnedCollars(includeHidden:Boolean=false,block: suspend (List<EnrolledCollar>) -> T): T {
        // Assign inside IO, close outside even if dispatch is cancelled before
        // the caller observes the result.
        var rows: List<EnrolledCollar> = emptyList()
        return try {
            withContext(Dispatchers.IO) { rows = store.load() }
            block(if(includeHidden) rows else DogMutations.active(rows))
        } finally { rows.forEach { it.close() } }
    }

    suspend fun <T> withGrant(dogId: String, block: suspend (CollarGrant) -> T): T =
        withOwnedCollars { rows ->
            val owned = rows.singleOrNull { it.dog.id == dogId }
                ?: throw OperationFailure("Re-enrol this tracker", "OWNED_COLLAR_MISSING")
            block(owned.grant)
        }

    /** Takes ownership of incoming grant buffers; closes on every completion path. */
    suspend fun addAuthorised(grants: List<CollarGrant>) {
        try { withContext(Dispatchers.IO) { store.mergeAuthorised(grants) } }
        finally { grants.forEach { it.close() } }
    }

    /** Original compatibility API. New coordinator must send assignment-tagged observations. */
    suspend fun observe(sightings: Map<String, Pair<Long, Int>>) = withContext(Dispatchers.IO) {
        store.observe(sightings)
    }

    /** One encrypted save for an owner-matched batch. Stale/invalid updates ignored atomically. */
    suspend fun recordRadioSightings(updates: List<RadioSightingUpdate>): Set<String> =
        if (updates.isEmpty()) emptySet() else withContext(Dispatchers.IO) {
            synchronized(store) {
                val rows = store.load()
                try {
                    val mutation = DogMutations.radioSightings(rows, updates)
                    if (mutation.changed) store.save(mutation.rows)
                    mutation.accepted
                } finally { rows.forEach { it.close() } }
            }
        }

    suspend fun recordRadioSighting(id: String, expectedAssignmentRevision: Long, seenAt: Long, rssi: Int?): Boolean =
        id in recordRadioSightings(listOf(RadioSightingUpdate(id, expectedAssignmentRevision, seenAt, rssi)))

    /** Owner proof/ACK updates presence, but an old cached signal retains its
     * original advertisement timestamp; no signal sample means preserve the
     * last actual one until it naturally ages out. */
    suspend fun recordAuthenticatedSighting(id: String, expectedAssignmentRevision: Long,
                                            observation: AuthenticatedObservation): Boolean =
        id in recordRadioSightings(listOf(RadioSightingUpdate(id, expectedAssignmentRevision, observation.seenAt,
            observation.signal?.rssi, observation.signal?.observedAt, preserveSignalWhenUnknown = true)))

    /** Verified replies only; never called for an attempted or ambiguous write. */
    suspend fun recordAcknowledgement(id: String, expectedAssignmentRevision: Long,
                                      event: TrackerAck): Boolean =
        recordIfCurrent(id, expectedAssignmentRevision) { dog ->
            val now = System.currentTimeMillis()
            AckHistory.append(dog.acknowledgements, dog.activityClearedAt, event, now)
                ?.let { dog.copy(acknowledgements = it) }
        }

    /** Explicit selected-assignment history read; no transport IDs/keys returned. */
    suspend fun acknowledgements(id: String, expectedAssignmentRevision: Long): List<TrackerAck> =
        withContext(Dispatchers.IO) {
            synchronized(store) {
                val rows = store.load()
                try {
                    val pruned = DogMutations.pruneAcknowledgements(rows, System.currentTimeMillis())
                    if (pruned != rows) store.save(pruned)
                    pruned.singleOrNull { it.dog.id == id && it.dog.assignmentRevision == expectedAssignmentRevision }
                        ?.dog?.acknowledgements.orEmpty()
                } finally { rows.forEach { it.close() } }
            }
        }

    suspend fun clearAcknowledgements(id: String, expectedAssignmentRevision: Long): Boolean =
        recordIfCurrent(id, expectedAssignmentRevision) { it.copy(acknowledgements = emptyList(), activityClearedAt = System.currentTimeMillis()) }

    suspend fun recordPhoneSighting(id: String, expectedAssignmentRevision: Long, sighting: PhoneSighting): Boolean =
        recordIfCurrent(id, expectedAssignmentRevision) { dog ->
            // A phone fix is valid only alongside an actual previously accepted
            // radio sighting of this same assignment, not just a position fix.
            if (dog.seenAt == null || sighting.seenAt > dog.seenAt ||
                (dog.phoneSighting != null && sighting.seenAt < dog.phoneSighting.seenAt)) null
            else if (dog.phoneSighting != null && sighting.seenAt == dog.phoneSighting.seenAt &&
                sighting.accuracyMetres > dog.phoneSighting.accuracyMetres) null
            else dog.copy(phoneSighting = sighting)
        }

    suspend fun recordBattery(id: String, expectedAssignmentRevision: Long, reading: BatteryReading): Boolean {
        val accepted=recordIfCurrent(id, expectedAssignmentRevision) { dog ->
            if (dog.battery != null && (reading.observedAt < dog.battery.observedAt ||
                (reading.observedAt == dog.battery.observedAt &&
                    dog.battery.source == BatterySource.STANDARD_BLE &&
                    reading.source != BatterySource.STANDARD_BLE))) null
            else dog.copy(battery = reading)
        }
        // Never notify for a failed/stale write. The optional observer runs
        // outside the encrypted profile monitor and cannot block owner data.
        if(accepted)try{onBatteryRecorded(ReadyAssignment(id,expectedAssignmentRevision),reading)}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){}
        return accepted
    }

    /** Account-reported non-location metadata is independent of optional
     * Map history, analogous to cached battery information. Bind updates to
     * the exact current assignment and keep their own retrieval timestamps. */
    suspend fun recordDeviceInfo(id:String, expectedAssignmentRevision:Long, info:TrackerDeviceInfo):Boolean =
        recordIfCurrent(id, expectedAssignmentRevision) { dog ->
            val newest = TrackerDeviceInfoCodec.newer(dog.deviceInfo,info)
            if (newest == dog.deviceInfo) null else dog.copy(deviceInfo=newest)
        }

    /** Explicit local note only. Does not change battery measurements or
     * acknowledge/reset any alert. An actual newer source reading decides. */
    suspend fun recordBatteryReplacement(id:String,expectedAssignmentRevision:Long,at:Long?):Boolean {
        require(at==null||at in TrackerDeviceInfoCodec.MIN_DATE_MS..System.currentTimeMillis())
        return recordIfCurrent(id,expectedAssignmentRevision){dog->dog.copy(localBatteryReplacedAt=at)}
    }

    /** Optional owner "If found" note. Null or blank removes it; never changes
     * the radio assignment, grant or any measurement. */
    suspend fun setOwnerNote(id:String,expectedAssignmentRevision:Long,note:String?):Boolean {
        val cleaned=OwnerCard.validatedNote(note)
        return recordIfCurrent(id,expectedAssignmentRevision){dog->
            if(dog.ownerContactNote==cleaned)null else dog.copy(ownerContactNote=cleaned)
        }
    }

    /** Caller serializes this with the radio admission gate. */
    suspend fun setHidden(id:String,expectedAssignmentRevision:Long,hidden:Boolean) =
        mutate {rows->DogMutations.visibility(rows,id,expectedAssignmentRevision,hidden)}

    suspend fun rename(id: String, name: String) {
        val trimmed = name.trim().take(100)
        require(trimmed.isNotBlank())
        mutate { rows -> DogMutations.rename(rows, id, trimmed) }
    }

    /** Array order in the existing encrypted vault is the authoritative tracker order.
     * Move a stable dog ID against the current durable list, not a stale UI index. */
    suspend fun move(id: String, direction: Int) = mutate { rows -> DogMutations.move(rows, id, direction) }

    suspend fun reorder(ids: List<String>) = mutate { rows -> DogMutations.reorder(rows, ids) }

    /** UI must explicitly confirm before removing a dog. Delete photo only after vault success. */
    suspend fun remove(id: String) = photoActions.withLock {
        mutate(prune = true) { rows -> DogMutations.remove(rows, id) }
    }

    /**
     * New grant must come from owner's fresh selection. Preserve dog UUID,
     * name and photo; a different tracker gets a new assignment revision and
     * none of the retired tracker's observations. Close incoming buffer.
     */
    suspend fun replace(id: String, grant: CollarGrant) {
        try { mutate { rows -> DogMutations.replace(rows, id, grant) } }
        finally { grant.close() }
    }

    /** Optional Android Photo Picker URI from the Activity, never persisted. */
    suspend fun setPhoto(id: String, uri: Uri) = photoActions.withLock {
        ProfileId.requireValid(id)
        val photoStore = photos ?: throw OperationFailure("Photo storage is unavailable", "PHOTO_UNAVAILABLE")
        withContext(Dispatchers.IO) {
            val encoded = photoStore.prepare(uri) // decode outside vault monitor
            try {
                synchronized(store) {
                    val rows = store.load()
                    try {
                        if (rows.none { it.dog.id == id })
                            throw OperationFailure("Tracker not found", "OWNED_COLLAR_MISSING")
                        val revision = ProfileId.create()
                        val changed = DogMutations.photo(rows, id, revision)
                        try {
                            photoStore.write(id, revision, encoded)
                            store.save(changed) // authoritative pointer commit
                        } catch (e: Exception) {
                            // A post-commit I/O failure can be ambiguous. Do
                            // not delete either revision until the durable
                            // vault can be read successfully.
                            pruneFromDurableVault()
                            throw e
                        }
                        prunePhotos(changed)
                    } finally { rows.forEach { it.close() } }
                }
            } finally { encoded.fill(0) }
        }
    }

    suspend fun removePhoto(id: String) = photoActions.withLock {
        ProfileId.requireValid(id)
        mutate(prune = true) { rows -> DogMutations.photo(rows, id, null) }
    }

    /** No private URI/path or account data returned to UI; malformed/missing file => placeholder. */
    suspend fun loadPhoto(id: String): Bitmap? = withContext(Dispatchers.IO) {
        if (!ProfileId.isValid(id)) return@withContext null
        val photoStore = photos ?: return@withContext null
        synchronized(store) {
            val rows = try { store.load() } catch (_: Exception) { return@synchronized null }
            try {
                rows.singleOrNull { it.dog.id == id }?.dog?.photoRevision?.let { revision ->
                    photoStore.load(id, revision)
                }
            } finally { rows.forEach { it.close() } }
        }
    }

    private suspend fun recordIfCurrent(
        id: String,
        expected: Long,
        update: (DogCollar) -> DogCollar?,
    ): Boolean = withContext(Dispatchers.IO) {
        synchronized(store) {
            val rows = store.load()
            try {
                val mutation = DogMutations.current(rows, id, expected, update)
                if (mutation.changed) store.save(mutation.rows)
                mutation.accepted
            } finally { rows.forEach { it.close() } }
        }
    }

    private suspend fun mutate(prune: Boolean = false,
                               transform: (List<EnrolledCollar>) -> List<EnrolledCollar>) =
        withContext(Dispatchers.IO) {
            synchronized(store) {
                val records = store.load()
                try {
                    val next = transform(records)
                    store.save(next)
                    if (prune) prunePhotos(next)
                } finally { records.forEach { it.close() } }
            }
        }

    /** Called only under the vault monitor, using a successfully read/committed list. */
    private fun prunePhotos(rows: List<EnrolledCollar>) {
        runCatching { photos?.prune(rows.associate { it.dog.id to it.dog.photoRevision }) }
    }

    private fun pruneFromDurableVault() {
        runCatching {
            val durable = store.load()
            try { prunePhotos(durable) } finally { durable.forEach { it.close() } }
        }
    }
}

/** Pure mutation rules with no filesystem, Android dependency, or BLE access. */
internal object DogMutations {
    fun active(rows:List<EnrolledCollar>):List<EnrolledCollar> = rows.filterNot{it.dog.hiddenLocally}

    /** Visibility is a local, explicit transition, not a new owner grant.
     * Invalidate stale radio/widget/alert/Map revision callbacks on both
     * hide and restore while retaining the same name/photo/key/order. */
    fun visibility(rows:List<EnrolledCollar>,id:String,expected:Long,hidden:Boolean):List<EnrolledCollar>{
        val row=rows.singleOrNull{it.dog.id==id&&it.dog.assignmentRevision==expected}
            ?:throw OperationFailure("Tracker changed. Try again.","STALE_ASSIGNMENT")
        if(row.dog.hiddenLocally==hidden)return rows
        return rows.map{if(it!==row)it else EnrolledCollar(
            row.dog.copy(hiddenLocally=hidden,assignmentRevision=Math.addExact(expected,1L)),row.grant)}
    }

    /** Reorder active items using their current ID set; hidden slots and
     * relative order stay unchanged until the user explicitly restores. */
    fun reorder(rows: List<EnrolledCollar>, ids: List<String>): List<EnrolledCollar> {
        val active=active(rows)
        val byId=active.associateBy{it.dog.id}
        require(byId.size==active.size&&ids.size==active.size&&ids.toSet()==byId.keys){"Tracker list changed"}
        val ordered=ids.map{byId.getValue(it)}.iterator()
        return rows.map{if(it.dog.hiddenLocally)it else ordered.next()}
    }

    fun move(rows: List<EnrolledCollar>, id: String, direction: Int): List<EnrolledCollar> {
        require(direction == -1 || direction == 1)
        val ids=active(rows).map{it.dog.id}.toMutableList()
        val from=ids.indexOf(id)
        require(from>=0){"Tracker not found"}
        val to=from+direction
        if(to !in ids.indices)return rows
        ids.add(to,ids.removeAt(from))
        return reorder(rows,ids)
    }

    fun rename(rows: List<EnrolledCollar>, id: String, name: String): List<EnrolledCollar> {
        require(name.isNotBlank() && name.length <= 100)
        require(rows.count { it.dog.id == id } == 1) { "Tracker not found" }
        return rows.map { row ->
            if (row.dog.id != id) row else EnrolledCollar(row.dog.copy(name = name), row.grant)
        }
    }

    fun remove(rows: List<EnrolledCollar>, id: String): List<EnrolledCollar> {
        require(rows.count { it.dog.id == id } == 1) { "Tracker not found" }
        return rows.filterNot { it.dog.id == id }
    }

    fun photo(rows: List<EnrolledCollar>, id: String, revision: String?): List<EnrolledCollar> {
        if (revision != null) ProfileId.requireValid(revision)
        require(rows.count { it.dog.id == id } == 1) { "Tracker not found" }
        return rows.map { row ->
            if (row.dog.id != id) row else EnrolledCollar(row.dog.copy(photoRevision = revision), row.grant)
        }
    }

    fun replace(rows: List<EnrolledCollar>, id: String, grant: CollarGrant): List<EnrolledCollar> {
        require(grant.accountRole.canEnroll) { "New tracker ownership is not verified" }
        require(rows.count { it.dog.id == id && !it.dog.hiddenLocally } == 1) { "Tracker not found" }
        require(rows.none { it.dog.id != id && (it.grant.id == grant.id ||
            (grant.address != null && it.grant.address == grant.address)) }) { "Tracker already assigned" }
        return rows.map { row ->
            if (row.dog.id != id) row else if (row.grant.id == grant.id)
                EnrolledCollar(row.dog.copy(transportId = grant.id, deviceInfo=TrackerDeviceInfoCodec.newer(row.dog.deviceInfo,grant.deviceInfo)), grant)
            else EnrolledCollar(
                row.dog.copy(transportId = grant.id, seenAt = null, rssi = null,
                    assignmentRevision = Math.addExact(row.dog.assignmentRevision, 1L),
                    phoneSighting = null, battery = null, acknowledgements = emptyList(), activityClearedAt = null, signalAt = null, deviceInfo=grant.deviceInfo, localBatteryReplacedAt=null, ownerContactNote=null), grant
            )
        }
    }

    fun mergeAuthorised(rows: List<EnrolledCollar>, grants: List<CollarGrant>): List<EnrolledCollar> {
        require(grants.all { it.accountRole.canEnroll }) { "New tracker ownership is not verified" }
        require(grants.map { it.id }.toSet().size == grants.size) { "Duplicate tracker selection" }
        val incomingAddresses = grants.mapNotNull { it.address }
        require(incomingAddresses.toSet().size == incomingAddresses.size) { "Duplicate tracker selection" }
        val result = rows.toMutableList()
        for (grant in grants) {
            // Address alone is not identity. Never silently replace or merge a
            // different tracker based on a coincident/rotating address.
            require(result.none { it.grant.id != grant.id && grant.address != null &&
                it.grant.address == grant.address }) { "Tracker address already assigned; use Replace" }
            val index = result.indexOfFirst { it.grant.id == grant.id }
            if (index >= 0) {
                val current = result[index]
                result[index] = EnrolledCollar(current.dog.copy(transportId = grant.id, deviceInfo=TrackerDeviceInfoCodec.newer(current.dog.deviceInfo,grant.deviceInfo)), grant)
            } else result.add(EnrolledCollar.new(grant))
        }
        require(result.size <= CollarVaultCodec.MAX_ROWS) { "Too many trackers" }
        return result
    }

    fun pruneAcknowledgements(rows: List<EnrolledCollar>, now: Long): List<EnrolledCollar> = rows.map { row ->
        val cutoff = row.dog.activityClearedAt?.takeIf { ActivityRetention.valid(it, now) }
        val retained = AckHistory.retain(row.dog.acknowledgements, now).filter { cutoff == null || it.at > cutoff }
        if (retained == row.dog.acknowledgements && cutoff == row.dog.activityClearedAt) row
        else EnrolledCollar(row.dog.copy(acknowledgements = retained, activityClearedAt = cutoff), row.grant)
    }

    data class RadioMutation(val rows: List<EnrolledCollar>, val accepted: Set<String>, val changed: Boolean)
    fun radioSightings(rows: List<EnrolledCollar>, updates: List<RadioSightingUpdate>): RadioMutation {
        val grouped = updates.groupBy { it.dogId }
        val accepted = LinkedHashSet<String>()
        var changed = false
        val next = rows.map { row ->
            val dog = row.dog
            if(dog.hiddenLocally)return@map row
            val best = grouped[dog.id]?.asSequence()?.filter { hit ->
                hit.assignmentRevision == dog.assignmentRevision &&
                    hit.seenAt > 0 && (hit.rssi == null || hit.rssi in -127..-1) &&
                    (hit.signalAt == null || (hit.rssi != null && hit.signalAt in 1L..hit.seenAt)) &&
                    (hit.rssi == null || hit.signalAt != null) &&
                    (dog.seenAt == null || hit.seenAt >= dog.seenAt)
            }?.maxByOrNull { it.seenAt }
            if (best == null) row else {
                accepted.add(dog.id)
                val replaceSignal = if (best.signalAt != null)
                    dog.signalAt == null || best.signalAt >= dog.signalAt
                else !best.preserveSignalWhenUnknown
                val updated = dog.copy(seenAt = best.seenAt,
                    rssi = if (replaceSignal) best.rssi else dog.rssi,
                    signalAt = if (replaceSignal) best.signalAt else dog.signalAt)
                if (updated == dog) row else {
                    changed = true
                    EnrolledCollar(updated, row.grant)
                }
            }
        }
        return RadioMutation(next, accepted, changed)
    }

    data class CurrentMutation(val rows: List<EnrolledCollar>, val accepted: Boolean, val changed: Boolean)
    fun current(rows: List<EnrolledCollar>, id: String, expected: Long,
                update: (DogCollar) -> DogCollar?): CurrentMutation {
        val row = rows.singleOrNull { it.dog.id == id && it.dog.assignmentRevision == expected && !it.dog.hiddenLocally }
            ?: return CurrentMutation(rows, false, false)
        val updated = update(row.dog) ?: return CurrentMutation(rows, false, false)
        // Callback updates local metadata only. Never change the mapping.
        require(updated.id == row.dog.id && updated.transportId == row.dog.transportId &&
            updated.assignmentRevision == expected && !updated.hiddenLocally)
        if (updated == row.dog) return CurrentMutation(rows, true, false)
        return CurrentMutation(rows.map {
            if (it !== row) it else EnrolledCollar(updated, row.grant)
        }, true, true)
    }
}
