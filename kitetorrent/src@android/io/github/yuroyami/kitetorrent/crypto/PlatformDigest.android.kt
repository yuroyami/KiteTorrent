// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

import java.security.MessageDigest

private class JavaDigest(name: String) : RunningDigest {
    private val digest = MessageDigest.getInstance(name)

    override fun update(data: ByteArray, offset: Int, length: Int) = digest.update(data, offset, length)
    override fun digest(): ByteArray = digest.digest()
}

internal actual fun newSha1(): RunningDigest = JavaDigest("SHA-1")

internal actual fun newSha256(): RunningDigest = JavaDigest("SHA-256")
