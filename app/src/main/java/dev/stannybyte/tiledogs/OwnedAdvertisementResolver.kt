// Legacy address and owner-derived identity matching from python-tile-ble,
// licensed under MIT (2026 Joost Lekkerkerker), upstream PR34.
// Used exclusively to resolve trackers for which the user has an owner grant.
package dev.stannybyte.tiledogs

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class OwnedAdvertisementResolver(owned: List<CollarGrant>) {
    private val privateIds = HashMap<Long, String?>()
    private val publicIds = HashMap<Long, String?>()
    private val legacy = HashMap<String, MutableSet<String>>()

    init {
        for (grant in owned) {
            grant.address?.let { legacy.getOrPut(it) { mutableSetOf() }.add(grant.id) }
            val tile = grant.id.takeIf { it.matches(Regex("^[0-9a-fA-F]{16}$")) }?.let(::decodeHex) ?: continue
            val staticAddress = tile.copyOf(6)
            legacy.getOrPut(asAddress(staticAddress)) { mutableSetOf() }.add(grant.id)
            staticAddress[0] = (staticAddress[0].toInt() or 0xC0).toByte()
            legacy.getOrPut(asAddress(staticAddress)) { mutableSetOf() }.add(grant.id)
            insert(publicIds, ByteBuffer.wrap(tile).long, grant.id)
            val ownerKey = grant.keyCopy()
            try {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(ownerKey, "HmacSHA256"))
                val identityKey = mac.doFinal((tile + "identity".toByteArray(Charsets.US_ASCII)).copyOf(32)).copyOf(16)
                try {
                    mac.init(SecretKeySpec(identityKey, "HmacSHA256"))
                    val counterData = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
                    for (counter in 0..8640) {
                        counterData.putInt(0, counter)
                        val hash = mac.doFinal(counterData.array())
                        insert(privateIds, ByteBuffer.wrap(hash).long, grant.id)
                    }
                } finally { identityKey.fill(0) }
            } finally { ownerKey.fill(0) }
        }
    }

    data class Match(val id: String, val connectAllowed: Boolean)

    /**
     * Prefer the owner-key-resolved rotating service data. Unknown IDs never
     * fall back to a coincident address when the advertisement identifies itself.
     */
    fun resolve(address: String, serviceData: ByteArray?): Match? {
        if (serviceData != null && serviceData.size >= 10) {
            val version = serviceData[0].toInt() and 255
            val flags = serviceData[1].toInt() and 255
            val advertised = ByteBuffer.wrap(serviceData, 2, 8).long
            val id = when (version) {
                0 -> publicIds[advertised]
                2 -> privateIds[advertised]
                else -> null
            }
            if (id != null) {
                val never = (flags and 0x01) == 0 && (flags and 0x30) != 0x30 && (flags and 0x06) == 0x04
                return Match(id, !never)
            }
            return null
        }
        return legacy[address.uppercase(Locale.ROOT)]?.singleOrNull()?.let { Match(it, true) }
    }

    private fun insert(dest: MutableMap<Long, String?>, value: Long, id: String) {
        if (dest.containsKey(value)) dest[value] = null else dest[value] = id
    }

    private fun decodeHex(input: String): ByteArray =
        input.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun asAddress(bytes: ByteArray): String =
        bytes.joinToString(":") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }
}
