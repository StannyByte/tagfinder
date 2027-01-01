package dev.stannybyte.tiledogs

import org.json.JSONObject
import java.util.Base64
import java.util.UUID

/** Ephemeral, UI-safe inventory entry. A selection ID is generated on-device
 * and cannot be used as a raw vendor device identity or copied grant. */
internal data class AccountTrackerChoice(
    val selectionId: String,
    val title: String,
    val role: AccountTrackerRole,
    val canEnroll: Boolean,
) {
    override fun toString() = "AccountTrackerChoice(redacted)"
}

/** A read-only account member with a grant only for positively matched
 * owner evidence. No account IDs, relation objects or raw provider response. */
internal class AccountInventoryEntry(
    val id: String,
    val title: String,
    val role: AccountTrackerRole,
    val grant: CollarGrant?,
) : AutoCloseable {
    init {
        require(role != AccountTrackerRole.LEGACY)
        require(grant == null || (role.canEnroll && grant.accountRole == role && grant.id == id))
    }

    fun choice(): AccountTrackerChoice =
        AccountTrackerChoice(UUID.randomUUID().toString(), title, role, grant != null)

    override fun close() { grant?.close() }
    override fun toString() = "AccountInventoryEntry(redacted)"
}

/** Defensive boundary independent from Python. Invalid/malicious shared keys
 * or duplicate/mismatched identities fail closed before local vault writes. */
internal object AccountInventoryCodec {
    private const val MAX_ROWS = 32
    private const val MAX_JSON_CHARS = 65_536

    fun decode(json: String): List<AccountInventoryEntry> {
        val parsed = ArrayList<AccountInventoryEntry>()
        try {
            require(json.length in 2..MAX_JSON_CHARS)
            val response = JSONObject(json)
            when (response.getString("status")) {
                "invalid_auth" -> throw OperationFailure(
                    "Tile sign-in was rejected. Check your account details.", "AUTH_INVALID")
                "unavailable" -> throw OperationFailure(
                    "Tile account service is unavailable. Check your connection and try again.", "AUTH_SERVICE")
                "ok" -> Unit
                else -> throw OperationFailure(
                    "Tile account service returned an unexpected response.", "AUTH_RESPONSE")
            }
            val array = response.getJSONArray("collars")
            if (array.length() == 0) throw OperationFailure(
                "No compatible trackers were provided by your Tile account.", "AUTH_NO_TRACKERS")
            require(array.length() <= MAX_ROWS)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val id = item.get("id") as String
                val title = item.get("title") as String
                require(id.matches(Regex("^[0-9a-f]{16}$")))
                require(title.isNotBlank() && title.length <= 100)
                val role = when (item.get("role") as String) {
                    "owner" -> AccountTrackerRole.OWNER
                    "shared" -> AccountTrackerRole.SHARED
                    "unknown" -> AccountTrackerRole.UNKNOWN
                    else -> throw IllegalArgumentException()
                }
                require(role.canEnroll || !item.has("authKey"))
                var grant: CollarGrant? = null
                if (item.has("authKey")) {
                    val encoded = item.get("authKey") as String
                    require(encoded.length == 24)
                    val raw = Base64.getDecoder().decode(encoded)
                    try {
                        require(raw.size == 16 && Base64.getEncoder().encodeToString(raw) == encoded)
                        val info = TrackerDeviceInfoCodec.parse(item.optJSONObject("deviceInfo"), System.currentTimeMillis())
                        grant = CollarGrant(id, title, null, raw, role, info)
                    } catch (e: Exception) {
                        raw.fill(0)
                        throw e
                    }
                }
                try { parsed.add(AccountInventoryEntry(id, title, role, grant)) }
                catch (e: Exception) { grant?.close(); throw e }
            }
            require(parsed.map { it.id }.toSet().size == parsed.size)
            return parsed
        } catch (e: Exception) {
            parsed.forEach { it.close() }
            if (e is OperationFailure) throw e
            throw OperationFailure("Tile returned invalid tracker permissions.", "AUTH_INVALID_GRANT")
        }
    }
}
