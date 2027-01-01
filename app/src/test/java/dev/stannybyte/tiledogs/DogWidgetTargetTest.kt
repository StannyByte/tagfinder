package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class DogWidgetTargetTest {
    private val firstItemId = "00112233-4455-6677-8899-aabbccddeeff"
    private val secondItemId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    private val original = DogWidgetTarget(17, firstItemId, 0L, RingAction.RING)

    @Test fun scopedTokensAreRoundTripAndUnique() {
        assertEquals(original, DogWidgetTarget.parse(original.uri()))
        val variants = listOf(
            original,
            original.copy(widgetId = 18),
            original.copy(dogId = secondItemId),
            original.copy(assignmentRevision = 1L),
            original.copy(action = RingAction.STOP),
        )
        assertEquals(variants.size, variants.map { it.uri() }.toSet().size)
        variants.forEach { assertEquals(it, DogWidgetTarget.parse(it.uri())) }
        assertFalse(original.uri().contains("key", ignoreCase = true))
    }

    @Test fun rejectsMalformedOrUnwantedOperations() {
        val bad = listOf(
            null, "", "tiledogs-widget://configure/17",
            "https://command/17/$firstItemId/0/ring",
            "tiledogs-widget://command/0/$firstItemId/0/ring",
            "tiledogs-widget://command/-1/$firstItemId/0/ring",
            "tiledogs-widget://command/01/$firstItemId/0/ring",
            "tiledogs-widget://command/2147483648/$firstItemId/0/ring",
            "tiledogs-widget://command/17/address/0/ring",
            "tiledogs-widget://command/17/$firstItemId/-1/ring",
            "tiledogs-widget://command/17/$firstItemId/9223372036854775808/ring",
            "tiledogs-widget://command/17/$firstItemId/0/check",
            "tiledogs-widget://command/17/$firstItemId/0/RING",
            original.uri() + "?dog=$secondItemId",
            original.uri() + "/stop",
            original.uri() + "#stop",
        )
        bad.forEach { assertNull(it, DogWidgetTarget.parse(it)) }
    }

    @Test fun checksOwnWidgetAndLiveAssignment() {
        assertNull(original.rejection(true, firstItemId, 0L))
        assertEquals(WidgetSubmitResult.NOT_FOUND, original.rejection(false, firstItemId, 0L))
        assertEquals(WidgetSubmitResult.NOT_FOUND, original.rejection(true, null, 0L))
        assertEquals(WidgetSubmitResult.NOT_FOUND, original.rejection(true, firstItemId, null))
        assertEquals(WidgetSubmitResult.STALE_ASSIGNMENT, original.rejection(true, secondItemId, 0L))
        assertEquals(WidgetSubmitResult.STALE_ASSIGNMENT, original.rejection(true, firstItemId, 1L))
        // The widget remains bound to the item UUID when the user replaces its
        // tracker; only a freshly rendered assignment revision can operate it.
        val replacement = original.copy(assignmentRevision = 1L)
        assertNull(replacement.rejection(true, firstItemId, 1L))
        assertEquals(WidgetSubmitResult.STALE_ASSIGNMENT, replacement.rejection(true, firstItemId, 0L))
    }

    @Test fun automaticCommandIsNeverReplayedOnRestoreOrHistory() {
        assertTrue(WidgetLaunchPolicy.autoStart(restored = false, fromHistory = false))
        assertFalse(WidgetLaunchPolicy.autoStart(restored = true, fromHistory = false))
        assertFalse(WidgetLaunchPolicy.autoStart(restored = false, fromHistory = true))
        assertFalse(WidgetLaunchPolicy.autoStart(restored = true, fromHistory = true))
    }

    @Test fun foregroundGateRejectsLateAndLockedActions() {
        assertTrue(WidgetLaunchPolicy.foreground(resumed = true, closing = false, unlocked = true))
        assertFalse(WidgetLaunchPolicy.foreground(resumed = false, closing = false, unlocked = true))
        assertFalse(WidgetLaunchPolicy.foreground(resumed = true, closing = true, unlocked = true))
        assertFalse(WidgetLaunchPolicy.foreground(resumed = true, closing = false, unlocked = false))
    }
}
