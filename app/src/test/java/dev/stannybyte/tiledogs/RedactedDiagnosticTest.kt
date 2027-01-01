package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class RedactedDiagnosticTest {
    @Test fun structuredEventsExcludeArbitrarySensitiveValues() {
        val bad = DiagnosticEvent(DiagnosticKind.COMMAND, RingAction.RING,
            ConnectionPhase.FAILED, "secret:AA:BB:CC:DD:EE:FF",
            elapsedMs = 42, matchedCount = 2, moment = 1000L).line()
        assertTrue(bad.contains("code=REDACTED"))
        assertFalse(bad.contains("secret"))
        assertFalse(bad.contains("AA:BB"))
        assertTrue(bad.contains("elapsed_ms=42"))
    }
    @Test fun aggregateScanCoverageContainsNoIndividualIdentity() {
        val event=DiagnosticEvent(DiagnosticKind.SCAN,code="COMPLETE",elapsedMs=8000,matchedCount=1,targetCount=3,connectableCount=0).line()
        assertTrue(event.contains("owned_matches=1"));assertTrue(event.contains("owned_targets=3"))
        assertTrue(event.contains("owned_connectable=0"))
    }
    @Test fun temporaryLiveLineIsNarrowerThanLocalExportAndNoAuthEvents() {
        val secret=DiagnosticEvent(DiagnosticKind.COMMAND,RingAction.CHECK,code="A1B2C3D4E5F6",moment=1000L)
        assertFalse(secret.liveLine()!!.contains("A1B2C3D4E5F6"))
        assertTrue(secret.liveLine()!!.contains("REDACTED"))
        val scan=DiagnosticEvent(DiagnosticKind.SCAN,code="COMPLETE",matchedCount=2,targetCount=3,connectableCount=1,elapsedMs=456)
        assertTrue(scan.liveLine()!!.contains("owned_targets=3"))
        assertTrue(scan.liveLine()!!.contains("owned_matches=2"))
        assertTrue(scan.liveLine()!!.contains("owned_connectable=1"))
        assertNull(DiagnosticEvent(DiagnosticKind.AUTH,code="OWNER_INVENTORY").liveLine())
    }
    @Test fun knownFailureCodeAndCountRetained() {
        val event = DiagnosticEvent(DiagnosticKind.COMMAND, RingAction.STOP,
            ConnectionPhase.STOP_UNCONFIRMED, "GATT_CLOSE_133", 470, 2, 1000L).line()
        assertTrue(event.contains("code=GATT_CLOSE_133"))
        assertTrue(event.contains("owned_matches=2"))
    }
}
