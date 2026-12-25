package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.FileErrorAlert
import io.github.yuroyami.kitetorrent.alert.TorrentErrorAlert
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.MissingDataException
import io.github.yuroyami.kitetorrent.session.disk.PieceHashes
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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

    /** Download from a good seed until [done], then wait a moment: a loop would show itself. */
    private suspend fun download(session: TorrentSession, done: suspend () -> Boolean) =
        ScriptedPeer.seed(session, done = { done().also { if (it) delay(100) } }) { r ->
            val at = r.piece * ScriptedPeer.PIECE + r.begin
            data.copyOfRange(at, at + r.length)
        }

    private fun failing(setUp: BadDisk.() -> Unit, expectedWrites: Int, expectedAlerts: Int = 1) = runBlocking {
        val disk = BadDisk(InMemoryDiskIo(torrent.storage)).apply(setUp)
        val alerts = ArrayList<Alert>()
        ScriptedPeer.withSession(torrent, disk) { session ->
            session.links = EngineLinks(onAlert = { alerts.add(it) })
            download(session) { session.state == TorrentState.PAUSED }
            assertNotNull(session.storageError)
            assertEquals(expectedWrites, disk.writes)
            assertEquals(expectedAlerts, alerts.count { it is FileErrorAlert })
            // and one that says that it has stopped, after them
            assertEquals(1, alerts.count { it is TorrentErrorAlert })
            assertTrue(alerts.indexOfLast { it is FileErrorAlert } < alerts.indexOfFirst { it is TorrentErrorAlert })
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
