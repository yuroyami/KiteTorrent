// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

/** A digest that is being computed, by the platform if it has its own. It computes one and is over then. */
internal interface RunningDigest {
    /** The slice is inside [data]. */
    fun update(data: ByteArray, offset: Int, length: Int)

    fun digest(): ByteArray
}

internal expect fun newSha1(): RunningDigest

internal expect fun newSha256(): RunningDigest

/** Adds the rules of [Sha1] and [Sha256] to a digest of the platform. */
internal class CheckedDigest(private val running: RunningDigest) {
    private var finished = false

    fun update(data: ByteArray, offset: Int, length: Int) {
        check(!finished) { "final() was already called" }
        requireSlice(data, offset, length)
        if (length > 0) running.update(data, offset, length)
    }

    fun digest(): ByteArray {
        check(!finished) { "final() was already called" }
        finished = true
        return running.digest()
    }
}
