package dev.stannybyte.tiledogs

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

internal const val NEARBY_DENIED_MESSAGE = "Allow Nearby Devices in Android settings to find and ring your trackers."

internal data class DogDisplay(
    val id:String,val name:String,val assignmentRevision:Long=0,
    val photoRevision:String?=null,val battery:BatteryReading?=null,
    val rssi:Int?=null,val seenAt:Long?=null,
    val phase:ConnectionPhase=ConnectionPhase.IDLE,val detail:String="",
    val mayBeRinging:Boolean=false,val activeAction:RingAction?=null,val recoveryUntil:Long?=null,
    val ready:Boolean=false,
    val signalAt:Long?=null,
    val accountRole:AccountTrackerRole=AccountTrackerRole.LEGACY,
    val deviceInfo:TrackerDeviceInfo?=null,
    val localBatteryReplacedAt:Long?=null,
    val ownerContactNote:String?=null,
)

internal data class TrackerPresence(val label:String,val signalLevel:Int,val signalLabel:String,
                                    val recentlyObserved:Boolean,val warning:Boolean,val ready:Boolean)
internal fun trackerPresence(dog:DogDisplay, now:Long):TrackerPresence {
    val age=PresenceFreshness.age(dog.seenAt,now)
    val level=PresenceFreshness.signalLevel(dog.rssi,dog.signalAt,now)
    val label=when {
        dog.activeAction!=null -> dog.detail.ifBlank{"Working…"}
        dog.mayBeRinging -> dog.detail.ifBlank{"Stop not confirmed"}
        dog.ready -> "Connected · ready"
        dog.phase==ConnectionPhase.CONNECTING||dog.phase==ConnectionPhase.AUTHENTICATING -> "Connecting…"
        dog.phase==ConnectionPhase.FAILED||dog.phase==ConnectionPhase.STOP_UNCONFIRMED -> dog.detail.ifBlank{"Not confirmed"}
        dog.phase==ConnectionPhase.DEVICE_ACKNOWLEDGED&&age!=null&&age<6_000L&&dog.detail.isNotBlank() -> dog.detail
        else -> PresenceFreshness.observationLabel(dog.seenAt,now)
    }
    val signalLabel=if(level==0)"No recent Bluetooth signal measurement" else
        "Last Bluetooth signal $level of four, measured ${PresenceFreshness.ageLabel(requireNotNull(PresenceFreshness.age(dog.signalAt,now)))}"
    return TrackerPresence(label,level,signalLabel,PresenceFreshness.recentlySeen(dog.seenAt,now),
        dog.phase==ConnectionPhase.FAILED||dog.phase==ConnectionPhase.STOP_UNCONFIRMED,dog.ready)
}
class DogsModel(application:Application):AndroidViewModel(application) {
    private val services=(application as TileDogsApplication).services
    private val repository=services.repository
    private val radio=services.radio
    internal val nearbySearch=radio.nearby
    internal fun startNearby(dog:DogDisplay)=radio.startNearby(ReadyAssignment(dog.id,dog.assignmentRevision))
    internal fun stopNearby(dog:DogDisplay)=radio.stopNearby(ReadyAssignment(dog.id,dog.assignmentRevision))
    private val diagnostics=services.diagnostics
    internal var alertViews by mutableStateOf<Map<ReadyAssignment,TrackerAlertView>>(emptyMap())
        private set
    internal var warmConnections by mutableStateOf(services.warmConnections())
        private set
    internal var reverseStatus by mutableStateOf("")
        private set
    internal var reverseActive by mutableStateOf(false)
        private set
    internal var phoneFind by mutableStateOf(PhoneFindView())
        private set
    private var reverseTarget:ReadyAssignment?=null
    private var reverseTimer:Job?=null
    private var reverseTone:Job?=null
    private var profiles by mutableStateOf(emptyList<DogProfile>())
    private var radioStates by mutableStateOf(emptyMap<String,RadioDogState>())
    internal val dogs:List<DogDisplay> get()=profiles.filterNot{it.hiddenLocally}.map(::display)
    internal val hiddenDogs:List<DogDisplay> get()=profiles.filter{it.hiddenLocally}.map(::display)
    private fun display(dog:DogProfile):DogDisplay {
        val r=radioStates[dog.id]?.takeIf{it.assignmentRevision==dog.assignmentRevision}
        val liveSignal=when {
            r==null||!r.signalEvaluated -> false
            r.signalAt!=null -> dog.signalAt==null||r.signalAt>=dog.signalAt
            else -> (r.seenAt?:0L)>=(dog.seenAt?:0L) // actual newer advert without valid RSSI
        }
        val latestSeen=listOfNotNull(r?.seenAt,dog.seenAt).maxOrNull()
        return DogDisplay(dog.id,dog.name,dog.assignmentRevision,dog.photoRevision,dog.battery,
            if(liveSignal)r?.rssi else dog.rssi,latestSeen,r?.phase?:ConnectionPhase.IDLE,
            r?.detail.orEmpty(),r?.mayBeRinging==true,r?.activeAction,r?.recoveryUntil,r?.ready==true,
            if(liveSignal)r?.signalAt else dog.signalAt,dog.accountRole,dog.deviceInfo,dog.localBatteryReplacedAt,dog.ownerContactNote)
    }
    internal var accountChoices by mutableStateOf(emptyList<AccountTrackerChoice>())
        private set
    private var grants:Map<String,CollarGrant> = emptyMap()
    private var mapErasing=false
    private var mapEraseFailed=false
    internal var replacement by mutableStateOf<DogDisplay?>(null)
        private set
    internal var message by mutableStateOf("")
    internal var authBusy by mutableStateOf(false)
        private set
    internal var mutationBusy by mutableStateOf(false)
        private set
    internal var loading by mutableStateOf(true)
        private set
    internal var vaultInvalid by mutableStateOf(false)
        private set
    internal var activeDog by mutableStateOf<String?>(null)
        private set
    internal var ringtoneUi by mutableStateOf(RingtoneUiState())
        private set
    internal var ringtoneCapabilities by mutableStateOf<Map<ReadyAssignment,ProgrammableSoundCapability>>(emptyMap())
        private set
    private var ringtoneCatalogue: RingtoneCatalogueResult? = null
    private var ringtoneJob: Job? = null
    internal val ringtoneBusy: Boolean get() = ringtoneUi.busy
    internal var sharingUi by mutableStateOf(SharingUiState())
        private set
    private var sharingJob: Job? = null
    internal val sharingBusy: Boolean get() = sharingUi.busy
    internal var activeAction by mutableStateOf<RingAction?>(null)
        private set
    internal var scanning by mutableStateOf(false)
        private set
    internal var refreshing by mutableStateOf(false)
        private set
    internal var nearbyAllowed by mutableStateOf(services.permitted())
        private set
    internal var ringConfig by mutableStateOf(services.ringSettings())
        private set
    internal var mapEnabled by mutableStateOf(services.mapEnabled())
        private set
    internal var rememberMap by mutableStateOf(services.mapRemember())
        private set
    internal var mapBusy by mutableStateOf(false)
        private set
    internal var mapNeedsSignIn by mutableStateOf(false)
        private set
    internal var mapNotice by mutableStateOf("")
        private set
    private var mapReports by mutableStateOf<Map<String,TileNetworkReport>>(emptyMap())
    private var mapRevisions by mutableStateOf<Map<String,Long>>(emptyMap())
    private var activitySelection by mutableStateOf<ReadyAssignment?>(null)
    private var localAcks by mutableStateOf<List<TrackerAck>>(emptyList())
    private var selectedMapHistory by mutableStateOf(SelectedMapHistory())
    private var activityLoadJob: Job? = null
    private var activityLoadSerial = 0L
    internal var activityLoading by mutableStateOf(false)
        private set
    internal var historyBusy by mutableStateOf(false)
        private set
    internal var historyNotice by mutableStateOf("")
        private set
    internal var historyNeedsSignIn by mutableStateOf(false)
        private set
    init {
        diagnostics.record(DiagnosticEvent(DiagnosticKind.APP,code="STARTED"))
        viewModelScope.launch { radio.states.collect{radioStates=it} }
        viewModelScope.launch { radio.activityChanged.collect { refreshSelectedActivity() } }
        viewModelScope.launch { radio.active.collect{activeDog=it?.dogId;activeAction=it?.action} }
        viewModelScope.launch { radio.scanning.collect{scanning=it} }
        viewModelScope.launch { radio.refreshing.collect{refreshing=it} }
        viewModelScope.launch { radio.capabilities.collect{ringtoneCapabilities=it} }
        viewModelScope.launch { services.alerts.views.collect{alertViews=it} }
        viewModelScope.launch { services.phoneFind.state.collect{phoneFind=it} }
        viewModelScope.launch { radio.message.collect{ if(it.isNotBlank())message=it } }
        viewModelScope.launch {
            try {
                profiles=repository.profiles(includeHidden=true)
                loadCachedMap()
            } catch(e:CancellationException){throw e}
            catch(e:Exception){
                vaultInvalid=(e as? OperationFailure)?.code=="VAULT_INVALID"
                message=if(vaultInvalid)"Stored authorisation is unreadable." else "Could not read tracker data. Restart the app."
                if(vaultInvalid){
                    // Cannot establish current ownership; don't retain a live
                    // cloud session or display any previously cached report.
                    mapReports=emptyMap();mapRevisions=emptyMap()
                    try{services.saveMapPreferences(false,false);mapEnabled=false;rememberMap=false;services.network.signOut(true)}
                    catch(e:CancellationException){throw e}
                    catch(_:Exception){mapEraseFailed=true}
                }
            }
            finally { loading=false }
        }
    }
    private fun updatePermissionState(allowed:Boolean){
        nearbyAllowed=allowed
        if(allowed && message==NEARBY_DENIED_MESSAGE)message=""
    }
    fun refreshPermissionState(){updatePermissionState(services.permitted())}
    fun permissionEvent(allowed:Boolean){
        updatePermissionState(allowed)
        diagnostics.record(DiagnosticEvent(DiagnosticKind.PERMISSIONS,
            code=if(allowed)"NEARBY_GRANTED" else "NEARBY_DENIED"))
    }
    internal var liveDiagnosticLogging by mutableStateOf(diagnostics.liveLoggingEnabled())
        private set
    internal fun refreshLiveDiagnosticLogging(){liveDiagnosticLogging=diagnostics.liveLoggingEnabled()}
    internal fun setLiveDiagnosticLogging(enabled:Boolean){diagnostics.setLiveLogging(enabled);refreshLiveDiagnosticLogging()}
    fun exportDiagnostics(consumer:(String)->Unit){viewModelScope.launch{consumer(diagnostics.export())}}
    internal fun prepareEnrollment(target:DogDisplay?=null){
        if(authBusy)return
        clearChoices()
        replacement=target
    }
    fun signIn(email:String,password:String){
        if(authBusy||mutationBusy||vaultInvalid)return
        authBusy=true;message="";clearChoices()
        diagnostics.record(DiagnosticEvent(DiagnosticKind.AUTH,code="STARTED"))
        val began=SystemClock.elapsedRealtime()
        viewModelScope.launch {
            try {
                val all=services.ownerAccount.signIn(email,password)
                var retained=false
                try{
                    val excluded=repository.withOwnedCollars(includeHidden=true) { rows->
                        rows.filter{it.dog.id!=replacement?.id}.map{it.grant.id}.toSet()
                    }
                    val eligible = all.filter{it.id !in excluded}
                    val rows = eligible.map{entry -> entry.choice() to entry.grant}
                    // Only positively verified owner grants ever reach the
                    // selection map. Other account items are read-only UI rows.
                    grants = rows.mapNotNull{(choice,grant) ->
                        grant?.takeIf{choice.canEnroll && it.accountRole.canEnroll}
                            ?.let{choice.selectionId to it}
                    }.toMap()
                    all.filter{it.id in excluded}.forEach{it.close()}
                    accountChoices = rows.map{it.first}
                    retained=true
                }finally{if(!retained)all.forEach{it.close()}}
                if(grants.isEmpty())message=if(accountChoices.isEmpty())
                    "No additional trackers are available on this account."
                    else "No additional trackers are verified for offline access. Existing trackers are unchanged."
                diagnostics.record(DiagnosticEvent(DiagnosticKind.AUTH,code="OWNER_INVENTORY",
                    elapsedMs=SystemClock.elapsedRealtime()-began,matchedCount=grants.size))
            }catch(e:CancellationException){throw e}
            catch(e:Exception){
                clearChoices()
                diagnostics.record(DiagnosticEvent(DiagnosticKind.AUTH,code=(e as? OperationFailure)?.code?:"AUTH_FAILED",
                    elapsedMs=SystemClock.elapsedRealtime()-began))
                message=friendly(e,"Tile sign-in failed. Try again.")
            }finally{authBusy=false}
        }
    }
    fun selectCollars(ids:Set<String>,completed:()->Unit){
        if(authBusy||mutationBusy||ids.isEmpty())return
        val target=replacement
        val replacedAlerts=target?.let{ReadyAssignment(it.id,it.assignmentRevision)}
        val selected=ids.mapNotNull{grants[it]}
        if(selected.size!=ids.size||selected.any{!it.accountRole.canEnroll}||(target!=null&&selected.size!=1))return
        authBusy=true;mutationBusy=true
        viewModelScope.launch {
            try {
                radio.mutateAssignments(target?.id){
                    if(target==null)repository.addAuthorised(selected)
                    else {
                        val current=repository.profiles().singleOrNull{it.id==target.id}
                        if(current?.assignmentRevision!=target.assignmentRevision)
                            throw OperationFailure("Tracker changed. Choose it again.","STALE_ASSIGNMENT")
                        repository.replace(target.id,selected.single())
                    }
                }
                profiles=repository.profiles(includeHidden=true)
                var oldAlertsCleared=true
                replacedAlerts?.let{
                    try{services.alerts.forgetHiddenAssignment(it)}
                    catch(e:CancellationException){throw e}
                    catch(_:Exception){oldAlertsCleared=false}
                }
                clearChoices();replacement=null
                diagnostics.record(DiagnosticEvent(DiagnosticKind.AUTH,code="LOCAL_GRANTS_SAVED",matchedCount=ids.size))
                message=if(target==null)"Trackers added. Test Ring and Stop on each tracker before relying on it."
                    else "Tracker replaced. Test the new tracker first."+
                        if(oldAlertsCleared)"" else " Some old alert notifications could not be cleared yet."
                pruneMap()
                services.refreshWidgets()
                completed()
            }catch(e:CancellationException){throw e}
            catch(e:Exception){clearChoices();message=friendly(e,"Couldn't save trackers. Sign in and try again.")}
            finally{authBusy=false;mutationBusy=false}
        }
    }
    fun clearChoices(){grants.values.forEach{it.close()};grants=emptyMap();accountChoices=emptyList()}
    fun closeSetup(){clearChoices();replacement=null}
    fun startPresence(boostOnEntry:Boolean=true)=radio.startPresence(boostOnEntry)
    fun cancelScan(){stopReverseTest();radio.cancelPresence()}
    internal fun reconcileAlerts()=services.alerts.reconcile()
    fun scan(force:Boolean=false){if(!loading&&profiles.any{!it.hiddenLocally}){
        radio.resumeSafety()
        if(force)radio.requestRefresh() else radio.discover()
    }}
    internal fun operate(dog:DogDisplay,action:RingAction){
        viewModelScope.launch {
            try {
                when(radio.request(dog.id,action,dog.assignmentRevision)){
                    RadioSubmission.ACCEPTED -> Unit
                    RadioSubmission.INSTALLER_ACTIVE -> message="Finish or cancel the app update before ringing."
                    RadioSubmission.BUSY -> message="Another tracker command or ringtone install is in progress. Try again shortly."
                    RadioSubmission.STALE_ASSIGNMENT,RadioSubmission.NOT_FOUND -> message="This tracker changed. Use its current card."
                    RadioSubmission.PERMISSION_REQUIRED -> message="Allow Nearby Devices to find and ring your trackers."
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){message=friendly(e,"Couldn't start the command. Try again.")}
        }
    }
    private fun mutateProfile(change:suspend ()->Unit){
        if(mutationBusy)return
        mutationBusy=true
        viewModelScope.launch{
            try{change();profiles=repository.profiles(includeHidden=true);services.refreshWidgets()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){message=friendly(e,"Couldn't save this change.")}
            finally{mutationBusy=false}
        }
    }
    internal fun rename(id:String,name:String)=mutateProfile{repository.rename(id,name)}
    /** Explicit owner save or removal of the optional local "If found" note. */
    internal fun setOwnerNote(dog:DogDisplay,note:String?)=mutateProfile{
        if(!repository.setOwnerNote(dog.id,dog.assignmentRevision,note))
            throw OperationFailure("Tracker changed. Try again.","STALE_ASSIGNMENT")
    }
    internal fun ringtoneCapability(dog: DogDisplay): ProgrammableSoundCapability =
        ringtoneCapabilities[ReadyAssignment(dog.id, dog.assignmentRevision)]
            ?: ProgrammableSoundCapability.UNKNOWN
    private fun stillCurrentRingtoneTarget(target: ReadyAssignment): Boolean =
        profiles.any { it.id == target.dogId && it.assignmentRevision == target.assignmentRevision }

    internal fun openTileRingtones(dog: DogDisplay) {
        val target = assignment(dog)
        if (ringtoneUi.busy) return
        if (!RingtoneUiPolicy.available(dog.accountRole, ringtoneCapability(dog), true)) return
        ringtoneJob?.cancel()
        ringtoneCatalogue = null
        ringtoneUi = RingtoneUi.loading(target)
        ringtoneJob = viewModelScope.launch {
            try {
                val result = services.ringtones.refreshCatalogue()
                if (ringtoneUi.target != target || !stillCurrentRingtoneTarget(target)) return@launch
                if (result == null) {
                    ringtoneUi = RingtoneUi.failed(ringtoneUi, "RINGTONE_CATALOGUE_UNAVAILABLE",
                        "Couldn't load official Tile Tones. Check your connection and try again. Nothing was sent to the tracker.")
                    return@launch
                }
                ringtoneCatalogue = result
                // No exact product code is stored for a tracker, so use the
                // conservative intersection of programmable products.
                val songs = result.catalogue.eligible(productCode = null)
                ringtoneUi = RingtoneUi.loaded(ringtoneUi, songs)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (ringtoneUi.target == target)
                    ringtoneUi = RingtoneUi.failed(ringtoneUi, "RINGTONE_CATALOGUE_UNAVAILABLE",
                        "Couldn't load official Tile Tones. Check your connection and try again. Nothing was sent to the tracker.")
            }
        }
    }

    internal fun selectTileRingtone(dog: DogDisplay, songId: Int) {
        val target = assignment(dog)
        if (ringtoneUi.target != target) return
        ringtoneUi = RingtoneUi.select(ringtoneUi, songId)
    }

    internal fun retryTileRingtoneSelection(dog: DogDisplay) {
        val target = assignment(dog)
        if (ringtoneUi.target != target) return
        if (ringtoneUi.songs.isNotEmpty()) ringtoneUi = RingtoneUi.chooseAgain(ringtoneUi)
        else openTileRingtones(dog)
    }

    internal fun closeTileRingtones() {
        if (ringtoneUi.busy) return
        ringtoneJob?.cancel(); ringtoneJob = null
        ringtoneCatalogue = null
        ringtoneUi = RingtoneUi.idle()
    }

    private fun stillCurrentSharingOwner(target: ReadyAssignment): Boolean =
        profiles.any {
            it.id == target.dogId && it.assignmentRevision == target.assignmentRevision &&
                it.accountRole.canUseOwnerTools
        }

    /** Opens the owner-only sharing view. No network call or mutation occurs
     * until the user submits a read-only refresh or confirms an action. */
    internal fun openTileSharing(dog: DogDisplay) {
        if (sharingUi.busy) return
        if (!SharingPolicy.canOpenSharing(dog.accountRole)) {
            message = SharingMessages.status("not_owner")
            return
        }
        sharingJob?.cancel(); sharingJob = null
        sharingUi = SharingUiState(target = assignment(dog))
    }

    internal fun closeTileSharing() {
        if (sharingUi.busy) return
        sharingJob?.cancel(); sharingJob = null
        sharingUi = SharingUiState()
    }

    private fun sharingAuthInputs(email: String, password: String): Boolean =
        email.isNotBlank() && password.isNotBlank() && email.trim().length <= 254

    private fun sharingFailure(status: String) {
        sharingUi = sharingUi.copy(
            stage = SharingUiStage.FAILED,
            busy = false,
            relationships = emptyList(),
            status = SharingMessages.status(status),
        )
    }

    /** Read-only foreground listing through the ordinary owner/detail session.
     * The password is used for this call only and is never stored. */
    internal fun refreshTileSharing(dog: DogDisplay, email: String, password: String) {
        val target = assignment(dog)
        if (sharingUi.target != target || sharingUi.busy) return
        if (!SharingPolicy.canOpenSharing(dog.accountRole) || !stillCurrentSharingOwner(target)) {
            sharingFailure("not_owner")
            return
        }
        if (!sharingAuthInputs(email, password)) {
            sharingFailure("invalid_auth")
            return
        }
        sharingJob?.cancel()
        sharingUi = sharingUi.copy(
            stage = SharingUiStage.LOADING,
            busy = true,
            relationships = emptyList(),
            status = "Checking Tile sharing (read-only)…",
        )
        sharingJob = viewModelScope.launch {
            try {
                val result = services.sharing.list(email.trim(), password, dog.id)
                if (sharingUi.target != target || !stillCurrentSharingOwner(target)) return@launch
                if (result.status == "ok") {
                    sharingUi = sharingUi.copy(
                        stage = SharingUiStage.LOADED,
                        busy = false,
                        relationships = result.relationships,
                        status = SharingMessages.listLoaded(result.relationships.size),
                    )
                } else {
                    sharingFailure(result.status)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (sharingUi.target == target) sharingFailure("unavailable")
            }
        }
    }

    /** Experimental enabled owner invite path. Requires explicit confirmation
     * and makes one foreground request, with no automatic retry. */
    internal fun inviteTileShare(
        dog: DogDisplay, email: String, password: String, recipient: String, confirmed: Boolean,
    ) {
        val target = assignment(dog)
        if (sharingUi.target != target || sharingUi.busy) return
        val failure = SharingPolicy.inviteFailure(
            dog.accountRole, confirmed, recipient, email,
        )
        if (failure != null) {
            sharingUi = sharingUi.copy(stage = SharingUiStage.FAILED, status = SharingMessages.status(failure))
            return
        }
        if (!stillCurrentSharingOwner(target)) {
            sharingFailure("not_owner")
            return
        }
        if (!sharingAuthInputs(email, password)) {
            sharingFailure("invalid_auth")
            return
        }
        val normalised = requireNotNull(SharingValidation.normaliseEmail(recipient))
        sharingJob?.cancel()
        sharingUi = sharingUi.copy(busy = true, status = "Sending sharing invitation…")
        sharingJob = viewModelScope.launch {
            try {
                val result = services.sharing.invite(email.trim(), password, dog.id, normalised)
                if (sharingUi.target != target || !stillCurrentSharingOwner(target)) return@launch
                val ok = result.status == "ok" || result.status == "invited"
                sharingUi = sharingUi.copy(
                    busy = false,
                    stage = if (ok) SharingUiStage.LOADED else SharingUiStage.FAILED,
                    status = if (ok)
                        "Experimental invitation request accepted. Refresh to check current sharing and verify in the official app."
                    else SharingMessages.status(result.status),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (sharingUi.target == target) sharingFailure("unavailable")
            }
        }
    }

    /** Experimental cloud unshare path, owner-only, explicitly confirmed and
     * single-attempt with no automatic retry. */
    internal fun unshareTileShare(
        dog: DogDisplay, email: String, password: String, recipient: String, confirmed: Boolean,
    ) {
        val target = assignment(dog)
        if (sharingUi.target != target || sharingUi.busy) return
        val failure = SharingPolicy.unshareFailure(
            dog.accountRole, confirmed, recipient, email,
        )
        if (failure != null) {
            sharingUi = sharingUi.copy(stage = SharingUiStage.FAILED, status = SharingMessages.status(failure))
            return
        }
        if (!stillCurrentSharingOwner(target)) {
            sharingFailure("not_owner")
            return
        }
        if (!sharingAuthInputs(email, password)) {
            sharingFailure("invalid_auth")
            return
        }
        val normalised = requireNotNull(SharingValidation.normaliseEmail(recipient))
        sharingJob?.cancel()
        sharingUi = sharingUi.copy(busy = true, status = "Requesting share removal…")
        sharingJob = viewModelScope.launch {
            try {
                val result = services.sharing.unshare(email.trim(), password, dog.id, normalised)
                if (sharingUi.target != target || !stillCurrentSharingOwner(target)) return@launch
                if (result.status == "ok") {
                    val remaining = sharingUi.relationships.filterNot {
                        it.direction == SharingDirection.OUTGOING &&
                            SharingValidation.sameEmail(it.email, normalised)
                    }
                    sharingUi = sharingUi.copy(
                        busy = false,
                        stage = SharingUiStage.LOADED,
                        relationships = remaining,
                        status = "Experimental share removal requested. " + SharingPolicy.UNSHARE_CAVEAT,
                    )
                } else {
                    sharingUi = sharingUi.copy(
                        busy = false,
                        stage = SharingUiStage.FAILED,
                        status = SharingMessages.status(result.status),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (sharingUi.target == target) sharingFailure("unavailable")
            }
        }
    }

    /** Share-token acceptance remains disabled because shared roles cannot be
     * enrolled by Tag Finder. Never called automatically. */
    internal fun acceptTileShare(
        email: String, password: String, token: String, confirmed: Boolean,
    ) {
        if (sharingUi.busy) return
        val failure = SharingPolicy.acceptFailure(confirmed, token)
        if (failure != null) {
            sharingUi = sharingUi.copy(stage = SharingUiStage.FAILED, status = SharingMessages.status(failure))
            return
        }
        if (!sharingAuthInputs(email, password)) {
            sharingFailure("invalid_auth")
            return
        }
        val normalised = requireNotNull(SharingValidation.normaliseToken(token))
        val target = sharingUi.target
        sharingJob?.cancel()
        sharingUi = sharingUi.copy(busy = true, status = "Accepting share link…")
        sharingJob = viewModelScope.launch {
            try {
                val result = services.sharing.accept(email.trim(), password, normalised)
                if (sharingUi.target != target) return@launch
                sharingUi = sharingUi.copy(
                    busy = false,
                    stage = if (result.status == "ok") SharingUiStage.LOADED else SharingUiStage.FAILED,
                    status = if (result.status == "ok")
                        "Share link accepted. Review your Tile account trackers before enrolling anything."
                    else SharingMessages.status(result.status),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (sharingUi.target == target) sharingFailure("unavailable")
            }
        }
    }

    /** Called only after the explicit confirmation dialog. Downloads the
     * selected official asset into the app cache and writes it once; failures
     * never auto-retry. */
    internal fun installTileRingtone(dog: DogDisplay, songId: Int) {
        val target = assignment(dog)
        val state = ringtoneUi
        val selected = state.songs.singleOrNull { it.id == songId } ?: return
        if (state.target != target || state.selectedId != songId || !state.canInstall) return
        if (!dog.accountRole.canUseOwnerTools) {
            ringtoneUi = RingtoneUi.failed(state, "TPS_GATE_NOT_OWNER",
                RingtoneMessages.installFailure("TPS_GATE_NOT_OWNER"))
            return
        }
        if (ringtoneCapability(dog) == ProgrammableSoundCapability.NOT_ADVERTISED) {
            ringtoneUi = RingtoneUi.failed(state, "TPS_GATE_CAPABILITY",
                RingtoneMessages.installFailure("TPS_GATE_CAPABILITY"))
            return
        }
        val catalogue = ringtoneCatalogue ?: run {
            ringtoneUi = RingtoneUi.failed(state, "RINGTONE_CATALOGUE_UNAVAILABLE",
                "Reload the official ringtones before installing.")
            return
        }
        ringtoneJob?.cancel()
        ringtoneUi = RingtoneUi.download(state)
        ringtoneJob = viewModelScope.launch {
            var asset: ByteArray? = null
            try {
                val download = services.ringtones.download(catalogue.json, productCode = null, songId = selected.id)
                if (ringtoneUi.target != target || !stillCurrentRingtoneTarget(target)) return@launch
                if (download == null) {
                    ringtoneUi = RingtoneUi.failed(ringtoneUi, "RINGTONE_DOWNLOAD_FAILED",
                        RingtoneMessages.installFailure("RINGTONE_DOWNLOAD_FAILED"))
                    return@launch
                }
                val bytes = services.ringtones.readAsset(download)
                if (bytes == null) {
                    ringtoneUi = RingtoneUi.failed(ringtoneUi, "RINGTONE_ASSET_INVALID",
                        RingtoneMessages.installFailure("RINGTONE_ASSET_INVALID"))
                    return@launch
                }
                asset = bytes
                ringtoneUi = RingtoneUi.install(ringtoneUi, RingtonePhase.SCANNING)
                val action = radio.programRingtone(target, bytes) { phase ->
                    if (ringtoneUi.target == target && ringtoneUi.stage == RingtoneUiStage.INSTALLING)
                        ringtoneUi = RingtoneUi.install(ringtoneUi, phase)
                }
                if (ringtoneUi.target != target) return@launch
                when (action) {
                    is TpsSongAction.Complete -> ringtoneUi = RingtoneUi.succeeded(ringtoneUi)
                    is TpsSongAction.Failed -> {
                        val code = action.gateFailure?.code ?: action.failure.code
                        ringtoneUi = RingtoneUi.failed(ringtoneUi, code,
                            RingtoneMessages.installFailure(code))
                    }
                    else -> ringtoneUi = RingtoneUi.failed(ringtoneUi, null,
                        RingtoneMessages.installFailure(null))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ringtoneUi.target == target) {
                    val code = (e as? OperationFailure)?.code
                    ringtoneUi = RingtoneUi.failed(ringtoneUi, code,
                        RingtoneMessages.installFailure(code))
                }
            } finally {
                asset?.fill(0)
            }
        }
    }

    internal fun alertsFor(dog:DogDisplay)=alertViews[ReadyAssignment(dog.id,dog.assignmentRevision)]?:TrackerAlertView()
    internal fun setTrackerAlert(dog:DogDisplay,kind:AlertKind,enable:Boolean){
        viewModelScope.launch{
            try{
                val baseline=if(mapRevisions[dog.id]==dog.assignmentRevision)mapReports[dog.id]?.reportedAt?:0L else 0L
                services.alerts.set(ReadyAssignment(dog.id,dog.assignmentRevision),kind,enable,baseline)
            }catch(e:CancellationException){throw e}
            catch(e:Exception){message=friendly(e,"Couldn't change the alert. Try again.")}
        }
    }
    internal fun setConnectionMode(fast:Boolean){
        viewModelScope.launch{
            try{services.saveWarmConnections(fast);warmConnections=fast;radio.connectionModeChanged()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){message=friendly(e,"Couldn't save connection mode.")}
        }
    }
    internal fun beginReverseTest(dog:DogDisplay,legacy:Boolean,phoneAction:Boolean){
        if(!legacy||!phoneAction||!nearbyAllowed||reverseActive)return
        val target=ReadyAssignment(dog.id,dog.assignmentRevision)
        reverseTarget=target;reverseActive=true;reverseStatus="Waiting for an owner-authenticated connection…"
        viewModelScope.launch{
            try{
                val accepted=radio.armReverse(target,legacy,phoneAction){assignment->
                    if(reverseActive&&reverseTarget==assignment){
                        reverseTimer?.cancel()
                        reverseStatus="Verified double press received."
                        reverseTone=viewModelScope.launch{
                            val app=getApplication<Application>()
                            val audio=app.getSystemService(android.media.AudioManager::class.java)
                            val notifications=app.getSystemService(android.app.NotificationManager::class.java)
                            val audible=audio?.ringerMode==android.media.AudioManager.RINGER_MODE_NORMAL&&
                                (audio?.getStreamVolume(android.media.AudioManager.STREAM_NOTIFICATION)?:0)>0&&
                                notifications?.currentInterruptionFilter==android.app.NotificationManager.INTERRUPTION_FILTER_ALL
                            if(!audible){
                                reverseStatus="Verified double press received. Phone sound is muted or Do Not Disturb is on."
                                reverseActive=false;reverseTarget=null
                                return@launch
                            }
                            val player=runCatching{android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION,45)}.getOrNull()
                            if(player==null){reverseStatus="Verified double press received. Phone tone unavailable.";reverseActive=false;reverseTarget=null;return@launch}
                            try{
                                reverseStatus="Verified double press received · phone tone playing."
                                repeat(6){
                                    if(!player.startTone(android.media.ToneGenerator.TONE_PROP_BEEP,250)){
                                        reverseStatus="Verified double press received. Phone tone unavailable."
                                        return@launch
                                    }
                                    delay(900L)
                                }
                                reverseStatus="Verified double press received · phone tone finished."
                            }finally{
                                runCatching{player.stopTone();player.release()}
                                reverseActive=false;reverseTarget=null
                            }
                        }
                    }
                }
                if(!reverseActive||reverseTarget!=target){radio.revokeReverse();return@launch}
                if(!accepted){
                    reverseStatus="Test unavailable. Stop any active tracker sounds and try again."
                    reverseActive=false;reverseTarget=null;return@launch
                }
                reverseStatus="When this tracker says Connected · ready, double-press its button."
                reverseTimer=viewModelScope.launch{
                    delay(60_000L)
                    radio.revokeReverse()
                    reverseStatus="No verified double press received. Keep the app open and try again."
                    reverseActive=false;reverseTarget=null
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){stopReverseTest();reverseStatus=friendly(e,"Couldn't start the phone test.")}
        }
    }
    internal fun stopReverseTest(){
        radio.revokeReverse();reverseTimer?.cancel();reverseTone?.cancel()
        reverseTimer=null;reverseTone=null
        if(reverseActive)reverseStatus="Test stopped."
        reverseActive=false;reverseTarget=null
    }
    internal fun beginPhoneFind(dog:DogDisplay,legacy:Boolean,phoneAction:Boolean){
        if(!legacy||!phoneAction||!nearbyAllowed||reverseActive||phoneFind.active)return
        val target=ReadyAssignment(dog.id,dog.assignmentRevision)
        viewModelScope.launch{
            try{services.phoneFind.start(target,legacy,phoneAction)}
            catch(e:CancellationException){throw e}
            catch(e:Exception){message=friendly(e,"Couldn't start screen-off phone find. Try again.")}
        }
    }
    internal fun stopPhoneFind(){services.phoneFind.stopByUser()}
    internal fun move(id:String,direction:Int)=mutateProfile{repository.move(id,direction)}
    internal fun reorder(ids:List<String>)=mutateProfile{repository.reorder(ids)}
    internal fun setPhoto(id:String,uri:Uri)=mutateProfile{repository.setPhoto(id,uri)}
    internal fun removePhoto(id:String)=mutateProfile{repository.removePhoto(id)}
    internal suspend fun loadPhoto(id:String):Bitmap?=repository.loadPhoto(id)
    internal fun remove(dog:DogDisplay)=mutateProfile{
        val target=assignment(dog)
        radio.mutateAssignments(dog.id){
            val current=repository.profiles().singleOrNull{it.id==dog.id}
            if(current?.assignmentRevision!=dog.assignmentRevision)throw OperationFailure("Tracker changed","STALE_ASSIGNMENT")
            repository.remove(dog.id)
        }
        // Hide any old visible report before waiting for network-cache cleanup.
        mapReports=mapReports-dog.id;mapRevisions=mapRevisions-dog.id
        profiles=repository.profiles(includeHidden=true)
        try{services.alerts.forgetHiddenAssignment(target)}
        catch(e:CancellationException){throw e}
        catch(_:Exception){message="Tracker removed. Some old alert notifications could not be cleared yet."}
        pruneMap()
    }
    internal fun setHidden(dog:DogDisplay,hidden:Boolean)=mutateProfile{
        val target=assignment(dog)
        radio.mutateAssignments(dog.id){
            repository.setHidden(dog.id,dog.assignmentRevision,hidden)
        }
        // Visibility and revision were already committed; old location/alert
        // callbacks cannot target the new assignment. Re-render before cleanup.
        profiles=repository.profiles(includeHidden=true)
        mapReports=mapReports-dog.id;mapRevisions=mapRevisions-dog.id
        if(hidden){
            try{services.alerts.forgetHiddenAssignment(target)}
            catch(e:CancellationException){throw e}
            catch(_:Exception){message="Tracker hidden. Some old alert data could not be cleared yet."}
        }
        pruneMap()
    }
    internal fun recordBatteryReplacement(dog:DogDisplay,recordToday:Boolean)=mutateProfile{
        var recorded=false
        radio.mutateAssignments(dog.id){
            recorded=repository.recordBatteryReplacement(dog.id,dog.assignmentRevision,
                if(recordToday)System.currentTimeMillis() else null)
        }
        if(!recorded)throw OperationFailure("Tracker changed. Try again.","STALE_ASSIGNMENT")
    }
    internal fun discardExpired(dog:DogDisplay)=mutateProfile{radio.discardExpiredSafety(dog.id,dog.assignmentRevision)}
    internal fun settings(config:RingSettings){services.saveRingSettings(config);ringConfig=config}
    private fun assignment(dog: DogDisplay) = ReadyAssignment(dog.id, dog.assignmentRevision)
    private fun stillSelected(target: ReadyAssignment): Boolean = activitySelection == target &&
        dogs.any { it.id == target.dogId && it.assignmentRevision == target.assignmentRevision }
    internal fun openTrackerActivity(dog: DogDisplay) {
        val target = assignment(dog)
        if (dogs.none { assignment(it) == target }) return
        if (activitySelection != target) {
            activityLoadJob?.cancel()
            activitySelection = target
            localAcks = emptyList(); selectedMapHistory = SelectedMapHistory()
            historyNotice = ""; historyNeedsSignIn = false
        }
        refreshSelectedActivity()
    }
    internal fun closeTrackerActivity() {
        activityLoadJob?.cancel(); activityLoadJob = null; activityLoadSerial += 1L
        activitySelection = null; localAcks = emptyList(); selectedMapHistory = SelectedMapHistory()
        activityLoading = false; historyNotice = ""; historyNeedsSignIn = false
    }
    private fun refreshSelectedActivity() {
        val target = activitySelection ?: return
        if (!stillSelected(target)) { closeTrackerActivity(); return }
        activityLoadJob?.cancel()
        val serial = ++activityLoadSerial
        activityLoading = true
        activityLoadJob = viewModelScope.launch {
            try {
                val acks = repository.acknowledgements(target.dogId, target.assignmentRevision)
                if (!stillSelected(target) || serial != activityLoadSerial) return@launch
                localAcks = acks
                val owner = services.networkTargets().singleOrNull {
                    it.dogId == target.dogId && it.assignmentRevision == target.assignmentRevision
                }
                val history = if (mapEnabled && owner != null)
                    services.network.history(owner, services::networkTargets, services::mapEnabled, services::mapRemember)
                else SelectedMapHistory()
                if (stillSelected(target) && serial == activityLoadSerial)
                    selectedMapHistory = if (mapEnabled) history else SelectedMapHistory()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (stillSelected(target) && serial == activityLoadSerial) {
                    selectedMapHistory = SelectedMapHistory()
                    historyNotice = friendly(e, "Activity history unavailable.")
                }
            } finally {
                if (stillSelected(target) && serial == activityLoadSerial) activityLoading = false
            }
        }
    }
    internal fun trackerActivity(dog: DogDisplay): List<TrackerActivityEntry> {
        if (!stillSelected(assignment(dog))) return emptyList()
        val now = System.currentTimeMillis()
        val local = AckHistory.retain(localAcks, now).map { ack -> TrackerActivityEntry(
            if (ack.kind == TrackerAckKind.RING) TrackerActivityKind.RING_ACK else TrackerActivityKind.STOP_ACK,
            ack.at, ack.automatic) }
        // Nearby is a single latest observation, not a background movement log.
        val seen = dog.seenAt?.takeIf { ActivityRetention.valid(it, now) }?.let {
            listOf(TrackerActivityEntry(TrackerActivityKind.NEARBY_SEEN, it))
        }.orEmpty()
        val latest = mapReport(dog)?.reportedAt
        val reports = if (mapEnabled) ReportHistory.retain(selectedMapHistory.savedReports, now)
            .filter { it.reportedAt != latest }.map { TrackerActivityEntry(TrackerActivityKind.TILE_NETWORK_REPORT,
                it.reportedAt, report = it) } else emptyList()
        return (local + seen + reports).sortedByDescending { it.occurredAt }
    }
    internal fun vendorHistory(dog: DogDisplay): TileHistorySnapshot? =
        selectedMapHistory.vendor?.takeIf { mapEnabled && stillSelected(assignment(dog)) &&
            ActivityRetention.valid(it.fetchedAt, System.currentTimeMillis()) }
    internal fun cancelHistorySignIn() { historyNeedsSignIn = false }
    internal fun clearHistoryNotice() { if (!historyBusy) historyNotice = "" }
    internal fun loadLocationHistory(dog: DogDisplay, email: String? = null, password: String? = null,
                                     range: TileHistoryRange = TileHistoryRange.DEFAULT) {
        val target = assignment(dog)
        if (!stillSelected(target) || historyBusy || mapBusy) return
        if (!mapEnabled) { historyNotice = "Enable Tile Network in Map to load location history."; return }
        if (mapErasing || mapEraseFailed) { historyNotice = "Finish Map cleanup before loading history."; return }
        historyBusy = true; mapBusy = true; historyNeedsSignIn = false; historyNotice = ""
        activityLoadJob?.cancel(); activityLoadSerial += 1L; activityLoading = false
        viewModelScope.launch {
            try {
                val owner = services.networkTargets().singleOrNull {
                    it.dogId == target.dogId && it.assignmentRevision == target.assignmentRevision
                } ?: throw OperationFailure("Location history isn't available for this tracker.", "HISTORY_TARGET_MISSING")
                val result = services.network.refreshHistory(owner, services::networkTargets, services::mapRemember,
                    services::mapEnabled, range, email, password)
                if (stillSelected(target) && mapEnabled) {
                    selectedMapHistory = selectedMapHistory.copy(vendor = result.snapshot)
                    when (result.status) {
                        TileHistoryResult.Status.OK -> {
                            val shown = result.snapshot?.points?.size ?: 0
                            val total = result.snapshot?.providerPoints ?: shown
                            historyNotice = when {
                                shown == 0 -> "No reports returned for the ${range.description}."
                                total > shown -> "Location history updated: showing $shown of $total points returned."
                                else -> "Location history updated: $shown points returned."
                            }
                        }
                        TileHistoryResult.Status.SIGN_IN_REQUIRED -> {
                            historyNeedsSignIn = true; historyNotice = "Sign in to load location history."
                        }
                        TileHistoryResult.Status.NOT_AVAILABLE -> historyNotice = "Tile didn't provide location history for this tracker, account or selected period."
                        TileHistoryResult.Status.UNAVAILABLE -> historyNotice = "Couldn't update location history. Saved reports are still available."
                        TileHistoryResult.Status.STALE_ASSIGNMENT -> historyNotice = "Tracker changed or Map was disabled."
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (stillSelected(target)) historyNotice = friendly(e, "Couldn't load location history.")
            } finally { mapBusy = false; historyBusy = false; refreshSelectedActivity() }
        }
    }
    internal fun clearTrackerActivity(dog: DogDisplay) {
        val target = assignment(dog)
        if (!stillSelected(target) || historyBusy || mapBusy) return
        historyBusy = true; mapBusy = true; historyNotice = ""; historyNeedsSignIn = false
        activityLoadJob?.cancel(); activityLoadSerial += 1L; activityLoading = false
        viewModelScope.launch {
            try {
                if (!repository.clearAcknowledgements(target.dogId, target.assignmentRevision))
                    throw OperationFailure("Tracker changed", "STALE_ASSIGNMENT")
                if (stillSelected(target)) localAcks = emptyList()
                val owner = services.networkTargets().singleOrNull {
                    it.dogId == target.dogId && it.assignmentRevision == target.assignmentRevision
                }
                if (owner != null && !services.network.clearHistory(owner, services::networkTargets,
                    services::mapEnabled, services::mapRemember))
                    throw OperationFailure("Tracker changed", "STALE_ASSIGNMENT")
                if (stillSelected(target)) {
                    selectedMapHistory = SelectedMapHistory()
                    historyNotice = "Activity cleared. Latest nearby and Map reports are kept."
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (stillSelected(target)) historyNotice = friendly(e, "Couldn't clear all saved activity.") }
            finally {
                mapBusy = false; historyBusy = false
                refreshSelectedActivity()
            }
        }
    }
    internal fun openHistoryMap(dog: DogDisplay, report: TileNetworkReport) {
        if (!mapEnabled || !stillSelected(assignment(dog)) ||
            !ActivityRetention.valid(report.reportedAt, System.currentTimeMillis())) return
        val belongs = selectedMapHistory.savedReports.any { it == report } ||
            vendorHistory(dog)?.let { snapshot -> snapshot.points.any { it.asReport(snapshot.fetchedAt) == report } } == true
        if (belongs && !TileNetworkMaps.open(getApplication<Application>(), report))
            historyNotice = "No maps application is available."
    }

    internal fun mapReport(dog:DogDisplay):TileNetworkReport? =
        mapReports[dog.id]?.takeIf{mapEnabled&&mapRevisions[dog.id]==dog.assignmentRevision}
    private suspend fun loadCachedMap(){
        try{
            val targets=services.networkTargets()
            val cached=services.network.cached(targets,services.mapEnabled(),services.mapRemember())
            if(services.mapEnabled()){
                mapReports=cached
                mapRevisions=targets.associate{it.dogId to it.assignmentRevision}
            }else{mapReports=emptyMap();mapRevisions=emptyMap()}
        }catch(e:CancellationException){throw e}
        catch(e:Exception){mapReports=emptyMap();mapRevisions=emptyMap();mapEraseFailed=true;mapNotice=friendly(e,"Map cache unavailable.")}
    }
    private suspend fun pruneMap(){
        try{
            services.network.prune(services.networkTargets(),services.mapEnabled(),services.mapRemember())
            loadCachedMap()
        }catch(e:CancellationException){throw e}
        catch(e:Exception){mapReports=emptyMap();mapRevisions=emptyMap();mapNotice=friendly(e,"Map cache unavailable.")}
        finally{refreshSelectedActivity()}
    }
    internal fun enableMap(){
        if(mapErasing||mapBusy){mapNotice="Wait for Map cleanup to finish.";return}
        if(mapEraseFailed){
            mapErasing=true
            viewModelScope.launch{
                try{
                    services.network.signOut(clearReports=true)
                    mapEraseFailed=false;mapNotice="Old Map data cleared. Tap Enable again."
                }catch(e:CancellationException){throw e}
                catch(e:Exception){mapNotice=friendly(e,"Map access remains blocked. Couldn't erase old data.")}
                finally{mapErasing=false}
            }
            return
        }
        try{
            services.saveMapPreferences(true,rememberMap)
            mapEnabled=true;mapNotice="Tap Update locations to request the latest Tile Network reports."
        }catch(_:Exception){mapNotice="Couldn't save map preference."}
    }
    internal fun disableMap(){
        // Live callbacks switch off first; even an in-flight request won't retain.
        try{services.saveMapPreferences(false,false)}
        catch(_:Exception){mapNotice="Couldn't disable Map. Try again.";return}
        mapEnabled=false;rememberMap=false;mapNeedsSignIn=false;mapReports=emptyMap();mapRevisions=emptyMap();mapErasing=true
        selectedMapHistory=SelectedMapHistory();historyNeedsSignIn=false
        viewModelScope.launch{
            try{services.network.signOut(clearReports=true);runCatching{services.alerts.clearReports()};mapEraseFailed=false;mapNotice="Map data removed."}
            catch(e:CancellationException){throw e}
            catch(e:Exception){mapEraseFailed=true;mapNotice=friendly(e,"Couldn't erase Map data. Access blocked.")}
            finally{mapErasing=false}
        }
    }
    internal fun setRememberMap(remember:Boolean){
        if(mapErasing){mapNotice="Wait for previous sign-in data to clear.";return}
        if(remember&&mapEraseFailed){
            mapNotice="Clear the old Map sign-in first."
            return
        }
        try{services.saveMapPreferences(mapEnabled,remember);rememberMap=remember}
        catch(_:Exception){mapNotice="Couldn't save Map preference.";return}
        if(!remember)eraseMapSession(announce=false)
    }
    private fun eraseMapSession(announce:Boolean){
        mapErasing=true
        viewModelScope.launch{
            try{
                services.network.signOut()
                mapEraseFailed=false
                if(announce)mapNotice="Signed out. Sign in again to update locations."
            }catch(e:CancellationException){throw e}
            catch(e:Exception){mapEraseFailed=true;mapNotice=friendly(e,"Couldn't clear Map sign-in.")}
            finally{mapErasing=false}
        }
    }
    internal fun mapSignOut(){
        if(mapErasing){mapNotice="Wait for previous sign-in data to clear.";return}
        try{services.saveMapPreferences(mapEnabled,false);rememberMap=false}
        catch(_:Exception){mapNotice="Couldn't save Map sign-out preference.";return}
        mapNeedsSignIn=false
        eraseMapSession(announce=true)
    }
    internal fun cancelMapSignIn(){mapNeedsSignIn=false}
    internal fun refreshMap(email:String?=null,password:String?=null){
        if(!mapEnabled||mapBusy)return
        if(mapErasing||mapEraseFailed){mapNotice="Clear the old Map sign-in before refreshing.";return}
        mapBusy=true;mapNeedsSignIn=false;mapNotice=""
        viewModelScope.launch{
            try{
                val targets=services.networkTargets()
                val result=services.network.refresh(targets,services::networkTargets,
                    services::mapRemember,services::mapEnabled,email,password)
                if(services.mapEnabled()){
                    // Bind returned records to the request's revisions. A changed
                    // assignment remains hidden even if it raced this result.
                    mapReports=result.reports
                    mapRevisions=targets.associate{it.dogId to it.assignmentRevision}
                    if(result.status==NetworkMapResult.Status.OK&&result.freshReportTimes.isNotEmpty()){
                        try{services.alerts.freshReports(result.freshReportTimes)}
                        catch(e:CancellationException){throw e}
                        catch(_:Exception){}
                    }
                    // Same authorised detail request, no additional polling;
                    // only coarse reported account states, never estimated %.
                    for((id,reading) in result.batteries){
                        val revision=mapRevisions[id]?:continue
                        if(!services.mapEnabled())break
                        val existing=repository.profiles().firstOrNull{it.id==id&&it.assignmentRevision==revision}?.battery
                        if(existing?.source==BatterySource.STANDARD_BLE&&
                            System.currentTimeMillis()-existing.observedAt<24L*60*60*1000)continue
                        repository.recordBattery(id,revision,reading)
                    }
                    for((target,info) in result.deviceInfos){
                        if(!services.mapEnabled())break
                        repository.recordDeviceInfo(target.dogId,target.assignmentRevision,info)
                    }
                    profiles=repository.profiles(includeHidden=true)
                    when(result.status){
                        NetworkMapResult.Status.OK->mapNotice=if(result.refreshedCount>0)"Locations updated." else "No newer reports returned."
                        NetworkMapResult.Status.SIGN_IN_REQUIRED->{mapNeedsSignIn=true;mapNotice="Sign in to update locations."}
                        NetworkMapResult.Status.UNAVAILABLE->mapNotice="Tile Network unavailable. Showing cached reports."
                    }
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){mapNotice=friendly(e,"Tile Network unavailable. Showing cached reports.")}
            finally{mapBusy=false;refreshSelectedActivity()}
        }
    }
    internal fun openMap(dog:DogDisplay){
        val report=mapReport(dog)?:return
        if(!TileNetworkMaps.open(getApplication<Application>(),report))mapNotice="No maps application is available."
    }
    internal fun licenses():String=runCatching{
        getApplication<Application>().assets.open("THIRD_PARTY_LICENSES.txt").bufferedReader().use{it.readText()}
    }.getOrDefault("Licences unavailable.")
    private fun friendly(e:Exception,fallback:String)=(e as? OperationFailure)?.reason?:fallback
    override fun onCleared(){clearChoices();super.onCleared()}
}
