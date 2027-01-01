package dev.stannybyte.tiledogs

/**
 * In-memory only. Only a previously owner-matched connectable result may be
 * inserted. An authenticated Ring ACK can extend the exact same peripheral for
 * an immediate Stop; it never extends eligibility for another Ring.
 */
internal class FreshOwnerDeviceCache<T>(private val now: () -> Long) {
    private class Item<T>(val device: T, val address: String, val seen: Long, val stopReady: Long?)
    private val items = mutableMapOf<String,Item<T>>()

    @Synchronized
    fun seen(ownerId: String, address: String, device: T, observedAt: Long = now()) {
        val old = items[ownerId]
        if (now() - observedAt !in 0L..5000L || (old != null && observedAt < old.seen)) return
        items[ownerId] = Item(device, address, observedAt, old?.takeIf { it.address == address }?.stopReady)
    }

    @Synchronized
    fun afterAuthenticatedRing(ownerId: String, address: String, device: T) {
        val previous = items[ownerId]?.takeIf { it.address == address }
        // A verified connection proves the exact peripheral at this moment.
        // This grace period applies to Stop only.
        items[ownerId] = Item(device, address, previous?.seen ?: (now() - 5001L), now())
    }

    @Synchronized
    fun get(ownerId: String, action: RingAction): T? {
        val item = items[ownerId] ?: return null
        val instant = now()
        val fresh = instant - item.seen in 0L..5000L
        val stopGrace = item.stopReady?.let { instant - it in 0L..20000L } == true
        return if (fresh || (action == RingAction.STOP && stopGrace)) item.device else {
            if (!stopGrace) items.remove(ownerId)
            null
        }
    }

    @Synchronized fun invalidate(ownerId: String) { items.remove(ownerId) }
    @Synchronized fun clear() { items.clear() }
}
