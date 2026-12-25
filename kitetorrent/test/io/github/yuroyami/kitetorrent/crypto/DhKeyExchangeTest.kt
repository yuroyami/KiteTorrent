package io.github.yuroyami.kitetorrent.crypto

import io.github.yuroyami.kitetorrent.Hex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * MSE/PE Diffie-Hellman ([DhKeyExchange]). The core property is that both peers
 * derive the same shared secret, mirroring libtorrent's `dh_key_exchange`.
 */
class DhKeyExchangeTest {

    /** The MSE prime minus [n], with the prime written out again rather than read from the code. */
    private fun primeMinus(n: Int): ByteArray = Hex.decode(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
            "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
            "4FE1356D6D51C245E485B576625E7EC6F44C42E9A63A36210000000000090563"
    ).also { it[95] = (it[95] - n).toByte() }

    @Test
    fun matchesAnIndependentImplementation() {
        // 20 public keys and shared secrets, folded into one digest. The expected digest comes from
        // the same loop over Python's pow(). The last two use the largest secret and remote key.
        fun bytes(tag: Int, i: Int): ByteArray =
            (0..2).map { Sha256.hash(byteArrayOf(tag.toByte(), i.toByte(), it.toByte())) }
                .reduce { a, b -> a + b }
                .also { it[0] = (it[0].toInt() and 0x7f).toByte() }

        val all = Sha256()
        for (i in 0 until 20) {
            val secret = if (i == 18) primeMinus(2) else bytes(1, i)
            val remote = if (i == 19) primeMinus(2) else bytes(2, i)
            val dh = DhKeyExchange.fromSecret(secret)
            all.update(dh.publicKey).update(dh.computeSecret(remote))
        }
        assertEquals("69044a02385aca04c8e4442b34f1375fbbb5e5e5b4b6903d5ef0c1680b0d0c80", Hex.encode(all.digest()))

        val dh = DhKeyExchange.fromSecret(byteArrayOf(2))
        for (bad in listOf(primeMinus(1), primeMinus(0), ByteArray(96) { -1 })) {
            assertFailsWith<IllegalArgumentException> { dh.computeSecret(bad) }
        }
    }

    @Test
    fun destroyWipesTheSecretAndKeepsTheCallersCopy() {
        val secret = ByteArray(96) { 9 }
        val dh = DhKeyExchange.fromSecret(secret)
        val publicKey = dh.publicKey.copyOf()
        dh.destroy()
        assertFailsWith<IllegalStateException> { dh.computeSecret(publicKey) }
        assertTrue(dh.publicKey.contentEquals(publicKey))
        assertTrue(secret.all { it.toInt() == 9 })
    }

    @Test
    fun publicKeyIs96Bytes() {
        val dh = DhKeyExchange.random(SeededRandom(1))
        assertEquals(96, dh.publicKey.size)
    }

    @Test
    fun sharedSecretAgreement() {
        val alice = DhKeyExchange.random(SeededRandom(42))
        val bob = DhKeyExchange.random(SeededRandom(1337))

        val secretA = alice.computeSecret(bob.publicKey)
        val secretB = bob.computeSecret(alice.publicKey)

        assertEquals(96, secretA.size)
        assertTrue(secretA.contentEquals(secretB))
    }

    @Test
    fun deterministicFromSecret() {
        // Same secret bytes -> same public key (g^x mod P is a pure function of x).
        val secret = ByteArray(96) { (it + 1).toByte() }
        val a = DhKeyExchange.fromSecret(secret)
        val b = DhKeyExchange.fromSecret(secret)
        assertTrue(a.publicKey.contentEquals(b.publicKey))

        // And the exchange still agrees with a different peer.
        val other = DhKeyExchange.random(SeededRandom(9))
        assertTrue(
            a.computeSecret(other.publicKey).contentEquals(other.computeSecret(a.publicKey))
        )
    }

    @Test
    fun rejectsDegenerateRemoteKey() {
        val dh = DhKeyExchange.random(SeededRandom(5))
        // remote public key of 1 is in the forbidden range [.. , 1] -> rejected
        val one = ByteArray(96).also { it[95] = 1 }
        assertFailsWith<IllegalArgumentException> { dh.computeSecret(one) }
        // zero is also rejected
        val zero = ByteArray(96)
        assertFailsWith<IllegalArgumentException> { dh.computeSecret(zero) }
    }

    @Test
    fun rejectsWrongSizeKey() {
        val dh = DhKeyExchange.random(SeededRandom(5))
        assertFailsWith<IllegalArgumentException> { dh.computeSecret(ByteArray(95)) }
    }

    @Test
    fun generatorPublicKeyMatchesManualModPow() {
        // With secret = 10, the public key is 2^10 = 0x0400, left-padded to 96 bytes.
        val dh = DhKeyExchange.fromSecret(byteArrayOf(10))
        val expected = ByteArray(96).also { it[94] = 4 }
        assertTrue(dh.publicKey.contentEquals(expected))
    }

    @Test
    fun rejectsSecretsOutsideThePrivateRange() {
        val bad = listOf(
            ByteArray(0),
            ByteArray(96),
            byteArrayOf(1),
            primeMinus(1),
            primeMinus(0),
            ByteArray(96) { -1 },
            ByteArray(97) { 1 },
        )
        for (secret in bad) assertFailsWith<IllegalArgumentException> { DhKeyExchange.fromSecret(secret) }
        // The two ends of the range are allowed.
        assertEquals(4, DhKeyExchange.fromSecret(byteArrayOf(2)).publicKey.last())
        DhKeyExchange.fromSecret(primeMinus(2))
    }

    @Test
    fun drawsAgainWhenTheGeneratorReturnsADegenerateSecret() {
        // Zero, then a value above the prime, then a usable secret.
        val draws = ArrayDeque(listOf(ByteArray(96), ByteArray(96) { -1 }, ByteArray(96) { 7 }))
        val scripted = object : SecureRandom {
            override fun nextBytes(dest: ByteArray) {
                draws.removeFirst().copyInto(dest)
            }
        }
        val expected = DhKeyExchange.fromSecret(ByteArray(96) { 7 })
        assertTrue(DhKeyExchange.random(scripted).publicKey.contentEquals(expected.publicKey))
        assertTrue(draws.isEmpty())
    }
}
