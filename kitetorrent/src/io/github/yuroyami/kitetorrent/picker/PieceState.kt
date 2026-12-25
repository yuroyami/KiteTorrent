// Derived from libtorrent 2.0.12: include/libtorrent/piece_picker.hpp
// Copyright (c) 2003-2021, Arvid Norberg
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2016-2017, Alden Torres
// Copyright (c) 2017, Pavel Pimenov
// Copyright (c) 2019, Steven Siloti
// Copyright (c) 2021, Denis Kuzmenok
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.picker

/**
 * The four states a single block can be in. This is a pure-Kotlin port of the anonymous
 * enum inside libtorrent's `piece_picker::block_info`
 * (include/libtorrent/piece_picker.hpp).
 *
 * State flows strictly forward during a healthy download:
 * [NONE] → [REQUESTED] → [WRITING] → [FINISHED]. A block may also jump straight
 * from [NONE] to [WRITING] or [FINISHED] (e.g. resume data, or a peer that hands
 * us a whole block at once), and may fall back to [NONE] on abort / write-failure.
 */
public enum class BlockState {
    /** Not requested from anyone yet, so any peer can be asked for it. */
    NONE,

    /** A request for this block is outstanding to at least one peer. */
    REQUESTED,

    /** The block arrived and is being flushed to disk. */
    WRITING,

    /** The block is on disk (or counted as had, e.g. a pad block). */
    FINISHED,
}

/**
 * Bookkeeping for one block of a *downloading* piece, the port of
 * `piece_picker::block_info`. Only pieces that are partially downloaded keep an
 * array of these (see [DownloadingPiece]); pieces we fully have or have never
 * touched carry none.
 *
 * In C++ this is a packed bit-field struct (14-bit [numPeers] + 2-bit state) to
 * fit 8 bytes; we don't need the packing in Kotlin, so the fields are plain.
 *
 * ### Ownership
 * It belongs to its [PiecePicker], and is only valid until the next call to that.
 */
public class BlockInfo {
    /**
     * The opaque peer token this block was last requested from / downloaded from,
     * or `null`. libtorrent stores a `torrent_peer*`; KiteTorrent keeps peers
     * opaque, so the picker stores whatever token the caller passed in.
     */
    public var peer: Any? = null
        internal set

    /**
     * How many peers currently have this block in their request queue. A block in
     * [BlockState.REQUESTED] has `numPeers > 0`; in any other state it is 0.
     * (End-game mode is the reason this can exceed 1.)
     */
    public var numPeers: Int = 0
        internal set

    /** The state of this block. */
    public var state: BlockState = BlockState.NONE
        internal set

    /** The other blocks with the same [peer] are a list, which [PiecePicker.clearPeer] goes through. */
    internal var next: BlockInfo? = null
    internal var previous: BlockInfo? = null
}

/**
 * Tracks block allocations for a single piece that is currently being downloaded.
 * This is the port of `piece_picker::downloading_piece`.
 *
 * libtorrent stores the per-block [BlockInfo] objects in one big flat pool
 * (`m_block_info`) indexed via `info_idx * blocks_per_piece`; that's a memory
 * micro-optimization. We keep the (semantically identical) [blocks] array inline,
 * which is simpler and just as correct.
 *
 * The [finished] / [writing] / [requested] counters are redundant caches of the
 * states in [blocks] (kept in sync on every mutation) so the picker can classify
 * the piece's download-queue bucket in O(1).
 *
 * ### Ownership
 * It belongs to its [PiecePicker], and is only valid until the next call to that.
 */
public class DownloadingPiece(
    /** The piece index this entry describes. */
    public val index: Int,
    /** Per-block info; `blocks.size == blocksInPiece(index)`. */
    public val blocks: Array<BlockInfo>,
) {
    /** Number of blocks in [BlockState.FINISHED]. */
    public var finished: Int = 0
        internal set

    /** Number of blocks in [BlockState.WRITING]. */
    public var writing: Int = 0
        internal set

    /** Number of blocks in [BlockState.REQUESTED]. */
    public var requested: Int = 0
        internal set

    /**
     * Set once the piece's hash has been verified. The piece may not be "had" yet
     * because the last block might still be flushing to disk.
     */
    public var passedHashCheck: Boolean = false
        internal set

    /**
     * When set, no blocks from this piece may be picked. Used while synchronizing
     * with the disk thread after a hash-failure or write-failure, until
     * [PiecePicker.restorePiece] clears it.
     */
    public var locked: Boolean = false
        internal set

    /** Where this is in the picker's list of them. */
    internal var position: Int = -1

    /** Set while there is an outstanding hash job for this piece (v2 torrents). */
    public var hashing: Boolean = false
        internal set
}

/**
 * A snapshot of one piece's high-level state, the port of
 * `piece_picker::piece_stats_t`. Returned by [PiecePicker.pieceStats].
 */
public data class PieceStats(
    /** Availability: number of connected peers (incl. seeds) that have the piece. */
    val peerCount: Int,
    /** The effective priority/sort value (`piece_pos::priority`); -1 = not pickable. */
    val priority: Int,
    /** True if we have the piece (passed hash check). */
    val have: Boolean,
    /** True if the piece is currently being downloaded. */
    val downloading: Boolean,
)
