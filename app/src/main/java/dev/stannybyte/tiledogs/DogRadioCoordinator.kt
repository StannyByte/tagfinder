package dev.stannybyte.tiledogs

import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock

internal data class RadioDogState(
    val assignmentRevision: Long,
    val rssi: Int? = null,
    val seenAt: Long? = null,
    val phase: ConnectionPhase = ConnectionPhase.IDLE,
    val detail: String = "",
    val mayBeRinging: Boolean = false,
    val activeAction: RingAction? = null,
    val recoveryUntil: Long? = null,
    val ready: Boolean = false,
    val signalAt: Long? = null,
    val signalEvaluated: Boolean = false,
)
internal data class ActiveRadioCommand(
    val serial: Long, val dogId: String, val assignmentRevision: Long, val action: RingAction,
    val checkReadyOnly: Boolean = false,
    val previewSound:RingSound?=null,
)
internal enum class RadioSubmission { ACCEPTED, BUSY, STALE_ASSIGNMENT, NOT_FOUND, PERMISSION_REQUIRED, INSTALLER_ACTIVE }

/** One app-scope command arbiter for the main UI and widget. The only automatic
 * command it can originate is a STOP within an existing explicit Ring's safety
 * window. No Ring is queued, replayed after a write, or restored from disk. */
internal class DogRadioCoordinator(
    private val dogs: DogRepository,
    private val transport: BluetoothTransport,
    private val diagnostics: RedactedDiagnostics,
    private val journal: RingSafetyJournal,
    private val permitted: () -> Boolean,
    private val settings: () -> RingSettings,
    private val onStateChanged: () -> Unit = {},
    private val updateHandoff: UpdateHandoffGate,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val admission = Mutex()
    private val radio = Mutex()
    private val mutableStates = MutableStateFlow<Map<String, RadioDogState>>(emptyMap())
    val states: StateFlow<Map<String, RadioDogState>> = mutableStates.asStateFlow()
    private val mutableActivityChanged = MutableStateFlow(0L)
    val activityChanged: StateFlow<Long> = mutableActivityChanged.asStateFlow()
    private val mutableActive = MutableStateFlow<ActiveRadioCommand?>(null)
    val active: StateFlow<ActiveRadioCommand?> = mutableActive.asStateFlow()
    private val mutableSoundPreview=MutableStateFlow<SoundPreview?>(null)
    val soundPreview:StateFlow<SoundPreview?> = mutableSoundPreview.asStateFlow()
    private val mutableScanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = mutableScanning.asStateFlow()
    private val mutableMessage = MutableStateFlow("")
    val message: StateFlow<String> = mutableMessage.asStateFlow()
    private data class Sound(
        val pending: PendingRingSafety,
        var link: ActiveRingSession? = null,
        var job: Job? = null,
        var autoAttempted: Boolean = false,
        var hardwareSeconds: Int? = null,
        val previewSerial:Long?=null,
    )
    private val sounds = mutableMapOf<String, Sound>()
    private val readyPool=ForegroundReadyPool<PreparedTrackerLink>(SystemClock::elapsedRealtime)
    private val readyMonitors=mutableMapOf<ReadyAssignment,Job>()
    private var foregroundVisible=false
    private var firstForegroundScan=true
    private val presencePolicy = ForegroundPresencePolicy(SystemClock::elapsedRealtime)
    private val stopping = mutableSetOf<String>()
    private var restored = false
    private var mutating = false
    private var commandJob: Job? = null
    private var discoveryJob: Job? = null
    private var serial = 0L

    private suspend fun restore() {
        if (restored) return
        val current = dogs.profiles().associate { it.id to it.assignmentRevision }
        val rows = withContext(Dispatchers.IO) {
            journal.prune(current)
            journal.load()
        }
        for (row in rows) {
            sounds[row.dogId] = Sound(row)
            update(row.dogId,row.assignmentRevision) {
                it.copy(mayBeRinging=true,phase=ConnectionPhase.STOP_UNCONFIRMED,
                    detail="Previous ring not confirmed stopped",recoveryUntil=row.recoveryUntil)
            }
        }
        restored = true
    }

    // Only invoked from a visible activity; widgets rendering/boot never send.
    fun resumeSafety() {
        scope.launch {
            try {
                admission.withLock {
                    restore()
                    if (!permitted() || mutating) return@withLock
                    sounds.values.toList().filter { it.job == null && !it.autoAttempted &&
                        it.pending.dogId != mutableActive.value?.dogId && it.pending.dogId !in stopping &&
                        it.pending.remainingRecovery(System.currentTimeMillis()) > 0L
                    }.forEach { schedule(it,0L) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutableMessage.value="Could not restore the ring safety record." }
        }
    }

    /** Same mutex as both Activity and widget request(). Persist a lease
     * before PackageInstaller may stage/commit; no check-then-play race. */
    suspend fun beginInstallerHandoff(versionCode:Long):UpdateHandoff? =
        withContext(Dispatchers.Main.immediate) {
            admission.withLock {
                restore()
                if (mutableActive.value!=null || stopping.isNotEmpty() || mutating ||
                    sounds.isNotEmpty() || mutableStates.value.values.any{it.mayBeRinging})
                    return@withLock null
                val lease=updateHandoff.reserve(versionCode) ?: return@withLock null
                // Existing warmups never write PLAY; cancel before handing
                // over to the system and never queue a new user command.
                cancelWarmups()
                setReadyForeground(false)
                syncReadyStates()
                lease
            }
        }

    /** Sound choice is local, assignment-scoped metadata. Serialize it with
     * widget/activity command admission without dropping a valid ready link. */
    suspend fun setRingSound(id:String,revision:Long,sound:RingSound,heardAndSilent:Boolean=false)=withContext(Dispatchers.Main.immediate){
        admission.withLock{
            restore()
            if(updateHandoff.blocksNewSound())throw OperationFailure("Finish or cancel the app update first.","INSTALLER_ACTIVE")
            if(mutableActive.value!=null||stopping.isNotEmpty()||mutating||sounds.containsKey(id))
                throw OperationFailure("Stop the tracker first, then try again.","COMMAND_ACTIVE")
            val profile=dogs.profiles().singleOrNull{it.id==id&&it.assignmentRevision==revision}
                ?:throw OperationFailure("Tracker changed. Choose its current sound.","STALE_ASSIGNMENT")
            val proof=mutableSoundPreview.value?.confirms(ReadyAssignment(id,revision),sound,heardAndSilent)==true
            if(!selectableRingSound(sound,profile.verifiedRingSounds)&&!proof)
                throw OperationFailure("Test this sound, then confirm you heard it and it stopped.","SOUND_TEST_REQUIRED")
            if(!dogs.setRingSound(id,revision,sound,proof))
                throw OperationFailure("Tracker changed. Choose its current sound.","STALE_ASSIGNMENT")
            if(proof)mutableSoundPreview.value=null
            onStateChanged()
        }
    }

    /** Authorisation-changing mutations are excluded until sound uncertainty is
     * resolved. No stale timer/queued widget may address a replacement collar. */
    suspend fun mutateAssignments(dogId:String? = null, change:suspend () -> Unit) =
        withContext(Dispatchers.Main.immediate) {
            admission.withLock {
                restore()
                if(updateHandoff.blocksNewSound())throw OperationFailure("Finish or cancel the app update first.","INSTALLER_ACTIVE")
                if (mutableActive.value != null || stopping.isNotEmpty() || mutating ||
                    (dogId != null && sounds.containsKey(dogId)))
                    throw OperationFailure("Stop the tracker first, then try again.","COMMAND_ACTIVE")
                mutating=true
                try {
                    cancelWarmups()
                    discoveryJob?.cancelAndJoin()
                    readyPool.clearAssignments()
                    syncReadyStates()
                    change()
                    transport.invalidateGrants()
                    val assignments=dogs.profiles().associate { it.id to it.assignmentRevision }
                    mutableStates.value=mutableStates.value.filter { (id,state) -> assignments[id]==state.assignmentRevision }
                    if(mutableSoundPreview.value?.let{assignments[it.assignment.dogId]!=it.assignment.assignmentRevision}==true)
                        mutableSoundPreview.value=null
                    withContext(Dispatchers.IO) { journal.prune(assignments) }
                    onStateChanged()
                } finally { mutating=false }
            }
        }

    suspend fun discardExpiredSafety(id:String,revision:Long) = withContext(Dispatchers.Main.immediate) {
        admission.withLock {
            restore()
            val sound=sounds[id] ?: throw OperationFailure("No pending ring record","NO_RING_RECORD")
            if(sound.pending.assignmentRevision!=revision || id in stopping ||
                mutableActive.value?.dogId==id || sound.link?.connected==true ||
                !sound.pending.canDiscard(System.currentTimeMillis()))
                throw OperationFailure("Wait until the stop recovery window ends","RECOVERY_ACTIVE")
            sound.job?.cancelAndJoin()
            withContext(Dispatchers.IO){journal.clear(id,revision)}
            sounds.remove(id)
            update(id,revision){it.copy(mayBeRinging=false,recoveryUntil=null,
                phase=ConnectionPhase.STOP_UNCONFIRMED,detail="Stop not confirmed · record cleared")}
            log(RingAction.STOP,"OWNER_DISCARDED_EXPIRED_RECORD",SystemClock.elapsedRealtime())
        }
    }

    /** Main activity visibility only; no widget/provider/boot event creates
     * a ready lease. A deliberate bounded active song retains its own handle. */
    fun startPresence(){
        if(!foregroundVisible)firstForegroundScan=true
        foregroundVisible=true
        setReadyForeground(permitted()&&!updateHandoff.blocksNewSound())
        syncReadyStates()
    }
    fun cancelPresence(){
        foregroundVisible=false
        cancelWarmups()
        setReadyForeground(false)
        syncReadyStates()
    }
    private fun setReadyForeground(active:Boolean){
        transport.setForegroundPresence(active)
        readyPool.setForeground(active)
    }
    private fun cancelWarmups(){
        readyPool.cancelPreparations()
        discoveryJob?.cancel()
    }
    private fun soundingLinks()=sounds.values.count{it.link?.connected==true}
    private fun syncReadyStates(){
        val ready=readyPool.readyKeys()
        readyMonitors.keys.filter{it !in ready}.forEach{readyMonitors.remove(it)?.cancel()}
        for((id,state) in mutableStates.value.toList()){
            val isReady=ReadyAssignment(id,state.assignmentRevision) in ready
            if(isReady!=state.ready)update(id,state.assignmentRevision){it.copy(ready=isReady)}
        }
    }
    private fun claimReady(id:String,revision:Long):PreparedTrackerLink?{
        val assignment=ReadyAssignment(id,revision)
        val link=readyPool.claim(assignment)
        link?.requestHandoff()
        readyMonitors.remove(assignment)?.cancel()
        syncReadyStates()
        return link
    }
    private fun monitorReady(reservation:ForegroundReadyPool.Reservation,link:PreparedTrackerLink){
        val assignment=reservation.assignment
        readyMonitors.remove(assignment)?.cancel()
        val readyAt=SystemClock.elapsedRealtime()
        val monitor=scope.launch(start=CoroutineStart.LAZY){
            val invalidated=withTimeoutOrNull(ForegroundReadyPool.LEASE_MS){link.awaitInvalidation()}
            if(readyPool.discard(assignment,link,failed=invalidated!=null)){
                diagnostics.record(DiagnosticEvent(DiagnosticKind.COMMAND,action=RingAction.CHECK,
                    code=invalidated?.diagnosticCode?:"READY_LEASE_EXPIRED",elapsedMs=SystemClock.elapsedRealtime()-readyAt))
                syncReadyStates()
            }
        }
        readyMonitors[assignment]=monitor
        monitor.start()
    }

    fun discover(){
        if(!foregroundVisible||!permitted()||updateHandoff.blocksNewSound()){
            setReadyForeground(false)
            syncReadyStates()
            return
        }
        setReadyForeground(true)
        syncReadyStates()
        if(mutableScanning.value||mutableActive.value!=null||mutating||stopping.isNotEmpty()||
            !presencePolicy.eligible(firstForegroundScan))return
        mutableScanning.value=true
        val began=SystemClock.elapsedRealtime()
        discoveryJob=scope.launch {
            try {
                admission.withLock { restore() }
                radio.withLock {
                    dogs.withOwnedCollars { rows ->
                        // A connected tag may stop advertising. Do not mark
                        // already-ready or deliberately sounding devices absent.
                        val ready=readyPool.readyKeys()
                        val scanRows=rows.filter{row->
                            ReadyAssignment(row.dog.id,row.dog.assignmentRevision) !in ready &&
                                row.dog.id !in sounds && row.dog.id !in stopping
                        }
                        if(scanRows.isEmpty())return@withOwnedCollars
                        val wallNow=System.currentTimeMillis()
                        val stale=scanRows.any{row->
                            val last=mutableStates.value[row.dog.id]?.takeIf{it.assignmentRevision==row.dog.assignmentRevision}?.seenAt
                                ?:row.dog.seenAt
                            PresenceFreshness.age(last,wallNow)?.let{it>ForegroundPresencePolicy.STALE_CANDIDATE_MS}!=false
                        }
                        val plan=presencePolicy.begin(firstForegroundScan,stale)?:return@withOwnedCollars
                        firstForegroundScan=false
                        diagnostics.record(DiagnosticEvent(DiagnosticKind.SCAN,
                            code=plan.diagnosticCode,targetCount=scanRows.size))
                        val revisions=scanRows.associate{it.dog.id to it.dog.assignmentRevision}
                        val hits=transport.scanOwned(scanRows,timeoutMs=plan.timeoutMs,
                            lowLatency=plan.lowLatency).associateBy{it.ownId}
                        presencePolicy.completed(scanRows.size,hits.size)
                        val updates=hits.values.mapNotNull{hit->revisions[hit.ownId]?.let{
                            RadioSightingUpdate(hit.ownId,it,hit.seenAt,hit.rssi,hit.signalAt)
                        }}
                        val accepted=dogs.recordRadioSightings(updates)
                        val current=dogs.profiles().associate{it.id to it.assignmentRevision}
                        diagnostics.record(DiagnosticEvent(DiagnosticKind.SCAN,code="COMPLETE",
                            elapsedMs=SystemClock.elapsedRealtime()-began,matchedCount=hits.size,targetCount=scanRows.size,
                            connectableCount=hits.values.count{it.connectable}))
                        for((id,revision) in revisions)if(current[id]==revision){
                            val hit=hits[id]
                            // A missed batch is not proof of distance or radio
                            // loss. Preserve actual last observed facts; age
                            // them normally instead of greying immediately.
                            if(hit!=null&&id in accepted)update(id,revision){old->
                                val replaceSignal=hit.signalAt==null||old.signalAt==null||hit.signalAt>=old.signalAt
                                old.copy(rssi=if(replaceSignal)hit.rssi else old.rssi,seenAt=hit.seenAt,
                                    signalAt=if(replaceSignal)hit.signalAt else old.signalAt,signalEvaluated=true,
                                    phase=if(old.mayBeRinging||old.activeAction!=null)old.phase else ConnectionPhase.IDLE,
                                    detail=if(old.mayBeRinging||old.activeAction!=null)old.detail else "")
                            }
                        }
                        if(foregroundVisible&&permitted()&&mutableActive.value==null&&stopping.isEmpty()){
                            // Stable assignment IDs from the same owner-only scan.
                            // prepareOwned will independently require a fresh
                            // connectable cached advert before connecting.
                            val candidates=scanRows.mapNotNull{row->
                                val id=row.dog.id;val revision=row.dog.assignmentRevision
                                if(id in accepted&&hits[id]?.connectable==true&&current[id]==revision&&id !in sounds)
                                    ReadyAssignment(id,revision) else null
                            }.sortedBy { hits[it.dogId]?.seenAt ?: Long.MAX_VALUE }
                            // Earliest still-fresh owner advertisement first within
                            // the pool's existing stable cooldown/fairness order.
                            val reservations=readyPool.reserve(candidates,soundingLinks())
                            syncReadyStates()
                            val limiter=Semaphore(ForegroundReadyPool.MAX_CONCURRENT_PREPARATIONS)
                            coroutineScope{
                                for(reservation in reservations)launch{
                                    limiter.withPermit{
                                        val row=scanRows.singleOrNull{it.dog.id==reservation.assignment.dogId &&
                                            it.dog.assignmentRevision==reservation.assignment.assignmentRevision}
                                        if(row==null)readyPool.abandon(reservation,failed=false)
                                        else prepareReady(reservation,row)
                                    }
                                }
                            }
                        }
                    }
                }
                mutableMessage.value=""
            }catch(e:CancellationException){throw e}
            catch(e:Exception){
                diagnostics.record(DiagnosticEvent(DiagnosticKind.SCAN,code=(e as? OperationFailure)?.code?:"FAILED",
                    elapsedMs=SystemClock.elapsedRealtime()-began))
                mutableMessage.value=friendly(e,"Bluetooth scan could not complete.")
            }finally{
                // Any queued/cancelled preparation not published loses its
                // reservation. Completed ready handles stay until lease/claim.
                readyPool.cancelPreparations()
                syncReadyStates()
                mutableScanning.value=false
                onStateChanged()
            }
        }
    }

    private suspend fun prepareReady(reservation:ForegroundReadyPool.Reservation,row:EnrolledCollar){
        val id=reservation.assignment.dogId;val rev=reservation.assignment.assignmentRevision
        val began=SystemClock.elapsedRealtime()
        var temporary:PreparedTrackerLink?=null
        var failed=false
        try{
            if(!foregroundVisible||!permitted()||mutableActive.value!=null||id in sounds||stopping.isNotEmpty())return
            temporary=transport.prepareOwned(row.grant){phase->
                update(id,rev){state->
                    if(state.activeAction==null&&!state.mayBeRinging)state.copy(phase=phase,detail=phaseLabel(phase))
                    else state
                }
            }
            val link=temporary?:run {
                // Owner advert was seen, but its connection opportunity was
                // no longer fresh (or Bluetooth switched off before setup).
                // This is distinct from an actual failed GATT handshake.
                diagnostics.record(DiagnosticEvent(DiagnosticKind.COMMAND,action=RingAction.CHECK,
                    code="READY_NO_FRESH_ADVERT",elapsedMs=SystemClock.elapsedRealtime()-began))
                return
            }
            if(!foregroundVisible||!permitted()||mutableActive.value!=null||id in sounds||stopping.isNotEmpty())return
            val published=readyPool.publish(reservation,link)
            temporary=null // pool adopted or closed the handle
            if(published){
                monitorReady(reservation,link)
                syncReadyStates()
                update(id,rev){it.copy(phase=ConnectionPhase.IDLE,detail="")}
                diagnostics.record(DiagnosticEvent(DiagnosticKind.COMMAND,action=RingAction.CHECK,code="READY_AUTHENTICATED",
                    elapsedMs=SystemClock.elapsedRealtime()-began))
                recordSighting(id,rev,link.observation)
            }
        }catch(e:CancellationException){throw e}
        catch(e:Exception){
            failed=true
            // Proactive failure is not a failed user Ring. Back off without
            // showing an error banner or repeatedly fighting another phone.
            diagnostics.record(DiagnosticEvent(DiagnosticKind.COMMAND,action=RingAction.CHECK,
                code=(e as? OperationFailure)?.code?:"READY_PREPARE_FAILED",
                elapsedMs=SystemClock.elapsedRealtime()-began))
        }finally{
            temporary?.close()
            readyPool.abandon(reservation,failed)
            syncReadyStates()
            update(id,rev){state->
                if(state.activeAction==null&&!state.mayBeRinging&&
                    state.phase in listOf(ConnectionPhase.CONNECTING,ConnectionPhase.AUTHENTICATING))
                    state.copy(phase=ConnectionPhase.IDLE,detail="")
                else state
            }
        }
    }

    suspend fun request(dogId:String,action:RingAction,expectedAssignmentRevision:Long,
                        previewSound:RingSound?=null,physicalReady:Boolean=false):RadioSubmission =
        withContext(Dispatchers.Main.immediate) {
            admission.withLock {
                restore()
                // Stop and existing automatic Stop recovery deliberately
                // remain available even while the installation is pending.
                if(updateHandoff.blocks(action))
                    return@withLock RadioSubmission.INSTALLER_ACTIVE
                if(!permitted()){
                    cancelWarmups()
                    setReadyForeground(false)
                    syncReadyStates()
                    return@withLock RadioSubmission.PERMISSION_REQUIRED
                }
                val profile=dogs.profiles().singleOrNull { it.id==dogId } ?: return@withLock RadioSubmission.NOT_FOUND
                if (profile.assignmentRevision!=expectedAssignmentRevision) return@withLock RadioSubmission.STALE_ASSIGNMENT
                if (mutating || dogId in stopping || (action==RingAction.RING && dogId in sounds))
                    return@withLock RadioSubmission.BUSY
                val current=mutableActive.value
                val selected=ReadyAssignment(dogId,expectedAssignmentRevision)
                // Explicit supervised preview never queues, opens a cold link,
                // overlaps a safety ring, or uses a stale foreground lease.
                if(previewSound!=null&&(!previewSound.builtInBeep||action!=RingAction.RING||
                    !physicalReady||!foregroundVisible||current!=null||sounds.isNotEmpty()||
                    stopping.isNotEmpty()||selected !in readyPool.readyKeys()))
                    return@withLock RadioSubmission.BUSY
                val checkReadyOnly=action==RingAction.CHECK&&mutableScanning.value
                if(action==RingAction.CHECK && !SoundCheckAdmission.permitted(sounds.isNotEmpty(), stopping.isNotEmpty(),
                    current!=null, checkReadyOnly, selected in readyPool.readyKeys())) return@withLock RadioSubmission.BUSY
                if(current!=null && current.dogId!=dogId && action==RingAction.STOP) {
                    val sound=sounds[dogId]
                    if(sound?.link?.connected!=true)return@withLock RadioSubmission.BUSY
                    sound.autoAttempted=true
                    val monitor=sound.job
                    monitor?.cancel()
                    stopping.add(dogId)
                    update(dogId,expectedAssignmentRevision){it.copy(activeAction=RingAction.STOP,detail="Stopping…")}
                    scope.launch {
                        val began=SystemClock.elapsedRealtime()
                        try{
                            monitor?.join()
                            // Existing independent connection only: do not wait
                            // behind another dog's scan and replay a stale tap.
                            val link=sound.link
                            if(link==null||!link.connected)throw OperationFailure("Connection lost. Tap Stop again.","STOP_LINK_LOST")
                            val outcome=link.stop()
                            sound.link=null;link.close()
                            if(outcome.acknowledged)stopped(dogId,expectedAssignmentRevision,began,automatic=false)
                            else throw outcome.issue?:OperationFailure("Stop not confirmed","STOP_UNCONFIRMED")
                        }catch(e:CancellationException){throw e}
                        catch(e:Exception){uncertain(dogId,expectedAssignmentRevision,friendly(e,"Stop not confirmed."),(e as? OperationFailure)?.code?:"UNCONFIRMED",began)}
                        finally{
                            stopping.remove(dogId);sound.link?.close();sound.link=null
                            update(dogId,expectedAssignmentRevision){it.copy(activeAction=null)}
                        }
                    }
                    return@withLock RadioSubmission.ACCEPTED
                }
                if (current!=null && !(current.dogId==dogId && action==RingAction.STOP && current.action==RingAction.RING))
                    return@withLock RadioSubmission.BUSY
                val previous=commandJob
                val presence=discoveryJob
                // Abort unfinished preparation before accepting the command;
                // already authenticated links for other items remain usable.
                cancelWarmups()
                if((action==RingAction.RING||action==RingAction.CHECK)&&selected !in readyPool.readyKeys()&&
                    !readyPool.makeRoom(soundingLinks(),extraNeeded=1)){
                    syncReadyStates()
                    return@withLock RadioSubmission.BUSY
                }
                syncReadyStates()
                val pending=ActiveRadioCommand(++serial,dogId,expectedAssignmentRevision,action,checkReadyOnly,previewSound)
                if(previewSound!=null)mutableSoundPreview.value=SoundPreview(pending.serial,selected,previewSound)
                // Manual Stop cancels a monitor before it can send another STOP.
                val previousMonitor=if(action==RingAction.STOP) sounds[dogId]?.job else null
                previousMonitor?.cancel()
                mutableActive.value=pending
                update(dogId,expectedAssignmentRevision) { it.copy(activeAction=action,detail=phaseLabel(ConnectionPhase.CONNECTING)) }
                commandJob=scope.launch { execute(pending,previous,presence,previousMonitor) }
                RadioSubmission.ACCEPTED
            }
        }

    private suspend fun execute(cmd:ActiveRadioCommand,previous:Job?,presence:Job?,monitor:Job?) {
        val began=SystemClock.elapsedRealtime()
        val id=cmd.dogId
        val rev=cmd.assignmentRevision
        val action=cmd.action
        log(action,"USER_REQUEST",began)
        try {
            previous?.cancelAndJoin()
            presence?.cancelAndJoin()
            monitor?.join()
            if(!permitted()){
                setReadyForeground(false);syncReadyStates()
                throw OperationFailure("Allow Nearby devices","PERMISSION_REQUIRED")
            }
            if(action==RingAction.STOP) {
                val sound=sounds[id]
                sound?.autoAttempted=true
                stopping.add(id)
                try { stopNow(id,rev,sound,automatic=false,began=began) }
                finally { stopping.remove(id) }
            } else radio.withLock {
                dogs.withOwnedCollars { rows ->
                    val record=rows.singleOrNull { it.dog.id==id&&it.dog.assignmentRevision==rev }
                        ?: throw OperationFailure("Tracker changed. Use its new controls.","STALE_ASSIGNMENT")
                    if(action==RingAction.CHECK) {
                        if(sounds.isNotEmpty()||stopping.isNotEmpty())throw OperationFailure("Stop the tracker first.","COMMAND_ACTIVE")
                        val prepared=claimReady(id,rev)
                        var capability=ProgrammableSoundCapability.UNKNOWN
                        val observation=if(prepared!=null){
                            try { capability=prepared.programmableSoundCapability;log(action,capability.diagnosticCode,began);prepared.observation }
                            finally { prepared.close() }
                        }else{
                            if(cmd.checkReadyOnly)throw OperationFailure("Nearby connection changed. Try again once the check finishes.","CHECK_READY_LOST")
                            transport.operate(record.grant,action,{ progress(id,rev,action,it,began) },
                                checkCapability={capability=it})
                        }
                        recordSighting(id,rev,observation)
                        update(id,rev) { it.copy(phase=ConnectionPhase.DEVICE_ACKNOWLEDGED,detail="Sound support checked") }
                        mutableMessage.value=when(capability){
                            ProgrammableSoundCapability.ADVERTISED -> "This tracker advertises programmable sound support. Custom ringtone installation is not supported. Compatible built-in sounds can be selected under Ring sound."
                            ProgrammableSoundCapability.NOT_ADVERTISED -> "This tracker didn't advertise programmable sound support."
                            ProgrammableSoundCapability.UNKNOWN -> "The tracker didn't provide enough information to check sound support."
                        }
                    } else {
                        val config=settings().copy(sound=cmd.previewSound?:record.dog.ringSound)
                        if(cmd.previewSound==null&&!selectableRingSound(config.sound,record.dog.verifiedRingSounds))
                            throw OperationFailure("Test the selected sound first.","SOUND_TEST_REQUIRED")
                        var sound:Sound?=null
                        var returned:ActiveRingSession?=null
                        try {
                            val beforePlay:suspend ()->Unit={
                                if(cmd.previewSound!=null&&!foregroundVisible)
                                    throw OperationFailure("Keep the app open for the sound test.","SOUND_TEST_NOT_FOREGROUND")
                                val pending=PendingRingSafety.create(id,rev,System.currentTimeMillis(),RingSoundPolicy.recoverySeconds(config))
                                // Non-cancellable commit + state handoff: crash/cancel after any
                                // possible write always leaves a durable Stop-only record.
                                withContext(NonCancellable){
                                    withContext(Dispatchers.IO){journal.mark(pending)}
                                    Sound(pending,previewSerial=cmd.serial.takeIf{cmd.previewSound!=null}).also{sound=it;sounds[id]=it}
                                    update(id,rev){it.copy(mayBeRinging=true,recoveryUntil=pending.recoveryUntil)}
                                }
                                if(cmd.previewSound!=null&&!foregroundVisible)
                                    throw OperationFailure("Keep the app open for the sound test.","SOUND_TEST_NOT_FOREGROUND")
                            }
                            val prepared=claimReady(id,rev)
                            val warmResult=try{
                                prepared?.ring(config,beforePlay){phase->progress(id,rev,action,phase,began)}
                            }finally{prepared?.close()}
                            val result=if(warmResult!=null){
                                log(action,"READY_LINK_USED",began)
                                warmResult
                            }else{
                                if(cmd.previewSound!=null)
                                    throw OperationFailure("Ready connection changed. Wait for Connected · ready, then test again.","SOUND_TEST_READY_LOST")
                                // Null from a ready handle is guaranteed to
                                // precede the journal and every possible write.
                                log(action,if(prepared==null)"COLD_LINK" else "READY_STALE_COLD_FALLBACK",began)
                                transport.retainRing(record.grant,config,
                                    progress={progress(id,rev,action,it,began)},
                                    retry={code,attempt->retry(action,code,attempt,began)},
                                    beforePlay=beforePlay)
                            }
                            returned=result.session
                            val activeSound=requireNotNull(sound)
                            // If PLAY ACK is missing, peer receive nonce may have advanced.
                            // Discard that channel; use a fresh owner-authenticated STOP only.
                            if(!result.acknowledged) { returned?.close();returned=null }
                            activeSound.link=returned
                            returned=null
                            activeSound.hardwareSeconds=result.requestedHardwareSeconds
                            val acknowledgedAt = if(result.acknowledged) System.currentTimeMillis() else null
                            if(cmd.previewSound!=null){
                                mutableSoundPreview.value=mutableSoundPreview.value?.let{
                                    if(result.acknowledged)it.ringAcknowledged(cmd.serial) else it.failed(cmd.serial)
                                }
                            }
                            if(result.acknowledged) log(action,"ACK_VERIFIED",began,ConnectionPhase.DEVICE_ACKNOWLEDGED)
                            else log(action,result.issue?.code?:"UNCONFIRMED",began)
                            update(id,rev){it.copy(
                                phase=if(result.acknowledged)ConnectionPhase.DEVICE_ACKNOWLEDGED else ConnectionPhase.FAILED,
                                mayBeRinging=true,
                                detail=if(result.acknowledged) {
                                    result.requestedHardwareSeconds?.let{"Ring acknowledged · ${it}s requested"} ?: "Ring acknowledged · auto-stop attempt"
                                } else "Ring not confirmed; trying to stop")}
                            val wait=RingSoundPolicy.stopDelay(config,result.playStartedElapsed,SystemClock.elapsedRealtime())
                            schedule(activeSound,if(activeSound.link==null)0L else wait)
                            // Activity persistence is after the verified reply and
                            // safety monitor; storage failure cannot delay or
                            // suppress the original STOP recovery.
                            acknowledgedAt?.let { recordAck(id, rev, TrackerAck(TrackerAckKind.RING, it)) }
                            recordSighting(id,rev,result.observation)
                        } finally {
                            returned?.close()
                            // If cancelled after the journal write, Stop receives the
                            // pending safety state. Otherwise recover within this window.
                            sound?.let { s ->
                                if(s.job==null && sounds[id]===s &&
                                    !(mutableActive.value?.dogId==id && mutableActive.value?.action==RingAction.STOP)) {
                                    schedule(s,0L)
                                }
                            }
                        }
                    }
                }
            }
        } catch(e:CancellationException) {
            if(cmd.previewSound!=null)mutableSoundPreview.value=mutableSoundPreview.value?.failed(cmd.serial)
            log(action,"CANCELLED",began);throw e
        }
        catch(e:Exception) {
            if(cmd.previewSound!=null)mutableSoundPreview.value=mutableSoundPreview.value?.failed(cmd.serial)
            val phase=if(action==RingAction.STOP)ConnectionPhase.STOP_UNCONFIRMED else ConnectionPhase.FAILED
            log(action,(e as? OperationFailure)?.code?:"UNCONFIRMED",began,phase)
            update(id,rev){it.copy(phase=phase,detail=friendly(e,"Command not confirmed. Move closer."),
                mayBeRinging=it.mayBeRinging||action==RingAction.STOP||id in sounds)}
        } finally {
            if(mutableActive.value?.serial==cmd.serial){
                mutableActive.value=null
                update(id,rev){it.copy(activeAction=null)}
            }
        }
    }

    /** Retained link is not a global busy lock. Stop this dog immediately on
     * its own authenticated connection; a fresh reconnect uses the one scan/
     * connect arbiter, with a deadline. Other dogs may Ring/Stop independently. */
    private fun schedule(sound:Sound,delayMs:Long) {
        val id=sound.pending.dogId;val rev=sound.pending.assignmentRevision
        sound.job=scope.launch {
            try {
                val loss=if(sound.link!=null && delayMs>0L)
                    withTimeoutOrNull(delayMs){sound.link?.awaitUnexpectedLoss()}
                else { if(delayMs>0)delay(delayMs);null }
                if(sounds[id]!==sound || sound.autoAttempted || id in stopping ||
                    (mutableActive.value?.dogId==id && mutableActive.value?.action==RingAction.STOP))return@launch
                sound.autoAttempted=true
                stopping.add(id)
                val began=SystemClock.elapsedRealtime()
                log(RingAction.STOP,if(loss!=null)"RING_LINK_LOST" else "AUTO_STOP",began)
                try {
                    if(!permitted())throw OperationFailure("Allow Nearby devices to stop","PERMISSION_REQUIRED")
                    val remaining=sound.pending.remainingRecovery(System.currentTimeMillis())
                    if(remaining<=0)throw OperationFailure("Stop not confirmed. Move closer and tap Stop.","RECOVERY_EXPIRED")
                    update(id,rev){it.copy(activeAction=RingAction.STOP,detail="Stopping…")}
                    withTimeout(remaining){stopNow(id,rev,sound,automatic=true,began=began)}
                } catch(e:CancellationException) {
                    if(e !is TimeoutCancellationException)throw e
                    uncertain(id,rev,"Stop not confirmed. Move closer and tap Stop.","RECOVERY_TIMEOUT",began)
                } catch(e:Exception) {
                    uncertain(id,rev,"Stop not confirmed. Move closer and tap Stop.",(e as? OperationFailure)?.code?:"UNCONFIRMED",began)
                } finally {
                    stopping.remove(id)
                    if(sounds[id]===sound) { sound.link?.close();sound.link=null }
                    if(mutableActive.value?.dogId!=id)update(id,rev){it.copy(activeAction=null)}
                }
            } finally {
                if(sounds[id]===sound) sound.job=null
            }
        }
    }

    private suspend fun stopNow(id:String,rev:Long,sound:Sound?,automatic:Boolean,began:Long) {
        try {
            val link=sound?.link
            if(link!=null) {
                val outcome=link.stop()
                sound.link=null;link.close()
                if(outcome.acknowledged) { stopped(id,rev,began,automatic);return }
                if(outcome.possiblySent)throw outcome.issue?:OperationFailure("Stop not confirmed","STOP_UNCONFIRMED")
                // No STOP write occurred, safe to attempt one fresh STOP.
            }
            if(automatic && sound?.pending?.remainingRecovery(System.currentTimeMillis())==0L)
                throw OperationFailure("Stop attempt expired","RECOVERY_EXPIRED")
            // A safety Stop always takes precedence over prospective
            // handshakes; do not wait for their preparation timeout.
            cancelWarmups()
            discoveryJob?.join()
            if(!automatic&&sound==null){
                val prepared=claimReady(id,rev)
                if(prepared!=null){
                    val measured=prepared.observation.signal
                    val outcome=try{prepared.stop()}finally{prepared.close()}
                    if(outcome.acknowledged){
                        val at=System.currentTimeMillis()
                        stopped(id,rev,began,automatic,AuthenticatedObservation(at,measured?.takeIf{it.observedAt<=at}))
                        return
                    }
                    if(outcome.possiblySent)throw outcome.issue?:OperationFailure("Stop not confirmed","STOP_UNCONFIRMED")
                }
            }
            readyPool.makeRoom(soundingLinks(),extraNeeded=1)
            syncReadyStates()
            radio.withLock {
                if(automatic && sound?.pending?.remainingRecovery(System.currentTimeMillis())==0L)
                    throw OperationFailure("Stop attempt expired","RECOVERY_EXPIRED")
                dogs.withOwnedCollars { rows ->
                    val record=rows.singleOrNull{it.dog.id==id&&it.dog.assignmentRevision==rev}
                        ?:throw OperationFailure("Tracker assignment changed","STALE_ASSIGNMENT")
                    val observation=transport.operate(record.grant,RingAction.STOP,
                        progress={progress(id,rev,RingAction.STOP,it,began)},
                        retry={code,attempt->retry(RingAction.STOP,code,attempt,began)})
                    stopped(id,rev,began,automatic,observation)
                }
            }
        } finally {
            sound?.link?.close()
            if(sound!=null)sound.link=null
        }
    }

    private suspend fun stopped(id:String,rev:Long,began:Long,automatic:Boolean,observation:AuthenticatedObservation?=null) {
        val acknowledgedAt = System.currentTimeMillis()
        withContext(NonCancellable) {
            try {
                withContext(Dispatchers.IO){journal.clear(id,rev)}
                val cleared=sounds.remove(id)
                cleared?.link?.close()
                cleared?.previewSerial?.let{serial->
                    mutableSoundPreview.value=mutableSoundPreview.value?.stopAcknowledged(serial)
                }
                log(RingAction.STOP,"ACK_VERIFIED",began,ConnectionPhase.DEVICE_ACKNOWLEDGED)
                update(id,rev){it.copy(mayBeRinging=false,phase=ConnectionPhase.DEVICE_ACKNOWLEDGED,detail="Stop acknowledged",recoveryUntil=null)}
            } catch(_:Exception) {
                uncertain(id,rev,"Stop acknowledged; safety record could not save.","SAFETY_RECORD_UNCLEARED",began)
            }
            // The authenticated STOP reply is a fact even if the separate
            // safety journal could not commit. Don't claim audible silence.
            recordAck(id, rev, TrackerAck(TrackerAckKind.STOP, acknowledgedAt, automatic))
            recordSighting(id,rev,observation?:AuthenticatedObservation(acknowledgedAt,null))
        }
    }
    private suspend fun recordAck(id: String, rev: Long, event: TrackerAck) {
        withContext(NonCancellable) {
            try {
                if (dogs.recordAcknowledgement(id, rev, event)) mutableActivityChanged.value += 1L
            } catch (_: Exception) {
                diagnostics.record(DiagnosticEvent(DiagnosticKind.COMMAND, code = "ACTIVITY_SAVE_FAILED"))
            }
        }
    }
    private fun uncertain(id:String,rev:Long,detail:String,code:String,began:Long){
        sounds[id]?.previewSerial?.let{serial->mutableSoundPreview.value=mutableSoundPreview.value?.failed(serial)}
        log(RingAction.STOP,code,began,ConnectionPhase.STOP_UNCONFIRMED)
        update(id,rev){it.copy(mayBeRinging=true,phase=ConnectionPhase.STOP_UNCONFIRMED,detail=detail)}
    }
    private suspend fun recordSighting(id:String,rev:Long,observation:AuthenticatedObservation){
        try {
            if(dogs.recordAuthenticatedSighting(id,rev,observation))update(id,rev){old->
                val measured=observation.signal
                val newer=measured!=null&&(old.signalAt==null||measured.observedAt>=old.signalAt)
                old.copy(seenAt=maxOf(old.seenAt?:0L,observation.seenAt),
                    rssi=if(newer)measured?.rssi else old.rssi,
                    signalAt=if(newer)measured?.observedAt else old.signalAt,
                    signalEvaluated=old.signalEvaluated||newer)
            }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){log(RingAction.CHECK,"SIGHTING_SAVE_FAILED",SystemClock.elapsedRealtime())}
    }
    private fun progress(id:String,rev:Long,action:RingAction,phase:ConnectionPhase,began:Long){
        log(action,null,began,phase)
        update(id,rev){it.copy(phase=phase,detail=phaseLabel(phase),
            mayBeRinging=it.mayBeRinging||(action==RingAction.RING&&phase==ConnectionPhase.SENDING))}
    }
    private fun retry(action:RingAction,code:String,attempt:Int,began:Long){
        diagnostics.record(DiagnosticEvent(DiagnosticKind.RETRY,action=action,code=code+"_"+attempt,
            elapsedMs=SystemClock.elapsedRealtime()-began))
    }
    private fun log(action:RingAction,code:String?,began:Long,phase:ConnectionPhase?=null){
        diagnostics.record(DiagnosticEvent(DiagnosticKind.COMMAND,action,phase,code,
            elapsedMs=SystemClock.elapsedRealtime()-began))
    }
    private fun update(id:String,rev:Long,change:(RadioDogState)->RadioDogState){
        val old=mutableStates.value[id]?.takeIf{it.assignmentRevision==rev}?:RadioDogState(rev)
        mutableStates.value=mutableStates.value+(id to change(old))
        onStateChanged()
    }
    private fun friendly(e:Exception,fallback:String)=(e as? OperationFailure)?.reason?:fallback
}
internal fun phaseLabel(phase:ConnectionPhase)=when(phase){
    ConnectionPhase.SCANNING->"Finding tracker…"
    ConnectionPhase.RETRYING->"Trying again…"
    ConnectionPhase.CONNECTING->"Connecting…"
    ConnectionPhase.AUTHENTICATING->"Checking tracker…"
    ConnectionPhase.SENDING->"Sending command…"
    ConnectionPhase.DEVICE_ACKNOWLEDGED->"Response received"
    ConnectionPhase.OUT_OF_RANGE->"Not nearby"
    ConnectionPhase.STOP_UNCONFIRMED->"Stop not confirmed"
    ConnectionPhase.FAILED->"Unconfirmed"
    else->"Ready"
}
