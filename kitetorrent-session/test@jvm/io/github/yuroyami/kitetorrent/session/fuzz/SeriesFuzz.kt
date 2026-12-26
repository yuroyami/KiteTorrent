package io.github.yuroyami.kitetorrent.session.fuzz

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.dht.DhtMessage
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.extensions.UtPex
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.dht.DhtNode
import io.github.yuroyami.kitetorrent.session.dht.FakeNetwork
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.engine.ScriptedPeer
import io.github.yuroyami.kitetorrent.session.engine.TorrentState
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A series of messages from several senders, for a whole session and a whole DHT node. Each message is a
 * byte that says who sends it, one for its length, and so many bytes. Afterwards everything has to be in bounds.
 */
object SeriesFuzz {
    private const val SENDERS = 3
    private const val MAX_MILLIS = 8_000L

    private fun series(vararg messages: Pair<Int, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        for ((who, bytes) in messages) {
            out.write(who)
            out.write(bytes.size)
            out.write(bytes)
        }
    }.toByteArray()

    private fun messages(data: ByteArray): List<Pair<Int, ByteArray>> = buildList {
        var at = 0
        while (at + 2 <= data.size) {
            val end = minOf(at + 2 + (data[at + 1].toInt() and 0xff), data.size)
            add((data[at].toInt() and 0xff) % SENDERS to data.copyOfRange(at + 2, end))
            at = end
        }
    }

    // --- a torrent ----------------------------------------------------------------------------

    private val content = ScriptedPeer.data(4 * ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(content)

    private fun PeerMessage.body() = encode().let { it.copyOfRange(4, it.size) }
    private val hello = PeerMessage.Extended(0, "d1:md11:ut_metadatai7e6:ut_pexi1eee".encodeToByteArray()).body()

    val session = FuzzTarget(
        "session",
        listOf(
            series(
                0 to PeerMessage.HaveAll.body(), 1 to PeerMessage.HaveNone.body(), 0 to PeerMessage.Unchoke.body(), 1 to PeerMessage.Interested.body(),
                1 to PeerMessage.Request(0, 0, 16384).body(), 1 to PeerMessage.Request(1, 16384, 16384).body(), 1 to PeerMessage.Cancel(1, 16384, 16384).body(),
                0 to PeerMessage.Piece(2, 0, ByteArray(100)).body(), 0 to PeerMessage.Choke.body(), 2 to PeerMessage.Have(3).body(),
            ),
            series(
                0 to hello, 0 to PeerMessage.Extended(ExtensionHandshake.UT_METADATA_ID, UtMetadata.encodeRequest(0)).body(),
                1 to hello, 1 to PeerMessage.Extended(ExtensionHandshake.UT_PEX_ID, UtPex.encode(listOf(UtPex.peerFromIpv4("1.2.3.4", 6881)!!))).body(),
                2 to PeerMessage.Bitfield(Bitfield(4).also { it.setBit(1) }).body(), 2 to PeerMessage.AllowedFast(1).body(), 2 to PeerMessage.Suggest(1).body(),
                2 to PeerMessage.RejectRequest(1, 0, 16384).body(), 2 to PeerMessage.Port(6881).body(), 2 to PeerMessage.NotInterested.body(),
            ),
        ),
    ) { data ->
        val messages = messages(data)
        runBlocking {
            withTimeout(MAX_MILLIS) {
                val disk = InMemoryDiskIo(torrent.storage)
                for (piece in 0..1) disk.write(piece, 0, content.copyOfRange(piece * ScriptedPeer.PIECE, (piece + 1) * ScriptedPeer.PIECE))
                ScriptedPeer.withSession(torrent, disk) { session ->
                    session.recheck()
                    session.start()
                    val peers = List(SENDERS) { FakeDuplex(waitForMore = true, remoteAddress = "10.0.0.${it + 1}:1") }
                    coroutineScope {
                        for ((n, peer) in peers.withIndex()) launch {
                            session.acceptInbound(peer, { peer.end() }, Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(n + 1), Handshake.defaultReserved()))
                        }
                        for ((who, body) in messages) peers[who].feed(ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array())
                        peers.forEach { it.end() }
                    }
                    for ((n, peer) in peers.withIndex()) {
                        val asked = messages.count { it.first == n }
                        val sent = ScriptedPeer.sent(peer)
                        assertTrue(sent.size <= 2 * asked + 100, "${sent.size} messages for $asked")
                        assertTrue(peer.written.size <= 20_000 * (asked + 1), "${peer.written.size} bytes for $asked messages")
                    }
                    assertEquals(0, session.numPeers())
                    assertEquals(TorrentState.DOWNLOADING, session.state)
                    assertTrue(session.numHave() in 2..4)
                    assertTrue(session.saveResumeData().peers.size <= SENDERS * 101)
                }
            }
        }
        true
    }

    // --- the DHT ------------------------------------------------------------------------------

    private fun id(n: Int) = Sha1Hash.of(ByteArray(20) { (n + it * 7).toByte() })
    private val tid = byteArrayOf(1, 2)
    private fun packet(entry: Entry) = Bencode.encode(entry)

    val dhtNode = FuzzTarget(
        "dht-node",
        listOf(
            series(
                0 to packet(DhtMessage.buildPingQuery(tid, id(10))), 1 to packet(DhtMessage.buildFindNodeQuery(tid, id(11), id(5))),
                2 to packet(DhtMessage.buildGetPeersQuery(tid, id(12), id(5))), 0 to packet(DhtMessage.buildNodesResponse(tid, id(10))),
                1 to packet(DhtMessage.buildError(tid, "no")),
            ),
        ),
    ) { data ->
        val messages = messages(data)
        runBlocking {
            withTimeout(MAX_MILLIS) {
                val network = FakeNetwork()
                val scope = CoroutineScope(coroutineContext + SupervisorJob())
                try {
                    val node = DhtNode(network.host(FakeNetwork.address(1)), id(1), scope, ownsSocket = true, answerRate = { 1_000_000 })
                    val senders = List(SENDERS) { network.host(FakeNetwork.address(10 + it)) }
                    node.start()
                    for ((who, bytes) in messages) senders[who].send(bytes, FakeNetwork.address(1), FakeNetwork.PORT)
                    // It handles one after the other, so when somebody new has an answer it is done with all of them.
                    val last = network.host(FakeNetwork.address(200))
                    last.send(packet(DhtMessage.buildPingQuery(tid, id(200))), FakeNetwork.address(1), FakeNetwork.PORT)
                    while (DhtMessage.parse(Bdecode.decode(last.receive().data)) is DhtMessage.Query) { /* it may ask as well */ }
                    val stats = node.stats()
                    assertEquals(0, stats.badDatagrams, "something was thrown")
                    assertTrue(stats.nodes <= SENDERS + 1, "${stats.nodes} nodes")
                    for ((n, sender) in senders.withIndex()) {
                        val sent = messages.filter { it.first == n }
                        val got = generateSequence { sender.inbox.tryReceive().getOrNull() }
                            .filter { DhtMessage.parse(Bdecode.decodeExact(it.data, BdecodeLimits.DATAGRAM).node) !is DhtMessage.Query }.toList()
                        assertTrue(got.size <= sent.size, "${got.size} answers for ${sent.size}")
                        assertTrue(got.all { it.data.size <= 1_500 }, "an answer has to fit into a packet")
                    }
                    node.close()
                } finally {
                    scope.cancel()
                }
            }
        }
        true
    }

    val all: List<FuzzTarget> = listOf(session, dhtNode)
}
