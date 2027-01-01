package dev.stannybyte.tiledogs

/** Explicit opt-in, process-memory only and time bounded. No preferences,
 * background service, credentials or historical log replay. */
internal class LiveDiagnosticWindow(private val now: () -> Long) {
    @Volatile private var until = Long.MIN_VALUE
    fun set(enabled: Boolean) {
        val time = now()
        until = if (enabled) time.coerceAtMost(Long.MAX_VALUE - DURATION_MS) + DURATION_MS else Long.MIN_VALUE
    }
    fun enabled(): Boolean = now() < until
    companion object { const val DURATION_MS = 15L * 60_000L }
}

/** Narrow allowlist for the ADB-visible stream. Even an accidental arbitrary
 * uppercase error string/identifier is not copied into Logcat. Only known
 * app stages and bounded numeric Android status/attempt codes. */
internal object LiveDiagnosticCodes {
    private val fixed = setOf(
        "STARTED", "NEARBY_DENIED", "NEARBY_GRANTED", "STARTED_BALANCED", "STARTED_BOOST", "STARTED_PULSE", "COMPLETE",
        "REVERSE_DOUBLE_TEST_VERIFIED", "REVERSE_SINGLE_IGNORED", "REVERSE_TEST_NOT_ARMED", "REVERSE_TEST_MALFORMED",
        "TKA_CHECK_VERIFIED", "TKA_RESPONSE_WRITTEN", "TKA_RESPONSE_NOT_ALLOWED", "TKA_RESPONSE_FAILED",
        "READY_TKA_LEASE_UNAVAILABLE", "READY_TKA_LIMIT", "READY_TKA_NOT_NEGOTIATED", "READY_TKA_MALFORMED",
        "READY_CHANNEL_CLOSE_0", "READY_CHANNEL_CLOSE_1", "READY_CHANNEL_CLOSE_2", "READY_CHANNEL_CLOSE_3", "READY_CHANNEL_CLOSE_UNKNOWN",
        "READY_CONTROL_WRONG_CID", "READY_CONTROL_MIC_FAILED", "READY_CONTROL_MALFORMED", "READY_CONTROL_UNKNOWN",
        "ACK_VERIFIED", "ACTIVITY_SAVE_FAILED", "AUTH_CHANNEL", "AUTH_SRES", "AUTO_STOP", "BT_OFF", "BT_UNAVAILABLE",
        "CANCELLED", "CHECK_READY_LOST", "COLD_LINK", "COMMAND_ACK", "COMMAND_ACTIVE", "FAILED",
        "GATT_COMMAND_MISSING", "GATT_CONNECT_UNAVAILABLE", "GATT_LOST_DURING_RING", "GATT_NOTIFY", "GATT_NOTIFY_MODE",
        "GATT_REPLY_MISSING", "GATT_SERVICES", "GATT_SUBSCRIBE", "GATT_WRITE", "GATT_WRITE_MODE",
        "NO_RING_RECORD", "OWNER_DISCARDED_EXPIRED_RECORD", "PERMISSION_REQUIRED", "PRE_COMMAND_CONNECTION",
        "READY_AUTHENTICATED", "READY_INVALIDATED", "READY_INVALIDATED_BEFORE_SEND", "READY_LEASE_EXPIRED", "READY_LINK_LOST", "READY_UNSOLICITED_REPLY", "READY_LINK_INVALIDATED", "READY_GATT_CLOSE_UNKNOWN",
        "READY_LINK_USED", "READY_NO_FRESH_ADVERT", "READY_PREPARE_FAILED", "READY_SETUP_TIMEOUT", "READY_STALE_COLD_FALLBACK", "RECOVERY_ACTIVE",
        "RECOVERY_EXPIRED", "RECOVERY_TIMEOUT", "REPLY_MIC", "REPLY_UNEXPECTED", "RING_LINK_LOST", "SAFETY_RECORD_UNCLEARED",
        "SCAN_NO_OWNER_MATCH", "SIGHTING_SAVE_FAILED", "STALE_ASSIGNMENT", "STOP_LINK_LOST", "STOP_UNCONFIRMED",
        "TIMEOUT_SCANNING", "TIMEOUT_CONNECTING", "TIMEOUT_AUTHENTICATING", "TIMEOUT_SENDING", "TIMEOUT_STOP", "UNCONFIRMED",
        "USER_REQUEST", "VAULT_INVALID", "VAULT_WRITE_FAILED", "TPS_ADVERTISED", "TPS_NOT_ADVERTISED", "TPS_UNKNOWN",
    )
    private val status = Regex("^(GATT_(CLOSE|CONNECT|SERVICES|DESCRIPTOR|WRITE)|READY_GATT_CLOSE|SCAN_FAILED)_[0-9]{1,4}$")
    fun filter(code: String): String {
        if (code in fixed || status.matches(code)) return code
        val retry = code.substringBeforeLast('_', "")
        val attempt = code.substringAfterLast('_', "")
        return if (attempt in setOf("1", "2") && (retry in fixed || status.matches(retry))) code else "REDACTED"
    }
}
