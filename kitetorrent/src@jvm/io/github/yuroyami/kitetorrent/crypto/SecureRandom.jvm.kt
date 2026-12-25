// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

private val generator = java.security.SecureRandom()

internal actual fun fillSystemRandom(dest: ByteArray) = generator.nextBytes(dest)
