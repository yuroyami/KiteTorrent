// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent

/**
 * Which torrent it is: its info-hashes. Unlike the name of a torrent this is unique, it never
 * changes, and it stays valid when the torrent is gone.
 *
 * @property v1 the SHA-1 info-hash, or null if the torrent is v2 only.
 * @property v2 the SHA-256 info-hash, or null if the torrent is v1 only. A hybrid torrent has both.
 */
public data class TorrentId(val v1: Sha1Hash?, val v2: Sha256Hash?) {
    init {
        require(v1 != null || v2 != null) { "a torrent has at least one info-hash" }
    }

    /**
     * The 20 bytes that stand for the torrent in handshakes, at trackers and in the DHT: [v1], or the
     * start of [v2] if there is no other.
     */
    val wire: Sha1Hash get() = v1 ?: v2!!.truncated()

    /** The info-hashes in hexadecimal. */
    override fun toString(): String = listOfNotNull(v1, v2).joinToString("/")
}
