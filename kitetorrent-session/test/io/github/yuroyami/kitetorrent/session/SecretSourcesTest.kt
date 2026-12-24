package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.Digest32
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.crypto.SecureRandom
import io.github.yuroyami.kitetorrent.dht.DhtMessage
import io.github.yuroyami.kitetorrent.dht.generateRandomId
import io.github.yuroyami.kitetorrent.session.dht.DhtRpc
import io.github.yuroyami.kitetorrent.session.dht.DhtTokens
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.session.peer.Mse
import io.github.yuroyami.kitetorrent.session.peer.runSuspendTest
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceRequest
import io.github.yuroyami.kitetorrent.session.tracker.UdpTracker
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** The ids and tokens that guard against spoofing come from the injected [SecureRandom] and nowhere else. */
class SecretSourcesTest {

    /** Serves the scripted bytes in order, then fails. */
    private class Script(vararg values: Int) : SecureRandom {
        private val bytes = ArrayDeque(values.map { it.toByte() })
        override fun nextBytes(dest: ByteArray) {
            for (i in dest.indices) dest[i] = bytes.removeFirst()
        }
    }

    private val infoHash = Digest32.sha1(ByteArray(20) { it.toByte() })
    private val address = byteArrayOf(10, 0, 0, 1)

    @Test
    fun udpTrackerIdsAreTheRandomBytesAndNeverZero() = runBlocking {
        val transport = ScriptedTransport { request ->
            // Answer the connect request, and answer the announce with a tracker error.
            val connect = request.data.size == 16
            val head = byteArrayOf(0, 0, 0, if (connect) 0 else 3) + request.data.copyOfRange(12, 16)
            deliver(if (connect) head + ByteArray(8) { 7 } else head, request.host, request.port)
        }
        // The first id drawn is zero, which BEP 15 clients avoid, so it becomes one.
        val tracker = UdpTracker(transport, Script(0, 0, 0, 0, 0x12, 0x34, 0x56, 0x78))
        assertFails {
            tracker.announce("127.0.0.1", 80, AnnounceRequest(infoHash = infoHash, peerId = infoHash, port = 1, uploaded = 0, downloaded = 0, left = 0))
        }
        assertEquals(2, transport.sent.size)
        assertContentEquals(byteArrayOf(0, 0, 0, 1), transport.sent[0].data.copyOfRange(12, 16))
        assertContentEquals(byteArrayOf(0x12, 0x34, 0x56, 0x78), transport.sent[1].data.copyOfRange(12, 16))
    }

    @Test
    fun dhtTransactionIdsAreTheRandomBytes() = runBlocking {
        val transport = ScriptedTransport()
        // nextInt(65536) keeps the top 31 bits of four bytes modulo 2^16, so this draws 0xbeef.
        val value = 0xbeef shl 1
        val rpc = DhtRpc(transport, Script(0, value ushr 16, value ushr 8, value), timeoutMillis = 1)
        rpc.query("127.0.0.1", 6881) { DhtMessage.buildPingQuery(it, infoHash) }
        val message = DhtMessage.parse(Bdecode.decode(transport.sent.single().data))!!
        assertContentEquals(byteArrayOf(0xbe.toByte(), 0xef.toByte()), message.transactionId)
    }

    @Test
    fun writeTokensAreFourBytesAndUnpredictable() {
        val tokens = List(50) { DhtTokens().generate(address, infoHash) }
        assertTrue(tokens.all { it.size == 4 })
        // Two of 50 random 32-bit values are equal once in about 3.5 million runs.
        assertTrue(tokens.map { it.toList() }.toSet().size >= 49)
    }

    @Test
    fun rotatingChangesTheTokenAndKeepsThePreviousOneOnce() {
        val tokens = DhtTokens()
        val first = tokens.generate(address, infoHash)
        assertTrue(tokens.verify(first, address, infoHash))
        assertFalse(tokens.verify(first, byteArrayOf(10, 0, 0, 2), infoHash))
        tokens.rotateSecret()
        assertFalse(first.contentEquals(tokens.generate(address, infoHash)))
        assertTrue(tokens.verify(first, address, infoHash))
        tokens.rotateSecret()
        assertFalse(tokens.verify(first, address, infoHash))
    }

    @Test
    fun handshakePaddingVariesInLength() = runSuspendTest {
        val sizes = List(20) {
            val duplex = FakeDuplex()
            // The peer hangs up after our first write, so only the key and the padding were sent.
            assertFails { Mse.initiate(duplex, infoHash) }
            duplex.written.size
        }
        assertTrue(sizes.all { it in 96..96 + Mse.MAX_PAD })
        assertTrue(sizes.toSet().size > 5)
    }

    @Test
    fun peerAndNodeIdsDoNotRepeat() {
        assertEquals(20, List(20) { generateRandomId() }.toSet().size)
    }
}
