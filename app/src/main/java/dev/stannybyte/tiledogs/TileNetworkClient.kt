package dev.stannybyte.tiledogs

import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class NetworkMapResult(
    val status: Status,
    val reports: Map<String, TileNetworkReport>,
    val sessionRemembered: Boolean = false,
    val refreshedCount: Int = 0,
    /** Optional independent account-reported coarse statuses, keyed by current dog UUID.
     * Retrieval time is not a physical battery measurement timestamp. */
    val batteries: Map<String, BatteryReading> = emptyMap(),
    val freshReportTimes:Map<ReadyAssignment,Long> = emptyMap(),
    val deviceInfos:Map<ReadyAssignment,TrackerDeviceInfo> = emptyMap(),
) {
    enum class Status { OK, SIGN_IN_REQUIRED, UNAVAILABLE }
    override fun toString() = "NetworkMapResult($status, count=${reports.size})"
}

/** Separate Keystore vault. No backup, no password, no raw API responses.
 * All access serialized by the app-scoped TileNetworkClient. */
private class TileNetworkVault(
    context: Context,
    fileName: String = "tile-network-map.v1",
    aadLabel: String = "TileDogs:tile-network-map:v1",
    private val keyAlias: String = "tile-network-map-v1",
    private val maxEnvelope: Int = 65_536,
    private val maxPlain: Int = 64_000,
) {
    private val file = AtomicFile(File(context.noBackupFilesDir, fileName))
    private val aad = aadLabel.toByteArray()
    // Block use in this process if verified erasure cannot be achieved.
    private var blocked = false

    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }

    fun read(): JSONObject {
        check(!blocked) { "Tile Network storage unavailable" }
        val envelope = try { file.openRead().use { it.readNBytes(maxEnvelope + 1) } } catch (e: java.io.FileNotFoundException) {
            if (!filesRemain()) return JSONObject()
            throw e
        }
        require(envelope.size in 30..maxEnvelope && envelope[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, envelope, 1, 12))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(envelope, 13, envelope.size - 13)
        return try { JSONObject(String(plain, Charsets.UTF_8)) } finally { plain.fill(0) }
    }

    fun write(value: JSONObject) {
        check(!blocked) { "Tile Network storage unavailable" }
        val plain = value.toString().toByteArray()
        try {
            require(plain.size <= maxPlain)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(aad)
            require(cipher.iv.size == 12)
            val encrypted = byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
            val out = file.startWrite()
            try {
                out.write(encrypted)
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
            // AtomicFile.finishWrite can report a rename/sync failure only in logs.
            // Verify exact committed ciphertext; never assume sensitive revocation worked.
            check(file.openRead().use { it.readNBytes(maxEnvelope + 1) }.contentEquals(encrypted)) {
                "Tile Network commit verification failed"
            }
        } finally { plain.fill(0) }
    }

    private fun filesRemain(): Boolean = file.baseFile.exists() ||
        File(file.baseFile.path + ".bak").exists() || File(file.baseFile.path + ".new").exists()

    /** Removal may leave AtomicFile backups or fail silently. Delete the unique
     * Keystore key as well, so residual ciphertext is no longer decryptable. */
    fun clear() {
        blocked = true
        val keyGone = runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            ks.deleteEntry(keyAlias)
            !ks.containsAlias(keyAlias)
        }.getOrDefault(false)
        val filesGone = runCatching {
            file.delete()
            File(file.baseFile.path + ".bak").delete()
            File(file.baseFile.path + ".new").delete()
            !filesRemain()
        }.getOrDefault(false)
        if (!keyGone && !filesGone) throw OperationFailure(
            "Could not erase encrypted Tile Network data; access is blocked", "MAP_ERASE_FAILED")
        blocked = false
    }

    /** AtomicFile rolls back failed writes. For session revocation/cache pruning
     * that rollback could resurrect sensitive data; erase instead of proceeding. */
    fun writeOrErase(value: JSONObject) {
        try { write(value) } catch (_: Exception) {
            clear()
            throw OperationFailure("Tile Network cache was cleared after a storage error", "MAP_STORAGE_FAILED")
        }
    }
}

/** Call only after explicit Map refresh / account opt-in. No scheduled polling.
 * targets is an immutable snapshot of enrolled current assignment revisions;
 * currentTargets re-reads the owned repository after the request to discard
 * any removed/replaced dog before persisting sensitive results. */
internal class TileNetworkClient(context: Context) {
    private val context = context.applicationContext
    private val vault = TileNetworkVault(this.context)
    // Explicit provider history can have more points than last-report cache.
    // Separate encrypted key/file, fixed cap, same Map consent/revocation.
    private val historyVault = TileNetworkVault(this.context, "tile-network-history.v1",
        "TileDogs:tile-network-history:v1", "tile-network-history-v1", 256_032, 256_000)
    private val mutex = Mutex()

    private fun clearMapData() {
        // Try both independent erasures even if one fails. Do not report
        // successful opt-out while either encrypted cache remains readable.
        var failure: Exception? = null
        try { vault.clear() } catch (e: Exception) { failure = e }
        try { historyVault.clear() } catch (e: Exception) { failure = failure ?: e }
        failure?.let { throw it }
    }
    private fun readVendorHistory(): JSONObject = try { historyVault.read() } catch (_: Exception) {
        historyVault.clear()
        JSONObject()
    }
    private fun prepareVendorHistory(targets: List<NetworkMapTarget>): JSONObject {
        val state = readVendorHistory()
        val next = TileHistoryCodec.filter(state, targets.map(::cacheKey), System.currentTimeMillis())
        if (next.toString() != state.toString()) historyVault.writeOrErase(next)
        return next
    }

    private fun read(): JSONObject = try { vault.read() } catch (_: Exception) {
        vault.clear()
        JSONObject()
    }
    private fun cacheKey(target: NetworkMapTarget) = target.dogId + ":" + target.assignmentRevision + ":" + target.tileId

    private fun reports(state: JSONObject, targets: List<NetworkMapTarget>): Map<String, TileNetworkReport> {
        val rows = state.optJSONObject("reports") ?: return emptyMap()
        return targets.mapNotNull { target ->
            rows.optJSONObject(cacheKey(target))?.let(TileNetworkCodec::parse)?.let { target.dogId to it }
        }.toMap()
    }

    private fun filterReports(state: JSONObject, targets: List<NetworkMapTarget>) {
        val old = state.optJSONObject("reports") ?: JSONObject()
        val next = JSONObject()
        targets.forEach { target ->
            old.optJSONObject(cacheKey(target))?.let { next.put(cacheKey(target), it) }
        }
        state.put("reports", next)
    }

    /** Previous authorised reports share the same encrypted, revocable Map
     * vault and exact assignment key as the current report. No independent
     * tracking service or additional history endpoint. */
    private fun filterHistory(state: JSONObject, targets: List<NetworkMapTarget>) {
        val next = ReportHistoryCodec.filter(state.optJSONObject("history"), targets.map(::cacheKey),
            System.currentTimeMillis())
        if (next.length() == 0) state.remove("history") else state.put("history", next)
    }

    private fun appendHistory(state: JSONObject, target: NetworkMapTarget, current: TileNetworkReport?,
                              fresh: TileNetworkReport, now: Long) {
        val history = state.optJSONObject("history") ?: JSONObject()
        val key = cacheKey(target)
        val rows = ReportHistory.record(ReportHistoryCodec.read(history.optJSONArray(key), now), current, fresh, now)
        if (rows.isEmpty()) history.remove(key) else history.put(key, ReportHistoryCodec.write(rows))
        if (history.length() == 0) state.remove("history") else state.put("history", history)
    }

    /** Remove disabled, expired or superseded credentials before any remote work.
     * Cache loading on startup also performs the local-only revocation. */
    private fun prepare(targets: List<NetworkMapTarget>, enabled: Boolean,
                        rememberSession: Boolean, replacingSession: Boolean = false): JSONObject {
        if (!enabled || targets.isEmpty()) {
            clearMapData()
            return JSONObject()
        }
        val state = read()
        val before = state.toString()
        if (!TileNetworkCodec.retainSession(state.optJSONObject("session"), System.currentTimeMillis(),
                enabled, rememberSession, targets.isNotEmpty(), replacingSession)) {
            state.remove("session")
        }
        filterReports(state, targets)
        filterHistory(state, targets)
        prepareVendorHistory(targets)
        if (state.toString() != before) vault.writeOrErase(state)
        return state
    }

    /** Read cached remote reports offline; actual feature flags are mandatory. */
    suspend fun cached(targets: List<NetworkMapTarget>, enabled: Boolean,
                       rememberSession: Boolean): Map<String, TileNetworkReport> =
        mutex.withLock { withContext(Dispatchers.IO) {
            reports(prepare(targets, enabled, rememberSession), targets)
        } }

    /** Local-only selected history; never performs a vendor request. */
    suspend fun history(target: NetworkMapTarget, currentTargets: suspend () -> List<NetworkMapTarget>,
                        enabled: () -> Boolean, rememberSession: () -> Boolean): SelectedMapHistory =
        mutex.withLock { withContext(Dispatchers.IO) {
            val current = currentTargets()
            val state = prepare(current, enabled(), rememberSession())
            if (!enabled() || target !in current) SelectedMapHistory()
            else SelectedMapHistory(ReportHistoryCodec.read(state.optJSONObject("history")?.optJSONArray(cacheKey(target)),
                System.currentTimeMillis()), TileHistoryCodec.decode(readVendorHistory().optJSONObject(cacheKey(target)),
                System.currentTimeMillis()))
        } }

    /** Erase only prior reports for the selected assignment, retaining the
     * current last known report. Clear is durable before success is returned. */
    suspend fun clearHistory(target: NetworkMapTarget, currentTargets: suspend () -> List<NetworkMapTarget>,
                             enabled: () -> Boolean, rememberSession: () -> Boolean): Boolean =
        mutex.withLock { withContext(Dispatchers.IO) {
            val current = currentTargets()
            val state = prepare(current, enabled(), rememberSession())
            if (target !in current) return@withContext false
            val rows = state.optJSONObject("history")
            if (rows != null && rows.has(cacheKey(target))) {
                rows.remove(cacheKey(target))
                if (rows.length() == 0) state.remove("history")
                vault.writeOrErase(state)
            }
            val vendor = readVendorHistory()
            if (vendor.has(cacheKey(target))) {
                vendor.remove(cacheKey(target))
                historyVault.writeOrErase(vendor)
            }
            true
        } }

    /** Call after remove/replace even while offline, to erase retired assignment records. */
    suspend fun prune(targets: List<NetworkMapTarget>, enabled: Boolean,
                      rememberSession: Boolean) = mutex.withLock {
        withContext(Dispatchers.IO) {
            prepare(targets, enabled, rememberSession)
            Unit
        }
    }

    /** Explicit sign-out. clearReports may be set when the user disables cloud map. */
    suspend fun signOut(clearReports: Boolean = false) = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (clearReports) clearMapData()
            else {
                val state = read()
                if (state.has("session")) vault.writeOrErase(state.apply { remove("session") })
            }
        }
    }

    /** One explicit selected-item provider-history request. No background
     * polling, no history for unrelated inventory, no entitlement workarounds.
     * Recheck enrolled assignment and Map consent before any request and save. */
    suspend fun refreshHistory(
        target: NetworkMapTarget,
        currentTargets: suspend () -> List<NetworkMapTarget>,
        rememberSession: () -> Boolean,
        enabled: () -> Boolean,
        range: TileHistoryRange = TileHistoryRange.DEFAULT,
        email: String? = null,
        password: String? = null,
    ): TileHistoryResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val initial = currentTargets()
            prepare(initial, enabled(), rememberSession(), replacingSession = email != null)
            if (!enabled() || target !in initial) return@withContext TileHistoryResult(TileHistoryResult.Status.STALE_ASSIGNMENT)
            val (start, end) = TileHistoryCodec.requestWindow(range, System.currentTimeMillis())
            val response = TilePythonRuntime.monitor.withLock runtime@ {
                val current = currentTargets()
                val latest = prepare(current, enabled(), rememberSession(), replacingSession = email != null)
                if (!enabled() || target !in current) return@runtime JSONObject().put("status", "skipped")
                val session = latest.optJSONObject("session").takeIf {
                    rememberSession() && email == null && TileNetworkCodec.sessionValid(it, System.currentTimeMillis())
                }
                if (session == null && (email.isNullOrBlank() || password.isNullOrBlank()))
                    return@runtime JSONObject().put("status", "sign_in_required")
                val result = runCatching {
                    if (!enabled()) return@runCatching JSONObject().put("status", "disabled")
                    if (!Python.isStarted()) Python.start(AndroidPlatform(context))
                    val value = Python.getInstance().getModule("network_map").callAttr("refresh_location_history",
                        target.tileId, session?.toString() ?: "", email ?: "", password ?: "", rememberSession(),
                        start, end).toString()
                    require(value.length <= 65_536)
                    JSONObject(value)
                }.getOrElse { JSONObject().put("status", "unavailable") }
                // Revoke rejected/opted-out session synchronously, before any
                // coroutine cancellation can retain an invalid credential.
                if (!enabled() || result.optString("status") == "disabled") clearMapData()
                else if (result.optString("status") == "sign_in_required" ||
                    result.optBoolean("sessionInvalidated", false) || !rememberSession()) {
                    val revoked = read()
                    if (revoked.has("session")) vault.writeOrErase(revoked.apply { remove("session") })
                }
                result
            }
            val current = currentTargets()
            val state = prepare(current, enabled(), rememberSession())
            if (!enabled() || target !in current || response.optString("status") in listOf("skipped", "disabled"))
                return@withContext TileHistoryResult(TileHistoryResult.Status.STALE_ASSIGNMENT)
            val now = System.currentTimeMillis()
            val vendor = prepareVendorHistory(current)
            val key = cacheKey(target)
            val previous = TileHistoryCodec.decode(vendor.optJSONObject(key), now)
            val statusCode = response.optString("status")
            val fresh = if (statusCode == "ok") TileHistoryCodec.parseResponse(response, target, start, end, now) else null
            val status = when {
                fresh != null -> TileHistoryResult.Status.OK
                statusCode == "sign_in_required" -> TileHistoryResult.Status.SIGN_IN_REQUIRED
                statusCode == "not_available" -> TileHistoryResult.Status.NOT_AVAILABLE
                else -> TileHistoryResult.Status.UNAVAILABLE
            }
            if (status == TileHistoryResult.Status.SIGN_IN_REQUIRED ||
                response.optBoolean("sessionInvalidated", false) || !rememberSession()) state.remove("session")
            else {
                val received = response.optJSONObject("session")
                if (TileNetworkCodec.sessionValid(received, now)) state.put("session", received)
                else if (statusCode == "ok" || !TileNetworkCodec.sessionValid(state.optJSONObject("session"), now))
                    state.remove("session")
            }
            val beforeSave = currentTargets()
            if (!enabled() || target !in beforeSave) {
                prepare(beforeSave, enabled(), rememberSession())
                return@withContext TileHistoryResult(TileHistoryResult.Status.STALE_ASSIGNMENT)
            }
            if (!rememberSession()) state.remove("session")
            vault.writeOrErase(state)
            if (fresh != null) {
                vendor.put(key, TileHistoryCodec.encode(fresh))
                historyVault.writeOrErase(vendor)
            }
            // Never return location points after consent has been revoked,
            // including between durable writes and UI delivery.
            val afterSave = currentTargets()
            if (!enabled() || target !in afterSave) {
                prepare(afterSave, enabled(), rememberSession())
                return@withContext TileHistoryResult(TileHistoryResult.Status.STALE_ASSIGNMENT)
            }
            TileHistoryResult(status, fresh ?: previous)
        }
    }

    suspend fun refresh(
        targets: List<NetworkMapTarget>,
        currentTargets: suspend () -> List<NetworkMapTarget>,
        rememberSession: () -> Boolean,
        enabled: () -> Boolean,
        email: String? = null,
        password: String? = null,
    ): NetworkMapResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            require(targets.size <= 16 && targets.map { it.tileId }.toSet().size == targets.size)
            // Current repository check BEFORE any call, not just when merging.
            val initialCurrent = currentTargets()
            val initial = TileNetworkCodec.enrolledIntersection(targets, initialCurrent)
            val state = prepare(initialCurrent, enabled(), rememberSession(), replacingSession = email != null)
            if (!enabled()) {
                clearMapData()
                return@withContext NetworkMapResult(NetworkMapResult.Status.OK, emptyMap())
            }
            if (initial.isEmpty()) return@withContext NetworkMapResult(
                NetworkMapResult.Status.OK, reports(state, initialCurrent))
            // Recheck once inside the shared runtime monitor. If another owner
            // login blocked us, target assignments and session expiry may have changed.
            var requestTargets = emptyList<NetworkMapTarget>()
            val result = TilePythonRuntime.monitor.withLock runtime@ {
                val beforeRequest = currentTargets()
                requestTargets = TileNetworkCodec.enrolledIntersection(initial, beforeRequest)
                if (!enabled() || requestTargets.isEmpty()) {
                    prepare(beforeRequest, enabled(), rememberSession())
                    return@runtime JSONObject().put("status", "skipped")
                }
                val latest = prepare(beforeRequest, true, rememberSession(), replacingSession = email != null)
                val session = latest.optJSONObject("session").takeIf {
                    rememberSession() && email == null && TileNetworkCodec.sessionValid(it, System.currentTimeMillis())
                }
                if (session == null && (email.isNullOrBlank() || password.isNullOrBlank())) {
                    return@runtime JSONObject().put("status", "sign_in_required")
                }
                val response = runCatching {
                    if (!enabled()) return@runCatching JSONObject().put("status", "disabled")
                    if (!Python.isStarted()) Python.start(AndroidPlatform(context))
                    val value = Python.getInstance().getModule("network_map").callAttr("refresh_network_map",
                        JSONArray(requestTargets.map { it.tileId }).toString(), session?.toString() ?: "",
                        email ?: "", password ?: "", rememberSession()).toString()
                    require(value.length <= 65536)
                    JSONObject(value)
                }.getOrElse { JSONObject().put("status", "unavailable") }
                // Clear rejected/disabled tokens synchronously before any later
                // suspension can cancel this coroutine.
                if (!enabled() || response.optString("status") == "disabled") clearMapData()
                else if (response.optString("status") == "sign_in_required" || response.optBoolean("sessionInvalidated", false) || !rememberSession()) {
                    val revoked = read()
                    if (revoked.has("session")) vault.writeOrErase(revoked.apply { remove("session") })
                }
                response
            }

            val current = currentTargets()
            if (!enabled() || current.isEmpty() || result.optString("status") == "disabled") {
                clearMapData()
                return@withContext NetworkMapResult(NetworkMapResult.Status.OK, emptyMap())
            }
            val resultState = prepare(current, enabled(), rememberSession())
            if (!enabled() || !resultState.has("reports")) {
                clearMapData()
                return@withContext NetworkMapResult(NetworkMapResult.Status.OK, emptyMap())
            }
            if (result.optString("status") == "skipped") return@withContext NetworkMapResult(
                NetworkMapResult.Status.OK, reports(resultState, current))
            val stillOwned = TileNetworkCodec.enrolledIntersection(requestTargets, current)
            val next = resultState.getJSONObject("reports")
            var updated = 0
            val freshReportTimes=mutableMapOf<ReadyAssignment,Long>()
            val rows = result.optJSONArray("reports")
            if (rows != null && rows.length() <= 16) for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val target = stillOwned.singleOrNull { it.tileId == row.optString("id") } ?: continue
                val data = TileNetworkCodec.parse(row) ?: continue
                if (data.fetchedAt > System.currentTimeMillis() + 60_000L) continue
                val key = cacheKey(target)
                val old = next.optJSONObject(key)?.let(TileNetworkCodec::parse)
                val chosen = TileNetworkCodec.newer(old, data)
                next.put(key, TileNetworkCodec.reportJson(chosen))
                if (chosen == data) {
                    updated++
                    freshReportTimes[ReadyAssignment(target.dogId,target.assignmentRevision)]=data.reportedAt
                    appendHistory(resultState, target, old, chosen, System.currentTimeMillis())
                }
            }
            val batteries = mutableMapOf<String, BatteryReading>()
            val batteryRows = result.optJSONArray("batteries")
            if (batteryRows != null && batteryRows.length() <= 16) for (index in 0 until batteryRows.length()) {
                val row = batteryRows.optJSONObject(index) ?: continue
                val owner = stillOwned.singleOrNull { it.tileId == row.optString("id") } ?: continue
                val fetchedAt = row.optLong("fetchedAt", 0L)
                if (fetchedAt <= 0 || fetchedAt > System.currentTimeMillis() + 60_000L) continue
                val reading = BatteryCapability.account(row.optString("reportedStatus"), fetchedAt) ?: continue
                batteries[owner.dogId] = reading
            }
            // The Python adapter supplies deviceInfos only with fresh,
            // explicit authenticated subject/owner UUID equality. Match them
            // independently to the exact currently-enrolled assignment.
            val deviceInfos = mutableMapOf<ReadyAssignment,TrackerDeviceInfo>()
            val deviceRows = result.optJSONArray("deviceInfos")
            if (deviceRows != null && deviceRows.length() <= 16) {
                val seenIds = mutableSetOf<ReadyAssignment>()
                val duplicateIds = mutableSetOf<ReadyAssignment>()
                for (index in 0 until deviceRows.length()) {
                    val row = deviceRows.optJSONObject(index) ?: continue
                    val owner = stillOwned.singleOrNull { it.tileId == row.opt("id") } ?: continue
                    val target = ReadyAssignment(owner.dogId,owner.assignmentRevision)
                    if(!seenIds.add(target)){duplicateIds.add(target);continue}
                    val data = TrackerDeviceInfoCodec.parse(row.optJSONObject("deviceInfo"),System.currentTimeMillis()) ?: continue
                    deviceInfos[target]=data
                }
                duplicateIds.forEach{deviceInfos.remove(it)}
            }
            val status = when (result.optString("status")) {
                "ok" -> NetworkMapResult.Status.OK
                "sign_in_required" -> NetworkMapResult.Status.SIGN_IN_REQUIRED
                else -> NetworkMapResult.Status.UNAVAILABLE
            }
            if (status == NetworkMapResult.Status.SIGN_IN_REQUIRED || result.optBoolean("sessionInvalidated", false) || !rememberSession()) resultState.remove("session")
            else {
                val received = result.optJSONObject("session")
                if (TileNetworkCodec.sessionValid(received, System.currentTimeMillis())) resultState.put("session", received)
                else if (status == NetworkMapResult.Status.OK ||
                    !TileNetworkCodec.sessionValid(resultState.optJSONObject("session"), System.currentTimeMillis())) {
                    resultState.remove("session")
                }
            }
            // Privacy changes / session revocation must be committed, not silently discarded.
            // On failure erase the cache and return an explicit storage error instead.
            if (!enabled()) {
                clearMapData()
                return@withContext NetworkMapResult(NetworkMapResult.Status.OK, emptyMap())
            }
            if (!rememberSession()) resultState.remove("session")
            vault.writeOrErase(resultState)
            NetworkMapResult(status, reports(resultState, current),
                TileNetworkCodec.sessionValid(resultState.optJSONObject("session"), System.currentTimeMillis()),
                updated, batteries.toMap(), freshReportTimes.toMap(), deviceInfos.toMap())
        }
    }

}

/** Opens the remote report location only on explicit user tap. No analytics/maps SDK. */
internal object TileNetworkMaps {
    fun open(context: Context, report: TileNetworkReport): Boolean {
        val coordinate = "${report.latitude},${report.longitude}"
        val uri = Uri.parse("geo:$coordinate?q=${Uri.encode(coordinate)}")
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) { false }
        catch (_: SecurityException) { false }
    }
}
