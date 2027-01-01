package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class OwnedAdvertisementResolverTest {
    @Test fun legacyAndRotatingAdvertisementsResolveOnlyOwner() {
        val owner = CollarGrant("0011223344556677", "Synthetic", null, ByteArray(16) { it.toByte() }, AccountTrackerRole.OWNER)
        val resolver = OwnedAdvertisementResolver(listOf(owner))
        assertEquals(owner.id, resolver.resolve("00:11:22:33:44:55", null)?.id)
        assertEquals(owner.id, resolver.resolve("C0:11:22:33:44:55", null)?.id)
        val public = "00000011223344556677".hex()
        assertEquals(owner.id, resolver.resolve("FA:01:02:03:04:05", public)?.id)

        // Known answer computed independently using Python's standard HMAC
        // with synthetic key bytes 0..15, tile ID above and counter 123.
        val private = "0200021005b27b53b214".hex()
        assertEquals(owner.id, resolver.resolve("FA:01:02:03:04:06", private)?.id)
        val never = private.copyOf().also { it[1] = 4 }
        assertEquals(false, resolver.resolve("FA:01:02:03:04:06", never)?.connectAllowed)

        // Unknown advertised identity must not match even a coincident MAC.
        val unknown = private.copyOf().also { it[9] = 1 }
        assertNull(resolver.resolve("C0:11:22:33:44:55", unknown))
        assertNull(resolver.resolve("FA:01:02:03:04:07", null))
        owner.close()
    }

    @Test fun collisionInLegacyAddressDoesNotChooseArbitrarily() {
        val one = CollarGrant("0011223344556677","One",null,ByteArray(16) { 1 }, AccountTrackerRole.OWNER)
        val two = CollarGrant("C011223344556688","Two",null,ByteArray(16) { 2 }, AccountTrackerRole.OWNER)
        val resolver = OwnedAdvertisementResolver(listOf(one,two))
        assertNull(resolver.resolve("C0:11:22:33:44:55",null))
        one.close()
        two.close()
    }

    private fun String.hex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
