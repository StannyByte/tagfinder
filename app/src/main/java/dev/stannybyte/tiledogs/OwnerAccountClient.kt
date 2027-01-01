package dev.stannybyte.tiledogs

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.Base64

/**
 * Uses the normal account login from a pinned, unmodified, public Tile BLE
 * compatibility library. Only needed to obtain the owner's own collar grants.
 * The vendor does not promise third-party API availability.
 */
class OwnerAccountClient(context: Context) {
    private val context = context.applicationContext

    suspend fun signIn(email: String, password: String): List<CollarGrant> {
        // withContext may be cancelled at its delivery boundary; retain
        // temporary ownership until the caller actually receives the grants.
        var pending: List<CollarGrant> = emptyList()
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
                require(result.length <= 65536) { "Unexpected account data" }
                val response = JSONObject(result)
                when (response.getString("status")) {
                    "invalid_auth" -> throw OperationFailure("Tile sign-in was rejected. Check your account details.", "AUTH_INVALID")
                    "unavailable" -> throw OperationFailure("Tile account service is unavailable. Check your internet connection and try again.", "AUTH_SERVICE")
                    "ok" -> Unit
                    else -> throw OperationFailure("Tile account service returned an unexpected response", "AUTH_RESPONSE")
                }
                val array = response.getJSONArray("collars")
                if (array.length() == 0) throw OperationFailure("No compatible trackers were provided by your Tile account.", "AUTH_NO_TRACKERS")
                if (array.length() > 16) throw OperationFailure("This account contains too many trackers to import safely.")
                val grants = ArrayList<CollarGrant>()
                try {
                    for (i in 0 until array.length()) {
                        val item = array.getJSONObject(i)
                        val id = item.getString("id")
                        require(id.matches(Regex("^[0-9a-fA-F]{16}$")))
                        val raw = Base64.getDecoder().decode(item.getString("authKey"))
                        try { grants.add(CollarGrant(id, item.getString("title"), null, raw)) }
                        catch (e: Exception) { raw.fill(0); throw e }
                    }
                    require(grants.map { it.id }.toSet().size == grants.size)
                    pending = grants
                    grants
                } catch (_: Exception) {
                    grants.forEach { it.close() }
                    throw OperationFailure("The account returned invalid tracker grants", "AUTH_INVALID_GRANT")
                }
            }
            pending = emptyList()
            return delivered
        } finally {
            pending.forEach { it.close() }
        }
    }
}
