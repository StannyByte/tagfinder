package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class FreshOwnerDeviceCacheTest {
    @Test fun exactOwnerAndFreshnessOnly() {
        var clock = 100L
        val cache = FreshOwnerDeviceCache<String> { clock }
        cache.seen("synthetic1","address1","device1")
        assertEquals("device1",cache.get("synthetic1",RingAction.RING))
        assertNull(cache.get("synthetic2",RingAction.STOP))
        clock = 5101
        assertNull(cache.get("synthetic1",RingAction.RING))
    }
    @Test fun stopGraceSurvivesOnlyVerifiedRingOnExactDevice() {
        var clock = 100L
        val cache = FreshOwnerDeviceCache<String> { clock }
        cache.seen("synthetic1","address1","device1")
        cache.afterAuthenticatedRing("synthetic1","address1","device1")
        clock = 6000
        assertEquals("device1",cache.get("synthetic1",RingAction.STOP))
        // A rotating new owner-matched device replaces stale address and stop grace.
        cache.seen("synthetic1","address2","device2")
        assertEquals("device2",cache.get("synthetic1",RingAction.RING))
        clock = 11001
        assertNull(cache.get("synthetic1",RingAction.STOP))
    }
    @Test fun secondRingDoesNotExtendStopGraceAndExpiredStopFails() {
        var clock = 100L
        val cache = FreshOwnerDeviceCache<String> { clock }
        cache.seen("synthetic1","address1","device1")
        cache.afterAuthenticatedRing("synthetic1","address1","device1")
        clock = 6000
        assertNull(cache.get("synthetic1",RingAction.RING))
        assertEquals("device1",cache.get("synthetic1",RingAction.STOP))
        clock = 20101
        assertNull(cache.get("synthetic1",RingAction.STOP))
    }
    @Test fun delayedAndOutOfOrderAdvertCannotExtendFreshAddressWindow() {
        var clock = 10_000L
        val cache = FreshOwnerDeviceCache<String> { clock }
        cache.seen("synthetic1","address1","device1",observedAt=6_000L)
        assertEquals("device1",cache.get("synthetic1",RingAction.RING))
        cache.seen("synthetic1","older-address","older",observedAt=5_500L)
        assertEquals("device1",cache.get("synthetic1",RingAction.RING))
        clock=11_001L
        assertNull(cache.get("synthetic1",RingAction.RING))
        cache.seen("synthetic1","delayed-address","delayed",observedAt=5_000L)
        assertNull(cache.get("synthetic1",RingAction.RING))
    }
    @Test fun failureAndBluetoothStateInvalidate() {
        var clock = 100L
        val cache = FreshOwnerDeviceCache<String> { clock }
        cache.seen("synthetic1","address1","device1")
        cache.afterAuthenticatedRing("synthetic1","address1","device1")
        cache.invalidate("synthetic1")
        assertNull(cache.get("synthetic1",RingAction.STOP))
        cache.seen("synthetic1","address1","device1")
        cache.seen("synthetic2","address2","device2")
        cache.clear()
        assertNull(cache.get("synthetic1",RingAction.RING))
        assertNull(cache.get("synthetic2",RingAction.STOP))
    }
}
