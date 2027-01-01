package dev.stannybyte.tiledogs
import org.junit.Assert.*
import org.junit.Test
class TrackerAlertPolicyTest{
    @Test fun controllerBatchingIsOptionalWithOneImmediateFallback(){
        assertEquals(listOf(30_000L,0L),TrackerAlertPolicy.nearbyScanReportDelays(true))
        assertEquals(listOf(0L),TrackerAlertPolicy.nearbyScanReportDelays(false))
    }
    @Test fun oneShotRequiresFreshPostArmEvidence(){
        val a=TrackerAlertPolicy.arm(1000)
        assertFalse(TrackerAlertPolicy.nearby(a,999,1200))
        assertTrue(TrackerAlertPolicy.nearby(a,1001,1200))
        assertFalse(TrackerAlertPolicy.nearby(a,1001,200000))
        assertFalse(TrackerAlertPolicy.nearby(a,1001,a.expiresAt))
        assertNull(TrackerAlertPolicy.observationWall(0,100000,1000))
        assertNull(TrackerAlertPolicy.observationWall(2000,1000,1000))
        assertEquals(900L,TrackerAlertPolicy.observationWall(100000000,200000000,1000))
    }
    @Test fun separationRequiresPositiveAndTwoSpacedHealthyMisses(){
        val armed=TrackerAlertPolicy.start(1000)
        assertFalse(TrackerAlertPolicy.healthyMiss(armed,300000).notify)
        val present=TrackerAlertPolicy.seen(armed,1100,1100)
        assertFalse(TrackerAlertPolicy.healthyMiss(present,60000).notify)
        val suspect=TrackerAlertPolicy.healthyMiss(present,125000)
        assertFalse(suspect.notify);assertEquals(1,suspect.next.misses)
        assertFalse(TrackerAlertPolicy.healthyMiss(suspect.next,130000).notify)
        val unknown=TrackerAlertPolicy.unknown(suspect.next)
        assertFalse(TrackerAlertPolicy.healthyMiss(unknown,150000).notify)
        val interrupted=TrackerAlertPolicy.lostContinuity(suspect.next)
        assertFalse(TrackerAlertPolicy.healthyMiss(interrupted,300000).notify)
        assertNull(interrupted.lastSeen)
        val lost=TrackerAlertPolicy.healthyMiss(suspect.next,150000)
        assertTrue(lost.notify)
        assertFalse(TrackerAlertPolicy.healthyMiss(lost.next,180000).notify)
        assertNotNull(TrackerAlertPolicy.seen(lost.next,145000,160000).notifiedAt)
        assertNull(TrackerAlertPolicy.seen(lost.next,160000,160000).notifiedAt)
    }
    @Test fun onlyStrictlyNewReportAfterArmingAndBaseline(){
        val a=TrackerAlertPolicy.arm(1000,1100)
        assertFalse(TrackerAlertPolicy.report(a,1100,1200))
        assertFalse(TrackerAlertPolicy.report(a,900,1200))
        assertTrue(TrackerAlertPolicy.report(a,1101,1200))
        assertFalse(TrackerAlertPolicy.report(a,100000,1200))
        assertFalse(TrackerAlertPolicy.report(a,1201,1200))
        assertFalse(TrackerAlertPolicy.report(a,1101,a.expiresAt))
    }
}
