// Derived from libtorrent 2.0.12: include/libtorrent/alert_types.hpp, src/alert.cpp
// Copyright (c) 2003, Daniel Wallin
// Copyright (c) 2004-2022, Arvid Norberg
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2008, Andrew Resch
// Copyright (c) 2014-2018, Steven Siloti
// Copyright (c) 2015-2018, Alden Torres
// Copyright (c) 2015, Thomas
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016, Pavel Pimenov
// Copyright (c) 2017, Andrei Kurushin
// Copyright (c) 2017, Antoine Dahan
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2020, AllSeeingEyeTolledEweSew
// Copyright (c) 2020, Fonic
// Copyright (c) 2020, Viktor Elofsson
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.alert

import io.github.yuroyami.kitetorrent.TorrentId

/**
 * Concrete peer alerts ported from include/libtorrent/alert_types.hpp and
 * src/alert.cpp. They all extend [PeerAlert], so [message] begins with the
 * `"<name> peer [ <endpoint> client: <client> ]"` peer prefix.
 *
 * Where libtorrent prints `socket_type_name(...)` the socket kind is carried as
 * a plain [socketType] string (e.g. `"TCP"`, `"uTP"`). Where it prints
 * `operation_name(op)` the operation is carried as a plain `operation` string,
 * and `error.category().name()` is carried as an `errorCategory` string.
 */

/**
 * Posted when a peer has shown who it is and is one of ours from now on, whoever has called whom. Ported from
 * `libtorrent::peer_connect_alert` (alert_type 23).
 *
 * libtorrent renders `<peer-prefix> <incoming|outgoing> connection to peer (<socketType>)`.
 *
 * @property direction whether the connection was incoming or outgoing.
 * @property socketType the socket kind the connection uses.
 */
public data class PeerConnectAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val endpoint: String,
    override val client: String = "Unknown",
    val direction: PeerConnectDirection,
    val socketType: String = "TCP",
) : PeerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "peer_connect"
    override val category: Int get() = AlertCategory.connect

    override fun message(): String =
        peerPrefix() + " " + direction.label + " connection to peer (" + socketType + ")"

    public companion object { public const val ALERT_TYPE: Int = 23 }
}

/**
 * Posted when a peer that we called cannot be reached. A torrent sends no more than 60 of these in a
 * minute. libtorrent has a `peer_disconnected_alert` for it.
 *
 * @property errorMessage what went wrong.
 */
public data class PeerConnectFailedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val endpoint: String,
    override val client: String = "Unknown",
    val errorMessage: String,
) : PeerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "peer_connect_failed"
    override val category: Int get() = AlertCategory.connect

    override fun message(): String = peerPrefix() + " connection failed: " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 200 }
}

/**
 * Posted when a peer that had a [PeerConnectAlert] is gone, whatever the reason. Ported from
 * `libtorrent::peer_disconnected_alert` (alert_type 24).
 *
 * libtorrent renders
 * `<peer-prefix> disconnecting (<socketType>) [<operation>] [<errorCategory>]: <errorMessage> (reason: <reason>)`.
 *
 * @property socketType the socket kind this peer was connected over.
 * @property operation the operation/level where the error occurred (`operation_name`).
 * @property errorCategory the error category name (`error.category().name()`).
 * @property errorMessage the error description.
 * @property reason the numeric close-reason code (`close_reason_t`).
 */
public data class PeerDisconnectedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val endpoint: String,
    override val client: String = "Unknown",
    val socketType: String = "TCP",
    val operation: String = "bittorrent",
    val errorCategory: String = "system",
    val errorMessage: String,
    val reason: Int = 0,
) : PeerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "peer_disconnected"
    override val category: Int get() = AlertCategory.connect

    override fun message(): String =
        peerPrefix() + " disconnecting (" + socketType + ") [" + operation + "] [" +
            errorCategory + "]: " + errorMessage + " (reason: " + reason + ")"

    public companion object { public const val ALERT_TYPE: Int = 24 }
}

/**
 * Posted when a peer asks for something that it may not ask for, and is disconnected. Ported from
 * `libtorrent::peer_error_alert` (alert_type 22).
 *
 * libtorrent renders `<peer-prefix> peer error [<operation>] [<errorCategory>]: <errorMessage>`.
 *
 * @property operation the low-level operation that failed (`operation_name`).
 * @property errorCategory the error category name (`error.category().name()`).
 * @property errorMessage the error description.
 */
public data class PeerErrorAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val endpoint: String,
    override val client: String = "Unknown",
    val operation: String = "bittorrent",
    val errorCategory: String = "system",
    val errorMessage: String,
) : PeerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "peer_error"
    override val category: Int get() = AlertCategory.peer

    override fun message(): String =
        peerPrefix() + " peer error [" + operation + "] [" + errorCategory + "]: " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 22 }
}

/**
 * Posted when a peer is banned because it has provably sent wrong data too often. Ported from
 * `libtorrent::peer_ban_alert` (alert_type 19).
 */
public data class PeerBanAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val endpoint: String,
    override val client: String = "Unknown",
) : PeerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "peer_ban"
    override val category: Int get() = AlertCategory.peer

    override fun message(): String = peerPrefix() + " banned peer"

    public companion object { public const val ALERT_TYPE: Int = 19 }
}

/**
 * Posted when we do not talk to an address, because of the IP filter or because no peer can be there. There
 * is a limit to how many there are in a minute, since anybody can name such addresses to us. Ported from
 * `libtorrent::peer_blocked_alert` (alert_type 54). In libtorrent the peer id is
 * always null for this alert.
 *
 * libtorrent renders `<peer-prefix>: blocked peer [<reason>]`.
 *
 * @property reason the reason the peer was blocked.
 */
public data class PeerBlockedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val endpoint: String,
    val reason: PeerBlockReason,
) : PeerAlert() {
    override val client: String get() = "Unknown"

    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "peer_blocked"
    override val category: Int get() = AlertCategory.ipBlock

    override fun message(): String =
        peerPrefix() + ": blocked peer [" + reason.label + "]"

    public companion object { public const val ALERT_TYPE: Int = 54 }
}

/**
 * Posted when a peer has not sent what we asked it for in a long time, which is `piece_timeout`. It gets only
 * one request at a time from then on. Ported from `libtorrent::peer_snubbed_alert` (alert_type 21).
 */
public data class PeerSnubbedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val endpoint: String,
    override val client: String = "Unknown",
) : PeerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "peer_snubbed"
    override val category: Int get() = AlertCategory.peer

    override fun message(): String = peerPrefix() + " peer snubbed"

    public companion object { public const val ALERT_TYPE: Int = 21 }
}

/**
 * Posted when a peer that had a [PeerSnubbedAlert] sends something again. Ported from
 * `libtorrent::peer_unsnubbed_alert` (alert_type 20).
 */
public data class PeerUnsnubbedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val endpoint: String,
    override val client: String = "Unknown",
) : PeerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "peer_unsnubbed"
    override val category: Int get() = AlertCategory.peer

    override fun message(): String = peerPrefix() + " peer unsnubbed"

    public companion object { public const val ALERT_TYPE: Int = 20 }
}
