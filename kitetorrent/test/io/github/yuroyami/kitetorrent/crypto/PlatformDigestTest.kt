package io.github.yuroyami.kitetorrent.crypto

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

/** The digests of the platform against the ones written in Kotlin. */
class PlatformDigestTest {
    private val random = Random(5)

    @Test
    fun bothGiveTheSameForAnyLengthAndCut() {
        for (size in (0..200) + listOf(16 * 1024, 100_001)) {
            val data = random.nextBytes(size)
            assertContentEquals(Sha1.hash(data), Hasher.hash(data).toByteArray(), "SHA-1 of $size bytes")
            assertContentEquals(Sha256.hash(data), Hasher256.hash(data).toByteArray(), "SHA-256 of $size bytes")
            val cut = random.nextInt(size + 1)
            assertContentEquals(Sha1.hash(data, cut), Hasher().update(data, cut, 0).update(data, cut).final().toByteArray())
            assertContentEquals(Sha256.hash(data), Hasher256().update(data, 0, cut).update(data, cut).final().toByteArray())
        }
    }

    @Test
    fun oneInstanceIsForOneDigest() {
        val one = Hasher().also { it.final() }
        assertFailsWith<IllegalStateException> { one.update(ByteArray(1)) }
        assertFailsWith<IllegalStateException> { one.final() }
        assertFailsWith<IndexOutOfBoundsException> { Hasher256().update(ByteArray(3), 2, 2) }
    }
}
