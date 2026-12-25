package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.UtpStream
import io.github.yuroyami.kitetorrent.session.net.bindTcp
import io.github.yuroyami.kitetorrent.session.net.bindUdp
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.Mse
import io.github.yuroyami.kitetorrent.session.peer.PeerConnection
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Many coroutines talk to one peer, over every transport, and each message arrives in one piece (#92). */
class ConcurrentWritersTest {
    private val infoHash = Sha1Hash.of(ByteArray(20) { 5 })
    private val pieces = 64
    private val rounds = 40

    /** Writes in small bits and lets others run in between, as a socket with a full buffer does. */
    private class Choppy(private val inner: ByteStream) : ByteStream by inner {
        override suspend fun write(bytes: ByteArray) {
            for (at in bytes.indices step 1000) {
                inner.write(bytes.copyOfRange(at, minOf(bytes.size, at + 1000)))
                yield()
            }
        }
    }

    private fun block(n: Int) = ByteArray(5_000) { (it * 7 + n).toByte() }

    private suspend fun talk(near: ByteStream, far: ByteStream, withWriter: Boolean) = coroutineScope {
        val a = PeerConnection(Choppy(near), infoHash, PeerId.of(ByteArray(20) { 1 }), pieces)
        val b = PeerConnection(far, infoHash, PeerId.of(ByteArray(20) { 2 }), pieces)
        val answer = async { b.performHandshake() }
        a.performHandshake()
        answer.await()
        val total = 5 * rounds
        val got = ArrayList<PeerMessage>()
        val reader = launch {
            runCatching {
                b.receiveLoop {
                    got += it
                    if (got.size == total) throw IllegalStateException("done")
                }
            }
        }
        suspend fun send() = coroutineScope {
            listOf<suspend (Int) -> Unit>(
                { a.sendHave(it) },
                { a.sendRequest(it, 0, 16384) },
                { a.sendPiece(it, 0, block(it)) },
                { a.sendExtended(3, block(it)) },
                { a.sendKeepAlive() },
            ).map { say -> launch(Dispatchers.Default) { for (n in 0 until rounds) say(n) } }.joinAll()
        }
        if (withWriter) a.withWriter { send(); a.flush() } else send()
        reader.join()

        val order = (0 until rounds).toList()
        assertEquals(order, got.filterIsInstance<PeerMessage.Have>().map { it.piece })
        assertEquals(order, got.filterIsInstance<PeerMessage.Request>().map { it.piece })
        val blocks = got.filterIsInstance<PeerMessage.Piece>()
        assertEquals(order, blocks.map { it.piece })
        for (p in blocks) assertContentEquals(block(p.piece), p.block)
        val extended = got.filterIsInstance<PeerMessage.Extended>()
        assertEquals(rounds, extended.size)
        extended.forEachIndexed { n, m -> assertContentEquals(block(n), m.payload) }
        assertEquals(rounds, got.count { it == PeerMessage.KeepAlive })
    }

    private fun everyWay(connect: suspend (NetworkRuntime, CoroutineScope) -> Pair<ByteStream, ByteStream>) = runBlocking {
        for (encrypted in listOf(false, true)) for (withWriter in listOf(false, true)) {
            val workers = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val network = NetworkRuntime(workers.coroutineContext)
            try {
                withTimeout(30_000) {
                    var (near, far) = connect(network, workers)
                    if (encrypted) {
                        val raw = far
                        val accepted = workers.async { Mse.accept(raw, infoHash) }
                        near = Mse.initiate(near, infoHash, allowedEncLevel = Mse.ALLOW_RC4)
                        far = accepted.await()
                    }
                    talk(near, far, withWriter)
                }
            } finally {
                workers.cancel()
                network.close()
            }
        }
    }

    @Test
    fun overTcp() = everyWay { network, workers ->
        val server = network.bindTcp(0, "127.0.0.1")
        val far = workers.async { server.accept() }
        network.connectTcp("127.0.0.1", server.localPort).asByteStream() to far.await().asByteStream()
    }

    @Test
    fun overUtp() = everyWay { network, workers ->
        val a = UtpSocketManager(network.bindUdp(0, "127.0.0.1"), workers)
        val b = UtpSocketManager(network.bindUdp(0, "127.0.0.1"), workers)
        val far = CompletableDeferred<UtpStream>()
        b.onIncomingConnection = { far.complete(it) }
        a.start()
        b.start()
        a.connect("127.0.0.1", b.localPort) to far.await()
    }
}
