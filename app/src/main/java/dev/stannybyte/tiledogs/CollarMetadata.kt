package dev.stannybyte.tiledogs

import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

/** Phone coordinates from a real owner-matched sighting, not coordinates from the Tile. */
data class PhoneSighting(
    val latitude: Double,
    val longitude: Double,
    val accuracyMetres: Float,
    val fixAt: Long,
    val seenAt: Long,
) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
        require(accuracyMetres.isFinite() && accuracyMetres > 0f)
        require(fixAt > 0 && seenAt > 0 && abs(fixAt - seenAt) <= MAX_FIX_GAP_MS)
    }
    override fun toString() = "PhoneSighting(redacted)"
    companion object { const val MAX_FIX_GAP_MS = 30_000L }
}

enum class BatterySource { STANDARD_BLE, OWNER_ACCOUNT }
enum class BatteryStatus { HEALTHY, LOW, DEAD }

data class BatteryReading(
    val source: BatterySource,
    val observedAt: Long,
    val percent: Int? = null,
    val status: BatteryStatus? = null,
) {
    init {
        require(observedAt > 0)
        require(when (source) {
            BatterySource.STANDARD_BLE -> percent != null && percent in 0..100 && status == null
            BatterySource.OWNER_ACCOUNT -> percent == null && status != null
        })
    }
}

/** Provider input only from existing authorised session AFTER a successful read.
 * Never initiate a GATT connection, guess percent, or interpret unrelated bytes. */
internal object BatteryCapability {
    val SERVICE = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    val LEVEL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

    fun standard(service: UUID, characteristic: UUID, successful: Boolean,
                 bytes: ByteArray?, observedAt: Long): BatteryReading? {
        if (!successful || service != SERVICE || characteristic != LEVEL ||
            bytes?.size != 1 || observedAt <= 0L) return null
        val value = bytes[0].toInt() and 0xff
        return if (value <= 100) BatteryReading(BatterySource.STANDARD_BLE, observedAt, value) else null
    }

    fun account(reported: String?, observedAt: Long): BatteryReading? {
        if (observedAt <= 0L) return null
        val state = when (reported) {
            "NONE" -> BatteryStatus.HEALTHY
            "LEVEL2" -> BatteryStatus.LOW
            "LEVEL1" -> BatteryStatus.DEAD
            else -> return null
        }
        return BatteryReading(BatterySource.OWNER_ACCOUNT, observedAt, status = state)
    }
}

/** Optional metadata, in the existing encrypted collar row, never in diagnostics. */
data class CollarMetadata(val location: PhoneSighting? = null, val battery: BatteryReading? = null) {
    override fun toString() = "TrackerMetadata(redacted)"
    fun withSighting(value: PhoneSighting?): CollarMetadata =
        if (value != null && (location == null || value.seenAt >= location.seenAt)) copy(location = value) else this

    fun withBattery(value: BatteryReading?): CollarMetadata =
        if (value != null && (battery == null || value.observedAt >= battery.observedAt)) copy(battery = value) else this
}

/** Backwards-compatible optional nested field. An invalid optional reading never loses the grant.
 * Call only within the encrypted collar vault. On replacement set CollarMetadata() explicitly. */
internal object CollarMetadataCodec {
    fun read(row: JSONObject): CollarMetadata {
        val meta = row.optJSONObject("metadata") ?: return CollarMetadata()
        val location = meta.optJSONObject("location")?.let { obj ->
            runCatching {
                PhoneSighting(obj.getDouble("latitude"), obj.getDouble("longitude"),
                    obj.getDouble("accuracyMetres").toFloat(), obj.getLong("fixAt"), obj.getLong("seenAt"))
            }.getOrNull()
        }
        val battery = meta.optJSONObject("battery")?.let { obj ->
            runCatching {
                val source = BatterySource.valueOf(obj.getString("source"))
                val percent = if (obj.has("percent") && !obj.isNull("percent")) {
                    // JSON getInt silently truncates some non-integers. Accept exactly an integer.
                    val n = obj.getDouble("percent")
                    require(n.isFinite() && n == n.toInt().toDouble())
                    n.toInt()
                } else null
                val status = if (obj.has("status") && !obj.isNull("status"))
                    BatteryStatus.valueOf(obj.getString("status")) else null
                BatteryReading(source, obj.getLong("observedAt"), percent, status)
            }.getOrNull()
        }
        return CollarMetadata(location, battery)
    }

    fun write(row: JSONObject, metadata: CollarMetadata): JSONObject {
        val meta = JSONObject()
        metadata.location?.let { loc ->
            meta.put("location", JSONObject().put("latitude", loc.latitude)
                .put("longitude", loc.longitude).put("accuracyMetres", loc.accuracyMetres.toDouble())
                .put("fixAt", loc.fixAt).put("seenAt", loc.seenAt))
        }
        metadata.battery?.let { bat ->
            meta.put("battery", JSONObject().put("source", bat.source.name)
                .put("percent", bat.percent).put("status", bat.status?.name)
                .put("observedAt", bat.observedAt))
        }
        return row.put("metadata", meta)
    }
}
