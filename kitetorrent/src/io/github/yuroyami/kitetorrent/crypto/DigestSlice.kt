// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

/** Reject a slice outside [data] before any digest state changes. The subtraction cannot overflow. */
internal fun requireSlice(data: ByteArray, offset: Int, length: Int) {
    if (offset < 0 || length < 0 || offset > data.size - length) {
        throw IndexOutOfBoundsException("offset $offset, length $length, size ${data.size}")
    }
}
