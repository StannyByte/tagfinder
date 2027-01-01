package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class AccountInventoryCodecTest {
    private val owner = "0011223344556677"
    private val shared = "0011223344556688"
    private val unknown = "0011223344556699"
    private val unsupported = "00112233445566aa"
    private val key = ByteArray(16) { it.toByte() }
    private val encoded = Base64.getEncoder().encodeToString(key)

    private fun item(id:String, role:String, hasKey:Boolean=false) = JSONObject()
        .put("id",id).put("title","Example").put("role",role).apply {
            if(hasKey) put("authKey",encoded)
        }
    private fun envelope(vararg items:JSONObject) = JSONObject()
        .put("status","ok").put("collars",JSONArray(items.toList())).toString()

    @Test fun ownedAndSharedInventoryProducesOnlyOneSelectableOwnerGrant() {
        val rows = AccountInventoryCodec.decode(envelope(
            item(owner,"owner",true), item(shared,"shared"),
            item(unknown,"unknown"), item(unsupported,"owner")
        ))
        try {
            assertEquals(listOf(AccountTrackerRole.OWNER,AccountTrackerRole.SHARED,
                AccountTrackerRole.UNKNOWN,AccountTrackerRole.OWNER),rows.map{it.role})
            val choices = rows.map{it.choice()}
            assertEquals(listOf(true,false,false,false),choices.map{it.canEnroll})
            assertEquals(4,choices.map{it.selectionId}.toSet().size)
            assertTrue(choices.none{choice->rows.any{it.id==choice.selectionId}})
            assertEquals(AccountTrackerRole.OWNER,rows.first().grant?.accountRole)
            val copy = requireNotNull(rows.first().grant).keyCopy()
            try{ assertArrayEquals(key,copy) }finally{copy.fill(0)}
            assertTrue(rows.drop(1).all{it.grant==null})
            assertEquals("AccountInventoryEntry(redacted)",rows.first().toString())
            assertEquals("AccountTrackerChoice(redacted)",choices.first().toString())
        } finally{rows.forEach{it.close()}}
        assertArrayEquals(ByteArray(16),requireNotNull(rows.first().grant).keyCopy())
    }

    @Test fun optionalOwnerInfoIsCarriedOnlyIntoTheSelectedGrant(){
        val info=JSONObject().put("fetchedAt",System.currentTimeMillis()).put("model","Tile Pro")
        val rows=AccountInventoryCodec.decode(envelope(item(owner,"owner",true).put("deviceInfo",info),
            item(shared,"shared").put("deviceInfo",info)))
        try{
            assertEquals("Tile Pro",rows.first().grant?.deviceInfo?.model)
            assertNull(rows[1].grant)
            val enrolled=EnrolledCollar.new(requireNotNull(rows.first().grant))
            assertEquals("Tile Pro",enrolled.dog.deviceInfo?.model)
        }finally{rows.forEach{it.close()}}
    }

    @Test fun forgedSharedOrUnknownKeyAndLegacyRoleNeverReachEnrollment() {
        for (row in listOf(item(shared,"shared",true),item(unknown,"unknown",true),
            item(owner,"legacy",true), item(owner,"nonsense",true))) {
            val failure=assertThrows(OperationFailure::class.java){AccountInventoryCodec.decode(envelope(row))}
            assertEquals("AUTH_INVALID_GRANT",failure.code)
            assertFalse(failure.message.orEmpty().contains(encoded))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CollarGrant(shared,"Example",null,key.copyOf(),AccountTrackerRole.SHARED)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CollarGrant(unknown,"Example",null,key.copyOf(),AccountTrackerRole.UNKNOWN)
        }
    }

    @Test fun lostMembershipAndProviderDenialCannotProduceAStaleSelectableChoice() {
        val failure=assertThrows(OperationFailure::class.java){AccountInventoryCodec.decode(envelope())}
        assertEquals("AUTH_NO_TRACKERS",failure.code)
        val invalid=assertThrows(OperationFailure::class.java){AccountInventoryCodec.decode("""{"status":"invalid_auth"}""")}
        assertEquals("AUTH_INVALID",invalid.code)
        // The same member now visible as shared/unknown is only a disabled row,
        // never a durable replacement or renewal of the old membership.
        val rows=AccountInventoryCodec.decode(envelope(item(owner,"shared"),item(shared,"unknown")))
        try { assertTrue(rows.all{it.grant==null && !it.choice().canEnroll}) }
        finally{rows.forEach{it.close()}}
    }

    @Test fun repeatedIdentityMalformedGrantAndOversizedInventoryFailClosed() {
        for (input in listOf(
            envelope(item(owner,"owner",true),item(owner,"shared")),
            envelope(item("invalid","owner",true)),
            envelope(item(owner,"owner",true).put("authKey","x")),
            envelope(*(0..32).map{item(it.toString(16).padStart(16,'0'),"unknown")}.toTypedArray())
        )) {
            val failure=assertThrows(OperationFailure::class.java){AccountInventoryCodec.decode(input)}
            assertEquals("AUTH_INVALID_GRANT",failure.code)
        }
    }

    @Test fun preExistingLegacyGrantCannotBecomeNewOfflineEnrollment() {
        val verified=CollarGrant(owner,"Example",null,key.copyOf(),AccountTrackerRole.OWNER)
        val existing=EnrolledCollar.new(verified)
        val legacy=CollarGrant(shared,"Example",null,key.copyOf(),AccountTrackerRole.LEGACY)
        try {
            assertTrue(legacy.accountRole.canPersistOfflineGrant)
            assertFalse(legacy.accountRole.canEnroll)
            assertThrows(IllegalArgumentException::class.java){EnrolledCollar.new(legacy)}
            assertThrows(IllegalArgumentException::class.java){DogMutations.mergeAuthorised(listOf(existing),listOf(legacy))}
            assertThrows(IllegalArgumentException::class.java){DogMutations.replace(listOf(existing),existing.dog.id,legacy)}
            // Rejected choices must not delete or overwrite the working row.
            assertEquals(AccountTrackerRole.OWNER,existing.grant.accountRole)
            assertArrayEquals(key,existing.grant.keyCopy())
        } finally{existing.close();legacy.close()}
    }
}
