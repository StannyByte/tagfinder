package dev.stannybyte.tiledogs

import java.util.Locale
import java.util.UUID

/** Role is a scoped observation at sign-in, not a perpetual account entitlement.
 * LEGACY is only for an already-enrolled profile loaded from an older vault.
 * SHARED denotes an inventory item whose owner differs, not a proven BLE grant.
 * New shared/unknown items are display-only until revocable access is verified.
 */
enum class AccountTrackerRole {
    OWNER, SHARED, UNKNOWN, LEGACY;

    val canPersistOfflineGrant: Boolean get() = this == OWNER || this == LEGACY
    val canEnroll: Boolean get() = this == OWNER
    /** Older vaults predate role capture; they are already enrolled locally. */
    val canUseOwnerTools: Boolean get() = this == OWNER || this == LEGACY
}

/** Metadata is safe for UI; neither address nor key is printed by toString. */
class CollarGrant(
    val id: String,
    val title: String,
    address: String?,
    private val key: ByteArray,
    val accountRole: AccountTrackerRole,
    val deviceInfo: TrackerDeviceInfo? = null,
) : AutoCloseable {
    val address = address?.uppercase(Locale.ROOT)
    init {
        require(id.isNotBlank() && id.length <= 128)
        require(title.isNotBlank() && title.length <= 100)
        require(this.address == null || ADDRESS.matches(this.address))
        require(key.size == 16)
        require(accountRole.canPersistOfflineGrant)
        require(deviceInfo == null || accountRole.canEnroll)
    }
    fun keyCopy(): ByteArray = key.copyOf()
    override fun close() = key.fill(0)
    override fun toString() = "TrackerGrant(redacted)"
    companion object {
        private val ADDRESS = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
    }
}

data class DogCollar(
    val id: String,
    val name: String,
    val transportId: String,
    val seenAt: Long? = null,
    val rssi: Int? = null,
    val photoRevision: String? = null,
    val assignmentRevision: Long = 0L,
    val phoneSighting: PhoneSighting? = null,
    val battery: BatteryReading? = null,
    val acknowledgements: List<TrackerAck> = emptyList(),
    val activityClearedAt: Long? = null,
    // RSSI timestamp belongs to an actual advertisement, not a later GATT ACK.
    val signalAt: Long? = if (rssi != null) seenAt else null,
    val deviceInfo: TrackerDeviceInfo? = null,
    // Local-only management; provider visibility and battery remain independent.
    val hiddenLocally: Boolean = false,
    val localBatteryReplacedAt: Long? = null,
    // Optional owner-authored "If found" note. Local only; never sent or encoded with IDs.
    val ownerContactNote: String? = null,
) {
    override fun toString() = "TrackerRecord(redacted)"
}

/** No cloud-account passwords or broad HA credentials belong in the store. */
class EnrolledCollar(
    val dog: DogCollar,
    val grant: CollarGrant,
) : AutoCloseable {
    override fun close() = grant.close()
    override fun toString() = "EnrolledTracker(redacted)"
    companion object {
        fun new(grant: CollarGrant): EnrolledCollar {
            require(grant.accountRole.canEnroll) { "New tracker ownership is not verified" }
            return EnrolledCollar(DogCollar(UUID.randomUUID().toString(),grant.title,grant.id,deviceInfo=grant.deviceInfo),grant)
        }
    }
}

enum class RingAction { CHECK, RING, STOP }
enum class ConnectionPhase {
    NOT_CONFIGURED, IDLE, SCANNING, RETRYING, OUT_OF_RANGE, CONNECTING, AUTHENTICATING,
    SENDING, DEVICE_ACKNOWLEDGED, FAILED, STOP_UNCONFIRMED
}

class OperationFailure(val reason: String, val code: String = "UNCONFIRMED") : Exception(reason)
