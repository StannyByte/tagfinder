@file:Suppress("MissingPermission")
package dev.stannybyte.tiledogs

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object PhoneFindNotifications {
    const val CHANNEL="phone-find"
    const val ID=406
    const val ACTION_START="dev.stannybyte.tiledogs.PHONE_FIND_START"
    const val ACTION_STOP="dev.stannybyte.tiledogs.PHONE_FIND_STOP"
    fun ensureChannel(app:Application){
        app.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL,"Phone find",NotificationManager.IMPORTANCE_LOW))
    }
    fun notification(app:Application,status:String):Notification{
        ensureChannel(app)
        val stop=PendingIntent.getService(app,407,Intent(app,PhoneFindService::class.java)
            .setAction(ACTION_STOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open=PendingIntent.getActivity(app,408,Intent(app,MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text=status.ifBlank{"Listening for a verified double press · up to 10 min"}
        return Notification.Builder(app,CHANNEL).setSmallIcon(R.drawable.ic_alert)
            .setContentTitle("Phone find active").setContentText(text)
            .setContentIntent(open).setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(null,"Stop",stop).build()).build()
    }
}

/** Coordinates one explicit, visible, bounded phone-find service session.
 * All state is process-local: no preference, boot receiver or restart. */
internal class PhoneFindController(
    private val app:Application,
    private val radio:DogRadioCoordinator,
    private val permitted:()->Boolean,
    private val updateHandoff:UpdateHandoffGate,
    private val now:()->Long={SystemClock.elapsedRealtime()},
    private val api:Int=Build.VERSION.SDK_INT,
){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val policy=PhoneFindSessionPolicy(now)
    private val mutableState=MutableStateFlow(PhoneFindView())
    val state:StateFlow<PhoneFindView> = mutableState.asStateFlow()
    private val nm=app.getSystemService(NotificationManager::class.java)
    private val bluetooth=app.getSystemService(BluetoothManager::class.java)
    private var toneJob:Job?=null
    private var tonePlayer:ToneGenerator?=null
    private var ending=false
    private var startedFromVisible=false
    private var serviceForeground=false

    init{
        app.registerReceiver(object:BroadcastReceiver(){
            override fun onReceive(context:Context?,intent:Intent?){
                if(intent?.action!=BluetoothAdapter.ACTION_STATE_CHANGED)return
                if(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE,BluetoothAdapter.ERROR)!=BluetoothAdapter.STATE_ON)
                    failClosed("BLUETOOTH_OFF")
            }
        },IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),Context.RECEIVER_EXPORTED)
    }

    private fun notificationsAllowed():Boolean{
        PhoneFindNotifications.ensureChannel(app)
        return app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED&&
            nm?.areNotificationsEnabled()==true&&
            nm?.getNotificationChannel(PhoneFindNotifications.CHANNEL)?.importance!=NotificationManager.IMPORTANCE_NONE
    }
    private fun bluetoothEnabled()=runCatching{bluetooth?.adapter?.isEnabled==true}.getOrDefault(false)
    private fun audibleNow():Boolean{
        val audio=app.getSystemService(AudioManager::class.java)
        return PhoneFindPolicy.audible(audio?.ringerMode==AudioManager.RINGER_MODE_NORMAL,
            audio?.getStreamVolume(AudioManager.STREAM_NOTIFICATION)?:0,
            nm?.currentInterruptionFilter==NotificationManager.INTERRUPTION_FILTER_ALL)
    }
    private fun audioAllowed()=PhoneFindPolicy.audioAllowed(api,startedFromVisible,serviceForeground)
    private fun healthFailure():String?=when{
        !permitted()->"PERMISSION_REVOKED"
        !notificationsAllowed()->"NOTIFICATIONS_REVOKED"
        !bluetoothEnabled()->"BLUETOOTH_OFF"
        updateHandoff.blocksNewSound()->"UPDATE_HANDOFF"
        !radio.isPhoneFindActive()->"SESSION_LOST"
        else->null
    }

    suspend fun start(target:ReadyAssignment,legacyConfirmed:Boolean,actionConfirmed:Boolean):Boolean=
        withContext(Dispatchers.Main.immediate){
            if(policy.active||radio.isPhoneFindActive())
                throw OperationFailure("Finish the current phone find session first.","PHONE_FIND_ACTIVE")
            if(!legacyConfirmed||!actionConfirmed)
                throw OperationFailure("Confirm both compatibility statements first.","PHONE_FIND_CONFIRMATION")
            if(!permitted())throw OperationFailure("Allow Nearby devices for phone find.","PERMISSION_REQUIRED")
            if(!bluetoothEnabled())throw OperationFailure("Turn Bluetooth on to start phone find.","BT_OFF")
            if(!notificationsAllowed())
                throw OperationFailure("Allow notifications for the visible phone find session.","NOTIFICATIONS_REQUIRED")
            if(updateHandoff.blocksNewSound())
                throw OperationFailure("Finish or cancel the app update first.","INSTALLER_ACTIVE")
            if(!policy.begin(target))throw OperationFailure("Phone find is already active.","PHONE_FIND_ACTIVE")
            ending=false;startedFromVisible=false;serviceForeground=false
            val started=try{
                radio.beginPhoneFindSession(target,legacyConfirmed,actionConfirmed,
                    onVerifiedDoublePress={assignment->handleVerifiedEvent(assignment)},
                    onEnded={reason->handleCoordinatorEnded(reason)})
            }catch(e:CancellationException){policy.stop("CANCELLED");throw e}
            catch(_:Exception){false}
            if(!started){
                policy.stop("UNAVAILABLE")
                mutableState.value=PhoneFindView(false,"Stop other tracker commands and keep the app open to start.",target)
                throw OperationFailure("Stop other tracker commands and keep the app open to start.","PHONE_FIND_UNAVAILABLE")
            }
            startedFromVisible=true
            mutableState.value=PhoneFindView(true,"Waiting for an owner-authenticated connection…",target,false)
            try{
                app.startForegroundService(Intent(app,PhoneFindService::class.java)
                    .setAction(PhoneFindNotifications.ACTION_START))
            }catch(_:Exception){
                policy.stop("START_FAILED")
                startedFromVisible=false
                mutableState.value=PhoneFindView(false,"Couldn't start the phone find service.",target)
                runCatching{radio.endPhoneFindSession("START_FAILED",notify=false)}
                throw OperationFailure("Couldn't start the phone find service. Keep the app open and try again.","PHONE_FIND_START_FAILED")
            }
            true
        }

    private fun handleVerifiedEvent(assignment:ReadyAssignment){
        if(ending||!policy.active||policy.assignment!=assignment)return
        healthFailure()?.let{failClosed(it);return}
        when(policy.acceptEvent(assignment)){
            PhoneFindEventDecision.IGNORED->Unit
            PhoneFindEventDecision.STOP_TONE_AND_SESSION->{
                stopTone()
                endSession("SECOND_PRESS","Stopped by tracker button.")
            }
            PhoneFindEventDecision.PLAY_TONE->{
                if(!audibleNow()){
                    endSession("MUTED","Verified double press received. Phone sound is muted or Do Not Disturb is on.")
                    return
                }
                if(!audioAllowed()){
                    endSession("AUDIO_GATE","Verified double press received. Screen-off phone tone is not allowed in this state.")
                    return
                }
                startTone()
            }
        }
    }

    private fun startTone(){
        stopTone()
        val player=runCatching{ToneGenerator(AudioManager.STREAM_NOTIFICATION,45)}.getOrNull()
        if(player==null){
            endSession("TONE_UNAVAILABLE","Verified double press received. Phone tone unavailable.")
            return
        }
        tonePlayer=player
        mutableState.value=mutableState.value.copy(status="Verified double press received · phone tone playing.")
        toneJob=scope.launch{
            var outcome:Pair<String,String>?=null
            try{
                for(i in 0 until PhoneFindPolicy.TONE_BEEPS){
                    if(ending||!policy.toneActive)break
                    if(!audibleNow()||!audioAllowed()){
                        outcome="AUDIO_UNAVAILABLE" to "Phone tone stopped because sound or Do Not Disturb changed."
                        break
                    }
                    if(!player.startTone(ToneGenerator.TONE_PROP_BEEP,PhoneFindPolicy.TONE_BEEP_MS.toInt())){
                        outcome="TONE_UNAVAILABLE" to "Verified double press received. Phone tone unavailable."
                        break
                    }
                    delay(PhoneFindPolicy.TONE_BEEP_MS)
                    if(ending||!policy.toneActive)break
                    delay((PhoneFindPolicy.TONE_SPACING_MS-PhoneFindPolicy.TONE_BEEP_MS).coerceAtLeast(0L))
                }
                if(outcome==null&&!ending&&policy.toneActive)outcome="TONE_FINISHED" to "Phone tone finished."
            }catch(e:CancellationException){throw e}
            finally{
                if(tonePlayer===player){
                    tonePlayer=null
                    runCatching{player.stopTone()}
                    runCatching{player.release()}
                }
            }
            outcome?.let{(reason,status)->if(!ending)scope.launch{endSession(reason,status)}}
        }
    }
    private fun stopTone(){
        val player=tonePlayer
        tonePlayer=null
        toneJob?.cancel();toneJob=null
        if(player!=null){
            runCatching{player.stopTone()}
            runCatching{player.release()}
        }
    }

    /** Service tick: timeout, permission/notification/BT/installer checks and
     * existing bounded ready-link maintenance. Never scans while a command owns
     * the radio because DogRadioCoordinator.discover enforces that admission. */
    fun tick(){
        if(!policy.active||ending)return
        val failure=healthFailure()
        if(failure!=null){failClosed(failure);return}
        val expired=policy.expiredAt()
        if(expired!=null){endSession(expired,statusFor(expired));return}
        if(policy.toneActive&&(!audibleNow()||!audioAllowed())){
            endSession("AUDIO_UNAVAILABLE","Phone tone stopped because sound or Do Not Disturb changed.")
            return
        }
        radio.discover()
        if(ending||!policy.active)return
        val connected=radio.isPhoneFindReady()
        val status=when{
            policy.toneActive->"Verified double press received · phone tone playing."
            connected->"Connected · ready — double-press the chosen tracker."
            else->"Waiting for tracker connection…"
        }
        if(mutableState.value.status!=status||mutableState.value.connected!=connected)
            mutableState.value=mutableState.value.copy(status=status,connected=connected)
    }

    private fun failClosed(reason:String){
        if(!policy.active||ending)return
        endSession(reason,statusFor(reason))
    }
    private fun endSession(reason:String,status:String){
        if(ending)return
        ending=true
        val target=policy.assignment
        stopTone()
        policy.stop(reason)
        startedFromVisible=false;serviceForeground=false
        mutableState.value=PhoneFindView(false,status,target,false)
        scope.launch{runCatching{radio.endPhoneFindSession(reason,notify=false)}}
        runCatching{app.stopService(Intent(app,PhoneFindService::class.java))}
    }
    /** Coordinator already cleared its own session; stop tone/service without
     * re-entering its admission mutex. */
    private fun handleCoordinatorEnded(reason:String){
        if(ending)return
        ending=true
        val target=policy.assignment
        stopTone()
        policy.stop(reason)
        startedFromVisible=false;serviceForeground=false
        mutableState.value=PhoneFindView(false,statusFor(reason),target,false)
        runCatching{app.stopService(Intent(app,PhoneFindService::class.java))}
    }
    fun stopByUser(){
        if(!policy.active||ending)return
        endSession("USER_STOP","Stopped.")
    }
    fun isActive():Boolean=policy.active&&!ending
    fun notificationStatus():String=mutableState.value.status.ifBlank{"Listening for a verified double press · up to 10 min"}
    fun onServiceStarted():Boolean{
        if(!policy.active||ending){serviceForeground=false;return false}
        serviceForeground=true
        return true
    }
    fun onServiceStartFailed(){
        if(ending)return
        ending=true
        val target=policy.assignment
        stopTone()
        policy.stop("SERVICE_FAILED")
        startedFromVisible=false;serviceForeground=false
        mutableState.value=PhoneFindView(false,statusFor("SERVICE_FAILED"),target)
        scope.launch{runCatching{radio.endPhoneFindSession("SERVICE_FAILED",notify=false)}}
    }
    fun onServiceDestroyed(){
        serviceForeground=false
        if(!policy.active||ending)return
        ending=true
        val target=policy.assignment
        stopTone()
        policy.stop("SERVICE_STOPPED")
        startedFromVisible=false
        mutableState.value=PhoneFindView(false,statusFor("SERVICE_STOPPED"),target)
        scope.launch{runCatching{radio.endPhoneFindSession("SERVICE_STOPPED",notify=false)}}
    }

    private fun statusFor(reason:String):String=when(reason){
        "SESSION_TIMEOUT"->"Phone find session timed out."
        "TONE_FINISHED"->"Phone tone finished."
        "SECOND_PRESS"->"Stopped by tracker button."
        "USER_STOP"->"Stopped."
        "UPDATE_HANDOFF"->"Stopped because an app update is pending."
        "COMMAND"->"Stopped because another tracker command started."
        "ASSIGNMENT_CHANGED"->"Stopped because the tracker assignment changed."
        "AUTH_LOST"->"Stopped because the authenticated tracker link was lost."
        "PERMISSION_REVOKED"->"Stopped because Nearby devices permission was removed."
        "NOTIFICATIONS_REVOKED"->"Stopped because notifications were disabled."
        "BLUETOOTH_OFF"->"Stopped because Bluetooth was turned off."
        "SERVICE_STOPPED"->"Phone find service stopped."
        "SERVICE_FAILED"->"Couldn't start the phone find service."
        "MUTED"->"Verified double press received. Phone sound is muted or Do Not Disturb is on."
        "AUDIO_GATE"->"Verified double press received. Screen-off phone tone is not allowed in this state."
        "AUDIO_UNAVAILABLE"->"Phone tone stopped because sound or Do Not Disturb changed."
        "TONE_UNAVAILABLE"->"Verified double press received. Phone tone unavailable."
        else->reason
    }
}

internal class PhoneFindService:Service(){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var monitor:Job?=null
    private fun controller()=(application as TileDogsApplication).services.phoneFind
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        val controller=controller()
        if(intent?.action==PhoneFindNotifications.ACTION_STOP){
            controller.stopByUser();stopSelf();return START_NOT_STICKY
        }
        if(intent?.action!=PhoneFindNotifications.ACTION_START){stopSelf();return START_NOT_STICKY}
        PhoneFindNotifications.ensureChannel(application)
        try{
            startForeground(PhoneFindNotifications.ID,
                PhoneFindNotifications.notification(application,controller.notificationStatus()),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        }catch(_:Exception){
            controller.onServiceStartFailed();stopSelf();return START_NOT_STICKY
        }
        if(!controller.onServiceStarted()){stopSelf();return START_NOT_STICKY}
        if(monitor?.isActive!=true)monitor=scope.launch{
            while(isActive){
                delay(1_000L)
                controller.tick()
                if(!controller.isActive()){stopSelf();break}
                runCatching{
                    getSystemService(NotificationManager::class.java)?.notify(PhoneFindNotifications.ID,
                        PhoneFindNotifications.notification(application,controller.notificationStatus()))
                }
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy(){
        monitor?.cancel();scope.cancel()
        runCatching{stopForeground(STOP_FOREGROUND_REMOVE)}
        controller().onServiceDestroyed()
        super.onDestroy()
    }
}
