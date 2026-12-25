// Derived from libtorrent 2.0.12: src/hash_picker.cpp
// Copyright (c) 2017, BitTorrent Inc
// Copyright (c) 2019-2021, Arvid Norberg
// Copyright (c) 2019-2020, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.protocol

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.torrent.Merkle

/**
 * The limits on a BEP-52 hash request, in one place so the message decoder, the session
 * and the merkle tree cannot disagree about them. Mirrors `validate_hash_request` in
 * libtorrent's `hash_picker.cpp`.
 *
 * All of these answer with plain arithmetic and never throw or allocate, because every
 * argument can come from a hostile peer.
 */
@InternalKiteTorrentApi
public object HashRequestRules {
    /**
     * The most hashes one request may ask for. BEP 52 derives it from the largest piece:
     * 128 MiB holds 8192 blocks of 16 KiB.
     */
    public const val MAX_HASHES: Int = 8192

    /** The checks that need no knowledge of the file: signs and the [MAX_HASHES] limit. */
    public fun isWellFormed(baseLayer: Int, index: Int, count: Int, proofLayers: Int): Boolean =
        baseLayer >= 0 && index >= 0 && count in 1..MAX_HASHES && proofLayers >= 0

    /**
     * True if a tree with [numLeafs] leaves (a power of two) can hold the requested range:
     * the layer exists below the root, the range is a whole subtree inside that layer, and
     * the proof stops before the root, which has no sibling. BEP 52 wants at least two hashes. The proof
     * for one alone would lack the hash next to it.
     */
    public fun fits(numLeafs: Int, baseLayer: Int, index: Int, count: Int, proofLayers: Int): Boolean {
        if (!isWellFormed(baseLayer, index, count, proofLayers)) return false
        if (count < 2 || count.countOneBits() != 1 || index % count != 0) return false
        val numLayers = Merkle.numLayers(numLeafs)
        if (baseLayer >= numLayers) return false
        val layerWidth = numLeafs shr baseLayer
        if (index.toLong() + count > layerWidth) return false
        return proofLayers < numLayers - baseLayer
    }

    /**
     * How many uncle hashes follow the [count] requested hashes in a reply. The requested
     * range folds into its own subtree root, so the proof layers that the range already
     * covers add nothing. Call it only for a request that [isWellFormed] accepts.
     */
    public fun proofHashCount(count: Int, proofLayers: Int): Int {
        val coveredLayers = Merkle.numLayers(Merkle.numLeafs(count)) - 1
        return if (coveredLayers < 0) proofLayers else maxOf(0, proofLayers - coveredLayers)
    }
}
