package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.torrent.MerkleTree.SetBlockResult
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The sizes come from torrent files. Beyond the largest tree these functions used to loop for ever or wrap around. */
class MerkleLimitsTest {
    private val random = Random(7)
    private fun hash() = Sha256Hash.of(random.nextBytes(32))
    private fun hashes(n: Int) = List(n) { hash() }

    @Test
    fun leaf_counts_end_at_the_largest_tree() {
        val max = 1 shl 30
        assertEquals(listOf(1, 2, 4, 4, 8, max, max), listOf(1, 2, 3, 4, 5, max - 1, max).map(Merkle::numLeafs))
        for (blocks in listOf(max + 1, Int.MAX_VALUE, 0, -1, Int.MIN_VALUE)) assertFailsWith<IllegalArgumentException>("$blocks") { Merkle.numLeafs(blocks) }
        assertEquals(Int.MAX_VALUE, Merkle.numNodes(max))
        assertEquals(30, Merkle.numLayers(max))
        for (leafs in listOf(Int.MIN_VALUE, 0, 3, max + 1)) {
            assertFailsWith<IllegalArgumentException> { Merkle.numNodes(leafs) }
            assertFailsWith<IllegalArgumentException> { Merkle.numLayers(leafs) }
            assertFailsWith<IllegalArgumentException> { Merkle.firstLeaf(leafs) }
        }
    }

    @Test
    fun nodes_have_a_place_up_to_the_last_one() {
        for (node in listOf(0, 1, 2, 3, 6, 7, 14, 15, (1 shl 30) - 2, (1 shl 30) - 1, Int.MAX_VALUE - 1)) {
            assertEquals(node, Merkle.toFlatIndex(Merkle.getLayer(node), Merkle.getLayerOffset(node)), "$node")
        }
        assertEquals(29, Merkle.getLayer((1 shl 30) - 2))
        assertEquals(30, Merkle.getLayer(Int.MAX_VALUE - 1))
        assertEquals(Int.MAX_VALUE - 2, Merkle.getFirstChild((1 shl 30) - 2))
        assertFailsWith<IllegalArgumentException> { Merkle.getFirstChild(1 shl 30) }
        assertFailsWith<IllegalArgumentException> { Merkle.getFirstChild(5, 30) }
        assertFailsWith<IllegalArgumentException> { Merkle.getFirstChild(0, 32) }
        assertFailsWith<IllegalArgumentException> { Merkle.toFlatIndex(2, 4) }
        assertFailsWith<IllegalArgumentException> { Merkle.toFlatIndex(31, 0) }
    }

    @Test
    fun a_root_takes_all_leaves_into_account() {
        val leaves = hashes(5)
        assertEquals(Merkle.rootScratch(leaves + List(3) { Sha256Hash.ZERO }, 8, Sha256Hash.ZERO), Merkle.rootScratch(leaves, 8, Sha256Hash.ZERO))
        assertFailsWith<IllegalArgumentException> { Merkle.rootScratch(leaves, 4, Sha256Hash.ZERO) }
        assertFailsWith<IllegalArgumentException> { Merkle.rootScratch(leaves, 1, Sha256Hash.ZERO) }
        assertFailsWith<IllegalArgumentException> { Merkle.rootScratch(emptyList(), 1, Sha256Hash.ZERO) }
    }

    @Test
    fun a_huge_file_does_not_need_a_huge_tree() {
        val tree = MerkleTree(1 shl 30, blocksPerPiece = 8192, expectedRoot = hash())
        assertEquals(1 shl 17, tree.numPieces())
        assertEquals(SetBlockResult.UNKNOWN, tree.setBlock((1 shl 30) - 1, hash()))
        assertTrue(tree.hasNode(tree.size - 1))
        assertFalse(tree.hasNode(tree.size - 2))
        assertFailsWith<IllegalArgumentException> { MerkleTree((1 shl 30) + 1) }
    }

    @Test
    fun every_node_is_where_a_full_tree_has_it() {
        for (blocks in listOf(1, 2, 3, 5, 8, 13, 16, 31)) for (perPiece in listOf(1, 2, 4, 16, 64)) {
            val leaves = hashes(blocks)
            val full = MerkleTree.fromLeaves(leaves, perPiece)
            val nodes = arrayOfNulls<Sha256Hash>(full.size)
            for (i in full.size - 1 downTo 0) {
                nodes[i] = if (i >= full.blockLayerStart) leaves.getOrElse(i - full.blockLayerStart) { Sha256Hash.ZERO } else Merkle.hashPair(nodes[2 * i + 1]!!, nodes[2 * i + 2]!!)
                assertEquals(nodes[i], full[i], "$blocks blocks, $perPiece in a piece, node $i")
            }
            // the same tree again, first the pieces and then the blocks
            val tree = MerkleTree(blocks, perPiece, full.root())
            val pieces = List(tree.numPieces()) { full[tree.pieceLayerStart() + it] }
            assertTrue(tree.loadPieceLayer(pieces))
            for (i in leaves.indices.shuffled(random)) tree.setBlock(i, leaves[i])
            assertTrue(tree.isComplete(), "$blocks blocks, $perPiece in a piece")
        }
    }

    @Test
    fun a_wrong_block_is_noticed_and_none_of_the_piece_stays() {
        val leaves = hashes(7)
        for (perPiece in listOf(1, 4, 8)) {
            val full = MerkleTree.fromLeaves(leaves, perPiece)
            val tree = MerkleTree(7, perPiece, full.root())
            assertTrue(tree.loadPieceLayer(List(tree.numPieces()) { full[tree.pieceLayerStart() + it] }))
            var last = SetBlockResult.UNKNOWN
            for (i in 0 until minOf(perPiece, 7)) last = tree.setBlock(i, if (i == 0) hash() else leaves[i])
            assertEquals(SetBlockResult.HASH_FAILED, last)
            assertFalse(tree.isBlockVerified(0))
            assertEquals(full[tree.pieceLayerStart()], tree[tree.pieceLayerStart()])
            for (i in 0 until minOf(perPiece, 7)) last = tree.setBlock(i, leaves[i])
            assertEquals(SetBlockResult.OK, last, "$perPiece")
        }
    }

    @Test
    fun the_blocks_of_every_piece_fit_its_root() {
        for (blocks in 1..9) for (perPiece in listOf(1, 4)) {
            val leaves = hashes(blocks)
            val tree = MerkleTree.fromLeaves(leaves, perPiece)
            for ((piece, own) in leaves.chunked(perPiece).withIndex()) {
                assertTrue(tree.verifyPieceLeaves(piece, own), "$blocks blocks, piece $piece")
                assertFalse(tree.verifyPieceLeaves(piece, own.dropLast(1) + hash()))
            }
        }
    }
}
