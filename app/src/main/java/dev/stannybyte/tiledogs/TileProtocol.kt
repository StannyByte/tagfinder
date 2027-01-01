// Authenticated transport follows python-tile-ble (MIT, 2026 Joost Lekkerkerker)
// and node-tile (MIT, 2024 Lesley De Keyser). See app/src/main/assets/THIRD_PARTY_LICENSES.txt.
package dev.stannybyte.tiledogs

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Encodes messages solely for a collar already authorised by its owner.
 * Caller must maintain the per-connection sequence and never reuse a challenge.
 */
internal object TileProtocol {
    private fun hmac(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(message)
        }

    private fun digest32(key: ByteArray, parts: ByteArray): ByteArray = hmac(key, parts.copyOf(32))
    /**
     * Nordic TOA timed-song flag exposed in upstream READY feature layout.
     * This is only a capability hint after owner challenge proof, never a
     * confirmation that a particular physical collar obeys audible duration.
     */
    fun supportsTimedSong(readyPayload: ByteArray): Boolean =
        readyPayload.size >= 10 && (readyPayload[9].toInt() and 0x02) != 0

    /**
     * Nordic nRF5 SDK v16 TOA READY: MPS, three feature octets, four-byte
     * broadcast nonce. Byte 2 bit 1 advertises optional programmable songs
     * (TPS); byte 0 bit 3 advertises ordinary Song support. This is a hint
     * from an owner-proved connection's READY, not a verified catalogue,
     * permission to write, or proof that this firmware accepts any new song.
     * Short and internally inconsistent replies stay UNKNOWN.
     */
    fun programmableSoundCapability(readyPayload: ByteArray): ProgrammableSoundCapability {
        if (readyPayload.size < 8) return ProgrammableSoundCapability.UNKNOWN
        val ordinarySong = (readyPayload[1].toInt() and 0x08) != 0
        val programmable = (readyPayload[3].toInt() and 0x02) != 0
        return when {
            !programmable -> ProgrammableSoundCapability.NOT_ADVERTISED
            !ordinarySong -> ProgrammableSoundCapability.UNKNOWN
            else -> ProgrammableSoundCapability.ADVERTISED
        }
    }

    fun ringCommand(settings: RingSettings, timedSongSupported: Boolean): ByteArray {
        return RingCommandPolicy.command(settings,timedSongSupported)
    }

    fun token(): ByteArray = ByteArray(4).also { SecureRandom().nextBytes(it) }
    fun challenge(): ByteArray = ByteArray(14).also { SecureRandom().nextBytes(it) }

    fun checkChallenge(key: ByteArray, challenge: ByteArray, reply: ByteArray): Boolean {
        if (challenge.size != 14 || reply.size != 14) return false
        val computed = hmac(key, challenge.copyOf(16) + reply.copyOfRange(0, 10).copyOf(16)).copyOfRange(4, 8)
        return MessageDigest.isEqual(computed, reply.copyOfRange(10, 14))
    }

    fun session(key: ByteArray, challenge: ByteArray, remoteRandom: ByteArray, cid: Int, token: ByteArray): ByteArray {
        require(key.size == 16 && challenge.size == 14 && remoteRandom.size == 13 && cid in 1..255 && token.size == 4)
        return digest32(key, challenge + remoteRandom + byteArrayOf(cid.toByte()) + token).copyOf(16)
    }

    fun connectionless(token: ByteArray, code: Int, payload: ByteArray): ByteArray =
        byteArrayOf(0) + token + byteArrayOf(code.toByte()) + payload

    fun parseConnectionless(token: ByteArray, frame: ByteArray): Reply? {
        if (frame.size < 6 || frame[0] != 0.toByte() || !MessageDigest.isEqual(token, frame.copyOfRange(1, 5))) return null
        return Reply(frame[5].toInt() and 255, frame.copyOfRange(6, frame.size))
    }

    fun mic(key: ByteArray, nonce: Long, direction: Int, message: ByteArray): ByteArray {
        require(nonce > 0 && message.size in 1..22 && direction in 0..1)
        val header = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(nonce).put(direction.toByte()).put(message.size.toByte()).array()
        return digest32(key, header + message).copyOf(4)
    }

    fun channel(cid: Int, key: ByteArray, sendNonce: Long, message: ByteArray): ByteArray =
        byteArrayOf(cid.toByte()) + message + mic(key, sendNonce, 1, message)

    /** All operational responses are authenticated. READY is not evidence of ringing. */
    fun parseChannel(cid: Int, key: ByteArray, receiveNonce: Long, frame: ByteArray): Reply? {
        if (frame.isEmpty() || (frame[0].toInt() and 255) != cid) return null
        if (frame.size !in 6..27) throw OperationFailure("Invalid tracker response")
        val message = frame.copyOfRange(1, frame.size - 4)
        if (!MessageDigest.isEqual(frame.copyOfRange(frame.size - 4, frame.size), mic(key, receiveNonce, 0, message)))
            throw OperationFailure("Tracker response could not be authenticated", "REPLY_MIC")
        return Reply(message[0].toInt() and 255, message.copyOfRange(1, message.size))
    }

    class Reply(val code: Int, val payload: ByteArray)
}
