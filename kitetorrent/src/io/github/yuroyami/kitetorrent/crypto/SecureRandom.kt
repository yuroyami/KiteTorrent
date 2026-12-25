// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

/**
 * A source of unpredictable bytes. Key exchange secrets, DHT write tokens, transaction ids,
 * tracker keys and peer ids all come from here.
 *
 * This is deliberately not [kotlin.random.Random]: a production factory that takes a [SecureRandom]
 * cannot be handed the general-purpose generator by accident. Production code uses [SystemRandom].
 * A test that needs fixed values implements this interface itself.
 */
public interface SecureRandom {
    /** Overwrite every byte of [dest]. */
    public fun nextBytes(dest: ByteArray)
}

/**
 * The operating system's cryptographic generator: `java.security.SecureRandom` on the JVM and
 * Android, `arc4random_buf` on Apple and Web Crypto on JavaScript.
 */
public object SystemRandom : SecureRandom {
    override fun nextBytes(dest: ByteArray) {
        if (dest.isNotEmpty()) fillSystemRandom(dest)
    }
}

/** Fill the non-empty [dest] from the platform generator, or throw if there is none. */
internal expect fun fillSystemRandom(dest: ByteArray)

/** [size] fresh bytes. */
public fun SecureRandom.nextBytes(size: Int): ByteArray = ByteArray(size).also { nextBytes(it) }

/** A uniform value over the whole [Int] range. */
public fun SecureRandom.nextInt(): Int {
    val b = nextBytes(4)
    return (b[0].toInt() shl 24) or ((b[1].toInt() and 0xff) shl 16) or
        ((b[2].toInt() and 0xff) shl 8) or (b[3].toInt() and 0xff)
}

/** A uniform value in `0 until bound`. Values that would skew the result are drawn again. */
public fun SecureRandom.nextInt(bound: Int): Int {
    require(bound > 0) { "bound must be positive, was $bound" }
    while (true) {
        val bits = nextInt() ushr 1
        val value = bits % bound
        // Negative after the addition means bits sits in the last, incomplete run of bound values.
        if (bits - value + (bound - 1) >= 0) return value
    }
}
