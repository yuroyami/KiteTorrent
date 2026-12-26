// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * What all streams together may hold beyond the [UtpStream.GUARANTEED_WINDOW] that each has for itself. So
 * a fast stream can have a large window, and many peers that send gaps cannot fill the memory.
 */
@io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
public class UtpMemory(private val limit: Long = DEFAULT_LIMIT) {
    private val used = MutableStateFlow(0L)

    /** The part of one stream. [end] has to be called once. */
    internal inner class Share {
        private val held = MutableStateFlow(0L)

        /** How many bytes the stream may hold now. */
        val room: Long get() = (limit - used.value).coerceAtLeast(0) + held.value.coerceAtLeast(0)

        /** The stream holds [bytes] now. */
        fun hold(bytes: Long) {
            if (held.value == bytes) return
            val before = held.getAndUpdate { if (it < 0) it else bytes }
            if (before >= 0) used.update { it + bytes - before }
        }

        fun end() {
            val before = held.getAndUpdate { -1 }
            if (before > 0) used.update { it - before }
        }
    }

    internal fun inUse(): Long = used.value

    public companion object {
        public const val DEFAULT_LIMIT: Long = 32L * 1024 * 1024
    }
}
