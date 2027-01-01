package dev.stannybyte.tiledogs

/** Fixed, payload-free decisions for owner-authenticated TOA control frames.
 * READY's feature bitmap is only a capability hint; every CHECK or CLOSE
 * below still needs the exact current CID, next receive nonce and MIC. */
internal enum class ReadyControl(val diagnosticCode:String) {
    TKA_CHECK("TKA_CHECK_VERIFIED"),
    REVERSE_DOUBLE_TEST("REVERSE_DOUBLE_TEST_VERIFIED"),
    REVERSE_SINGLE_IGNORED("REVERSE_SINGLE_IGNORED"),
    REVERSE_NOT_ARMED("REVERSE_TEST_NOT_ARMED"),
    REVERSE_MALFORMED("REVERSE_TEST_MALFORMED"),
    TKA_NOT_NEGOTIATED("READY_TKA_NOT_NEGOTIATED"),
    TKA_MALFORMED("READY_TKA_MALFORMED"),
    CLOSE_0("READY_CHANNEL_CLOSE_0"),
    CLOSE_1("READY_CHANNEL_CLOSE_1"),
    CLOSE_2("READY_CHANNEL_CLOSE_2"),
    CLOSE_3("READY_CHANNEL_CLOSE_3"),
    CLOSE_UNKNOWN("READY_CHANNEL_CLOSE_UNKNOWN"),
    WRONG_CID("READY_CONTROL_WRONG_CID"),
    BAD_MIC("READY_CONTROL_MIC_FAILED"),
    MALFORMED("READY_CONTROL_MALFORMED"),
    UNKNOWN("READY_CONTROL_UNKNOWN"),
}
internal object ReadyControlProtocol {
    // Modern TKA: features byte 1, bit 1; READY includes MPS at index 0.
    // Deliberately not the separate legacy feature flag.
    fun tkaAdvertised(ready:ByteArray):Boolean=ready.size>=8&&(ready[2].toInt() and 0x02)!=0
    // TDT feature byte 0, bit 2; READY includes MPS at index 0.
    fun tdtAdvertised(ready:ByteArray):Boolean=ready.size>=8&&(ready[1].toInt() and 0x04)!=0
    fun classify(reply:TileProtocol.Reply,negotiated:Boolean,reverseAllowed:Boolean=false):ReadyControl=when(reply.code){
        0x06 -> when {
            !reverseAllowed -> ReadyControl.REVERSE_NOT_ARMED
            reply.payload.contentEquals(byteArrayOf(0x02,0x02)) -> ReadyControl.REVERSE_DOUBLE_TEST
            reply.payload.contentEquals(byteArrayOf(0x02,0x00)) -> ReadyControl.REVERSE_SINGLE_IGNORED
            else -> ReadyControl.REVERSE_MALFORMED
        }
        0x0A -> when {
            reply.payload.size!=1||reply.payload[0]!=0x03.toByte() -> ReadyControl.TKA_MALFORMED
            !negotiated -> ReadyControl.TKA_NOT_NEGOTIATED
            else -> ReadyControl.TKA_CHECK
        }
        0x13 -> when {
            reply.payload.size==1&&reply.payload[0]==0.toByte() -> ReadyControl.CLOSE_0
            reply.payload.size==9&&reply.payload[0]==1.toByte() -> ReadyControl.CLOSE_1
            reply.payload.size==1&&reply.payload[0]==2.toByte() -> ReadyControl.CLOSE_2
            reply.payload.size==9&&reply.payload[0]==3.toByte() -> ReadyControl.CLOSE_3
            else -> ReadyControl.CLOSE_UNKNOWN
        }
        else -> ReadyControl.UNKNOWN
    }
    fun inspect(cid:Int,key:ByteArray,nextReceiveNonce:Long,frame:ByteArray,negotiated:Boolean,reverseAllowed:Boolean=false):ReadyControl {
        if(frame.isEmpty()||(frame[0].toInt() and 255)!=cid)return ReadyControl.WRONG_CID
        if(nextReceiveNonce<=0||frame.size !in 6..27)return ReadyControl.MALFORMED
        return try {
            val reply=TileProtocol.parseChannel(cid,key,nextReceiveNonce,frame)?:return ReadyControl.WRONG_CID
            classify(reply,negotiated,reverseAllowed)
        }catch(e:OperationFailure){if(e.code=="REPLY_MIC")ReadyControl.BAD_MIC else ReadyControl.MALFORMED}
        catch(_:IllegalArgumentException){ReadyControl.MALFORMED}
    }
    // TKA response has no further protocol ACK; only the Android write callback.
    fun responseMessage():ByteArray=byteArrayOf(0x08,0x03)
}

/** A foreground generation cannot become valid again after a pause/resume.
 * No scheduled traffic or wall-clock assumptions. */
internal class ReadyForegroundAuthority {
    private var active=false
    private var generation=0L
    @Synchronized fun set(value:Boolean){if(value!=active){active=value;generation++}}
    @Synchronized fun snapshot():Long?=if(active)generation else null
    @Synchronized fun permits(value:Long):Boolean=active&&generation==value
}

/** At most three observed, authenticated TKA responses during the original
 * ready lease, never an extension. A failed write consumes its one attempt. */
internal class ForegroundTkaLease(
    private val authenticatedAt:Long,
    private val now:()->Long,
    private val foreground:()->Boolean,
) {
    private var responses=0
    private var lastResponse:Long?=null
    fun claim():Boolean {
        val at=now()
        if(!foreground()||at-authenticatedAt !in 0 until ForegroundReadyPool.LEASE_MS||responses>=MAX_RESPONSES||
            lastResponse?.let{at-it<MIN_RESPONSE_SPACING_MS}==true)return false
        responses++
        lastResponse=at
        return true
    }
    companion object {
        const val MAX_RESPONSES=3
        const val MIN_RESPONSE_SPACING_MS=1_000L
        const val WRITE_LIMIT_MS=1_000L
    }
}
