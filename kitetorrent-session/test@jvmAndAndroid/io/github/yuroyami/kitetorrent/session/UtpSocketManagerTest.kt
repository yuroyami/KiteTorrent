package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.UtpHeader
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.UtpStream
import io.github.yuroyami.kitetorrent.session.net.UtpType
import io.github.yuroyami.kitetorrent.session.net.bindUdp
import io.github.yuroyami.kitetorrent.session.net.buildUtpPacket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The [UtpSocketManager] demultiplexer in isolation: an active open through manager
 * A reaches manager B as an incoming connection, bytes flow both ways across the
 * two demuxed streams, and the DHT-side transport sees non-uTP datagrams.
 */
class UtpSocketManagerTest {

    @Test
    fun managersConnectAcceptAndExchangeBytes() = liveTest { runtime, _ ->
        val workers = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val a = UtpSocketManager(runtime.bindUdp(0), workers)
            val b = UtpSocketManager(runtime.bindUdp(0), workers)
            val accepted = CompletableDeferred<UtpStream>()
            b.onIncomingConnection = { accepted.complete(it) }
            a.start()
            b.start()

            val payload = ByteArray(40_000) { ((it * 19 + 3) and 0xff).toByte() }
            withTimeout(15_000) {
                val toB = a.connect("127.0.0.1", b.localPort)
                val fromA = accepted.await()

                // A → B
                workers.launch { toB.write(payload) }
                val got = fromA.readExactly(payload.size)
                assertTrue(got.contentEquals(payload), "A→B bytes must survive the demux")

                // B → A (the reverse direction over the same streams)
                workers.launch { fromA.write(payload) }
                val back = toB.readExactly(payload.size)
                assertTrue(back.contentEquals(payload), "B→A bytes must survive the demux")
            }
            assertEquals(1, a.numStreams())
            assertEquals(1, b.numStreams())
        } finally {
            workers.cancel()
        }
    }

    /** Sends what is ready only when [gate] opens, like a thread that has to wait for its turn. */
    private class SlowTransport(private val network: ScriptedTransport, private val gate: CompletableDeferred<Unit>) : DatagramTransport by network {
        val waiting = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()

        override suspend fun sendIf(isCurrent: () -> Boolean, data: ByteArray, host: String, port: Int) {
            waiting.complete(Unit)
            gate.await()
            network.sendIf(isCurrent, data, host, port)
            done.complete(Unit)
        }
    }

    @Test
    fun whatWasReadyBeforeTheWayChangedIsNotSentAfterIt() = liveTest { _, scope ->
        // A new connection, and the answer to a packet that belongs to none.
        for (begin in listOf<suspend (UtpSocketManager, ScriptedTransport) -> Unit>(
            { manager, _ -> val _ = manager.connect("10.0.0.1", 1) },
            { _, network ->
                val header = UtpHeader(UtpType.ST_DATA, connectionId = 7, timestampMicros = 0, timestampDiffMicros = 0, wndSize = 0, seqNr = 1, ackNr = 1)
                network.deliver(buildUtpPacket(header, ByteArray(1)), "10.0.0.1", 1)
            },
        )) {
            val network = ScriptedTransport()
            val gate = CompletableDeferred<Unit>()
            val slow = SlowTransport(network, gate)
            val manager = UtpSocketManager(slow, scope)
            manager.start()
            val job = scope.launch { runCatching { begin(manager, network) } }
            slow.waiting.await()
            manager.abortAll()
            gate.complete(Unit)
            slow.done.await()
            job.join()
            manager.close(0)
            assertEquals(0, network.sent.size)
        }
    }
}
