package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.protocol.HashRequestRules
import io.github.yuroyami.kitetorrent.protocol.PeerMessage

/**
 * Asks peers for the piece hashes of a v2 torrent (BEP 52). A torrent file has them in its `piece
 * layers`, but someone who starts from a magnet link knows only the root of each file. The port of
 * libtorrent's `hash_picker`.
 *
 * The hashes of a file are requested in buckets of [BUCKET_SIZE] pieces. Each reply comes with a
 * proof that leads to the root of the file, so it does not matter who sent it.
 *
 * A bucket is asked of one peer at a time, and a request ends with a reply, a reject, the end of the
 * connection or a [timeout][TIMEOUT_MS]. After that another peer gets a chance, or the same one, but not
 * more than [MAX_ATTEMPTS] times.
 *
 * ### Ownership
 * One owner at a time: it takes no lock, so calls must not overlap. That includes calls to the
 * [MerkleTree]s it was given. In the session module the owner of all of them is `TorrentSession`,
 * which has a lock for the hashes.
 *
 * @param info the parsed torrent (provides the file→piece mapping and known file roots).
 * @param trees per-file merkle trees, keyed by file index, each with the root of its file. Files with
 *   only one piece can be left out, because their root is the hash of that. A file whose piece hashes
 *   are in its tree already is never asked for.
 */
class HashPicker(
    private val info: TorrentInfo,
    private val trees: Map<Int, MerkleTree>,
) {
    private val storage: FileStorage get() = info.storage

    private class Bucket(val file: Int, val request: PeerMessage.HashRequest) {
        /** Who was asked and has not answered, and when that was. */
        var peer: Any? = null
        var askedAt = 0L

        /** How often each peer was asked in vain. */
        val attempts = HashMap<Any, Int>()
        val numAttempts get() = attempts.values.sum()
    }

    /** The buckets that are still missing, in the order of the pieces. */
    private val buckets: MutableList<Bucket> = trees.keys.sorted().flatMapTo(ArrayList()) { file ->
        val tree = trees.getValue(file)
        val pieces = tree.numPieces()
        val layer = Merkle.numLeafs(pieces)
        if (pieces == 1 || (0 until pieces).all { tree.pieceHash(it) != null }) emptyList()
        else (0 until pieces step BUCKET_SIZE).map { index ->
            Bucket(
                file,
                PeerMessage.HashRequest(
                    piecesRoot = info.files[file].piecesRoot!!.toByteArray(),
                    baseLayer = tree.blocksPerPieceLog,
                    index = index,
                    length = minOf(BUCKET_SIZE, layer),
                    // up to the layer below the root, because the root itself has no sibling
                    proofLayers = Merkle.numLayers(layer) - 1,
                ),
            )
        }
    }

    /** True if all hashes are here. */
    val isDone: Boolean get() = buckets.isEmpty()

    /** True if the hash of [piece] is still missing, so that the piece cannot be checked. */
    fun needHashes(piece: Int): Boolean {
        val file = storage.fileForPiece(piece)
        val tree = trees[file] ?: return false
        return tree.pieceHash(piece - storage.firstPieceOf(file)) == null
    }

    /**
     * What to ask [peer] for now, or null if there is nothing. The request counts as sent at [now], in
     * milliseconds. [isWanted] says for a piece if the peer has it and we want it. A peer that does not
     * have a piece may not have the hashes either.
     */
    fun pick(peer: Any, now: Long, isWanted: (piece: Int) -> Boolean): PeerMessage.HashRequest? {
        if (buckets.count { it.peer == peer } >= MAX_REQUESTS_PER_PEER) return null
        val bucket = buckets
            .filter {
                val tried = it.attempts[peer] ?: 0
                it.peer == null && tried < MAX_ATTEMPTS && (tried == 0 || now - it.askedAt >= RETRY_AFTER_MS)
            }
            .sortedBy { it.numAttempts } // which keeps the order of the pieces
            .firstOrNull { bucket ->
                val first = storage.firstPieceOf(bucket.file) + bucket.request.index
                val end = minOf(first + bucket.request.length, storage.firstPieceOf(bucket.file) + storage.fileNumPieces(bucket.file))
                (first until end).any(isWanted)
            } ?: return null
        bucket.peer = peer
        bucket.askedAt = now
        return bucket.request
    }

    enum class Result {
        /** The hashes are right, and now they are in the tree. */
        ACCEPTED,

        /** They do not lead to the root of the file, or their number is wrong. */
        INVALID,

        /** Nobody asked this peer for them, or not any more. */
        UNEXPECTED,
    }

    /** Takes the reply of [peer] to a request. Nothing changes in the tree unless it is right. */
    fun onHashes(peer: Any, msg: PeerMessage.Hashes): Result {
        val bucket = answered(peer, msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers) ?: return Result.UNEXPECTED
        if (!isRight(bucket, msg)) {
            bucket.failed()
            return Result.INVALID
        }
        val tree = trees.getValue(bucket.file)
        val pieces = minOf(msg.length, tree.numPieces() - msg.index) // behind them there is only padding
        tree.loadPieceLayerRow(msg.index, List(pieces) { Sha256Hash.of(msg.hashes[it]) })
        buckets.remove(bucket)
        // Now the layers above can be computed as well, so that we can prove the hashes to others.
        if (buckets.none { it.file == bucket.file }) tree.fillFromPieces(List(tree.numPieces()) { tree.pieceHash(it)!! })
        return Result.ACCEPTED
    }

    private fun isRight(bucket: Bucket, msg: PeerMessage.Hashes): Boolean {
        if (msg.hashes.size != msg.length + HashRequestRules.proofHashCount(msg.length, msg.proofLayers)) return false
        if (msg.hashes.any { it.size != Merkle.HASH_SIZE }) return false
        val hashes = msg.hashes.map { Sha256Hash.of(it) }
        val tree = trees.getValue(bucket.file)
        return Merkle.verifyProof(
            tree.root(), hashes.subList(0, msg.length), msg.index, hashes.subList(msg.length, hashes.size),
            Merkle.pad(tree.blocksPerPiece(), 1),
        )
    }

    /** The hashes of a file came from somewhere else, and are in its tree. */
    fun onFileKnown(file: Int) {
        buckets.removeAll { it.file == file }
    }

    /** [peer] will not answer this request. False if it was not asked. */
    fun onHashReject(peer: Any, msg: PeerMessage.HashReject): Boolean {
        val bucket = answered(peer, msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers) ?: return false
        bucket.failed()
        return true
    }

    /** The connection to [peer] has ended, or a request could not be sent to it. */
    fun onPeerGone(peer: Any) {
        for (bucket in buckets) {
            if (bucket.peer == peer) bucket.peer = null
            bucket.attempts.remove(peer)
        }
    }

    /** Gives up the requests that have waited for more than [TIMEOUT_MS]. */
    fun expire(now: Long) {
        for (bucket in buckets) if (bucket.peer != null && now - bucket.askedAt >= TIMEOUT_MS) bucket.failed()
    }

    private fun Bucket.failed() {
        val who = peer ?: return
        attempts[who] = (attempts[who] ?: 0) + 1
        peer = null
    }

    /** The bucket that [peer] was asked for with exactly this request. */
    private fun answered(peer: Any, root: ByteArray, base: Int, index: Int, length: Int, proofLayers: Int): Bucket? =
        buckets.find {
            it.peer == peer && it.request.index == index && it.request.length == length && it.request.baseLayer == base &&
                it.request.proofLayers == proofLayers && it.request.piecesRoot.contentEquals(root)
        }

    companion object {
        /** How many hashes one request asks for, unless the file has fewer pieces. Other clients use the same. */
        const val BUCKET_SIZE: Int = 512

        /** How long a peer may take to answer. */
        const val TIMEOUT_MS: Long = 10_000

        /** How long to wait before a peer that has failed is asked for the same again. */
        const val RETRY_AFTER_MS: Long = 3_000

        /** How often one peer is asked for the same. */
        const val MAX_ATTEMPTS: Int = 3

        const val MAX_REQUESTS_PER_PEER: Int = 4
    }
}
