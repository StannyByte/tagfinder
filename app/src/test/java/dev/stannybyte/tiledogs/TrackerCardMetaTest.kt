package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class TrackerCardMetaTest {
    private val now = 1_800_000_000_000L
    private fun dog(seenAt: Long?, battery: BatteryReading? = null) =
        DogDisplay(id = "d1", name = "Keys", seenAt = seenAt, battery = battery)
    private fun standard(percent: Int) =
        BatteryReading(BatterySource.STANDARD_BLE, now, percent = percent)
    private fun account(status: BatteryStatus) =
        BatteryReading(BatterySource.OWNER_ACCOUNT, now, status = status)

    @Test fun lastSeenAgeAndLowBatteryShareOneSupportingLine() {
        val meta = trackerCardMeta(
            dog(now - 12 * 60_000, standard(12)),
            now,
            "Connected · ready",
        )
        assertEquals("Last seen 12m ago · Battery Low 12%", meta?.text)
        assertEquals("Last seen 12m ago", meta?.lastSeen)
        assertEquals("Battery Low 12%", meta?.battery)
    }

    @Test fun statusAlreadyShowingObservationDoesNotRepeatLastSeen() {
        val seenAt = now - 12 * 60_000
        val status = PresenceFreshness.observationLabel(seenAt, now)
        assertEquals("Last seen 12m ago", status)
        assertEquals("Battery Low 12%", trackerCardMeta(dog(seenAt, standard(12)), now, status)?.text)
        assertNull(trackerCardMeta(dog(seenAt, standard(80)), now, status))
        val nearby = dog(now - 5_000, standard(15))
        assertEquals(
            "Battery Low 15%",
            trackerCardMeta(nearby, now, PresenceFreshness.observationLabel(nearby.seenAt, now))?.text,
        )
    }

    @Test fun accountBatteryStatesUseReadableLabels() {
        assertEquals("Battery Low", trackerCardMeta(dog(null, account(BatteryStatus.LOW)), now, "Connected · ready")?.text)
        assertEquals("Battery Dead", trackerCardMeta(dog(null, account(BatteryStatus.DEAD)), now, "Connected · ready")?.text)
        assertNull(trackerCardMeta(dog(null, account(BatteryStatus.HEALTHY)), now, "Connected · ready"))
    }

    @Test fun healthyAndUnknownBatteriesAreHidden() {
        assertEquals(
            "Last seen 5s ago",
            trackerCardMeta(dog(now - 5_000, standard(80)), now, "Connected · ready")?.text,
        )
        assertEquals(
            "Last seen just now",
            trackerCardMeta(dog(now - 500), now, "Working…")?.text,
        )
        assertNull(trackerCardMeta(dog(null, standard(80)), now, "Connected · ready"))
        assertNull(trackerCardMeta(dog(null), now, "Connected · ready"))
    }
}
