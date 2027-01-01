package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class BasemapBootstrapTest {
    @Test fun mapLibreAppContextInitialisesBeforeHttpStaticUserAgent() {
        val events = mutableListOf<String>()
        BasemapBootstrap.run(
            initSdk = { events.add("SDK") },
            installHttp = { assertEquals(listOf("SDK"), events); events.add("HTTP") }
        )
        assertEquals(listOf("SDK", "HTTP"), events)
    }

    @Test fun sdkFailureNeverInstallsHttpOrContinues() {
        var installed = false
        assertThrows(IllegalStateException::class.java) {
            BasemapBootstrap.run(initSdk = { error("synthetic failure") },
                installHttp = { installed = true })
        }
        assertFalse(installed)
    }
}
