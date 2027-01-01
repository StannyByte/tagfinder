package dev.stannybyte.tiledogs

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

internal enum class InstallPhase { IDLE, STAGING, WAITING, CONFIRMATION, RECOVERY, FINISHED, FAILED }
internal data class InstallEvent(val phase:InstallPhase,val notice:String="")

/** OS-managed single-package installation. The source file is never shared,
 * and the package manager owns the staged copy. Explicit user confirmation
 * is required; no forced installation, silent request or replay after death. */
internal class UpdateInstaller(context:Context,private val gate:UpdateHandoffGate) {
    private val app=context.applicationContext
    private val installer get()=app.packageManager.packageInstaller
    private val cache=UpdateCache(app)
    private val mutex=Mutex()
    private val mutableEvent=MutableStateFlow(InstallEvent(InstallPhase.IDLE))
    val event:StateFlow<InstallEvent> = mutableEvent.asStateFlow()
    private var confirmation:Pair<UpdateHandoff,Intent>?=null

    /** First Activity after process death. A missing owned OS session cannot
     * later install; a remaining session retains the Ring barrier until the
     * system returns a terminal result or confirms its abandonment. */
    suspend fun reconcile():Boolean=withContext(Dispatchers.IO){
        mutex.withLock {
            try{
                val row=gate.current()
                if(row==null){
                    cache.clear()
                    // A previous crash before binding can leave an uncommitted
                    // own session. It was never allowed to commit without a lease.
                    if(app.packageManager.canRequestPackageInstalls())cleanupUnbound()
                    return@withLock true
                }
                if(gate.installed(row)){
                    cache.clear()
                    gate.release(row.token)
                    mutableEvent.value=InstallEvent(InstallPhase.FINISHED,"Update installed.")
                    return@withLock true
                }
                val id=row.sessionId
                if(id==null||installer.getSessionInfo(id)==null){
                    cleanupUnbound()
                    cache.clear()
                    gate.release(row.token)
                    mutableEvent.value=InstallEvent(InstallPhase.FAILED,"Previous update did not finish.")
                    return@withLock true
                }
                cache.clear()
                // In-memory system confirmation is intentionally not serialized
                // or reconstructed; recover by cancelling the exact session.
                if(mutableEvent.value.phase==InstallPhase.IDLE)
                    mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"A previous Android installation is pending.")
                false
            }catch(_:Exception){
                mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"Couldn't verify the previous installation. Try cancelling it first.")
                false
            }
        }
    }

    private fun cleanupUnbound(){
        // This app is not a generic installer. Never abandon another app's or
        // committed session; no need to query any unrelated package.
        for(session in installer.mySessions){
            if(session.appPackageName==app.packageName&&!session.isCommitted)
                installer.abandonSession(session.sessionId)
        }
    }

    suspend fun stageAndCommit(row:UpdateHandoff,offer:UpdateOffer,file:File)=withContext(Dispatchers.IO){
        mutex.withLock {
            var sessionId:Int?=null
            try{
                check(gate.current()==row&&row.sessionId==null&&row.versionCode==offer.versionCode)
                if(!app.packageManager.canRequestPackageInstalls())throw UpdateFailure()
                mutableEvent.value=InstallEvent(InstallPhase.STAGING,"Preparing Android installation…")
                val params=PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply{
                    setAppPackageName(app.packageName)
                    setSize(offer.asset.size)
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
                // Binding is durable before staging/commit, with no
                // cancellation window between a session ID and the record.
                val bound=withContext(NonCancellable){
                    val id=installer.createSession(params)
                    sessionId=id
                    gate.bind(row.token,id)
                }
                val id=requireNotNull(sessionId)
                installer.openSession(id).use{session->
                    session.openWrite("base.apk",0,offer.asset.size).use{out->
                        verifyInstallerBytes(file,offer,out)
                        session.fsync(out)
                    }
                    currentCoroutineContext().ensureActive()
                    if(!app.packageManager.canRequestPackageInstalls())throw UpdateFailure()
                    // Explicit private receiver + unguessable per-session data;
                    // mutable is required by PackageInstaller for API 35+.
                    val result=Intent(app,UpdateInstallReceiver::class.java).apply{
                        action=UPDATE_INSTALL_RESULT
                        data=Uri.parse("tagfinder-update://result/$id/${bound.token}")
                    }
                    val pending=PendingIntent.getBroadcast(app,id,result,
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
                    mutableEvent.value=InstallEvent(InstallPhase.WAITING,"Waiting for Android installation…")
                    session.commit(pending.intentSender)
                }
                // Once the session owns the staged bytes, the original APK
                // is unnecessary even if this process is killed by upgrading.
                cache.clear()
            }catch(e:CancellationException){
                withContext(NonCancellable){cancelLocked(row.token,sessionId)}
                throw e
            }catch(_:Exception){
                cancelLocked(row.token,sessionId)
            }
        }
    }

    /** Never start a system activity from a background receiver. The actual
     * user taps Continue while the app is visible. No serialized/replayed
     * system Intent survives process death. */
    suspend fun takeConfirmation():Intent?=mutex.withLock{
        val (row,intent)=confirmation?:return@withLock null
        if(row.sessionId==null||!gate.matches(row.token,row.sessionId))return@withLock null
        confirmation=null
        mutableEvent.value=InstallEvent(InstallPhase.WAITING,"Confirm the update in Android.")
        intent
    }

    suspend fun confirmationFailed()=mutex.withLock{
        mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"Android's installer couldn't open. Cancel and try again.")
    }

    suspend fun cancel()=withContext(Dispatchers.IO){
        mutex.withLock{
            val row=try{gate.current()}catch(_:Exception){
                mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"Couldn't read the previous installation state.")
                return@withLock
            }
            if(row==null){
                cache.clear()
                mutableEvent.value=InstallEvent(InstallPhase.FAILED,"Temporary installer removed.")
            }else cancelLocked(row.token,row.sessionId)
        }
    }
    private fun cancelLocked(token:String,id:Int?){
        confirmation=null
        try{
            if(gate.current()?.token!=token)return
            if(id!=null&&installer.getSessionInfo(id)!=null)installer.abandonSession(id)
            if(id!=null&&installer.getSessionInfo(id)!=null){
                mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"Android hasn't released the installer yet. Try again.")
                return
            }
            cleanupUnbound()
            cache.clear()
            gate.release(token)
            mutableEvent.value=InstallEvent(InstallPhase.FAILED,"Update cancelled. Temporary installer removed.")
        }catch(_:Exception){
            // A committed installation may be finishing and not abandonable.
            // Never release the Ring barrier merely because cancellation failed.
            mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"Couldn't cancel the Android installation. Try again after it closes.")
        }
    }

    suspend fun receive(callback:Intent)=withContext(Dispatchers.IO){
        mutex.withLock {
            if(callback.action!=UPDATE_INSTALL_RESULT)return@withLock
            val data=callback.data?:return@withLock
            if(data.scheme!="tagfinder-update"||data.host!="result"||data.pathSegments.size!=2)return@withLock
            val id=data.pathSegments[0].toIntOrNull()?:return@withLock
            val token=data.pathSegments[1]
            if(callback.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-1)!=id||
                !runCatching{gate.matches(token,id)}.getOrDefault(false))return@withLock
            val row=gate.current()?:return@withLock
            val status=callback.getIntExtra(PackageInstaller.EXTRA_STATUS,Int.MIN_VALUE)
            when{
                status==PackageInstaller.STATUS_PENDING_USER_ACTION->{
                    val prompt=callback.getParcelableExtra(Intent.EXTRA_INTENT,Intent::class.java)
                    if(prompt==null){
                        mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"Android didn't provide its confirmation prompt.")
                    }else{
                        // Only package-installer-generated intent received
                        // via exact own private PendingIntent and session.
                        confirmation=row to prompt
                        mutableEvent.value=InstallEvent(InstallPhase.CONFIRMATION,"Android is ready to ask for confirmation.")
                    }
                }
                status==PackageInstaller.STATUS_SUCCESS || status>=PackageInstaller.STATUS_FAILURE ->{
                    confirmation=null
                    try{
                        cache.clear()
                        gate.release(token)
                        mutableEvent.value=if(status==PackageInstaller.STATUS_SUCCESS)
                            InstallEvent(InstallPhase.FINISHED,"Update installed.")
                        else InstallEvent(InstallPhase.FAILED,"Update wasn't installed. Temporary installer removed.")
                    }catch(_:Exception){
                        mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"Couldn't confirm installer cleanup.")
                    }
                }
                else->mutableEvent.value=InstallEvent(InstallPhase.RECOVERY,"Android installation status is unclear. Cancel or try again.")
            }
        }
    }
    companion object { const val UPDATE_INSTALL_RESULT="dev.stannybyte.tiledogs.UPDATE_INSTALL_RESULT" }
}

/** Not exported. The only reachable external send capability is the system
 * PendingIntent for this exact session. No raw status/error extras logged. */
class UpdateInstallReceiver:BroadcastReceiver(){
    override fun onReceive(context:Context,intent:Intent){
        val owner=context.applicationContext as? TileDogsApplication?:return
        val pending=goAsync()
        CoroutineScope(SupervisorJob()+Dispatchers.IO).launch{
            try{owner.services.updateInstaller.receive(intent)}
            catch(_:Exception){/* Keep durable lease; recovery inspects only our OS session. */}
            finally{pending.finish()}
        }
    }
}
