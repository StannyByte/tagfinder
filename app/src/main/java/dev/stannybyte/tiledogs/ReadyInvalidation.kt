package dev.stannybyte.tiledogs

/** No protocol payload or identifier. A status is an Android callback value,
 * not proof of peripheral/host reason. A sole protocol owner authenticates
 * queued frames; unknown or invalid controls close the ready resource. */
internal class ReadyInvalidation private constructor(val diagnosticCode: String) {
    companion object {
        val UNSOLICITED_REPLY=ReadyInvalidation("READY_UNSOLICITED_REPLY")
        val LINK_INVALIDATED=ReadyInvalidation("READY_LINK_INVALIDATED")
        val TKA_NOT_ALLOWED=ReadyInvalidation("READY_TKA_LEASE_UNAVAILABLE")
        val TKA_WRITE_FAILED=ReadyInvalidation("TKA_RESPONSE_FAILED")
        fun control(value:ReadyControl):ReadyInvalidation {
            require(value !in setOf(ReadyControl.TKA_CHECK,ReadyControl.REVERSE_DOUBLE_TEST,ReadyControl.REVERSE_SINGLE_IGNORED))
            return ReadyInvalidation(value.diagnosticCode)
        }
        fun gattClosed(status:Int)=ReadyInvalidation(
            if(status in 0..9999) "READY_GATT_CLOSE_$status" else "READY_GATT_CLOSE_UNKNOWN"
        )
    }
}
