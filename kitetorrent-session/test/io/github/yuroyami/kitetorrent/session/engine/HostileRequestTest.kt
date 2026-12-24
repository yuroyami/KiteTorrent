package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.MissingDataException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Requests that ask for ranges which do not exist (#10, #15). */
class HostileRequestTest {

    /** Counts reads, so a test can show that a rejected request never reached the disk. */
    private class SpyDisk(private val inner: DiskIo) : DiskIo by inner {
        var reads = 0
        var failReads = false
        override suspend fun read(piece: Int, offset: Int, length: Int): ByteArray {
            reads++
            if (failReads) throw MissingDataException("gone")
            return inner.read(piece, offset, length)
        }
    }

    private val data = ScriptedPeer.data(ScriptedPeer.PIECE + 20_000) // the last piece is 20000 bytes
    private val block = 16 * 1024

    private suspend fun seeding(disk: SpyDisk? = null, body: suspend (TorrentSession, SpyDisk) -> Unit) {
        val torrent = ScriptedPeer.v1(data)
        val spy = disk ?: SpyDisk(InMemoryDiskIo(torrent.storage))
        ScriptedPeer.fill(spy, torrent, data)
        ScriptedPeer.withSession(torrent, spy) { session ->
            session.recheck()
            assertTrue(session.isSeeding())
            body(session, spy)
        }
    }

    @Test
    fun requestsOutsideThePieceNeverReachTheDisk() = runBlocking {
        val size = ScriptedPeer.PIECE
        val max = Int.MAX_VALUE
        seeding { session, disk ->
            for (request in listOf(
                PeerMessage.Request(0, max - 1024, block),
                PeerMessage.Request(0, max, max),
                PeerMessage.Request(0, max, 1),
                PeerMessage.Request(0, 0, max),
                PeerMessage.Request(0, size - block + 1, block),
                PeerMessage.Request(0, size, 1),
                PeerMessage.Request(0, 0, 0),
                PeerMessage.Request(1, 20_000 - 100, 101),
                PeerMessage.Request(1, block, block),
                PeerMessage.Request(2, 0, block),
                PeerMessage.Request(max, 0, block),
            )) {
                val answer = ScriptedPeer.run(session, PeerMessage.Interested, request)
                assertTrue(answer.none { it is PeerMessage.Piece }, "$request was served")
            }
            assertEquals(0, disk.reads)
        }
    }

    @Test
    fun requestsThatEndExactlyAtThePieceEndAreServed() = runBlocking {
        seeding { session, _ ->
            val answer = ScriptedPeer.run(
                session, PeerMessage.Interested,
                PeerMessage.Request(0, ScriptedPeer.PIECE - block, block),
                PeerMessage.Request(1, block, 20_000 - block),
            ).filterIsInstance<PeerMessage.Piece>()
            assertEquals(2, answer.size)
            assertContentEquals(data.copyOfRange(ScriptedPeer.PIECE - block, ScriptedPeer.PIECE), answer[0].block)
            assertContentEquals(data.copyOfRange(ScriptedPeer.PIECE + block, data.size), answer[1].block)
        }
    }

    @Test
    fun aShortDiskReadIsRejectedInsteadOfPadded() = runBlocking {
        seeding { session, disk ->
            disk.failReads = true
            val request = PeerMessage.Request(0, 0, block)
            val answer = ScriptedPeer.run(session, PeerMessage.Interested, request)
            assertTrue(PeerMessage.RejectRequest(0, 0, block) in answer)
            assertTrue(answer.none { it is PeerMessage.Piece })
        }
    }

    @Test
    fun theDiskLayerChecksRangesItself() = runBlocking {
        val torrent = ScriptedPeer.v1(data)
        val disk = InMemoryDiskIo(torrent.storage)
        for ((offset, length) in listOf(-1 to 1, 0 to -1, 0 to ScriptedPeer.PIECE + 1, Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { disk.read(0, offset, length) }
        }
        for (piece in listOf(-1, 2, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { disk.read(piece, 0, 1) }
            assertFailsWith<IllegalArgumentException> { disk.write(piece, 0, ByteArray(1)) }
        }
    }

    @Test
    fun malformedHashRequestsAreRejectedAndTheConnectionGoesOn() = runBlocking {
        val torrent = ScriptedPeer.v2(data)
        val root = checkNotNull(torrent.files[0].piecesRoot).toByteArray()
        val extremes = listOf(Int.MIN_VALUE, -1, 0, 8192, 8193, Int.MAX_VALUE)
        val requests = extremes.flatMap { v ->
            listOf(
                PeerMessage.HashRequest(root, v, 0, 2, 0),
                PeerMessage.HashRequest(root, 0, v, 2, 0),
                PeerMessage.HashRequest(root, 0, 0, v, 0),
                PeerMessage.HashRequest(root, 0, 0, 2, v),
            )
        }.filter { it != PeerMessage.HashRequest(root, 0, 0, 2, 0) } +
            PeerMessage.HashRequest(root, 0, Int.MAX_VALUE, Int.MAX_VALUE, 0)
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            val answer = ScriptedPeer.run(session, *requests.toTypedArray(), PeerMessage.Interested)
            assertEquals(
                requests.map { PeerMessage.HashReject(it.piecesRoot, it.baseLayer, it.index, it.length, it.proofLayers) },
                answer.filterIsInstance<PeerMessage.HashReject>(),
            )
            assertEquals(PeerMessage.Unchoke, answer.last(), "the message after them must still be handled")
        }
    }
}
