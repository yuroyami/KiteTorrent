package io.github.yuroyami.kitetorrent.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The platform generator behind [SystemRandom], run on every target, and the helpers on top of it. */
class SecureRandomTest {

    @Test
    fun systemRandomFillsEveryLength() {
        SystemRandom.nextBytes(ByteArray(0))
        // 65536 is the most Web Crypto accepts in one call, so go past it.
        for (size in listOf(1, 20, 96, 65_536, 65_537, 200_000)) {
            val bytes = SystemRandom.nextBytes(size)
            assertEquals(size, bytes.size)
            // The tail must be written too. 64 zero bytes in a row do not happen by chance.
            if (size >= 96) assertTrue(bytes.takeLast(64).any { it.toInt() != 0 })
        }
    }

    @Test
    fun systemRandomDoesNotRepeat() {
        val draws = List(64) { SystemRandom.nextBytes(16).toList() }
        assertEquals(draws.size, draws.toSet().size)
        assertFalse(List(8) { SystemRandom.nextInt() }.toSet().size == 1)
    }

    @Test
    fun systemRandomCoversEveryByteValue() {
        val counts = IntArray(256)
        for (b in SystemRandom.nextBytes(256 * 256)) counts[b.toInt() and 0xff]++
        // Mean 256, standard deviation 16. Eight deviations either way never fails by chance.
        assertTrue(counts.all { it in 128..384 }, counts.toList().toString())
    }

    @Test
    fun boundedDrawStaysInRangeAndReachesEveryValue() {
        for (bound in listOf(1, 2, 3, 8, 256, 513)) {
            val seen = HashSet<Int>()
            repeat(bound * 40) { seen += SystemRandom.nextInt(bound) }
            assertTrue(seen.all { it in 0 until bound })
            assertEquals(bound, seen.size)
        }
        assertFailsWith<IllegalArgumentException> { SystemRandom.nextInt(0) }
        assertFailsWith<IllegalArgumentException> { SystemRandom.nextInt(-1) }
    }

    @Test
    fun boundedDrawRejectsTheIncompleteRun() {
        // Int.MAX_VALUE is in the incomplete run for 1000, so the first draw is thrown away.
        val draws = ArrayDeque(listOf(-1, 2 * 1234))
        val scripted = object : SecureRandom {
            override fun nextBytes(dest: ByteArray) {
                val v = draws.removeFirst()
                for (i in 0 until 4) dest[i] = (v ushr (24 - i * 8)).toByte()
            }
        }
        assertEquals(234, scripted.nextInt(1000))
    }
}
