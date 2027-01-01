package dev.stannybyte.tiledogs

/**
 * Pure encoder and state machine for the official TOA TPS `SONG` programming
 * sequence (outer frame `0x05`, responses on outer frame `0x07`).
 *
 * The asset is opaque vendor-signed content supplied by the caller. This file
 * never parses, edits, signs, creates a TSONG, derives a key or decides that an
 * asset is compatible. The Tile remains the acceptance authority.
 */
internal object TpsSongCrc16 {
    /** Reflected CRC-16/KERMIT polynomial; zero initial value and no final xor. */
    const val REFLECTED_POLYNOMIAL = 0x8408

    fun compute(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        require(offset >= 0 && length >= 0 && offset + length <= data.size)
        var crc = 0
        for (index in offset until offset + length) {
            var value = (data[index].toInt() and 0xFF) xor (crc and 0xFF)
            repeat(8) {
                value = if ((value and 1) != 0) (value ushr 1) xor REFLECTED_POLYNOMIAL else value ushr 1
            }
            crc = ((crc ushr 8) xor value) and 0xFFFF
        }
        return crc
    }
}

internal object TpsSongFrames {
    const val OUTER_SONG = 0x05
    const val INNER_PROGRAM = 0x04
    const val INNER_CHUNK = 0x05
    const val BEGIN_PARAMETER = 0x01

    const val RESPONSE_OUTER_SONG = 0x07
    const val RESPONSE_PROGRAM_READY = 0x04
    const val RESPONSE_BLOCK_OK = 0x05
    const val RESPONSE_PROGRAM_COMPLETE = 0x06
    const val RESPONSE_ERROR = 0x20

    /** Length is a 16-bit little-endian field; the `0x01` byte is preserved as documented. */
    fun beginPayload(totalLength: Int): ByteArray {
        require(totalLength in 1..0xFFFF)
        return byteArrayOf(
            INNER_PROGRAM.toByte(),
            BEGIN_PARAMETER.toByte(),
            (totalLength and 0xFF).toByte(),
            ((totalLength ushr 8) and 0xFF).toByte(),
        )
    }

    /** Full channel message (code `0x05` followed by begin payload). */
    fun beginMessage(totalLength: Int): ByteArray =
        byteArrayOf(OUTER_SONG.toByte()) + beginPayload(totalLength)

    /** Inner payload sent inside outer `0x05`: inner `0x05` plus the chunk bytes. */
    fun chunkPayload(chunk: ByteArray): ByteArray {
        require(chunk.isNotEmpty())
        return byteArrayOf(INNER_CHUNK.toByte()) + chunk.copyOf()
    }

    /** Full channel message for one chunk: outer `0x05`, inner `0x05`, chunk. */
    fun chunkMessage(chunk: ByteArray): ByteArray =
        byteArrayOf(OUTER_SONG.toByte()) + chunkPayload(chunk)
}

internal object TpsSongChunker {
    const val MAX_ASSET_BYTES = 0xFFFF

    fun blockCount(assetLength: Int, blockSize: Int): Int {
        require(assetLength > 0 && blockSize > 0)
        return (assetLength + blockSize - 1) / blockSize
    }

    /** Returns a fresh block plus its 2-byte little-endian CRC. Never mutates the input. */
    fun appendCrc(block: ByteArray): ByteArray {
        require(block.isNotEmpty())
        val crc = TpsSongCrc16.compute(block)
        return block.copyOf(block.size + 2).also { result ->
            result[block.size] = (crc and 0xFF).toByte()
            result[block.size + 1] = ((crc ushr 8) and 0xFF).toByte()
        }
    }

    /** Splits one block+CRC into copied chunks of at most `mps - 1` bytes. */
    fun chunks(blockWithCrc: ByteArray, mps: Int): List<ByteArray> {
        require(blockWithCrc.isNotEmpty())
        require(mps >= 2) { "MPS must leave at least one byte per chunk" }
        val maximum = mps - 1
        val result = ArrayList<ByteArray>()
        var offset = 0
        while (offset < blockWithCrc.size) {
            val end = minOf(offset + maximum, blockWithCrc.size)
            result += blockWithCrc.copyOfRange(offset, end)
            offset = end
        }
        return result
    }
}

internal sealed class TpsSongResponse {
    data class ProgramReady(val blockSize: Int) : TpsSongResponse()
    object BlockOk : TpsSongResponse()
    object ProgramComplete : TpsSongResponse()
    data class DeviceError(val code: Int?) : TpsSongResponse()
    data class Malformed(val outerCode: Int) : TpsSongResponse()
    data class Unexpected(val outerCode: Int, val subtype: Int?) : TpsSongResponse()
}

internal object TpsSongReplyParser {
    fun parse(reply: TileProtocol.Reply): TpsSongResponse = parse(reply.code, reply.payload)

    fun parse(outerCode: Int, payload: ByteArray): TpsSongResponse {
        if (outerCode == 0x05) {
            // TOA outer error reply, distinct from the inner SONG error subtype.
            return TpsSongResponse.DeviceError(payload.firstOrNull()?.toInt()?.and(0xFF))
        }
        if (outerCode != TpsSongFrames.RESPONSE_OUTER_SONG) {
            return TpsSongResponse.Unexpected(outerCode, payload.firstOrNull()?.toInt()?.and(0xFF))
        }
        if (payload.isEmpty()) return TpsSongResponse.Malformed(outerCode)
        val subtype = payload[0].toInt() and 0xFF
        return when (subtype) {
            TpsSongFrames.RESPONSE_PROGRAM_READY -> {
                // Some observed clients read a one-byte block size; the
                // official app documents two little-endian bytes. Accept both
                // as long as the resulting size is a sane block size.
                if (payload.size < 2) {
                    TpsSongResponse.Malformed(outerCode)
                } else {
                    val blockSize = (payload[1].toInt() and 0xFF) or
                        (payload.getOrNull(2)?.let { (it.toInt() and 0xFF) shl 8 } ?: 0)
                    if (blockSize <= 0 || blockSize > 512) TpsSongResponse.Malformed(outerCode)
                    else TpsSongResponse.ProgramReady(blockSize)
                }
            }
            TpsSongFrames.RESPONSE_BLOCK_OK -> TpsSongResponse.BlockOk
            TpsSongFrames.RESPONSE_PROGRAM_COMPLETE -> TpsSongResponse.ProgramComplete
            TpsSongFrames.RESPONSE_ERROR ->
                TpsSongResponse.DeviceError(payload.getOrNull(1)?.toInt()?.and(0xFF))
            else -> TpsSongResponse.Unexpected(outerCode, subtype)
        }
    }
}

internal enum class TpsSongGateFailure(val code: String) {
    NOT_OWNER("TPS_GATE_NOT_OWNER"),
    STALE_ASSIGNMENT("TPS_GATE_STALE_ASSIGNMENT"),
    USER_ACTION_REQUIRED("TPS_GATE_USER_ACTION_REQUIRED"),
    RING_ACTIVE("TPS_GATE_RING_ACTIVE"),
    STOP_ACTIVE("TPS_GATE_STOP_ACTIVE"),
    PHONE_FIND_ACTIVE("TPS_GATE_PHONE_FIND"),
    UPDATE_HANDOFF("TPS_GATE_UPDATE_HANDOFF"),
    NOT_AUTHENTICATED("TPS_GATE_NOT_AUTHENTICATED"),
    CAPABILITY_NOT_ADVERTISED("TPS_GATE_CAPABILITY"),
    MPS_INVALID("TPS_GATE_MPS"),
    ASSET_INVALID("TPS_GATE_ASSET"),
}

/** Capability evidence derived only from an owner-proved READY response. */
internal data class TpsSongReadyEvidence(
    val authenticated: Boolean,
    val capability: ProgrammableSoundCapability,
    val mps: Int,
) {
    companion object {
        /** Call only with the READY payload received after the owner challenge proof. */
        fun fromAuthenticatedReady(payload: ByteArray?): TpsSongReadyEvidence {
            if (payload == null) return TpsSongReadyEvidence(false, ProgrammableSoundCapability.UNKNOWN, 0)
            return TpsSongReadyEvidence(
                authenticated = true,
                capability = TileProtocol.programmableSoundCapability(payload),
                mps = payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0,
            )
        }
    }
}

internal data class TpsSongGateInput(
    val role: AccountTrackerRole,
    val requestedAssignment: ReadyAssignment,
    val currentAssignment: ReadyAssignment?,
    val linkAssignment: ReadyAssignment?,
    val ready: TpsSongReadyEvidence,
    val ringActive: Boolean,
    val stopActive: Boolean,
    val phoneFindActive: Boolean,
    val updateHandoffActive: Boolean,
    val explicitUserAction: Boolean,
)

internal sealed class TpsSongGateDecision {
    data class Allowed(val mps: Int) : TpsSongGateDecision()
    data class Denied(val failure: TpsSongGateFailure) : TpsSongGateDecision()
}

internal object TpsSongGate {
    fun evaluate(input: TpsSongGateInput, assetLength: Int): TpsSongGateDecision {
        if (!input.role.canUseOwnerTools)
            return TpsSongGateDecision.Denied(TpsSongGateFailure.NOT_OWNER)
        if (input.currentAssignment != input.requestedAssignment ||
            input.linkAssignment != input.requestedAssignment) {
            return TpsSongGateDecision.Denied(TpsSongGateFailure.STALE_ASSIGNMENT)
        }
        if (!input.explicitUserAction)
            return TpsSongGateDecision.Denied(TpsSongGateFailure.USER_ACTION_REQUIRED)
        if (input.ringActive)
            return TpsSongGateDecision.Denied(TpsSongGateFailure.RING_ACTIVE)
        if (input.stopActive)
            return TpsSongGateDecision.Denied(TpsSongGateFailure.STOP_ACTIVE)
        if (input.phoneFindActive)
            return TpsSongGateDecision.Denied(TpsSongGateFailure.PHONE_FIND_ACTIVE)
        if (input.updateHandoffActive)
            return TpsSongGateDecision.Denied(TpsSongGateFailure.UPDATE_HANDOFF)
        if (!input.ready.authenticated)
            return TpsSongGateDecision.Denied(TpsSongGateFailure.NOT_AUTHENTICATED)
        if (input.ready.capability != ProgrammableSoundCapability.ADVERTISED) {
            return TpsSongGateDecision.Denied(TpsSongGateFailure.CAPABILITY_NOT_ADVERTISED)
        }
        if (input.ready.mps !in 2..255)
            return TpsSongGateDecision.Denied(TpsSongGateFailure.MPS_INVALID)
        if (assetLength !in 1..TpsSongChunker.MAX_ASSET_BYTES) {
            return TpsSongGateDecision.Denied(TpsSongGateFailure.ASSET_INVALID)
        }
        return TpsSongGateDecision.Allowed(input.ready.mps)
    }
}

internal enum class TpsSongFailure(val code: String) {
    TIMEOUT_BEGIN("TPS_TIMEOUT_BEGIN"),
    TIMEOUT_BLOCK("TPS_TIMEOUT_BLOCK"),
    TIMEOUT_COMPLETE("TPS_TIMEOUT_COMPLETE"),
    DEVICE_ERROR("TPS_DEVICE_ERROR"),
    MALFORMED_REPLY("TPS_MALFORMED_REPLY"),
    UNEXPECTED_REPLY("TPS_UNEXPECTED_REPLY"),
    STALE_ASSIGNMENT("TPS_STALE_ASSIGNMENT"),
    REVOKED("TPS_REVOKED"),
    LINK_LOST("TPS_LINK_LOST"),
    GATE_DENIED("TPS_GATE_DENIED"),
    PROGRAMMING_DISABLED("TPS_PROGRAMMING_DISABLED"),
}

internal enum class TpsSongInvalidation {
    ASSIGNMENT_CHANGED,
    REVOKED,
    LINK_LOST,
}

internal sealed class TpsSongAction {
    data class SendBegin(val message: ByteArray) : TpsSongAction()

    /**
     * Write every message in order, then wait for exactly one SONG response
     * after the last chunk of the block. Intermediate chunks are not acknowledged.
     */
    data class SendBlock(
        val blockIndex: Int,
        val blockCount: Int,
        val messages: List<ByteArray>,
        val finalBlock: Boolean,
    ) : TpsSongAction()

    /** No further frame is written; wait for the authenticated PROGRAM_COMPLETE reply. */
    object AwaitProgramComplete : TpsSongAction()
    data class Complete(val blocks: Int, val bytes: Int) : TpsSongAction()
    data class Failed(
        val failure: TpsSongFailure,
        val deviceErrorCode: Int? = null,
        val gateFailure: TpsSongGateFailure? = null,
    ) : TpsSongAction()
}

internal sealed class TpsSongStart {
    data class Rejected(val failure: TpsSongGateFailure) : TpsSongStart()
    data class Accepted(val session: TpsSongProgrammer, val first: TpsSongAction.SendBegin) : TpsSongStart()
}

/**
 * Deterministic, injectable-clock state machine. There is deliberately no retry
 * operation: once a block has been produced, any failure or timeout is terminal.
 */
internal class TpsSongProgrammer private constructor(
    private val asset: ByteArray,
    private val mps: Int,
    private val timeoutMs: Long,
    startNow: Long,
) {
    private enum class State { AWAITING_PROGRAM_READY, AWAITING_BLOCK_RESULT, AWAITING_PROGRAM_COMPLETE, COMPLETE, FAILED }

    private var state = State.AWAITING_PROGRAM_READY
    private var deadlineAt = startNow + timeoutMs
    private var blockSize = 0
    private var totalBlocks = 0
    private var blockIndex = 0
    private var terminal: TpsSongAction? = null

    val currentDeadline: Long get() = deadlineAt
    val isTerminal: Boolean get() = terminal != null

    /** Caller has an explicit deadline for the next response; null means terminal. */
    fun checkTimeout(now: Long): TpsSongAction.Failed? {
        terminal?.let { return it as? TpsSongAction.Failed }
        if (now >= deadlineAt) return fail(timeoutFor(state))
        return null
    }

    fun onTimeout(): TpsSongAction {
        terminal?.let { return it }
        return fail(timeoutFor(state))
    }

    fun invalidate(reason: TpsSongInvalidation): TpsSongAction {
        terminal?.let { return it }
        return fail(when (reason) {
            TpsSongInvalidation.ASSIGNMENT_CHANGED -> TpsSongFailure.STALE_ASSIGNMENT
            TpsSongInvalidation.REVOKED -> TpsSongFailure.REVOKED
            TpsSongInvalidation.LINK_LOST -> TpsSongFailure.LINK_LOST
        })
    }

    fun onReply(reply: TileProtocol.Reply, now: Long): TpsSongAction =
        onReply(reply.code, reply.payload, now)

    fun onReply(code: Int, payload: ByteArray, now: Long): TpsSongAction {
        terminal?.let { return it }
        checkTimeout(now)?.let { return it }
        val response = TpsSongReplyParser.parse(code, payload)
        return when (state) {
            State.AWAITING_PROGRAM_READY -> when (response) {
                is TpsSongResponse.ProgramReady -> {
                    blockSize = response.blockSize
                    totalBlocks = TpsSongChunker.blockCount(asset.size, blockSize)
                    blockIndex = 0
                    state = State.AWAITING_BLOCK_RESULT
                    deadlineAt = now + timeoutMs
                    sendBlock(0)
                }
                is TpsSongResponse.DeviceError -> fail(TpsSongFailure.DEVICE_ERROR, response.code)
                is TpsSongResponse.Malformed -> fail(TpsSongFailure.MALFORMED_REPLY)
                is TpsSongResponse.Unexpected -> fail(TpsSongFailure.UNEXPECTED_REPLY)
                TpsSongResponse.BlockOk, TpsSongResponse.ProgramComplete ->
                    fail(TpsSongFailure.UNEXPECTED_REPLY)
            }
            State.AWAITING_BLOCK_RESULT -> when (response) {
                TpsSongResponse.BlockOk -> {
                    if (blockIndex + 1 < totalBlocks) {
                        blockIndex++
                        deadlineAt = now + timeoutMs
                        sendBlock(blockIndex)
                    } else {
                        state = State.AWAITING_PROGRAM_COMPLETE
                        deadlineAt = now + timeoutMs
                        TpsSongAction.AwaitProgramComplete
                    }
                }
                TpsSongResponse.ProgramComplete -> {
                    if (blockIndex + 1 == totalBlocks) complete()
                    else fail(TpsSongFailure.UNEXPECTED_REPLY)
                }
                is TpsSongResponse.DeviceError -> fail(TpsSongFailure.DEVICE_ERROR, response.code)
                is TpsSongResponse.Malformed -> fail(TpsSongFailure.MALFORMED_REPLY)
                is TpsSongResponse.Unexpected -> fail(TpsSongFailure.UNEXPECTED_REPLY)
                is TpsSongResponse.ProgramReady -> fail(TpsSongFailure.UNEXPECTED_REPLY)
            }
            State.AWAITING_PROGRAM_COMPLETE -> when (response) {
                TpsSongResponse.ProgramComplete -> complete()
                is TpsSongResponse.DeviceError -> fail(TpsSongFailure.DEVICE_ERROR, response.code)
                is TpsSongResponse.Malformed -> fail(TpsSongFailure.MALFORMED_REPLY)
                is TpsSongResponse.Unexpected -> fail(TpsSongFailure.UNEXPECTED_REPLY)
                TpsSongResponse.BlockOk, is TpsSongResponse.ProgramReady ->
                    fail(TpsSongFailure.UNEXPECTED_REPLY)
            }
            State.COMPLETE -> complete()
            State.FAILED -> fail(TpsSongFailure.UNEXPECTED_REPLY)
        }
    }

    private fun sendBlock(index: Int): TpsSongAction.SendBlock {
        val start = index * blockSize
        val end = minOf(start + blockSize, asset.size)
        val blockWithCrc = TpsSongChunker.appendCrc(asset.copyOfRange(start, end))
        val messages = TpsSongChunker.chunks(blockWithCrc, mps).map(TpsSongFrames::chunkMessage)
        state = State.AWAITING_BLOCK_RESULT
        return TpsSongAction.SendBlock(index, totalBlocks, messages, index == totalBlocks - 1)
    }

    private fun complete(): TpsSongAction.Complete {
        val action = TpsSongAction.Complete(totalBlocks, asset.size)
        terminal = action
        state = State.COMPLETE
        deadlineAt = Long.MAX_VALUE
        return action
    }

    private fun fail(failure: TpsSongFailure, deviceErrorCode: Int? = null): TpsSongAction.Failed {
        val action = TpsSongAction.Failed(failure, deviceErrorCode)
        terminal = action
        state = State.FAILED
        deadlineAt = Long.MAX_VALUE
        return action
    }

    private fun timeoutFor(state: State): TpsSongFailure = when (state) {
        State.AWAITING_PROGRAM_READY -> TpsSongFailure.TIMEOUT_BEGIN
        State.AWAITING_BLOCK_RESULT -> TpsSongFailure.TIMEOUT_BLOCK
        State.AWAITING_PROGRAM_COMPLETE -> TpsSongFailure.TIMEOUT_COMPLETE
        State.COMPLETE, State.FAILED -> TpsSongFailure.TIMEOUT_BLOCK
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
        // CID + outer/inner SONG bytes + chunk + 4-byte MIC must fit the
        // default 20-byte ATT payload: 7 + 13 = 20. READY MPS can be larger,
        // but the app does not negotiate a larger MTU for this write path.
        const val SAFE_CHUNK_BYTES = 13

        fun start(
            input: TpsSongGateInput,
            asset: ByteArray,
            now: Long,
            timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        ): TpsSongStart {
            require(timeoutMs > 0)
            val decision = TpsSongGate.evaluate(input, asset.size)
            if (decision is TpsSongGateDecision.Denied) return TpsSongStart.Rejected(decision.failure)
            val mps = minOf((decision as TpsSongGateDecision.Allowed).mps, SAFE_CHUNK_BYTES + 1)
            val copiedAsset = asset.copyOf()
            val session = TpsSongProgrammer(copiedAsset, mps, timeoutMs, now)
            return TpsSongStart.Accepted(
                session,
                TpsSongAction.SendBegin(TpsSongFrames.beginMessage(copiedAsset.size)),
            )
        }
    }
}

/** Wired in the private ringtone branch: BLE writing remains gated by the
 * exact-owner, foreground, no-active-command checks in both the coordinator
 * and the link layer. */
internal object TpsSongIntegration {
    const val ENABLED = true
    /** Delay after each intermediate chunk so the tracker is not flooded. */
    const val CHUNK_PACING_MS = 100L
}

/** Optional seam for an already owner-authenticated, exact-assignment ready link. */
internal interface TpsSongProgrammableLink {
    suspend fun programTpsSong(
        input: TpsSongGateInput,
        asset: ByteArray,
        now: () -> Long,
    ): TpsSongAction
}
