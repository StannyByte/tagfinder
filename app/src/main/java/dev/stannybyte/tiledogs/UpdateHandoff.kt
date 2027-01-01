package dev.stannybyte.tiledogs

import android.content.Context
import java.util.UUID

/** A single process-wide, durable installation lease. Its identifier binds
 * Android's asynchronous result to the exact installation (not a stale prompt).
 * No wall-clock expiry: a staged OS installation can outlive this process. */
internal data class UpdateHandoff(val token:String,val versionCode:Long,val sessionId:Int?=null) {
    init {
        require(token.matches(Regex("[a-f0-9-]{36}")))
        require(versionCode>0 && (sessionId==null || sessionId>=0))
    }
}
internal interface UpdateHandoffPersistence {
    fun load():UpdateHandoff?
    fun save(value:UpdateHandoff?)
}
internal class UpdateHandoffGate(
    private val persistence:UpdateHandoffPersistence,
    private val installedVersion:()->Long,
    private val newToken:()->String={UUID.randomUUID().toString()}
) {
    @Synchronized fun current():UpdateHandoff?=persistence.load()
    @Synchronized fun blocksNewSound():Boolean=try{
        persistence.load()?.let{it.versionCode>installedVersion()}==true
    }catch(_:Exception){true} // Never start a new play through an unreadable safety record.

    fun blocks(action:RingAction):Boolean=action!=RingAction.STOP&&blocksNewSound()

    /** Caller must hold the radio's command admission mutex and have no
     * active, uncertain or pending Ring/Stop/assignment mutation. */
    @Synchronized fun reserve(versionCode:Long):UpdateHandoff? {
        val current=persistence.load()
        if(current!=null || versionCode<=installedVersion())return null
        return UpdateHandoff(newToken(),versionCode).also{persistence.save(it)}
    }
    @Synchronized fun bind(token:String,sessionId:Int):UpdateHandoff {
        val row=requireNotNull(persistence.load())
        require(row.token==token&&row.sessionId==null&&sessionId>=0)
        return row.copy(sessionId=sessionId).also{persistence.save(it)}
    }
    @Synchronized fun matches(token:String,sessionId:Int):Boolean =
        persistence.load()?.let{it.token==token&&it.sessionId==sessionId}==true

    /** Only the installer service may call this, after confirmed terminal
     * result, verified session removal, or confirmed successful upgrade. */
    @Synchronized fun release(token:String):Boolean {
        val row=persistence.load()?:return false
        if(row.token!=token)return false
        persistence.save(null)
        return true
    }
    @Synchronized fun installed(row:UpdateHandoff):Boolean =
        installedVersion()>=row.versionCode
}
internal class AndroidUpdateHandoffPersistence(context:Context):UpdateHandoffPersistence {
    // Separate from the legacy Activity installer marker, which was never
    // enabled in private releases. Only this metadata, never APK or owner data.
    private val prefs=context.applicationContext.getSharedPreferences("tag-finder-install-session.v1",0)
    override fun load():UpdateHandoff? {
        val token=prefs.getString("token",null)?:return null
        return UpdateHandoff(token,prefs.getLong("version",0),prefs.getInt("session",-1).takeIf{it>=0})
    }
    override fun save(value:UpdateHandoff?) {
        val edit=prefs.edit().clear()
        if(value!=null)edit.putString("token",value.token).putLong("version",value.versionCode)
            .putInt("session",value.sessionId?:-1)
        check(edit.commit()){ "Installation state could not be saved" }
    }
}
