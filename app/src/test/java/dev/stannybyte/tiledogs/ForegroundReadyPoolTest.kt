package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

/** Pure ownership/lifetime policy. No real Bluetooth, account or Android runtime. */
class ForegroundReadyPoolTest {
    private class Link : PreparedLinkResource {
        var healthy = true
        var closes = 0
        override val usable: Boolean get() = healthy && closes == 0
        override fun close() { closes++ }
    }
    private val keys = ReadyAssignment("keys", 1L)
    private val wallet = ReadyAssignment("wallet", 1L)
    private val luggage = ReadyAssignment("luggage", 1L)
    private var now = 10_000L
    private fun pool() = ForegroundReadyPool<Link> { now }

    @Test fun foregroundLeaseCanBeClaimedOnceWithoutClosingItsConnection() {
        val pool = pool()
        assertTrue(pool.reserve(listOf(keys), 0).isEmpty())
        pool.setForeground(true)
        val reservation = pool.reserve(listOf(keys), 0).single()
        val link = Link()
        assertTrue(pool.publish(reservation, link))
        assertEquals(setOf(keys), pool.readyKeys())
        assertSame(link, pool.claim(keys))
        assertNull(pool.claim(keys))
        assertEquals(0, link.closes) // caller now owns it
        assertFalse(pool.discard(keys, link, failed = true))
        assertTrue(pool.reserve(listOf(keys), 0).isEmpty()) // cooldown
        link.close()
    }

    @Test fun foregroundPauseClosesIdleLinksAndRejectsLateHandshakeCompletion() {
        val pool = pool()
        pool.setForeground(true)
        val entries = pool.reserve(listOf(keys, wallet), 0)
        val keyLink = Link()
        assertTrue(pool.publish(entries[0], keyLink))
        pool.setForeground(false)
        assertEquals(1, keyLink.closes)
        val late = Link()
        assertFalse(pool.publish(entries[1], late))
        assertEquals(1, late.closes)
        assertTrue(pool.readyKeys().isEmpty())
    }

    @Test fun leaseExpiryThenCooldownAllowsLongOpenForegroundToPrepareAgain() {
        val pool = pool()
        pool.setForeground(true)
        repeat(3) {
            val reservation = pool.reserve(listOf(keys), 0).single()
            val link = Link()
            assertTrue(pool.publish(reservation, link))
            now += ForegroundReadyPool.LEASE_MS
            assertTrue(pool.readyKeys().isEmpty())
            assertEquals(1, link.closes)
            assertTrue(pool.reserve(listOf(keys), 0).isEmpty())
            now += ForegroundReadyPool.IDLE_COOLDOWN_MS
        }
        assertEquals(1, pool.reserve(listOf(keys), 0).size)
    }

    @Test fun activeSoundingLinksReduceIdleConnectionBudget() {
        val pool = pool()
        pool.setForeground(true)
        val reservations = pool.reserve(listOf(keys, wallet, luggage), soundingLinks = 1)
        assertEquals(2, reservations.size)
        for (r in reservations) assertTrue(pool.publish(r, Link()))
        assertEquals(2, pool.readyKeys().size)
        assertTrue(pool.reserve(listOf(luggage), soundingLinks = 1).isEmpty())
        // Explicit cold Ring may evict an idle lease, not a sounding link.
        assertTrue(pool.makeRoom(soundingLinks = 1, extraNeeded = 1))
        assertEquals(1, pool.readyKeys().size)
        assertFalse(pool.makeRoom(soundingLinks = 3, extraNeeded = 1))
        assertTrue(pool.readyKeys().isEmpty())
    }

    @Test fun failedConnectionsBackOffAndNeverReconnectInATightLoop() {
        val pool = pool()
        pool.setForeground(true)
        val initial = pool.reserve(listOf(keys), 0).single()
        pool.abandon(initial, failed = true)
        assertTrue(pool.reserve(listOf(keys), 0).isEmpty())
        now += ForegroundReadyPool.FAILURE_BASE_MS
        val next = pool.reserve(listOf(keys), 0).single()
        pool.abandon(next, failed = true)
        now += ForegroundReadyPool.FAILURE_BASE_MS
        assertTrue(pool.reserve(listOf(keys), 0).isEmpty())
        now += ForegroundReadyPool.FAILURE_BASE_MS
        val third = pool.reserve(listOf(keys), 0).single()
        assertTrue(pool.publish(third, Link()))
    }

    @Test fun repeatedEarlyLinkLossIncreasesBackoffEvenAfterAuthentication() {
        val pool = pool()
        pool.setForeground(true)
        val first=Link()
        assertTrue(pool.publish(pool.reserve(listOf(keys),0).single(),first))
        assertTrue(pool.discard(keys,first,failed=true))
        now += ForegroundReadyPool.FAILURE_BASE_MS
        val second=Link()
        assertTrue(pool.publish(pool.reserve(listOf(keys),0).single(),second))
        assertTrue(pool.discard(keys,second,failed=true))
        now += ForegroundReadyPool.FAILURE_BASE_MS
        assertTrue(pool.reserve(listOf(keys),0).isEmpty())
        now += ForegroundReadyPool.FAILURE_BASE_MS
        assertEquals(1,pool.reserve(listOf(keys),0).size)
    }

    @Test fun lostOrRetiredAssignmentCanNeverBeClaimedAsReady() {
        val pool = pool()
        pool.setForeground(true)
        val reservation = pool.reserve(listOf(keys), 0).single()
        val link = Link()
        assertTrue(pool.publish(reservation, link))
        assertNull(pool.claim(keys.copy(assignmentRevision = 2L)))
        link.healthy = false
        assertNull(pool.claim(keys))
        assertEquals(1, link.closes)
        now += ForegroundReadyPool.FAILURE_BASE_MS
        val replacement = keys.copy(assignmentRevision = 2L)
        val assigned = pool.reserve(listOf(replacement), 0).single()
        val next = Link()
        assertTrue(pool.publish(assigned, next))
        pool.clearAssignments()
        assertEquals(1, next.closes)
        assertNull(pool.claim(replacement))
    }

    @Test fun preemptionCancelsOnlyUnfinishedWarmupsAndPreservesReadyLinks() {
        val pool = pool()
        pool.setForeground(true)
        val reservations = pool.reserve(listOf(keys, wallet), 0)
        val ready = Link()
        assertTrue(pool.publish(reservations[0], ready))
        pool.cancelPreparations()
        val late = Link()
        assertFalse(pool.publish(reservations[1], late))
        assertEquals(1, late.closes)
        assertSame(ready, pool.claim(keys))
        assertEquals(0, ready.closes)
    }
}
