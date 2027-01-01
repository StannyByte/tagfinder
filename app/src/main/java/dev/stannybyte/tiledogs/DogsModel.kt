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
    val ringSound:RingSound=RingSound.FIND,
    val verifiedRingSounds:Set<RingSound> = emptySet(),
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
    private val diagnostics=services.diagnostics
    private var profiles by mutableStateOf(emptyList<DogProfile>())
    private var radioStates by mutableStateOf(emptyMap<String,RadioDogState>())
    internal val dogs:List<DogDisplay> get()=profiles.map{dog->
        val r=radioStates[dog.id]?.takeIf{it.assignmentRevision==dog.assignmentRevision}
        val liveSignal=when {
            r==null||!r.signalEvaluated -> false
            r.signalAt!=null -> dog.signalAt==null||r.signalAt>=dog.signalAt
            else -> (r.seenAt?:0L)>=(dog.seenAt?:0L) // actual newer advert without valid RSSI
        }
        val latestSeen=listOfNotNull(r?.seenAt,dog.seenAt).maxOrNull()
        DogDisplay(dog.id,dog.name,dog.assignmentRevision,dog.photoRevision,dog.battery,
            if(liveSignal)r?.rssi else dog.rssi,latestSeen,r?.phase?:ConnectionPhase.IDLE,
            r?.detail.orEmpty(),r?.mayBeRinging==true,r?.activeAction,r?.recoveryUntil,r?.ready==true,
            if(liveSignal)r?.signalAt else dog.signalAt,dog.ringSound,dog.verifiedRingSounds)
    }
    internal var accountChoices by mutableStateOf(emptyList<Pair<String,String>>())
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
    internal var soundPreview by mutableStateOf<SoundPreview?>(null)
        private set
    internal var activeAction by mutableStateOf<RingAction?>(null)
        private set
    internal var scanning by mutableStateOf(false)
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
        viewModelScope.launch { radio.soundPreview.collect{soundPreview=it} }
        viewModelScope.launch { radio.message.collect{ if(it.isNotBlank())message=it } }
        viewModelScope.launch {
            try {
                profiles=repository.profiles()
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
                    val excluded=repository.withOwnedCollars { rows->
                        rows.filter{it.dog.id!=replacement?.id}.map{it.grant.id}.toSet()
                    }
                    grants=all.filter{it.id !in excluded}.associateBy{java.util.UUID.randomUUID().toString()}
                    all.filter{it.id in excluded}.forEach{it.close()}
                    retained=true
                    accountChoices=grants.map{(selection,grant)->selection to grant.title}
                }finally{if(!retained)all.forEach{it.close()}}
                if(grants.isEmpty())message="No additional owned trackers are available on this account."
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
        val selected=ids.mapNotNull{grants[it]}
        if(selected.size!=ids.size||(target!=null&&selected.size!=1))return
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
                profiles=repository.profiles()
                clearChoices();replacement=null
                diagnostics.record(DiagnosticEvent(DiagnosticKind.AUTH,code="LOCAL_GRANTS_SAVED",matchedCount=ids.size))
                message=if(target==null)"Trackers added. Test Ring and Stop on each tracker before relying on it." else "Tracker replaced. Test the new tracker first."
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
    fun startPresence()=radio.startPresence()
    fun cancelScan()=radio.cancelPresence()
    fun scan(){if(!loading&&profiles.isNotEmpty()){ radio.resumeSafety();radio.discover() }}
    internal fun operate(dog:DogDisplay,action:RingAction){
        viewModelScope.launch {
            try {
                when(radio.request(dog.id,action,dog.assignmentRevision)){
                    RadioSubmission.ACCEPTED -> Unit
                    RadioSubmission.INSTALLER_ACTIVE -> message="Finish or cancel the app update before ringing."
                    RadioSubmission.BUSY -> message="Another command is in progress. Try again shortly."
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
            try{change();profiles=repository.profiles();services.refreshWidgets()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){message=friendly(e,"Couldn't save this change.")}
            finally{mutationBusy=false}
        }
    }
    internal fun rename(id:String,name:String)=mutateProfile{repository.rename(id,name)}
    internal fun setRingSound(dog:DogDisplay,sound:RingSound,heardAndSilent:Boolean=false)=mutateProfile{
        radio.setRingSound(dog.id,dog.assignmentRevision,sound,heardAndSilent)
    }
    internal fun testRingSound(dog:DogDisplay,sound:RingSound,physicalReady:Boolean){
        if(!physicalReady||!sound.builtInBeep)return
        viewModelScope.launch{
            try{
                when(radio.request(dog.id,RingAction.RING,dog.assignmentRevision,sound,physicalReady)){
                    RadioSubmission.ACCEPTED->Unit
                    RadioSubmission.INSTALLER_ACTIVE->message="Finish or cancel the app update first."
                    RadioSubmission.PERMISSION_REQUIRED->message="Allow Nearby Devices before testing."
                    RadioSubmission.STALE_ASSIGNMENT,RadioSubmission.NOT_FOUND->message="This tracker changed. Use its current card."
                    RadioSubmission.BUSY->message="Wait until this tracker is connected and ready, and all trackers are stopped. Tap Test again."
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){message=friendly(e,"Couldn't start the sound test. Try again.")}
        }
    }
    internal fun move(id:String,direction:Int)=mutateProfile{repository.move(id,direction)}
    internal fun reorder(ids:List<String>)=mutateProfile{repository.reorder(ids)}
    internal fun setPhoto(id:String,uri:Uri)=mutateProfile{repository.setPhoto(id,uri)}
    internal fun removePhoto(id:String)=mutateProfile{repository.removePhoto(id)}
    internal suspend fun loadPhoto(id:String):Bitmap?=repository.loadPhoto(id)
    internal fun remove(dog:DogDisplay)=mutateProfile{
        radio.mutateAssignments(dog.id){
            val current=repository.profiles().singleOrNull{it.id==dog.id}
            if(current?.assignmentRevision!=dog.assignmentRevision)throw OperationFailure("Tracker changed","STALE_ASSIGNMENT")
            repository.remove(dog.id)
        }
        // Hide any old visible report before waiting for network-cache cleanup.
        mapReports=mapReports-dog.id;mapRevisions=mapRevisions-dog.id
        profiles=repository.profiles()
        pruneMap()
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
    internal fun loadLocationHistory(dog: DogDisplay, email: String? = null, password: String? = null) {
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
                    services::mapEnabled, email, password)
                if (stillSelected(target) && mapEnabled) {
                    selectedMapHistory = selectedMapHistory.copy(vendor = result.snapshot)
                    when (result.status) {
                        TileHistoryResult.Status.OK -> historyNotice = if (result.snapshot?.points.isNullOrEmpty())
                            "No reports returned for the last 24 hours." else "Location history updated."
                        TileHistoryResult.Status.SIGN_IN_REQUIRED -> {
                            historyNeedsSignIn = true; historyNotice = "Sign in to load location history."
                        }
                        TileHistoryResult.Status.NOT_AVAILABLE -> historyNotice = "Tile didn't provide location history for this tracker or account."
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
            try{services.network.signOut(clearReports=true);mapEraseFailed=false;mapNotice="Map data removed."}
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
                    profiles=repository.profiles()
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
