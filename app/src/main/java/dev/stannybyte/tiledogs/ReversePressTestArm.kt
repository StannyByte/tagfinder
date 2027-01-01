package dev.stannybyte.tiledogs

/** Deliberately test-only, one explicit owner-selected legacy assignment.
 * No durable opt-in, model guessing, unverified SOS interpretation, physical
 * audio or config/press-action write in the BLE layer. A later caller can use
 * an authenticated event for a local alert only after real-device validation.
 */
internal class ReversePressTestArm private constructor(
    val assignment:ReadyAssignment,
    private val isCurrent:()->Boolean,
    private val onVerifiedDoublePress:(ReadyAssignment)->Unit,
    private val maxDeliveries:Int=1,
) {
    private var delivered=0
    private var revoked=false

    @Synchronized fun canObserve(target:ReadyAssignment):Boolean {
        if(target!=assignment||delivered>=maxDeliveries||revoked)return false
        // Once a revision/consent change is observed, an old arm must never
        // revive after a UI recreation, foreground resume or new assignment.
        if(!runCatching(isCurrent).getOrDefault(false))revoked=true
        return !revoked
    }

    /** Called only after the selected owner channel's next directional MIC
     * has verified the exact double-press shape. Consume the explicit consent
     * before delivering a payload-free callback. Never send BLE traffic.
     * A single-use arm (default) is consumed by its first callback. An explicit
     * phone-find session arm allows exactly one further event to stop its tone. */
    @Synchronized fun deliver(target:ReadyAssignment):Boolean {
        if(!canObserve(target))return false
        delivered++
        val ok=runCatching{onVerifiedDoublePress(assignment)}.isSuccess
        if(!ok||delivered>=maxDeliveries)revoked=true
        return ok
    }

    companion object {
        const val SESSION_MAX_DELIVERIES=2
        fun create(
            assignment:ReadyAssignment,
            confirmedLegacyNoSos:Boolean,
            confirmedRingPhonePressAction:Boolean,
            explicitOptIn:Boolean,
            isCurrent:()->Boolean,
            onVerifiedDoublePress:(ReadyAssignment)->Unit,
            maxDeliveries:Int=1,
        ):ReversePressTestArm? {
            if(!confirmedLegacyNoSos||!confirmedRingPhonePressAction||!explicitOptIn)return null
            require(maxDeliveries in 1..SESSION_MAX_DELIVERIES)
            if(!runCatching(isCurrent).getOrDefault(false))return null
            return ReversePressTestArm(assignment,isCurrent,onVerifiedDoublePress,maxDeliveries)
        }
    }
}
