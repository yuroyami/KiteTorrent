// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.refTo
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA1_CTX
import platform.CoreCrypto.CC_SHA1_Final
import platform.CoreCrypto.CC_SHA1_Init
import platform.CoreCrypto.CC_SHA1_Update
import platform.CoreCrypto.CC_SHA256_CTX
import platform.CoreCrypto.CC_SHA256_Final
import platform.CoreCrypto.CC_SHA256_Init
import platform.CoreCrypto.CC_SHA256_Update

// The state of CommonCrypto lives in an array of ours, so there is nothing to free.

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
private class AppleSha1 : RunningDigest {
    private val state = LongArray((kotlinx.cinterop.sizeOf<CC_SHA1_CTX>().toInt() + 7) / 8)

    init {
        state.usePinned { val _ = CC_SHA1_Init(it.addressOf(0).reinterpret<CC_SHA1_CTX>()) }
    }

    override fun update(data: ByteArray, offset: Int, length: Int) = state.usePinned { s ->
        data.usePinned { val _ = CC_SHA1_Update(s.addressOf(0).reinterpret<CC_SHA1_CTX>(), it.addressOf(offset), length.toUInt()) }
    }

    override fun digest(): ByteArray = ByteArray(20).also { out ->
        state.usePinned { s -> val _ = CC_SHA1_Final(out.asUByteArray().refTo(0), s.addressOf(0).reinterpret<CC_SHA1_CTX>()) }
    }
}

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
private class AppleSha256 : RunningDigest {
    private val state = LongArray((kotlinx.cinterop.sizeOf<CC_SHA256_CTX>().toInt() + 7) / 8)

    init {
        state.usePinned { val _ = CC_SHA256_Init(it.addressOf(0).reinterpret<CC_SHA256_CTX>()) }
    }

    override fun update(data: ByteArray, offset: Int, length: Int) = state.usePinned { s ->
        data.usePinned { val _ = CC_SHA256_Update(s.addressOf(0).reinterpret<CC_SHA256_CTX>(), it.addressOf(offset), length.toUInt()) }
    }

    override fun digest(): ByteArray = ByteArray(32).also { out ->
        state.usePinned { s -> val _ = CC_SHA256_Final(out.asUByteArray().refTo(0), s.addressOf(0).reinterpret<CC_SHA256_CTX>()) }
    }
}

internal actual fun newSha1(): RunningDigest = AppleSha1()

internal actual fun newSha256(): RunningDigest = AppleSha256()
