package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.Merkle
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** v2 torrents with several files, and what happens to the hashes that a magnet link does not have. */
class V2HashesTest {
    private val block = 16 * 1024
    private val pieceLength = 4 * block

    /** The files of a torrent and their data, where every file begins with a piece. */
    private class Data(val torrent: TorrentInfo, val bytes: ByteArray) {
        fun of(piece: Int, begin: Int = 0, length: Int = torrent.storage.pieceSize(piece) - begin): ByteArray =
            (piece * torrent.pieceLength + begin).let { bytes.copyOfRange(it, it + length) }

        /** What a client has that got only the info dictionary from its peers. */
        val withoutLayers = TorrentInfo.fromInfoDict(torrent.infoBytes)

        suspend fun fill(disk: InMemoryDiskIo) = disk.also { for (p in 0 until torrent.numPieces) it.write(p, 0, of(p)) }
    }

    private fun create(format: TorrentFormat, vararg sizes: Int, changeV1: Boolean = false): Data {
        val builder = CreateTorrent.Builder("t", pieceLength)
        sizes.forEachIndexed { i, size -> builder.addFile("f$i", size.toLong()) }
        val creator = builder.build(format)
        val storage = creator.files()
        val bytes = ByteArray(storage.totalSize.toInt())
        for (file in storage.files) if (!file.isPadFile) {
            for (i in file.offset.toInt() until (file.offset + file.size).toInt()) bytes[i] = (i * 31 + i / 251).toByte()
        }
        if (format.hasV2) storage.files.forEachIndexed { i, file ->
            val end = (file.offset + file.size).toInt()
            if (!file.isPadFile) creator.setFileV2Leaves(i, (file.offset.toInt() until end step block).map { Hasher256.hash(bytes, it, minOf(block, end - it)) })
        }
        if (changeV1) bytes[5]++
        if (format.hasV1) for (p in 0 until storage.numPieces) creator.setHash(p, Hasher.hash(bytes, p * pieceLength, storage.pieceSize(p)))
        return Data(TorrentInfo.parse(creator.generateBuffer()), bytes)
    }

    /** Connects a peer to [session] that answers with [reply], until [done]. */
    private suspend fun CoroutineScope.peer(session: TorrentSession, id: Int, vararg hello: PeerMessage, done: suspend () -> Boolean, reply: (PeerMessage) -> PeerMessage?): List<PeerMessage> {
        val duplex = FakeDuplex(waitForMore = true, remoteAddress = "10.0.0.$id:1")
        val peer = launch { session.acceptInbound(duplex, { duplex.end() }, Handshake.of(session.torrent.wireInfoHash(), ScriptedPeer.peerId(id), Handshake.defaultReserved())) }
        for (msg in hello) duplex.feed(msg.encode())
        var seen = 0
        withTimeout(20_000) {
            while (!done()) {
                val sent = ScriptedPeer.sent(duplex)
                for (msg in sent.drop(seen)) reply(msg)?.let { duplex.feed(it.encode()) }
                seen = sent.size
                delay(5)
            }
        }
        duplex.end()
        peer.join()
        return ScriptedPeer.sent(duplex)
    }

    private fun Data.block(r: PeerMessage.Request) = PeerMessage.Piece(r.piece, r.begin, of(r.piece, r.begin, r.length))

    @Test
    fun a_torrent_of_several_files_is_checked_and_downloaded() = runBlocking {
        for (format in TorrentFormat.entries) {
            val data = create(format, 1, 5 * block + 3, 4 * block, 0, 9 * block, 7)
            val seedDisk = data.fill(InMemoryDiskIo(data.torrent.storage))
            ScriptedPeer.withSession(data.torrent, seedDisk) { session ->
                session.start()
                assertTrue(session.isSeeding(), "$format")
            }
            val disk = InMemoryDiskIo(data.torrent.storage)
            ScriptedPeer.withSession(data.torrent, disk) { session ->
                session.start()
                peer(session, 1, PeerMessage.HaveAll, PeerMessage.Unchoke, done = { session.isSeeding() }) { if (it is PeerMessage.Request) data.block(it) else null }
            }
            for (p in 0 until data.torrent.numPieces) assertContentEquals(data.of(p), disk.read(p, 0, data.torrent.storage.pieceSize(p)))
        }
    }

    /** The hashes that [request] asks for, worked out from the data. */
    private fun rightAnswer(data: Data, file: Int, request: PeerMessage.HashRequest): List<Sha256Hash> {
        val entry = data.torrent.files[file]
        val end = (entry.offset + entry.size).toInt()
        val leaves = (entry.offset.toInt() until end step block).map { Hasher256.hash(data.bytes, it, minOf(block, end - it)) }
        val tree = io.github.yuroyami.kitetorrent.torrent.MerkleTree.fromLeaves(leaves, data.torrent.storage.blocksPerPiece)
        return assertNotNull(tree.getHashes(request.baseLayer, request.index, request.length, request.proofLayers))
    }

    @Test
    fun a_pad_file_does_not_make_its_piece_wanted() = runBlocking {
        val data = create(TorrentFormat.HYBRID, block, 4 * block)
        ScriptedPeer.withSession(data.torrent, InMemoryDiskIo(data.torrent.storage)) { session ->
            assertTrue(data.torrent.files[1].isPadFile)
            session.setFilePriority(0, 0)
            session.start()
            assertEquals(4L * block, session.bytesLeft())
        }
    }

    @Test
    fun a_seed_answers_right_after_the_check() = runBlocking {
        val data = create(TorrentFormat.V2, 9 * block + 1, 3 * block, 5)
        val (big, small, tiny) = data.torrent.files.indices.filter { !data.torrent.files[it].isPadFile }
        fun request(file: Int, base: Int, index: Int, length: Int, proof: Int) =
            PeerMessage.HashRequest(data.torrent.files[file].piecesRoot!!.toByteArray(), base, index, length, proof)
        val good = listOf(
            big to request(big, 2, 0, 4, 1), big to request(big, 2, 0, 2, 1), big to request(big, 2, 2, 2, 1),
            big to request(big, 0, 0, 4, 3), big to request(big, 0, 8, 4, 3), big to request(big, 0, 6, 2, 3), small to request(small, 0, 0, 4, 1), small to request(small, 0, 2, 2, 1),
        )
        val bad = listOf(
            request(big, 2, 0, 4, 2), request(big, 2, 0, 3, 1), request(big, 2, 1, 2, 1), request(big, 1, 0, 4, 1), request(big, 0, 0, 8, 1), request(big, 0, 12, 4, 1),
            request(tiny, 0, 0, 1, 0), request(small, 2, 0, 2, 0), PeerMessage.HashRequest(ByteArray(32) { 1 }, 2, 0, 4, 1),
        )
        // The same whether the hashes come from the torrent file or only from the data
        for (torrent in listOf(data.torrent, data.withoutLayers)) ScriptedPeer.withSession(torrent, data.fill(InMemoryDiskIo(torrent.storage))) { session ->
            session.start()
            assertTrue(session.isSeeding())
            val answers = ArrayList<PeerMessage>()
            val requests = good.map { it.second } + bad
            peer(session, 1, PeerMessage.Interested, done = { answers.size == requests.size }) { msg ->
                if (msg is PeerMessage.Hashes || msg is PeerMessage.HashReject) answers += msg
                if (msg == PeerMessage.Unchoke) requests[0] else if (msg is PeerMessage.Hashes || msg is PeerMessage.HashReject) requests.getOrNull(answers.size) else null
            }
            for ((i, answer) in answers.withIndex()) {
                if (i >= good.size) assertTrue(answer is PeerMessage.HashReject, "${requests[i]}")
                else assertEquals(rightAnswer(data, good[i].first, good[i].second), (answer as? PeerMessage.Hashes)?.hashes?.map { Sha256Hash.of(it) }, "${requests[i]}")
            }
        }
    }

    @Test
    fun a_seed_still_answers_after_a_restart() = runBlocking {
        val data = create(TorrentFormat.V2, 9 * block + 1, 5)
        val disk = data.fill(InMemoryDiskIo(data.withoutLayers.storage))
        val ask = PeerMessage.HashRequest(data.torrent.files[0].piecesRoot!!.toByteArray(), 2, 0, 4, 1)
        var saved = ByteArray(0)
        ScriptedPeer.withSession(data.withoutLayers, disk) { session ->
            session.start()
            saved = ResumeData.write(session.saveResumeData())
        }
        // The application may give us the same torrent as before, which knows nothing of the hashes.
        ScriptedPeer.withSession(data.withoutLayers, disk) { session ->
            session.applyResumeData(ResumeData.read(saved))
            assertTrue(session.isSeeding())
            assertEquals(1, ScriptedPeer.run(session, ask).count { it is PeerMessage.Hashes })
        }
    }

    @Test
    fun hashes_of_blocks_are_only_read_for_peers_that_are_unchoked() = runBlocking {
        val data = create(TorrentFormat.V2, 9 * block)
        val root = data.torrent.files[0].piecesRoot!!.toByteArray()
        ScriptedPeer.withSession(data.torrent, data.fill(InMemoryDiskIo(data.torrent.storage))) { session ->
            val sent = ScriptedPeer.run(session, PeerMessage.HashRequest(root, 0, 0, 4, 3), PeerMessage.HashRequest(root, 2, 0, 4, 1))
            assertEquals(1, sent.count { it is PeerMessage.HashReject && it.baseLayer == 0 })
            assertEquals(1, sent.count { it is PeerMessage.Hashes && it.baseLayer == 2 })
        }
    }

    @Test
    fun without_the_hashes_they_come_first_and_from_whoever_tells_the_truth() = runBlocking {
        val data = create(TorrentFormat.V2, 9 * block + 1, 5)
        val disk = InMemoryDiskIo(data.withoutLayers.storage)
        ScriptedPeer.withSession(data.withoutLayers, disk) { session ->
            session.start()
            // It has no hashes and sends others, so only the small file can be downloaded, which needs none.
            val liar = peer(session, 1, PeerMessage.HaveAll, PeerMessage.Unchoke, done = { session.numHave() == 1 }) { msg ->
                when (msg) {
                    is PeerMessage.HashRequest -> PeerMessage.Hashes(msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers, List(msg.length) { ByteArray(32) { 3 } })
                    is PeerMessage.Request -> data.block(msg)
                    else -> null
                }
            }
            assertEquals(setOf(3), liar.filterIsInstance<PeerMessage.Request>().map { it.piece }.toSet())
            assertTrue(liar.any { it is PeerMessage.HashRequest })
            val honest = peer(session, 2, PeerMessage.HaveAll, PeerMessage.Unchoke, done = { session.isSeeding() }) { msg ->
                when (msg) {
                    is PeerMessage.HashRequest -> PeerMessage.Hashes(
                        msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers, rightAnswer(data, 0, msg).map { it.toByteArray() },
                    )
                    is PeerMessage.Request -> data.block(msg)
                    else -> null
                }
            }
            assertTrue(honest.indexOfFirst { it is PeerMessage.HashRequest } < honest.indexOfFirst { it is PeerMessage.Request })
            assertNull(session.storageError)
        }
        for (p in 0 until data.torrent.numPieces) assertContentEquals(data.of(p), disk.read(p, 0, data.torrent.storage.pieceSize(p)))
    }

    @Test
    fun what_is_on_disk_counts_as_soon_as_the_hashes_are_known() = runBlocking {
        val data = create(TorrentFormat.V2, 12 * block)
        val disk = InMemoryDiskIo(data.withoutLayers.storage)
        disk.write(1, 0, data.of(1))
        disk.write(2, 0, ByteArray(pieceLength)) // which is not right
        ScriptedPeer.withSession(data.withoutLayers, disk) { session ->
            session.start()
            assertEquals(0, session.numHave())
            val sent = peer(session, 1, PeerMessage.HaveAll, PeerMessage.Unchoke, done = { session.isSeeding() }) { msg ->
                when (msg) {
                    is PeerMessage.HashRequest -> PeerMessage.Hashes(msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers, rightAnswer(data, 0, msg).map { it.toByteArray() })
                    is PeerMessage.Request -> data.block(msg)
                    else -> null
                }
            }
            assertEquals(setOf(0, 2), sent.filterIsInstance<PeerMessage.Request>().map { it.piece }.toSet())
            assertTrue(PeerMessage.Have(1) in sent)
        }
    }

    @Test
    fun a_hybrid_whose_hashes_contradict_each_other_stops() = runBlocking {
        val data = create(TorrentFormat.HYBRID, 5 * block, 3, changeV1 = true)
        ScriptedPeer.withSession(data.torrent, data.fill(InMemoryDiskIo(data.torrent.storage))) { session ->
            session.start()
            assertFalse(session.isSeeding())
            assertTrue("do not belong together" in assertNotNull(session.storageError))
        }
        ScriptedPeer.withSession(data.torrent, InMemoryDiskIo(data.torrent.storage)) { session ->
            session.start()
            peer(session, 1, PeerMessage.HaveAll, PeerMessage.Unchoke, done = { session.storageError != null }) { if (it is PeerMessage.Request) data.block(it) else null }
            assertTrue("do not belong together" in session.storageError!!)
        }
    }
}
