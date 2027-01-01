package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class RingCommandPolicyTest {
    @Test fun ringAlwaysSendsInstalledFindToneWithConfiguredVolumeAndOptionalDuration() {
        val high=RingSettings(RingVolume.HIGH,15)
        assertArrayEquals(byteArrayOf(5,2,1,3),RingCommandPolicy.command(high,false))
        assertArrayEquals(byteArrayOf(5,2,1,3,15),RingCommandPolicy.command(high,true))
        val low=RingSettings(RingVolume.LOW,5)
        assertArrayEquals(byteArrayOf(5,2,1,1,5),RingCommandPolicy.command(low,true))
        val medium=RingSettings(RingVolume.MEDIUM,30)
        assertArrayEquals(byteArrayOf(5,2,1,2,30),RingCommandPolicy.command(medium,true))
        assertThrows(IllegalArgumentException::class.java) { RingSettings(durationSeconds=255) }
    }

    @Test fun ordinarySongCapabilityRequiresFullReadyReplyAndFlag() {
        assertFalse(RingCommandPolicy.ordinarySongSupported(byteArrayOf(20,8)))
        assertTrue(RingCommandPolicy.ordinarySongSupported(byteArrayOf(20,8,0,0,0,0,0,0)))
        assertFalse(RingCommandPolicy.ordinarySongSupported(byteArrayOf(20,0,0,0,0,0,0,0)))
    }

    @Test fun recoveryAndStopTimingFollowConfiguredDuration() {
        val short=RingSettings(RingVolume.HIGH,3)
        val config=RingSettings(RingVolume.HIGH,15)
        assertEquals(3,RingCommandPolicy.recoverySeconds(short))
        assertEquals(15,RingCommandPolicy.recoverySeconds(config))
        assertEquals(14900L,RingCommandPolicy.stopDelay(config,1000L,1100L))
        assertEquals(4000L,RingCommandPolicy.stopDelay(short,1000L,0L))
        assertEquals(0L,RingCommandPolicy.stopDelay(short,1000L,4000L))
        assertEquals(0L,RingCommandPolicy.stopDelay(short,1000L,5000L))
    }
}
