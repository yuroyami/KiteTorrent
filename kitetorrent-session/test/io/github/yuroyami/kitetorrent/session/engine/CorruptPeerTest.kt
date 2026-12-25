package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.HashFailedAlert
import io.github.yuroyami.kitetorrent.alert.PeerBanAlert
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Corrupt data is held against the host that sent it, connected or not. */
class CorruptPeerTest {

    private val data = ScriptedPeer.data(16 * ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(data)

    private fun good(r: PeerMessage.Request) = (r.piece * ScriptedPeer.PIECE + r.begin).let { data.copyOfRange(it, it + r.length) }

    @Test
    fun hangingUpDoesNotWashOffTheBlame() = runBlocking {
        val alerts = ArrayList<Alert>()
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            session.links = EngineLinks(onAlert = { alerts.add(it) })
            fun failures() = alerts.count { it is HashFailedAlert }

            // Three pieces, and in each of them one corrupt block from the same host.
            repeat(TorrentSession.MAX_HASH_FAILS_BEFORE_BAN) { round ->
                var sent = 0
                ScriptedPeer.seed(session, "10.0.0.1:${4000 + round}", done = { sent > 0 && settled() }) { r ->
                    if (sent++ == 0) ByteArray(r.length) { 1 } else null
                }
                // A good peer finishes the piece, which is then found to be wrong.
                ScriptedPeer.seed(session, "10.0.1.$round:5000", done = { failures() > round }, answer = ::good)
            }
            // Once the pieces are right, it shows whose blocks were not.
            ScriptedPeer.seed(session, "10.0.2.1:5000", done = { session.isSeeding() }, answer = ::good)
            val banned = alerts.filterIsInstance<PeerBanAlert>()
            assertEquals(1, banned.size, "only the host that sent the wrong blocks is banned: $banned")
            assertTrue("10.0.0.1" in banned.single().message(), banned.single().message())

            // It cannot come back, not even written as IPv6 and from a new port.
            for (address in listOf("10.0.0.1:9999", "/[::ffff:10.0.0.1]:9999")) {
                val duplex = FakeDuplex(waitForMore = true, remoteAddress = address)
                withTimeout(5_000) { session.acceptInbound(duplex, { duplex.end() }, hello(7)) }
                assertEquals(0, session.numPeers(), address)
            }
            assertEquals(TorrentSession.MAX_HASH_FAILS_BEFORE_BAN, failures())
        }
    }

    @Test
    fun blocksAskedOfAPeerThatLeftAreAskedAgain() = runBlocking {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            var asked = 0
            ScriptedPeer.seed(session, "10.0.0.1:4000", done = { asked > 1 }) { asked++; null }
            // With nothing left over from the first peer, one good peer gets the whole piece.
            ScriptedPeer.seed(session, "10.0.0.2:4000", done = { session.isSeeding() }, answer = ::good)
        }
    }

    /** Give the session time to store what it was just sent. */
    private suspend fun settled(): Boolean { delay(50); return true }

    private fun hello(id: Int) = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(id), Handshake.defaultReserved())
}
