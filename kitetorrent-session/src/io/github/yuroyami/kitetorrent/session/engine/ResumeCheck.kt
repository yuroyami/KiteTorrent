// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

/** Which pieces that resume data claims are hashed before the torrent offers them to anybody. */
public enum class ResumeCheck {
    /**
     * Those in files whose size, time of change or identity is not what it was when the resume data was
     * saved. This finds everything that happens to files by accident. It cannot find resume data
     * that somebody made up on purpose.
     */
    CHANGED_FILES,

    /**
     * All of them. Take this for resume data that comes from somewhere you do not control. The totals
     * and the priorities in it are still taken as they are, so if those matter, authenticate it.
     */
    EVERYTHING,
}
