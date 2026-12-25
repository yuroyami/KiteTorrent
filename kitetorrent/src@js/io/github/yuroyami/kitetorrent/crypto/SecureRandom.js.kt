// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

/** Web Crypto rejects a request above this size. */
private const val MAX_REQUEST = 65_536

internal actual fun fillSystemRandom(dest: ByteArray) {
    val crypto = js("globalThis.crypto")
    checkNotNull(crypto) { "this JavaScript runtime has no Web Crypto" }
    // A Kotlin/JS ByteArray is an Int8Array, and subarray is a view, so each call writes into dest.
    val array = dest.asDynamic()
    var offset = 0
    while (offset < dest.size) {
        val end = minOf(offset + MAX_REQUEST, dest.size)
        crypto.getRandomValues(array.subarray(offset, end))
        offset = end
    }
}
