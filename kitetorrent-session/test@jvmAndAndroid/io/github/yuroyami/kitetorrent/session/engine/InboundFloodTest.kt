package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.settings.IntSetting
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Socket
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Connections that cost their sender nothing must not cost us much. */
class InboundFloodTest {
    private val torrent = testTorrent(ScriptedPeer.data(100_000))

    /** How long until the other side hangs up. Whatever it sends is ignored. */
    private fun Socket.waitForEnd(timeoutMs: Int): Long {
        val start = System.nanoTime()
        soTimeout = timeoutMs
        try {
            while (getInputStream().read() >= 0) continue
        } catch (_: SocketException) {
        }
        return (System.nanoTime() - start) / 1_000_000
    }

    @Test
    @Proves(IntSetting.HANDSHAKE_TIMEOUT)
    fun silentConnectionsAreFewAndShort() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.HANDSHAKE_TIMEOUT, 2) })
        engine.start()
        engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        val sockets = List(100) { Socket("127.0.0.1", engine.boundListenPort) }
        until("the gate to fill") { engine.inboundGate.size == 8 }
        fun jobs(of: kotlinx.coroutines.Job): Int = of.children.sumOf { 1 + jobs(it) }
        assertTrue(jobs(scope.coroutineContext.job) < 60, "jobs: ${jobs(scope.coroutineContext.job)}")
        for (socket in sockets) socket.waitForEnd(5_000)
        assertEquals(0, engine.inboundGate.size)
        // a peer that behaves gets in again
        Socket("127.0.0.1", engine.boundListenPort).use { good ->
            good.getOutputStream().write(Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(4), Handshake.defaultReserved()).encode())
            until("the good peer") { engine.torrents().single().numPeers() == 1 }
            until("it to leave the gate, right after that") { engine.inboundGate.size == 0 }
        }
        sockets.forEach { it.close() }
        engine.close()
    }

    @Test
    fun drippingAHandshakeDoesNotBuyTime() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.HANDSHAKE_TIMEOUT, 1) })
        engine.start()
        engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(4), Handshake.defaultReserved()).encode()
        Socket("127.0.0.1", engine.boundListenPort).use { slow ->
            val start = System.nanoTime()
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching { for (b in hello) { slow.getOutputStream().write(b.toInt()); Thread.sleep(100) } }
            }
            slow.waitForEnd(5_000)
            assertTrue(System.nanoTime() - start < 4_000_000_000)
        }
        engine.close()
    }

    @Test
    fun aFrameThatNeverEndsEndsTheConnection() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.PEER_TIMEOUT, 1) })
        engine.start()
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        Socket("127.0.0.1", engine.boundListenPort).use { peer ->
            val out = peer.getOutputStream()
            out.write(Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(4), Handshake.defaultReserved()).encode())
            until("the peer") { session.numPeers() == 1 }
            out.write(PeerMessage.Piece(0, 0, ByteArray(16384)).encode(), 0, 100)
            until("its end") { session.numPeers() == 0 }
        }
        engine.close()
    }

    /** On a Mac, each of them makes the accept fail. */
    @Test
    fun callersThatHangUpAtOnceDoNotKeepOthersOut() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        repeat(20) { Socket("127.0.0.1", engine.boundListenPort).run { setSoLinger(true, 0); close() } }
        // While the others are still in the gate it is turned away, so it calls again.
        until("the good peer", timeoutMs = 10_000) {
            Socket("127.0.0.1", engine.boundListenPort).use { good ->
                val _ = runCatching { good.getOutputStream().write(Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(4), Handshake.defaultReserved()).encode()) }
                withTimeoutOrNull(1_000) { while (session.numPeers() == 0) delay(10) } != null
            }
        }
        engine.close()
    }

    @Test
    fun theGateCountsHosts() {
        val gate = InboundGate(limit = 3, limitPerHost = 2)
        val first = assertNotNull(gate.enter("a"))
        assertNotNull(gate.enter("a"))
        assertNull(gate.enter("a"))
        assertNotNull(gate.enter("b"))
        assertNull(gate.enter("c"))
        first.leave()
        first.leave()
        assertEquals(2, gate.size)
        assertNotNull(gate.enter("c"))
    }

    @Test
    fun anEncryptedConnectionFindsItsTorrentAmongMany() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val wanted = List(50) { testTorrent(ScriptedPeer.data(1000 + it)) }.onEach { engine.addTorrent(it, InMemoryDiskIo(it.storage)) }.last()
        val other = KiteTorrentEngine(
            scope, listenPort = 0,
            settings = localSettings { setInt(IntSetting.OUT_ENC_POLICY, io.github.yuroyami.kitetorrent.settings.EncPolicy.PE_FORCED) },
        )
        other.start()
        val session = other.addTorrent(wanted, InMemoryDiskIo(wanted.storage))
        session.connect(listOf(io.github.yuroyami.kitetorrent.HostPort("127.0.0.1", engine.boundListenPort)))
        until("the encrypted connection") { session.numPeers() == 1 }
        delay(50)
        other.close()
        engine.close()
    }
}
