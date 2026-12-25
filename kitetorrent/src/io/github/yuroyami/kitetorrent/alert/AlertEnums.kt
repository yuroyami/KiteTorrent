// Derived from libtorrent 2.0.12: include/libtorrent/info_hash.hpp, include/libtorrent/torrent_status.hpp,
//   include/libtorrent/tracker_manager.hpp
// Copyright (c) 2004-2022, Arvid Norberg
// Copyright (c) 2015, Mikhail Titov
// Copyright (c) 2016, 2020, Alden Torres
// Copyright (c) 2016-2018, Steven Siloti
// Copyright (c) 2017, AllSeeingEyeTolledEweSew
// Copyright (c) 2018, BitTorrent Inc
// Copyright (c) 2020, Mike Tzou
// Copyright (c) 2020, Paul-Louis Ageneau
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.alert

/**
 * The BitTorrent protocol version carried by tracker alerts, ported from
 * `libtorrent::protocol_version` (include/libtorrent/info_hash.hpp). libtorrent
 * renders it as the literal `"v1"` or `"v2"` inside several tracker `message()`s.
 */
public enum class ProtocolVersion(public val label: String) {
    /** BitTorrent v1 (SHA-1 info-hash). */
    V1("v1"),

    /** BitTorrent v2 (SHA-256 info-hash). */
    V2("v2");
}

/**
 * What an announce tells the tracker, ported from `libtorrent::event_t`
 * (include/libtorrent/tracker_manager.hpp).
 *
 * @property code the number in the packet of a UDP tracker (BEP 15).
 * @property label the text in `event=` for an HTTP tracker, and in the messages of alerts.
 */
public enum class TrackerEvent(public val code: Int, public val label: String) {
    /** One of the announces in between. An HTTP announce does not mention it. */
    NONE(0, "none"),

    /** The download has just completed. */
    COMPLETED(1, "completed"),

    /** The first announce of a torrent. */
    STARTED(2, "started"),

    /** The last announce of a torrent. */
    STOPPED(3, "stopped"),

    /** The torrent was paused. libtorrent uses it to choose what it asks for (BEP 21). */
    PAUSED(4, "paused"),
}

/**
 * The direction of a peer connection, ported from
 * `libtorrent::peer_connect_alert::direction_t`. Rendered as `"incoming"` /
 * `"outgoing"` by `peer_connect_alert::message()`.
 */
public enum class PeerConnectDirection(public val label: String) {
    /** An accepted incoming connection. */
    IN("incoming"),

    /** A successful outgoing connection attempt. */
    OUT("outgoing");
}

/**
 * The torrent state, ported from `libtorrent::torrent_status::state_t`
 * (include/libtorrent/torrent_status.hpp). The [label] strings match the
 * `state_str[]` table used by `state_changed_alert::message()`.
 *
 * Note the enum *ordinal* matters: `state_changed_alert::message()` indexes
 * `state_str[state]` by the raw enum value, so the declaration order here is
 * the libtorrent order. (The historical `queued_for_checking == 0` slot was
 * removed long ago, so `checking_files` is value 1, etc.; the printed table
 * still carries the leading `"checking (q)"` entry, reproduced here.)
 *
 * Here a torrent is never "paused" or "closed", because libtorrent keeps that apart. The state that a
 * session shows is another type, `TorrentState`, which has `toAlertState()`.
 */
public enum class AlertTorrentState(public val label: String) {
    /** Queued for checking (legacy slot, value 0). */
    CHECKING_QUEUED("checking (q)"),

    /** Verifying already-downloaded data against piece hashes. */
    CHECKING_FILES("checking"),

    /** Downloading the `.torrent` metadata via the metadata extension. */
    DOWNLOADING_METADATA("dl metadata"),

    /** Downloading pieces. */
    DOWNLOADING("downloading"),

    /** All wanted pieces are present, but not seeding yet. */
    FINISHED("finished"),

    /** Seeding to other peers. */
    SEEDING("seeding"),

    /** Allocating files on disk (legacy). */
    ALLOCATING("allocating"),

    /** Resuming a partially-checked torrent. */
    CHECKING_RESUME_DATA("checking (r)");
}

/**
 * Why we do not talk to an address, ported from `libtorrent::peer_blocked_alert::reason_t`. The others that
 * libtorrent has are about settings that have no effect here.
 */
public enum class PeerBlockReason(public val label: String) {
    /** The application has blocked it. */
    IP_FILTER("ip_filter"),

    /** Somebody else has named an address that is no peer's, such as one in our own network. */
    SSRF_MITIGATION("ssrf_mitigation");
}
