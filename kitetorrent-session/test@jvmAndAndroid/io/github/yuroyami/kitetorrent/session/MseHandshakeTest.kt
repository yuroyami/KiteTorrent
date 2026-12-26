package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.crypto.DhKeyExchange
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.crypto.MseCrypto
import io.github.yuroyami.kitetorrent.crypto.Rc4
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.ScriptedPeer
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.Mse
import io.github.yuroyami.kitetorrent.session.peer.MseByteStream
import io.github.yuroyami.kitetorrent.session.peer.PeerConnection
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import io.github.yuroyami.kitetorrent.settings.EncLevel
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end MSE/PE proof: two peers complete the encrypted handshake over a duplex, then
 * run the *real* BitTorrent handshake and exchange a message over the resulting channel.
 * Because every byte after negotiation is RC4-streamed, a successful BitTorrent handshake
 * (whose pstr must decode to "BitTorrent protocol") is itself proof the two keystreams are
 * correctly derived and aligned. Any drift would corrupt the bytes and fail the decode.
 */
class MseHandshakeTest {

    /** An in-memory connected duplex: `a.write` feeds `b.read` and vice-versa. */
    private class PipeStream(
        private val outCh: Channel<ByteArray>,
        private val inCh: Channel<ByteArray>,
    ) : ByteStream {
        private var buf = ByteArray(0)
        private var pos = 0
        override suspend fun write(bytes: ByteArray) { outCh.send(bytes.copyOf()) }
        override suspend fun readExactly(n: Int): ByteArray {
            while (buf.size - pos < n) {
                val more = inCh.receive()
                buf = buf.copyOfRange(pos, buf.size) + more
                pos = 0
            }
            val out = buf.copyOfRange(pos, pos + n); pos += n; return out
        }
        override val remoteAddress: String = "pipe"
        fun hangUp() { outCh.close() }
    }

    private fun pair(): Pair<ByteStream, ByteStream> {
        val ab = Channel<ByteArray>(Channel.UNLIMITED)
        val ba = Channel<ByteArray>(Channel.UNLIMITED)
        return PipeStream(ab, ba) to PipeStream(ba, ab)
    }

    private fun hash(seed: Int): Sha1Hash = Sha1Hash.of(ByteArray(20) { ((it + seed) and 0xff).toByte() })

    @Test
    fun encryptedHandshakeThenBittorrentHandshakeAndMessage() = runBlocking {
        val (rawA, rawB) = pair()
        val infoHash = hash(7)
        val numPieces = 8

        // negotiate MSE concurrently (initiator dials, receiver accepts)
        val secureA = async { Mse.initiate(rawA, infoHash, SeededRandom(1)) }
        val secureB = async { Mse.accept(rawB, infoHash, SeededRandom(2)) }
        val sa = secureA.await()
        val sb = secureB.await()

        assertTrue(sa is MseByteStream, "initiator must end up on the encrypted transport")
        assertTrue(sb is MseByteStream, "receiver must end up on the encrypted transport")

        // the BitTorrent handshake now runs over the encrypted channel
        val pcA = PeerConnection(sa, infoHash, PeerId.of(hash(100).toByteArray()), numPieces)
        val pcB = PeerConnection(sb, infoHash, PeerId.of(hash(200).toByteArray()), numPieces)
        withTimeout(10_000) {
            val ha = async { pcA.performHandshake() }
            val hb = async { pcB.performHandshake() }
            ha.await(); hb.await()
        }

        // an ordinary message must also survive the RC4 stream end-to-end
        val received = CompletableDeferred<PeerMessage>()
        val loop = launch {
            runCatching { pcB.receiveLoop { msg -> if (!received.isCompleted) received.complete(msg) } }
        }
        pcA.sendInterested()
        val msg = withTimeout(10_000) { received.await() }
        assertTrue(msg is PeerMessage.Interested, "decrypted message must be the Interested we sent")

        loop.cancel()
    }

    // --- settings (#16) -------------------------------------------------------

    /** What each side ends up on, or null where the handshake failed. */
    private suspend fun negotiate(offer: Int, allow: Int, preferRc4: Boolean): Pair<ByteStream?, ByteStream?> = coroutineScope {
        val (rawA, rawB) = pair()
        val b = async {
            // a refusal hangs up, which is what the initiator then sees
            runCatching { Mse.accept(rawB, listOf(hash(7)), SeededRandom(2), allow, preferRc4).first }
                .onFailure { (rawB as PipeStream).hangUp() }.getOrNull()
        }
        val a = async { runCatching { Mse.initiate(rawA, hash(7), SeededRandom(1), offer) }.getOrNull() }
        withTimeout(10_000) { a.await() to b.await() }
    }

    @Test
    fun theAllowedLevelsDecideTheOutcome() = runBlocking {
        val plain = EncLevel.PE_PLAINTEXT
        val rc4 = EncLevel.PE_RC4
        val both = EncLevel.PE_BOTH
        for (prefer in listOf(false, true)) for (offer in listOf(plain, rc4, both)) for (allow in listOf(plain, rc4, both)) {
            val (a, b) = negotiate(offer, allow, prefer)
            val common = offer and allow
            val case = "offer=$offer allow=$allow prefer=$prefer"
            if (common == 0) {
                assertTrue(a == null && b == null, case)
                continue
            }
            val encrypted = common == rc4 || (common == both && prefer)
            assertEquals(encrypted, a is MseByteStream, case)
            assertEquals(encrypted, b is MseByteStream, case)
            assertTrue(a != null && b != null, case)
        }
    }

    /** The initiator of [Mse], except that it sends [payload] inside the handshake as other clients do. */
    private suspend fun initiateWithPayload(raw: ByteStream, key: Sha1Hash, payload: ByteArray): MseByteStream {
        val dh = DhKeyExchange.random(SeededRandom(1))
        raw.write(dh.publicKey)
        val secret = dh.computeSecret(raw.readExactly(DhKeyExchange.KEY_LEN))
        val enc = MseCrypto.rc4(secret, key, outgoing = true)
        val header = MseCrypto.VERIFICATION_CONSTANT + byteArrayOf(0, 0, 0, MseCrypto.CRYPTO_RC4.toByte(), 0, 0, 0, payload.size.toByte())
        raw.write(
            MseCrypto.reqSyncHash(secret).toByteArray() + MseCrypto.obfuscatedStreamKeyHash(secret, key).toByteArray() +
                enc.encrypt(header + payload),
        )
        // skip PadB: the reply starts where 8 bytes decrypt to zeros
        val pattern = Rc4(MseCrypto.keyB(secret, key).toByteArray()).also { it.discard(MseCrypto.RC4_DISCARD) }.process(ByteArray(8))
        var window = raw.readExactly(8)
        while (!window.contentEquals(pattern)) window = window.copyOfRange(1, 8) + raw.readExactly(1)
        enc.decrypt(window)
        enc.decrypt(raw.readExactly(6)) // crypto_select, no PadD
        return MseByteStream(raw, enc)
    }

    @Test
    fun aHandshakeInsideTheInitialPayloadIsHandedOn() = runBlocking {
        val (rawA, rawB) = pair()
        val hello = Handshake.encode(hash(7), PeerId.of(hash(100).toByteArray()))
        val a = async { initiateWithPayload(rawA, hash(7), hello) }
        val (b, key) = withTimeout(10_000) { Mse.accept(rawB, listOf(hash(3), hash(7)), SeededRandom(2)) }
        assertEquals(hash(7), key)
        assertContentEquals(hello, b.readExactly(hello.size))
        // and the stream goes on, aligned, in both directions
        val stream = withTimeout(10_000) { a.await() }
        stream.write(byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(1, 2, 3), b.readExactly(3))
        b.write(byteArrayOf(4, 5))
        assertContentEquals(byteArrayOf(4, 5), stream.readExactly(2))
    }

    @Test
    fun theEngineTiesTheHandshakeToTheKey() = liveTest { network, workers ->
        val torrents = listOf(100_000, 200_000).map { ScriptedPeer.v1(ScriptedPeer.data(it)) }
        val (keyed, other) = torrents.map { it.wireInfoHash() }
        val engine = KiteTorrentEngine(workers, listenPort = 0)
        try {
            engine.start()
            for (t in torrents) engine.addTorrent(t, InMemoryDiskIo(t.storage))
            suspend fun answered(named: Sha1Hash): Boolean {
                val conn = network.connectTcp("127.0.0.1", engine.boundListenPort)
                try {
                    val stream = initiateWithPayload(conn.asByteStream(), keyed, Handshake.encode(named, PeerId.of(hash(100).toByteArray())))
                    return withTimeout(10_000) {
                        runCatching { Handshake.decode(stream.readExactly(Handshake.LENGTH))?.infoHash == named }
                            .getOrDefault(false)
                    }
                } finally {
                    conn.close()
                }
            }
            assertTrue(answered(keyed))
            assertFalse(answered(other), "the key selected another torrent")
        } finally {
            engine.close()
        }
    }

    @Test
    fun theEngineFindsAHybridTorrentByBothHashes() = liveTest { network, workers ->
        val data = ByteArray(10_000) { (it % 251).toByte() }
        val creator = CreateTorrent.Builder("one", 16 * 1024).addFile("a", data.size.toLong()).build(TorrentFormat.HYBRID)
        creator.setFileV2Leaves(0, listOf(Hasher256.hash(data, 0, data.size)))
        creator.setHash(0, Hasher.hash(data, 0, data.size))
        val torrent = TorrentInfo.parse(creator.generateBuffer())
        val engine = KiteTorrentEngine(workers, listenPort = 0)
        try {
            engine.start()
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            val hashes = listOf(torrent.infoHashV1!!, torrent.infoHashV2!!.truncated())
            for (named in hashes) for (key in hashes + null) {
                val conn = network.connectTcp("127.0.0.1", engine.boundListenPort)
                val hello = Handshake.encode(named, PeerId.of(hash(100).toByteArray()))
                val stream = if (key != null) initiateWithPayload(conn.asByteStream(), key, hello) else conn.asByteStream().also { it.write(hello) }
                assertEquals(named, withTimeout(10_000) { Handshake.decode(stream.readExactly(Handshake.LENGTH)) }?.infoHash, "key $key")
                conn.close()
            }
        } finally {
            engine.close()
        }
    }
}
