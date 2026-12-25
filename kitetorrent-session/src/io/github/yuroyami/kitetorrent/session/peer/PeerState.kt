// Derived from libtorrent 2.0.12: include/libtorrent/peer_connection.hpp
// Copyright (c) 2003-2022, Arvid Norberg
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2016-2018, 2020, Alden Torres
// Copyright (c) 2016, Falcosc
// Copyright (c) 2017, Pavel Pimenov
// Copyright (c) 2017-2018, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.peer

import io.github.yuroyami.kitetorrent.Bitfield
import kotlin.concurrent.Volatile

/**
 * The per-connection choke/interest state: the Kotlin counterpart of the four
 * `m_choked` / `m_peer_choked` / `m_interesting` / `m_peer_interested` flag bits in
 * libtorrent's `peer_connection` (peer_connection.hpp), plus the peer's piece
 * availability (`m_have_piece`).
 *
 * libtorrent's naming is from "our" point of view and is easy to misread, so the
 * mapping is spelled out here once:
 *
 * | this field        | libtorrent           | meaning                                   |
 * |-------------------|----------------------|-------------------------------------------|
 * | [amChoking]       | `m_choked`           | we are choking the remote peer            |
 * | [amInterested]    | `m_interesting`      | we are interested in the remote peer      |
 * | [theirChoking]    | `m_peer_choked`      | the remote peer is choking us             |
 * | [theirInterested] | `m_peer_interested`  | the remote peer is interested in us       |
 *
 * Both peers start out choked and not interested, exactly as `peer_connection`'s
 * constructor initialises `m_choked(true)` and leaves the interest bits clear.
 *
 * This is a plain mutable holder with no I/O: `PeerConnection` flips these as
 * messages arrive and are sent, and the session orchestrator reads them to drive the
 * request scheduler / unchoke algorithm (which live above this class).
 *
 * The four flags can be read from any thread. The rest belongs to the coroutine that receives the
 * messages of this connection.
 */
internal class PeerState(
    /** Number of pieces in the torrent; sizes [theirBitfield]. */
    val numPieces: Int,
) {
    /** We are choking the remote peer (won't honour its requests). Starts true. */
    @Volatile
    var amChoking: Boolean = true
        internal set

    /** We are interested in the remote peer (want to request pieces). Starts false. */
    @Volatile
    var amInterested: Boolean = false
        internal set

    /** The remote peer is choking us (won't honour our requests). Starts true. */
    @Volatile
    var theirChoking: Boolean = true
        internal set

    /** The remote peer is interested in us. Starts false. */
    @Volatile
    var theirInterested: Boolean = false
        internal set

    /**
     * Whether we have received the peer's initial `bitfield` / `have_all` /
     * `have_none` yet. libtorrent's `m_bitfield_received`. Only the first of
     * them counts; the connection ignores the content of any later one.
     */
    var bitfieldReceived: Boolean = false
        internal set

    /**
     * The pieces the remote peer has, as last reported by its `bitfield` plus any
     * subsequent `have` / `have_all` / `have_none`. Sized to [numPieces]; mirrors
     * libtorrent's `m_have_piece`.
     */
    internal val theirBitfield: Bitfield = Bitfield(numPieces)

    /** Number of pieces the peer has, from `theirBitfield.count()`, cached cheaply. */
    val theirPieceCount: Int get() = theirBitfield.count()

    /** True if the peer has advertised every piece (it is a seed). */
    val theirSeed: Boolean get() = numPieces > 0 && theirPieceCount == numPieces

    /** Does the peer have [piece]? False for out-of-range indices. */
    fun theyHave(piece: Int): Boolean =
        piece in 0 until numPieces && theirBitfield[piece]
}
