package dev.stannybyte.tiledogs

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Official free Tile Tones catalogue bridge and pure UI/gating helpers.
 *
 * Only catalogue ids/names reach the chooser. Asset URLs, downloaded bytes and
 * song names are never logged. Assets stay in the app-private cache and are
 * sent only to the user's own tracker after explicit confirmation.
 */

internal data class RingtoneAsset(val url: String, val contentType: String) {
    override fun toString() = "RingtoneAsset(redacted)"
}

internal data class RingtoneCatalogueSong(
    val id: Int,
    val name: String,
    val asset: RingtoneAsset,
) {
    override fun toString() = "RingtoneCatalogueSong(redacted)"
}

internal data class RingtoneCatalogueProduct(
    val code: String,
    val songIds: List<Int>,
    val canProgramSongs: Boolean,
)

internal data class RingtoneSongChoice(val id: Int, val name: String) {
    override fun toString() = "RingtoneSongChoice(redacted)"
}

internal data class RingtoneCatalogue(
    val lastModifiedTimestamp: Long,
    val songs: List<RingtoneCatalogueSong>,
    val products: List<RingtoneCatalogueProduct>,
) {
    /**
     * A non-blank [productCode] is honoured exactly and never guessed from a
     * marketing model name. When no exact product code is available (the
     * current app has none) this returns the conservative intersection of all
     * programmable products, matching owner_ringtone_catalog.eligible_songs.
     */
    fun eligible(productCode: String?): List<RingtoneSongChoice> {
        val known = songs.map { it.id }.toSet()
        val ids: Set<Int> = if (productCode.isNullOrBlank()) {
            val programmable = products.filter { it.canProgramSongs }
            if (programmable.isEmpty()) emptySet()
            else programmable.map { it.songIds.toSet() }.reduce { acc, set -> acc intersect set }
        } else {
            val wanted = productCode.trim()
            val matches = products.filter { it.code == wanted }
            if (matches.size != 1 || !matches.single().canProgramSongs) emptySet()
            else matches.single().songIds.toSet()
        }
        val eligible = ids intersect known
        return songs.filter { it.id in eligible }.map { RingtoneSongChoice(it.id, it.name) }
    }

    fun song(id: Int): RingtoneCatalogueSong? = songs.singleOrNull { it.id == id }
}

internal data class RingtoneCatalogueResult(
    val catalogue: RingtoneCatalogue,
    /** Minimised catalogue JSON passed back to the Python downloader. */
    val json: String,
)

internal data class RingtoneDownload(val songId: Int, val path: String, val bytes: Int)

internal object RingtoneCatalogueCodec {
    const val MAX_SONGS = 512
    const val MAX_PRODUCTS = 512
    const val MAX_NAME = 200
    const val MAX_CODE = 100
    const val MAX_URL = 2048
    private const val MAX_RAW_CHARS = 1_500_000
    private const val ASSET_PREFIX = "https://assets.ctfassets.net/"

    fun decodeResponse(raw: String?): RingtoneCatalogueResult? {
        if (raw.isNullOrEmpty() || raw.length > MAX_RAW_CHARS) return null
        return try {
            val root = JSONObject(raw)
            if (root.opt("status") != "ok") return null
            val catalogue = root.optJSONObject("catalogue") ?: return null
            val decoded = decodeCatalogue(catalogue) ?: return null
            RingtoneCatalogueResult(decoded, catalogue.toString())
        } catch (_: Exception) {
            null
        }
    }

    fun decodeCatalogue(obj: JSONObject): RingtoneCatalogue? {
        val lastModified = when (val value = obj.opt("lastModifiedTimestamp")) {
            is Int -> value.toLong()
            is Long -> value
            else -> return null
        }
        if (lastModified < 0L) return null
        val rawSongs = obj.optJSONArray("songs") ?: return null
        val rawProducts = obj.optJSONArray("products") ?: return null
        if (rawSongs.length() > MAX_SONGS || rawProducts.length() > MAX_PRODUCTS) return null

        val songs = ArrayList<RingtoneCatalogueSong>()
        val seenSongIds = HashSet<Int>()
        for (index in 0 until rawSongs.length()) {
            val row = rawSongs.optJSONObject(index) ?: return null
            val id = (row.opt("id") as? Int) ?: return null
            if (id < 0 || !seenSongIds.add(id)) return null
            val rawName = row.opt("name") as? String ?: return null
            val name = rawName.trim()
            if (name.isEmpty() || name.length > MAX_NAME || name.any { it.code < 32 || it.code == 127 }) return null
            val asset = row.optJSONObject("fwAsset") ?: return null
            val url = asset.opt("url") as? String ?: return null
            if (url.length !in 1..MAX_URL || !url.startsWith(ASSET_PREFIX) ||
                url.any { it.code < 33 || it.code > 126 || it == '\\' }) return null
            val rawType = asset.opt("contentType") as? String ?: return null
            val mediaType = rawType.substringBefore(';').trim().lowercase()
            if (mediaType.isEmpty() || rawType.length > 200 || rawType.any { it.code < 32 || it.code == 127 }) return null
            songs.add(RingtoneCatalogueSong(id, name, RingtoneAsset(url, mediaType)))
        }

        val products = ArrayList<RingtoneCatalogueProduct>()
        val seenCodes = HashSet<String>()
        for (index in 0 until rawProducts.length()) {
            val row = rawProducts.optJSONObject(index) ?: return null
            val rawCode = row.opt("code") as? String ?: return null
            val code = rawCode.trim()
            if (code.isEmpty() || code.length > MAX_CODE || code.any { it.code < 33 || it.code > 126 } ||
                !seenCodes.add(code)) return null
            val rawIds = row.optJSONArray("songIds") ?: return null
            if (rawIds.length() > MAX_SONGS) return null
            val songIds = ArrayList<Int>()
            for (songIndex in 0 until rawIds.length()) {
                val id = (rawIds.opt(songIndex) as? Int) ?: return null
                if (id < 0) return null
                if (id in seenSongIds && id !in songIds) songIds.add(id)
            }
            val rawCanProgram = row.opt("canProgramSongs")
            val canProgram = when (rawCanProgram) {
                null -> false
                is Boolean -> rawCanProgram
                else -> return null
            }
            products.add(RingtoneCatalogueProduct(code, songIds, canProgram))
        }
        return RingtoneCatalogue(lastModified, songs, products)
    }

    fun decodeDownload(raw: String?): RingtoneDownload? {
        if (raw.isNullOrEmpty() || raw.length > 16_384) return null
        return try {
            val root = JSONObject(raw)
            if (root.opt("status") != "ok") return null
            val songId = (root.opt("songId") as? Int) ?: return null
            val path = root.opt("path") as? String ?: return null
            val bytes = (root.opt("bytes") as? Int) ?: return null
            if (songId < 0 || path.isBlank() || path.length > 4096 || path.contains('\u0000') ||
                !File(path).isAbsolute || bytes !in 1..RingtoneAssetStore.MAX_CACHE_BYTES) return null
            RingtoneDownload(songId, path, bytes)
        } catch (_: Exception) {
            null
        }
    }
}

internal object RingtoneAssetStore {
    const val MAX_CACHE_BYTES = 4 * 1024 * 1024
    private const val DIRECTORY = "ringtone-assets"

    /** Reads only the exact private cache file the Python downloader reported. */
    fun read(cacheDir: File, download: RingtoneDownload, maxBytes: Int = TpsSongChunker.MAX_ASSET_BYTES): ByteArray? {
        if (download.bytes !in 1..minOf(MAX_CACHE_BYTES, maxBytes)) return null
        return try {
            val root = File(cacheDir, DIRECTORY).canonicalFile
            val file = File(download.path).canonicalFile
            if (file.parentFile != root) return null
            if (file.name != "fw-${download.songId}.tsong") return null
            if (!file.isFile || file.length() != download.bytes.toLong()) return null
            val bytes = file.readBytes()
            if (bytes.size != download.bytes || bytes.isEmpty() || bytes.size > maxBytes) null else bytes
        } catch (_: Exception) {
            null
        }
    }
}

/** Python bridge: catalogue and selected-asset download are serialised with
 * owner sign-in/network reads under [TilePythonRuntime.monitor] on IO. */
internal class TileRingtoneClient(context: Context) {
    private val appContext = context.applicationContext

    private suspend fun call(name: String, vararg args: Any?): String? = try {
        TilePythonRuntime.monitor.withLock {
            if (!Python.isStarted()) Python.start(AndroidPlatform(appContext))
            Python.getInstance().getModule("owner_ringtone_catalog")
                .callAttr(name, *args).toString()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun refreshCatalogue(): RingtoneCatalogueResult? = withContext(Dispatchers.IO) {
        RingtoneCatalogueCodec.decodeResponse(call("refresh_ringtone_catalogue"))
    }

    suspend fun download(catalogueJson: String, productCode: String?, songId: Int): RingtoneDownload? =
        withContext(Dispatchers.IO) {
            // No exact product code is stored or safely derivable, so the
            // Python layer uses the common programmable intersection.
            val raw = call(
                "download_ringtone_asset",
                catalogueJson,
                productCode ?: "",
                songId,
                appContext.cacheDir.absolutePath,
            )
            RingtoneCatalogueCodec.decodeDownload(raw)
        }

    fun readAsset(download: RingtoneDownload): ByteArray? =
        RingtoneAssetStore.read(appContext.cacheDir, download)
}

internal enum class RingtonePhase(val label: String) {
    SCANNING("Looking for tracker…"),
    CONNECTING("Connecting…"),
    AUTHENTICATING("Checking tracker…"),
    SENDING("Writing ringtone to tracker…"),
    COMPLETE("Ringtone written"),
    FAILED("Ringtone not installed"),
}

internal data class RingtoneRequestGateInput(
    val foreground: Boolean,
    val permitted: Boolean,
    val updateHandoff: Boolean,
    val activeAction: RingAction?,
    val stopping: Boolean,
    val pendingSound: Boolean,
    val phoneFindActive: Boolean,
    val nearbyActive: Boolean,
    val reverseActive: Boolean,
    val mutating: Boolean,
    val programming: Boolean,
    val role: AccountTrackerRole?,
    val requestedAssignment: ReadyAssignment,
    val currentAssignment: ReadyAssignment?,
)

internal enum class RingtoneRequestFailure(val code: String, val message: String) {
    NOT_FOREGROUND("RINGTONE_NOT_FOREGROUND", "Keep the app open to install a ringtone."),
    PERMISSION("RINGTONE_PERMISSION", "Allow Nearby Devices to install a ringtone."),
    UPDATE_HANDOFF("TPS_GATE_UPDATE_HANDOFF", "Finish or cancel the app update first."),
    RING_ACTIVE("TPS_GATE_RING_ACTIVE", "Stop the tracker before installing a ringtone."),
    STOP_ACTIVE("TPS_GATE_STOP_ACTIVE", "Finish stopping the tracker first."),
    BUSY("RINGTONE_BUSY", "Another tracker action is in progress. Try again shortly."),
    PHONE_FIND("TPS_GATE_PHONE_FIND", "Finish finding your phone first."),
    NEARBY("RINGTONE_NEARBY", "End Find nearby before installing a ringtone."),
    REVERSE("RINGTONE_REVERSE", "Finish the Find my phone test first."),
    NOT_OWNER("TPS_GATE_NOT_OWNER", "Only the verified owner can install a ringtone."),
    STALE("TPS_GATE_STALE_ASSIGNMENT", "This tracker changed. Open its current details and try again."),
}

internal object RingtoneRequestGate {
    /** Pure coordinator admission gate. Keeps programming mutually exclusive
     * with Ring/Stop/Find nearby/Find my phone/phone find/update handoff. */
    fun evaluate(input: RingtoneRequestGateInput): RingtoneRequestFailure? {
        if (!input.foreground) return RingtoneRequestFailure.NOT_FOREGROUND
        if (!input.permitted) return RingtoneRequestFailure.PERMISSION
        if (input.updateHandoff) return RingtoneRequestFailure.UPDATE_HANDOFF
        if (input.activeAction == RingAction.RING || input.pendingSound) return RingtoneRequestFailure.RING_ACTIVE
        if (input.activeAction == RingAction.STOP || input.stopping) return RingtoneRequestFailure.STOP_ACTIVE
        if (input.phoneFindActive) return RingtoneRequestFailure.PHONE_FIND
        if (input.reverseActive) return RingtoneRequestFailure.REVERSE
        if (input.nearbyActive) return RingtoneRequestFailure.NEARBY
        if (input.activeAction != null || input.mutating || input.programming) return RingtoneRequestFailure.BUSY
        if (input.role?.canUseOwnerTools != true) return RingtoneRequestFailure.NOT_OWNER
        if (input.currentAssignment != input.requestedAssignment) return RingtoneRequestFailure.STALE
        return null
    }
}

internal enum class RingtoneUiStage { IDLE, LOADING, READY, DOWNLOADING, INSTALLING, SUCCESS, FAILED }

internal data class RingtoneUiState(
    val target: ReadyAssignment? = null,
    val stage: RingtoneUiStage = RingtoneUiStage.IDLE,
    val songs: List<RingtoneSongChoice> = emptyList(),
    val selectedId: Int? = null,
    val status: String = "",
    val phase: RingtonePhase? = null,
    val failureCode: String? = null,
) {
    val busy: Boolean get() = stage == RingtoneUiStage.LOADING ||
        stage == RingtoneUiStage.DOWNLOADING || stage == RingtoneUiStage.INSTALLING
    val selected: RingtoneSongChoice? get() = songs.singleOrNull { it.id == selectedId }
    val canSelect: Boolean get() = stage == RingtoneUiStage.READY
    val canInstall: Boolean get() = stage == RingtoneUiStage.READY && selected != null
    val canClose: Boolean get() = !busy
}

internal object RingtoneUi {
    fun idle() = RingtoneUiState()

    fun loading(target: ReadyAssignment) = RingtoneUiState(
        target = target,
        stage = RingtoneUiStage.LOADING,
        status = "Loading official Tile Tones…",
    )

    fun loaded(state: RingtoneUiState, songs: List<RingtoneSongChoice>): RingtoneUiState {
        val selected = state.selectedId?.takeIf { id -> songs.any { it.id == id } }
        return state.copy(
            stage = RingtoneUiStage.READY,
            songs = songs,
            selectedId = selected,
            status = if (songs.isEmpty()) "No official Tile Tones are available for this tracker."
            else "Choose a ringtone.",
            phase = null,
            failureCode = null,
        )
    }

    fun select(state: RingtoneUiState, id: Int): RingtoneUiState =
        if (state.canSelect && state.songs.any { it.id == id }) state.copy(selectedId = id) else state

    fun download(state: RingtoneUiState): RingtoneUiState = state.copy(
        stage = RingtoneUiStage.DOWNLOADING,
        status = "Downloading official ringtone…",
        phase = null,
        failureCode = null,
    )

    fun install(state: RingtoneUiState, phase: RingtonePhase): RingtoneUiState = state.copy(
        stage = RingtoneUiStage.INSTALLING,
        phase = phase,
        status = phase.label,
        failureCode = null,
    )

    fun succeeded(state: RingtoneUiState): RingtoneUiState = state.copy(
        stage = RingtoneUiStage.SUCCESS,
        phase = RingtonePhase.COMPLETE,
        status = "Ringtone written. The Tile confirmed the new saved Find ringtone.",
        failureCode = null,
    )

    fun failed(state: RingtoneUiState, code: String?, message: String): RingtoneUiState = state.copy(
        stage = RingtoneUiStage.FAILED,
        phase = RingtonePhase.FAILED,
        status = message,
        failureCode = code,
    )

    fun chooseAgain(state: RingtoneUiState): RingtoneUiState =
        if (state.songs.isNotEmpty() && (state.stage == RingtoneUiStage.FAILED || state.stage == RingtoneUiStage.SUCCESS))
            state.copy(stage = RingtoneUiStage.READY, phase = null, failureCode = null,
                status = "Choose a ringtone.")
        else state
}

internal object RingtoneUiPolicy {
    fun available(
        role: AccountTrackerRole,
        capability: ProgrammableSoundCapability,
        actionIdle: Boolean,
    ): Boolean = role.canUseOwnerTools &&
        capability != ProgrammableSoundCapability.NOT_ADVERTISED && actionIdle

    fun reason(role: AccountTrackerRole, capability: ProgrammableSoundCapability): String? = when {
        !role.canUseOwnerTools -> "Tile ringtone needs verified ownership."
        capability == ProgrammableSoundCapability.NOT_ADVERTISED ->
            "This tracker didn't advertise programmable sound support."
        else -> null
    }
}

internal object RingtoneMessages {
    const val OLD_TONE_CAVEAT =
        "The old ringtone may remain on the Tile. Check what Find sounds like, or try again with the tracker nearby."

    fun installFailure(code: String?, fallback: String = "Ringtone not installed."): String {
        val base = when (code) {
            "TPS_GATE_NOT_OWNER", "RINGTONE_NOT_OWNER" -> "Only the verified owner can install a ringtone."
            "TPS_GATE_STALE_ASSIGNMENT" -> "This tracker changed before the ringtone was written."
            "TPS_GATE_USER_ACTION_REQUIRED" -> "Confirm the ringtone install first."
            "TPS_GATE_RING_ACTIVE", "TPS_GATE_STOP_ACTIVE" -> "Stop the tracker before installing a ringtone."
            "TPS_GATE_PHONE_FIND" -> "Finish finding your phone before installing a ringtone."
            "TPS_GATE_UPDATE_HANDOFF" -> "Finish or cancel the app update first."
            "TPS_GATE_NOT_AUTHENTICATED" -> "Tracker ownership could not be confirmed. Nothing was written."
            "TPS_GATE_CAPABILITY" -> "This tracker doesn't advertise programmable sound support. Nothing was written."
            "TPS_GATE_MPS" -> "The tracker reported an unusable transfer size. Nothing was written."
            "TPS_GATE_ASSET" -> "This ringtone file can't be used by the tracker. Nothing was written."
            "TPS_PROGRAMMING_DISABLED" -> "Ringtone installation is disabled."
            "TPS_NO_FRESH_ADVERT", "TPS_READY_FAILED", "TPS_UNAVAILABLE" ->
                "Tracker not nearby or not ready. Keep it close with Bluetooth on and try again."
            "RINGTONE_INTERRUPTED" -> "Keep the app open and finish any app update before installing a ringtone."
            "RINGTONE_BUSY" -> "Another tracker action is in progress. Try again shortly."
            "RINGTONE_NEARBY" -> "End Find nearby before installing a ringtone."
            "RINGTONE_REVERSE" -> "Finish the Find my phone test first."
            "RINGTONE_PERMISSION" -> "Allow Nearby Devices to install a ringtone."
            "RINGTONE_NOT_FOREGROUND" -> "Keep the app open to install a ringtone."
            "RINGTONE_DOWNLOAD_FAILED" ->
                "Couldn't download the official ringtone. Nothing was sent to the tracker. The saved Find ringtone is unchanged."
            "RINGTONE_ASSET_INVALID" ->
                "The downloaded ringtone couldn't be used. Nothing was sent to the tracker. The saved Find ringtone is unchanged."
            "TPS_DEVICE_ERROR" -> "The tracker rejected the ringtone."
            "TPS_TIMEOUT_BEGIN", "TPS_TIMEOUT_BLOCK", "TPS_TIMEOUT_COMPLETE" ->
                "The tracker stopped responding before confirming. It will not be retried automatically."
            "TPS_MALFORMED_REPLY", "TPS_UNEXPECTED_REPLY" ->
                "The tracker sent an unexpected response. It will not be retried automatically."
            "TPS_LINK_LOST" -> "The tracker connection was lost before confirming."
            "TPS_REVOKED" -> "The connection was revoked before confirming."
            "TPS_STALE_ASSIGNMENT" -> "This tracker changed before the ringtone was written."
            else -> fallback
        }
        val untouched = code in setOf(
            "TPS_GATE_NOT_OWNER", "RINGTONE_NOT_OWNER", "TPS_GATE_STALE_ASSIGNMENT",
            "TPS_GATE_USER_ACTION_REQUIRED", "TPS_GATE_RING_ACTIVE", "TPS_GATE_STOP_ACTIVE",
            "TPS_GATE_PHONE_FIND", "TPS_GATE_UPDATE_HANDOFF", "TPS_GATE_NOT_AUTHENTICATED",
            "TPS_GATE_CAPABILITY", "TPS_GATE_MPS", "TPS_GATE_ASSET", "TPS_PROGRAMMING_DISABLED",
            "TPS_NO_FRESH_ADVERT", "TPS_READY_FAILED", "TPS_UNAVAILABLE", "RINGTONE_INTERRUPTED",
            "RINGTONE_BUSY", "RINGTONE_NEARBY", "RINGTONE_REVERSE", "RINGTONE_PERMISSION",
            "RINGTONE_NOT_FOREGROUND", "RINGTONE_DOWNLOAD_FAILED", "RINGTONE_ASSET_INVALID",
        )
        return if (untouched) base else "$base $OLD_TONE_CAVEAT"
    }
}
