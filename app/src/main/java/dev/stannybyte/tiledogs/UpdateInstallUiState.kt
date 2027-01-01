package dev.stannybyte.tiledogs

internal enum class UpdateStage {
    CLEANING, PRIVATE_CHANNEL, IDLE, CHECKING, UP_TO_DATE, UNAVAILABLE,
    AVAILABLE, DOWNLOADING, READY, PREPARING_INSTALL, CONFIRM_INSTALL, INSTALLER_OPEN, PREVIOUS_HANDOFF, FINISHED
}

/** Project every received installer state, including an equal repeated
 * recovery state which StateFlow does not emit a second time. */
internal fun InstallEvent.updateStage():UpdateStage? = when(phase){
    InstallPhase.IDLE->null
    InstallPhase.STAGING->UpdateStage.PREPARING_INSTALL
    InstallPhase.WAITING->UpdateStage.INSTALLER_OPEN
    InstallPhase.CONFIRMATION->UpdateStage.CONFIRM_INSTALL
    InstallPhase.RECOVERY->UpdateStage.PREVIOUS_HANDOFF
    InstallPhase.FINISHED,InstallPhase.FAILED->UpdateStage.FINISHED
}
