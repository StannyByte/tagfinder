package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class RingSafetyPolicyTest {
    @Test fun capabilityGatesFiniteDurationAndOrdinaryFindTone() {
        val ready=ByteArray(10).also { it[9]=2 }
        assertTrue(TileProtocol.supportsTimedSong(ready))
        assertFalse(TileProtocol.supportsTimedSong(ByteArray(9)))
        assertFalse(TileProtocol.supportsTimedSong(ByteArray(10)))
        assertArrayEquals(byteArrayOf(5,2,1,3,15),TileProtocol.ringCommand(RingSettings(),true))
        assertArrayEquals(byteArrayOf(5,2,1,3),TileProtocol.ringCommand(RingSettings(),false))
        assertArrayEquals(byteArrayOf(5,2,1,1,5),TileProtocol.ringCommand(RingSettings(RingVolume.LOW,5),true))
        assertThrows(IllegalArgumentException::class.java) { RingSettings(durationSeconds=255) }
    }

    @Test fun expiredRecordNeedsExplicitDiscardAfterDeadline() {
        val pending=PendingRingSafety.create("synthetic-item",1,1000L,15)
        assertFalse(pending.canDiscard(30999L))
        assertFalse(pending.canDiscard(31000L))
        assertTrue(pending.canDiscard(31001L))
    }

    @Test fun stopRecoveryCannotSurviveOldOrChangedClockWindow() {
        val pending=PendingRingSafety.create("synthetic-item",3,1000L,15)
        assertEquals(30000L,pending.remainingRecovery(1000L))
        assertEquals(15000L,pending.remainingRecovery(16000L))
        assertEquals(0L,pending.remainingRecovery(31000L))
        assertEquals(0L,pending.remainingRecovery(31001L))
        assertEquals(0L,pending.remainingRecovery(500L))
    }
}
