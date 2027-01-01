package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class UpdateInstallUiStateTest {
    @Test fun equalRecoveryEventsStillProjectBackToRecoveryAfterEveryCancel(){
        val event=InstallEvent(InstallPhase.RECOVERY,"Android hasn't released the installer yet. Try again.")
        var stage=UpdateStage.PREVIOUS_HANDOFF
        repeat(3){
            assertEquals(UpdateStage.PREVIOUS_HANDOFF,stage)
            stage=UpdateStage.CLEANING
            // Same state value may be suppressed by StateFlow. Model explicitly
            // projects the installer current event after cancel returns.
            stage=event.updateStage()?:stage
            assertEquals(UpdateStage.PREVIOUS_HANDOFF,stage)
        }
    }
    @Test fun terminalAndUnrelatedIdleEventsRemainDistinct(){
        assertNull(InstallEvent(InstallPhase.IDLE).updateStage())
        assertEquals(UpdateStage.CONFIRM_INSTALL,InstallEvent(InstallPhase.CONFIRMATION).updateStage())
        assertEquals(UpdateStage.INSTALLER_OPEN,InstallEvent(InstallPhase.WAITING).updateStage())
        assertEquals(UpdateStage.FINISHED,InstallEvent(InstallPhase.FINISHED).updateStage())
        assertEquals(UpdateStage.FINISHED,InstallEvent(InstallPhase.FAILED).updateStage())
    }
}
