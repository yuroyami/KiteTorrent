// Derived from libtorrent 2.0.12: include/libtorrent/aux_/merkle.hpp, src/merkle.cpp
// Copyright (c) 2015, 2017, 2019-2021, Arvid Norberg
// Copyright (c) 2015, Mike Tzou
// Copyright (c) 2017, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.crypto.Hasher256

/**
 * Pure-Kotlin port of libtorrent's merkle-tree free functions
 * (`include/libtorrent/aux_/merkle.hpp` + `src/merkle.cpp`).
 *
 * BitTorrent v2 (BEP 52) represents every file as a binary merkle tree of
 * SHA-256 hashes. The leaves are 16 KiB block hashes; interior nodes are
 * `SHA-256(left || right)`; the root is the file's piece-tree root that ends up
 * in the `.torrent`. When the number of leaves is not a power of two the tree is
 * padded on the right with a fixed *pad hash* (`SHA-256(0)`, then
 * `SHA-256(pad||pad)` one level up, etc.).
 *
 * ## Node indexing
 * libtorrent stores the tree as a flat array in breadth-first ("heap") order:
 * ```
 *             0                 <- layer 0 (root)
 *      1            2           <- layer 1
 *   3     4      5     6        <- layer 2
 *  7 8   9 10  11 12  13 14     <- layer 3 (leaves, for 8 leaves)
 * ```
 * So node `i`'s children are `2i+1` and `2i+2`, and its parent is `(i-1)/2`.
 * A tree with `L` leaves (L a power of two) has `2L-1` nodes and its first leaf
 * is at index `L-1`.
 *
 * This object carries only the *pure computation* half of libtorrent's merkle
 * code: index arithmetic, root computation, and node validation. Anything tied
 * to on-disk storage layout lives elsewhere; see [MerkleTree] for the in-memory
 * tree container.
 */
public object Merkle {

    /** Size of a SHA-256 merkle node, in bytes. */
    public const val HASH_SIZE: Int = Sha256Hash.SIZE

    /**
     * The most leaves a tree can have. One more layer, and the index of a node would not fit in an
     * `Int`. With blocks of 16 KiB this is a file of 16 TiB.
     */
    public const val MAX_LEAFS: Int = 1 shl 30

    private fun requirePowerOfTwo(leafs: Int) =
        require(leafs in 1..MAX_LEAFS && leafs and (leafs - 1) == 0) { "the number of leaves must be a power of two up to $MAX_LEAFS, was $leafs" }

    /**
     * Index of the first node in `layer`, counting the root as layer 0.
     * `(1 << layer) - 1`. From `merkle_layer_start`.
     */
    public fun layerStart(layer: Int): Int {
        require(layer >= 0) { "layer must be >= 0, was $layer" }
        require(layer < 31) { "layer $layer out of int range" }
        return (1 shl layer) - 1
    }

    /**
     * Flat node index given a `layer` and an `offset` from the start of that
     * layer. From `merkle_to_flat_index`.
     */
    public fun toFlatIndex(layer: Int, offset: Int): Int {
        require(layer >= 0) { "layer must be >= 0, was $layer" }
        require(layer < 31) { "layer $layer out of int range" }
        require(offset in 0 until (1 shl layer)) { "layer $layer has no node $offset" }
        return layerStart(layer) + offset
    }

    /**
     * Parent node index of `treeNode`. Node 0 (the root) has no parent.
     * `(treeNode - 1) / 2`. From `merkle_get_parent`.
     */
    public fun getParent(treeNode: Int): Int {
        require(treeNode > 0) { "node 0 has no parent" }
        return (treeNode - 1) / 2
    }

    /**
     * Sibling node index of `treeNode`. Even nodes sit to the right of their
     * sibling (so the sibling is to the left, `-1`); odd nodes sit to the left
     * (sibling to the right, `+1`). From `merkle_get_sibling`.
     */
    public fun getSibling(treeNode: Int): Int {
        require(treeNode > 0) { "node 0 has no sibling" }
        return treeNode + (if (treeNode and 1 != 0) 1 else -1)
    }

    /**
     * Index of `treeNode`'s first (left) child, `2*treeNode + 1`.
     * From `merkle_get_first_child`.
     */
    public fun getFirstChild(treeNode: Int): Int = getFirstChild(treeNode, 1)

    /**
     * Index of the first descendant of `treeNode` exactly `depth` layers below
     * it, `((treeNode + 1) << depth) - 1`. From the two-argument
     * `merkle_get_first_child`.
     */
    public fun getFirstChild(treeNode: Int, depth: Int): Int {
        require(treeNode >= 0 && depth in 0..30) { "node $treeNode has no descendants $depth layers below it" }
        val child = ((treeNode + 1L) shl depth) - 1
        require(child <= Int.MAX_VALUE) { "node $treeNode has no descendants $depth layers below it" }
        return child.toInt()
    }

    /**
     * Number of nodes in a tree with `leafs` leaves (which must be a power of
     * two): `2*leafs - 1`. From `merkle_num_nodes`.
     */
    public fun numNodes(leafs: Int): Int {
        requirePowerOfTwo(leafs)
        // (leafs << 1) - 1, expressed so it never needs the extra top bit.
        return ((leafs - 1) shl 1) + 1
    }

    /**
     * Index of the first leaf in a tree with `numLeafs` leaves (a power of two):
     * `numLeafs - 1`. From `merkle_first_leaf`.
     */
    public fun firstLeaf(numLeafs: Int): Int {
        requirePowerOfTwo(numLeafs)
        return numLeafs - 1
    }

    /**
     * Given a number of `blocks`, the number of leaves the tree needs, rounded
     * up to the next power of two. There can be at most [MAX_LEAFS]. From `merkle_num_leafs`.
     */
    public fun numLeafs(blocks: Int): Int {
        require(blocks in 1..MAX_LEAFS) { "blocks must be from 1 to $MAX_LEAFS, was $blocks" }
        return 1 shl (32 - (blocks - 1).countLeadingZeroBits())
    }

    /**
     * Height of a merkle tree with `leaves` leaves (a power of two), *not*
     * counting the root: a single root hash is 0 layers, 2 leaves is 1, etc.
     * From `merkle_num_layers`.
     */
    public fun numLayers(leaves: Int): Int {
        requirePowerOfTwo(leaves)
        return leaves.countTrailingZeroBits()
    }

    /**
     * Layer that flat node `idx` falls into, with the root as layer 0.
     * From `merkle_get_layer`.
     */
    public fun getLayer(idx: Int): Int {
        require(idx >= 0) { "idx must be >= 0, was $idx" }
        return 63 - (idx + 1L).countLeadingZeroBits()
    }

    /**
     * Offset of flat node `idx` within its own layer.
     * From `merkle_get_layer_offset`.
     */
    public fun getLayerOffset(idx: Int): Int = idx - ((1 shl getLayer(idx)) - 1)

    /**
     * The pad hash for a tree level that holds `pieces` real nodes, given the
     * full leaf level holds `blocks` nodes. Starts from `SHA-256(0)` (the all-zero
     * leaf pad) and folds it up (`pad = SHA-256(pad || pad)`) once per level
     * until the level width reaches `blocks`. From `merkle_pad`.
     */
    public fun pad(blocks: Int, pieces: Int): Sha256Hash {
        require(pieces in 1..blocks && blocks <= MAX_LEAFS) { "a layer cannot have $pieces of $blocks nodes" }
        var ret = Sha256Hash.ZERO
        var p = pieces
        while (p < blocks) {
            ret = hashPair(ret, ret)
            p *= 2
        }
        return ret
    }

    /**
     * Computes `SHA-256(left || right)`, one interior merkle node.
     */
    public fun hashPair(left: Sha256Hash, right: Sha256Hash): Sha256Hash =
        Hasher256().update(left.bytes).update(right.bytes).final()

    /**
     * True if `parent == SHA-256(left || right)`. From `merkle_validate_node`.
     */
    public fun validateNode(left: Sha256Hash, right: Sha256Hash, parent: Sha256Hash): Boolean =
        hashPair(left, right) == parent

    /**
     * Computes the merkle root from a list of `leaves`, padding the right side
     * with `padHash` when the leaf count is not a power of two. This is the
     * top-level entry point that mirrors `merkle_root` (it rounds the leaf count
     * up to a power of two and delegates to [rootScratch]).
     *
     * @param leaves the real leaf hashes, in order. Must be non-empty.
     * @param padHash the hash for the right-hand padding (default `SHA-256(0)`,
     *   i.e. an all-zero 32-byte node). For the piece layer libtorrent uses
     *   [pad] to derive this; at the block layer it is the all-zero hash.
     */
    public fun merkleRoot(leaves: List<Sha256Hash>, padHash: Sha256Hash = Sha256Hash.ZERO): Sha256Hash {
        require(leaves.isNotEmpty()) { "need at least one leaf to compute a root" }
        val numLeafs = numLeafs(leaves.size)
        return rootScratch(leaves, numLeafs, padHash)
    }

    /**
     * The core root computation, mirroring `merkle_root_scratch`.
     *
     * Folds the leaf list one layer at a time. At each step it hashes adjacent
     * pairs; if the current level has an odd count it forms one boundary node
     * from the last real hash and the running `pad`, after which everything to
     * the right is implied padding and never materialised. The running `pad` is
     * itself folded (`pad = SHA-256(pad || pad)`), so it always represents the
     * pad node for the level above.
     *
     * @param leaves the real leaf hashes for the bottom level (non-empty).
     * @param numLeafs the padded leaf count (a power of two, `>= leaves.size`).
     * @param pad the pad hash for the bottom level.
     */
    public fun rootScratch(leaves: List<Sha256Hash>, numLeafs: Int, pad: Sha256Hash): Sha256Hash {
        requirePowerOfTwo(numLeafs)
        require(leaves.size in 1..numLeafs) { "$numLeafs leaves are needed, or fewer that are padded, but there are ${leaves.size}" }

        if (numLeafs == 1) return leaves[0]

        // Working level; starts as the real leaves and shrinks by half each pass.
        var level: List<Sha256Hash> = leaves
        var runningPad = pad
        var remainingLeafs = numLeafs

        while (remainingLeafs > 1) {
            val half = level.size / 2
            // scratch_space holds up to (level.size + 1) / 2 parents.
            val next = ArrayList<Sha256Hash>(half + 1)
            var i = 0
            while (i < half) {
                next.add(hashPair(level[i * 2], level[i * 2 + 1]))
                i++
            }
            if (level.size and 1 == 1) {
                // odd count: the final real hash pairs with the pad hash.
                next.add(hashPair(level[i * 2], runningPad))
            }
            // fold the pad up one level (the implied padding to the right).
            runningPad = hashPair(runningPad, runningPad)
            level = next
            remainingLeafs /= 2
        }

        return level[0]
    }

    /**
     * Builds a file's BitTorrent v2 merkle **root** from its 16 KiB-block SHA-256
     * leaf hashes. This is the clear top-level entry point a v2 download / torrent
     * creator uses: pass the file's block hashes in order and get the `pieces root`
     * that ends up in the `.torrent`.
     *
     * The leaf count is padded up to the next power of two with zero-hashes
     * (`SHA-256(0)` at the block layer, folded up the implied padding). This is
     * exactly [merkleRoot] with the block-layer pad, provided under an explicit
     * name so call sites read clearly. Mirrors `merkle_root(leaves)`.
     *
     * @param blockLeaves the file's per-16-KiB-block SHA-256 hashes, in order.
     *   Must be non-empty.
     */
    public fun fileRoot(blockLeaves: List<Sha256Hash>): Sha256Hash =
        merkleRoot(blockLeaves, Sha256Hash.ZERO)

    /**
     * Result of [computeProofRoot]: the [root] the supplied base hashes and
     * `proofLayers` uncle hashes fold up to, plus the [subtreeRoot] (the root of
     * just the base-hash subtree, i.e. the node the uncle hashes prove).
     */
    public data class ProofRoot(val subtreeRoot: Sha256Hash, val root: Sha256Hash)

    /**
     * Folds a run of base-layer hashes into their subtree root, then walks the
     * `proofLayers` (uncle / sibling) hashes upward, computing the implied tree
     * root. Pure function: it does not consult or mutate any existing tree, it
     * just computes what root these hashes *claim*. Compare the returned [root]
     * against the known file root to accept or reject the proof.
     *
     * This is the computation behind libtorrent's `merkle_validate_and_insert_proofs`
     * (here separated from the tree-insertion side effects so it can be reused by
     * both stateless [verifyProof] and the in-tree path in [MerkleTree]).
     *
     * The subtree of `baseHashes` is padded up to a power of two with `padHash`
     * (default the all-zero block pad). The first base hash sits at flat index
     * `startIndex` within the *base layer*; only its low bit matters at each step
     * to know whether the uncle hash is the left or right sibling.
     *
     * @param baseHashes the contiguous run of known hashes at the base layer
     *   (block or piece layer). Must be non-empty.
     * @param startIndex offset of the first base hash within its layer (>= 0).
     *   Used to determine left/right sibling parity as we climb.
     * @param proofLayers the uncle (sibling) hashes, bottom-up, one per level from
     *   the subtree root toward the file root. May be empty when the base subtree
     *   *is* the whole tree.
     * @param padHash the pad hash for the base layer (default `SHA-256(0)`).
     */
    public fun computeProofRoot(
        baseHashes: List<Sha256Hash>,
        startIndex: Int,
        proofLayers: List<Sha256Hash>,
        padHash: Sha256Hash = Sha256Hash.ZERO,
    ): ProofRoot {
        require(baseHashes.isNotEmpty()) { "need at least one base hash" }
        require(startIndex >= 0) { "startIndex must be >= 0, was $startIndex" }

        // 1. fold the run of base hashes into a single subtree root.
        val leafCount = numLeafs(baseHashes.size)
        val subtreeRoot = rootScratch(baseHashes, leafCount, padHash)

        // 2. the subtree root sits at this offset within the layer that is
        //    numLayers(leafCount) levels above the base layer.
        var cursorOffset = startIndex shr numLayers(leafCount)
        var current = subtreeRoot

        // 3. climb: each proof hash is the sibling at the current level.
        for (proof in proofLayers) {
            current = if (cursorOffset and 1 == 0) {
                // current node is the left child; uncle is to the right.
                hashPair(current, proof)
            } else {
                // current node is the right child; uncle is to the left.
                hashPair(proof, current)
            }
            cursorOffset = cursorOffset shr 1
        }
        return ProofRoot(subtreeRoot, current)
    }

    /**
     * Verifies a BitTorrent v2 *hashes proof* (BEP 52 / `hash_request`): given the
     * file's known `piecesRoot`, a contiguous run of `baseHashes` starting at
     * `startIndex` in the base layer, and the `proofLayers` uncle hashes, returns
     * true iff they hash all the way up to `piecesRoot`.
     *
     * This is the headline check the wire-protocol HashPicker uses to accept hashes
     * received from a peer before inserting them into a [MerkleTree]. Mirrors the
     * accept/reject decision of `merkle_validate_and_insert_proofs` (without the
     * insertion side effect).
     *
     * @param piecesRoot the file's known apex root to validate against.
     * @param baseHashes the run of received leaf/base hashes, in order (non-empty).
     * @param startIndex offset of the first base hash within the base layer.
     * @param proofLayers the uncle hashes, bottom-up; empty when the base subtree
     *   spans the whole tree.
     * @param padHash pad hash for the base layer (default the all-zero block pad).
     */
    public fun verifyProof(
        piecesRoot: Sha256Hash,
        baseHashes: List<Sha256Hash>,
        startIndex: Int,
        proofLayers: List<Sha256Hash>,
        padHash: Sha256Hash = Sha256Hash.ZERO,
    ): Boolean =
        computeProofRoot(baseHashes, startIndex, proofLayers, padHash).root == piecesRoot
}
