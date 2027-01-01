package dev.stannybyte.tiledogs

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

/**
 * Uses the published legacy client sequence and separately documented login
 * and tracker detail ownership fields. No shared or unknown grant is persisted.
 * The vendor does not promise third-party API availability.
 */
class OwnerAccountClient(context: Context) {
    private val context = context.applicationContext

    internal suspend fun signIn(email: String, password: String): List<AccountInventoryEntry> {
        // withContext may be cancelled at its delivery boundary; retain
        // temporary ownership until the caller actually receives the grants.
        var pending: List<AccountInventoryEntry> = emptyList()
        try {
            val delivered = withContext(Dispatchers.IO) {
                require(email.isNotBlank() && password.isNotBlank())
                val result = try {
                    TilePythonRuntime.monitor.withLock {
                        if (!Python.isStarted()) {
                            try { Python.start(AndroidPlatform(context)) }
                            catch (_: Exception) { throw OperationFailure("Tile sign-in runtime unavailable", "AUTH_RUNTIME_INIT") }
                        }
                        val module = try { Python.getInstance().getModule("owner_account") }
                        catch (_: Exception) { throw OperationFailure("Tile sign-in module unavailable", "AUTH_MODULE_IMPORT") }
                        try { module.callAttr("discover_owner_tiles", email.trim(), password).toString() }
                        catch (_: Exception) { throw OperationFailure("Tile sign-in request failed", "AUTH_REQUEST") }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: OperationFailure) {
                    throw e
                } catch (_: Exception) {
                    throw OperationFailure("Tile sign-in is unavailable on this device", "AUTH_RUNTIME")
                }
                AccountInventoryCodec.decode(result).also { pending = it }
            }
            pending = emptyList()
            return delivered
        } finally {
            pending.forEach { it.close() }
        }
    }
}
