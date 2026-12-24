package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.ScriptedTransport
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NatPmpTest {
    private val gateway = "192.168.1.1"

    /** A map answer that echoes the opcode and private port of [request]. */
    private fun grant(request: ByteArray, external: Int, lifetime: Int = 3600, result: Int = 0): ByteArray {
        val reply = ByteArray(16)
        reply[1] = (request[1] + 128).toByte()
        reply[3] = result.toByte()
        request.copyInto(reply, 8, 4, 6)
        reply[10] = (external shr 8).toByte(); reply[11] = external.toByte()
        reply[14] = (lifetime shr 8).toByte(); reply[15] = lifetime.toByte()
        return reply
    }

    private fun client(udp: ScriptedTransport) = NatPmp(udp, gateway, maxAttempts = 2, retryStepMs = 20)

    @Test
    fun theGrantIsWhatTheGatewaySays() = runBlocking {
        val udp = ScriptedTransport { deliver(grant(it.data, 7001, lifetime = 600), gateway, 5351) }
        assertEquals(NatPmp.MapGrant(tcp = true, internalPort = 6881, externalPort = 7001, lifetimeSeconds = 600), client(udp).map(6881, 6881, tcp = true))
        assertTrue(udp.sent.all { it.host == gateway && it.port == 5351 })
    }

    @Test
    fun onlyTheGatewayItselfIsBelieved() = runBlocking {
        val spoofed = ScriptedTransport {
            deliver(grant(it.data, 1111), gateway, 5352) // another program there
            deliver(grant(it.data, 2222), "192.168.1.9", 5351) // another host
            deliver(grant(it.data, 3333).also { r -> r[1] = 129.toByte() }, gateway, 5351) // the answer for UDP
            deliver(grant(it.data, 4444).also { r -> r[9]++ }, gateway, 5351) // for another port of ours
        }
        assertNull(client(spoofed).map(6881, 6881, tcp = true))

        val mixed = ScriptedTransport {
            deliver(grant(it.data, 1111), gateway, 5352)
            deliver(grant(it.data, 7001), gateway, 5351)
        }
        assertEquals(7001, client(mixed).map(6881, 6881, tcp = true)?.externalPort)
    }

    @Test
    fun aRefusalIsNoGrant() = runBlocking {
        assertNull(client(ScriptedTransport { deliver(grant(it.data, 6881, result = 2), gateway, 5351) }).map(6881, 6881, tcp = false))
        assertNull(client(ScriptedTransport { deliver(grant(it.data, 0), gateway, 5351) }).map(6881, 6881, tcp = false))
    }
}
