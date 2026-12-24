package io.github.yuroyami.kitetorrent.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * MSE/PE Diffie-Hellman ([DhKeyExchange]). The core property is that both peers
 * derive the same shared secret, mirroring libtorrent's `dh_key_exchange`.
 */
class DhKeyExchangeTest {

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
        val primeMinusOne = DhKeyExchange.PRIME.toFixedBytes(96).also { it[95] = (it[95] - 1).toByte() }
        val bad = listOf(
            ByteArray(0),
            ByteArray(96),
            byteArrayOf(1),
            primeMinusOne,
            DhKeyExchange.PRIME.toFixedBytes(96),
            ByteArray(96) { -1 },
            ByteArray(97) { 1 },
        )
        for (secret in bad) assertFailsWith<IllegalArgumentException> { DhKeyExchange.fromSecret(secret) }
        // The two ends of the range are allowed.
        assertEquals(4, DhKeyExchange.fromSecret(byteArrayOf(2)).publicKey.last())
        DhKeyExchange.fromSecret(primeMinusOne.also { it[95] = (it[95] - 1).toByte() })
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
