package io.github.yuroyami.kitetorrent.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.arc4random_buf

@OptIn(ExperimentalForeignApi::class)
internal actual fun fillSystemRandom(dest: ByteArray) {
    dest.usePinned { arc4random_buf(it.addressOf(0), dest.size.convert()) }
}
