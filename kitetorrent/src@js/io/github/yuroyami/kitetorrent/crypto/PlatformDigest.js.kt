// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

internal actual fun newSha1(): RunningDigest = object : RunningDigest {
    private val sha = Sha1()
    override fun update(data: ByteArray, offset: Int, length: Int) { val _ = sha.update(data, offset, length) }
    override fun digest(): ByteArray = sha.digest()
}

internal actual fun newSha256(): RunningDigest = object : RunningDigest {
    private val sha = Sha256()
    override fun update(data: ByteArray, offset: Int, length: Int) { val _ = sha.update(data, offset, length) }
    override fun digest(): ByteArray = sha.digest()
}
