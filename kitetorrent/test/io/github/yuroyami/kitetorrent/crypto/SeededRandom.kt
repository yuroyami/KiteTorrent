package io.github.yuroyami.kitetorrent.crypto

import kotlin.random.Random

/** Repeatable bytes for tests. It lives in the test sources, so production code cannot select it. */
class SeededRandom(seed: Int) : SecureRandom {
    private val random = Random(seed)
    override fun nextBytes(dest: ByteArray) {
        random.nextBytes(dest)
    }
}
