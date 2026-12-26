// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.PeerConnectDirection

/**
 * One connected peer of a torrent at one moment, see [TorrentSession.peers].
 *
 * @property endpoint its address and port. If it has called us, the port is not the one that it listens on.
 * @property client what it calls itself, or what its peer id says. The peer can claim anything.
 * @property socketType `TCP` or `uTP`, like in the alerts.
 * @property direction who has called whom.
 * @property isEncrypted whether everything on the connection is encrypted, and not only its beginning.
 * @property progress the share of the pieces that it has, from 0 to 1.
 * @property downloadRate bytes of the torrent that we get from it in a second.
 * @property uploadRate the same for what it gets from us.
 * @property downloaded bytes of the torrent that have come from it over this connection.
 * @property uploaded bytes of the torrent that it got over this connection.
 * @property isInteresting it has pieces that we want.
 * @property isInterested it wants pieces from us.
 * @property isChoked we do not upload to it for now.
 * @property isChoking it does not upload to us for now.
 * @property isSnubbed it owes us data and has sent none for a while.
 */
@ConsistentCopyVisibility
public data class PeerInfo internal constructor(
    val endpoint: String,
    val client: String,
    val socketType: String,
    val direction: PeerConnectDirection,
    val isEncrypted: Boolean,
    val progress: Float,
    val downloadRate: Int,
    val uploadRate: Int,
    val downloaded: Long,
    val uploaded: Long,
    val isInteresting: Boolean,
    val isInterested: Boolean,
    val isChoked: Boolean,
    val isChoking: Boolean,
    val isSnubbed: Boolean,
)
