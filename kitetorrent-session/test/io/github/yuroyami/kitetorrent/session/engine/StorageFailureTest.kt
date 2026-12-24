package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.TorrentErrorAlert
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.MissingDataException
import io.github.yuroyami.kitetorrent.session.disk.PieceHashes
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A disk that fails stops the torrent. It must not turn into an endless download. */
class StorageFailureTest {

    private class BadDisk(private val inner: DiskIo) : DiskIo by inner {
        var writes = 0
        var onWrite: Exception? = null
        var onHash: Exception? = null

        override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
            writes++
            onWrite?.let { throw it }
            inner.write(piece, offset, data)
        }

        override suspend fun hashPiece(piece: Int): PieceHashes {
            onHash?.let { throw it }
            return inner.hashPiece(piece)
        }
    }

    private val data = ScriptedPeer.data(ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(data)
    private val blocks = ScriptedPeer.PIECE / (16 * 1024)

    /** Connect a seed that answers every request, and stay until [done]. */
    private suspend fun download(session: TorrentSession, done: suspend () -> Boolean) = coroutineScope {
        val duplex = FakeDuplex(waitForMore = true)
        val hello = Handshake.of(session.torrent.wireInfoHash(), ScriptedPeer.peerId(9), Handshake.defaultReserved())
        val peer = launch { session.acceptInbound(duplex, { duplex.end() }, hello) }
        duplex.feed(PeerMessage.HaveAll.encode())
        duplex.feed(PeerMessage.Unchoke.encode())
        var answered = 0
        withTimeout(10_000) {
            while (!done()) {
                val requests = ScriptedPeer.sent(duplex).filterIsInstance<PeerMessage.Request>()
                for (r in requests.drop(answered)) {
                    val at = r.piece * ScriptedPeer.PIECE + r.begin
                    duplex.feed(PeerMessage.Piece(r.piece, r.begin, data.copyOfRange(at, at + r.length)).encode())
                }
                answered = requests.size
                delay(5)
            }
        }
        delay(100) // a loop would show itself now
        duplex.end()
        peer.join()
    }

    private fun failing(setUp: BadDisk.() -> Unit, expectedWrites: Int, expectedAlerts: Int = 1) = runBlocking {
        val disk = BadDisk(InMemoryDiskIo(torrent.storage)).apply(setUp)
        val alerts = ArrayList<Alert>()
        ScriptedPeer.withSession(torrent, disk) { session ->
            session.onAlert = { alerts.add(it) }
            download(session) { session.state == TorrentState.PAUSED }
            assertNotNull(session.storageError)
            assertEquals(expectedWrites, disk.writes)
            assertEquals(expectedAlerts, alerts.count { it is TorrentErrorAlert })
            assertEquals(0, session.numHave())

            // the disk is back
            disk.onWrite = null
            disk.onHash = null
            session.resume()
            assertNull(session.storageError)
            download(session) { session.isSeeding() }
            assertTrue(session.isSeeding())
        }
    }

    @Test
    fun aFailedWriteStopsTheTorrent() = failing({ onWrite = IllegalStateException("disk full") }, expectedWrites = 1)

    @Test
    fun aFailedReadStopsTheTorrent() = failing({ onHash = IllegalStateException("device gone") }, expectedWrites = blocks)

    @Test
    fun aPieceThatKeepsVanishingIsDownloadedTwice() =
        failing({ onHash = MissingDataException("cut short") }, expectedWrites = 2 * blocks, expectedAlerts = 2)
}
