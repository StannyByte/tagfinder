package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class LiveDiagnosticWindowTest {
    @Test fun offByDefaultAndNotRetainedAcrossProcessRestart() {
        var now=100L
        val window=LiveDiagnosticWindow{now}
        assertFalse(window.enabled())
        window.set(true);assertTrue(window.enabled())
        assertFalse(LiveDiagnosticWindow{now}.enabled())
        window.set(false);assertFalse(window.enabled())
    }
    @Test fun optInAutomaticallyExpiresAtFifteenMinutes() {
        var now=0L
        val window=LiveDiagnosticWindow{now}
        window.set(true)
        now=LiveDiagnosticWindow.DURATION_MS-1;assertTrue(window.enabled())
        now=LiveDiagnosticWindow.DURATION_MS;assertFalse(window.enabled())
        window.set(true);assertTrue(window.enabled())
    }
    @Test fun logcatCodeAllowlistRejectsEvenValidLookingSecret() {
        for(code in listOf("ABCDEF1234567890","USER_ALICE","TOKEN_1234","GATT_CLOSE_12345678","GATT_CLOSE_133_123","READY_GATT_CLOSE_12345678","READY_GATT_CLOSE_ADDRESS"))
            assertEquals("REDACTED",LiveDiagnosticCodes.filter(code))
        for(code in listOf("STARTED_BOOST","STARTED_PULSE","READY_AUTHENTICATED","READY_NO_FRESH_ADVERT","READY_UNSOLICITED_REPLY","READY_LINK_INVALIDATED","READY_GATT_CLOSE_UNKNOWN","READY_GATT_CLOSE_133","SCAN_FAILED_2","GATT_CLOSE_133","GATT_CLOSE_133_2","TPS_ADVERTISED"))
            assertEquals(code,LiveDiagnosticCodes.filter(code))
    }
}
