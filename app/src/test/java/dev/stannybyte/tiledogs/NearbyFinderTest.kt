package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class NearbyFinderTest{
    private val target=ReadyAssignment("dog-1",7)
    private val other=ReadyAssignment("dog-2",7)
    private val link=NearbySignalSource.READY_LINK
    private val advert=NearbySignalSource.OWNED_ADVERT
    private fun meter(started:Long=START)=NearbyMeter(target,started)
    private fun sample(rssi:Int,elapsed:Long,source:NearbySignalSource=link)=NearbySample(rssi,elapsed,source)
    private fun NearbyMeter.feed(rssi:Int,elapsed:Long,source:NearbySignalSource=link,from:ReadyAssignment=target,now:Long=elapsed){
        accept(from,sample(rssi,elapsed,source),now)
    }

    @Test fun staleFutureDuplicateAndInvalidSamplesAreRejected(){
        val m=meter()
        m.feed(-60,999,now=1000) // before Start
        m.feed(-60,1000,now=5001) // 4001 ms old
        m.feed(-60,1001,now=1000) // future
        m.feed(0,1000)
        m.feed(-128,1000)
        m.feed(1,1000)
        assertEquals(NearbyView(target,true),m.describe(1000))

        m.feed(-60,1000,now=1000)
        assertEquals(3,m.describe(1000).level)
        m.feed(-90,1000,now=2000) // same elapsed
        m.feed(-90,900,now=2000) // non-monotonic
        assertEquals(3,m.describe(2000).level)
        assertEquals("Strong signal",m.describe(2000).message)

        val fresh=meter()
        fresh.feed(-50,1000,now=5000) // exactly FRESH_MS old
        assertEquals(4,fresh.describe(5000).level)
        val bitOld=meter()
        bitOld.feed(-60,1000,now=5001)
        assertEquals(0,bitOld.describe(5001).level)
        assertEquals("Looking for a signal…",bitOld.describe(5001).message)
    }

    @Test fun wrongAssignmentIsIgnored(){
        val m=meter()
        m.accept(other,sample(-50,1000),1000)
        assertEquals(NearbyView(target,true),m.describe(1000))
        m.feed(-50,1000,from=other)
        assertEquals(0,m.describe(1000).level)
    }

    @Test fun sourceChangeDropsOldWindowAndTrend(){
        val m=meter()
        m.feed(-90,1000);m.feed(-50,1100);m.feed(-50,1200)
        assertEquals(NearbyTrend.STRONGER,m.describe(1200).trend)
        m.feed(-50,1300,source=advert)
        val reset=m.describe(1300)
        assertEquals(4,reset.level)
        assertNull(reset.trend)
        m.feed(-90,1400,source=advert)
        // Only [-50,-90] survives: mean -70 steps 4 -> 3, not all the way down.
        assertEquals(3,m.describe(1400).level)
        assertEquals("Strong signal",m.describe(1400).message)
    }

    @Test fun clockGapResetsButExactlyFreshGapDoesNot(){
        val gap=meter()
        gap.feed(-90,1000)
        gap.feed(-50,5001,now=6000) // fresh sample, elapsed gap 4001 from previous
        assertEquals(4,gap.describe(6000).level)
        gap.feed(-90,6100)
        assertEquals(3,gap.describe(6100).level)

        val continuous=meter()
        continuous.feed(-90,1000)
        continuous.feed(-90,2000)
        continuous.feed(-60,6000,now=6500) // gap exactly 4000 keeps window
        assertEquals(1,continuous.describe(6500).level)
    }

    @Test fun medianSmoothsOutliersAndSlidesWindow(){
        val m=meter()
        m.feed(-90,1000)
        assertEquals(1,m.describe(1000).level)
        m.feed(-50,1100) // two samples: mean -70 -> level 2, not 4
        assertEquals(2,m.describe(1100).level)
        assertEquals("Fair signal",m.describe(1100).message)
        m.feed(-70,1200) // median of [-90,-70,-50] is -70, stays level 2
        assertEquals(2,m.describe(1200).level)
        m.feed(-68,1300) // window [-70,-50,-68] -> median -68 >= -69
        assertEquals(3,m.describe(1300).level)
        assertEquals("Strong signal",m.describe(1300).message)
    }

    @Test fun initialLevelsUseUnhysterisedEdges(){
        fun view(rssi:Int):NearbyView{
            val m=meter()
            m.feed(rssi,1000)
            return m.describe(1000)
        }
        assertEquals(1,view(-86).level);assertEquals("Weak signal",view(-86).message)
        assertEquals(2,view(-85).level);assertEquals("Fair signal",view(-85).message)
        assertEquals(3,view(-72).level);assertEquals("Strong signal",view(-72).message)
        assertEquals(4,view(-58).level);assertEquals("Very strong signal",view(-58).message)
    }

    @Test fun fourLevelHysteresisBoundaries(){
        val m=meter()
        var t=1000L
        fun set(rssi:Int){
            m.feed(rssi,t);m.feed(rssi,t+50);t+=200
        }
        fun check(level:Int,label:String){
            val view=m.describe(t-100)
            assertEquals(level,view.level)
            assertEquals(label,view.message)
        }
        set(-90);check(1,"Weak signal")
        set(-83);check(1,"Weak signal") // rising edge for 1->2 is -82
        set(-82);check(2,"Fair signal")
        set(-70);check(2,"Fair signal")
        set(-69);check(3,"Strong signal") // rising edge for 2->3 is -69
        set(-56);check(3,"Strong signal")
        set(-55);check(4,"Very strong signal") // rising edge for 3->4 is -55
        set(-61);check(4,"Very strong signal") // falling edge for 4->3 is -62
        set(-62);check(3,"Strong signal")
        set(-75);check(3,"Strong signal") // falling edge for 3->2 is -76
        set(-76);check(2,"Fair signal")
        set(-88);check(2,"Fair signal") // falling edge for 2->1 is -89
        set(-89);check(1,"Weak signal")
    }

    @Test fun trendNeedsThreeSamplesAndStrongerOrWeakerMove(){
        val up=meter()
        up.feed(-90,1000);up.feed(-50,1100)
        assertNull(up.describe(1100).trend) // only two samples
        up.feed(-50,1200) // median -50 vs anchor -90
        val stronger=up.describe(1200)
        assertEquals(NearbyTrend.STRONGER,stronger.trend)
        assertEquals("Getting stronger",stronger.trend?.label)

        val down=meter()
        down.feed(-60,1000);down.feed(-70,1100);down.feed(-70,1200)
        val weaker=down.describe(1200)
        assertEquals(NearbyTrend.WEAKER,weaker.trend)
        assertEquals("Getting weaker",weaker.trend?.label)

        val small=meter()
        small.feed(-80,1000);small.feed(-76,1100);small.feed(-76,1200)
        assertNull(small.describe(1200).trend) // +4 dB is under the 7 dB step
        small.feed(-74,1300)
        assertNull(small.describe(1300).trend)
        small.feed(-74,1400)
        assertNull(small.describe(1400).trend) // +6 dB still under
        small.feed(-73,1500)
        assertNull(small.describe(1500).trend)
        small.feed(-73,1600)
        assertEquals(NearbyTrend.STRONGER,small.describe(1600).trend) // exactly +7 dB fires

        val exact=meter()
        exact.feed(-80,1000);exact.feed(-73,1100);exact.feed(-73,1200)
        assertEquals(NearbyTrend.STRONGER,exact.describe(1200).trend)
    }

    @Test fun trendExpiresAfterFiveSecondsWithoutNewMove(){
        val m=meter()
        m.feed(-90,1000);m.feed(-50,1100);m.feed(-50,1200)
        assertEquals(NearbyTrend.STRONGER,m.describe(1200).trend)
        m.feed(-50,2300) // keeps readings fresh, anchor already -50 so no new trend
        // now - changedAt = 6200 - 1200 = 5000 is still inside 0..5000
        assertEquals(5000L,6200L-1200L)
        assertEquals(NearbyTrend.STRONGER,m.describe(6200).trend)
        assertNull(m.describe(6201).trend) // 5001 expires
        assertEquals(4,m.describe(6201).level)
        assertEquals("Very strong signal",m.describe(6201).message)
    }

    @Test fun searchEndsAtFortyFiveSeconds(){
        val m=meter()
        assertFalse(m.active(999));assertTrue(m.active(1000));assertTrue(m.active(45999));assertFalse(m.active(46000))
        m.feed(-70,1000,now=1000)
        val before=m.describe(999)
        assertFalse(before.running)
        assertEquals("Search ended.",before.message)
        assertEquals(0,before.level)

        val live=meter()
        live.feed(-70,44000,now=45999)
        val last=live.describe(45999)
        assertTrue(last.running)
        assertEquals(3,last.level)
        live.accept(target,sample(-50,45000),46000) // sample fresh but search timed out
        assertEquals(3,live.describe(45999).level) // rejected, old evidence untouched
        val ended=live.describe(46000)
        assertFalse(ended.running)
        assertEquals("Search ended.",ended.message)
        assertEquals(0,ended.level)
        assertNull(ended.trend)

        val after=meter()
        after.feed(-50,1000,now=1000)
        assertEquals("Search ended.",after.describe(46000).message)
        after.feed(-50,45000,now=45999) // would be accepted while still active
        assertEquals(4,after.describe(45999).level)
    }

    @Test fun signalLossMessageAndFreshnessBoundary(){
        val m=meter()
        m.feed(-70,1000)
        assertEquals(3,m.describe(5000).level) // exactly 4000 ms old
        val lost=m.describe(5001)
        assertTrue(lost.running)
        assertEquals(0,lost.level)
        assertEquals("Signal lost. Move slowly and keep looking.",lost.message)
        assertNull(lost.trend)
    }

    @Test fun viewsNeverInventDistanceOrDirection(){
        val views=mutableListOf<NearbyView>()
        views+=meter().describe(1000)
        for((rssi,expected) in listOf(-90 to "Weak signal",-80 to "Fair signal",-65 to "Strong signal",-50 to "Very strong signal")){
            val m=meter();m.feed(rssi,1000)
            val view=m.describe(1000)
            views+=view
            assertEquals(expected,view.message)
            assertTrue(view.level in 1..4)
        }
        val up=meter();up.feed(-90,1000);up.feed(-50,1100);up.feed(-50,1200)
        views+=up.describe(1200)
        val down=meter();down.feed(-60,1000);down.feed(-70,1100);down.feed(-70,1200)
        views+=down.describe(1200)
        val lost=meter();lost.feed(-70,1000);views+=lost.describe(5001)
        val ended=meter();views+=ended.describe(46000)

        assertEquals(setOf("Looking for a signal…","Weak signal","Fair signal","Strong signal","Very strong signal",
            "Signal lost. Move slowly and keep looking.","Search ended."),views.map{it.message}.toSet())
        assertEquals(setOf("Getting stronger","Getting weaker"),views.mapNotNull{it.trend?.label}.toSet())
        val distanceOrDirection=Regex("(?i)(metres?|meters?|feet|\\bleft\\b|\\bright\\b|\\bnorth\\b|\\bsouth\\b|\\beast\\b|\\bwest\\b|distance|\\baway\\b|\\bcloser\\b)")
        for(text in views.map{it.message}+views.mapNotNull{it.trend?.label}){
            assertFalse("Invented measurement or direction: $text",distanceOrDirection.containsMatchIn(text))
            assertFalse("Numeric measurement in text: $text",text.any{it.isDigit()})
        }
    }

    companion object{
        private const val START=1000L
    }
}
