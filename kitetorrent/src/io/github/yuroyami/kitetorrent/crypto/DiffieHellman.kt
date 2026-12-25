// Derived from libtorrent 2.0.12: src/pe_crypto.cpp
// Copyright (c) 2007, Un Shyam
// Copyright (c) 2011, 2014-2019, Arvid Norberg
// Copyright (c) 2016-2018, Alden Torres
// Copyright (c) 2016, Andrei Kurushin
// Copyright (c) 2016, 2018, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

import io.github.yuroyami.kitetorrent.Hex

/**
 * Diffie-Hellman key exchange for BitTorrent Message Stream Encryption (MSE/PE), the counterpart
 * of `dh_key_exchange` in libtorrent's `src/pe_crypto.cpp`.
 *
 * MSE fixes the group: a 768-bit safe prime P and generator g = 2. Each peer picks a random secret
 * `x`, publishes `g^x mod P` (96 bytes, big-endian, left-padded with zeros) and derives
 * `remote^x mod P`. Both peers arrive at the same value.
 *
 * The exponentiation takes the same steps for every secret, see `ModExp768`. MSE is obfuscation: a
 * 768-bit group and an unauthenticated exchange do not replace TLS.
 *
 * Call [destroy] when the handshake is over, so the secret does not stay in memory.
 *
 * ### Ownership
 * One owner at a time: it takes no lock, so calls must not overlap. In the session module that is
 * the handshake it is made for.
 */
public class DhKeyExchange private constructor(private val secret: ByteArray) {

    private val ownPublicKey: ByteArray = GROUP.pow(GENERATOR, secret)

    /** This peer's public key: `g^secret mod P`, exactly 96 bytes (big-endian). This is a copy. */
    public val publicKey: ByteArray get() = ownPublicKey.copyOf()

    private var destroyed = false

    /**
     * Compute the shared secret `remote^secret mod P` as 96 big-endian bytes.
     *
     * @throws IllegalArgumentException if [remotePublicKey] is not 96 bytes or is outside `[2, P-2]`.
     *   Such a key collapses the shared secret into a tiny subgroup and would let a man in the middle
     *   pin it (libtorrent's `compute_secret` returns false).
     */
    public fun computeSecret(remotePublicKey: ByteArray): ByteArray {
        check(!destroyed) { "the key exchange was destroyed" }
        require(remotePublicKey.size == KEY_LEN) {
            "remote public key must be $KEY_LEN bytes, was ${remotePublicKey.size}"
        }
        require(inRange(remotePublicKey)) { "degenerate remote public key rejected" }
        return GROUP.pow(remotePublicKey, secret)
    }

    /** Overwrite the secret. [computeSecret] fails afterwards; [publicKey] stays readable. */
    public fun destroy() {
        destroyed = true
        secret.fill(0)
    }

    public companion object {
        /** Size of public keys and the shared secret, in bytes (768 bits). */
        public const val KEY_LEN: Int = 96

        /** The MSE prime P, big-endian, identical to libtorrent's `dh_prime` (`src/pe_crypto.cpp`). */
        private val PRIME: ByteArray = Hex.decode(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
                "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
                "4FE1356D6D51C245E485B576625E7EC6F44C42E9A63A36210000000000090563"
        )

        private val GROUP = ModExp768(PRIME)
        private val GENERATOR = ByteArray(KEY_LEN).also { it[KEY_LEN - 1] = 2 }

        /**
         * Create an exchange with a fresh secret, uniform over `[2, P-2]`. A candidate outside that
         * range is drawn again rather than reduced, so the distribution stays even.
         */
        public fun random(rng: SecureRandom = SystemRandom): DhKeyExchange {
            while (true) {
                val secret = rng.nextBytes(KEY_LEN)
                if (inRange(secret)) return DhKeyExchange(secret)
            }
        }

        /**
         * Create an exchange from an explicit big-endian secret, at most [KEY_LEN] bytes. This exists
         * for fixed test vectors; live connections use [random].
         *
         * @throws IllegalArgumentException if the secret is outside `[2, P-2]`. Zero and one publish
         *   the keys 1 and 2, which give the secret away.
         */
        public fun fromSecret(secret: ByteArray): DhKeyExchange {
            require(secret.size in 1..KEY_LEN) { "secret must be 1 to $KEY_LEN bytes, was ${secret.size}" }
            val padded = ByteArray(KEY_LEN)
            secret.copyInto(padded, KEY_LEN - secret.size)
            require(inRange(padded)) { "secret is outside the private range" }
            return DhKeyExchange(padded)
        }

        /** Whether the 96-byte [value] is in `[2, P-2]`, without branching on its bytes. */
        private fun inRange(value: ByteArray): Boolean {
            // Both subtractions borrow exactly when value < P - 1 and value >= 2.
            var upperBorrow = 0
            var lowerBorrow = 0
            for (i in KEY_LEN - 1 downTo 0) {
                val v = value[i].toInt() and 0xff
                val primeMinusOne = (PRIME[i].toInt() and 0xff) - if (i == KEY_LEN - 1) 1 else 0
                val two = if (i == KEY_LEN - 1) 2 else 0
                upperBorrow = ((v - primeMinusOne - upperBorrow) shr 8) and 1
                lowerBorrow = ((v - two - lowerBorrow) shr 8) and 1
            }
            return upperBorrow == 1 && lowerBorrow == 0
        }
    }
}
