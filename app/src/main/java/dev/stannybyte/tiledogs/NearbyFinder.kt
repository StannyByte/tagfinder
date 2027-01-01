package dev.stannybyte.tiledogs

// Monotonic observation times, never an estimated position or persisted sighting.
internal enum class NearbySignalSource { READY_LINK, OWNED_ADVERT }
internal data class NearbySample(val rssi:Int, val elapsedMs:Long, val source:NearbySignalSource)
internal enum class NearbyTrend(val label:String) { STRONGER("Getting stronger"), WEAKER("Getting weaker") }

internal data class NearbyView(
    val target:ReadyAssignment,
    val running:Boolean,
    val level:Int=0,
    val trend:NearbyTrend?=null,
    val message:String="Looking for a signal…",
)

/** A short, visible search for exactly one assignment. Nothing from before
 * Start, a different assignment or a different clock is live evidence. */
internal class NearbyMeter(val target:ReadyAssignment, val started:Long) {
    private val samples=ArrayDeque<Int>()
    private var source:NearbySignalSource?=null
    private var latest:Long?=null
    private var level=0
    private var anchor:Int?=null
    private var trend:NearbyTrend?=null
    private var changedAt=0L

    fun active(now:Long)=now-started in 0 until DURATION_MS
    fun accept(from:ReadyAssignment,s:NearbySample,now:Long) {
        if(from!=target || !active(now) || s.rssi !in -127..-1 || s.elapsedMs<started ||
            now-s.elapsedMs !in 0..FRESH_MS || latest?.let{s.elapsedMs<=it}==true) return
        if(source!=s.source || latest?.let{s.elapsedMs-it>FRESH_MS}!=false){
            samples.clear();level=0;anchor=null;trend=null
        }
        source=s.source;latest=s.elapsedMs
        samples.addLast(s.rssi)
        if(samples.size>3)samples.removeFirst()
        val sorted=samples.sorted()
        val smooth=if(sorted.size==2)(sorted[0]+sorted[1])/2 else sorted[sorted.size/2]
        if(level==0)level=1+EDGES.count{smooth>=it}
        else {
            while(level<4 && smooth>=EDGES[level-1]+HYSTERESIS)level++
            while(level>1 && smooth<EDGES[level-2]-HYSTERESIS)level--
        }
        val base=anchor
        if(base==null)anchor=smooth
        else if(samples.size>=3 && kotlin.math.abs(smooth-base)>=TREND_STEP) {
            trend=if(smooth>base)NearbyTrend.STRONGER else NearbyTrend.WEAKER
            changedAt=s.elapsedMs;anchor=smooth
        }
    }
    fun describe(now:Long):NearbyView {
        if(!active(now))return NearbyView(target,false,message="Search ended.")
        val at=latest ?:return NearbyView(target,true)
        if(now-at !in 0..FRESH_MS)return NearbyView(target,true,message="Signal lost. Move slowly and keep looking.")
        return NearbyView(target,true,level,trend.takeIf{now-changedAt in 0..TREND_MS},
            listOf("Weak signal","Fair signal","Strong signal","Very strong signal")[level-1])
    }

    companion object {
        const val DURATION_MS=45_000L
        const val FRESH_MS=4_000L
        private const val TREND_MS=5_000L
        private const val TREND_STEP=7
        private const val HYSTERESIS=3
        private val EDGES=intArrayOf(-85,-72,-58)
    }
}
