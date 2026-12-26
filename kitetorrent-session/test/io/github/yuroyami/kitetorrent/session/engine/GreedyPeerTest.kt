package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.extensions.UtPex
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.PieceHashes
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One peer gets its share of what a torrent has to give, and no more. */
class GreedyPeerTest {
    private val data = ScriptedPeer.data(4 * ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(data)

    private suspend fun until(done: suspend () -> Boolean) = withTimeout(10_000) { while (!done()) delay(5) }

    /** A peer that stays connected until its stream ends. */
    private fun CoroutineScope.peer(session: TorrentSession, address: String): FakeDuplex =
        FakeDuplex(waitForMore = true, remoteAddress = address).also {
            val id = ScriptedPeer.peerId(address.hashCode())
            launch { session.acceptInbound(it, { it.end() }, Handshake.of(torrent.wireInfoHash(), id, Handshake.defaultReserved())) }
        }

    /** The peers 1.[from].x.1 with x in [hosts], in as many messages as BEP 11 needs. */
    private fun gossip(from: Int, hosts: IntRange): List<PeerMessage> = hosts.chunked(50).map { some ->
        val peers = some.map { UtPex.peerFromIpv4("1.$from.$it.1", 6881)!! }
        PeerMessage.Extended(ExtensionHandshake.UT_PEX_ID, UtPex.encode(peers))
    }

    private suspend fun waiting(session: TorrentSession) = session.saveResumeData().peers.map { it.address.toString() }

    @Test
    fun onePeerCannotFillTheListOfPeersToCall() = runBlocking {
        // With both connections taken, nobody is called and all of them wait.
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage), connections = ConnectionBudget(2)) { session ->
            coroutineScope {
                session.start()
                val a = peer(session, "10.0.0.1:1")
                val b = peer(session, "10.0.0.2:1")
                until { session.numPeers() == 2 }
                gossip(1, 1..250).forEach { a.feed(it.encode()) }
                gossip(2, 1..20).forEach { b.feed(it.encode()) }
                until { waiting(session).count { it.startsWith("1.2.") } == 20 }
                assertEquals(100, waiting(session).count { it.startsWith("1.1.") })
                a.end()
                b.end()
            }
        }
    }

    @Test
    fun whatPeersNameGivesWayToWhatATrackerNames() = runBlocking {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage), connections = ConnectionBudget(1)) { session ->
            coroutineScope {
                session.start()
                val a = peer(session, "10.0.0.1:1")
                until { session.numPeers() == 1 }
                val named = { net: Int, count: Int -> (0 until count).map { HostPort("$net.0.${it / 200}.${it % 200 + 1}", 6881) } }
                session.connectDiscovered(named(2, 150))
                gossip(1, 1..100).forEach { a.feed(it.encode()) }
                until { waiting(session).any { it.startsWith("1.1.") } }
                session.connectDiscovered(named(3, 850)) // as many as fit without the gossip
                assertEquals(150, waiting(session).count { it.startsWith("2.") })
                assertTrue(waiting(session).none { it.startsWith("1.1.") })
                a.end()
            }
        }
    }

    @Test
    fun metadataCountsAgainstTheUploadLimit() = runBlocking {
        coroutineScope {
            val limiter = RateLimiter(this).also { it.setUploadLimit(1) }
            ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage), limiter = limiter) { session ->
                coroutineScope {
                    session.start()
                    val a = peer(session, "10.0.0.1:1")
                    a.feed(PeerMessage.Extended(0, "d1:md11:ut_metadatai7eee".encodeToByteArray()).encode())
                    a.feed(PeerMessage.Extended(ExtensionHandshake.UT_METADATA_ID, UtMetadata.encodeRequest(0)).encode())
                    a.feed(PeerMessage.Interested.encode())
                    fun answers() = ScriptedPeer.sent(a).filterIsInstance<PeerMessage.Extended>().drop(1)
                    until { PeerMessage.Unchoke in ScriptedPeer.sent(a) } // what comes after it does not wait
                    until { limiter.waiting().first == 1 }
                    assertEquals(emptyList(), answers())
                    limiter.close()
                    until { answers().size == 1 }
                    a.end()
                }
            }
        }
    }

    @Test
    fun theHashesOfAPieceAreNotReadAgainAndAgain() = runBlocking {
        val v2 = ScriptedPeer.v2(data)
        val root = checkNotNull(v2.files[0].piecesRoot).toByteArray()
        var reads = 0
        val memory = InMemoryDiskIo(v2.storage)
        ScriptedPeer.fill(memory, v2, data)
        val disk = object : DiskIo by memory {
            override suspend fun hashPiece(piece: Int): PieceHashes = memory.hashPiece(piece).also { reads++ }
        }
        ScriptedPeer.withSession(v2, disk) { session ->
            session.start()
            assertTrue(session.isSeeding())
            reads = 0
            val ask = Array<PeerMessage>(50) { PeerMessage.HashRequest(root, 0, 0, 4, 3) }
            val answer = ScriptedPeer.run(session, PeerMessage.Interested, *ask)
            assertEquals(50, answer.count { it is PeerMessage.Hashes })
            assertEquals(1, reads)
        }
    }

    @Test
    fun aPeerThatGossipsTooOftenIsDisconnected() = runBlocking {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            val message = PeerMessage.Extended(ExtensionHandshake.UT_PEX_ID, UtPex.encode(emptyList()))
            suspend fun isStillHeard(times: Int) =
                PeerMessage.Unchoke in ScriptedPeer.run(session, *Array(times) { message }, PeerMessage.Interested)
            assertTrue(isStillHeard(6))
            assertTrue(!isStillHeard(7))
        }
    }
}
