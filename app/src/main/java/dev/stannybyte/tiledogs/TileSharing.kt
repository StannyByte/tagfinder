package dev.stannybyte.tiledogs

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

/**
 * Owner-side Tile sharing policy, codec and Python bridge.
 *
 * Invite and unshare are an explicit experimental path using the ordinary
 * owner session. The official APK annotates signed headers on share routes,
 * but that alone does not prove the server rejects ordinary owner headers, so
 * no signed headers are fabricated. Read-only listing uses the existing
 * ordinary login and owner detail reads only. Accepting shares stays disabled
 * because shared roles cannot be enrolled or used offline yet. Emails, tokens,
 * keys and account UUIDs are never logged or persisted; relationship and
 * confirmation objects redact their toString.
 */

internal enum class SharingDirection { OUTGOING, INCOMING }

internal class SharingRelationship(
    val direction: SharingDirection,
    val mode: String,
    val pending: Boolean,
    val email: String?,
) {
    init {
        val outgoing = mode == "GRANTER" || mode == "INVITER"
        val incoming = mode == "GRANTEE" || mode == "INVITEE"
        require(
            (direction == SharingDirection.OUTGOING && outgoing) ||
                (direction == SharingDirection.INCOMING && incoming)
        )
        require(pending == (mode == "INVITER" || mode == "INVITEE"))
        require(email == null || SharingValidation.normaliseEmail(email) != null)
    }

    override fun toString() = "SharingRelationship(redacted)"
}

internal class SharingOutcome(
    val status: String,
    val relationships: List<SharingRelationship> = emptyList(),
) {
    override fun toString() = "SharingOutcome(status=$status)"
}

internal object SharingValidation {
    private const val MAX_EMAIL_LENGTH = 254
    private const val MAX_LOCAL_LENGTH = 64
    private const val MAX_TOKEN_LENGTH = 2048

    private val EMAIL = Regex(
        "^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@" +
            "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?" +
            "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$"
    )
    private val LOCAL = Regex("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+$")

    fun normaliseEmail(value: String?): String? {
        if (value == null) return null
        if (value.any { it.code < 32 || it.code == 127 }) return null
        val trimmed = value.trim()
        if (trimmed.length !in 3..MAX_EMAIL_LENGTH || trimmed.count { it == '@' } != 1) return null
        if (trimmed.any { it.code < 33 || it.code > 126 }) return null
        val at = trimmed.lastIndexOf('@')
        val local = trimmed.substring(0, at)
        val domain = trimmed.substring(at + 1)
        if (
            local.length !in 1..MAX_LOCAL_LENGTH ||
            !LOCAL.matches(local) ||
            local.startsWith(".") || local.endsWith(".") || ".." in local ||
            !EMAIL.matches(trimmed)
        ) return null
        val labels = domain.split('.')
        if (labels.size < 2 || labels.any {
                it.isEmpty() || it.length > 63 || it.startsWith("-") || it.endsWith("-")
            }) return null
        val tld = labels.last().lowercase(Locale.ROOT)
        if (tld.length < 2 || !(tld.all { it in 'a'..'z' } || (tld.startsWith("xn--") && tld.length >= 6))) {
            return null
        }
        return "$local@${domain.lowercase(Locale.ROOT)}"
    }

    fun sameEmail(left: String?, right: String?): Boolean =
        left != null && right != null && left.trim().equals(right.trim(), ignoreCase = true)

    fun normaliseToken(value: String?): String? {
        if (value == null) return null
        val trimmed = value.trim()
        if (trimmed.length !in 1..MAX_TOKEN_LENGTH) return null
        if (trimmed.any { it.code < 33 || it.code > 126 }) return null
        return trimmed
    }
}

internal object SharingPolicy {
    const val MUTATIONS_ENABLED = true
    const val ACCEPT_ENABLED = false
    const val EXPERIMENTAL_NOTE =
        "Experimental: owner-side invite and remove use Tag Finder's ordinary Tile account " +
            "session. Tile may reject this route or change its behaviour, so verify changes in " +
            "the official Tile/Life360 app. Read-only listing only reads account sharing details."
    const val UNAVAILABLE_REASON =
        "Sharing changes are unavailable in this build. Use the official Tile/Life360 app."
    const val READ_ONLY_NOTE =
        "Read-only listing checks sharing details returned by your Tile account. Nothing is changed."
    const val ACCEPT_UNAVAILABLE_REASON =
        "Accepting share links is unavailable in Tag Finder: shared trackers can't be enrolled " +
            "or used for offline tracking yet. Use the official Tile/Life360 app to accept a share."
    const val UNSHARE_CAVEAT =
        "Removing a cloud share does not reset the tracker's Bluetooth authorisation or erase " +
            "access already held offline by the recipient."

    fun canOpenSharing(role: AccountTrackerRole): Boolean = role.canUseOwnerTools

    fun mutationsAvailable(): Boolean = MUTATIONS_ENABLED

    fun acceptAvailable(): Boolean = MUTATIONS_ENABLED && ACCEPT_ENABLED

    fun inviteFailure(
        role: AccountTrackerRole,
        confirmed: Boolean,
        recipient: String?,
        ownEmail: String?,
        mutationsEnabled: Boolean = MUTATIONS_ENABLED,
    ): String? {
        if (!canOpenSharing(role)) return "NOT_OWNER"
        if (!confirmed) return "NOT_CONFIRMED"
        if (!mutationsEnabled) return "DISABLED"
        val normalised = SharingValidation.normaliseEmail(recipient) ?: return "INVALID_EMAIL"
        if (SharingValidation.sameEmail(normalised, ownEmail)) return "SELF_SHARE"
        return null
    }

    fun unshareFailure(
        role: AccountTrackerRole,
        confirmed: Boolean,
        recipient: String?,
        ownEmail: String?,
        mutationsEnabled: Boolean = MUTATIONS_ENABLED,
    ): String? {
        if (!canOpenSharing(role)) return "NOT_OWNER"
        if (!confirmed) return "NOT_CONFIRMED"
        if (!mutationsEnabled) return "DISABLED"
        val normalised = SharingValidation.normaliseEmail(recipient) ?: return "INVALID_EMAIL"
        if (SharingValidation.sameEmail(normalised, ownEmail)) return "SELF_SHARE"
        return null
    }

    fun acceptFailure(
        confirmed: Boolean,
        token: String?,
        mutationsEnabled: Boolean = MUTATIONS_ENABLED,
        acceptEnabled: Boolean = ACCEPT_ENABLED,
    ): String? {
        if (!confirmed) return "NOT_CONFIRMED"
        if (!mutationsEnabled || !acceptEnabled) return "ACCEPT_DISABLED"
        if (SharingValidation.normaliseToken(token) == null) return "INVALID_TOKEN"
        return null
    }
}

internal object SharingMessages {
    fun status(status: String): String = when (status) {
        "ok" -> "Read-only sharing list loaded."
        "invited" -> "Tile returned a pending invitation response for that email. Verify it in the official Tile/Life360 app before relying on it."
        "disabled", "DISABLED" -> SharingPolicy.UNAVAILABLE_REASON
        "accept_disabled", "ACCEPT_DISABLED" -> SharingPolicy.ACCEPT_UNAVAILABLE_REASON
        "invalid_email", "INVALID_EMAIL" -> "Enter a valid recipient email address."
        "self_share", "SELF_SHARE" -> "You can't share a tracker with your own account email."
        "already_shared" -> "This tracker already has an outgoing share or pending invite for that email."
        "not_shared" -> "That email isn't listed as a current outgoing share for this tracker."
        "not_owner", "NOT_OWNER" -> "Only the verified owner can manage sharing for this tracker."
        "invalid_target" -> "This tracker isn't available on the Tile account."
        "target_unavailable" -> "Tile didn't return owner details for this tracker."
        "invalid_token", "INVALID_TOKEN" -> "Enter a valid share token."
        "forbidden" -> "Tile refused this sharing request. Check that this account still owns the tracker and whether sharing is available for it."
        "rejected" -> "Tile rejected the sharing request. Nothing was sent again automatically; verify the current state in the official app before retrying."
        "invalid_auth" -> "Tile sign-in was rejected or expired. Check your account details."
        "unavailable" -> "Tile account service was unavailable or returned a server error. Nothing was sent again automatically; try again only if you choose."
        "NOT_CONFIRMED" -> "Confirm the sharing change first."
        else -> "Tile returned an unexpected sharing response."
    }

    fun listLoaded(count: Int): String =
        if (count == 0) "No current sharing relationships were returned for this tracker."
        else "Loaded $count sharing relationship${if (count == 1) "" else "s"}."

    fun inviteConfirmation(tileName: String, recipient: String): String =
        "Experimental owner-side invite: invite $recipient to access “$tileName” through the Tile " +
            "account? This uses your ordinary Tile session and changes who can use and locate the " +
            "tracker in Tile/Life360. Tag Finder sends no Bluetooth keys or passwords. " +
            SharingPolicy.UNSHARE_CAVEAT

    fun unshareConfirmation(tileName: String, recipient: String): String =
        "Experimental owner-side removal: stop sharing “$tileName” with $recipient in the Tile " +
            "account? This only requests cloud share removal. " + SharingPolicy.UNSHARE_CAVEAT

    fun acceptConfirmation(): String =
        "Accept this share link in the Tile account? Only accept links you requested or trust. " +
            "Accepting adds a shared tracker to the account; Tag Finder never accepts links automatically."
}

internal object SharingCodec {
    private const val MAX_JSON_CHARS = 65_536
    private const val MAX_RELATIONSHIPS = 64
    private val ALLOWED_STATUSES = setOf(
        "ok", "invited", "disabled", "accept_disabled", "invalid_email", "self_share",
        "already_shared", "not_shared", "not_owner", "invalid_target", "target_unavailable",
        "invalid_token", "forbidden", "rejected", "invalid_auth", "unavailable",
    )

    fun decode(raw: String?): SharingOutcome? {
        if (raw.isNullOrEmpty() || raw.length > MAX_JSON_CHARS) return null
        return try {
            val root = JSONObject(raw)
            val status = root.opt("status") as? String ?: return null
            if (status !in ALLOWED_STATUSES) return null
            if (status != "ok") {
                if (root.has("sharing")) return null
                return SharingOutcome(status)
            }
            val array = root.optJSONArray("sharing") ?: return null
            if (array.length() > MAX_RELATIONSHIPS) return null
            val rows = ArrayList<SharingRelationship>()
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: return null
                val direction = when (row.opt("direction") as? String) {
                    "outgoing" -> SharingDirection.OUTGOING
                    "incoming" -> SharingDirection.INCOMING
                    else -> return null
                }
                val mode = row.opt("mode") as? String ?: return null
                val pending = row.opt("pending") as? Boolean ?: return null
                val rawEmail = row.opt("email")
                val email = if (rawEmail == null || rawEmail == JSONObject.NULL) null else {
                    if (rawEmail !is String) return null
                    SharingValidation.normaliseEmail(rawEmail) ?: return null
                }
                rows.add(SharingRelationship(direction, mode, pending, email))
            }
            SharingOutcome(status, rows)
        } catch (_: Exception) {
            null
        }
    }
}

/** Python bridge serialised with owner sign-in, network and ringtone flows.
 * No credentials are stored; arguments live only for the foreground call. */
internal class TileSharingClient(context: Context) {
    private val appContext = context.applicationContext

    private suspend fun call(name: String, vararg args: Any?): String? = try {
        TilePythonRuntime.monitor.withLock {
            if (!Python.isStarted()) Python.start(AndroidPlatform(appContext))
            Python.getInstance().getModule("owner_sharing")
                .callAttr(name, *args).toString()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun list(email: String, password: String, tileId: String): SharingOutcome =
        withContext(Dispatchers.IO) {
            SharingCodec.decode(
                call("list_sharing_relationships", email.trim(), password, tileId)
            ) ?: SharingOutcome("unavailable")
        }

    suspend fun invite(
        email: String, password: String, tileId: String, recipient: String,
    ): SharingOutcome = withContext(Dispatchers.IO) {
        if (!SharingPolicy.mutationsAvailable()) return@withContext SharingOutcome("disabled")
        val normalised = SharingValidation.normaliseEmail(recipient)
            ?: return@withContext SharingOutcome("invalid_email")
        SharingCodec.decode(
            call("invite_tile_share", email.trim(), password, tileId, normalised)
        ) ?: SharingOutcome("unavailable")
    }

    suspend fun unshare(
        email: String, password: String, tileId: String, recipient: String,
    ): SharingOutcome = withContext(Dispatchers.IO) {
        if (!SharingPolicy.mutationsAvailable()) return@withContext SharingOutcome("disabled")
        val normalised = SharingValidation.normaliseEmail(recipient)
            ?: return@withContext SharingOutcome("invalid_email")
        SharingCodec.decode(
            call("unshare_tile_share", email.trim(), password, tileId, normalised)
        ) ?: SharingOutcome("unavailable")
    }

    suspend fun accept(email: String, password: String, token: String): SharingOutcome =
        withContext(Dispatchers.IO) {
            if (!SharingPolicy.acceptAvailable()) return@withContext SharingOutcome("accept_disabled")
            val normalised = SharingValidation.normaliseToken(token)
                ?: return@withContext SharingOutcome("invalid_token")
            SharingCodec.decode(
                call("accept_tile_share", email.trim(), password, normalised)
            ) ?: SharingOutcome("unavailable")
        }
}

internal sealed class SharingConfirmation {
    data class Invite(val recipient: String) : SharingConfirmation() {
        override fun toString() = "SharingConfirmation.Invite(redacted)"
    }
    data class Unshare(val recipient: String) : SharingConfirmation() {
        override fun toString() = "SharingConfirmation.Unshare(redacted)"
    }
    class Accept(val token: String) : SharingConfirmation() {
        override fun toString() = "SharingConfirmation.Accept(redacted)"
    }
}

internal enum class SharingUiStage { IDLE, LOADING, LOADED, FAILED }

internal data class SharingUiState(
    val target: ReadyAssignment? = null,
    val stage: SharingUiStage = SharingUiStage.IDLE,
    val busy: Boolean = false,
    val relationships: List<SharingRelationship> = emptyList(),
    val status: String = "",
) {
    override fun toString() = "SharingUiState(stage=$stage, busy=$busy)"
}
