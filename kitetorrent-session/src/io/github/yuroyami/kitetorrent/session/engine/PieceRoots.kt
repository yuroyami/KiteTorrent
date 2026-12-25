// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.protocol.HashRequestRules
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.torrent.HashPicker
import io.github.yuroyami.kitetorrent.torrent.Merkle
import io.github.yuroyami.kitetorrent.torrent.MerkleTree
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo

/** The v1 and the v2 hash of a piece belong to different data, so nobody can ever have all of the torrent. */
internal class InconsistentHashesException(piece: Int) : Exception("the v1 and v2 hashes of piece $piece do not belong together")

/**
 * The v2 hashes of a torrent: one for each piece, which is the root of a merkle tree over the blocks of
 * the piece. A torrent file has them all. After a magnet link they come from peers, or from the
 * data itself once a whole file is here.
 *
 * It takes no lock, so calls must not overlap. In [TorrentSession] that is what `treeLock` is for.
 */
internal class PieceRoots(private val torrent: TorrentInfo) {
    private val storage = torrent.storage

    /** For each file with more than one piece. For all others the root of the file says it all. */
    private val trees: Map<Int, MerkleTree> = storage.files.indices
        .filter { storage.files[it].piecesRoot != null && storage.fileNumPieces(it) > 1 }
        .associateWith { file ->
            val tree = MerkleTree(storage.numBlocksInFile(file), storage.blocksPerPiece, storage.files[file].piecesRoot)
            torrent.pieceLayer(file)?.let { check(tree.loadPieceLayer(it)) { "the parser lets no wrong piece layer pass" } }
            tree
        }

    val picker = HashPicker(torrent, trees)

    /** The pieces for which [expected] has an answer, and pad files, for which there is none to have. */
    private val known = Bitfield(torrent.numPieces).also { for (piece in 0 until torrent.numPieces) if (!picker.needHashes(piece)) it.setBit(piece) }

    /** A copy of the pieces that can be checked, or null if that is all of them. */
    fun checkable(): Bitfield? = if (picker.isDone) null else Bitfield.fromBytes(known.data(), known.size())

    /** Takes an answer from [peer]. True if we know more now. */
    fun onHashes(peer: Any, msg: PeerMessage.Hashes, now: Long): Boolean {
        if (picker.onHashes(peer, msg, now) != HashPicker.Result.ACCEPTED) return false
        for (file in filesByRoot[Sha256Hash.of(msg.piecesRoot)].orEmpty()) { // there can be two of the same content
            val first = storage.firstPieceOf(file) + msg.index
            val end = minOf(first + msg.length, storage.firstPieceOf(file) + storage.fileNumPieces(file))
            for (piece in first until end) if (!picker.needHashes(piece)) markKnown(piece)
        }
        return true
    }

    /** Takes over the piece hashes that [info] has, the same torrent as it was saved. Each layer has to lead to the root of its file. */
    fun adoptLayers(info: TorrentInfo) {
        for ((file, tree) in trees) {
            if (!picker.isMissing(file)) continue
            val layer = info.files.getOrNull(file)?.let { info.pieceLayer(file) } ?: continue
            if (!tree.loadPieceLayer(layer)) continue
            picker.onFileKnown(file)
            for (piece in storage.pieceRangeForFile(file)) markKnown(piece)
        }
    }

    /** Pieces that got into [known] since the last [takeConfirmed]. */
    private val newlyKnown = ArrayList<Int>()

    private fun markKnown(piece: Int) {
        if (known.getBit(piece)) return
        known.setBit(piece)
        newlyKnown += piece
    }

    /** What the data on disk hashes to, for pieces of which we do not know what it should be. */
    private val computed = HashMap<Int, Sha256Hash>()

    /** How many of them there are in each file. */
    private val numComputed = HashMap<Int, Int>()

    /** What piece [piece] has to hash to, or null if that is not known, or if it is only padding. */
    fun expected(piece: Int): Sha256Hash? {
        val file = storage.fileForPiece(piece)
        val tree = trees[file] ?: return storage.files[file].piecesRoot
        return tree.pieceHash(piece - storage.firstPieceOf(file))
    }

    /** What the [blocks] of piece [piece] hash to, or null if there are none of a file with a hash. */
    fun rootOf(piece: Int, blocks: List<Sha256Hash>): Sha256Hash? {
        if (blocks.isEmpty()) return null
        val isAlone = storage.fileNumPieces(storage.fileForPiece(piece)) == 1
        return Merkle.rootScratch(blocks, if (isAlone) Merkle.numLeafs(blocks.size) else storage.blocksPerPiece, Sha256Hash.ZERO)
    }

    /**
     * Whether [root] is right for [piece], or null if nobody can tell yet. In that case it is kept: with
     * all pieces of a file, the root of the file decides. [matchesV1] is what the v1 hash says, or null
     * if there is none.
     */
    fun judge(piece: Int, root: Sha256Hash?, matchesV1: Boolean?): Boolean? {
        if (root == null) return null
        expected(piece)?.let { return it == root }
        if (matchesV1 == false) return null
        val file = storage.fileForPiece(piece)
        if (computed.put(piece, root) == null) numComputed[file] = (numComputed[file] ?: 0) + 1
        val pieces = storage.pieceRangeForFile(file)
        if (numComputed[file] != storage.fileNumPieces(file)) return null
        if (trees.getValue(file).loadPieceLayer(pieces.map { computed.getValue(it) })) {
            picker.onFileKnown(file)
            for (i in pieces) markKnown(i)
            return true
        }
        if (matchesV1 == true) throw InconsistentHashesException(piece)
        return null
    }

    /** Forget what [judge] has kept, because the files are read again. */
    fun forgetComputed() {
        computed.clear()
        numComputed.clear()
    }

    /** The pieces for which [judge] had no answer, and that are known to be right by now. Each is named once. */
    fun takeConfirmed(): List<Int> {
        val decided = newlyKnown.filter { it in computed }
        newlyKnown.clear()
        val right = decided.filter { computed.getValue(it) == expected(it) }
        for (piece in decided) {
            computed.remove(piece)
            val file = storage.fileForPiece(piece)
            numComputed[file] = numComputed.getValue(file) - 1
        }
        return right
    }

    /** The piece hashes of each file for which they are all here, like [TorrentInfo.pieceLayer]. */
    fun layers(): Map<Int, List<Sha256Hash>> = trees.mapNotNull { (file, tree) ->
        val layer = List(tree.numPieces()) { tree.pieceHash(it) ?: return@mapNotNull null }
        file to layer
    }.toMap()

    // --- for peers ---------------------------------------------------------------

    /** What a peer wants to know, when it is not in a tree but has to be computed from piece [piece]. */
    class BlockHashes(val file: Int, val piece: Int)

    private fun fileOf(request: PeerMessage.HashRequest): Int? {
        // cheap checks first: nothing is looked up for a request that no file could satisfy
        if (!HashRequestRules.isWellFormed(request.baseLayer, request.index, request.length, request.proofLayers)) return null
        val file = filesByRoot[Sha256Hash.of(request.piecesRoot)]?.first() ?: return null
        val leafs = Merkle.numLeafs(storage.numBlocksInFile(file))
        return file.takeIf { HashRequestRules.fits(leafs, request.baseLayer, request.index, request.length, request.proofLayers) }
    }

    private val filesByRoot: Map<Sha256Hash, List<Int>> = storage.files.indices.filter { storage.files[it].piecesRoot != null }.groupBy { storage.files[it].piecesRoot!! }

    /** The hashes of pieces, and the proof for them, or null if we do not have them. */
    fun answer(request: PeerMessage.HashRequest): List<Sha256Hash>? {
        val tree = trees[fileOf(request) ?: return null] ?: return null
        if (request.baseLayer != tree.blocksPerPieceLog) return null
        return tree.getHashes(request.baseLayer, request.index, request.length, request.proofLayers)
    }

    /** The piece whose block hashes would be the answer, or null if it is not that. */
    fun pieceToHash(request: PeerMessage.HashRequest): Int? {
        val file = fileOf(request) ?: return null
        // more than that would be a lot of reading for a small question
        if (request.baseLayer != 0 || request.length > storage.blocksPerPiece) return null
        val pieceInFile = request.index / storage.blocksPerPiece
        return if (pieceInFile < storage.fileNumPieces(file)) storage.firstPieceOf(file) + pieceInFile else null
    }

    /** The same as [answer] for hashes of blocks, where [blocks] are those of [pieceToHash]. */
    fun answer(request: PeerMessage.HashRequest, blocks: List<Sha256Hash>): List<Sha256Hash>? {
        val file = fileOf(request) ?: return null
        val tree = trees[file] ?: MerkleTree(storage.numBlocksInFile(file), storage.blocksPerPiece, storage.files[file].piecesRoot)
        val piece = request.index / storage.blocksPerPiece
        if (blocks.isEmpty()) return null
        try {
            val last = blocks.withIndex().map { (i, hash) -> tree.setBlock(piece * storage.blocksPerPiece + i, hash) }.last()
            if (last != MerkleTree.SetBlockResult.OK) return null // the data has changed on disk, or we cannot prove it
            return tree.getHashes(0, request.index, request.length, request.proofLayers)
        } finally {
            tree.forgetBlocks(piece)
        }
    }
}
