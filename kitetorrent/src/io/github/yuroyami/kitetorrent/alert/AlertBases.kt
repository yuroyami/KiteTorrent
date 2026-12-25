// Derived from libtorrent 2.0.12: include/libtorrent/alert_types.hpp
// Copyright (c) 2004-2022, Arvid Norberg
// Copyright (c) 2008, Andrew Resch
// Copyright (c) 2014-2018, Steven Siloti
// Copyright (c) 2015-2018, Alden Torres
// Copyright (c) 2015, Thomas
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2017, Antoine Dahan
// Copyright (c) 2020, AllSeeingEyeTolledEweSew
// Copyright (c) 2020, Fonic
// Copyright (c) 2020, Viktor Elofsson
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.alert

import io.github.yuroyami.kitetorrent.TorrentId

/**
 * Base class for alerts associated with a specific torrent, ported from
 * `libtorrent::torrent_alert` (include/libtorrent/alert_types.hpp).
 *
 * In libtorrent this holds a `torrent_handle`. Here it holds the [torrentId], which tells two torrents
 * of the same name apart and stays valid when the torrent is gone. The [torrentName] is what
 * `message()` shows, as in C++.
 *
 * @property torrentName the torrent's name, or `null` when the handle would be
 *   invalid (rendered as `" - "`, matching libtorrent).
 * @property torrentId which torrent it is. Null only for a connection that
 *   nobody knows the torrent of, and for a scrape of one that the engine does not have.
 */
public abstract class TorrentAlert : Alert() {

    public abstract val torrentName: String?
    public abstract val torrentId: TorrentId?

    /**
     * The text `torrent_alert::message()` produces: the torrent name, or `" - "`
     * when there is no valid handle. Concrete subclasses append to this.
     */
    protected fun torrentPrefix(): String = torrentName ?: " - "

    override fun message(): String = torrentPrefix()
}

/**
 * Base class for alerts referring to a specific peer, ported from
 * `libtorrent::peer_alert` (include/libtorrent/alert_types.hpp).
 *
 * libtorrent renders `torrent_alert::message() + " peer [ " + print_endpoint(endpoint)
 * + " client: " + identify_client(pid) + " ]"`. KiteTorrent v0 has no peer-id
 * client-identification yet, so [client] defaults to a placeholder; the endpoint
 * is carried verbatim as a printable [endpoint] string.
 *
 * @property endpoint the peer's address and port, already formatted (e.g. `"1.2.3.4:6881"`).
 * @property client the identified client string for the peer id, if known.
 */
public abstract class PeerAlert : TorrentAlert() {

    public abstract val endpoint: String
    public open val client: String get() = "Unknown"

    /** The text `peer_alert::message()` produces. Concrete subclasses append to this. */
    protected fun peerPrefix(): String =
        torrentPrefix() + " peer [ " + endpoint + " client: " + client + " ]"

    override fun message(): String = peerPrefix()
}

/**
 * Base class for alerts associated with a specific tracker, ported from
 * `libtorrent::tracker_alert` (include/libtorrent/alert_types.hpp). Derives from
 * [TorrentAlert] because a tracker is always tied to a torrent.
 *
 * libtorrent renders `torrent_alert::message() + " (" + tracker_url() + ")" + "["
 * + print_endpoint(local_endpoint) + "]"`. The URL often has the user's passkey in it, and messages
 * end up in logs, so [message] and [toString] show only its host. See [redactUrl].
 *
 * @property trackerUrl the whole tracker URL being announced to. Do not log it.
 * @property localEndpoint the local listen interface endpoint, already formatted.
 */
public abstract class TrackerAlert : TorrentAlert() {

    public abstract val trackerUrl: String
    public abstract val localEndpoint: String

    /** The text `tracker_alert::message()` produces. Concrete subclasses append to this. */
    protected fun trackerPrefix(): String =
        torrentPrefix() + " (" + redactUrl(trackerUrl) + ")" + "[" + localEndpoint + "]"

    override fun message(): String = trackerPrefix()

    final override fun toString(): String = message()
}
