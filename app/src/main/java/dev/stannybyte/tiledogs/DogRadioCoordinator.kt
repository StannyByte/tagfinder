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
    private val onAssignmentsChanged: () -> Unit = {},
    private val warmEnabled:()->Boolean={true},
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
    private val mutableNearby=MutableStateFlow<NearbyView?>(null)
    val nearby:StateFlow<NearbyView?> = mutableNearby.asStateFlow()
    private var nearbyJob:Job?=null
    private var nearbyMeter:NearbyMeter?=null
    private val mutableCapabilities=MutableStateFlow<Map<ReadyAssignment,ProgrammableSoundCapability>>(emptyMap())
    val capabilities:StateFlow<Map<ReadyAssignment,ProgrammableSoundCapability>> = mutableCapabilities.asStateFlow()
    private val mutableScanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = mutableScanning.asStateFlow()
    private val mutableRefreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = mutableRefreshing.asStateFlow()
    private val mutableMessage = MutableStateFlow("")
    val message: StateFlow<String> = mutableMessage.asStateFlow()
    private data class Sound(
        val pending: PendingRingSafety,
        var link: ActiveRingSession? = null,
        var job: Job? = null,
        var autoAttempted: Boolean = false,
        var hardwareSeconds: Int? = null,
    )
    private val sounds = mutableMapOf<String, Sound>()
    private val readyPool=ForegroundReadyPool<PreparedTrackerLink>(SystemClock::elapsedRealtime)
    private val readyMonitors=mutableMapOf<ReadyAssignment,Job>()
    private var foregroundVisible=false
    private var firstForegroundScan=true
    private val presencePolicy = ForegroundPresencePolicy(SystemClock::elapsedRealtime)
    private val refreshRequest = ForegroundRefreshRequest(SystemClock::elapsedRealtime)
    private val stopping = mutableSetOf<String>()
    private var restored = false
    private var mutating = false
    private var programming:ReadyAssignment?=null
    private var commandJob: Job? = null
    private var discoveryJob: Job? = null
    private var alertScanJob:Deferred<AlertScanBatch?>?=null
    private var reverseArm:ReversePressTestArm?=null
    private var reverseTarget:ReadyAssignment?=null
    private var reverseGeneration=0L
    private var phoneFindArm:ReversePressTestArm?=null
    private var phoneFindTarget:ReadyAssignment?=null
    private var phoneFindGeneration=0L
    private var phoneFindActive=false
    private var phoneFindOnEnded:((String)->Unit)?=null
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
                if (mutableActive.value!=null || stopping.isNotEmpty() || mutating || programming!=null ||
                    sounds.isNotEmpty() || mutableStates.value.values.any{it.mayBeRinging})
                    return@withLock null
                val lease=updateHandoff.reserve(versionCode) ?: return@withLock null
                // Existing warmups never write PLAY; cancel before handing
                // over to the system and never queue a new user command.
                revokeReverse()
                revokePhoneFindLocked("UPDATE_HANDOFF")
                cancelWarmups()
                setReadyForeground(false)
                syncReadyStates()
                lease
            }
        }

    /** Explicit owner-only install of one official signed Tile ringtone.
     * Serialized with admission and the one radio arbiter. It always uses a
     * fresh owner-matched connectable advert and a temporary authenticated link
     * (never Ring/Stop, never the safety journal, never an automatic retry).
     * Ring/Stop/other commands fail honestly as busy while this runs. */
    suspend fun programRingtone(
        target:ReadyAssignment,
        asset:ByteArray,
        onPhase:(RingtonePhase)->Unit,
    ):TpsSongAction = withContext(Dispatchers.Main.immediate) {
        admission.withLock {
            restore()
            val live=dogs.profiles().singleOrNull {
                it.id==target.dogId&&it.assignmentRevision==target.assignmentRevision
            }
            val failure=RingtoneRequestGate.evaluate(RingtoneRequestGateInput(
                foreground=foregroundVisible,
                permitted=permitted(),
                updateHandoff=updateHandoff.blocksNewSound(),
                activeAction=mutableActive.value?.action,
                stopping=stopping.isNotEmpty(),
                pendingSound=sounds.isNotEmpty()||mutableStates.value.values.any{it.mayBeRinging},
                phoneFindActive=phoneFindActive,
                nearbyActive=nearbyMeter!=null,
                reverseActive=reverseTarget!=null||reverseArm!=null,
                mutating=mutating,
                programming=programming!=null,
                role=live?.accountRole,
                requestedAssignment=target,
                currentAssignment=live?.let{ReadyAssignment(it.id,it.assignmentRevision)},
            ))
            if(failure!=null)throw OperationFailure(failure.message,failure.code)
            if(asset.isEmpty()||asset.size>TpsSongChunker.MAX_ASSET_BYTES)
                throw OperationFailure("This ringtone file can't be used by the tracker.","TPS_GATE_ASSET")
            programming=target
            stopNearby()
            cancelWarmups()
            // Free the tracker's existing idle link; the install always opens
            // a fresh temporary owner-authenticated link from a fresh advert.
            claimReady(target.dogId,target.assignmentRevision)?.close()
        }
        try {
            radio.withLock {
                dogs.withOwnedCollars { rows ->
                    val record=rows.singleOrNull {
                        it.dog.id==target.dogId&&it.dog.assignmentRevision==target.assignmentRevision
                    }?:throw OperationFailure(
                        "This tracker changed. Open its current details and try again.","TPS_GATE_STALE_ASSIGNMENT")
                    if(!record.grant.accountRole.canUseOwnerTools)
                        throw OperationFailure("Only an owned tracker can install a ringtone.","TPS_GATE_NOT_OWNER")
                    if(!foregroundVisible||!permitted()||updateHandoff.blocksNewSound())
                        throw OperationFailure("Keep the app open and finish any app update before installing a ringtone.","RINGTONE_INTERRUPTED")
                    onPhase(RingtonePhase.SCANNING)
                    val hits=transport.scanOwned(listOf(record),6_000L,true)
                    if(hits.none{it.ownId==record.dog.id&&it.connectable})
                        throw OperationFailure("Tracker not nearby or not advertising. Keep it close and try again.","TPS_NO_FRESH_ADVERT")
                    if(!foregroundVisible||!permitted()||updateHandoff.blocksNewSound())
                        throw OperationFailure("Keep the app open and finish any app update before installing a ringtone.","RINGTONE_INTERRUPTED")
                    onPhase(RingtonePhase.CONNECTING)
                    val temporary=transport.prepareOwned(record.grant,readyAssignment=target){phase->
                        when(phase){
                            ConnectionPhase.CONNECTING->onPhase(RingtonePhase.CONNECTING)
                            ConnectionPhase.AUTHENTICATING->onPhase(RingtonePhase.AUTHENTICATING)
                            else->Unit
                        }
                    }?:throw OperationFailure(
                        "Tracker not nearby or not ready. Keep it close with Bluetooth on and try again.","TPS_READY_FAILED")
                    try {
                        recordCapability(target,temporary.programmableSoundCapability)
                        val programmable=temporary as? TpsSongProgrammableLink
                            ?:throw OperationFailure("Ringtone installation is unavailable.","TPS_UNAVAILABLE")
                        val stillCurrent=dogs.profiles().any {
                            it.id==target.dogId&&it.assignmentRevision==target.assignmentRevision&&
                                it.accountRole.canUseOwnerTools&&!it.hiddenLocally
                        }
                        if(!stillCurrent)throw OperationFailure(
                            "This tracker changed. Open its current details and try again.","TPS_GATE_STALE_ASSIGNMENT")
                        val input=TpsSongGateInput(
                            role=record.grant.accountRole,
                            requestedAssignment=target,
                            currentAssignment=target,
                            linkAssignment=target,
                            ready=TpsSongReadyEvidence(false,ProgrammableSoundCapability.UNKNOWN,0),
                            ringActive=false,
                            stopActive=false,
                            phoneFindActive=false,
                            updateHandoffActive=updateHandoff.blocksNewSound(),
                            explicitUserAction=true,
                        )
                        onPhase(RingtonePhase.SENDING)
                        val action=programmable.programTpsSong(input,asset){SystemClock.elapsedRealtime()}
                        when(action){
                            is TpsSongAction.Complete->onPhase(RingtonePhase.COMPLETE)
                            is TpsSongAction.Failed->onPhase(RingtonePhase.FAILED)
                            else->Unit
                        }
                        action
                    }finally{
                        temporary.close()
                    }
                }
            }
        }finally{
            withContext(NonCancellable){
                admission.withLock{
                    if(programming==target)programming=null
                    syncReadyStates()
                    onStateChanged()
                }
            }
        }
    }

    private fun recordCapability(assignment:ReadyAssignment,capability:ProgrammableSoundCapability){
        if(capability==ProgrammableSoundCapability.UNKNOWN)return
        if(mutableCapabilities.value[assignment]==capability)return
        mutableCapabilities.value=mutableCapabilities.value+(assignment to capability)
    }

    /** Authorisation-changing mutations are excluded until sound uncertainty is
     * resolved. No stale timer/queued widget may address a replacement collar. */
    suspend fun mutateAssignments(dogId:String? = null, change:suspend () -> Unit) =
        withContext(Dispatchers.Main.immediate) {
            admission.withLock {
                restore()
                if(updateHandoff.blocksNewSound())throw OperationFailure("Finish or cancel the app update first.","INSTALLER_ACTIVE")
                if (mutableActive.value != null || stopping.isNotEmpty() || mutating ||
                    programming!=null || (dogId != null && sounds.containsKey(dogId)))
                    throw OperationFailure("Stop the tracker first, then try again.","COMMAND_ACTIVE")
                mutating=true
                try {
                    revokeReverse()
                    revokePhoneFindLocked("ASSIGNMENT_CHANGED")
                    cancelWarmups()
                    discoveryJob?.cancelAndJoin()
                    readyPool.clearAssignments()
                    syncReadyStates()
                    change()
                    transport.invalidateGrants()
                    val assignments=dogs.profiles().associate { it.id to it.assignmentRevision }
                    mutableStates.value=mutableStates.value.filter { (id,state) -> assignments[id]==state.assignmentRevision }
                    mutableCapabilities.value=mutableCapabilities.value.filterKeys {
                        assignments[it.dogId]==it.assignmentRevision
                    }
                    withContext(Dispatchers.IO) { journal.prune(assignments) }
                    onStateChanged()
                    onAssignmentsChanged()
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
    fun startPresence(boostOnEntry:Boolean=true){
        if(!foregroundVisible&&boostOnEntry)firstForegroundScan=true
        foregroundVisible=true
        setReadyForeground(permitted()&&!updateHandoff.blocksNewSound())
        syncReadyStates()
    }
    fun cancelPresence(){
        foregroundVisible=false
        clearRefreshRequest()
        revokeReverse()
        if(phoneFindActive){
            // The explicit visible foreground service owns this bounded session.
            // Keep only its already-scoped ready link; never keep other warmups.
            alertScanJob?.cancel();alertScanJob=null
        }else cancelWarmups()
        setReadyForeground(presenceVisible()&&permitted()&&!updateHandoff.blocksNewSound())
        syncReadyStates()
    }
    private fun presenceVisible()=foregroundVisible||phoneFindActive
    private fun setReadyForeground(active:Boolean){
        transport.setForegroundPresence(active)
        readyPool.setForeground(active)
    }
    private fun cancelWarmups(){
        stopNearby()
        readyPool.cancelPreparations()
        discoveryJob?.cancel()
        alertScanJob?.cancel()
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
                // A normal 20s lease expiry can be re-prepared by the explicit
                // session. An authenticated protocol/GATT loss fails closed.
                if(invalidated!=null&&phoneFindActive&&phoneFindTarget==assignment)
                    revokePhoneFindLocked("AUTH_LOST")
            }
        }
        readyMonitors[assignment]=monitor
        monitor.start()
    }

    /** User opt-in demand-only mode releases idle links, never an active sound. */
    suspend fun connectionModeChanged()=withContext(Dispatchers.Main.immediate){
        admission.withLock{
            if(!warmEnabled()){
                cancelWarmups()
                if(!phoneFindActive)readyPool.clearAssignments()
                syncReadyStates()
            }
        }
    }

    fun revokeReverse(){
        reverseGeneration++
        reverseArm=null;reverseTarget=null
    }

    suspend fun armReverse(target:ReadyAssignment,legacyConfirmed:Boolean,actionConfirmed:Boolean,
                           onDoublePress:(ReadyAssignment)->Unit):Boolean=withContext(Dispatchers.Main.immediate){
        admission.withLock{
            restore()
            if(!foregroundVisible||!permitted()||mutating||mutableActive.value!=null||phoneFindActive||
                sounds.isNotEmpty()||stopping.isNotEmpty()||programming!=null||updateHandoff.blocksNewSound())return@withLock false
            val profile=dogs.profiles().singleOrNull{it.id==target.dogId&&it.assignmentRevision==target.assignmentRevision}
                ?:return@withLock false
            if(profile.accountRole !in setOf(AccountTrackerRole.OWNER,AccountTrackerRole.LEGACY))return@withLock false
            revokeReverse()
            val generation=reverseGeneration
            reverseTarget=target
            reverseArm=ReversePressTestArm.create(target,legacyConfirmed,actionConfirmed,true,
                isCurrent={foregroundVisible&&reverseGeneration==generation&&reverseTarget==target&&
                    mutableActive.value==null&&stopping.isEmpty()&&sounds.isEmpty()&&!mutating&&!updateHandoff.blocksNewSound()},
                onVerifiedDoublePress={assignment->
                    scope.launch{
                        if(foregroundVisible&&reverseGeneration==generation&&reverseTarget==assignment){
                            revokeReverse()
                            onDoublePress(assignment)
                        }
                    }
                })
            if(reverseArm==null){revokeReverse();return@withLock false}
            cancelWarmups()
            readyPool.clearAssignments()
            syncReadyStates()
            firstForegroundScan=true
            true
        }.also{if(it)discover()}
    }

    /** Explicit one-tracker screen-off session. Starts only while the activity
     * is visible, keeps the existing owner-authenticated ready-link machinery
     * and exact double-press verification, and never sends configuration or
     * command traffic. Every Ring/Stop/mutation/installer handoff ends it. */
    suspend fun beginPhoneFindSession(target:ReadyAssignment,legacyConfirmed:Boolean,actionConfirmed:Boolean,
        onVerifiedDoublePress:(ReadyAssignment)->Unit,onEnded:(String)->Unit):Boolean=withContext(Dispatchers.Main.immediate){
        admission.withLock{
            restore()
            if(phoneFindActive||!foregroundVisible||!permitted()||mutating||mutableActive.value!=null||
                sounds.isNotEmpty()||stopping.isNotEmpty()||programming!=null||updateHandoff.blocksNewSound())return@withLock false
            val profile=dogs.profiles().singleOrNull{it.id==target.dogId&&it.assignmentRevision==target.assignmentRevision}
                ?:return@withLock false
            if(profile.accountRole !in setOf(AccountTrackerRole.OWNER,AccountTrackerRole.LEGACY))return@withLock false
            revokeReverse()
            val generation=++phoneFindGeneration
            phoneFindActive=true;phoneFindTarget=target
            val arm=ReversePressTestArm.create(target,legacyConfirmed,actionConfirmed,true,
                isCurrent={phoneFindActive&&phoneFindGeneration==generation&&phoneFindTarget==target&&
                    permitted()&&!updateHandoff.blocksNewSound()&&mutableActive.value==null&&stopping.isEmpty()&&
                    sounds.isEmpty()&&!mutating},
                onVerifiedDoublePress={assignment->
                    scope.launch{
                        if(phoneFindActive&&phoneFindGeneration==generation&&phoneFindTarget==assignment)
                            onVerifiedDoublePress(assignment)
                    }
                },
                maxDeliveries=ReversePressTestArm.SESSION_MAX_DELIVERIES)
            if(arm==null){revokePhoneFindLocked("ARM_FAILED",notify=false);return@withLock false}
            phoneFindArm=arm;phoneFindOnEnded=onEnded
            cancelWarmups()
            readyPool.clearAssignments()
            syncReadyStates()
            firstForegroundScan=true
            true
        }.also{if(it)discover()}
    }
    suspend fun endPhoneFindSession(reason:String,notify:Boolean=false)=withContext(Dispatchers.Main.immediate){
        admission.withLock{revokePhoneFindLocked(reason,notify)}
    }
    fun isPhoneFindActive():Boolean=phoneFindActive
    fun isPhoneFindReady():Boolean=phoneFindActive&&phoneFindTarget?.let{it in readyPool.readyKeys()}==true
    private fun revokePhoneFindLocked(reason:String,notify:Boolean=true){
        val existed=phoneFindActive||phoneFindArm!=null||phoneFindTarget!=null
        phoneFindGeneration++
        phoneFindActive=false;phoneFindTarget=null;phoneFindArm=null
        val ended=phoneFindOnEnded
        phoneFindOnEnded=null
        if(existed){
            readyPool.clearAssignments()
            syncReadyStates()
            setReadyForeground(presenceVisible()&&permitted()&&!updateHandoff.blocksNewSound())
            if(notify&&ended!=null)runCatching{ended(reason)}
        }
    }

    /** A separation confirmation is a bounded scan only: no warmup or
     * commands. Ring/Stop/permission change cancels it through cancelWarmups.
     * Null means unavailable/unknown, never absence. */
    suspend fun scanAlerts(targets:Set<ReadyAssignment>):AlertScanBatch?=withContext(Dispatchers.Main.immediate){
        if(targets.isEmpty()||nearbyMeter!=null)return@withContext null
        val task=admission.withLock{
            restore()
            if(!permitted()||updateHandoff.blocksNewSound()||mutating||mutableScanning.value||nearbyMeter!=null||
                programming!=null||mutableActive.value!=null||stopping.isNotEmpty()||alertScanJob?.isActive==true)return@withLock null
            val held=readyPool.readyKeys()
            val allowed=targets.filter{it !in held&&it.dogId !in sounds}.toSet()
            if(allowed.isEmpty())return@withLock null
            scope.async(start=CoroutineStart.LAZY){
                try{
                    radio.withLock{
                        dogs.withOwnedCollars{rows->
                            val matching=rows.filter{row->
                                val a=ReadyAssignment(row.dog.id,row.dog.assignmentRevision)
                                a in allowed&&row.grant.accountRole in setOf(AccountTrackerRole.OWNER,AccountTrackerRole.LEGACY)
                            }
                            if(matching.isEmpty())return@withOwnedCollars null
                            val attempted=matching.map{ReadyAssignment(it.dog.id,it.dog.assignmentRevision)}.toSet()
                            val hits=transport.scanOwned(matching,8_000L,false)
                            if(!permitted())return@withOwnedCollars null
                            AlertScanBatch(attempted,attempted.filter{a->hits.any{it.ownId==a.dogId}}.toSet())
                        }
                    }
                }catch(e:CancellationException){throw e}
                catch(_:Exception){null}
            }.also{alertScanJob=it;it.start()}
        }?:return@withContext null
        try{task.await()}
        catch(e:CancellationException){if(!currentCoroutineContext().isActive)throw e else null}
        finally{if(!currentCoroutineContext().isActive)task.cancel();if(alertScanJob===task)alertScanJob=null}
    }

    /** Start only from the visible detail sheet. Do not connect to an idle
     * tracker or take a lease from another phone, even in Shared-friendly mode. */
    private fun nearbyBlock():String?=when{
        !foregroundVisible -> "Search stopped."
        !permitted() -> "Allow Nearby devices to find this tracker."
        !transport.nearbyRadioEnabled() -> "Turn on Bluetooth, then try again."
        updateHandoff.blocksNewSound() -> "Finish the app update first."
        reverseTarget!=null -> "Finish finding your phone first."
        programming!=null -> "Finish the ringtone update first."
        mutating||mutableActive.value!=null||sounds.isNotEmpty()||stopping.isNotEmpty() -> "Stop ringing before you start a search."
        else -> null
    }

    fun startNearby(target:ReadyAssignment){
        if(nearbyMeter?.target==target)return
        stopNearby()
        val blocked=nearbyBlock()
        if(blocked!=null){mutableNearby.value=NearbyView(target,false,message=blocked);return}
        val meter=NearbyMeter(target,SystemClock.elapsedRealtime())
        nearbyMeter=meter;mutableNearby.value=meter.describe(meter.started)
        val job=scope.launch(start=CoroutineStart.LAZY){
            var ended="Search ended."
            val worker=launch{
                try{
                    admission.withLock{restore()}
                    nearbyBlock()?.let{ended=it;return@launch}
                    dogs.withOwnedCollars{rows->
                        val row=rows.singleOrNull{it.dog.id==target.dogId &&
                            it.dog.assignmentRevision==target.assignmentRevision && it.grant.accountRole.canPersistOfflineGrant}
                        if(row==null){ended="Tracker changed. Open its current details.";return@withOwnedCollars}
                        while(nearbyMeter===meter && meter.active(SystemClock.elapsedRealtime())){
                            val link=readyPool.peek(target)
                            if(link!=null){
                                // Never steal the lease or extend its lifetime. No scan
                                // is required on a connected tracker that stopped advertising.
                                // Serialize the controller RSSI read with commands/hand-off.
                                val sample=radio.withLock{
                                    if(nearbyMeter!==meter)null else link.nearbySignal()
                                }
                                sample?.let{meter.accept(target,it,SystemClock.elapsedRealtime())}
                                delay(850L)
                            }else if(mutableScanning.value||alertScanJob?.isActive==true||!presencePolicy.eligible(true)){
                                // Existing discovery may be preparing a healthy link. Let
                                // it finish; respect the same Android scan-start budget.
                                delay(400L)
                            }else{
                                // One policy-bounded pass at a time. The 45 s search never
                                // turns into one continuous low-latency scan.
                                var passMatched:Boolean?=null
                                radio.withLock{
                                    if(nearbyMeter!==meter||readyPool.peek(target)!=null)return@withLock
                                    val left=NearbyMeter.DURATION_MS-(SystemClock.elapsedRealtime()-meter.started)
                                    if(left<=0)return@withLock
                                    val plan=presencePolicy.begin(true,false) ?: return@withLock
                                    passMatched=transport.observeNearby(rows,row,minOf(plan.timeoutMs,left),
                                        plan.lowLatency){sample->
                                        if(nearbyMeter===meter)meter.accept(target,sample,SystemClock.elapsedRealtime())
                                    }
                                }
                                passMatched?.let{presencePolicy.completed(1,if(it)1 else 0)}
                            }
                        }
                    }
                }catch(e:CancellationException){throw e}
                catch(e:Exception){ended=friendly(e,"Couldn't search. Check Bluetooth and try again.")}
            }
            try{
                while(worker.isActive&&nearbyMeter===meter&&meter.active(SystemClock.elapsedRealtime())){
                    val reason=nearbyBlock()
                    if(reason!=null){ended=reason;break}
                    mutableNearby.value=meter.describe(SystemClock.elapsedRealtime())
                    delay(500L)
                }
            }finally{
                worker.cancel()
                if(nearbyMeter===meter){
                    nearbyMeter=null;nearbyJob=null
                    mutableNearby.value=NearbyView(target,false,message=ended)
                }
            }
        }
        nearbyJob=job;job.start()
    }

    /** Synchronous revocation prevents late callbacks for an old search reaching
     * a different detail sheet, even before Android has delivered cancellation. */
    fun stopNearby(only:ReadyAssignment?=null){
        if(only!=null && only!=mutableNearby.value?.target)return
        nearbyMeter=null
        nearbyJob?.cancel();nearbyJob=null
        mutableNearby.value=null
    }

    /** Pull-to-refresh and screen entry use the resume-priority spacing, not
     * an unbounded immediate scan. A running scan also satisfies a refresh;
     * otherwise the existing foreground tick retries a single pending request.
     * Keep healthy authenticated links rather than disconnecting/reconnecting. */
    fun requestRefresh(){
        if(!foregroundVisible||!permitted()||updateHandoff.blocksNewSound()||programming!=null)return
        if(nearbyMeter!=null)return
        refreshRequest.request()
        mutableRefreshing.value=true
        discover()
    }
    private fun clearRefreshRequest(){
        refreshRequest.clear()
        mutableRefreshing.value=false
    }
    fun discover(){
        if(phoneFindActive&&(!permitted()||updateHandoff.blocksNewSound())){
            revokePhoneFindLocked(if(!permitted())"PERMISSION_REVOKED" else "UPDATE_HANDOFF")
        }
        if(!presenceVisible()||!permitted()||updateHandoff.blocksNewSound()){
            clearRefreshRequest()
            setReadyForeground(false)
            syncReadyStates()
            return
        }
        setReadyForeground(true)
        syncReadyStates()
        if(programming!=null)return
        if(mutableScanning.value||nearbyMeter!=null)return
        val refreshPending=refreshRequest.pending()
        val priority=firstForegroundScan||refreshPending
        if(!refreshPending)mutableRefreshing.value=false
        if(mutableActive.value!=null||mutating||stopping.isNotEmpty()||alertScanJob?.isActive==true||
            !presencePolicy.eligible(priority))return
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
                        val plan=presencePolicy.begin(firstForegroundScan||refreshRequest.pending(),stale)?:return@withOwnedCollars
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
                        if(presenceVisible()&&permitted()&&mutableActive.value==null&&stopping.isEmpty()){
                            // Stable assignment IDs from the same owner-only scan.
                            // prepareOwned will independently require a fresh
                            // connectable cached advert before connecting.
                            val exclusiveTarget=if(phoneFindActive)phoneFindTarget else reverseTarget
                            val candidates=scanRows.mapNotNull{row->
                                val id=row.dog.id;val revision=row.dog.assignmentRevision
                                val assignment=ReadyAssignment(id,revision)
                                val requested=warmEnabled()||reverseTarget==assignment||phoneFindTarget==assignment
                                // During a one-shot reverse test or explicit phone-find session
                                // prepare only the selected item, freeing other phones.
                                if(requested&&(exclusiveTarget==null||exclusiveTarget==assignment)&&
                                    id in accepted&&hits[id]?.connectable==true&&current[id]==revision&&id !in sounds)
                                    assignment else null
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
                clearRefreshRequest()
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
            if(!presenceVisible()||!permitted()||mutableActive.value!=null||id in sounds||stopping.isNotEmpty()||programming!=null)return
            val armed=if(phoneFindActive)phoneFindArm?.takeIf{phoneFindTarget==reservation.assignment}
                else reverseArm?.takeIf{reverseTarget==reservation.assignment}
            temporary=transport.prepareOwned(row.grant,reversePressArm=armed,readyAssignment=reservation.assignment){phase->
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
            if(!presenceVisible()||!permitted()||mutableActive.value!=null||id in sounds||stopping.isNotEmpty()||programming!=null)return
            recordCapability(reservation.assignment,link.programmableSoundCapability)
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

    suspend fun request(dogId:String,action:RingAction,expectedAssignmentRevision:Long):RadioSubmission =
        withContext(Dispatchers.Main.immediate) {
            admission.withLock {
                restore()
                // Stop and existing automatic Stop recovery deliberately
                // remain available even while the installation is pending.
                if(updateHandoff.blocks(action))
                    return@withLock RadioSubmission.INSTALLER_ACTIVE
                // Programming owns the radio until it finishes or is cancelled.
                // Ring/Stop fail honestly as busy instead of waiting and firing later.
                if(programming!=null) return@withLock RadioSubmission.BUSY
                if(!permitted()){
                    revokeReverse()
                    revokePhoneFindLocked("PERMISSION_REVOKED")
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
                val checkReadyOnly=action==RingAction.CHECK&&mutableScanning.value
                if(action==RingAction.CHECK && !SoundCheckAdmission.permitted(sounds.isNotEmpty(), stopping.isNotEmpty(),
                    current!=null, checkReadyOnly, selected in readyPool.readyKeys())) return@withLock RadioSubmission.BUSY
                if(current!=null && current.dogId!=dogId && action==RingAction.STOP) {
                    val sound=sounds[dogId]
                    if(sound?.link?.connected!=true)return@withLock RadioSubmission.BUSY
                    revokeReverse()
                    revokePhoneFindLocked("COMMAND")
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
                revokeReverse()
                revokePhoneFindLocked("COMMAND")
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
                val pending=ActiveRadioCommand(++serial,dogId,expectedAssignmentRevision,action,checkReadyOnly)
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
                            try {
                                capability=prepared.programmableSoundCapability
                                recordCapability(ReadyAssignment(id,rev),capability)
                                log(action,capability.diagnosticCode,began);prepared.observation
                            }
                            finally { prepared.close() }
                        }else{
                            if(cmd.checkReadyOnly)throw OperationFailure("Nearby connection changed. Try again once the check finishes.","CHECK_READY_LOST")
                            transport.operate(record.grant,action,{ progress(id,rev,action,it,began) },
                                checkCapability={capability=it;recordCapability(ReadyAssignment(id,rev),it)})
                        }
                        recordSighting(id,rev,observation)
                        update(id,rev) { it.copy(phase=ConnectionPhase.DEVICE_ACKNOWLEDGED,detail="Sound support checked") }
                        mutableMessage.value=when(capability){
                            ProgrammableSoundCapability.ADVERTISED -> "This tracker advertises programmable sound support. Official Tile Tones can be installed under Manage → Tile ringtone."
                            ProgrammableSoundCapability.NOT_ADVERTISED -> "This tracker didn't advertise programmable sound support."
                            ProgrammableSoundCapability.UNKNOWN -> "The tracker didn't provide enough information to check sound support."
                        }
                    } else {
                        val config=settings()
                        var sound:Sound?=null
                        var returned:ActiveRingSession?=null
                        try {
                            val beforePlay:suspend ()->Unit={
                                val pending=PendingRingSafety.create(id,rev,System.currentTimeMillis(),RingCommandPolicy.recoverySeconds(config))
                                // Non-cancellable commit + state handoff: crash/cancel after any
                                // possible write always leaves a durable Stop-only record.
                                withContext(NonCancellable){
                                    withContext(Dispatchers.IO){journal.mark(pending)}
                                    Sound(pending).also{sound=it;sounds[id]=it}
                                    update(id,rev){it.copy(mayBeRinging=true,recoveryUntil=pending.recoveryUntil)}
                                }
                            }
                            val prepared=claimReady(id,rev)
                            val warmResult=try{
                                prepared?.ring(config,beforePlay){phase->progress(id,rev,action,phase,began)}
                            }finally{prepared?.close()}
                            val result=if(warmResult!=null){
                                log(action,"READY_LINK_USED",began)
                                warmResult
                            }else{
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
                            if(result.acknowledged) log(action,"ACK_VERIFIED",began,ConnectionPhase.DEVICE_ACKNOWLEDGED)
                            else log(action,result.issue?.code?:"UNCONFIRMED",began)
                            update(id,rev){it.copy(
                                phase=if(result.acknowledged)ConnectionPhase.DEVICE_ACKNOWLEDGED else ConnectionPhase.FAILED,
                                mayBeRinging=true,
                                detail=if(result.acknowledged) {
                                    result.requestedHardwareSeconds?.let{"Ring acknowledged · ${it}s requested"} ?: "Ring acknowledged · auto-stop attempt"
                                } else "Ring not confirmed; trying to stop")}
                            val wait=RingCommandPolicy.stopDelay(config,result.playStartedElapsed,SystemClock.elapsedRealtime())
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
            log(action,"CANCELLED",began);throw e
        }
        catch(e:Exception) {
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
