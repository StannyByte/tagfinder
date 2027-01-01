package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class AppearanceTest {
    @Test fun absentOrUnrecognisedPreferenceDefaultsToSystem() {
        assertEquals(Appearance.SYSTEM, Appearance.fromSaved(null))
        assertEquals(Appearance.SYSTEM, Appearance.fromSaved("unexpected"))
        Appearance.entries.forEach { assertEquals(it, Appearance.fromSaved(it.name)) }
    }

    @Test fun systemFollowsConfigurationWithoutOverridingExplicitChoice() {
        assertTrue(Appearance.SYSTEM.isDark(true))
        assertFalse(Appearance.SYSTEM.isDark(false))
        assertTrue(Appearance.DARK.isDark(false))
        assertFalse(Appearance.LIGHT.isDark(true))
    }

    @Test fun mapThemeUsesAuditedLocalAssetAndKnownLightProvider() {
        assertEquals("asset://tagfinder-dark-style.json", EmbeddedBasemapPolicy.style(true))
        assertEquals("https://tiles.openfreemap.org/styles/bright", EmbeddedBasemapPolicy.style(false))
    }
}
