package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.protocol.HashRequestRules
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.protocol.PeerMessage.HashRequest
import io.github.yuroyami.kitetorrent.torrent.HashPicker.Result
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The hashes that a v2 magnet link does not have, and how to get them from peers that cannot be trusted. */
class HashPickerTest {
    private val block = FileStorage.DEFAULT_BLOCK_SIZE

    /** Someone who has all hashes, and someone who has only the info dictionary. */
    private inner class Swarm(pieceLength: Int, vararg blocks: Int) {
        val full: TorrentInfo
        val torrent: TorrentInfo
        private val leaves: List<List<Sha256Hash>>

        init {
            val random = Random(1)
            val builder = CreateTorrent.Builder("t", pieceLength)
            blocks.forEachIndexed { i, n -> builder.addFile("f$i", n.toLong() * block - 1) }
            val creator = builder.build(TorrentFormat.V2)
            leaves = creator.files().files.map { file -> if (file.isPadFile) emptyList() else List(FileStorage.blocksIn(file.size).toInt()) { Sha256Hash.of(random.nextBytes(32)) } }
            leaves.forEachIndexed { i, hashes -> if (hashes.isNotEmpty()) creator.setFileV2Leaves(i, hashes) }
            val bytes = creator.generateBuffer()
            full = TorrentInfo.parse(bytes)
            torrent = TorrentInfo.fromInfoDict(Bdecode.decode(bytes).dictFindDict("info").dataSection())
        }

        private fun trees(info: TorrentInfo) = info.files.indices.filter { info.files[it].piecesRoot != null }.associateWith {
            MerkleTree(info.storage.numBlocksInFile(it), info.storage.blocksPerPiece, info.files[it].piecesRoot)
        }

        val seed = trees(full).onEach { (file, tree) -> tree.fillFromLeaves(leaves[file]) }
        val trees = trees(torrent)
        val picker = HashPicker(torrent, trees)

        fun ask(peer: Any = "a", now: Long = 0, isWanted: (Int) -> Boolean = { true }): HashRequest? = picker.pick(peer, now, isWanted)

        fun answer(request: HashRequest): PeerMessage.Hashes {
            val file = full.files.indexOfFirst { it.piecesRoot != null && it.piecesRoot!!.toByteArray().contentEquals(request.piecesRoot) }
            val hashes = assertNotNull(seed.getValue(file).getHashes(request.baseLayer, request.index, request.length, request.proofLayers), "$request")
            return PeerMessage.Hashes(request.piecesRoot, request.baseLayer, request.index, request.length, request.proofLayers, hashes.map { it.toByteArray() })
        }

        fun reject(r: HashRequest) = PeerMessage.HashReject(r.piecesRoot, r.baseLayer, r.index, r.length, r.proofLayers)
    }

    private fun PeerMessage.Hashes.with(
        base: Int = baseLayer, index: Int = this.index, length: Int = this.length, proofLayers: Int = this.proofLayers, hashes: List<ByteArray> = this.hashes,
    ) = PeerMessage.Hashes(piecesRoot, base, index, length, proofLayers, hashes)

    @Test
    fun it_knows_who_has_kept_it_waiting() {
        val swarm = Swarm(block, 1500)
        assertEquals(0, swarm.picker.failuresOf("a"))
        val first = assertNotNull(swarm.ask("a"))
        assertNotNull(swarm.ask("a"))
        assertNotNull(swarm.ask("b"))
        assertTrue(swarm.picker.onHashReject("a", swarm.reject(first), 0))
        assertEquals(1, swarm.picker.failuresOf("a"))
        swarm.picker.expire(1_000_000)
        assertEquals(listOf(2, 1), listOf("a", "b").map(swarm.picker::failuresOf))
        swarm.picker.onPeerGone("a")
        assertEquals(0, swarm.picker.failuresOf("a"))
    }

    @Test
    fun every_request_can_be_answered_and_every_answer_is_accepted() {
        for (pieces in listOf(2, 3, 4, 5, 512, 513, 1500, 8200)) for (blocksPerPiece in if (pieces > 1000) listOf(1) else listOf(1, 2, 8)) {
            val swarm = Swarm(blocksPerPiece * block, pieces * blocksPerPiece)
            var requests = 0
            while (true) {
                val request = swarm.ask() ?: break
                requests++
                val decoded = PeerMessage.decode(request.encode().copyOfRange(4, request.encode().size)) as HashRequest
                assertTrue(HashRequestRules.fits(Merkle.numLeafs(pieces * blocksPerPiece), decoded.baseLayer, decoded.index, decoded.length, decoded.proofLayers))
                assertEquals(Result.ACCEPTED, swarm.picker.onHashes("a", swarm.answer(decoded), 0), "$pieces pieces")
            }
            assertEquals((pieces + 511) / 512, requests)
            assertTrue(swarm.picker.isDone)
            for (piece in 0 until pieces) {
                assertFalse(swarm.picker.needHashes(piece))
                assertEquals(swarm.full.pieceHashV2(piece), swarm.trees.getValue(0).pieceHash(piece))
            }
            // whoever has all of them can answer others as well
            val tree = swarm.trees.getValue(0)
            assertEquals(swarm.seed.getValue(0).getHashes(tree.blocksPerPieceLog, 0, 2, Merkle.numLayers(Merkle.numLeafs(pieces)) - 1), tree.getHashes(tree.blocksPerPieceLog, 0, 2, Merkle.numLayers(Merkle.numLeafs(pieces)) - 1))
        }
    }

    @Test
    fun small_files_and_known_files_need_nothing() {
        val swarm = Swarm(4 * block, 1, 4, 5)
        assertEquals(listOf(false, false, true, true), (0 until 4).map(swarm.picker::needHashes))
        assertEquals(1, generateSequence { swarm.ask() }.count())
        val full = HashPicker(swarm.full, swarm.full.files.indices.filter { swarm.full.pieceLayer(it) != null }.associateWith {
            MerkleTree(swarm.full.storage.numBlocksInFile(it), 4, swarm.full.files[it].piecesRoot).also { tree -> assertTrue(tree.loadPieceLayer(swarm.full.pieceLayer(it)!!)) }
        })
        assertTrue(full.isDone)
        assertNull(full.pick("a", 0) { true })
        swarm.picker.onFileKnown(swarm.torrent.storage.fileForPiece(2))
        assertTrue(swarm.picker.isDone)
    }

    @Test
    fun only_what_the_peer_has_is_asked_for_and_not_twice() {
        val swarm = Swarm(block, 1500, 3)
        assertEquals(512, swarm.ask("a") { it == 700 }?.index)
        assertNull(swarm.ask("b") { it == 700 }) // somebody is at it
        assertNull(swarm.ask("b") { false })
        assertEquals(3, swarm.ask("b") { it >= 1500 }!!.length - 1) // 3 pieces make a layer of 4
        assertEquals(listOf(0, 1024), generateSequence { swarm.ask("c") }.map { it.index }.toList())
    }

    @Test
    fun one_peer_gets_only_so_many_requests_at_once() {
        val swarm = Swarm(block, 512 * 6)
        assertEquals(HashPicker.MAX_REQUESTS_PER_PEER, generateSequence { swarm.ask("a") }.count())
        assertEquals(6 - HashPicker.MAX_REQUESTS_PER_PEER, generateSequence { swarm.ask("b") }.count())
    }

    @Test
    fun an_answer_has_to_be_right_and_asked_for() {
        val swarm = Swarm(2 * block, 2 * 1025)
        val right = swarm.answer(swarm.ask("a") { it in 512 until 1024 }!!)
        val others = listOf(
            right.with(index = 0), right.with(length = 256), right.with(base = 0), right.with(proofLayers = right.proofLayers - 1),
        )
        for (other in others) assertEquals(Result.UNEXPECTED, swarm.picker.onHashes("a", other, 0))
        assertEquals(Result.UNEXPECTED, swarm.picker.onHashes("b", right, 0))
        assertTrue(swarm.picker.needHashes(600))
        assertEquals(Result.ACCEPTED, swarm.picker.onHashes("a", right, 0))
        assertEquals(Result.UNEXPECTED, swarm.picker.onHashes("a", right, 0)) // it has been answered
        assertEquals(listOf(true, false, false, true), listOf(511, 512, 1023, 1024).map(swarm.picker::needHashes))
    }

    @Test
    fun a_wrong_answer_changes_nothing_and_someone_else_is_asked() {
        fun broken(m: PeerMessage.Hashes): List<PeerMessage.Hashes> {
            val other = ByteArray(32) { 5 }
            return listOf(
                m.with(hashes = listOf(other) + m.hashes.drop(1)), m.with(hashes = m.hashes.dropLast(1) + other), m.with(hashes = m.hashes.dropLast(1)),
                m.with(hashes = m.hashes + other), m.with(hashes = emptyList()), m.with(hashes = m.hashes.reversed()),
            )
        }
        for (i in 0 until 6) {
            val swarm = Swarm(block, 600)
            val request = swarm.ask("a")!!
            assertEquals(Result.INVALID, swarm.picker.onHashes("a", broken(swarm.answer(request))[i], 0), "$i")
            assertTrue((0 until 600).all(swarm.picker::needHashes))
            assertEquals(512, swarm.ask("a", 1)!!.index) // not the same again
            assertEquals(0, swarm.ask("b", 1)!!.index)
        }
    }

    @Test
    fun a_peer_that_fails_is_asked_again_and_each_time_later() {
        val swarm = Swarm(block, 4)
        var now = 0L
        for (wait in listOf(3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 96_000L, 192_000L, 192_000L)) {
            val request = assertNotNull(swarm.ask("a", now))
            assertNull(swarm.ask("a", now))
            assertTrue(swarm.picker.onHashReject("a", swarm.reject(request), now))
            assertNull(swarm.ask("a", now + wait - 1))
            now += wait
        }
        // it may have got them meanwhile
        assertEquals(Result.ACCEPTED, swarm.picker.onHashes("a", swarm.answer(assertNotNull(swarm.ask("a", now))), now))
    }

    @Test
    fun a_silent_peer_does_not_hold_up_the_others() {
        val swarm = Swarm(block, 4)
        val request = assertNotNull(swarm.ask("a", 0))
        assertNull(swarm.ask("b", HashPicker.ANOTHER_AFTER_MS - 1))
        assertEquals(request.index, swarm.ask("b", HashPicker.ANOTHER_AFTER_MS)?.index)
        assertNull(swarm.ask("c", HashPicker.ANOTHER_AFTER_MS)) // one after the other
        swarm.picker.expire(HashPicker.TIMEOUT_MS)
        assertEquals(Result.UNEXPECTED, swarm.picker.onHashes("a", swarm.answer(request), HashPicker.TIMEOUT_MS)) // too late
        assertFalse(swarm.picker.onHashReject("c", swarm.reject(request), HashPicker.TIMEOUT_MS)) // that is not for it to say
        assertNull(swarm.ask("a", HashPicker.TIMEOUT_MS)) // others come first
        assertEquals(Result.ACCEPTED, swarm.picker.onHashes("b", swarm.answer(request), HashPicker.TIMEOUT_MS))
        assertTrue(swarm.picker.isDone)
    }

    @Test
    fun what_was_asked_for_least_comes_first() {
        val swarm = Swarm(block, 1500)
        swarm.picker.onHashReject("a", swarm.reject(swarm.ask("a")!!), 0)
        assertEquals(listOf(512, 1024, 0), generateSequence { swarm.ask("b") }.map { it.index }.toList())
    }

    @Test
    fun a_part_of_the_hashes_can_be_passed_on_right_away() {
        for (blocksPerPiece in listOf(1, 2)) for (index in listOf(0, 512, 1024)) {
            val swarm = Swarm(blocksPerPiece * block, 1100 * blocksPerPiece)
            val request = swarm.ask { it in index until index + 512 }!!
            assertEquals(index, request.index)
            assertEquals(Result.ACCEPTED, swarm.picker.onHashes("a", swarm.answer(request), 0))
            val hashes = swarm.trees.getValue(0).getHashes(request.baseLayer, request.index, request.length, request.proofLayers)
            assertEquals(swarm.answer(request).hashes.map { Sha256Hash.of(it) }, hashes)
        }
    }

    @Test
    fun a_peer_that_leaves_takes_its_requests_with_it() {
        val swarm = Swarm(block, 4)
        val request = assertNotNull(swarm.ask("a"))
        swarm.picker.onPeerGone("b")
        assertNull(swarm.ask("b"))
        swarm.picker.onPeerGone("a")
        assertEquals(Result.UNEXPECTED, swarm.picker.onHashes("a", swarm.answer(request), 0))
        assertNotEquals(null, swarm.ask("b"))
    }
}
