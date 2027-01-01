package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class TpsSongProgrammerTest {
    private val assignment = ReadyAssignment("dog-1", 7L)
    private val otherAssignment = ReadyAssignment("dog-1", 8L)
    private val validReadyPayload = byteArrayOf(0x13, 0x08, 0, 0x02, 0x21, 0x43, 0x65, 0x7f)
    private val validReady = TpsSongReadyEvidence.fromAuthenticatedReady(validReadyPayload)

    private fun input(
        role: AccountTrackerRole = AccountTrackerRole.OWNER,
        requested: ReadyAssignment = assignment,
        current: ReadyAssignment? = assignment,
        link: ReadyAssignment? = assignment,
        ready: TpsSongReadyEvidence = validReady,
        ring: Boolean = false,
        stop: Boolean = false,
        phoneFind: Boolean = false,
        update: Boolean = false,
        explicit: Boolean = true,
    ) = TpsSongGateInput(
        role = role,
        requestedAssignment = requested,
        currentAssignment = current,
        linkAssignment = link,
        ready = ready,
        ringActive = ring,
        stopActive = stop,
        phoneFindActive = phoneFind,
        updateHandoffActive = update,
        explicitUserAction = explicit,
    )

    private fun reply(subtype: Int, vararg tail: Int) =
        TileProtocol.Reply(0x07, byteArrayOf(subtype.toByte()) + tail.map { it.toByte() }.toByteArray())

    private fun readyReply(blockSize: Int) =
        reply(0x04, blockSize and 0xFF, (blockSize ushr 8) and 0xFF)

    private val blockOk = reply(0x05)
    private val complete = reply(0x06)

    private fun accepted(
        asset: ByteArray,
        input: TpsSongGateInput = input(),
        now: Long = 0L,
        timeoutMs: Long = TpsSongProgrammer.DEFAULT_TIMEOUT_MS,
    ): TpsSongStart.Accepted {
        val started = TpsSongProgrammer.start(input, asset, now, timeoutMs)
        assertTrue("expected accepted, got $started", started is TpsSongStart.Accepted)
        return started as TpsSongStart.Accepted
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private fun chunksOf(send: TpsSongAction.SendBlock): List<ByteArray> =
        send.messages.map { message ->
            assertEquals(0x05, message[0].toInt() and 0xFF)
            assertEquals(0x05, message[1].toInt() and 0xFF)
            message.copyOfRange(2, message.size)
        }

    // ---- CRC and framing -------------------------------------------------

    @Test fun crcMatchesKnownReflectedVectors() {
        assertEquals(0x0000, TpsSongCrc16.compute(byteArrayOf()))
        assertEquals(0x2189, TpsSongCrc16.compute("123456789".encodeToByteArray()))
        assertEquals(0x5BF7, TpsSongCrc16.compute(byteArrayOf(0, 1, 2, 3)))
        assertEquals(0xF399, TpsSongCrc16.compute(byteArrayOf(-1, -1, -1, -1)))
        assertEquals(0x2189, TpsSongCrc16.compute("xx123456789yy".encodeToByteArray(), 2, 9))
    }

    @Test fun crcIsAppendedLittleEndianWithoutMutatingTheBlock() {
        val block = "123456789".encodeToByteArray()
        val original = block.copyOf()
        val framed = TpsSongChunker.appendCrc(block)
        assertArrayEquals(original, block)
        assertArrayEquals(original + byteArrayOf(0x89.toByte(), 0x21), framed)
        assertEquals(0x2189, (framed[9].toInt() and 0xFF) or ((framed[10].toInt() and 0xFF) shl 8))
    }

    @Test fun beginFrameUsesDocumentedPayloadAndLittleEndianLength() {
        assertArrayEquals(
            byteArrayOf(0x04, 0x01, 0x34, 0x12),
            TpsSongFrames.beginPayload(0x1234),
        )
        assertArrayEquals(
            byteArrayOf(0x05, 0x04, 0x01, 0x34, 0x12),
            TpsSongFrames.beginMessage(0x1234),
        )
        assertArrayEquals(byteArrayOf(0x05, 0x04, 0x01, 0x01, 0x00), TpsSongFrames.beginMessage(1))
        assertArrayEquals(byteArrayOf(0x05, 0x04, 0x01, 0xFF.toByte(), 0xFF.toByte()),
            TpsSongFrames.beginMessage(0xFFFF))
        assertThrows(IllegalArgumentException::class.java) { TpsSongFrames.beginPayload(0) }
        assertThrows(IllegalArgumentException::class.java) { TpsSongFrames.beginPayload(0x10000) }
    }

    @Test fun chunkFrameContainsOuterAndInnerSongTypes() {
        assertArrayEquals(
            byteArrayOf(0x05, 0x05, 0x10, 0x20, 0x30),
            TpsSongFrames.chunkMessage(byteArrayOf(0x10, 0x20, 0x30)),
        )
        assertArrayEquals(
            byteArrayOf(0x05, 0x10, 0x20, 0x30),
            TpsSongFrames.chunkPayload(byteArrayOf(0x10, 0x20, 0x30)),
        )
        assertThrows(IllegalArgumentException::class.java) { TpsSongFrames.chunkPayload(byteArrayOf()) }
    }

    @Test fun programReadyParsesTwoByteLittleEndianBlockSize() {
        val parsed = TpsSongReplyParser.parse(readyReply(300))
        assertEquals(TpsSongResponse.ProgramReady(300), parsed)
        assertEquals(TpsSongResponse.ProgramReady(128),
            TpsSongReplyParser.parse(reply(0x04, 128)))
        assertEquals(TpsSongResponse.BlockOk, TpsSongReplyParser.parse(blockOk))
        assertEquals(TpsSongResponse.ProgramComplete, TpsSongReplyParser.parse(complete))
        assertEquals(TpsSongResponse.DeviceError(9), TpsSongReplyParser.parse(reply(0x20, 9)))
        assertEquals(TpsSongResponse.DeviceError(3), TpsSongReplyParser.parse(0x05, byteArrayOf(3)))
        assertEquals(TpsSongResponse.Malformed(0x07), TpsSongReplyParser.parse(0x07, byteArrayOf()))
        assertEquals(TpsSongResponse.Malformed(0x07), TpsSongReplyParser.parse(0x07, byteArrayOf(0x04)))
        assertEquals(TpsSongResponse.Malformed(0x07), TpsSongReplyParser.parse(0x07, byteArrayOf(0x04, 0, 0)))
        assertEquals(TpsSongResponse.Unexpected(0x06, 1), TpsSongReplyParser.parse(0x06, byteArrayOf(1)))
    }

    // ---- Block boundaries, CRC and chunking -----------------------------

    @Test fun blocksFollowExactByteBoundariesAndCrcOnlyCoversActualBytes() {
        val asset = byteArrayOf(0, 1, 2, 3, 4)
        val original = asset.copyOf()
        assertEquals(3, TpsSongChunker.blockCount(asset.size, 2))
        val started = accepted(asset)
        assertArrayEquals(TpsSongFrames.beginMessage(5), started.first.message)
        val first = started.session.onReply(readyReply(2), 10) as TpsSongAction.SendBlock
        assertEquals(0, first.blockIndex)
        assertEquals(3, first.blockCount)
        assertFalse(first.finalBlock)
        assertArrayEquals(TpsSongChunker.appendCrc(byteArrayOf(0, 1)), concat(chunksOf(first)))

        val second = started.session.onReply(blockOk, 20) as TpsSongAction.SendBlock
        assertEquals(1, second.blockIndex)
        assertFalse(second.finalBlock)
        assertArrayEquals(TpsSongChunker.appendCrc(byteArrayOf(2, 3)), concat(chunksOf(second)))

        val third = started.session.onReply(blockOk, 30) as TpsSongAction.SendBlock
        assertEquals(2, third.blockIndex)
        assertTrue(third.finalBlock)
        assertArrayEquals(TpsSongChunker.appendCrc(byteArrayOf(4)), concat(chunksOf(third)))
        assertArrayEquals(original, asset)
    }

    @Test fun exactMultipleBlockLengthDoesNotCreateEmptyTailBlock() {
        val asset = ByteArray(4) { it.toByte() }
        val started = accepted(asset)
        val first = started.session.onReply(readyReply(2), 1) as TpsSongAction.SendBlock
        assertEquals(2, first.blockCount)
        assertFalse(first.finalBlock)
        val second = started.session.onReply(blockOk, 2) as TpsSongAction.SendBlock
        assertEquals(1, second.blockIndex)
        assertTrue(second.finalBlock)
        assertArrayEquals(TpsSongChunker.appendCrc(byteArrayOf(2, 3)), concat(chunksOf(second)))
        assertEquals(TpsSongAction.AwaitProgramComplete, started.session.onReply(blockOk, 3))
        assertEquals(TpsSongAction.Complete(2, 4), started.session.onReply(complete, 4))
    }

    @Test fun chunksUseBoundedSafeSizeAndReassembleWithoutChangingAsset() {
        val asset = ByteArray(40) { it.toByte() }
        val original = asset.copyOf()
        val started = accepted(asset)
        val block = started.session.onReply(readyReply(40), 10) as TpsSongAction.SendBlock
        val chunks = chunksOf(block)
        assertEquals(listOf(13, 13, 13, 3), chunks.map { it.size })
        assertTrue(chunks.all { it.size <= TpsSongProgrammer.SAFE_CHUNK_BYTES })
        assertArrayEquals(TpsSongChunker.appendCrc(original), concat(chunks))
        assertArrayEquals(original, asset)

        assertTrue(block.messages.all { it.size <= 15 }) // outer + inner + safe chunk
    }

    @Test fun mpsTwoProducesSingleByteChunks() {
        val asset = byteArrayOf(0x0A, 0x0B)
        val ready = validReadyPayload.copyOf().also { it[0] = 2 }
        val started = accepted(asset, input(ready = TpsSongReadyEvidence.fromAuthenticatedReady(ready)))
        val block = started.session.onReply(readyReply(2), 10) as TpsSongAction.SendBlock
        val chunks = chunksOf(block)
        assertEquals(4, chunks.size) // 2 data bytes + 2 CRC bytes
        assertTrue(chunks.all { it.size == 1 })
        assertArrayEquals(TpsSongChunker.appendCrc(asset), concat(chunks))
    }

    // ---- Response state machine -----------------------------------------

    @Test fun happyPathWithFinalBlockOkThenProgramComplete() {
        val started = accepted(byteArrayOf(0, 1, 2, 3, 4))
        val session = started.session
        val ready = session.onReply(readyReply(2), 10) as TpsSongAction.SendBlock
        assertEquals(0, ready.blockIndex)
        val second = session.onReply(blockOk, 20) as TpsSongAction.SendBlock
        assertEquals(1, second.blockIndex)
        val third = session.onReply(blockOk, 30) as TpsSongAction.SendBlock
        assertEquals(2, third.blockIndex)
        assertEquals(TpsSongAction.AwaitProgramComplete, session.onReply(blockOk, 40))
        assertEquals(TpsSongAction.Complete(3, 5), session.onReply(complete, 50))
        assertTrue(session.isTerminal)
        assertEquals(TpsSongAction.Complete(3, 5), session.onReply(blockOk, 60))
    }

    @Test fun finalBlockCanBeConfirmedDirectlyByProgramComplete() {
        val started = accepted(byteArrayOf(1, 2, 3))
        val session = started.session
        val send = session.onReply(readyReply(3), 10) as TpsSongAction.SendBlock
        assertTrue(send.finalBlock)
        assertEquals(TpsSongAction.Complete(1, 3), session.onReply(complete, 20))
    }

    @Test fun prematureCompleteAndOutOfOrderRepliesFailClosed() {
        val started = accepted(byteArrayOf(0, 1, 2, 3))
        val session = started.session
        session.onReply(readyReply(2), 10)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.UNEXPECTED_REPLY),
            session.onReply(complete, 20))

        val second = accepted(byteArrayOf(0, 1))
        assertEquals(TpsSongAction.Failed(TpsSongFailure.UNEXPECTED_REPLY),
            second.session.onReply(blockOk, 10))

        val third = accepted(byteArrayOf(0, 1, 2, 3))
        third.session.onReply(readyReply(2), 10)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.UNEXPECTED_REPLY),
            third.session.onReply(readyReply(2), 20))
    }

    @Test fun malformedProgramReadyFailsWithoutSendingBlocks() {
        val started = accepted(byteArrayOf(1, 2))
        val session = started.session
        assertEquals(TpsSongAction.Failed(TpsSongFailure.MALFORMED_REPLY),
            session.onReply(0x07, byteArrayOf(0x04), 10))
        assertTrue(session.isTerminal)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.MALFORMED_REPLY),
            session.onReply(blockOk, 20))
    }

    @Test fun unexpectedRepliesAfterFinalBlockOkDoNotComplete() {
        val started = accepted(byteArrayOf(1, 2))
        val session = started.session
        session.onReply(readyReply(2), 10)
        session.onReply(blockOk, 20) // await PROGRAM_COMPLETE
        val failed = session.onReply(blockOk, 30)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.UNEXPECTED_REPLY), failed)
    }

    // ---- Errors, timeouts, stale/revocation and no retries --------------

    @Test fun deviceErrorIsTerminalAndCarriesOnlyTheErrorCode() {
        val session = accepted(byteArrayOf(1, 2, 3)).session
        val failed = session.onReply(reply(0x20, 0x09), 10)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.DEVICE_ERROR, deviceErrorCode = 9), failed)
        assertEquals(failed, session.onReply(blockOk, 20))
        assertTrue(session.isTerminal)
    }

    @Test fun outerToaErrorIsAlsoReportedAsDeviceError() {
        val session = accepted(byteArrayOf(1, 2, 3)).session
        val failed = session.onReply(0x05, byteArrayOf(0x03), 10)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.DEVICE_ERROR, deviceErrorCode = 3), failed)
    }

    @Test fun timeoutsAreScopedToTheCurrentStage() {
        val begin = accepted(byteArrayOf(1, 2), now = 100, timeoutMs = 1000).session
        assertEquals(1100, begin.currentDeadline)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.TIMEOUT_BEGIN),
            begin.onReply(blockOk, 1100))

        val block = accepted(byteArrayOf(1, 2), now = 100, timeoutMs = 1000).session
        block.onReply(readyReply(1), 200)
        assertEquals(1200, block.currentDeadline)
        assertNull(block.checkTimeout(1199))
        assertEquals(TpsSongAction.Failed(TpsSongFailure.TIMEOUT_BLOCK),
            block.onReply(blockOk, 1200))

        val finishing = accepted(byteArrayOf(1, 2), now = 0, timeoutMs = 1000).session
        finishing.onReply(readyReply(2), 10)
        assertEquals(TpsSongAction.AwaitProgramComplete, finishing.onReply(blockOk, 20))
        assertEquals(1020, finishing.currentDeadline)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.TIMEOUT_COMPLETE),
            finishing.onReply(complete, 1020))
    }

    @Test fun explicitTimeoutAfterSentBlockNeverReplaysThatBlock() {
        val started = accepted(byteArrayOf(0, 1, 2), now = 0, timeoutMs = 1000)
        val session = started.session
        val sent = session.onReply(readyReply(2), 10)
        assertTrue(sent is TpsSongAction.SendBlock)
        val failed = session.onTimeout()
        assertEquals(TpsSongAction.Failed(TpsSongFailure.TIMEOUT_BLOCK), failed)
        assertEquals(failed, session.onReply(blockOk, 20))
        assertFalse(session.onReply(blockOk, 30) is TpsSongAction.SendBlock)
    }

    @Test fun timeoutInEachStageIsSticky() {
        assertEquals(TpsSongAction.Failed(TpsSongFailure.TIMEOUT_BEGIN),
            accepted(byteArrayOf(1)).session.onTimeout())

        val block = accepted(byteArrayOf(1)).session
        block.onReply(readyReply(1), 1)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.TIMEOUT_BLOCK), block.onTimeout())

        val finishing = accepted(byteArrayOf(1)).session
        finishing.onReply(readyReply(1), 1)
        finishing.onReply(blockOk, 2)
        assertEquals(TpsSongAction.Failed(TpsSongFailure.TIMEOUT_COMPLETE), finishing.onTimeout())
    }

    @Test fun staleAssignmentRevocationAndLinkLossStopAllFurtherWrites() {
        for ((reason, failure) in listOf(
            TpsSongInvalidation.ASSIGNMENT_CHANGED to TpsSongFailure.STALE_ASSIGNMENT,
            TpsSongInvalidation.REVOKED to TpsSongFailure.REVOKED,
            TpsSongInvalidation.LINK_LOST to TpsSongFailure.LINK_LOST,
        )) {
            val session = accepted(byteArrayOf(0, 1, 2)).session
            session.onReply(readyReply(2), 10)
            val failed = session.invalidate(reason)
            assertEquals(TpsSongAction.Failed(failure), failed)
            assertEquals(failed, session.onReply(blockOk, 20))
            assertTrue(session.isTerminal)
        }
    }

    @Test fun completeSessionIgnoresFurtherRepliesAndTimeoutChecks() {
        val session = accepted(byteArrayOf(1)).session
        session.onReply(readyReply(1), 1)
        assertEquals(TpsSongAction.Complete(1, 1), session.onReply(complete, 2))
        assertNull(session.checkTimeout(999_999))
        assertEquals(TpsSongAction.Complete(1, 1), session.onReply(blockOk, 3))
        assertEquals(TpsSongAction.Complete(1, 1), session.invalidate(TpsSongInvalidation.REVOKED))
    }

    // ---- Gates: no writes unless every precondition holds ---------------

    @Test fun ownerWithExactAssignmentReadyTpsAndExplicitActionIsAllowed() {
        assertEquals(TpsSongGateDecision.Allowed(19), TpsSongGate.evaluate(input(), 100))
        assertEquals(TpsSongGateDecision.Allowed(19),
            TpsSongGate.evaluate(input(role = AccountTrackerRole.LEGACY), 100))
        assertTrue(TpsSongProgrammer.start(input(), ByteArray(100), 0) is TpsSongStart.Accepted)
    }

    @Test fun everyGateFailureRejectsStartWithoutProducingAnyFrame() {
        val notAdvertised = validReadyPayload.copyOf().also { it[3] = 0 }
        val shortReady = validReadyPayload.copyOf(7)
        val mpsOne = validReadyPayload.copyOf().also { it[0] = 1 }
        val cases = listOf(
            input(role = AccountTrackerRole.SHARED) to TpsSongGateFailure.NOT_OWNER,
            input(role = AccountTrackerRole.UNKNOWN) to TpsSongGateFailure.NOT_OWNER,
            input(requested = assignment, current = otherAssignment) to TpsSongGateFailure.STALE_ASSIGNMENT,
            input(requested = assignment, current = null) to TpsSongGateFailure.STALE_ASSIGNMENT,
            input(requested = assignment, link = otherAssignment) to TpsSongGateFailure.STALE_ASSIGNMENT,
            input(requested = assignment, link = null) to TpsSongGateFailure.STALE_ASSIGNMENT,
            input(explicit = false) to TpsSongGateFailure.USER_ACTION_REQUIRED,
            input(ring = true) to TpsSongGateFailure.RING_ACTIVE,
            input(stop = true) to TpsSongGateFailure.STOP_ACTIVE,
            input(phoneFind = true) to TpsSongGateFailure.PHONE_FIND_ACTIVE,
            input(update = true) to TpsSongGateFailure.UPDATE_HANDOFF,
            input(ready = TpsSongReadyEvidence(false, ProgrammableSoundCapability.ADVERTISED, 19)) to
                TpsSongGateFailure.NOT_AUTHENTICATED,
            input(ready = TpsSongReadyEvidence.fromAuthenticatedReady(null)) to
                TpsSongGateFailure.NOT_AUTHENTICATED,
            input(ready = TpsSongReadyEvidence.fromAuthenticatedReady(notAdvertised)) to
                TpsSongGateFailure.CAPABILITY_NOT_ADVERTISED,
            input(ready = TpsSongReadyEvidence.fromAuthenticatedReady(shortReady)) to
                TpsSongGateFailure.CAPABILITY_NOT_ADVERTISED,
            input(ready = TpsSongReadyEvidence.fromAuthenticatedReady(mpsOne)) to
                TpsSongGateFailure.MPS_INVALID,
            input(ready = TpsSongReadyEvidence(true, ProgrammableSoundCapability.ADVERTISED, 0)) to
                TpsSongGateFailure.MPS_INVALID,
        )
        for ((gateInput, expected) in cases) {
            assertEquals(expected, (TpsSongGate.evaluate(gateInput, 10) as TpsSongGateDecision.Denied).failure)
            val started = TpsSongProgrammer.start(gateInput, ByteArray(10), 0)
            assertEquals(TpsSongStart.Rejected(expected), started)
            assertFalse(started is TpsSongStart.Accepted)
        }
    }

    @Test fun invalidAssetLengthsAreRejectedAtTheGate() {
        for (length in listOf(-1, 0, TpsSongChunker.MAX_ASSET_BYTES + 1)) {
            assertEquals(
                TpsSongGateFailure.ASSET_INVALID,
                (TpsSongGate.evaluate(input(), length) as TpsSongGateDecision.Denied).failure,
            )
        }
        val asset = ByteArray(TpsSongChunker.MAX_ASSET_BYTES)
        assertTrue(TpsSongProgrammer.start(input(), asset, 0) is TpsSongStart.Accepted)
    }

    @Test fun gateCodesAreFixedRedactedIdentifiers() {
        for (failure in TpsSongGateFailure.entries) {
            assertTrue(failure.code.startsWith("TPS_GATE_"))
            assertFalse(failure.code.contains(" "))
        }
        for (failure in TpsSongFailure.entries) {
            assertTrue(failure.code.startsWith("TPS_"))
        }
        assertTrue(TpsSongIntegration.ENABLED)
        assertEquals(100L, TpsSongIntegration.CHUNK_PACING_MS)
    }
}
