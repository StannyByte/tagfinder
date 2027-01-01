package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class UpdateHandoffTest {
    private class Memory:UpdateHandoffPersistence {
        var row:UpdateHandoff?=null
        override fun load()=row
        override fun save(value:UpdateHandoff?){row=value}
    }
    @Test fun sameLeaseBlocksNewRingAndCheckButNeverStopAfterProcessRestart() {
        val disk=Memory()
        val first=UpdateHandoffGate(disk,{9L})
        assertFalse(first.blocks(RingAction.RING))
        assertNull(first.reserve(9))
        val reserved=requireNotNull(first.reserve(10))
        assertTrue(first.blocks(RingAction.RING))
        assertTrue(first.blocks(RingAction.CHECK))
        assertFalse(first.blocks(RingAction.STOP))
        assertNull(first.reserve(11))
        val bound=first.bind(reserved.token,123)
        val restarted=UpdateHandoffGate(disk,{9L})
        assertEquals(bound,restarted.current())
        assertTrue(restarted.blocks(RingAction.RING))
        assertFalse(restarted.blocks(RingAction.STOP))
        assertFalse(restarted.matches(bound.token,124))
        assertTrue(restarted.matches(bound.token,123))
        assertFalse(restarted.release("00000000-0000-0000-0000-000000000000"))
        assertTrue(restarted.blocks(RingAction.RING))
        assertTrue(restarted.release(bound.token))
        assertFalse(restarted.blocks(RingAction.RING))
    }
    @Test fun successfulUpgradeAllowsNewCommandsWithoutWaitingForActivity() {
        val disk=Memory();val before=UpdateHandoffGate(disk,{9L})
        val row=before.reserve(10)!!
        before.bind(row.token,41)
        val upgraded=UpdateHandoffGate(disk,{10L})
        assertTrue(upgraded.installed(row))
        assertFalse(upgraded.blocksNewSound())
        assertTrue(upgraded.release(row.token))
        val next=upgraded.reserve(11)!!
        assertNotEquals(row.token,next.token)
        assertFalse(upgraded.release(row.token))
    }
    @Test fun unreadableSafetyRecordFailsClosedExceptStop() {
        val disk=object:UpdateHandoffPersistence{
            override fun load():UpdateHandoff?=error("unreadable")
            override fun save(value:UpdateHandoff?){}
        }
        val gate=UpdateHandoffGate(disk,{9L})
        assertTrue(gate.blocks(RingAction.RING))
        assertTrue(gate.blocks(RingAction.CHECK))
        assertFalse(gate.blocks(RingAction.STOP))
    }
}
