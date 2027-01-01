package dev.stannybyte.tiledogs

/** Only an advertised protocol capability, never proof of a working download. */
enum class ProgrammableSoundCapability(internal val diagnosticCode: String) {
    UNKNOWN("TPS_UNKNOWN"),
    NOT_ADVERTISED("TPS_NOT_ADVERTISED"),
    ADVERTISED("TPS_ADVERTISED"),
}

/** Only explicit selected CHECK; never compete with unresolved sound safety
 * or open a cold connection during nearby preparation. */
internal object SoundCheckAdmission {
    fun permitted(pendingSafety: Boolean, stopping: Boolean, active: Boolean,
                  preparing: Boolean, selectedReady: Boolean): Boolean =
        !pendingSafety && !stopping && !active && (!preparing || selectedReady)
}
