package dev.stannybyte.tiledogs

/** Pure, bounded policy for one explicit screen-off phone-find session.
 * No BLE, audio, notification or persistence API is used here. */
internal object PhoneFindPolicy {
    const val SESSION_TIMEOUT_MS=10*60_000L
    const val TONE_BEEPS=6
    const val TONE_BEEP_MS=250L
    const val TONE_SPACING_MS=900L
    const val TONE_TOTAL_MS=TONE_BEEPS*TONE_SPACING_MS

    /** Respect silent/vibrate and Do Not Disturb. Never override either. */
    fun audible(ringerNormal:Boolean,notificationVolume:Int,interruptionFilterAll:Boolean):Boolean =
        ringerNormal&&notificationVolume>0&&interruptionFilterAll

    /** Android 17 background-audio hardening requires a foreground service
     * with while-in-use capability when the activity is not visible. This app
     * only grants that by starting this connectedDevice service while the
     * activity is visible. Refuse audio when that evidence is missing. */
    fun audioAllowed(api:Int,startedFromVisible:Boolean,foregroundServiceActive:Boolean):Boolean =
        if(api>=37)startedFromVisible&&foregroundServiceActive else foregroundServiceActive
}

internal enum class PhoneFindEventDecision { PLAY_TONE, STOP_TONE_AND_SESSION, IGNORED }

/** One explicit session, one exact assignment, at most two verified exact
 * double-press events: the first starts the tone, the second stops it. */
internal class PhoneFindSessionPolicy(
    private val now:()->Long,
    private val timeoutMs:Long=PhoneFindPolicy.SESSION_TIMEOUT_MS,
){
    private var generation=0L
    private var target:ReadyAssignment?=null
    private var startedAt=0L
    private var toneStartedAt:Long?=null
    private var events=0
    private var endedReason:String?=null
    val active:Boolean get()=target!=null
    val assignment:ReadyAssignment? get()=target
    val toneActive:Boolean get()=toneStartedAt!=null
    val endReason:String? get()=endedReason
    val eventCount:Int get()=events
    val sessionGeneration:Long get()=generation

    @Synchronized fun begin(target:ReadyAssignment):Boolean {
        if(this.target!=null)return false
        this.target=target
        generation++
        startedAt=now()
        toneStartedAt=null
        events=0
        endedReason=null
        return true
    }

    @Synchronized fun acceptEvent(assignment:ReadyAssignment):PhoneFindEventDecision {
        if(target!=assignment||events>=ReversePressTestArm.SESSION_MAX_DELIVERIES)return PhoneFindEventDecision.IGNORED
        events++
        if(toneActive){
            toneStartedAt=null
            endedReason="SECOND_PRESS"
            target=null
            return PhoneFindEventDecision.STOP_TONE_AND_SESSION
        }
        toneStartedAt=now()
        return PhoneFindEventDecision.PLAY_TONE
    }

    @Synchronized fun stop(reason:String) {
        if(target!=null&&endedReason==null)endedReason=reason
        target=null
        toneStartedAt=null
    }

    /** Returns a terminal reason only once per session; the caller must stop. */
    @Synchronized fun expiredAt():String? {
        if(target==null)return null
        val at=now()
        if(at-startedAt>=timeoutMs){
            stop("SESSION_TIMEOUT")
            return "SESSION_TIMEOUT"
        }
        val tone=toneStartedAt
        if(tone!=null&&at-tone>=PhoneFindPolicy.TONE_TOTAL_MS){
            stop("TONE_FINISHED")
            return "TONE_FINISHED"
        }
        return null
    }
}

internal data class PhoneFindView(
    val active:Boolean=false,
    val status:String="",
    val target:ReadyAssignment?=null,
    val connected:Boolean=false,
)
