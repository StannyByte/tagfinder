package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class BatteryAlertPolicyTest{
    private val owner=AccountTrackerRole.OWNER
    private val arm=BatteryAlertState(1000,owner)
    private fun account(at:Long,status:BatteryStatus)=BatteryReading(BatterySource.OWNER_ACCOUNT,at,status=status)
    private fun direct(at:Long,percent:Int)=BatteryReading(BatterySource.STANDARD_BLE,at,percent=percent)
    private fun step(s:BatteryAlertState,r:BatteryReading?,notify:Boolean=true,now:Long=r?.observedAt?:1000,
                     role:AccountTrackerRole=owner)=BatteryAlertPolicy.observe(s,role,r,now,notify)

    @Test fun lowAndDeadAreOneEpisodeUntilHealthy(){
        val first=step(arm,account(1001,BatteryStatus.LOW))
        assertTrue(first.notify)
        val repeated=step(first.next,account(1002,BatteryStatus.LOW))
        assertFalse(repeated.notify)
        val dead=step(repeated.next,account(1003,BatteryStatus.DEAD))
        assertFalse(dead.notify)
        val healthy=step(dead.next,account(1004,BatteryStatus.HEALTHY))
        assertNull(healthy.next.notifiedSource)
        assertTrue(step(healthy.next,account(1005,BatteryStatus.DEAD)).notify)
    }

    @Test fun staleUnknownFutureAndDuplicateDoNotAlertOrRearm(){
        assertEquals(arm,step(arm,account(999,BatteryStatus.LOW)).next)
        assertEquals(arm,step(arm,account(1000,BatteryStatus.LOW)).next)
        assertEquals(arm,step(arm,account(1001,BatteryStatus.LOW),now=1000).next)
        assertEquals(arm,step(arm,account(1001,BatteryStatus.LOW),now=121002).next)
        val first=step(arm,account(1001,BatteryStatus.DEAD)).next
        assertEquals(first,step(first,null).next)
        assertEquals(first,step(first,account(1001,BatteryStatus.HEALTHY)).next)
        assertEquals(first,step(first,account(1002,BatteryStatus.HEALTHY),now=121003).next)
        assertFalse(step(first,account(1003,BatteryStatus.LOW)).notify)
    }

    @Test fun deniedNotificationDoesNotReplayButFreshReadCanNotifyLater(){
        val blocked=step(arm,account(1001,BatteryStatus.LOW),notify=false)
        assertFalse(blocked.notify)
        assertEquals(1001L,blocked.next.lastObservedAt)
        assertFalse(step(blocked.next,account(1001,BatteryStatus.LOW)).notify)
        assertTrue(step(blocked.next,account(1002,BatteryStatus.LOW)).notify)
    }

    @Test fun directLowNeedsGenuineRecoveryNotCoarseOrNoisyBoundary(){
        val first=step(arm,direct(1001,20))
        assertTrue(first.notify)
        val coarse=step(first.next,account(1002,BatteryStatus.HEALTHY))
        assertEquals(BatterySource.STANDARD_BLE,coarse.next.notifiedSource)
        val noisy=step(coarse.next,direct(1003,21))
        assertEquals(BatterySource.STANDARD_BLE,noisy.next.notifiedSource)
        val repeated=step(noisy.next,direct(1004,19))
        assertFalse(repeated.notify)
        val recovery=step(repeated.next,direct(1005,25))
        assertNull(recovery.next.notifiedSource)
        assertTrue(step(recovery.next,direct(1006,20)).notify)
    }

    @Test fun changedRolesAndSharedRowsNeverReuseAnArmedState(){
        val first=step(arm,account(1001,BatteryStatus.LOW)).next
        for(role in listOf(AccountTrackerRole.SHARED,AccountTrackerRole.UNKNOWN,AccountTrackerRole.LEGACY)){
            assertFalse(first.matchesRole(role))
            assertEquals(first,step(first,account(1002,BatteryStatus.HEALTHY),role=role).next)
            assertFalse(step(first,account(1002,BatteryStatus.LOW),role=role).notify)
        }
        assertThrows(IllegalArgumentException::class.java){BatteryAlertState(1000,AccountTrackerRole.SHARED)}
    }

    @Test fun stateRoundtripSurvivesRestartWithoutRepeatingAlerts(){
        val first=step(arm,account(1001,BatteryStatus.LOW)).next
        val reloaded=BatteryAlertStateCodec.read(BatteryAlertStateCodec.write(first))
        assertEquals(first,reloaded)
        assertFalse(step(reloaded,account(1002,BatteryStatus.DEAD)).notify)
        val restoredUnnotified=BatteryAlertStateCodec.read(BatteryAlertStateCodec.write(arm))
        assertEquals(arm,restoredUnnotified)
        assertTrue(step(restoredUnnotified,account(1001,BatteryStatus.LOW)).notify)
    }
}
