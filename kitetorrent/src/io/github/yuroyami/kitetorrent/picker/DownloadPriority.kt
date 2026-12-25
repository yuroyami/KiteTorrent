// Derived from libtorrent 2.0.12: include/libtorrent/download_priority.hpp
// Copyright (c) 2017-2019, Arvid Norberg
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.picker

/**
 * Per-piece and per-file download priority constants. This is a pure-Kotlin port of
 * libtorrent's `download_priority.hpp`.
 *
 * libtorrent models priority as a `std::uint8_t` strong typedef in the range
 * `[0, 7]`. We keep the plain [Int] convention of v0 KiteTorrent. Priority 0
 * ([DONT_DOWNLOAD]) means the piece is *filtered* and is never picked.
 *
 * The piece picker squeezes the value into 3 bits, so only 0..7 are legal.
 */
public object DownloadPriority {
    /** Don't download this piece/file (the piece is "filtered"). */
    public const val DONT_DOWNLOAD: Int = 0

    /** The lowest non-zero priority. */
    public const val LOW_PRIORITY: Int = 1

    /** The default priority a piece starts at. */
    public const val DEFAULT_PRIORITY: Int = 4

    /** The highest priority. */
    public const val TOP_PRIORITY: Int = 7
}
