package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UploadSlotsTest {
    /** Six peers that all want something, over 30 choke rounds. Gives the peers that had their turn. */
    private fun rounds(slots: Int): Int = runBlocking {
        val torrent = ScriptedPeer.v1(ScriptedPeer.data(ScriptedPeer.PIECE))
        var served = 0
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            coroutineScope {
                session.updateOptions { it.copy(maxUploads = slots) }
                session.start()
                val peers = List(6) { n ->
                    FakeDuplex(waitForMore = true, remoteAddress = "10.0.0.$n:1").also {
                        val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(n + 1), Handshake.defaultReserved())
                        launch { session.acceptInbound(it, { it.end() }, hello) }
                        it.feed(PeerMessage.Interested.encode())
                    }
                }
                val expected = if (slots < 0) 6 else slots
                withTimeout(10_000) { while (session.numPeers() < 6 || session.numUnchoked() < expected) delay(5) }
                delay(50) // the last ones may still be about to say that they are interested
                repeat(30) {
                    session.runChokeRound()
                    assertEquals(expected, session.numUnchoked(), "round $it")
                }
                delay(200) // what was sent goes through a queue
                served = peers.count { peer -> ScriptedPeer.sent(peer).any { it == PeerMessage.Unchoke } }
                peers.forEach { it.end() }
            }
        }
        served
    }

    @Test
    fun neverMorePeersThanSlots() {
        assertEquals(0, rounds(0))
        assertTrue(rounds(1) > 1, "the single slot goes around too")
        assertTrue(rounds(4) > 4)
        assertEquals(6, rounds(6))
        assertEquals(6, rounds(-1))
    }
}
