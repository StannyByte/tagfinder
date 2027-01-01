package dev.stannybyte.tiledogs

import java.util.Locale
import java.util.UUID

/** Metadata is safe for UI; neither address nor key is printed by toString. */
class CollarGrant(
    val id: String,
    val title: String,
    address: String?,
    private val key: ByteArray,
) : AutoCloseable {
    val address = address?.uppercase(Locale.ROOT)
    init {
        require(id.isNotBlank() && id.length <= 128)
        require(title.isNotBlank() && title.length <= 100)
        require(this.address == null || ADDRESS.matches(this.address))
        require(key.size == 16)
    }
    fun keyCopy(): ByteArray = key.copyOf()
    override fun close() = key.fill(0)
    override fun toString() = "CollarGrant(redacted)"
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
    val ringSound: RingSound = RingSound.FIND,
    val verifiedRingSounds: Set<RingSound> = emptySet(),
) {
    override fun toString() = "DogCollar(redacted)"
}

/** No cloud-account passwords or broad HA credentials belong in the store. */
class EnrolledCollar(
    val dog: DogCollar,
    val grant: CollarGrant,
) : AutoCloseable {
    override fun close() = grant.close()
    override fun toString() = "EnrolledCollar(redacted)"
    companion object {
        fun new(grant: CollarGrant): EnrolledCollar =
            EnrolledCollar(DogCollar(UUID.randomUUID().toString(),grant.title,grant.id),grant)
    }
}

enum class RingAction { CHECK, RING, STOP }
enum class ConnectionPhase {
    NOT_CONFIGURED, IDLE, SCANNING, RETRYING, OUT_OF_RANGE, CONNECTING, AUTHENTICATING,
    SENDING, DEVICE_ACKNOWLEDGED, FAILED, STOP_UNCONFIRMED
}

class OperationFailure(val reason: String, val code: String = "UNCONFIRMED") : Exception(reason)
