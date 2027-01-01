package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class TrackerPresenceTest {
    @Test fun recentObservationAndSignalAgeAreIndependentOfMissedScan() {
        val now = 1_800_000_000_000L
        assertEquals("Seen nearby", PresenceFreshness.observationLabel(now - 11_000, now))
        assertEquals("Seen 12s ago", PresenceFreshness.observationLabel(now - 12_100, now))
        assertEquals(4, PresenceFreshness.signalLevel(-50, now - 12_100, now))
        assertEquals(3, PresenceFreshness.signalLevel(-70, now - 38_000, now))
        // A fresh handshake does not refresh a stale actual radio sample.
        assertEquals("Seen nearby", PresenceFreshness.observationLabel(now, now))
        assertEquals(0, PresenceFreshness.signalLevel(-40, now - 45_001, now))
        assertEquals(0, PresenceFreshness.signalLevel(-40, null, now))
        assertEquals("Last seen 1m ago", PresenceFreshness.observationLabel(now - 61_000, now))
        assertEquals("Not seen yet", PresenceFreshness.observationLabel(null, now))
        assertEquals(0, PresenceFreshness.signalLevel(-40, now + 1, now))
        assertEquals(0, PresenceFreshness.signalLevel(127, now, now))
    }
    @Test fun foregroundStartsAreBoundedEvenRepeatedPauseResume() {
        var at = 0L
        val policy = ForegroundPresencePolicy { at }
        assertEquals(ForegroundPresencePolicy.Plan.BOOST, policy.begin(true,true))
        at = 5_000; assertNull(policy.begin(true,true))
        at = 8_000; assertNotNull(policy.begin(true,true))
        at = 16_000; assertNotNull(policy.begin(true,true))
        at = 24_000; assertNull(policy.begin(true,true))
        at = 30_001; assertNotNull(policy.begin(true,true))
    }
    @Test fun explicitRefreshWaitsForSafeStartAndCoalescesRepeatedRequests() {
        var at = 0L
        val policy = ForegroundPresencePolicy { at }
        val request = ForegroundRefreshRequest { at }
        assertEquals(ForegroundPresencePolicy.Plan.BOOST,policy.begin(true,false))
        at = 2_000; request.request()
        assertTrue(request.pending())
        assertNull(policy.begin(request.pending(),false))
        at = 8_000
        assertEquals(ForegroundPresencePolicy.Plan.BOOST,policy.begin(request.pending(),false))
        request.clear()
        assertFalse(request.pending())
        at = 16_000; request.request()
        assertNotNull(policy.begin(request.pending(),false))
        request.clear()
        at = 24_000; request.request()
        assertNull(policy.begin(request.pending(),false))
        at = 30_001
        assertNotNull(policy.begin(request.pending(),false))
    }
    @Test fun refreshTimesOutAndCanBeClearedWhenLeavingForeground() {
        var at = 10_000L
        val request = ForegroundRefreshRequest { at }
        request.request()
        at += 34_999;request.request()
        assertTrue(request.pending())
        at += 1
        assertFalse(request.pending())
        request.request();assertTrue(request.pending())
        request.clear();assertFalse(request.pending())
    }
    @Test fun shortActivePulseReplacesLongBalancedWhileTrackersAreObserved() {
        var at = 0L
        val policy = ForegroundPresencePolicy { at }
        assertEquals(ForegroundPresencePolicy.Plan.BOOST, policy.begin(true,true))
        policy.completed(3,3)
        at = 18_000; assertEquals(ForegroundPresencePolicy.Plan.PULSE, policy.begin(false,false))
        policy.completed(3,2)
        at = 25_000; assertNull(policy.begin(false,true))
        // Once arbiter is free, next lightweight tick may start, not skip a whole cycle.
        at = 37_000; assertEquals(ForegroundPresencePolicy.Plan.PULSE, policy.begin(false,true))
        policy.completed(3,1)
        at = 60_001; assertEquals(ForegroundPresencePolicy.Plan.BOOST, policy.begin(false,true))
        policy.completed(3,3)
        at = 78_001; assertEquals(ForegroundPresencePolicy.Plan.PULSE, policy.begin(false,false))
        assertEquals(4_000L, ForegroundPresencePolicy.Plan.PULSE.timeoutMs)
        assertTrue(ForegroundPresencePolicy.Plan.PULSE.lowLatency)
    }
    @Test fun emptyBatchesTaperWithoutChangingStartLimitAndRecoverImmediatelyOnRealMatch() {
        var at = 0L
        val policy = ForegroundPresencePolicy { at }
        assertEquals(ForegroundPresencePolicy.Plan.BOOST, policy.begin(true,true))
        policy.completed(3,0)
        at = 18_000; assertEquals(ForegroundPresencePolicy.Plan.PULSE, policy.begin(false,true))
        policy.completed(3,0)
        at = 36_000; assertEquals(ForegroundPresencePolicy.Plan.BALANCED, policy.begin(false,true))
        policy.completed(3,0)
        at = 54_000; assertEquals(ForegroundPresencePolicy.Plan.BALANCED, policy.begin(false,true))
        policy.completed(3,0)
        at = 72_000; assertEquals(ForegroundPresencePolicy.Plan.BOOST, policy.begin(false,true))
        policy.completed(3,1)
        at = 90_000; assertEquals(ForegroundPresencePolicy.Plan.PULSE, policy.begin(false,false))
        assertFalse(ForegroundPresencePolicy.Plan.BALANCED.lowLatency)
    }
    @Test fun medianSuppressesOneExtremeWithoutInventingFreshness() {
        val series = RecentSignalSamples()
        assertNull(series.latest())
        series.add(SignalSample(-55, 100)); series.add(SignalSample(-72, 200)); series.add(SignalSample(-54, 300))
        assertEquals(SignalSample(-55,300),series.latest())
        series.add(SignalSample(-53,400))
        assertEquals(SignalSample(-54,400),series.latest())
    }
}
