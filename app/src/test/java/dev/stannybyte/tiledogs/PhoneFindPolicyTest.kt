package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class PhoneFindPolicyTest {
    private val owner=ReadyAssignment("synthetic-owner",2)

    @Test fun respectsSilentVibrateAndDoNotDisturbWithoutOverride(){
        assertTrue(PhoneFindPolicy.audible(true,5,true))
        assertFalse(PhoneFindPolicy.audible(false,5,true))
        assertFalse(PhoneFindPolicy.audible(true,0,true))
        assertFalse(PhoneFindPolicy.audible(true,5,false))
    }

    @Test fun android17BackgroundAudioGateRequiresVisibleStartAndActiveService(){
        assertTrue(PhoneFindPolicy.audioAllowed(36,false,true))
        assertFalse(PhoneFindPolicy.audioAllowed(36,false,false))
        assertTrue(PhoneFindPolicy.audioAllowed(37,true,true))
        assertFalse(PhoneFindPolicy.audioAllowed(37,false,true))
        assertFalse(PhoneFindPolicy.audioAllowed(37,true,false))
    }

    @Test fun oneChosenTrackerFirstPressPlaysSecondStopsAndNoThirdIsAccepted(){
        var at=1_000L
        val policy=PhoneFindSessionPolicy({at})
        assertTrue(policy.begin(owner))
        assertFalse(policy.begin(ReadyAssignment("other",2)))
        assertEquals(PhoneFindEventDecision.IGNORED,policy.acceptEvent(ReadyAssignment("other",2)))
        assertEquals(PhoneFindEventDecision.IGNORED,policy.acceptEvent(owner.copy(assignmentRevision=3)))
        assertEquals(PhoneFindEventDecision.PLAY_TONE,policy.acceptEvent(owner))
        assertTrue(policy.toneActive)
        assertEquals(1,policy.eventCount)
        at+=500L
        assertEquals(PhoneFindEventDecision.STOP_TONE_AND_SESSION,policy.acceptEvent(owner))
        assertFalse(policy.toneActive)
        assertFalse(policy.active)
        assertEquals("SECOND_PRESS",policy.endReason)
        assertEquals(PhoneFindEventDecision.IGNORED,policy.acceptEvent(owner))
        assertNull(policy.expiredAt())
    }

    @Test fun sessionAndToneTimeoutsAreBoundedAndTerminal(){
        var at=10_000L
        val timeout=5_000L
        val policy=PhoneFindSessionPolicy({at},timeoutMs=timeout)
        assertTrue(policy.begin(owner))
        assertNull(policy.expiredAt())
        at+=timeout-1L
        assertNull(policy.expiredAt())
        at+=1L
        assertEquals("SESSION_TIMEOUT",policy.expiredAt())
        assertFalse(policy.active)
        assertNull(policy.expiredAt())

        val tone=PhoneFindSessionPolicy({at},timeoutMs=60_000L)
        assertTrue(tone.begin(owner))
        assertEquals(PhoneFindEventDecision.PLAY_TONE,tone.acceptEvent(owner))
        at+=PhoneFindPolicy.TONE_TOTAL_MS-1L
        assertNull(tone.expiredAt())
        at+=1L
        assertEquals("TONE_FINISHED",tone.expiredAt())
        assertFalse(tone.active)
        assertFalse(tone.toneActive)
    }

    @Test fun stopConsumesSessionAndABoundedSessionArmNeedsTwoExactEvents(){
        var current=true
        val delivered=mutableListOf<ReadyAssignment>()
        val arm=requireNotNull(ReversePressTestArm.create(owner,true,true,true,{current},
            {delivered.add(it)},maxDeliveries=ReversePressTestArm.SESSION_MAX_DELIVERIES))
        assertTrue(arm.canObserve(owner))
        assertTrue(arm.deliver(owner))
        assertTrue(arm.canObserve(owner))
        assertTrue(arm.deliver(owner))
        assertFalse(arm.canObserve(owner))
        assertFalse(arm.deliver(owner))
        assertEquals(listOf(owner,owner),delivered)

        val policy=PhoneFindSessionPolicy({1_000L})
        assertTrue(policy.begin(owner))
        policy.stop("USER_STOP")
        assertFalse(policy.active)
        assertFalse(policy.toneActive)
        assertEquals("USER_STOP",policy.endReason)
        assertTrue(policy.begin(owner))
        assertEquals(PhoneFindEventDecision.PLAY_TONE,policy.acceptEvent(owner))
    }
}
