package dev.stannybyte.tiledogs

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Tiny private no-backup safety metadata. Persist before an authorised PLAY
 * may be sent. Contains only local random dog ID, assignment revision, timer
 * times and no account credential, device ID/address, key or location.
 * A previous lost process must never replay Ring, and auto-recovery expires.
 */
internal data class PendingRingSafety(
    val dogId: String,
    val assignmentRevision: Long,
    val requestedAt: Long,
    val recoveryUntil: Long,
) {
    init {
        require(dogId.matches(Regex("^[A-Za-z0-9-]{1,100}$")))
        require(assignmentRevision >= 0 && requestedAt > 0)
        require(recoveryUntil - requestedAt in 1..MAX_RECOVERY_WINDOW_MS)
    }

    fun remainingRecovery(now: Long): Long =
        if (now in requestedAt..recoveryUntil) recoveryUntil - now else 0L

    fun canDiscard(now: Long): Boolean = now > recoveryUntil

    companion object {
        const val STOP_GRACE_MS = 15_000L
        const val MAX_RECOVERY_WINDOW_MS = 50_000L
        fun create(dogId: String, revision: Long, now: Long, durationSeconds: Int): PendingRingSafety {
            require(durationSeconds in 3..30)
            return PendingRingSafety(dogId,revision,now,now+durationSeconds*1000L+STOP_GRACE_MS)
        }
    }
}

internal class RingSafetyJournal(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir,"ring-safety.v1"))

    @Synchronized
    fun load(): List<PendingRingSafety> {
        val bytes = try { file.readFully() }
        catch (e: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            return emptyList()
        }
        require(bytes.size <= 16384)
        val rows = JSONArray(String(bytes,Charsets.UTF_8))
        require(rows.length() <= 16)
        return (0 until rows.length()).map { index ->
            val row=rows.getJSONObject(index)
            PendingRingSafety(row.getString("dogId"),row.getLong("assignmentRevision"),
                row.getLong("requestedAt"),row.getLong("recoveryUntil"))
        }.also { require(it.map { row -> row.dogId }.toSet().size==it.size) }
    }

    @Synchronized
    fun mark(value: PendingRingSafety) {
        val rows=load().filterNot { it.dogId==value.dogId }+value
        save(rows)
    }

    @Synchronized
    fun clear(dogId:String, revision:Long) {
        val rows=load()
        val retained=rows.filterNot { it.dogId==dogId && it.assignmentRevision==revision }
        if (retained.size!=rows.size) save(retained)
    }

    @Synchronized
    fun prune(assignments:Map<String,Long>) {
        val rows=load()
        val retained=rows.filter { assignments[it.dogId]==it.assignmentRevision }
        if (retained.size!=rows.size) save(retained)
    }

    private fun save(rows:List<PendingRingSafety>) {
        require(rows.size<=16)
        val data=JSONArray()
        for (row in rows) data.put(JSONObject().put("dogId",row.dogId)
            .put("assignmentRevision",row.assignmentRevision)
            .put("requestedAt",row.requestedAt).put("recoveryUntil",row.recoveryUntil))
        val bytes=data.toString().toByteArray(Charsets.UTF_8)
        val out=file.startWrite()
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch (e:Exception) { file.failWrite(out); throw e }
        check(file.readFully().contentEquals(bytes)) { "Ring safety record commit failed" }
    }
}
