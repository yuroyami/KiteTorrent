package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.protocol.HashRequestRules
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What a peer can put into a hash request, against trees of all sizes. */
class HashRequestFuzzTest {
    private val random = Random(9)
    private fun hash() = Sha256Hash.of(random.nextBytes(32))

    /** Mostly numbers near the ones that matter, and sometimes any. */
    private fun number(): Int = when (random.nextInt(6)) {
        0 -> random.nextInt()
        1 -> listOf(Int.MAX_VALUE, Int.MIN_VALUE, -1, 1 shl 30, 1 shl 16).random(random)
        2 -> (1 shl random.nextInt(31)) + random.nextInt(-1, 2)
        3 -> 1 shl random.nextInt(6)
        else -> random.nextInt(8)
    }

    /** The answer written out: what BEP 52 says, from a tree with every node in it. */
    private fun expected(nodes: List<Sha256Hash>, leafs: Int, r: PeerMessage.HashRequest): List<Sha256Hash>? {
        val depth = Merkle.numLayers(leafs)
        if (r.baseLayer !in 0 until depth || r.length !in 2..8192 || r.length.countOneBits() != 1 || r.index < 0 || r.index % r.length != 0) return null
        if (r.index.toLong() + r.length > leafs shr r.baseLayer || r.proofLayers !in 0 until depth - r.baseLayer) return null
        val first = (leafs shr r.baseLayer) - 1 + r.index
        val out = nodes.subList(first, first + r.length).toMutableList()
        // The receiver works out all nodes above the range by itself, and from the top of them on it needs the ones next to them.
        var at = (first - 1) / 2
        var covered = r.length / 2
        repeat(r.proofLayers) {
            if (covered == 1) out += nodes[((at + 1) xor 1) - 1] else covered /= 2
            at = (at - 1) / 2
        }
        return out
    }

    @Test
    fun any_request_gets_the_right_hashes_or_none() {
        for (blocks in listOf(1, 2, 3, 5, 8, 13, 64, 100)) {
            val leafs = Merkle.numLeafs(blocks)
            val leaves = List(blocks) { hash() }
            val nodes = MutableList(2 * leafs - 1) { Sha256Hash.ZERO }
            leaves.forEachIndexed { i, leaf -> nodes[leafs - 1 + i] = leaf }
            for (i in leafs - 2 downTo 0) nodes[i] = Merkle.hashPair(nodes[2 * i + 1], nodes[2 * i + 2])
            val tree = MerkleTree.fromLeaves(leaves, 4)
            var answered = 0
            repeat(1_500) {
                val request = if (it % 2 == 0) PeerMessage.HashRequest(ByteArray(32), number(), number(), number(), number())
                else PeerMessage.HashRequest(ByteArray(32), random.nextInt(4), random.nextInt(4) * 2, 2 shl random.nextInt(3), random.nextInt(5))
                val got = tree.getHashes(request.baseLayer, request.index, request.length, request.proofLayers)
                assertEquals(expected(nodes, leafs, request), got, "$blocks blocks, $request")
                if (got != null) answered++
            }
            assertEquals(blocks > 1, answered > 0)
        }
    }

    @Test
    fun a_request_for_a_huge_file_costs_nothing() {
        val tree = MerkleTree(Merkle.MAX_LEAFS, 1 shl 13, hash())
        repeat(5_000) {
            val (base, index, length, proof) = List(4) { number() }
            tree.getHashes(base, index, length, proof) // it has none, so all it can do is not to reserve room for them
            if (HashRequestRules.fits(Merkle.MAX_LEAFS, base, index, length, proof)) {
                assertTrue(length + HashRequestRules.proofHashCount(length, proof) <= HashRequestRules.MAX_HASHES + 30)
            }
        }
    }

    @Test
    fun a_proof_holds_only_as_it_was_given() {
        repeat(60) {
            val blocks = if (it % 3 == 0) 64 else random.nextInt(2, 70)
            val leafs = Merkle.numLeafs(blocks)
            val tree = MerkleTree.fromLeaves(List(blocks) { hash() })
            val length = 2 shl random.nextInt(Merkle.numLayers(leafs))
            val index = random.nextInt(leafs / length) * length
            val hashes = assertNotNull(tree.getHashes(0, index, length, Merkle.numLayers(leafs) - 1))
            fun holds(all: List<Sha256Hash>, at: Int = index) = Merkle.computeProofRoot(all.take(length), at, all.drop(length), Sha256Hash.ZERO).root == tree.root()
            assertTrue(holds(hashes))
            val changed = random.nextInt(hashes.size)
            assertTrue(!holds(hashes.toMutableList().also { it[changed] = hash() }))
            // where the file has ended everything is the same
            if (length < leafs && blocks == leafs) assertTrue(!holds(hashes, (index + length) % leafs))
        }
    }
}
