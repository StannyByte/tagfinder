package dev.stannybyte.tiledogs

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadyInvalidationTest {
    @Test fun boundedAndroidCloseCodeNeverInventsASpecificCause() {
        for(status in listOf(0,8,19,22,133,256,9999)) {
            val code=ReadyInvalidation.gattClosed(status).diagnosticCode
            assertEquals("READY_GATT_CLOSE_$status",code)
            assertEquals(code,LiveDiagnosticCodes.filter(code))
        }
        assertEquals("READY_GATT_CLOSE_UNKNOWN",ReadyInvalidation.gattClosed(-1).diagnosticCode)
        assertEquals("READY_GATT_CLOSE_UNKNOWN",ReadyInvalidation.gattClosed(Int.MAX_VALUE).diagnosticCode)
    }
    @Test fun unconsumedReplyAndUnknownLinkInvalidationAreDistinctWithoutAPayload() {
        assertEquals("READY_UNSOLICITED_REPLY",ReadyInvalidation.UNSOLICITED_REPLY.diagnosticCode)
        assertEquals("READY_LINK_INVALIDATED",ReadyInvalidation.LINK_INVALIDATED.diagnosticCode)
    }
}
