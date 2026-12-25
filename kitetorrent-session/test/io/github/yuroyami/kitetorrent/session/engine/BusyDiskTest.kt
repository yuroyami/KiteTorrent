package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.PeerErrorAlert
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A slow disk delays the blocks of a peer, and none of its other messages (#48). */
class BusyDiskTest {
    private class SlowDisk(private val inner: DiskIo) : DiskIo by inner {
        var gate = CompletableDeferred(Unit)
        var inside = 0
        var most = 0
        private suspend fun <T> wait(block: suspend () -> T): T {
            most = maxOf(most, ++inside)
            try {
                gate.await()
                return block()
            } finally {
                inside--
            }
        }
        override suspend fun read(piece: Int, offset: Int, length: Int) = wait { inner.read(piece, offset, length) }
        override suspend fun write(piece: Int, offset: Int, data: ByteArray) = wait { inner.write(piece, offset, data) }
    }

    private val block = 16 * 1024
    private val data = ScriptedPeer.data(4 * ScriptedPeer.PIECE)

    private suspend fun until(done: suspend () -> Boolean) = withTimeout(10_000) { while (!done()) delay(5) }

    private suspend fun connected(
        have: Int,
        settings: SettingsPack = SettingsPack(),
        body: suspend (TorrentSession, SlowDisk, FakeDuplex, List<Alert>) -> Unit,
    ) {
        val torrent = ScriptedPeer.v1(data)
        val disk = SlowDisk(InMemoryDiskIo(torrent.storage))
        for (p in 0 until have) disk.write(p, 0, data.copyOfRange(p * ScriptedPeer.PIECE, (p + 1) * ScriptedPeer.PIECE))
        ScriptedPeer.withSession(torrent, disk, settings) { session ->
            val alerts = ArrayList<Alert>()
            session.links = EngineLinks(onAlert = { alerts += it })
            session.start()
            disk.gate = CompletableDeferred()
            disk.most = 0
            val duplex = FakeDuplex(waitForMore = true)
            val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(9), Handshake.defaultReserved())
            coroutineScope {
                launch { session.acceptInbound(duplex, { duplex.end() }, hello) }
                try {
                    body(session, disk, duplex, alerts)
                } finally {
                    disk.gate.complete(Unit)
                    duplex.end()
                }
            }
        }
    }

    @Test
    fun otherMessagesDoNotWaitForTheDisk() = runBlocking {
        connected(have = 2) { session, disk, peer, _ ->
            fun sent() = ScriptedPeer.sent(peer)
            until { peer.written.size > Handshake.LENGTH }
            peer.feed(PeerMessage.Bitfield(Bitfield(4).also { it.setBit(2) }).encode())
            peer.feed(PeerMessage.Interested.encode())
            peer.feed(PeerMessage.Unchoke.encode())
            until { sent().filterIsInstance<PeerMessage.Request>().size == 4 }

            for (n in 0 until 8) peer.feed(PeerMessage.Request(n / 4, n % 4 * block, block).encode())
            until { disk.inside == 1 }
            for (n in 0 until 4) {
                val at = 2 * ScriptedPeer.PIECE + n * block
                peer.feed(PeerMessage.Piece(2, n * block, data.copyOfRange(at, at + block)).encode())
            }
            peer.feed(PeerMessage.Cancel(0, block, block).encode()) // waits in the queue
            peer.feed(PeerMessage.Cancel(0, 0, block).encode()) // is being read
            peer.feed(PeerMessage.Have(3).encode())
            // Both show that the messages behind the blocks are handled while the disk stands still.
            until { PeerMessage.RejectRequest(0, block, block) in sent() }
            until { session.pieceAvailability()[3] == 1 }
            assertTrue(sent().none { it is PeerMessage.Piece })
            assertEquals(2, disk.most, "one block being read and one being written")

            disk.gate.complete(Unit)
            until { session.numHave() == 3 && sent().count { it is PeerMessage.Piece } == 6 }
            until { PeerMessage.RejectRequest(0, 0, block) in sent() }
            val served = sent().filterIsInstance<PeerMessage.Piece>()
            assertEquals(listOf(0 to 2, 0 to 3) + (0 until 4).map { 1 to it }, served.map { it.piece to it.begin / block })
            for (p in served) {
                val at = p.piece * ScriptedPeer.PIECE + p.begin
                assertContentEquals(data.copyOfRange(at, at + block), p.block)
            }
            assertEquals(2, disk.most)
        }
    }

    @Test
    @Proves(IntSetting.MAX_ALLOWED_IN_REQUEST_QUEUE)
    fun aFloodOfRequestsIsSeenWhileTheDiskIsBusy() = runBlocking {
        val settings = SettingsPack().also { it.setInt(IntSetting.MAX_ALLOWED_IN_REQUEST_QUEUE, 10) }
        connected(have = 1, settings) { session, disk, peer, alerts ->
            peer.feed(PeerMessage.Interested.encode())
            // one is being read, ten wait, and ten more are refused
            repeat(21) {
                peer.feed(PeerMessage.Request(0, it % 4 * block, block).encode())
                until { disk.inside == 1 } // the first one is out of the queue
            }
            until { ScriptedPeer.sent(peer).count { it is PeerMessage.RejectRequest } == 10 }
            delay(50)
            assertEquals(1, session.numPeers())
            peer.feed(PeerMessage.Request(0, 0, block).encode())
            until { alerts.any { it is PeerErrorAlert && "flood" in it.errorMessage } }
            disk.gate.complete(Unit)
            until { session.numPeers() == 0 }
        }
    }

    @Test
    fun chokingAPeerRefusesWhatItWaitsFor() = runBlocking {
        connected(have = 1) { session, disk, peer, _ ->
            peer.feed(PeerMessage.Interested.encode())
            repeat(3) { peer.feed(PeerMessage.Request(0, it * block, block).encode()) }
            until { disk.inside == 1 }
            delay(50)
            session.updateOptions { it.copy(maxUploads = 0) }
            session.runChokeRound()
            assertEquals(0, session.numUnchoked())
            disk.gate.complete(Unit)
            until { ScriptedPeer.sent(peer).count { it is PeerMessage.RejectRequest } == 3 }
            assertTrue(ScriptedPeer.sent(peer).none { it is PeerMessage.Piece })
        }
    }
}
