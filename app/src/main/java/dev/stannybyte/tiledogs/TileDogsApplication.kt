package dev.stannybyte.tiledogs

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** App-owned graph: both widget and main activity call the same radio arbiter.
 * No background job starts a Ring or fetches network locations. */
internal class TileDogsApplication : Application(), DogWidgetRuntimeProvider {
    internal val services by lazy { AppServices(this) }
    override val dogWidgetRuntime: DogWidgetRuntime get() = services.widgets
}
internal class AppServices(private val app:Application) {
    val repository:DogRepository=DogRepository(SecureCollarStore(app),DogPhotoStore(app),
        onBatteryRecorded={target,reading->alerts.freshBattery(target,reading)})
    val diagnostics=RedactedDiagnostics(app)
    val ownerAccount=OwnerAccountClient(app)
    val network=TileNetworkClient(app)
    val ringtones=TileRingtoneClient(app)
    val sharing=TileSharingClient(app)
    private val preferences=app.getSharedPreferences("tile_dogs_ui",0)
    private val applicationScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var widgetRefresh:Job?=null
    private val mutableWidgetStates=MutableStateFlow<Map<String,WidgetCommandState>>(emptyMap())
    val updateHandoff=UpdateHandoffGate(AndroidUpdateHandoffPersistence(app),
        installedVersion={app.packageManager.getPackageInfo(app.packageName,
            PackageManager.PackageInfoFlags.of(0)).longVersionCode})
    val updateInstaller=UpdateInstaller(app,updateHandoff)
    val requiredPermissions=arrayOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
    fun permitted()=requiredPermissions.all{app.checkSelfPermission(it)==PackageManager.PERMISSION_GRANTED}
    val radio:DogRadioCoordinator=DogRadioCoordinator(repository,BluetoothTransport(app,onSoundCapability={ capability ->
        diagnostics.record(DiagnosticEvent(DiagnosticKind.COMMAND,action=RingAction.CHECK,
            code=capability.diagnosticCode))
    },onReadyControl={ code ->
        diagnostics.record(DiagnosticEvent(DiagnosticKind.COMMAND,action=RingAction.CHECK,code=code))
    }),diagnostics,RingSafetyJournal(app),
        permitted=::permitted,settings=::ringSettings,onStateChanged=::refreshWidgets,
        onAssignmentsChanged={alerts.assignmentsChanged()},warmEnabled=::warmConnections,
        updateHandoff=updateHandoff)
    val alerts:TrackerAlerts by lazy{TrackerAlerts(app,repository,radio,::permitted,::mapEnabled)}
    val phoneFind:PhoneFindController by lazy{PhoneFindController(app,radio,::permitted,updateHandoff)}
    fun warmConnections()=preferences.getBoolean("warm_connections",true)
    fun saveWarmConnections(enabled:Boolean){
        check(preferences.edit().putBoolean("warm_connections",enabled).commit())
    }
    fun ringSettings()=RingSettings(
        RingVolume.entries.firstOrNull{it.name==preferences.getString("ring_volume","HIGH")}?:RingVolume.HIGH,
        preferences.getInt("ring_seconds",15).coerceIn(3,30))
    fun saveRingSettings(config:RingSettings){
        preferences.edit().putString("ring_volume",config.volume.name)
            .putInt("ring_seconds",config.durationSeconds).apply()
    }
    fun mapEnabled()=preferences.getBoolean("network_map_enabled",false)
    fun mapRemember()=preferences.getBoolean("network_map_remember",false)
    fun saveMapPreferences(enabled:Boolean,remember:Boolean){
        check(preferences.edit().putBoolean("network_map_enabled",enabled)
            .putBoolean("network_map_remember",enabled&&remember).commit())
    }
    suspend fun networkTargets():List<NetworkMapTarget> =
        repository.withOwnedCollars { rows ->
            rows.mapNotNull{row->
                runCatching{NetworkMapTarget(row.dog.id,row.dog.assignmentRevision,row.grant.id.lowercase())}.getOrNull()
            }
        }
    fun refreshWidgets(){
        mutableWidgetStates.value=radio.states.value.mapValues{(_,s)->
            WidgetCommandState(s.phase,s.mayBeRinging,s.activeAction,s.detail)
        }
        widgetRefresh?.cancel()
        widgetRefresh=applicationScope.launch {
            // Coalesce rendered widget updates; state itself updates immediately.
            delay(100)
            runCatching{DogWidgets.refresh(app)}
        }
    }
    val widgets=object:DogWidgetRuntime{
        override suspend fun profiles()=repository.profiles()
        override val states:StateFlow<Map<String,WidgetCommandState>> = mutableWidgetStates.asStateFlow()
        override suspend fun request(dogId:String,action:RingAction,expectedAssignmentRevision:Long):WidgetSubmitResult{
            val result=try{radio.request(dogId,action,expectedAssignmentRevision)}
                catch(e:CancellationException){throw e}
                catch(_:Exception){RadioSubmission.BUSY}
            return WidgetSubmitResult.valueOf(result.name)
        }
        override fun requiredPermissions()=requiredPermissions.copyOf()
    }
}
