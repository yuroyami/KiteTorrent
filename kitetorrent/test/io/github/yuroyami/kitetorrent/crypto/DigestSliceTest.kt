package io.github.yuroyami.kitetorrent.crypto

import io.github.yuroyami.kitetorrent.Hex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Slice checks, split updates and single use, for all three hash functions. */
class DigestSliceTest {

    private class Algorithm(
        val name: String,
        val update: (ByteArray, Int, Int) -> Unit,
        val digest: () -> ByteArray,
    )

    private val algorithms: List<() -> Algorithm> = listOf(
        { Sha1().let { h -> Algorithm("SHA-1", { d, o, l -> h.update(d, o, l) }, h::digest) } },
        { Sha256().let { h -> Algorithm("SHA-256", { d, o, l -> h.update(d, o, l) }, h::digest) } },
        { Sha512().let { h -> Algorithm("SHA-512", { d, o, l -> h.update(d, o, l) }, h::digest) } },
    )

    private val data = ByteArray(1000) { (it * 31).toByte() }

    private fun oneShot(create: () -> Algorithm, offset: Int = 0, length: Int = data.size): ByteArray =
        create().run {
            update(data, offset, length)
            digest()
        }

    @Test
    fun aBadSliceIsRejectedAndLeavesTheStateAlone() {
        val bad = listOf(
            -1 to 1, 0 to -1, 0 to 1001, 1000 to 1, 1001 to 0, 1 to Int.MAX_VALUE,
            Int.MAX_VALUE to 1, Int.MAX_VALUE to Int.MAX_VALUE, Int.MIN_VALUE to Int.MIN_VALUE, -5 to 10,
        )
        for (create in algorithms) {
            val expected = oneShot(create)
            val h = create()
            h.update(data, 0, 77)
            for ((offset, length) in bad) {
                assertFailsWith<IndexOutOfBoundsException>("${h.name} $offset $length") { h.update(data, offset, length) }
            }
            h.update(data, 1000, 0)
            h.update(data, 77, 923)
            assertContentEquals(expected, h.digest(), h.name)
        }
    }

    @Test
    fun splittingTheInputDoesNotChangeTheDigest() {
        for (create in algorithms) {
            for (length in listOf(0, 1, 55, 56, 63, 64, 65, 111, 112, 127, 128, 129, 1000)) {
                val expected = oneShot(create, 0, length)
                for (step in listOf(1, 7, 64, 100, 128, 200)) {
                    val h = create()
                    for (at in 0 until length step step) h.update(data, at, minOf(step, length - at))
                    assertContentEquals(expected, h.digest(), "${h.name} length $length step $step")
                }
            }
        }
    }

    @Test
    fun paddingAtTheBlockBoundary() {
        // Reference values from Python's hashlib, for the lengths where the padding spills over.
        for ((length, sha1, sha256Start, sha512Start) in REFERENCE) {
            val a = ByteArray(length) { 'a'.code.toByte() }
            assertEquals(sha1, Hex.encode(Sha1.hash(a)))
            assertEquals(sha256Start, Hex.encode(Sha256.hash(a)).take(32))
            assertEquals(sha512Start, Hex.encode(Sha512.hash(a)).take(32))
        }
    }

    @Test
    fun anInstanceComputesOneDigest() {
        for (create in algorithms) {
            val h = create()
            h.digest()
            assertFailsWith<IllegalStateException> { h.digest() }
            assertFailsWith<IllegalStateException> { h.update(data, 0, 1) }
        }
    }

    private data class Reference(val length: Int, val sha1: String, val sha256Start: String, val sha512Start: String)

    private companion object {
        val REFERENCE = listOf(
            Reference(55, "c1c8bbdc22796e28c0e15163d20899b65621d65a", "9f4390f8d30c2dd92ec9f095b65e2b9a", "b0220c772cbf6c1822e2cb38a437d0e1"),
            Reference(56, "c2db330f6083854c99d4b5bfb6e8f29f201be699", "b35439a4ac6f0948b6d6f9e3c6af0f5f", "962b64aae357d2a4fee3ded8b539bdc9"),
            Reference(64, "0098ba824b5c16427bd7a1122a5a442a25ec644d", "ffe054fe7ae0cb6dc65c3af9b61d5209", "01d35c10c6c38c2dcf48f7eebb3235fb"),
            Reference(111, "ac877859d427d9192054eea8feb3b8a403ef83a5", "6374f73208854473827f6f6a3f43b1f5", "fa9121c7b32b9e01733d034cfc78cbf6"),
            Reference(112, "689993727ba37386bb032495e9dbdfb4dd1ba744", "f54353008a2553262ecdc4a34749563b", "c01d080efd492776a1c43bd23dd99d0a"),
            Reference(119, "ee971065aaa017e0632a8ca6c77bb3bf8b1dfc56", "31eba51c313a5c08226adf18d4a359cf", "130396a75cb483f2eee8c56d8a668bb3"),
            Reference(120, "f34c1488385346a55709ba056ddd08280dd4c6d6", "2f3d335432c70b580af0e8e1b3674a7c", "f241de612b01aa2fa3cf01531d2a8e5e"),
            Reference(128, "ad5b3fdbcb526778c2839d2f151ea753995e26a0", "6836cf13bac400e9105071cd6af47084", "b73d1929aa615934e61a871596b3f3b3"),
        )
    }
}
