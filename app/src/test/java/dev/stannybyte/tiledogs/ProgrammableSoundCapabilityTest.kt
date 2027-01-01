package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class ProgrammableSoundCapabilityTest {
    // Code/MIC/channel are removed before this parser. The complete documented
    // payload starts with MPS, three feature bytes and a four-byte nonce.
    private val fullReady = byteArrayOf(0x13,0x08,0,0x02,0x21,0x43,0x65,0x7f)

    @Test fun fullDocumentedReadyCanAdvertiseSoundProgramming() {
        assertEquals(ProgrammableSoundCapability.ADVERTISED,
            TileProtocol.programmableSoundCapability(fullReady))
        assertEquals(ProgrammableSoundCapability.ADVERTISED,
            TileProtocol.programmableSoundCapability(fullReady + byteArrayOf(0,0,0)))
    }

    @Test fun missingCompleteHeaderNeverClaimsSupportOrNonSupport() {
        for (size in 0..7) assertEquals("payload length $size",
            ProgrammableSoundCapability.UNKNOWN,TileProtocol.programmableSoundCapability(fullReady.copyOf(size)))
    }

    @Test fun completeReplyWithoutTpsMeansNotAdvertised() {
        val notAdvertised=fullReady.copyOf().also { it[3]=0 }
        assertEquals(ProgrammableSoundCapability.NOT_ADVERTISED,
            TileProtocol.programmableSoundCapability(notAdvertised))
        // TSD and other future extended-feature bytes cannot be mistaken for TPS.
        assertEquals(ProgrammableSoundCapability.NOT_ADVERTISED,
            TileProtocol.programmableSoundCapability(notAdvertised + byteArrayOf(0,2)))
        assertEquals(ProgrammableSoundCapability.NOT_ADVERTISED,
            TileProtocol.programmableSoundCapability(notAdvertised.also { it[3]=1 }))
    }

    @Test fun inconsistentProgrammingFlagWithoutOrdinarySongRemainsUnknown() {
        assertEquals(ProgrammableSoundCapability.UNKNOWN,
            TileProtocol.programmableSoundCapability(fullReady.copyOf().also { it[1]=0 }))
    }

    @Test fun exportContainsOnlyFixedStatusAndCheckAction() {
        for (capability in ProgrammableSoundCapability.entries) {
            val event = DiagnosticEvent(DiagnosticKind.COMMAND,action=RingAction.CHECK,
                code=capability.diagnosticCode,moment=1000L).line()
            assertEquals("1970-01-01T00:00:01Z COMMAND action=CHECK code=${capability.diagnosticCode}",event)
        }
    }
}
