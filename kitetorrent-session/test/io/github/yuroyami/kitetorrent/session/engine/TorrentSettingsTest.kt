package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The test shows that these settings change something. `.github/scripts/settings.py` wants one for each that is supported. */
@Target(AnnotationTarget.FUNCTION)
annotation class Proves(vararg val settings: Int)

/** Each of these runs a torrent with one value of a setting and with another, and it does not do the same. */
class TorrentSettingsTest {
    private val data = ScriptedPeer.data(8 * ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(data)

    private fun <T> with(change: SettingsPack.() -> Unit, block: suspend CoroutineScope.(TorrentSession) -> T): T = runBlocking {
        val results = ArrayList<T>()
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage), SettingsPack().apply(change)) { session ->
            coroutineScope { results += block(session) }
        }
        results.single()
    }

    /** A peer that stays, and has [pieces]. */
    private fun CoroutineScope.peer(session: TorrentSession, n: Int, vararg pieces: Int): FakeDuplex =
        FakeDuplex(waitForMore = true, remoteAddress = "10.0.0.$n:1").also {
            val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(n), Handshake.defaultReserved())
            launch { session.acceptInbound(it, { it.end() }, hello) }
            it.feed(PeerMessage.Bitfield(Bitfield(torrent.numPieces).apply { pieces.forEach(::setBit) }).encode())
        }

    private fun requests(peer: FakeDuplex) = ScriptedPeer.sent(peer).filterIsInstance<PeerMessage.Request>()

    private suspend fun until(done: suspend () -> Boolean) = withTimeout(10_000) { while (!done()) delay(5) }

    /** The piece that a peer is asked for first, if it has all of them and another one has all but the last. */
    private fun firstChoice(threshold: Int): Int = with({ setInt(IntSetting.INITIAL_PICKER_THRESHOLD, threshold); setInt(IntSetting.MAX_OUT_REQUEST_QUEUE, 1) }) { session ->
        session.start()
        val other = peer(session, 1, 0, 1, 2, 3, 4, 5, 6)
        until { session.pieceAvailability().sum() == 7 }
        val seed = peer(session, 2, 0, 1, 2, 3, 4, 5, 6, 7)
        until { session.pieceAvailability().sum() == 15 }
        seed.feed(PeerMessage.Unchoke.encode())
        until { requests(seed).isNotEmpty() }
        other.end()
        seed.end()
        requests(seed).first().piece
    }

    @Test
    @Proves(IntSetting.INITIAL_PICKER_THRESHOLD)
    fun theFirstPiecesAreAnyAndTheOthersTheRarest() {
        assertEquals(setOf(7), List(10) { firstChoice(threshold = 0) }.toSet())
        assertTrue(List(10) { firstChoice(threshold = 4) }.toSet().size > 1)
    }

    /** How often one of two peers with the same one piece is asked for what the other was asked for before. */
    private fun askedTwice(strict: Boolean): Int = with({ setBool(BoolSetting.STRICT_END_GAME_MODE, strict) }) { session ->
        session.start()
        val first = peer(session, 1, 0)
        first.feed(PeerMessage.Unchoke.encode())
        until { requests(first).size == 4 }
        val second = peer(session, 2, 0)
        second.feed(PeerMessage.Unchoke.encode())
        until { session.pieceAvailability()[0] == 2 }
        delay(300)
        first.end()
        second.end()
        requests(second).size
    }

    @Test
    @Proves(BoolSetting.STRICT_END_GAME_MODE)
    fun nothingIsAskedForTwiceWhileOtherPiecesAreUntouched() {
        assertEquals(0, askedTwice(strict = true))
        assertEquals(1, askedTwice(strict = false))
    }

    @Test
    @Proves(IntSetting.MAX_SUGGEST_PIECES)
    fun suggestionsCanBeIgnored() {
        fun followed(most: Int) = (0 until 24).count { n ->
            val suggested = n % torrent.numPieces
            with({ setInt(IntSetting.MAX_SUGGEST_PIECES, most); setInt(IntSetting.MAX_OUT_REQUEST_QUEUE, 1) }) { session ->
                val sent = ScriptedPeer.run(session, PeerMessage.HaveAll, PeerMessage.Suggest(suggested), PeerMessage.Unchoke)
                sent.filterIsInstance<PeerMessage.Request>().first().piece == suggested
            }
        }
        assertEquals(24, followed(most = 16))
        assertTrue(followed(most = 0) < 24)
    }

    /** How many of six peers have their turn within 30 rounds. */
    private fun served(slots: Int, optimisticInterval: Int): Int =
        with({ setInt(IntSetting.UNCHOKE_SLOTS_LIMIT, slots); setInt(IntSetting.OPTIMISTIC_UNCHOKE_INTERVAL, optimisticInterval) }) { session ->
            session.start()
            val peers = List(6) { peer(session, it + 1).also { peer -> peer.feed(PeerMessage.Interested.encode()) } }
            until { session.numPeers() == 6 && session.numUnchoked() == minOf(slots, 6) }
            delay(100) // the last ones may still be about to say that they are interested
            repeat(30) {
                session.runChokeRound()
                assertTrue(session.numUnchoked() <= slots)
            }
            delay(200) // what was sent goes through a queue
            peers.forEach { it.end() }
            peers.count { peer -> ScriptedPeer.sent(peer).any { it == PeerMessage.Unchoke } }
        }

    @Test
    @Proves(IntSetting.UNCHOKE_SLOTS_LIMIT, IntSetting.OPTIMISTIC_UNCHOKE_INTERVAL)
    fun thePeersTakeTurnsAtTheSlots() {
        assertEquals(6, served(slots = 6, optimisticInterval = 1_000_000))
        assertTrue(served(slots = 2, optimisticInterval = 15) > 2)
        assertTrue(served(slots = 2, optimisticInterval = 1_000_000) <= 3) // the first ones, and maybe one that came later
    }

    @Test
    @Proves(BoolSetting.ALLOW_MULTIPLE_CONNECTIONS_PER_IP)
    fun oneAddressGetsOnlyAFewOfThePlaces() {
        fun admitted(allow: Boolean, host: (Int) -> String): Int = with({ setBool(BoolSetting.ALLOW_MULTIPLE_CONNECTIONS_PER_IP, allow) }) { session ->
            session.start()
            val peers = List(8) { n ->
                FakeDuplex(waitForMore = true, remoteAddress = "${host(n)}:${1000 + n}").also {
                    val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(n + 1), Handshake.defaultReserved())
                    launch { session.acceptInbound(it, { it.end() }, hello) }
                    it.feed(PeerMessage.HaveNone.encode())
                }
            }
            delay(300)
            session.numPeers().also { peers.forEach(FakeDuplex::end) }
        }
        assertEquals(3, admitted(allow = false) { "10.0.0.1" })
        assertEquals(3, admitted(allow = false) { "[2001:db8::$it]" })
        assertEquals(8, admitted(allow = false) { "[2001:db8:$it::1]" })
        assertEquals(8, admitted(allow = false) { "127.0.0.1" })
        assertEquals(8, admitted(allow = true) { "10.0.0.1" })
    }

    @Test
    @Proves(IntSetting.INACTIVITY_TIMEOUT)
    fun aPeerWithoutAnyUseMakesRoomInAFullTorrent() {
        fun left(seconds: Int, most: Int) = with({ setInt(IntSetting.INACTIVITY_TIMEOUT, seconds) }) { session ->
            session.updateOptions { it.copy(maxConnections = most) }
            session.start()
            val useful = peer(session, 1, 0)
            val useless = peer(session, 2)
            until { session.numPeers() == 2 }
            delay(3_500)
            useful.end()
            val count = session.numPeers()
            useless.end()
            count
        }
        assertEquals(1, left(seconds = 1, most = 2))
        assertEquals(2, left(seconds = 1, most = 3))
        assertEquals(2, left(seconds = 60, most = 2))
    }

    @Test
    @Proves(IntSetting.UNCHOKE_INTERVAL)
    fun thePeersAreLookedAtEverySoManySeconds() {
        // The slot goes to another peer by itself, if there is a round.
        fun changes(interval: Int) = with({ setInt(IntSetting.UNCHOKE_INTERVAL, interval); setInt(IntSetting.OPTIMISTIC_UNCHOKE_INTERVAL, interval); setInt(IntSetting.UNCHOKE_SLOTS_LIMIT, 1) }) { session ->
            session.start()
            val peers = List(3) { peer(session, it + 1).also { peer -> peer.feed(PeerMessage.Interested.encode()) } }
            delay(4_500)
            peers.forEach { it.end() }
            peers.sumOf { peer -> ScriptedPeer.sent(peer).count { it == PeerMessage.Unchoke } }
        }
        val often = changes(interval = 1)
        val seldom = changes(interval = 60)
        assertTrue(often >= 3 && seldom <= 1, "$often and $seldom")
    }

    @Test
    @Proves(IntSetting.REQUEST_QUEUE_TIME)
    fun aPeerIsAskedForSoManySecondsInAdvance() {
        // With no time at all it is the least that keeps a connection going.
        fun ahead(seconds: Int) = with({ setInt(IntSetting.REQUEST_QUEUE_TIME, seconds) }) { session ->
            session.start()
            val peer = peer(session, 1, 0, 1, 2, 3, 4, 5, 6, 7)
            peer.feed(PeerMessage.Unchoke.encode())
            // as slow as this it does not grow for long
            repeat(12) { n ->
                until { requests(peer).size > n }
                val asked = requests(peer)[n]
                delay(250)
                peer.feed(PeerMessage.Piece(asked.piece, asked.begin, data.copyOfRange(asked.piece * ScriptedPeer.PIECE + asked.begin, asked.piece * ScriptedPeer.PIECE + asked.begin + asked.length)).encode())
            }
            delay(1_500)
            peer.end()
            requests(peer).size - 12
        }
        val least = ahead(seconds = 0)
        val most = ahead(seconds = 60)
        assertTrue(most > least, "$most and $least")
    }

    @Test
    @Proves(IntSetting.URLSEED_WAIT_RETRY)
    fun aWebSeedThatFailedIsLeftAloneForSoLong() {
        fun wait(seconds: Int) = with({ setInt(IntSetting.URLSEED_WAIT_RETRY, seconds) }) { session -> listOf(1, 2, 3, 100_000).map(session::webSeedRetrySecs) }
        assertEquals(listOf<Long>(1, 4, 9, 3600), wait(1))
        assertEquals(listOf<Long>(500, 2000, 3600, 3600), wait(500))
        assertEquals(listOf<Long>(5000, 5000, 5000, 5000), wait(5000))
    }
}
