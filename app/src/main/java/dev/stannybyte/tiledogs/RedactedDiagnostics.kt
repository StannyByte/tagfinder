package dev.stannybyte.tiledogs

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/** Structured, whitelisted diagnostic events: never ingest raw logcat, exception
 * messages, tracker names/IDs, addresses, packets, credentials or locations. */
internal enum class DiagnosticKind { APP, AUTH, PERMISSIONS, SCAN, COMMAND, RETRY }

internal class DiagnosticEvent(
    val kind: DiagnosticKind,
    val action: RingAction? = null,
    val phase: ConnectionPhase? = null,
    val code: String? = null,
    val elapsedMs: Long? = null,
    val matchedCount: Int? = null,
    val moment: Long = System.currentTimeMillis(),
    val targetCount: Int? = null,
    val connectableCount: Int? = null,
) {
    fun line(): String = format { if (CODE.matches(it)) it else "REDACTED" }
    fun liveLine(): String? = if (kind == DiagnosticKind.AUTH) null else format(LiveDiagnosticCodes::filter)
    private fun format(safeCode: (String) -> String): String = buildString {
        append(Instant.ofEpochMilli(moment))
        append(" ").append(kind.name)
        action?.let { append(" action=").append(it.name) }
        phase?.let { append(" phase=").append(it.name) }
        code?.let { append(" code=").append(safeCode(it)) }
        elapsedMs?.let { append(" elapsed_ms=").append(it.coerceIn(0, 3600000)) }
        matchedCount?.let { append(" owned_matches=").append(it.coerceIn(0, 16)) }
        targetCount?.let { append(" owned_targets=").append(it.coerceIn(0, 16)) }
        connectableCount?.let { append(" owned_connectable=").append(it.coerceIn(0, 16)) }
    }
    companion object { private val CODE = Regex("^[A-Z0-9_]{1,48}$") }
}

/** Small bounded local log, no backup/telemetry. Writes run on a serial IO worker. */
internal class RedactedDiagnostics(private val context: Context) {
    private val vault = AtomicFile(File(context.noBackupFilesDir, "diagnostics.v1"))
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val lines = ArrayDeque<String>()
    private var loaded = false
    private val live = LiveDiagnosticWindow(SystemClock::elapsedRealtime)
    fun liveLoggingEnabled() = live.enabled()
    fun setLiveLogging(enabled: Boolean) = live.set(enabled)

    fun record(event: DiagnosticEvent) {
        val line = event.line()
        if (live.enabled()) event.liveLine()?.let { Log.i("TagFinderDiag", it) }
        scope.launch {
            loadOnce()
            lines.addLast(line)
            trim()
            persist()
        }
    }

    suspend fun export(): String = withContext(worker) {
        loadOnce()
        val scan = context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        val connect = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val enabled = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
        }.getOrNull()
        buildString {
            append("Tag Finder diagnostics (redacted)\n")
            append("App ").append(BuildConfig.VERSION_NAME)
                .append(" | Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Nearby scan=").append(scan).append(" connect=").append(connect)
                .append(" Bluetooth enabled=").append(enabled ?: "unknown").append("\n")
            append("Command ACK means authenticated device reply; audible sound/silence requires human confirmation.\n")
            lines.forEach { append(it).append('\n') }
        }
    }

    private fun loadOnce() {
        if (loaded) return
        loaded = true
        // This file is written only by the strict structured schema. Drop any
        // malformed or excessive line and never echo a corrupted file.
        runCatching {
            val stored = vault.readFully()
            if (stored.size <= 65536) {
                stored.toString(Charsets.UTF_8).lineSequence().filter { SAFE_LINE.matches(it) }
                    .takeLastSafely(128).forEach { lines.addLast(it) }
            }
        }
    }

    private fun trim() { while (lines.size > 128) lines.removeFirst() }

    private fun persist() {
        runCatching {
            val output = vault.startWrite()
            try {
                output.write(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
                vault.finishWrite(output)
            } catch (e: Exception) {
                vault.failWrite(output)
                throw e
            }
        }
    }

    private fun Sequence<String>.takeLastSafely(n: Int): List<String> {
        val retained = ArrayDeque<String>()
        for (item in this) {
            retained.addLast(item)
            if (retained.size > n) retained.removeFirst()
        }
        return retained.toList()
    }

    companion object {
        private val SAFE_LINE = Regex("^[0-9T:.Z+-]{10,40} (APP|AUTH|PERMISSIONS|SCAN|COMMAND|RETRY)( action=[A-Z_]+)?( phase=[A-Z_]+)?( code=[A-Z0-9_]{1,48})?( elapsed_ms=[0-9]{1,7})?( owned_matches=[0-9]{1,2})?( owned_targets=[0-9]{1,2})?( owned_connectable=[0-9]{1,2})?$")
    }
}
