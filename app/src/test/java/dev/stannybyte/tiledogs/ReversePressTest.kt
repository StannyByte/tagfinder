package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class ReversePressTest {
    private val key=ByteArray(16){it.toByte()}
    private val cid=7
    private val owner=ReadyAssignment("synthetic-owner",2)
    private fun frame(nonce:Long,vararg body:Byte):ByteArray =
        byteArrayOf(cid.toByte())+body+TileProtocol.mic(key,nonce,0,body)

    @Test fun onlyExactNegotiatedTdtEventOnOwnerAuthenticatedNextNonce(){
        assertTrue(ReadyControlProtocol.tdtAdvertised(byteArrayOf(0x13,0x04,0,0,0,0,0,0)))
        assertFalse(ReadyControlProtocol.tdtAdvertised(byteArrayOf(0x13,0x04)))
        assertFalse(ReadyControlProtocol.tdtAdvertised(byteArrayOf(0x13,0,0x04,0,0,0,0,0)))
        val double=frame(2,0x06,0x02,0x02)
        assertEquals(8,double.size)
        assertEquals(ReadyControl.REVERSE_DOUBLE_TEST,ReadyControlProtocol.inspect(cid,key,2,double,true,true))
        assertEquals(ReadyControl.REVERSE_NOT_ARMED,ReadyControlProtocol.inspect(cid,key,2,double,true))
        assertEquals(ReadyControl.WRONG_CID,ReadyControlProtocol.inspect(cid+1,key,2,double,true,true))
        assertEquals(ReadyControl.BAD_MIC,ReadyControlProtocol.inspect(cid,key,3,double,true,true))
        val corrupt=double.copyOf().apply{this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte()}
        assertEquals(ReadyControl.BAD_MIC,ReadyControlProtocol.inspect(cid,key,2,corrupt,true,true))
        assertEquals(ReadyControl.REVERSE_SINGLE_IGNORED,ReadyControlProtocol.inspect(cid,key,2,frame(2,6,2,0),true,true))
        for(body in listOf(byteArrayOf(6,2),byteArrayOf(6,2,2,0),byteArrayOf(6,2,3),byteArrayOf(6,1,2))){
            assertEquals(ReadyControl.REVERSE_MALFORMED,
                ReadyControlProtocol.inspect(cid,key,2,frame(2,*body),true,true))
        }
        // TKA and separate operational ACKs have no reverse-phone meaning.
        assertEquals(ReadyControl.TKA_CHECK,ReadyControlProtocol.inspect(cid,key,2,frame(2,10,3),true,true))
        assertEquals(ReadyControl.UNKNOWN,ReadyControlProtocol.inspect(cid,key,2,frame(2,7,2),true,true))
    }

    @Test fun requiresAllExplicitPrerequisitesAndStillCurrentAssignment(){
        for(missing in 0..2){
            assertNull(ReversePressTestArm.create(owner,missing!=0,missing!=1,missing!=2,
                isCurrent={true},onVerifiedDoublePress={}))
        }
        assertNull(ReversePressTestArm.create(owner,true,true,true,isCurrent={false},onVerifiedDoublePress={}))
        var current=true
        val delivered=mutableListOf<ReadyAssignment>()
        val arm=requireNotNull(ReversePressTestArm.create(owner,true,true,true,
            isCurrent={current},onVerifiedDoublePress={delivered.add(it)}))
        assertFalse(arm.canObserve(ReadyAssignment("wrong-owner",2)))
        assertFalse(arm.deliver(ReadyAssignment("wrong-owner",2)))
        assertFalse(arm.deliver(owner.copy(assignmentRevision=3)))
        current=false
        assertFalse(arm.deliver(owner))
        assertTrue(delivered.isEmpty())
        current=true
        assertFalse(arm.canObserve(owner))
        assertFalse(arm.deliver(owner)) // revoked arm cannot revive
        val fresh=requireNotNull(ReversePressTestArm.create(owner,true,true,true,
            isCurrent={current},onVerifiedDoublePress={delivered.add(it)}))
        assertTrue(fresh.canObserve(owner))
        assertTrue(fresh.deliver(owner))
        assertEquals(listOf(owner),delivered)
        assertFalse(fresh.deliver(owner))
        assertFalse(fresh.canObserve(owner))
    }

    @Test fun failedCallbackIsNotRetried(){
        val arm=requireNotNull(ReversePressTestArm.create(owner,true,true,true,
            isCurrent={true},onVerifiedDoublePress={error("fixture callback failed")}))
        assertFalse(arm.deliver(owner))
        assertFalse(arm.canObserve(owner))
        assertFalse(arm.deliver(owner))
    }
}
