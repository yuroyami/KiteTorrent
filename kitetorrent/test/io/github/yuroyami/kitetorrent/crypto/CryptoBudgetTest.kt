package io.github.yuroyami.kitetorrent.crypto

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * The latency budget of the public key operations, the same on every target. A DHT node and a peer
 * handshake run these inline, and on JavaScript they hold the event loop, so one that needs longer
 * than this is a defect and not a slow test. Do not raise the budget to make a target pass.
 */
class CryptoBudgetTest {

    private fun within(name: String, operation: () -> Unit) {
        // The best of a few runs: the first one also pays for class loading and JIT warm-up, and a
        // shared machine can stall any single run.
        val best = (1..5).minOf { TimeSource.Monotonic.markNow().also { operation() }.elapsedNow() }
        println("$name: $best")
        assertTrue(best <= BUDGET, "$name took $best, the budget is $BUDGET")
    }

    @Test
    fun ed25519() {
        val seed = ByteArray(32) { it.toByte() }
        val (publicKey, privateKey) = Ed25519.createKeypair(seed)
        val message = ByteArray(1000) { it.toByte() }
        val signature = Ed25519.sign(message, publicKey, privateKey)
        within("Ed25519 key pair") { Ed25519.createKeypair(seed) }
        within("Ed25519 sign") { Ed25519.sign(message, publicKey, privateKey) }
        within("Ed25519 verify") { assertTrue(Ed25519.verify(signature, message, publicKey)) }
    }

    @Test
    fun diffieHellman() {
        val remote = DhKeyExchange.random().publicKey
        val exchange = DhKeyExchange.random()
        within("Diffie-Hellman key pair") { DhKeyExchange.random() }
        within("Diffie-Hellman exchange") { exchange.computeSecret(remote) }
    }

    private companion object {
        val BUDGET = 100.milliseconds
    }
}
