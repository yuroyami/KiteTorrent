// Derived from libtorrent 2.0.12: src/hash_picker.cpp
// Copyright (c) 2017, BitTorrent Inc
// Copyright (c) 2019-2021, Arvid Norberg
// Copyright (c) 2019-2020, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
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
 * A request ends with a reply, a reject, the end of the connection or a [timeout][TIMEOUT_MS]. If there
 * is no answer after [ANOTHER_AFTER_MS], another peer is asked as well, so that a silent one does not
 * hold up everybody. A peer that has failed is asked again, because it may get the hashes later, but
 * each time after twice as long.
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
@InternalKiteTorrentApi
public class HashPicker(
    private val info: TorrentInfo,
    private val trees: Map<Int, MerkleTree>,
) {
    private val storage: FileStorage get() = info.storage

    private class Bucket(val file: Int, val request: PeerMessage.HashRequest) {
        /** Who was asked and has not answered, and when that was. */
        val asked = HashMap<Any, Long>()
        var lastAsked = 0L

        /** How often somebody was asked. */
        var numAsked = 0

        /** Those who were asked in vain. */
        val failures = HashMap<Any, Failure>()

        fun mayAsk(peer: Any, now: Long): Boolean {
            if (peer in asked || asked.isNotEmpty() && now - lastAsked < ANOTHER_AFTER_MS) return false
            val failure = failures[peer] ?: return true
            return now - failure.at >= RETRY_AFTER_MS shl minOf(failure.times - 1, MAX_DOUBLINGS)
        }
    }

    private class Failure(val times: Int, val at: Long)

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

    /** The same buckets by whom they were asked of. */
    private val byPeer = HashMap<Any, MutableList<Bucket>>()

    /** How many buckets of each file are missing. */
    private val left = HashMap<Int, Int>().also { for (bucket in buckets) it[bucket.file] = (it[bucket.file] ?: 0) + 1 }

    /** True if all hashes are here. */
    public val isDone: Boolean get() = buckets.isEmpty()

    /** True if some hashes of [file] are still missing. */
    public fun isMissing(file: Int): Boolean = file in left

    /** True if the hash of [piece] is still missing, so that the piece cannot be checked. */
    public fun needHashes(piece: Int): Boolean {
        val file = storage.fileForPiece(piece)
        val tree = trees[file] ?: return false
        return tree.pieceHash(piece - storage.firstPieceOf(file)) == null
    }

    /**
     * What to ask [peer] for now, or null if there is nothing. The request counts as sent at [now], in
     * milliseconds. [isWanted] says for a piece if the peer has it and we want it. A peer that does not
     * have a piece may not have the hashes either.
     */
    public fun pick(peer: Any, now: Long, isWanted: (piece: Int) -> Boolean): PeerMessage.HashRequest? {
        if ((byPeer[peer]?.size ?: 0) >= MAX_REQUESTS_PER_PEER) return null
        // The one that was asked for least, and of those the first. There can be a bucket for each of many files.
        var best: Bucket? = null
        for (bucket in buckets) {
            if (best != null && bucket.numAsked >= best.numAsked) continue
            if (!bucket.mayAsk(peer, now) || !hasWanted(bucket, isWanted)) continue
            best = bucket
            if (bucket.numAsked == 0) break
        }
        if (best == null) return null
        best.asked[peer] = now
        best.lastAsked = now
        best.numAsked++
        byPeer.getOrPut(peer) { ArrayList(MAX_REQUESTS_PER_PEER) } += best
        return best.request
    }

    private inline fun hasWanted(bucket: Bucket, isWanted: (piece: Int) -> Boolean): Boolean {
        val first = storage.firstPieceOf(bucket.file)
        val end = first + minOf(bucket.request.index + bucket.request.length, storage.fileNumPieces(bucket.file))
        for (piece in first + bucket.request.index until end) if (isWanted(piece)) return true
        return false
    }

    public enum class Result {
        /** The hashes are right, and now they are in the tree. */
        ACCEPTED,

        /** They do not lead to the root of the file, or their number is wrong. */
        INVALID,

        /** Nobody asked this peer for them, or not any more. */
        UNEXPECTED,
    }

    /** Takes the reply of [peer] at [now] to a request. Nothing changes in the tree unless it is right. */
    public fun onHashes(peer: Any, msg: PeerMessage.Hashes, now: Long): Result {
        val bucket = answered(peer, msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers) ?: return Result.UNEXPECTED
        val hashes = msg.hashes.map { if (it.size == Merkle.HASH_SIZE) Sha256Hash.of(it) else Sha256Hash.ZERO }
        if (!isRight(bucket, msg, hashes)) {
            failed(bucket, peer, now)
            return Result.INVALID
        }
        val tree = trees.getValue(bucket.file)
        // With the proof we can prove these hashes to others right away, and not only once we have those of the whole file.
        tree.loadProvenPieces(msg.index, hashes.subList(0, msg.length), hashes.subList(msg.length, hashes.size))
        remove(bucket)
        if (bucket.file !in left) tree.fillFromPieces(List(tree.numPieces()) { tree.pieceHash(it)!! })
        return Result.ACCEPTED
    }

    private fun remove(bucket: Bucket) {
        buckets.remove(bucket)
        for (peer in bucket.asked.keys) forget(bucket, peer)
        val others = left.getValue(bucket.file) - 1
        if (others == 0) left.remove(bucket.file) else left[bucket.file] = others
    }

    private fun forget(bucket: Bucket, peer: Any) {
        val list = byPeer[peer] ?: return
        list.remove(bucket)
        if (list.isEmpty()) byPeer.remove(peer)
    }

    private fun isRight(bucket: Bucket, msg: PeerMessage.Hashes, hashes: List<Sha256Hash>): Boolean {
        if (hashes.size != msg.length + HashRequestRules.proofHashCount(msg.length, msg.proofLayers)) return false
        val tree = trees.getValue(bucket.file)
        return Merkle.verifyProof(
            tree.root(), hashes.subList(0, msg.length), msg.index, hashes.subList(msg.length, hashes.size),
            Merkle.pad(tree.blocksPerPiece(), 1),
        )
    }

    /** The hashes of a file came from somewhere else, and are in its tree. */
    public fun onFileKnown(file: Int) {
        if (file in left) for (bucket in buckets.filter { it.file == file }) remove(bucket)
    }

    /** [peer] says at [now] that it will not answer this request. False if it was not asked. */
    public fun onHashReject(peer: Any, msg: PeerMessage.HashReject, now: Long): Boolean {
        val bucket = answered(peer, msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers) ?: return false
        failed(bucket, peer, now)
        return true
    }

    /** The connection to [peer] has ended, or a request could not be sent to it. */
    public fun onPeerGone(peer: Any) {
        byPeer.remove(peer)?.forEach { it.asked.remove(peer) }
        for (bucket in buckets) bucket.failures.remove(peer)
        failuresOf.remove(peer)
    }

    /** Gives up the requests that have waited for more than [TIMEOUT_MS]. */
    public fun expire(now: Long) {
        val late = byPeer.flatMap { (peer, buckets) -> buckets.filter { now - it.asked.getValue(peer) >= TIMEOUT_MS }.map { it to peer } }
        for ((bucket, peer) in late) failed(bucket, peer, now)
    }

    private fun failed(bucket: Bucket, peer: Any, now: Long) {
        bucket.asked.remove(peer)
        forget(bucket, peer)
        bucket.failures[peer] = Failure((bucket.failures[peer]?.times ?: 0) + 1, now)
        failuresOf[peer] = failuresOf(peer) + 1
    }

    private val failuresOf = HashMap<Any, Int>()

    /** How often [peer] has not given what it was asked for. Whoever has the fewest should be asked first. */
    public fun failuresOf(peer: Any): Int = failuresOf[peer] ?: 0

    /** The bucket that [peer] was asked for with exactly this request. */
    private fun answered(peer: Any, root: ByteArray, base: Int, index: Int, length: Int, proofLayers: Int): Bucket? =
        byPeer[peer]?.find {
            it.request.index == index && it.request.length == length && it.request.baseLayer == base &&
                it.request.proofLayers == proofLayers && it.request.piecesRoot.contentEquals(root)
        }

    public companion object {
        /** How many hashes one request asks for, unless the file has fewer pieces. Other clients use the same. */
        public const val BUCKET_SIZE: Int = 512

        /** How long a peer may take to answer. */
        public const val TIMEOUT_MS: Long = 10_000

        /** How long to wait for one peer before another one is asked for the same. */
        public const val ANOTHER_AFTER_MS: Long = 3_000

        /** How long to wait before a peer that has failed is asked for the same again. This doubles every time. */
        public const val RETRY_AFTER_MS: Long = 3_000

        /** Up to a bit more than three minutes. */
        private const val MAX_DOUBLINGS = 6

        public const val MAX_REQUESTS_PER_PEER: Int = 4
    }
}
