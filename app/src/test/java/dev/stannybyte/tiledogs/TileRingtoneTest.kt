package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TileRingtoneTest {
    private val assignment = ReadyAssignment("dog-1", 7L)
    private val otherAssignment = ReadyAssignment("dog-1", 8L)

    private val catalogueJson = """
        {"status":"ok","catalogue":{
          "lastModifiedTimestamp":123,
          "songs":[
            {"id":1,"name":"Alpha","fwAsset":{"url":"https://assets.ctfassets.net/a/alpha.tsong","contentType":"audio/tsong"}},
            {"id":2,"name":"Bravo","fwAsset":{"url":"https://assets.ctfassets.net/a/bravo.tsong","contentType":"audio/tsong"}},
            {"id":3,"name":"Charlie","fwAsset":{"url":"https://assets.ctfassets.net/a/charlie.tsong","contentType":"audio/tsong"}},
            {"id":4,"name":"Delta","fwAsset":{"url":"https://assets.ctfassets.net/a/delta.tsong","contentType":"audio/tsong"}},
            {"id":5,"name":"Unused","fwAsset":{"url":"https://assets.ctfassets.net/a/unused.tsong","contentType":"audio/tsong"}}
          ],
          "products":[
            {"code":"GEN2","songIds":[1,2,3,999],"canProgramSongs":true},
            {"code":"GEN3","songIds":[2,3,4],"canProgramSongs":true},
            {"code":"OLD","songIds":[1,2,3],"canProgramSongs":false},
            {"code":"NO_CAP","songIds":[1,2,3]}
          ]
        }}
    """.trimIndent()

    private fun decoded(): RingtoneCatalogueResult =
        requireNotNull(RingtoneCatalogueCodec.decodeResponse(catalogueJson))

    private fun gateInput(
        foreground: Boolean = true,
        permitted: Boolean = true,
        update: Boolean = false,
        activeAction: RingAction? = null,
        stopping: Boolean = false,
        pendingSound: Boolean = false,
        phoneFind: Boolean = false,
        nearby: Boolean = false,
        reverse: Boolean = false,
        mutating: Boolean = false,
        programming: Boolean = false,
        role: AccountTrackerRole? = AccountTrackerRole.OWNER,
        requested: ReadyAssignment = assignment,
        current: ReadyAssignment? = assignment,
    ) = RingtoneRequestGateInput(
        foreground, permitted, update, activeAction, stopping, pendingSound,
        phoneFind, nearby, reverse, mutating, programming, role, requested, current,
    )

    // ---- Catalogue bridge codec and eligibility --------------------------

    @Test fun decodesMinimisedCatalogueAndUsesConservativeIntersectionWithoutProductCode() {
        val result = decoded()
        assertEquals(123L, result.catalogue.lastModifiedTimestamp)
        assertEquals(5, result.catalogue.songs.size)
        // Unknown product song reference 999 is dropped, as in Python.
        assertEquals(listOf(1, 2, 3), result.catalogue.products.first { it.code == "GEN2" }.songIds)
        assertEquals(listOf(2, 3), result.catalogue.eligible(null).map { it.id })
        assertEquals(listOf("Bravo", "Charlie"), result.catalogue.eligible(null).map { it.name })
        assertEquals(listOf(2, 3), result.catalogue.eligible("   ").map { it.id })
    }

    @Test fun exactProductCodeIsHonouredOnlyWhenItMatchesExactly() {
        val catalogue = decoded().catalogue
        assertEquals(listOf(1, 2, 3), catalogue.eligible("GEN2").map { it.id })
        assertEquals(listOf(2, 3, 4), catalogue.eligible(" GEN3 ").map { it.id })
        assertEquals(emptyList<Int>(), catalogue.eligible("OLD").map { it.id })
        assertEquals(emptyList<Int>(), catalogue.eligible("NO_CAP").map { it.id })
        assertEquals(emptyList<Int>(), catalogue.eligible("MISSING").map { it.id })
        assertEquals(emptyList<Int>(), catalogue.eligible("gen2").map { it.id })
    }

    @Test fun noProgrammableProductsYieldsNoChoices() {
        val catalogue = RingtoneCatalogue(
            lastModifiedTimestamp = 0,
            songs = listOf(RingtoneCatalogueSong(1, "Alpha",
                RingtoneAsset("https://assets.ctfassets.net/a/alpha.tsong", "audio/tsong"))),
            products = listOf(RingtoneCatalogueProduct("OLD", listOf(1), false)),
        )
        assertEquals(emptyList<RingtoneSongChoice>(), catalogue.eligible(null))
    }

    @Test fun malformedOrUnavailableCatalogueIsRejected() {
        assertNull(RingtoneCatalogueCodec.decodeResponse(null))
        assertNull(RingtoneCatalogueCodec.decodeResponse(""))
        assertNull(RingtoneCatalogueCodec.decodeResponse("""{"status":"unavailable"}"""))
        assertNull(RingtoneCatalogueCodec.decodeResponse("not json"))
        assertNull(RingtoneCatalogueCodec.decodeResponse(
            catalogueJson.replace("https://assets.ctfassets.net/a/alpha.tsong", "http://example.com/a.tsong")))
        assertNull(RingtoneCatalogueCodec.decodeResponse(
            catalogueJson.replace("\"id\":2", "\"id\":1")))
        assertNull(RingtoneCatalogueCodec.decodeResponse(
            catalogueJson.replace("\"canProgramSongs\":true", "\"canProgramSongs\":\"true\"")))
        assertNull(RingtoneCatalogueCodec.decodeResponse(
            catalogueJson.replace("\"lastModifiedTimestamp\":123", "\"lastModifiedTimestamp\":-1")))
        // Invalid JSON shape with duplicate product code.
        val duplicateProducts = """{"status":"ok","catalogue":{"lastModifiedTimestamp":1,"songs":[],"products":[
            {"code":"A","songIds":[],"canProgramSongs":true},{"code":"A","songIds":[],"canProgramSongs":true}]}}"""
        assertNull(RingtoneCatalogueCodec.decodeResponse(duplicateProducts))
    }

    @Test fun downloadResponseAndPrivateCacheFileAreValidated() {
        val download = RingtoneCatalogueCodec.decodeDownload(
            """{"status":"ok","songId":7,"path":"/tmp/cache/ringtone-assets/fw-7.tsong","bytes":3}""")
        assertEquals(RingtoneDownload(7, "/tmp/cache/ringtone-assets/fw-7.tsong", 3), download)
        assertNull(RingtoneCatalogueCodec.decodeDownload("""{"status":"unavailable"}"""))
        assertNull(RingtoneCatalogueCodec.decodeDownload(
            """{"status":"ok","songId":-1,"path":"/tmp/a","bytes":1}"""))
        assertNull(RingtoneCatalogueCodec.decodeDownload(
            """{"status":"ok","songId":7,"path":"relative/fw-7.tsong","bytes":1}"""))
        assertNull(RingtoneCatalogueCodec.decodeDownload(
            """{"status":"ok","songId":7,"path":"/tmp/a","bytes":0}"""))
        assertNull(RingtoneCatalogueCodec.decodeDownload(
            """{"status":"ok","songId":7,"path":"/tmp/a","bytes":${RingtoneAssetStore.MAX_CACHE_BYTES + 1}}"""))
    }

    @Test fun assetStoreReadsOnlyExpectedPrivateCacheFileWithinLimits() {
        val cache = Files.createTempDirectory("ringtone-cache").toFile()
        try {
            val dir = File(cache, "ringtone-assets").also { it.mkdirs() }
            val good = File(dir, "fw-7.tsong").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
            val outside = File(cache, "fw-7.tsong").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
            val wrongName = File(dir, "fw-8.tsong").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
            val read = RingtoneAssetStore.read(cache, RingtoneDownload(7, good.absolutePath, 3))
            assertArrayEquals(byteArrayOf(1, 2, 3), read)
            assertNull(RingtoneAssetStore.read(cache, RingtoneDownload(7, outside.absolutePath, 3)))
            assertNull(RingtoneAssetStore.read(cache, RingtoneDownload(7, wrongName.absolutePath, 3)))
            assertNull(RingtoneAssetStore.read(cache, RingtoneDownload(7, good.absolutePath, 4)))
            // Larger than the TPS maximum asset size must not be handed to the radio.
            val big = ByteArray(TpsSongChunker.MAX_ASSET_BYTES + 1)
            val bigFile = File(dir, "fw-7.tsong").also { it.writeBytes(big) }
            assertNull(RingtoneAssetStore.read(cache, RingtoneDownload(7, bigFile.absolutePath, big.size)))
            assertNull(RingtoneAssetStore.read(cache, RingtoneDownload(7, good.absolutePath, 3), maxBytes = 2))
        } finally {
            cache.deleteRecursively()
        }
    }

    // ---- Coordinator admission gate --------------------------------------

    @Test fun requestGateAllowsOnlyForegroundIdleVerifiedOwnerWithCurrentRevision() {
        assertNull(RingtoneRequestGate.evaluate(gateInput()))
        val cases = listOf(
            gateInput(foreground = false) to RingtoneRequestFailure.NOT_FOREGROUND,
            gateInput(permitted = false) to RingtoneRequestFailure.PERMISSION,
            gateInput(update = true) to RingtoneRequestFailure.UPDATE_HANDOFF,
            gateInput(activeAction = RingAction.RING) to RingtoneRequestFailure.RING_ACTIVE,
            gateInput(pendingSound = true) to RingtoneRequestFailure.RING_ACTIVE,
            gateInput(activeAction = RingAction.STOP) to RingtoneRequestFailure.STOP_ACTIVE,
            gateInput(stopping = true) to RingtoneRequestFailure.STOP_ACTIVE,
            gateInput(phoneFind = true) to RingtoneRequestFailure.PHONE_FIND,
            gateInput(nearby = true) to RingtoneRequestFailure.NEARBY,
            gateInput(reverse = true) to RingtoneRequestFailure.REVERSE,
            gateInput(activeAction = RingAction.CHECK) to RingtoneRequestFailure.BUSY,
            gateInput(mutating = true) to RingtoneRequestFailure.BUSY,
            gateInput(programming = true) to RingtoneRequestFailure.BUSY,
            gateInput(role = AccountTrackerRole.SHARED) to RingtoneRequestFailure.NOT_OWNER,
            gateInput(role = null) to RingtoneRequestFailure.NOT_OWNER,
            gateInput(current = otherAssignment) to RingtoneRequestFailure.STALE,
            gateInput(current = null) to RingtoneRequestFailure.STALE,
        )
        for ((input, expected) in cases) {
            assertEquals(expected, RingtoneRequestGate.evaluate(input))
        }
    }

    @Test fun gateFailureCodesAreStableRedactedIdentifiers() {
        for (failure in RingtoneRequestFailure.entries) {
            assertTrue(failure.code.matches(Regex("^[A-Z0-9_]{1,48}$")))
            assertTrue(failure.message.isNotBlank())
            assertFalse(failure.message.contains(failure.code))
        }
    }

    // ---- UI policy and pure state transitions ----------------------------

    @Test fun tileRingtoneIsDisabledForNonOwnerAndKnownUnsupportedTps() {
        assertTrue(RingtoneUiPolicy.available(AccountTrackerRole.OWNER,
            ProgrammableSoundCapability.ADVERTISED, true))
        assertTrue(RingtoneUiPolicy.available(AccountTrackerRole.OWNER,
            ProgrammableSoundCapability.UNKNOWN, true))
        assertFalse(RingtoneUiPolicy.available(AccountTrackerRole.OWNER,
            ProgrammableSoundCapability.NOT_ADVERTISED, true))
        assertFalse(RingtoneUiPolicy.available(AccountTrackerRole.OWNER,
            ProgrammableSoundCapability.ADVERTISED, false))
        assertFalse(RingtoneUiPolicy.available(AccountTrackerRole.SHARED,
            ProgrammableSoundCapability.ADVERTISED, true))
        assertTrue(RingtoneUiPolicy.available(AccountTrackerRole.LEGACY,
            ProgrammableSoundCapability.UNKNOWN, true))
        assertNull(RingtoneUiPolicy.reason(AccountTrackerRole.LEGACY,
            ProgrammableSoundCapability.ADVERTISED))
        assertNotNull(RingtoneUiPolicy.reason(AccountTrackerRole.SHARED,
            ProgrammableSoundCapability.UNKNOWN))
        assertNotNull(RingtoneUiPolicy.reason(AccountTrackerRole.OWNER,
            ProgrammableSoundCapability.NOT_ADVERTISED))
        assertNull(RingtoneUiPolicy.reason(AccountTrackerRole.OWNER,
            ProgrammableSoundCapability.ADVERTISED))
    }

    @Test fun uiStateMovesFromLoadingToSelectionToSuccessWithoutHiddenRetry() {
        val songs = decoded().catalogue.eligible(null)
        var state = RingtoneUi.loading(assignment)
        assertEquals(RingtoneUiStage.LOADING, state.stage)
        assertTrue(state.busy)
        assertFalse(state.canClose)
        assertFalse(state.canInstall)

        state = RingtoneUi.loaded(state, songs)
        assertEquals(RingtoneUiStage.READY, state.stage)
        assertFalse(state.busy)
        assertTrue(state.canClose)
        assertEquals(null, state.selectedId)
        assertFalse(state.canInstall)

        state = RingtoneUi.select(state, 3)
        assertEquals(3, state.selectedId)
        assertTrue(state.canInstall)
        assertEquals(3, RingtoneUi.select(state, 999).selectedId)

        state = RingtoneUi.download(state)
        assertEquals(RingtoneUiStage.DOWNLOADING, state.stage)
        assertTrue(state.busy)
        assertFalse(state.canSelect)
        assertEquals(3, RingtoneUi.select(state, 2).selectedId)

        state = RingtoneUi.install(state, RingtonePhase.SCANNING)
        assertEquals(RingtoneUiStage.INSTALLING, state.stage)
        assertEquals("Looking for tracker…", state.status)
        state = RingtoneUi.install(state, RingtonePhase.SENDING)
        assertEquals("Writing ringtone to tracker…", state.status)

        val done = RingtoneUi.succeeded(state)
        assertEquals(RingtoneUiStage.SUCCESS, done.stage)
        assertFalse(done.busy)
        assertTrue(done.status.contains("confirmed"))
        assertNull(done.failureCode)

        state = RingtoneUi.download(RingtoneUi.select(RingtoneUi.loaded(RingtoneUi.loading(assignment), songs), 2))
        val failed = RingtoneUi.failed(RingtoneUi.install(state, RingtonePhase.SENDING),
            "TPS_TIMEOUT_BLOCK", RingtoneMessages.installFailure("TPS_TIMEOUT_BLOCK"))
        assertEquals(RingtoneUiStage.FAILED, failed.stage)
        assertTrue(failed.canClose)
        assertEquals(2, RingtoneUi.select(failed, 3).selectedId)
        assertTrue(failed.status.contains("old ringtone may remain"))
        // Failure offers an explicit return to selection, never an auto retry.
        val again = RingtoneUi.chooseAgain(failed)
        assertEquals(RingtoneUiStage.READY, again.stage)
        assertNull(again.failureCode)
        assertEquals(2, again.selectedId)
    }

    @Test fun emptyOrFailedCatalogueKeepInstallDisabled() {
        var state = RingtoneUi.loaded(RingtoneUi.loading(assignment), emptyList())
        assertEquals(RingtoneUiStage.READY, state.stage)
        assertFalse(state.canInstall)
        assertTrue(state.status.contains("No official"))

        state = RingtoneUi.failed(RingtoneUi.loading(assignment), "RINGTONE_CATALOGUE_UNAVAILABLE",
            "Couldn't load official Tile Tones.")
        assertEquals(RingtoneUiStage.FAILED, state.stage)
        assertFalse(state.canInstall)
        // No catalogue to return to selection; chooseAgain stays failed.
        assertEquals(RingtoneUiStage.FAILED, RingtoneUi.chooseAgain(state).stage)
    }

    @Test fun failureMessagesExplainOldToneCaveatForUncertainWrites() {
        for (code in listOf("TPS_DEVICE_ERROR", "TPS_TIMEOUT_BEGIN", "TPS_TIMEOUT_BLOCK",
            "TPS_TIMEOUT_COMPLETE", "TPS_MALFORMED_REPLY", "TPS_UNEXPECTED_REPLY", "TPS_LINK_LOST")) {
            val message = RingtoneMessages.installFailure(code)
            assertTrue("$code should mention old tone", message.contains("old ringtone may remain"))
        }
        for (code in listOf("TPS_GATE_NOT_OWNER", "TPS_GATE_CAPABILITY", "TPS_GATE_STALE_ASSIGNMENT",
            "RINGTONE_DOWNLOAD_FAILED", "RINGTONE_ASSET_INVALID")) {
            val message = RingtoneMessages.installFailure(code)
            assertFalse(message.isBlank())
            assertFalse("$code should not imply a write", message.contains("may remain"))
        }
        assertTrue(RingtoneMessages.installFailure("RINGTONE_DOWNLOAD_FAILED").contains("Nothing was sent"))
        assertTrue(RingtoneMessages.installFailure("RINGTONE_ASSET_INVALID").contains("Nothing was sent"))
        assertTrue(RingtoneMessages.installFailure("TPS_GATE_CAPABILITY").contains("Nothing was written"))
    }
}
