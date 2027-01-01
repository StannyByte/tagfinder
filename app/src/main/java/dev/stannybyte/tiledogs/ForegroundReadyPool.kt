package dev.stannybyte.tiledogs

/** Exact local profile/assignment identity, not a BLE address or list index. */
internal data class ReadyAssignment(val dogId: String, val assignmentRevision: Long)

internal interface PreparedLinkResource : AutoCloseable {
    /** False after transport lost, idle channel invalidated or handle consumed. */
    val usable: Boolean
}

/**
 * Main-thread-owned bounded warm-link leases. An explicit user command claims
 * ownership exactly once; pool expiry, background and stale monitors cannot
 * close a claimed handle. No Bluetooth API, timer, or command generation here.
 *
 * Only genuinely observed owner-matched connectable candidates enter reserve().
 * Finite ready leases and cooldown permit other owners' phones access, including
 * during a long foreground session. Repeated failed handshakes back off.
 */
internal class ForegroundReadyPool<L : PreparedLinkResource>(private val now: () -> Long) {
    class Reservation internal constructor(val assignment: ReadyAssignment, internal val serial: Long)
    private data class Entry<L>(val link: L, val readyAt: Long)
    private val entries = linkedMapOf<ReadyAssignment,Entry<L>>()
    private val preparing = linkedMapOf<ReadyAssignment,Reservation>()
    private val eligibleAt = mutableMapOf<ReadyAssignment,Long>()
    private val failures = mutableMapOf<ReadyAssignment,Int>()
    private var serial = 0L
    var foreground = false
        private set

    fun setForeground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (!active) {
            cancelPreparations()
            for ((id,entry) in entries.toList()) {
                entries.remove(id)
                entry.link.close()
                cooldown(id, PAUSE_COOLDOWN_MS)
            }
        }
    }

    fun reserve(candidates: List<ReadyAssignment>, soundingLinks: Int): List<Reservation> {
        require(soundingLinks >= 0)
        prune()
        if (!foreground) return emptyList()
        val capacity = (MAX_CONNECTIONS - soundingLinks - entries.size - preparing.size).coerceAtLeast(0)
        val time = now()
        return candidates.distinct()
            .filter { it !in entries && it !in preparing && time >= (eligibleAt[it] ?: Long.MIN_VALUE) }
            // Prefer never-attempted or long-waiting items instead of monopolising
            // the first three list entries when more trackers are enrolled.
            .sortedBy { eligibleAt[it] ?: Long.MIN_VALUE }
            .take(capacity)
            .map { Reservation(it,++serial).also { reservation -> preparing[it] = reservation } }
    }

    fun publish(reservation: Reservation, link: L): Boolean {
        val id=reservation.assignment
        if (!foreground || preparing[id] != reservation || id in entries) {
            link.close()
            return false
        }
        preparing.remove(id)
        if (!link.usable) {
            link.close()
            cooldownAfterFailure(id)
            return false
        }
        // A peer that repeatedly drops immediately after authentication
        // must continue exponential cooldown; reset only after a stable
        // expired lease or a deliberate valid claim.
        entries[id]=Entry(link,now())
        return true
    }

    fun abandon(reservation: Reservation, failed: Boolean) {
        val id=reservation.assignment
        if (preparing[id]!=reservation) return
        preparing.remove(id)
        if(failed)cooldownAfterFailure(id)
    }

    /** Explicit command interrupts preparation, but may use another already-ready link. */
    fun cancelPreparations() { preparing.clear() }

    /** Close all idle handles before the authenticated assignment mutation. */
    fun clearAssignments() {
        cancelPreparations()
        entries.values.forEach { it.link.close() }
        entries.clear()
        eligibleAt.clear()
        failures.clear()
    }

    /** A stale callback cannot affect a claimed/replaced link. */
    fun discard(id: ReadyAssignment, expected: L, failed: Boolean): Boolean {
        val item=entries[id] ?: return false
        if(item.link !== expected)return false
        entries.remove(id)
        item.link.close()
        if(failed)cooldownAfterFailure(id) else {
            failures.remove(id)
            cooldown(id,IDLE_COOLDOWN_MS)
        }
        return true
    }

    fun readyKeys(): Set<ReadyAssignment> {
        prune()
        return entries.keys.toSet()
    }

    /** Borrow an existing lease for a read only. Never claim, renew or create one. */
    fun peek(id: ReadyAssignment): L? {
        prune()
        return entries[id]?.link
    }

    /** Consumes a prepared handle; no pool code can close it afterwards. */
    fun claim(id: ReadyAssignment): L? {
        prune()
        val entry=entries.remove(id) ?: return null
        cooldown(id,IDLE_COOLDOWN_MS)
        // A callback may have invalidated it between prune and removal.
        if(!entry.link.usable){
            entry.link.close()
            cooldownAfterFailure(id)
            return null
        }
        failures.remove(id)
        return entry.link
    }

    /** Free slots for explicit cold Ring/Stop, evict idle only. A safety Stop
     * can be attempted by caller even when no spare idle capacity remains. */
    fun makeRoom(soundingLinks: Int,extraNeeded: Int): Boolean {
        require(soundingLinks>=0&&extraNeeded>=0)
        prune()
        while(soundingLinks+extraNeeded+entries.size+preparing.size>MAX_CONNECTIONS && entries.isNotEmpty()){
            val(id,entry)=entries.entries.first()
            discard(id,entry.link,failed=false)
        }
        return soundingLinks+extraNeeded+entries.size+preparing.size<=MAX_CONNECTIONS
    }

    private fun prune() {
        val time=now()
        for((id,entry) in entries.toList()){
            val elapsed=time-entry.readyAt
            if(elapsed !in 0 until LEASE_MS || !entry.link.usable) {
                discard(id,entry.link,failed=!entry.link.usable)
            }
        }
    }

    private fun cooldown(id:ReadyAssignment,delayMs:Long) {
        eligibleAt[id]=now()+delayMs
    }
    private fun cooldownAfterFailure(id:ReadyAssignment) {
        val count=((failures[id]?:0)+1).coerceAtMost(4)
        failures[id]=count
        cooldown(id,(FAILURE_BASE_MS * (1L shl (count-1))).coerceAtMost(MAX_FAILURE_COOLDOWN_MS))
    }

    companion object {
        const val MAX_CONNECTIONS=3
        const val MAX_CONCURRENT_PREPARATIONS=2
        const val LEASE_MS=20_000L
        const val IDLE_COOLDOWN_MS=15_000L
        const val PAUSE_COOLDOWN_MS=5_000L
        const val FAILURE_BASE_MS=15_000L
        const val MAX_FAILURE_COOLDOWN_MS=120_000L
    }
}
