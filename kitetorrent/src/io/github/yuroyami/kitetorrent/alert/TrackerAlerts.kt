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
 * Concrete tracker alerts ported from include/libtorrent/alert_types.hpp and
 * src/alert.cpp. They all extend [TrackerAlert], so [message] begins with the
 * `"<name> (<url>)[<localEndpoint>]"` tracker prefix.
 */

/**
 * Posted when an announce is about to be sent to a tracker. How it went is in the alert that follows.
 * There is none for a magnet link that has no metadata yet, nor for `discoverPeers()`. Ported
 * from `libtorrent::tracker_announce_alert` (alert_type 17).
 *
 * libtorrent renders `<tracker-prefix> <v1|v2> sending announce (<event>)`.
 *
 * @property event the announce event sent to the tracker.
 * @property version the BitTorrent protocol version announced.
 */
public data class TrackerAnnounceAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val trackerUrl: String,
    override val localEndpoint: String,
    val event: TrackerEvent,
    val version: ProtocolVersion = ProtocolVersion.V1,
) : TrackerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "tracker_announce"
    override val category: Int get() = AlertCategory.tracker

    override fun message(): String =
        trackerPrefix() + " " + version.label + " sending announce (" + event.label + ")"

    public companion object { public const val ALERT_TYPE: Int = 17 }
}

/**
 * Posted when a tracker has accepted an announce. Ported from `libtorrent::tracker_reply_alert`
 * (alert_type 15).
 *
 * libtorrent renders `<tracker-prefix> <v1|v2> received peers: <numPeers>`.
 *
 * @property numPeers how many peers the tracker returned.
 * @property version the BitTorrent protocol version announced.
 */
public data class TrackerReplyAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val trackerUrl: String,
    override val localEndpoint: String,
    val numPeers: Int,
    val version: ProtocolVersion = ProtocolVersion.V1,
) : TrackerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "tracker_reply"
    override val category: Int get() = AlertCategory.tracker

    override fun message(): String =
        trackerPrefix() + " " + version.label + " received peers: " + numPeers

    public companion object { public const val ALERT_TYPE: Int = 15 }
}

/**
 * Posted when an announce of a torrent has failed, whatever the cause. Ported from `libtorrent::tracker_error_alert`
 * (alert_type 11).
 *
 * libtorrent renders `<tracker-prefix> <v1|v2> <error-message> "<failure-reason>" (<timesInRow>)`.
 *
 * @property timesInRow how many times in a row this tracker has failed.
 * @property errorMessage the description of why the announce failed.
 * @property failureReason the tracker's own "failure reason" string, if any (may be empty). It is
 *   not known what is in it, but [message] leaves out what looks like a passkey.
 * @property version the BitTorrent protocol version announced.
 */
public data class TrackerErrorAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val trackerUrl: String,
    override val localEndpoint: String,
    val timesInRow: Int,
    val errorMessage: String,
    val failureReason: String = "",
    val version: ProtocolVersion = ProtocolVersion.V1,
) : TrackerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "tracker_error"
    override val category: Int get() = AlertCategory.tracker or AlertCategory.error

    override fun message(): String =
        trackerPrefix() + " " + version.label + " " + redactUrls(errorMessage, trackerUrl) +
            " \"" + redactUrls(failureReason, trackerUrl) + "\" (" + timesInRow + ")"

    public companion object { public const val ALERT_TYPE: Int = 11 }
}

/**
 * Posted when a tracker has answered a `scrape()`. Without a torrent of that info-hash in the engine it has no
 * name. Ported from `libtorrent::scrape_reply_alert` (alert_type 13).
 *
 * libtorrent renders `<tracker-prefix> <v1|v2> scrape reply: <incomplete> <complete>`
 * (note: incomplete is printed before complete).
 *
 * @property incomplete number of non-seed peers (leechers) reported, or `-1` if unknown.
 * @property complete number of seeds reported, or `-1` if unknown.
 * @property version the BitTorrent protocol version that was scraped.
 */
public data class ScrapeReplyAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val trackerUrl: String,
    override val localEndpoint: String,
    val incomplete: Int,
    val complete: Int,
    val version: ProtocolVersion = ProtocolVersion.V1,
) : TrackerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "scrape_reply"
    override val category: Int get() = AlertCategory.tracker

    override fun message(): String =
        trackerPrefix() + " " + version.label + " scrape reply: " + incomplete + " " + complete

    public companion object { public const val ALERT_TYPE: Int = 13 }
}

/**
 * Posted when a tracker has not answered a `scrape()`. The next one in the list is asked after that. Ported
 * from `libtorrent::scrape_failed_alert` (alert_type 14).
 *
 * libtorrent renders `<tracker-prefix> scrape failed: <errorMessage>`.
 *
 * @property errorMessage the description of why the scrape failed (the tracker's
 *   failure message when present, otherwise the system error text).
 */
public data class ScrapeFailedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val trackerUrl: String,
    override val localEndpoint: String,
    val errorMessage: String,
) : TrackerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "scrape_failed"
    override val category: Int get() = AlertCategory.tracker or AlertCategory.error

    override fun message(): String =
        trackerPrefix() + " scrape failed: " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 14 }
}

/**
 * Posted when an HTTP tracker has accepted an announce and has a warning for us. A [TrackerReplyAlert] follows.
 * Ported from `libtorrent::tracker_warning_alert` (alert_type 12).
 *
 * libtorrent renders `<tracker-prefix> <v1|v2> warning: <warningMessage>`.
 *
 * What is in the warning is up to the tracker, but [message] leaves out what looks like a passkey.
 *
 * @property warningMessage the warning text from the tracker.
 * @property version the BitTorrent protocol version announced.
 */
public data class TrackerWarningAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    override val trackerUrl: String,
    override val localEndpoint: String,
    val warningMessage: String,
    val version: ProtocolVersion = ProtocolVersion.V1,
) : TrackerAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "tracker_warning"
    override val category: Int get() = AlertCategory.tracker or AlertCategory.error

    override fun message(): String =
        trackerPrefix() + " " + version.label + " warning: " + redactUrls(warningMessage, trackerUrl)

    public companion object { public const val ALERT_TYPE: Int = 12 }
}

/**
 * Posted when the DHT has answered a lookup of a torrent, also if it knows no peer of it. Ported from
 * `libtorrent::dht_reply_alert` (alert_type 16). In libtorrent this derives from
 * `tracker_alert` but is constructed with an empty URL and endpoint, and its
 * `message()` omits the version/url, rendering only `<prefix> received DHT peers: <n>`.
 *
 * @property numPeers how many peers it has found.
 */
public data class DhtReplyAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val numPeers: Int,
) : TrackerAlert() {
    override val trackerUrl: String get() = ""
    override val localEndpoint: String get() = ""

    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "dht_reply"
    override val category: Int get() = AlertCategory.dht or AlertCategory.tracker

    override fun message(): String =
        trackerPrefix() + " received DHT peers: " + numPeers

    public companion object { public const val ALERT_TYPE: Int = 16 }
}
