package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class RingSoundPolicyTest {
    @Test fun findDefaultPayloadAndDurationUnaffected() {
        val find=RingSettings(RingVolume.HIGH,15)
        assertEquals(RingSound.FIND,find.sound)
        assertArrayEquals(byteArrayOf(5,2,1,3),RingSoundPolicy.command(find,false))
        assertArrayEquals(byteArrayOf(5,2,1,3,15),RingSoundPolicy.command(find,true))
        RingSoundPolicy.requireCompatible(find.sound,false,false)
        assertEquals(15,RingSoundPolicy.recoverySeconds(find))
        assertEquals(14900L,RingSoundPolicy.stopDelay(find,1000L,1100L))
    }
    @Test fun physicallyProvedShortBeepStaysLowAndBoundedWithoutTimedOrFallback() {
        val beep=RingSettings(RingVolume.HIGH,30,RingSound.ONE_BIP)
        RingSoundPolicy.requireCompatible(beep.sound,true,false)
        assertArrayEquals(byteArrayOf(5,2,0x0d,1),RingSoundPolicy.command(beep,false))
        assertThrows(OperationFailure::class.java){RingSoundPolicy.requireCompatible(beep.sound,false,false)}
        assertThrows(OperationFailure::class.java){RingSoundPolicy.requireCompatible(beep.sound,true,true)}
        assertThrows(IllegalArgumentException::class.java){RingSoundPolicy.command(beep,true)}
        assertEquals(3,RingSoundPolicy.recoverySeconds(beep))
        assertEquals(1000L,RingSoundPolicy.acknowledgementLimit(beep,5000L))
        assertEquals(200L,RingSoundPolicy.acknowledgementLimit(beep,200L))
        assertEquals(0L,RingSoundPolicy.stopDelay(beep,1000L,1100L))
        assertFalse(RingSoundPolicy.ordinarySongSupported(byteArrayOf(20,8)))
        assertTrue(RingSoundPolicy.ordinarySongSupported(byteArrayOf(20,8,0,0,0,0,0,0)))
    }
    @Test fun fiveDocumentedBeepFramesAndStrictStopDeadline() {
        val choices=RingSound.entries.filter{it.builtInBeep}
        assertEquals(5,choices.size)
        choices.forEachIndexed{index,sound->
            val config=RingSettings(sound=sound)
            assertArrayEquals(byteArrayOf(5,2,(0x0d+index).toByte(),1),RingSoundPolicy.command(config,false))
            assertFalse(selectableRingSound(sound,emptySet()))
            assertTrue(selectableRingSound(sound,setOf(sound)))
            if(index>0){
                assertEquals(900L,RingSoundPolicy.stopDelay(config,1000L,1050L))
                assertEquals(300L,RingSoundPolicy.stopDelay(config,1000L,1700L))
                assertEquals(0L,RingSoundPolicy.stopDelay(config,1000L,2000L))
            }
        }
    }
    @Test fun previewProofRequiresExactAssignmentSoundSerialBothAcksAndOwnerConfirmation() {
        val target=ReadyAssignment("synthetic",7L)
        val first=SoundPreview(12L,target,RingSound.TWO_BIP)
        assertFalse(first.stopAcknowledged(12L).confirms(target,RingSound.TWO_BIP,true))
        val ring=first.ringAcknowledged(12L)
        assertFalse(ring.stopAcknowledged(13L).confirms(target,RingSound.TWO_BIP,true))
        assertFalse(ring.failed(12L).stopAcknowledged(12L).confirms(target,RingSound.TWO_BIP,true))
        val done=ring.stopAcknowledged(12L)
        assertTrue(done.confirms(target,RingSound.TWO_BIP,true))
        assertFalse(done.confirms(target,RingSound.TWO_BIP,false))
        assertFalse(done.confirms(target.copy(assignmentRevision=8L),RingSound.TWO_BIP,true))
        assertFalse(done.confirms(target,RingSound.THREE_BIP,true))
    }
}
