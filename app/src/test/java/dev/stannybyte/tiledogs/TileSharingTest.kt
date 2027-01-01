package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TileSharingTest {
    private fun row(
        direction: String = "outgoing",
        mode: String = "GRANTER",
        pending: Boolean = false,
        email: String? = "friend@example.invalid",
    ): JSONObject = JSONObject().put("direction", direction).put("mode", mode)
        .put("pending", pending).apply { if (email != null) put("email", email) }

    @Test fun codecDecodesMinimalOwnerRelationshipsAndRedactsToString() {
        val raw = JSONObject().put("status", "ok").put(
            "sharing",
            JSONArray(
                listOf(
                    row(),
                    row("outgoing", "INVITER", true, "pending@example.invalid"),
                    row("incoming", "GRANTEE", false, "family@example.invalid"),
                    row("outgoing", "GRANTER", false, null),
                )
            )
        ).toString()
        val outcome = SharingCodec.decode(raw)
        assertNotNull(outcome)
        outcome!!
        assertEquals("ok", outcome.status)
        assertEquals(4, outcome.relationships.size)
        assertEquals(
            listOf(
                SharingDirection.OUTGOING to "GRANTER",
                SharingDirection.OUTGOING to "INVITER",
                SharingDirection.INCOMING to "GRANTEE",
                SharingDirection.OUTGOING to "GRANTER",
            ),
            outcome.relationships.map { it.direction to it.mode }
        )
        assertTrue(outcome.relationships[1].pending)
        assertFalse(outcome.relationships[0].pending)
        assertNull(outcome.relationships[3].email)
        assertFalse(outcome.toString().contains("friend"))
        assertFalse(outcome.relationships[0].toString().contains("friend"))
    }

    @Test fun codecDecodesGenericActionStatusesWithoutRelationships() {
        for (status in listOf(
            "invited", "disabled", "accept_disabled", "invalid_email", "self_share",
            "already_shared", "not_shared", "not_owner", "invalid_target",
            "target_unavailable", "invalid_token", "forbidden", "rejected",
            "invalid_auth", "unavailable"
        )) {
            val outcome = SharingCodec.decode("""{"status":"$status"}""")
            assertNotNull(status, outcome)
            assertEquals(status, outcome!!.status)
            assertTrue(outcome.relationships.isEmpty())
        }
    }

    @Test fun codecRejectsMalformedOversizedAndUnknownResponses() {
        assertNull(SharingCodec.decode(null))
        assertNull(SharingCodec.decode(""))
        assertNull(SharingCodec.decode("not json"))
        assertNull(SharingCodec.decode("""{"status":"surprise"}"""))
        assertNull(SharingCodec.decode("""{"status":"ok"}"""))
        assertNull(SharingCodec.decode("""{"status":"ok","sharing":[{"direction":"outgoing","mode":"GRANTER","pending":false,"email":"bad"}]}"""))
        assertNull(SharingCodec.decode("""{"status":"ok","sharing":[{"direction":"incoming","mode":"GRANTER","pending":false}]}"""))
        assertNull(SharingCodec.decode("""{"status":"ok","sharing":[{"direction":"outgoing","mode":"INVITER","pending":false}]}"""))
        assertNull(SharingCodec.decode("""{"status":"ok","sharing":[{"direction":"outgoing","mode":"GRANTER","pending":"no"}]}"""))
        assertNull(SharingCodec.decode("""{"status":"rejected","sharing":[]}"""))
        val tooMany = (0..64).joinToString(",") {
            """{"direction":"outgoing","mode":"GRANTER","pending":false}"""
        }
        assertNull(SharingCodec.decode("""{"status":"ok","sharing":[$tooMany]}"""))
        assertNull(SharingCodec.decode("x".repeat(65_537)))
    }

    @Test fun emailValidationMatchesPythonBoundaryAndNormalisesDomain() {
        assertEquals("Friend@example.com", SharingValidation.normaliseEmail("  Friend@Example.COM "))
        assertTrue(SharingValidation.sameEmail("Friend@Example.COM", "friend@example.com"))
        for (invalid in listOf(
            null, "", "x", "a@", "@example.com", "friend@example",
            "friend@example.c", "friend@example.123", "a b@example.com",
            "a\nb@example.com", "a..b@example.com", ".a@example.com",
            "a.@example.com", "a@-example.com", "a@example-.com",
            "a@${"x".repeat(64)}.com", "a".repeat(65) + "@example.com",
            "a@example.com\n", "a@b@example.com",
        )) {
            assertNull("expected reject: $invalid", SharingValidation.normaliseEmail(invalid))
        }
    }

    @Test fun tokenValidationRejectsEmptyControlAndOversizedValues() {
        assertEquals("abcDEF0123._-", SharingValidation.normaliseToken("  abcDEF0123._-  "))
        for (invalid in listOf(null, "", "   ", "a b", "a\nb", "x".repeat(2049))) {
            assertNull(SharingValidation.normaliseToken(invalid))
        }
    }

    @Test fun inviteAndUnshareAreEnabledExperimentallyWhileAcceptStaysDisabled() {
        assertTrue(SharingPolicy.mutationsAvailable())
        assertFalse(SharingPolicy.acceptAvailable())
        assertTrue(SharingPolicy.canOpenSharing(AccountTrackerRole.OWNER))
        assertTrue(SharingPolicy.canOpenSharing(AccountTrackerRole.LEGACY))
        assertNull(SharingPolicy.inviteFailure(AccountTrackerRole.LEGACY, true, "friend@example.invalid", null))
        assertNull(SharingPolicy.unshareFailure(AccountTrackerRole.LEGACY, true, "friend@example.invalid", null))
        for (role in listOf(AccountTrackerRole.SHARED, AccountTrackerRole.UNKNOWN)) {
            assertFalse(role.name, SharingPolicy.canOpenSharing(role))
            assertEquals("NOT_OWNER", SharingPolicy.inviteFailure(role, true, "friend@example.invalid", null))
            assertEquals("NOT_OWNER", SharingPolicy.unshareFailure(role, true, "friend@example.invalid", null))
        }
        assertTrue(SharingPolicy.EXPERIMENTAL_NOTE.contains("Experimental", ignoreCase = true))
        assertTrue(SharingPolicy.EXPERIMENTAL_NOTE.contains("ordinary", ignoreCase = true))
        assertFalse(SharingPolicy.EXPERIMENTAL_NOTE.contains("signed", ignoreCase = true))
        assertFalse(SharingPolicy.UNAVAILABLE_REASON.contains("signed", ignoreCase = true))
        assertTrue(SharingPolicy.ACCEPT_UNAVAILABLE_REASON.contains("shared", ignoreCase = true))
        assertTrue(SharingPolicy.ACCEPT_UNAVAILABLE_REASON.contains("enrolled", ignoreCase = true))
        assertTrue(SharingPolicy.ACCEPT_UNAVAILABLE_REASON.contains("official", ignoreCase = true))
        assertTrue(SharingPolicy.UNSHARE_CAVEAT.contains("offline", ignoreCase = true))
    }

    @Test fun inviteAndUnshareRequireConfirmationThenEnabledThenValidatedRecipient() {
        assertEquals(
            "NOT_CONFIRMED",
            SharingPolicy.inviteFailure(AccountTrackerRole.OWNER, false, "friend@example.invalid", null, true)
        )
        assertEquals(
            "DISABLED",
            SharingPolicy.inviteFailure(AccountTrackerRole.OWNER, true, "friend@example.invalid", null, false)
        )
        assertEquals(
            "INVALID_EMAIL",
            SharingPolicy.inviteFailure(AccountTrackerRole.OWNER, true, "bad email", null, true)
        )
        assertEquals(
            "SELF_SHARE",
            SharingPolicy.inviteFailure(AccountTrackerRole.OWNER, true, "friend@example.invalid", "Friend@Example.invalid", true)
        )
        assertNull(SharingPolicy.inviteFailure(AccountTrackerRole.OWNER, true, "friend@example.invalid", "owner@example.invalid", true))
        assertEquals(
            "NOT_CONFIRMED",
            SharingPolicy.unshareFailure(AccountTrackerRole.OWNER, false, "friend@example.invalid", null, true)
        )
        assertEquals(
            "DISABLED",
            SharingPolicy.unshareFailure(AccountTrackerRole.OWNER, true, "friend@example.invalid", null, false)
        )
        assertNull(SharingPolicy.unshareFailure(AccountTrackerRole.OWNER, true, "friend@example.invalid", "owner@example.invalid", true))
    }

    @Test fun acceptTokenRequiresConfirmationAndStaysDisabledInProductionPolicy() {
        assertEquals("NOT_CONFIRMED", SharingPolicy.acceptFailure(false, "opaque-token", true))
        assertEquals("ACCEPT_DISABLED", SharingPolicy.acceptFailure(true, "opaque-token", true))
        assertEquals("ACCEPT_DISABLED", SharingPolicy.acceptFailure(true, "bad token", true))
        assertEquals("ACCEPT_DISABLED", SharingPolicy.acceptFailure(true, "opaque-token", false))
        // Even if the code gate were changed directly, confirmation and token checks remain.
        assertEquals("NOT_CONFIRMED", SharingPolicy.acceptFailure(false, "opaque-token", true, true))
        assertEquals("INVALID_TOKEN", SharingPolicy.acceptFailure(true, "bad token", true, true))
        assertNull(SharingPolicy.acceptFailure(true, "opaque-token", true, true))
    }

    @Test fun messagesAndConfirmationsAreGenericAndDescribeCloudOnlyRevocation() {
        for (status in listOf(
            "ok", "invited", "disabled", "accept_disabled", "invalid_email", "self_share",
            "already_shared", "not_shared", "not_owner", "invalid_target",
            "target_unavailable", "invalid_token", "forbidden", "rejected",
            "invalid_auth", "unavailable", "NOT_OWNER", "NOT_CONFIRMED",
            "ACCEPT_DISABLED", "UNKNOWN",
        )) {
            assertTrue(status, SharingMessages.status(status).isNotBlank())
        }
        val invite = SharingMessages.inviteConfirmation("Keys", "friend@example.invalid")
        assertTrue(invite.contains("friend@example.invalid"))
        assertTrue(invite.contains("Keys"))
        assertTrue(invite.contains("offline"))
        assertTrue(invite.contains("Experimental", ignoreCase = true))
        val unshare = SharingMessages.unshareConfirmation("Keys", "friend@example.invalid")
        assertTrue(unshare.contains("cloud", ignoreCase = true))
        assertTrue(unshare.contains("offline"))
        assertTrue(unshare.contains("Experimental", ignoreCase = true))
        assertTrue(SharingMessages.acceptConfirmation().contains("never", ignoreCase = true))
        assertTrue(SharingMessages.status("accept_disabled").contains("shared", ignoreCase = true))
        assertTrue(SharingMessages.status("rejected").contains("automatically", ignoreCase = true))
        assertTrue(SharingMessages.status("unavailable").contains("server error", ignoreCase = true))
        assertTrue(SharingMessages.status("unavailable").contains("automatically", ignoreCase = true))
        val confirm = SharingConfirmation.Invite("friend@example.invalid")
        assertFalse(confirm.toString().contains("friend"))
        assertFalse(SharingConfirmation.Accept("secret-token").toString().contains("secret"))
    }

    @Test fun mutationsRequireExplicitConfirmationAndHaveNoAutomaticRetryPath() {
        // Unconfirmed requests are rejected before any side effect; a failed
        // action reports failure and never schedules itself again.
        assertEquals("NOT_CONFIRMED", SharingPolicy.inviteFailure(AccountTrackerRole.OWNER, false, "friend@example.invalid", null, true))
        assertEquals("NOT_CONFIRMED", SharingPolicy.unshareFailure(AccountTrackerRole.OWNER, false, "friend@example.invalid", null, true))
        assertTrue(SharingPolicy.mutationsAvailable())
        assertFalse(SharingPolicy.acceptAvailable())
        assertTrue(SharingMessages.status("rejected").contains("verify", ignoreCase = true))
        assertTrue(SharingMessages.status("unavailable").contains("try again only if you choose", ignoreCase = true))
        assertTrue(SharingMessages.status("forbidden").contains("refused", ignoreCase = true))
    }
}
