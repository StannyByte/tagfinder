package dev.stannybyte.tiledogs

import org.json.JSONObject

/** Persistent opt-in, not a scan or polling job. The clock is only the
 * existing observation/retrieval time; account status never implies a
 * hardware measurement or percentage. */
internal data class BatteryAlertState(
    val armedAt:Long,
    val role:AccountTrackerRole,
    val lastObservedAt:Long=armedAt,
    val notifiedSource:BatterySource?=null,
){
    init{
        require(armedAt>0&&lastObservedAt>=armedAt&&role.canPersistOfflineGrant)
    }
    fun matchesRole(current:AccountTrackerRole)=current==role&&current.canPersistOfflineGrant
}
internal data class BatteryAlertTransition(val next:BatteryAlertState,val notify:Boolean=false)

internal object BatteryAlertPolicy{
    const val MAX_OBSERVATION_AGE_MS=120_000L
    const val LOW_PERCENT=20
    const val RECOVERED_PERCENT=25

    /** Only accepted, strictly newer observations after arming. Repeated low
     * or dead reports belong to one episode. A direct standard BLE low reading
     * cannot be reset by the less precise (potentially cached) account state.
     * Unknown or intermediate percentages do not establish recovery. */
    fun observe(state:BatteryAlertState,currentRole:AccountTrackerRole,reading:BatteryReading?,
                now:Long,canNotify:Boolean):BatteryAlertTransition{
        if(!state.matchesRole(currentRole)||reading==null||
            reading.observedAt<=state.lastObservedAt||reading.observedAt>now||
            now-reading.observedAt>MAX_OBSERVATION_AGE_MS)return BatteryAlertTransition(state)
        val advanced=state.copy(lastObservedAt=reading.observedAt)
        val low=reading.status==BatteryStatus.LOW||reading.status==BatteryStatus.DEAD||
            reading.percent?.let{it<=LOW_PERCENT}==true
        if(low){
            if(state.notifiedSource!=null){
                val source=if(reading.source==BatterySource.STANDARD_BLE)reading.source else state.notifiedSource
                return BatteryAlertTransition(advanced.copy(notifiedSource=source))
            }
            return if(canNotify) BatteryAlertTransition(advanced.copy(notifiedSource=reading.source),true)
            else BatteryAlertTransition(advanced)
        }
        val recovered=reading.status==BatteryStatus.HEALTHY||reading.percent?.let{it>=RECOVERED_PERCENT}==true
        return BatteryAlertTransition(
            if(recovered&&(state.notifiedSource!=BatterySource.STANDARD_BLE||reading.source==BatterySource.STANDARD_BLE))
                advanced.copy(notifiedSource=null)
            else advanced)
    }
}

/** Optional field inside the encrypted tracker alert vault. */
internal object BatteryAlertStateCodec{
    fun read(obj:JSONObject):BatteryAlertState=BatteryAlertState(
        obj.getLong("armed"),AccountTrackerRole.valueOf(obj.getString("role")),obj.getLong("observed"),
        if(obj.has("notified"))BatterySource.valueOf(obj.getString("notified")) else null)
    fun write(state:BatteryAlertState):JSONObject=JSONObject().put("armed",state.armedAt)
        .put("role",state.role.name).put("observed",state.lastObservedAt).apply{
            state.notifiedSource?.let{put("notified",it.name)}
        }
}
