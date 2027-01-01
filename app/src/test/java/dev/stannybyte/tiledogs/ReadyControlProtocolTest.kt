package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class ReadyControlProtocolTest {
    private val key=ByteArray(16){it.toByte()}
    private val cid=7
    private fun received(nonce:Long,vararg contents:Byte):ByteArray {
        val body=contents
        return byteArrayOf(cid.toByte())+body+TileProtocol.mic(key,nonce,0,body)
    }
    @Test fun onlyModernCompleteNegotiatedCapability() {
        val ready=byteArrayOf(20,0x08,0x02,0,0,0,0,0)
        assertTrue(ReadyControlProtocol.tkaAdvertised(ready))
        assertFalse(ReadyControlProtocol.tkaAdvertised(ready.copyOf(7)))
        assertFalse(ReadyControlProtocol.tkaAdvertised(byteArrayOf(20,0x40,0,0,0,0,0,0)))
    }
    @Test fun exactMicCidNonceAndSubtypeRequired() {
        val frame=received(2,0x0a,0x03)
        assertEquals(7,frame.size)
        assertEquals(ReadyControl.TKA_CHECK,ReadyControlProtocol.inspect(cid,key,2,frame,true))
        assertEquals(ReadyControl.TKA_NOT_NEGOTIATED,ReadyControlProtocol.inspect(cid,key,2,frame,false))
        assertEquals(ReadyControl.BAD_MIC,ReadyControlProtocol.inspect(cid,key,3,frame,true)) // replay
        assertEquals(ReadyControl.BAD_MIC,ReadyControlProtocol.inspect(cid,key,2,frame.copyOf().apply{this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte()},true))
        assertEquals(ReadyControl.WRONG_CID,ReadyControlProtocol.inspect(cid+1,key,2,frame,true))
        assertEquals(ReadyControl.MALFORMED,ReadyControlProtocol.inspect(cid,key,2,byteArrayOf(cid.toByte(),0x0a),true))
        assertEquals(ReadyControl.TKA_MALFORMED,ReadyControlProtocol.inspect(cid,key,2,received(2,0x0a,0x03,0),true))
        assertEquals(ReadyControl.TKA_MALFORMED,ReadyControlProtocol.inspect(cid,key,2,received(2,0x0a,0x02),true))
        assertEquals(ReadyControl.UNKNOWN,ReadyControlProtocol.inspect(cid,key,2,received(2,7,2),true))
        assertArrayEquals(byteArrayOf(0x08,0x03),ReadyControlProtocol.responseMessage())
        val outbound=TileProtocol.channel(cid,key,3,ReadyControlProtocol.responseMessage())
        assertArrayEquals(byteArrayOf(cid.toByte(),0x08,0x03)+TileProtocol.mic(key,3,1,byteArrayOf(0x08,0x03)),outbound)
    }
    @Test fun closeReasonsRequireExactLengthAndAreNeverKeepalive() {
        for(reason in listOf(0,2)){
            val expected=if(reason==0)ReadyControl.CLOSE_0 else ReadyControl.CLOSE_2
            assertEquals(expected,ReadyControlProtocol.inspect(cid,key,2,received(2,0x13,reason.toByte()),true))
        }
        for(reason in listOf(1,3)){
            val expected=if(reason==1)ReadyControl.CLOSE_1 else ReadyControl.CLOSE_3
            assertEquals(expected,ReadyControlProtocol.inspect(cid,key,2,received(2,0x13,reason.toByte(),*ByteArray(8)),true))
            assertEquals(ReadyControl.CLOSE_UNKNOWN,ReadyControlProtocol.inspect(cid,key,2,received(2,0x13,reason.toByte()),true))
        }
        assertEquals(ReadyControl.CLOSE_UNKNOWN,ReadyControlProtocol.inspect(cid,key,2,received(2,0x13,0,0),true))
        for(category in ReadyControl.entries)assertEquals(category.diagnosticCode,LiveDiagnosticCodes.filter(category.diagnosticCode))
    }
    @Test fun foregroundGenerationLifetimeAndBudgetAreNotExtended() {
        val authority=ReadyForegroundAuthority()
        assertNull(authority.snapshot())
        authority.set(true);val generation=requireNotNull(authority.snapshot())
        var now=0L
        val lease=ForegroundTkaLease(0,{now},{authority.permits(generation)})
        now=5_000;assertTrue(lease.claim());assertFalse(lease.claim())
        now=10_000;assertTrue(lease.claim())
        now=15_000;assertTrue(lease.claim())
        now=19_000;assertFalse(lease.claim());now=20_000;assertFalse(lease.claim())
        val other=ForegroundTkaLease(0,{now},{authority.permits(generation)})
        now=20_000;assertFalse(other.claim()) // expiry even with unused budget
        now=6_000;authority.set(false);assertFalse(other.claim())
        authority.set(true);assertFalse(other.claim()) // old foreground cannot resume
    }
}
