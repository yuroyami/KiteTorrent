// Derived from libtorrent 2.0.12: src/load_torrent.cpp
// Copyright (c) 2022, Arvid Norberg
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.frozen

/**
 * A torrent file as it was read: the `torrent`, and the hints next to its info dictionary for whoever
 * adds it to an engine. An engine takes them from the `torrent` by itself, unless its add
 * specification says something else.
 */
public class LoadedTorrent internal constructor(
    /** The parsed torrent metadata. */
    public val torrent: TorrentInfo,
    /** Flat list of announce URLs (all tiers), in tier order. */
    public val trackers: List<String>,
    /** Tier index for each entry of `trackers`, aligned 1:1. */
    public val trackerTiers: List<Int>,
    /** BEP 19 web seeds (`url-list`). */
    public val urlSeeds: List<String>,
    /** DHT bootstrap nodes (`nodes`): host/port pairs. */
    public val dhtNodes: List<HostPort>,
) {
    /** v1 info-hash (SHA-1), or null for a pure-v2 torrent. */
    public val infoHashV1: Sha1Hash? get() = torrent.infoHashV1
    /** v2 info-hash (SHA-256), or null for a v1-only torrent. */
    public val infoHashV2: Sha256Hash? get() = torrent.infoHashV2
    /** Convenience pair of (v1, v2) info-hashes, mirroring `info_hashes_t`. */
    public val infoHashes: Pair<Sha1Hash?, Sha256Hash?> get() = torrent.infoHashV1 to torrent.infoHashV2

    /** The torrent's display name (`name` from the info dict). */
    public val name: String get() = torrent.name
}

/**
 * Thin loaders that turn raw `.torrent` bytes (or an already-decoded node) into a parsed
 * torrent. This is the pure-Kotlin port of libtorrent's src/load_torrent.cpp
 * (`load_torrent_buffer` / `load_torrent_parsed`, and the `update_atp` drain step).
 *
 * libtorrent's loaders are deliberately thin wrappers around the `torrent_info`
 * constructor; the heavy lifting (bdecoding, hashing the info dict, building the file
 * list) lives in `torrent_info`, which KiteTorrent already implements as [TorrentInfo].
 * So [loadTorrent] is simply `TorrentInfo.parse`, and [loadTorrentParsed] /
 * [loadTorrentBuffer] add the `update_atp` step: lifting the announce list, web seeds and
 * DHT nodes out of the parsed torrent into an `LoadedTorrent`.
 *
 * **Scope note (faithful omission):** the second half of `update_atp` rebuilds the v2
 * per-file merkle trees from the torrent's piece layers and verifies each computed root
 * against the file's `pieces root`, throwing `torrent_invalid_piece_layer` on mismatch.
 * That depends on `torrent_info` internals (`piece_layer(f)`, `_internal_drain()`,
 * `free_piece_layers()`) that [TorrentInfo] does not expose, and on the `MerkleTree`
 * reconstruction machinery. It is intentionally left out of this thin core helper rather
 * than reaching into private state; the [MerkleTree] / [Merkle] types already provide the
 * root computation when that verification step is wired up later.
 */
internal object LoadTorrent {

    /**
     * Parse a `.torrent` file from its raw bencoded [buffer] into a [TorrentInfo].
     * Equivalent to libtorrent constructing a `torrent_info` from a buffer, which is the
     * core of `load_torrent_buffer` minus the session-level drain. Identical to
     * [TorrentInfo.parse]; provided under the load_torrent name for parity with the C++
     * API surface.
     */
    fun loadTorrent(buffer: ByteArray): TorrentInfo = TorrentInfo.parse(buffer)

    /**
     * Full `load_torrent_buffer`: parse [buffer] and drain its session-level metadata
     * into an `LoadedTorrent` (see `LoadedTorrent` and the scope note on
     * [LoadTorrent] for what is and isn't carried across).
     */
    fun loadTorrentBuffer(buffer: ByteArray): LoadedTorrent =
        updateAtp(TorrentInfo.parse(buffer))

    /**
     * `load_torrent_parsed`: build an `LoadedTorrent` from an already-decoded root
     * torrent dictionary [node], avoiding a re-decode when the caller already has one.
     */
    fun loadTorrentParsed(node: BdecodeNode): LoadedTorrent =
        updateAtp(TorrentInfo.fromRoot(node))

    /**
     * The drain step of libtorrent's `update_atp`: copy the announce list (with tiers),
     * the url-seed web seeds and the DHT nodes out of [ti] into a fresh
     * `LoadedTorrent`.
     *
     * [TorrentInfo] already exposes trackers as a list of tiers (each inner list a tier);
     * here they are flattened to the parallel `(url, tier)` representation libtorrent's
     * `add_torrent_params` uses. The tier index is the position of the inner list, exactly
     * as `torrent_info`'s announce parsing assigns it.
     */
    private fun updateAtp(ti: TorrentInfo): LoadedTorrent {
        val trackers = ArrayList<String>()
        val tiers = ArrayList<Int>()
        ti.trackers.forEachIndexed { tier, group ->
            for (url in group) {
                trackers.add(url)
                tiers.add(tier)
            }
        }
        return LoadedTorrent(
            torrent = ti,
            trackers = trackers.frozen(),
            trackerTiers = tiers.frozen(),
            urlSeeds = ti.webSeeds,
            dhtNodes = ti.dhtNodes,
        )
    }
}
