package dev.stannybyte.tiledogs

import org.json.JSONObject

/** Optional product data from an owner-authorized account detail, not a BLE
 * capability claim. Retrieval time labels the snapshot, not physical status. */
data class TrackerDeviceInfo(
    val fetchedAt: Long,
    val model: String? = null,
    val family: String? = null,
    val hardware: String? = null,
    val firmware: String? = null,
    val batteryReplacedAt: Long? = null,
    val lost: Boolean? = null,
    val lostAt: Long? = null,
    val hidden: Boolean? = null,
    val inactive: Boolean? = null,
) {
    init {
        require(fetchedAt >= TrackerDeviceInfoCodec.MIN_DATE_MS)
        require(model == null || model in TrackerDeviceInfoCodec.models)
        require(family == null || family in TrackerDeviceInfoCodec.families)
        require(hardware == null || TrackerDeviceInfoCodec.version.matches(hardware))
        require(firmware == null || TrackerDeviceInfoCodec.version.matches(firmware))
        require(batteryReplacedAt == null || batteryReplacedAt in TrackerDeviceInfoCodec.MIN_DATE_MS..fetchedAt)
        require(lostAt == null || (lost == true && lostAt in TrackerDeviceInfoCodec.MIN_DATE_MS..fetchedAt))
    }
    val hasData: Boolean get() = listOf(model, family, hardware, firmware, batteryReplacedAt,
        lost, hidden, inactive).any { it != null }
    override fun toString() = "TrackerDeviceInfo(redacted)"
}

internal object TrackerDeviceInfoCodec {
    const val MIN_DATE_MS = 1_357_084_800_000L
    val models = setOf("Tile Mate", "Tile Pro", "Tile Slim", "Tile Sticker")
    val families = setOf("Keys", "Wallet", "Bag", "Luggage", "Purse", "Other", "Pet")
    val version = Regex("[0-9]{1,4}(?:\\.[0-9]{1,4}){1,3}")

    /** A malformed optional field is ignored, not allowed to disrupt the
     * existing owner grant/location/battery data. Never coerce wire types. */
    fun parse(row: JSONObject?, now: Long): TrackerDeviceInfo? {
        if (row == null) return null
        fun int(name: String): Long? = when (val value = row.opt(name)) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }
        val fetchedAt = int("fetchedAt")?.takeIf { it in MIN_DATE_MS..now + 60_000L } ?: return null
        fun text(name: String) = row.opt(name) as? String
        fun timestamp(name: String) = int(name)?.takeIf { it in MIN_DATE_MS..fetchedAt }
        val lost = row.opt("lost") as? Boolean
        return TrackerDeviceInfo(
            fetchedAt = fetchedAt,
            model = text("model")?.takeIf { it in models },
            family = text("family")?.takeIf { it in families },
            hardware = text("hardware")?.takeIf(version::matches),
            firmware = text("firmware")?.takeIf(version::matches),
            batteryReplacedAt = timestamp("batteryReplacedAt"),
            lost = lost,
            lostAt = timestamp("lostAt")?.takeIf { lost == true },
            hidden = row.opt("hidden") as? Boolean,
            inactive = row.opt("inactive") as? Boolean,
        ).takeIf { it.hasData }
    }

    fun write(info: TrackerDeviceInfo): JSONObject = JSONObject()
        .put("fetchedAt", info.fetchedAt).put("model", info.model).put("family", info.family)
        .put("hardware", info.hardware).put("firmware", info.firmware)
        .put("batteryReplacedAt", info.batteryReplacedAt).put("lost", info.lost)
        .put("lostAt", info.lostAt).put("hidden", info.hidden).put("inactive", info.inactive)

    /** Use complete snapshots: don't give a stale field a fresh retrieval
     * timestamp when it was absent from the newer response. */
    fun newer(old: TrackerDeviceInfo?, fresh: TrackerDeviceInfo?): TrackerDeviceInfo? =
        fresh?.takeIf { it.hasData && (old == null || it.fetchedAt >= old.fetchedAt) } ?: old
}
