package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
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

    /** Hands out what has come only when [gate] opens. */
    private class SlowReceiver(private val network: ScriptedTransport, private val gate: CompletableDeferred<Unit>) : DatagramTransport by network {
        val read = CompletableDeferred<Unit>()

        override suspend fun <T> receiveWith(tag: () -> T): Pair<UdpPacket, T> = network.receiveWith(tag).also {
            read.complete(Unit)
            gate.await()
        }
    }

    @Test
    fun whatCameBeforeTheWayChangedIsNotHeardAfterIt() = liveTest { _, scope ->
        val syn = buildUtpPacket(UtpHeader(UtpType.ST_SYN, connectionId = 7, timestampMicros = 0, timestampDiffMicros = 0, wndSize = 1000, seqNr = 1, ackNr = 0), ByteArray(0))
        val unknown = buildUtpPacket(UtpHeader(UtpType.ST_DATA, connectionId = 9, timestampMicros = 0, timestampDiffMicros = 0, wndSize = 1000, seqNr = 1, ackNr = 0), ByteArray(3))
        for (packet in listOf(syn, unknown, "d1:q4:pinge".encodeToByteArray())) {
            val network = ScriptedTransport()
            val gate = CompletableDeferred<Unit>()
            val slow = SlowReceiver(network, gate)
            val manager = UtpSocketManager(slow, scope)
            val dht = manager.dhtTransport()
            manager.onIncomingConnection = {}
            network.deliver(packet, "10.0.0.9", 7)
            manager.start()
            slow.read.await()
            manager.abortAll()
            gate.complete(Unit)
            assertNull(withTimeoutOrNull(200) { dht.receive() })
            assertEquals(0, manager.numStreams())
            assertEquals(emptyList(), network.sent)
            // and what comes the new way is
            network.deliver("d1:q4:ponge".encodeToByteArray(), "10.0.0.9", 7)
            assertEquals("d1:q4:ponge", withTimeout(5_000) { dht.receive() }.data.decodeToString())
            manager.close(0)
        }
    }

    @Test
    fun theDhtDoesNotGetWhatWaitedWhenTheWayChanged() = liveTest { _, scope ->
        val network = ScriptedTransport()
        val manager = UtpSocketManager(network, scope)
        val dht = manager.dhtTransport()
        manager.start()
        // the second is read only after the first has been put where the DHT finds it
        repeat(2) { network.deliver("d1:q4:pinge".encodeToByteArray(), "10.0.0.9", 7) }
        assertEquals("d1:q4:pinge", withTimeout(5_000) { dht.receive() }.data.decodeToString())
        delay(100)
        manager.abortAll()
        assertNull(withTimeoutOrNull(200) { dht.receive() })
        manager.close(0)
    }

    @Test
    fun newStreamsComeAndGoAfterTheWayHasChanged() = liveTest { runtime, scope ->
        val accepted = Channel<UtpStream>(10)
        val (a, b) = List(2) {
            UtpSocketManager(runtime.bindUdp(0, host = "127.0.0.1"), scope).also {
                it.onIncomingConnection = { stream -> accepted.send(stream) }
                it.start()
            }
        }
        a.abortAll()
        b.abortAll()
        for ((from, to) in listOf(a to b, b to a)) withTimeout(10_000) {
            from.connect("127.0.0.1", to.localPort).write(ByteArray(5000) { 1 })
            assertEquals(5000, accepted.receive().readExactly(5000).size)
        }
        a.close(0)
        b.close(0)
    }

    @Test
    fun aSocketTakesTheWayThatWasOpenBeforeItAsked() = liveTest { runtime, _ ->
        val a = runtime.bindUdp(0, host = "127.0.0.1")
        val b = runtime.bindUdp(0, host = "127.0.0.1")
        a.block()
        a.sendIf({ a.goDirect(); true }, ByteArray(3), "127.0.0.1", b.localPort)
        assertNull(withTimeoutOrNull(300) { b.receive() }, "it was made while nothing was allowed out")

        a.block()
        var way = "old"
        b.send(ByteArray(4), "127.0.0.1", a.localPort)
        val came = withTimeoutOrNull(1000) { a.receiveWith { way.also { way = "new"; a.goDirect() } } }
        assertNotEquals("new", came?.second, "it came before the new way was open")

        // the way closes after the question, and before the look at it
        a.goDirect()
        b.send(ByteArray(4), "127.0.0.1", a.localPort)
        assertNull(withTimeoutOrNull(1000) { a.receiveWith { a.block() } }, "it came a way that is closed by now")
        a.close()
        b.close()
    }
}
