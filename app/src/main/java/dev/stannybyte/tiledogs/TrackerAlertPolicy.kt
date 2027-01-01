package dev.stannybyte.tiledogs

/** Alert state is based on observations, never connection closure or stale RSSI.
 * Wall times are used only for persisted one-shot expiry and report comparison;
 * a separation session lives in memory on the monotonic clock. */
internal data class OneShotAlert(val armedAt:Long,val expiresAt:Long,val baseline:Long=0) {
    init { require(armedAt>0&&expiresAt>armedAt&&expiresAt-armedAt<=TrackerAlertPolicy.WATCH_MS&&baseline>=0) }
    fun active(now:Long)=now in armedAt until expiresAt
}
internal enum class AlertKind { NEARBY, SEPARATION, REPORT, BATTERY }
internal data class TrackerAlertRecord(val target:ReadyAssignment,val nearby:OneShotAlert?=null,val report:OneShotAlert?=null,
    val battery:BatteryAlertState?=null) {
    val empty get()=nearby==null&&report==null&&battery==null
}
internal data class SeparationProgress(
    val started:Long,val expiresAt:Long,val lastSeen:Long?=null,
    val misses:Int=0,val lastMiss:Long?=null,val notifiedAt:Long?=null,
){
    fun active(now:Long)=now in started until expiresAt
}
internal data class SeparationTransition(val next:SeparationProgress,val notify:Boolean=false)

internal object TrackerAlertPolicy {
    const val WATCH_MS=24L*60*60*1000
    const val SEPARATION_MS=8L*60*60*1000
    const val GRACE_MS=120_000L
    const val MISS_SPACING_MS=20_000L
    const val MAX_BATCH_AGE_MS=120_000L
    // Prefer controller-side batching to reduce wakeups. It is optional in
    // Android BLE hardware, so use filtered, low-power immediate delivery on
    // controllers that do not implement it (or reject the batched settings).
    fun nearbyScanReportDelays(batchingSupported:Boolean):List<Long> =
        if(batchingSupported) listOf(30_000L,0L) else listOf(0L)
    fun arm(now:Long,baseline:Long=0)=OneShotAlert(now,now+WATCH_MS,baseline)
    fun start(now:Long)=SeparationProgress(now,now+SEPARATION_MS)
    fun nearby(arm:OneShotAlert,observedAt:Long,now:Long):Boolean=
        arm.active(now)&&observedAt in arm.armedAt..now&&now-observedAt<=MAX_BATCH_AGE_MS
    /** A location fetch alone is not a report. A report must be strictly newer
     * than both the user's baseline and the actual time they armed the watch. */
    fun report(arm:OneShotAlert,reportedAt:Long,now:Long):Boolean=
        arm.active(now)&&reportedAt>maxOf(arm.baseline,arm.armedAt)&&reportedAt<=now
    fun seen(s:SeparationProgress,observed:Long,now:Long):SeparationProgress {
        if(!s.active(now)||observed !in s.started..now||now-observed>MAX_BATCH_AGE_MS||
            observed<=(s.lastSeen?:Long.MIN_VALUE)||observed<=(s.notifiedAt?:Long.MIN_VALUE))return s
        return s.copy(lastSeen=observed,misses=0,lastMiss=null,notifiedAt=null)
    }
    fun suspect(s:SeparationProgress,now:Long):Boolean=
        s.active(now)&&s.lastSeen?.let{now-it>=GRACE_MS}==true&&s.notifiedAt==null&&
            (s.lastMiss?.let{now-it>=MISS_SPACING_MS}?:true)
    /** A disabled radio, cancelled/error scan, held connection or process
     * interruption is unknown, not a negative observation. */
    fun unknown(s:SeparationProgress)=s.copy(misses=0,lastMiss=null)
    fun lostContinuity(s:SeparationProgress)=s.copy(lastSeen=null,misses=0,lastMiss=null,notifiedAt=null)
    fun healthyMiss(s:SeparationProgress,now:Long):SeparationTransition {
        if(!suspect(s,now))return SeparationTransition(s)
        val misses=s.misses+1
        val notify=misses>=2
        return SeparationTransition(s.copy(misses=misses,lastMiss=now,notifiedAt=if(notify)now else null),notify)
    }
    fun observationWall(timestampNanos:Long,elapsedNanos:Long,wall:Long):Long?{
        if(timestampNanos<=0||elapsedNanos<timestampNanos)return null
        val age=(elapsedNanos-timestampNanos)/1_000_000
        if(age>MAX_BATCH_AGE_MS||wall<=age)return null
        return wall-age
    }
}
