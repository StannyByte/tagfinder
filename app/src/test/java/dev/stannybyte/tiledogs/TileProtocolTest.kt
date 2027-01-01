package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class TileProtocolTest {
    @Test fun ownerChallengeRequiresCorrectKeyAndFullResponse() {
        val own = ByteArray(16) { it.toByte() }
        val challenge = ByteArray(14) { (it + 10).toByte() }
        val remote = ByteArray(10) { (it + 30).toByte() }
        val answer = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(own,"HmacSHA256"))
            doFinal(challenge.copyOf(16) + remote.copyOf(16)).copyOfRange(4,8)
        }
        val reply = remote + answer
        assertTrue(TileProtocol.checkChallenge(own,challenge,reply))
        assertFalse(TileProtocol.checkChallenge(ByteArray(16),challenge,reply))
        assertFalse(TileProtocol.checkChallenge(own,challenge,reply.copyOf(13)))
    }

    @Test fun independentSyntheticKnownAnswers() {
        val authKey = ByteArray(16) { it.toByte() }
        val challenge = ByteArray(14) { (it + 10).toByte() }
        val remote = ByteArray(10) { (it + 30).toByte() }
        assertTrue(TileProtocol.checkChallenge(authKey, challenge, remote + "f3d6b99a".hex()))
        val session = TileProtocol.session(authKey, challenge, ByteArray(13) { (it + 30).toByte() }, 7, byteArrayOf(1,2,3,4))
        assertArrayEquals("4baf4eb2d64c38a6118b6076001966ca".hex(), session)
        assertArrayEquals("1fa3934f".hex(), TileProtocol.mic(session, 2, 0, byteArrayOf(7,3)))
    }

    @Test fun directionalReplyIntegrityAndNonceAreRequired() {
        val key = ByteArray(16) { 9 }
        val msg = byteArrayOf(7,3)
        val frame = byteArrayOf(2) + msg + TileProtocol.mic(key,2,0,msg)
        val response = TileProtocol.parseChannel(2,key,2,frame)
        assertEquals(7,response?.code)
        assertArrayEquals(byteArrayOf(3),response?.payload)
        assertNull(TileProtocol.parseChannel(1,key,2,frame))
        assertThrows(OperationFailure::class.java) { TileProtocol.parseChannel(2,key,3,frame) }
        val damaged = frame.copyOf().also { it[2] = 2 }
        assertThrows(OperationFailure::class.java) { TileProtocol.parseChannel(2,key,2,damaged) }
        val wrongDirection = byteArrayOf(2) + msg + TileProtocol.mic(key,2,1,msg)
        assertThrows(OperationFailure::class.java) { TileProtocol.parseChannel(2,key,2,wrongDirection) }
    }

    private fun String.hex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun unrelatedSessionAndTruncatedFramesIgnoredOrRejected() {
        val token = byteArrayOf(1,2,3,4)
        val response = TileProtocol.connectionless(token,0x15,byteArrayOf(1,9))
        assertEquals(0x15,TileProtocol.parseConnectionless(token,response)?.code)
        assertNull(TileProtocol.parseConnectionless(byteArrayOf(4,3,2,1),response))
        assertNull(TileProtocol.parseConnectionless(token,response.copyOf(4)))
        assertThrows(OperationFailure::class.java) { TileProtocol.parseChannel(1,ByteArray(16),1,byteArrayOf(1,7)) }
    }
}
