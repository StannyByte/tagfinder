package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class SoundCheckAdmissionTest {
    @Test fun onlyIdleColdOrAlreadyReadyCheckPermitted() {
        assertTrue(SoundCheckAdmission.permitted(false,false,false,false,false))
        assertTrue(SoundCheckAdmission.permitted(false,false,false,true,true))
        assertFalse(SoundCheckAdmission.permitted(false,false,false,true,false))
        assertFalse(SoundCheckAdmission.permitted(true,false,false,false,true))
        assertFalse(SoundCheckAdmission.permitted(false,true,false,false,true))
        assertFalse(SoundCheckAdmission.permitted(false,false,true,false,true))
    }
}
