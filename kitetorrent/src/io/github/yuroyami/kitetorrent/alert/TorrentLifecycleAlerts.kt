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
 * Additional torrent lifecycle / storage alerts ported from
 * include/libtorrent/alert_types.hpp and src/alert.cpp. These round out the
 * common set ([TorrentStatusAlerts.kt] holds the headline status alerts). All
 * extend [TorrentAlert].
 */

/**
 * Posted when a torrent has paused, whoever wanted it, and all connections, writes and announces are over. It
 * can have been the application, the queue, a seeding limit or an error. A torrent that is added as a paused
 * one gets none. Ported from `libtorrent::torrent_paused_alert` (alert_type 39).
 */
public data class TorrentPausedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "torrent_paused"
    override val category: Int get() = AlertCategory.status

    override fun message(): String = torrentPrefix() + " paused"

    public companion object { public const val ALERT_TYPE: Int = 39 }
}

/**
 * Posted when a paused torrent goes on. Ported from `libtorrent::torrent_resumed_alert` (alert_type 40).
 */
public data class TorrentResumedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "torrent_resumed"
    override val category: Int get() = AlertCategory.status

    override fun message(): String = torrentPrefix() + " resumed"

    public companion object { public const val ALERT_TYPE: Int = 40 }
}

/**
 * Posted when a check of the files has come to its end, also if resume data has left nothing to look at. One
 * that a pause has cut short does not count. Ported from `libtorrent::torrent_checked_alert` (alert_type 41).
 */
public data class TorrentCheckedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "torrent_checked"
    override val category: Int get() = AlertCategory.status

    override fun message(): String = torrentPrefix() + " checked"

    public companion object { public const val ALERT_TYPE: Int = 41 }
}

/**
 * Posted when `moveStorage()` has moved all files. Ported from `libtorrent::storage_moved_alert`
 * (alert_type 33).
 *
 * libtorrent renders `<name> moved storage from "<oldPath>" to: "<newPath>"`.
 *
 * @property newPath the path the storage was moved to.
 * @property oldPath the path the storage was moved from. It is empty if nobody has told the torrent.
 */
public data class StorageMovedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val newPath: String,
    val oldPath: String,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "storage_moved"
    override val category: Int get() = AlertCategory.storage

    override fun message(): String =
        torrentPrefix() + " moved storage from \"" + oldPath + "\" to: \"" + newPath + "\""

    public companion object { public const val ALERT_TYPE: Int = 33 }
}

/**
 * Posted when `moveStorage()` has failed, and all files are where they were. Ported from
 * `libtorrent::storage_moved_failed_alert` (alert_type 34).
 *
 * libtorrent renders `<name> storage move failed. <operation> (<filePath>): <errorMessage>`.
 *
 * @property operation what was going on.
 * @property filePath the first file that it is about, or empty if that is not known.
 * @property errorMessage the error description.
 */
public data class StorageMovedFailedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val operation: String,
    val filePath: String,
    val errorMessage: String,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "storage_moved_failed"
    override val category: Int get() = AlertCategory.storage

    override fun message(): String =
        torrentPrefix() + " storage move failed. " + operation + " (" + filePath + "): " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 34 }
}

/**
 * Posted when `renameFile()` has given a file another name. Ported from `libtorrent::file_renamed_alert`
 * (alert_type 7).
 *
 * libtorrent renders `<name>: file <index> renamed from "<oldName>" to "<newName>"`.
 *
 * @property index the index of the file that was renamed.
 * @property newName the new file name.
 * @property oldName the previous file name.
 */
public data class FileRenamedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val index: Int,
    val newName: String,
    val oldName: String,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "file_renamed"
    override val category: Int get() = AlertCategory.storage

    override fun message(): String =
        torrentPrefix() + ": file " + index + " renamed from \"" + oldName + "\" to \"" + newName + "\""

    public companion object { public const val ALERT_TYPE: Int = 7 }
}

/**
 * Posted when `renameFile()` has failed, and the file has the name that it had. Ported from
 * `libtorrent::file_rename_failed_alert` (alert_type 8).
 *
 * libtorrent renders `<name>: failed to rename file <index>: <errorMessage>`.
 *
 * @property index the index of the file that was to be renamed.
 * @property errorMessage the filesystem error description.
 */
public data class FileRenameFailedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val index: Int,
    val errorMessage: String,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "file_rename_failed"
    override val category: Int get() = AlertCategory.storage

    override fun message(): String =
        torrentPrefix() + ": failed to rename file " + index + ": " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 8 }
}

/**
 * Posted when resume data could not be believed as it is. Files are not as they were when it was saved, so
 * their pieces are hashed, or it could not be used at all. Ported from
 * `libtorrent::fastresume_rejected_alert` (alert_type 53).
 *
 * libtorrent renders `<name> fast resume rejected. <operation>(<filePath>): <errorMessage>`.
 *
 * @property operation what was going on.
 * @property filePath the first file that it is about, or empty if that is not known.
 * @property errorMessage the description of why the resume file was rejected.
 */
public data class FastresumeRejectedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val operation: String,
    val filePath: String,
    val errorMessage: String,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "fastresume_rejected"
    override val category: Int get() = AlertCategory.status or AlertCategory.error

    override fun message(): String =
        torrentPrefix() + " fast resume rejected. " + operation + "(" + filePath + "): " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 53 }
}

/**
 * Posted when a request to a web seed has failed. It is asked again later. Ported from
 * `libtorrent::url_seed_alert` (alert_type 42).
 *
 * libtorrent renders `<name> url seed (<serverUrl>) failed: <errorMessage>`.
 *
 * [message] and [toString] show only the host of it.
 *
 * @property serverUrl the web-seed URL the error is associated with. It can hold a secret.
 * @property errorMessage the error description (possibly from the server).
 */
public data class UrlSeedAlert(
    override val torrentName: String?,
    override val torrentId: TorrentId?,
    val serverUrl: String,
    val errorMessage: String,
) : TorrentAlert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "url_seed"
    override val category: Int get() = AlertCategory.peer or AlertCategory.error

    override fun message(): String =
        torrentPrefix() + " url seed (" + redactUrl(serverUrl) + ") failed: " + errorMessage

    override fun toString(): String = message()

    public companion object { public const val ALERT_TYPE: Int = 42 }
}
