@file:Suppress("MissingPermission")
package dev.stannybyte.tiledogs

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.ParcelUuid
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal data class TrackerAlertView(val nearby:Boolean=false,val report:Boolean=false,
    val separation:Boolean=false,val nearbyStatus:String="",val separationStatus:String="",
    val battery:Boolean=false)
internal data class AlertScanBatch(val attempted:Set<ReadyAssignment>,val seen:Set<ReadyAssignment>)

private const val SCAN_ACTION="dev.stannybyte.tiledogs.ALERT_SCAN"
private const val EXPIRY_ACTION="dev.stannybyte.tiledogs.ALERT_EXPIRY"
private const val SEPARATION_STOP="dev.stannybyte.tiledogs.ALERT_STOP"
private val serviceUuid=ParcelUuid(UUID.fromString("0000feed-0000-1000-8000-00805f9b34fb"))

/** One filtered low-power OS pending-intent scan for explicitly armed local
 * alerts. No remote account fetch, GATT, tracker command, GPS or raw advert log.
 * Separation is a distinct bounded, visible foreground service session.
 */
internal class TrackerAlerts(
    context:Context,private val dogs:DogRepository,private val radio:DogRadioCoordinator,
    private val permitted:()->Boolean,private val mapEnabled:()->Boolean
){
    private val app=context.applicationContext
    private val nm=app.getSystemService(NotificationManager::class.java)
    private val bluetooth=app.getSystemService(BluetoothManager::class.java)
    private val vault=TrackerAlertVault(app)
    // No watch IDs or reports in this separate fail-closed health flag.
    private val safety=app.getSharedPreferences("tracker-alert-health",Context.MODE_PRIVATE)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val guard=Mutex()
    private var loaded=false
    private var registered=false
    private var foregroundSession=false
    private val watches=linkedMapOf<ReadyAssignment,TrackerAlertRecord>()
    private val separations=linkedMapOf<ReadyAssignment,SeparationProgress>()
    private var resolver:Pair<Set<ReadyAssignment>,OwnedAdvertisementResolver>?=null
    private val mutableViews=MutableStateFlow<Map<ReadyAssignment,TrackerAlertView>>(emptyMap())
    val views:StateFlow<Map<ReadyAssignment,TrackerAlertView>> = mutableViews.asStateFlow()
    init{
        app.registerReceiver(object:BroadcastReceiver(){
            override fun onReceive(context:Context?,intent:Intent?){
                if(intent?.action!=BluetoothAdapter.ACTION_STATE_CHANGED)return
                scope.launch{
                    runCatching{guard.withLock{
                        if(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE,BluetoothAdapter.ERROR)!=BluetoothAdapter.STATE_ON){
                            separations.replaceAll{_,s->TrackerAlertPolicy.lostContinuity(s)}
                            stopScan()
                        }else{prune();syncScan()}
                        render()
                    }}
                }
            }
        },IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),Context.RECEIVER_EXPORTED)
    }

    private fun eligible(profile:DogProfile)=profile.accountRole in setOf(AccountTrackerRole.OWNER,AccountTrackerRole.LEGACY)
    private fun eligible(row:EnrolledCollar)=row.grant.accountRole in setOf(AccountTrackerRole.OWNER,AccountTrackerRole.LEGACY)
    fun permission()=app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED&&
        nm?.areNotificationsEnabled()==true
    private fun bluetoothAvailable()=permitted()&&runCatching{bluetooth?.adapter?.isEnabled==true}.getOrDefault(false)
    private fun channels(){
        nm?.createNotificationChannel(NotificationChannel("tracker-alerts","Tracker alerts",NotificationManager.IMPORTANCE_DEFAULT))
        nm?.createNotificationChannel(NotificationChannel("tracker-watch","Nearby watch",NotificationManager.IMPORTANCE_LOW))
    }
    private fun canNotify()=permission()&&nm?.getNotificationChannel("tracker-alerts")?.importance!=NotificationManager.IMPORTANCE_NONE
    private suspend fun load(){
        if(loaded)return
        try{
            withContext(Dispatchers.IO){
                if(safety.getBoolean("blocked",false)){
                    vault.erase()
                    check(safety.edit().putBoolean("blocked",false).commit())
                    emptyList()
                }else vault.load()
            }.forEach{watches[it.target]=it}
        }catch(e:CancellationException){throw e}
        catch(_:Exception){
            watches.clear()
            withContext(Dispatchers.IO){
                safety.edit().putBoolean("blocked",true).commit()
                if(runCatching{vault.erase()}.isSuccess)safety.edit().putBoolean("blocked",false).commit()
            }
        }
        loaded=true
    }
    /** Persist removal BEFORE a one-shot alert, preventing replay on process
     * death. A failed encrypted commit disables the watches rather than retrying
     * an uncertain notification indefinitely. */
    private suspend fun save(){
        watches.entries.removeAll{it.value.empty}
        try{withContext(Dispatchers.IO){
            check(!safety.getBoolean("blocked",false))
            if(watches.isEmpty())vault.erase() else vault.save(watches.values.toList())
        }}
        catch(e:CancellationException){throw e}
        catch(_:Exception){
            watches.clear()
            withContext(Dispatchers.IO){
                safety.edit().putBoolean("blocked",true).commit()
                if(runCatching{vault.erase()}.isSuccess)safety.edit().putBoolean("blocked",false).commit()
            }
            stopScan();render()
            throw OperationFailure("Couldn't save alert preferences.","ALERT_STORAGE")
        }
        scheduleExpiry()
    }
    private suspend fun prune():Map<ReadyAssignment,DogProfile>{
        load()
        val current=dogs.profiles().filter(::eligible).associateBy{ReadyAssignment(it.id,it.assignmentRevision)}
        val now=System.currentTimeMillis()
        var changed=false
        for((id,w) in watches.toMap()){
            val next=w.copy(nearby=w.nearby?.takeIf{it.active(now)},report=w.report?.takeIf{it.active(now)&&mapEnabled()},
                battery=w.battery?.takeIf{state->current[id]?.let{state.matchesRole(it.accountRole)}==true})
            if(w.battery!=null&&next.battery==null)cancelBatteryNotice(id)
            if(id !in current||next.empty){watches.remove(id);changed=true}
            else if(next!=w){watches[id]=next;changed=true}
        }
        val elapsed=SystemClock.elapsedRealtime()
        separations.entries.removeAll{it.key !in current||!it.value.active(elapsed)}
        if(changed){resolver=null;save()}
        return current
    }
    private fun wanted():Set<ReadyAssignment> =
        watches.values.filter{it.nearby!=null}.map{it.target}.toSet()+if(foregroundSession)separations.keys else emptySet()
    private fun receiverIntent(action:String,flags:Int):PendingIntent?=PendingIntent.getBroadcast(app,
        if(action==SCAN_ACTION)401 else 402,Intent(app,TrackerAlertReceiver::class.java).setAction(action),flags)
    private fun scanPending(flags:Int)=receiverIntent(SCAN_ACTION,flags or PendingIntent.FLAG_MUTABLE)
    private fun stopScan(){
        scanPending(PendingIntent.FLAG_NO_CREATE)?.let{pi->
            runCatching{bluetooth?.adapter?.bluetoothLeScanner?.stopScan(pi)}
            pi.cancel()
        }
        registered=false;resolver=null
    }
    private fun syncScan(){
        if(wanted().isEmpty()||!bluetoothAvailable()||!canNotify()){
            if(registered||scanPending(PendingIntent.FLAG_NO_CREATE)!=null)stopScan()
            return
        }
        if(registered)return
        val scanner=bluetooth?.adapter?.bluetoothLeScanner?:return
        // Reconcile a pending registration surviving ordinary process death.
        // Force-stop cancels it on newer Android; no hidden restart service.
        scanPending(PendingIntent.FLAG_NO_CREATE)?.let{pi->runCatching{scanner.stopScan(pi)};pi.cancel()}
        val pi=scanPending(PendingIntent.FLAG_UPDATE_CURRENT)?:return
        val filters=listOf(ScanFilter.Builder().setServiceUuid(serviceUuid).build(),
            ScanFilter.Builder().setServiceData(serviceUuid,byteArrayOf()).build())
        val batching=runCatching{bluetooth?.adapter?.isOffloadedScanBatchingSupported==true}.getOrDefault(false)
        registered=TrackerAlertPolicy.nearbyScanReportDelays(batching).any{delay->
            val settings=ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES).setReportDelay(delay).build()
            runCatching{scanner.startScan(filters,settings,pi)==0}.getOrDefault(false)
        }
        if(!registered)pi.cancel()
    }
    private fun scheduleExpiry(){
        val alarm=app.getSystemService(AlarmManager::class.java)?:return
        val existing=receiverIntent(EXPIRY_ACTION,PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        existing?.let(alarm::cancel)
        val earliest=watches.values.flatMap{listOfNotNull(it.nearby?.expiresAt,it.report?.expiresAt)}.minOrNull()
        if(earliest!=null){
            val pi=receiverIntent(EXPIRY_ACTION,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)?:return
            // Non-wakeup, inexact cleanup only; no exact-alarm permission or polling.
            runCatching{alarm.set(AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime()+(earliest-System.currentTimeMillis()).coerceAtLeast(0L),pi)}
        }else existing?.cancel()
    }
    private fun render(){
        mutableViews.value=(watches.keys+separations.keys).associateWith{target->
            val w=watches[target];val s=separations[target]
            TrackerAlertView(w?.nearby!=null,w?.report!=null,s!=null,
                if(w?.nearby==null)""else if(registered)"Waiting for a fresh sighting (24h)" else "Paused · check Nearby and notification access",
                if(s==null)"" else when{
                    !foregroundSession->"Starting nearby watch…"
                    !registered||!bluetoothAvailable()||!canNotify()->"Paused · check Bluetooth and notifications"
                    s.lastSeen==null->"Waiting to see tracker"
                    s.notifiedAt!=null->"Not detected · waiting for return"
                    s.misses>0->"Checking nearby…"
                    else->"Watch active (up to 8h)"
                },w?.battery!=null)
        }
    }
    fun reconcile(){
        scope.launch{runCatching{guard.withLock{prune();channels();syncScan();scheduleExpiry();render()}}}
    }
    fun assignmentsChanged(){
        scope.launch{runCatching{guard.withLock{resolver=null;prune();syncScan();render()}}}
    }
    /** Hide revokes current assignment alerts and removes already displayed
     * notifications, including one-shot watches whose record was consumed.
     * The profile has already been committed hidden by the radio arbiter. */
    suspend fun forgetHiddenAssignment(target:ReadyAssignment)=withContext(Dispatchers.Main.immediate){
        guard.withLock{
            AlertKind.entries.forEach{kind->runCatching{nm?.cancel(notificationId(target,kind))}}
            resolver=null;prune();syncScan();render()
            if(separations.isEmpty()&&foregroundSession)app.stopService(Intent(app,NearbyWatchService::class.java))
        }
    }
    suspend fun clearReports()=withContext(Dispatchers.Main.immediate){guard.withLock{
        load();watches.replaceAll{_,w->w.copy(report=null)};save();syncScan();render()
    }}
    suspend fun set(target:ReadyAssignment,kind:AlertKind,enable:Boolean,baseline:Long=0)=withContext(Dispatchers.Main.immediate){
        guard.withLock{
            val current=prune()
            if(target !in current)throw OperationFailure("Tracker assignment changed.","STALE_ASSIGNMENT")
            channels()
            if(enable&&!canNotify())throw OperationFailure("Allow tracker notifications in Android settings.","NOTIFICATIONS_REQUIRED")
            if(enable&&kind!=AlertKind.REPORT&&kind!=AlertKind.BATTERY&&!bluetoothAvailable())
                throw OperationFailure("Allow Nearby devices and turn on Bluetooth.","PERMISSION_REQUIRED")
            val w=watches[target]?:TrackerAlertRecord(target)
            val now=System.currentTimeMillis()
            when(kind){
                AlertKind.NEARBY->{watches[target]=w.copy(nearby=if(enable)TrackerAlertPolicy.arm(now)else null);save()}
                AlertKind.REPORT->{
                    if(enable&&!mapEnabled())throw OperationFailure("Enable Map first to watch for a new report.","MAP_DISABLED")
                    watches[target]=w.copy(report=if(enable)TrackerAlertPolicy.arm(now,baseline)else null);save()
                }
                AlertKind.BATTERY->{
                    // Independent of BLE access and Map. Enabling never asks
                    // either transport for a reading or replays cached status.
                    val state=if(enable)w.battery?:BatteryAlertState(now,current.getValue(target).accountRole) else null
                    if(!enable)cancelBatteryNotice(target)
                    watches[target]=w.copy(battery=state);save()
                }
                AlertKind.SEPARATION->{
                    if(enable){
                        separations[target]=TrackerAlertPolicy.start(SystemClock.elapsedRealtime())
                        try{
                            if(!foregroundSession)app.startForegroundService(Intent(app,NearbyWatchService::class.java))
                        }catch(_:Exception){
                            separations.remove(target)
                            throw OperationFailure("Open Tag Finder and try starting the watch again.","WATCH_START_FAILED")
                        }
                    }else separations.remove(target)
                }
            }
            resolver=null;syncScan();render()
            if(enable&&kind==AlertKind.NEARBY&&!registered)
                throw OperationFailure("Nearby alert is paused. Try again with Bluetooth enabled.","SCAN_UNAVAILABLE")
            if(kind==AlertKind.SEPARATION&&separations.isEmpty())app.stopService(Intent(app,NearbyWatchService::class.java))
        }
    }
    /** This receiver only consumes real Android scan-intent results on the
     * explicitly scoped current owner assignments. No raw data retained. */
    suspend fun scanIntent(intent:Intent)=withContext(Dispatchers.Main.immediate){guard.withLock{
        val current=prune()
        if(intent.action==EXPIRY_ACTION){syncScan();render();return@withLock}
        if(intent.action!=SCAN_ACTION)return@withLock
        if(intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE,0)!=0){
            separations.replaceAll{_,s->TrackerAlertPolicy.lostContinuity(s)}
            stopScan();render();return@withLock
        }
        if(!bluetoothAvailable()||!canNotify()){syncScan();render();return@withLock}
        val wanted=wanted().intersect(current.keys)
        if(wanted.isEmpty()){syncScan();render();return@withLock}
        val results=intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,ScanResult::class.java).orEmpty()
        if(results.isEmpty())return@withLock
        val hits=dogs.withOwnedCollars{rows->
            val own=rows.filter{eligible(it)&&ReadyAssignment(it.dog.id,it.dog.assignmentRevision) in wanted}
            val byGrant=own.associate{it.grant.id to ReadyAssignment(it.dog.id,it.dog.assignmentRevision)}
            val match=resolver?.takeIf{it.first==wanted}?.second?:withContext(Dispatchers.Default){
                OwnedAdvertisementResolver(own.map{it.grant})
            }.also{resolver=wanted to it}
            val now=System.currentTimeMillis();val elapsed=SystemClock.elapsedRealtimeNanos()
            val out=mutableMapOf<ReadyAssignment,Long>()
            results.take(512).forEach{result->
                val at=TrackerAlertPolicy.observationWall(result.timestampNanos,elapsed,now)?:return@forEach
                val target=match.resolve(result.device.address,result.scanRecord?.getServiceData(serviceUuid))
                    ?.id?.let(byGrant::get)?:return@forEach
                out[target]=maxOf(out[target]?:0L,at)
            }
            out
        }
        val latest=dogs.profiles().filter(::eligible).associateBy{ReadyAssignment(it.id,it.assignmentRevision)}
        val wall=System.currentTimeMillis();val elapsed=SystemClock.elapsedRealtime()
        for((target,at) in hits){
            val profile=latest[target]?:continue
            separations[target]?.let{s->separations[target]=TrackerAlertPolicy.seen(s,elapsed-(wall-at),elapsed)}
            val record=watches[target]?:continue
            val arm=record.nearby?:continue
            if(canNotify()&&TrackerAlertPolicy.nearby(arm,at,wall)){
                watches[target]=record.copy(nearby=null);save()
                val verified=dogs.profiles().singleOrNull{eligible(it)&&it.id==target.dogId&&it.assignmentRevision==target.assignmentRevision}
                if(verified!=null&&bluetoothAvailable()&&canNotify())
                    notify(target,AlertKind.NEARBY,verified.name,"Seen nearby","Open Tag Finder to find it.")
            }
        }
        syncScan();render()
    }}
    /** Called only from an explicit foreground Map refresh with validated
     * fresh per-assignment report timestamps. Never initiates a network call. */
    suspend fun freshReports(reports:Map<ReadyAssignment,Long>)=withContext(Dispatchers.Main.immediate){guard.withLock{
        val current=prune()
        if(!mapEnabled()||!canNotify()){render();return@withLock}
        val now=System.currentTimeMillis()
        for((target,reportedAt) in reports){
            val profile=current[target]?:continue
            val watch=watches[target]?:continue
            if(watch.report?.let{TrackerAlertPolicy.report(it,reportedAt,now)}==true){
                watches[target]=watch.copy(report=null);save()
                val verified=dogs.profiles().singleOrNull{eligible(it)&&it.id==target.dogId&&it.assignmentRevision==target.assignmentRevision}
                if(verified!=null&&mapEnabled()&&canNotify())
                    notify(target,AlertKind.REPORT,verified.name,"New location report","Open Map to view the last reported position.")
            }
        }
        render()
    }}
    /** Called after an accepted repository battery write from existing
     * authorised use only. No startup/cache replay, network, scan or ring. */
    suspend fun freshBattery(target:ReadyAssignment,reading:BatteryReading)=withContext(Dispatchers.Main.immediate){guard.withLock{
        val current=prune()
        val profile=current[target]?:return@withLock
        val watch=watches[target]?:return@withLock
        val state=watch.battery?:return@withLock
        // A concurrent newer write or replacement invalidates this callback.
        if(profile.battery!=reading||
            (reading.source==BatterySource.OWNER_ACCOUNT&&!mapEnabled()))return@withLock
        channels()
        val transition=BatteryAlertPolicy.observe(state,profile.accountRole,reading,System.currentTimeMillis(),canNotify())
        if(transition.next==state)return@withLock
        watches[target]=watch.copy(battery=transition.next)
        // Durable latch before dispatch: an interrupted write or restart must
        // not reissue an uncertain notification for the same low episode.
        save()
        if(state.notifiedSource!=null&&transition.next.notifiedSource==null)cancelBatteryNotice(target)
        if(transition.notify){
            val verified=dogs.profiles().singleOrNull{
                eligible(it)&&it.id==target.dogId&&it.assignmentRevision==target.assignmentRevision&&
                    state.matchesRole(it.accountRole)&&it.battery==reading
            }
            val age=System.currentTimeMillis()-reading.observedAt
            if(verified!=null&&age in 0L..BatteryAlertPolicy.MAX_OBSERVATION_AGE_MS&&canNotify()&&
                (reading.source!=BatterySource.OWNER_ACCOUNT||mapEnabled())){
                val title=if(reading.status==BatteryStatus.DEAD)"Battery reported dead" else "Battery low"
                val text=if(reading.source==BatterySource.OWNER_ACCOUNT)
                    "Tile account reported this battery status. Open Tag Finder to view."
                    else "Battery level is ${reading.percent}%. Open Tag Finder to view."
                notify(target,AlertKind.BATTERY,verified.name,title,text)
            }
        }
        render()
    }}
    suspend fun runSeparationSession():Unit=withContext(Dispatchers.Main.immediate){
        guard.withLock{foregroundSession=true;prune();syncScan();render()}
        try{
            while(currentCoroutineContext().isActive){
                delay(30_000L)
                val candidates=guard.withLock{
                    prune()
                    if(separations.isEmpty())return@withContext
                    syncScan()
                    val now=SystemClock.elapsedRealtime()
                    val states=radio.states.value
                    for((id,s) in separations.toMap()){
                        val state=states[id.dogId]?.takeIf{it.assignmentRevision==id.assignmentRevision}
                        val held=state?.ready==true||state?.activeAction!=null||state?.mayBeRinging==true
                        val positive=state?.seenAt?.let{System.currentTimeMillis()-it}
                            ?.takeIf{it in 0L..TrackerAlertPolicy.MAX_BATCH_AGE_MS}
                        separations[id]=when{
                            !registered||!bluetoothAvailable()||!canNotify()->TrackerAlertPolicy.lostContinuity(s)
                            state?.ready==true->TrackerAlertPolicy.seen(s,now,now)
                            positive!=null->TrackerAlertPolicy.seen(s,now-positive,now)
                            held->TrackerAlertPolicy.unknown(s)
                            else->s
                        }
                    }
                    render()
                    if(!registered||!bluetoothAvailable()||!canNotify()) emptySet()
                    else separations.filter{(id,s)->
                        val state=states[id.dogId]?.takeIf{it.assignmentRevision==id.assignmentRevision}
                        state?.ready!=true&&state?.activeAction==null&&state?.mayBeRinging!=true&&
                            TrackerAlertPolicy.suspect(s,now)
                    }.keys.toSet()
                }
                if(candidates.isEmpty())continue
                // An actual, bounded scan via the shared radio arbiter. A Ring
                // or Stop cancels this job; a blocked/cancelled scan is unknown.
                val batch=radio.scanAlerts(candidates)
                guard.withLock{
                    val current=prune();val now=SystemClock.elapsedRealtime()
                    for(id in candidates){
                        val s=separations[id]?:continue
                        val profile=current[id]?:continue
                        val state=radio.states.value[id.dogId]?.takeIf{it.assignmentRevision==id.assignmentRevision}
                        if(batch==null||id !in batch.attempted||!registered||!bluetoothAvailable()||!canNotify()||
                            state?.ready==true||state?.activeAction!=null||state?.mayBeRinging==true){
                            separations[id]=TrackerAlertPolicy.unknown(s);continue
                        }
                        if(id in batch.seen){separations[id]=TrackerAlertPolicy.seen(s,now,now);continue}
                        val transition=TrackerAlertPolicy.healthyMiss(s,now)
                        separations[id]=transition.next
                        if(transition.notify)notify(id,AlertKind.SEPARATION,profile.name,"Not detected nearby","Bluetooth range and radio conditions can affect this alert.")
                    }
                    render()
                }
            }
        }finally{
            withContext(NonCancellable){guard.withLock{foregroundSession=false;separations.clear();syncScan();render()}}
        }
    }
    private fun appIntent()=PendingIntent.getActivity(app,403,Intent(app,MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun notificationId(target:ReadyAssignment,kind:AlertKind)=(target.hashCode()*31+kind.ordinal) and 0x7fffffff
    private fun cancelBatteryNotice(target:ReadyAssignment){runCatching{nm?.cancel(notificationId(target,AlertKind.BATTERY))}}
    private fun notify(target:ReadyAssignment,kind:AlertKind,name:String,title:String,text:String){
        if(!canNotify())return
        val generic=Notification.Builder(app,"tracker-alerts").setSmallIcon(R.drawable.ic_alert)
            .setContentTitle("Tag Finder alert").setContentText("Open Tag Finder to view.").build()
        val note=Notification.Builder(app,"tracker-alerts").setSmallIcon(R.drawable.ic_alert)
            .setContentTitle("$name · $title").setContentText(text).setContentIntent(appIntent())
            .setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(generic).build()
        nm?.notify(notificationId(target,kind),note)
    }
    fun serviceFailed(){
        scope.launch{guard.withLock{foregroundSession=false;separations.clear();syncScan();render()}}
    }
    fun ongoingNotification():Notification{
        channels()
        val stop=PendingIntent.getService(app,404,Intent(app,NearbyWatchService::class.java).setAction(SEPARATION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(app,"tracker-watch").setSmallIcon(R.drawable.ic_alert)
            .setContentTitle("Nearby watch active").setContentText("Watching while Bluetooth and alerts are available · up to 8 hours")
            .setContentIntent(appIntent()).setOngoing(true)
            .addAction(Notification.Action.Builder(null,"Stop watch",stop).build()).build()
    }
}
internal class TrackerAlertReceiver:BroadcastReceiver(){
    override fun onReceive(context:Context,intent:Intent){
        if(intent.action!=SCAN_ACTION&&intent.action!=EXPIRY_ACTION)return
        val pending=goAsync()
        CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate).launch{
            try{withTimeoutOrNull(8_000L){(context.applicationContext as TileDogsApplication).services.alerts.scanIntent(intent)}}
            catch(_:Exception){}
            finally{pending.finish()}
        }
    }
}
internal class NearbyWatchService:Service(){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var monitor:Job?=null
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        if(intent?.action==SEPARATION_STOP){stopSelf();return START_NOT_STICKY}
        val alerts=(application as TileDogsApplication).services.alerts
        try{startForeground(405,alerts.ongoingNotification(),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)}
        catch(_:Exception){alerts.serviceFailed();stopSelf();return START_NOT_STICKY}
        if(monitor?.isActive!=true)monitor=scope.launch{
            try{alerts.runSeparationSession()}finally{stopSelf()}
        }
        return START_NOT_STICKY
    }
    override fun onDestroy(){monitor?.cancel();scope.cancel();super.onDestroy()}
}
