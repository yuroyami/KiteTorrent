package io.github.yuroyami.kitetorrent

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DigestTest {
    private val random = Random(1)
    private fun bits(hash: Sha1Hash): List<Boolean> = List(160) { hash[it / 8] shr (7 - it % 8) and 1 == 1 }

    @Test
    fun eachKindTakesOnlyItsOwnSize() {
        for (size in listOf(0, 4, 19, 20, 21, 32, 64)) {
            val bytes = ByteArray(size)
            if (size != 20) {
                assertFailsWith<IllegalArgumentException> { Sha1Hash.of(bytes) }
                assertFailsWith<IllegalArgumentException> { PeerId.of(bytes) }
                assertFailsWith<IllegalArgumentException> { Sha1Hash.fromHex("0".repeat(size * 2)) }
            }
            if (size != 32) {
                assertFailsWith<IllegalArgumentException> { Sha256Hash.of(bytes) }
                assertFailsWith<IllegalArgumentException> { Sha256Hash.fromHex("0".repeat(size * 2)) }
            }
        }
        for (offset in listOf(-1, 5, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { Sha1Hash.of(ByteArray(24), offset) }
        }
        assertFailsWith<IllegalArgumentException> { Sha1Hash.fromHex("g".repeat(40)) }
    }

    /** The compiler keeps them apart, but an `Any` or a map of mixed keys does not. */
    @Test
    fun differentKindsAreNeverEqual() {
        val bytes = random.nextBytes(20)
        assertEquals(Sha1Hash.of(bytes), Sha1Hash.of(bytes))
        assertEquals(Sha1Hash.of(bytes).hashCode(), Sha1Hash.of(bytes).hashCode())
        val kinds = setOf<Any>(Sha1Hash.of(bytes), PeerId.of(bytes), Sha1Hash.of(bytes))
        assertEquals(2, kinds.size)
        assertNotEquals<Digest>(Sha1Hash.of(bytes), PeerId.of(bytes))
    }

    @Test
    fun nobodyCanChangeOne() {
        val bytes = random.nextBytes(20)
        val hash = Sha1Hash.of(bytes)
        val before = hash.toHex()
        bytes[0]++
        hash.toByteArray()[1]++
        assertEquals(before, hash.toHex())
        assertEquals(hash, Sha1Hash.fromHex(before))
        assertEquals(hash, Sha1Hash.fromHex(before.uppercase()))
    }

    @Test
    fun theBitsMoveAndCombineAsInOneLongNumber() {
        repeat(20) {
            val a = Sha1Hash.of(random.nextBytes(20))
            val b = Sha1Hash.of(random.nextBytes(20))
            for (n in listOf(0, 1, 7, 8, 9, 17, 80, 159, 160, 161, 1000)) {
                assertEquals(List(160) { bits(a).getOrElse(it + n) { false } }, bits(a.shl(n)))
                assertEquals(List(160) { bits(a).getOrElse(it - n) { false } }, bits(a.shr(n)))
            }
            assertEquals(bits(a).zip(bits(b)) { x, y -> x != y }, bits(a xor b))
            assertEquals(bits(a).zip(bits(b)) { x, y -> x && y }, bits(a and b))
            assertEquals(bits(a).zip(bits(b)) { x, y -> x || y }, bits(a or b))
            assertEquals(bits(a).map { !it }, bits(a.inv()))
            assertEquals(a.toHex().compareTo(b.toHex()) < 0, a < b)
        }
        for (n in 0..160) assertEquals(n, Sha1Hash.MAX.shr(n).countLeadingZeroes())
        assertTrue(Sha1Hash.ZERO.isAllZeros())
        assertFalse(Sha1Hash.MAX.shr(159).isAllZeros())
    }

    @Test
    fun aV2HashIsCutForTheWire() {
        val hash = Sha256Hash.of(random.nextBytes(32))
        assertEquals(hash.toHex().take(40), hash.truncated().toHex())
    }
}
