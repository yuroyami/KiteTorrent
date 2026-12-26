package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which pieces a super-seed tells its peers about. */
class SuperSeedOfferTest {
    private val pieces = 4
    private val data = ScriptedPeer.data(pieces * ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(data)

    private suspend fun until(done: suspend () -> Boolean) = withTimeout(20_000) { while (!done()) delay(5) }

    private fun superSeed(block: suspend CoroutineScope.(TorrentSession) -> Unit) = runBlocking {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            ScriptedPeer.fill(session.disk, torrent, data)
            session.start()
            session.updateOptions { it.copy(superSeeding = true) }
            coroutineScope { block(session) }
        }
    }

    private fun CoroutineScope.peer(session: TorrentSession, n: Int, vararg has: Int): FakeDuplex =
        FakeDuplex(waitForMore = true, remoteAddress = "10.0.0.$n:1").also {
            launch { session.acceptInbound(it, { it.end() }, Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(n), Handshake.defaultReserved())) }
            it.feed(PeerMessage.Bitfield(Bitfield(pieces).apply { has.forEach(::setBit) }).encode())
            it.feed(PeerMessage.Interested.encode())
        }

    private fun offers(peer: FakeDuplex) = ScriptedPeer.sent(peer).filterIsInstance<PeerMessage.Have>().map { it.piece }

    @Test
    fun aPeerThatHasNearlyEverythingIsOfferedTheRest() = repeat(5) { missing ->
        superSeed { session ->
            val peer = peer(session, 1, *(0 until pieces).filter { it != missing % pieces }.toIntArray())
            until { missing % pieces in offers(peer) }
            peer.end()
        }
    }

    @Test
    fun aPieceIsNotKeptFromEveryoneByAPeerThatDoesNotTakeIt() = superSeed { session ->
        val idle = List(pieces) { peer(session, it + 1) }
        until { idle.all { offers(it).size == 1 } }
        assertEquals(pieces, idle.flatMap(::offers).toSet().size, "each piece goes to one peer first")
        val eager = peer(session, 9)
        for (n in 1..pieces) {
            until { offers(eager).size == n }
            eager.feed(PeerMessage.Have(offers(eager).last()).encode())
        }
        assertEquals((0 until pieces).toSet(), offers(eager).toSet())
        (idle + eager).forEach(FakeDuplex::end)
    }

    @Test
    fun everyoneHearsOfAllPiecesWhenItIsOver() = superSeed { session ->
        val peer = peer(session, 1, 2)
        until { offers(peer).any { it != 2 } }
        delay(100)
        session.updateOptions { it.copy(superSeeding = false) }
        until { offers(peer).toSet().containsAll(setOf(0, 1, 3)) }
        peer.end()
        assertEquals(offers(peer).toSet().size, offers(peer).size, "none of them twice")
    }
}
