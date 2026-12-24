package io.github.yuroyami.kitetorrent.crypto

private val generator = java.security.SecureRandom()

internal actual fun fillSystemRandom(dest: ByteArray) = generator.nextBytes(dest)
