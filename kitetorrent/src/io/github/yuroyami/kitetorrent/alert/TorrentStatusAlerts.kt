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
 * Concrete torrent status/storage/error alerts ported from
 * include/libtorrent/alert_types.hpp (struct bodies) and src/alert.cpp (the
 * `message()` text for each). All `ALERT_TYPE` constants are the exact `seq`
 * values from the `TORRENT_DEFINE_ALERT(...)` macros and are part of the ABI.
 */

/**
 * Posted when a torrent was added, and when adding one has failed. Not when the caller was cancelled, and not
 * if it was there and the caller is content with that. If it was added and then cannot start, there is one
 * for each, and it is removed again. Ported from `libtorrent::add_torrent_alert`
 * (alert_type 67).
 *
 * libtorrent renders `"added torrent: <name>"` on success, or
 * `"failed to add torrent \"<name>\": [<category>] <error>"` on failure.
 *
 * @property torrentName the torrent name (falls back to the info-hash hex in C++).
 * @property errorMessage the error description, or `null`/empty on success.
 * @property errorCategory the error category name (e.g. `"libtorrent"`), for the failure text.
 */
public data class AddTorrentAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val errorMessage: String? = null,
    val errorCategory: String = "libtorrent",
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "add_torrent"
    override val category: Int get() = AlertCategory.status

    /** A printable torrent name, mirroring the C++ fallback to the info-hash. */
    private fun nameOrDash(): String = torrentName ?: "-"

    override fun message(): String =
        if (!errorMessage.isNullOrEmpty())
            "failed to add torrent \"${nameOrDash()}\": [$errorCategory] $errorMessage"
        else
            "added torrent: ${nameOrDash()}"

    public companion object { public const val ALERT_TYPE: Int = 67 }
}

/**
 * Posted when a torrent is gone, whoever has removed or closed it, and after everything of it is
 * over. It is the last alert about that torrent. The end of the engine is the end of its torrents, so
 * it does not have to mean that the user has removed it. Ported from `libtorrent::torrent_removed_alert`
 * (alert_type 4).
 */
public data class TorrentRemovedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "torrent_removed"
    override val category: Int get() = AlertCategory.status

    override fun message(): String = torrentPrefix() + " removed"

    public companion object { public const val ALERT_TYPE: Int = 4 }
}

/**
 * Posted when the last piece that was still wanted is here. It comes again if more is wanted later and that
 * arrives too. Ported from `libtorrent::torrent_finished_alert` (alert_type 26).
 */
public data class TorrentFinishedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "torrent_finished"
    override val category: Int get() = AlertCategory.status

    override fun message(): String = torrentPrefix() + " torrent finished downloading"

    public companion object { public const val ALERT_TYPE: Int = 26 }
}

/**
 * Posted when a torrent stops because of an error, which `resume()` can end. What is wrong with a file is in
 * the [FileErrorAlert] before it. Ported from `libtorrent::torrent_error_alert` (alert_type 64).
 *
 * libtorrent renders `"<name> ERROR: (<value> <message>) <filename>"` when an
 * error code is set, or `"<name> ERROR: <filename>"` otherwise.
 *
 * @property errorValue the libtorrent error value (`error.value()`), or `0` if unset.
 * @property errorMessage the error description, or `null`/empty if unset.
 * @property filename the file (or object) the error occurred on; may be empty.
 */
public data class TorrentErrorAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val errorValue: Int = 0,
    val errorMessage: String? = null,
    val filename: String = "",
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "torrent_error"
    override val category: Int get() = AlertCategory.error or AlertCategory.status

    override fun message(): String {
        val tail = if (!errorMessage.isNullOrEmpty())
            " ERROR: ($errorValue $errorMessage) $filename"
        else
            " ERROR: $filename"
        return torrentPrefix() + tail
    }

    public companion object { public const val ALERT_TYPE: Int = 64 }
}

/**
 * Posted when a torrent goes from one state to another. To pause is no change of the state here, see
 * [TorrentPausedAlert], and neither is the end of the torrent. Ported from
 * `libtorrent::state_changed_alert` (alert_type 10).
 *
 * @property state the new state.
 * @property prevState the previous state.
 */
public data class StateChangedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val state: AlertTorrentState,
    val prevState: AlertTorrentState,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "state_changed"
    override val category: Int get() = AlertCategory.status

    override fun message(): String =
        torrentPrefix() + ": state changed to: " + state.label

    public companion object { public const val ALERT_TYPE: Int = 10 }
}

/**
 * Posted when a piece that was just downloaded does not match its hash. It is downloaded again. Ported from
 * `libtorrent::hash_failed_alert` (alert_type 18).
 *
 * @property pieceIndex the index of the piece that failed.
 */
public data class HashFailedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val pieceIndex: Int,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "hash_failed"
    override val category: Int get() = AlertCategory.status

    override fun message(): String =
        torrentPrefix() + " hash for piece $pieceIndex failed"

    public companion object { public const val ALERT_TYPE: Int = 18 }
}

/**
 * Posted when a piece was downloaded, written and matches its hash. Ported from
 * `libtorrent::piece_finished_alert` (alert_type 27).
 *
 * @property pieceIndex the index of the piece that finished.
 */
public data class PieceFinishedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val pieceIndex: Int,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "piece_finished"
    override val category: Int get() = AlertCategory.pieceProgress

    override fun message(): String =
        torrentPrefix() + " piece: $pieceIndex finished downloading"

    public companion object { public const val ALERT_TYPE: Int = 27 }
}

/**
 * Posted when the last piece of a file was downloaded. A file that a check finds to be complete gets none,
 * and neither does one that is not wanted, though its data can come along with that of others.
 * Ported from `libtorrent::file_completed_alert` (alert_type 6).
 *
 * @property index the index of the file that completed.
 */
public data class FileCompletedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val index: Int,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "file_completed"
    override val category: Int get() = AlertCategory.fileProgress

    override fun message(): String =
        torrentPrefix() + ": file $index finished downloading"

    public companion object { public const val ALERT_TYPE: Int = 6 }
}

/**
 * Posted when the storage fails to read or write. If the torrent has to stop for that, a [TorrentErrorAlert]
 * follows. Ported from `libtorrent::file_error_alert` (alert_type 43).
 *
 * libtorrent renders `"<name> <operation> (<filename>) error: <message>"`.
 *
 * @property operation what was going on: `file_read`, `file_write` or `check`.
 * @property filename the path of the file in the torrent, or empty if that is not known.
 * @property errorMessage the error description.
 */
public data class FileErrorAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val operation: String,
    val filename: String,
    val errorMessage: String,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "file_error"
    override val category: Int
        get() = AlertCategory.status or AlertCategory.error or AlertCategory.storage

    override fun message(): String =
        torrentPrefix() + " " + operation + " (" + filename + ") error: " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 43 }
}

/**
 * Posted when a peer has sent us the metadata for a magnet link. The torrent is added next. Ported from
 * `libtorrent::metadata_received_alert` (alert_type 45).
 */
public data class MetadataReceivedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "metadata_received"
    override val category: Int get() = AlertCategory.status

    override fun message(): String = torrentPrefix() + " metadata successfully received"

    public companion object { public const val ALERT_TYPE: Int = 45 }
}

/**
 * Posted when a magnet link comes to nothing, because no peer had the metadata or because what they sent
 * makes no torrent. libtorrent posts it for each peer that sends something wrong. Ported from
 * `libtorrent::metadata_failed_alert` (alert_type 44).
 */
public data class MetadataFailedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val errorMessage: String,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "metadata_failed"
    override val category: Int get() = AlertCategory.error

    override fun message(): String = torrentPrefix() + " invalid metadata received: " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 44 }
}
