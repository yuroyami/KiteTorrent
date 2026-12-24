package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.dht.FakeNetwork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Many connections, hostile ones among them, on one socket. */
class UtpManagerTest {
    private val network = FakeNetwork()
    private val us = FakeNetwork.address(1)
    private val accepted = Channel<UtpStream>(Channel.UNLIMITED)

    private fun test(limits: UtpLimits = UtpLimits(), block: suspend CoroutineScope.(UtpSocketManager) -> Unit) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val manager = UtpSocketManager(network.host(us), scope, limits)
            manager.onIncomingConnection = { accepted.send(it) }
            manager.start()
            withTimeout(30_000) { block(manager) }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun peer(n: Int, port: Int = FakeNetwork.PORT, connectionId: Int = 100, seq: Int = 1) =
        UtpPeer(network.host(FakeNetwork.address(n), port), us, connectionId = connectionId, seq = seq)

    private suspend fun until(condition: suspend () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(10) }

    @Test
    fun hostsWithTheSamePortAndIdAreKeptApart() = test { manager ->
        val alice = peer(2).also { it.open() }
        val fromAlice = accepted.receive()
        val mallory = peer(3).also { it.open() }
        val fromMallory = accepted.receive()
        assertEquals(2, manager.numStreams())

        alice.data(byteArrayOf(1, 2, 3))
        mallory.data(byteArrayOf(7, 8, 9))
        assertContentEquals(byteArrayOf(1, 2, 3), fromAlice.readExactly(3))
        assertContentEquals(byteArrayOf(7, 8, 9), fromMallory.readExactly(3))

        // a third host with alice's port, id and numbers
        val eve = peer(4).also { it.theirNext = alice.theirNext }
        eve.data(byteArrayOf(66), seq = alice.seq + 1)
        eve.send(UtpType.ST_STATE, seq = alice.seq)
        eve.send(UtpType.ST_RESET)
        eve.send(UtpType.ST_FIN, seq = alice.seq + 1)
        assertTrue(eve.hearsNothing())
        alice.data(byteArrayOf(4), seq = alice.seq + 1)
        assertContentEquals(byteArrayOf(4), fromAlice.readExactly(1))

        // while a reset from the host itself is heard
        alice.send(UtpType.ST_RESET)
        assertFailsWith<UtpResetException> { fromAlice.readExactly(1) }
        assertTrue(!fromMallory.isClosed)
    }

    @Test
    fun aResetThatAcknowledgesWhatWasNeverSentIsIgnored() = test {
        val peer = peer(2).also { it.open() }
        val stream = accepted.receive()
        for (offset in listOf(5, 1000, 0x8000)) peer.send(UtpType.ST_RESET, ack = peer.theirNext + offset)
        peer.data(byteArrayOf(1))
        assertContentEquals(byteArrayOf(1), stream.readExactly(1))
    }

    @Test
    fun aSynAloneIsNotAConnection() = test(UtpLimits(halfOpen = 16, halfOpenPerHost = 4, halfOpenMillis = 1_500)) { manager ->
        val single = peer(2)
        repeat(200) { single.send(UtpType.ST_SYN, id = 2 * it) }
        until { manager.numStreams() == 4 }
        // made up addresses that nobody answers from
        repeat(300) { peer(10 + it).send(UtpType.ST_SYN) }
        until { manager.numStreams() == 16 }

        // someone real still gets in, with all places taken
        val real = peer(3)
        real.open()
        assertNotNull(withTimeoutOrNull(5_000) { accepted.receive() })
        until { manager.numStreams() == 1 }
        assertNull(accepted.tryReceive().getOrNull())
    }

    @Test
    fun oneHostCannotTakeAllThePlaces() = test(UtpLimits(acceptedPerHost = 3)) { manager ->
        val host = network.host(FakeNetwork.address(2))
        repeat(3) { UtpPeer(host, us, connectionId = 10 * it).open() }
        UtpPeer(host, us, connectionId = 77).send(UtpType.ST_SYN)
        peer(3).open()
        until { manager.numStreams() == 4 }
        repeat(4) { accepted.receive() }
    }

    @Test
    fun aRepeatedSynIsAnsweredTheSameWay() = test { manager ->
        val peer = peer(2)
        peer.send(UtpType.ST_SYN)
        val first = peer.next().header
        peer.send(UtpType.ST_SYN) // the answer got lost
        val second = peer.next().header
        assertEquals(first.seqNr to first.ackNr, second.seqNr to second.ackNr)
        assertEquals(1, manager.numStreams())
    }

    @Test
    fun datagramsNobodyWantsAreDropped() = test { manager ->
        val noise = network.host(FakeNetwork.address(9))
        val random = Random(1)
        repeat(20_000) { noise.send(random.nextBytes(random.nextInt(60)), us, FakeNetwork.PORT) }
        // the DHT is not there yet, so nothing of this waits for it
        until { network.isIdle(us) }
        val dht = manager.dhtTransport()
        assertNull(withTimeoutOrNull(200) { dht.receive() })
        // later, a reader that does not keep up gets the newest ones
        repeat(5_000) { noise.send("d$it".encodeToByteArray(), us, FakeNetwork.PORT) }
        until { network.isIdle(us) }
        delay(50)
        var last = ""
        var count = 0
        while (true) {
            last = withTimeoutOrNull(200) { dht.receive() }?.data?.decodeToString() ?: break
            count++
        }
        assertTrue(count in 1..512, "$count")
        assertEquals("d4999", last)
        assertTrue(manager.numStreams() <= UtpLimits().halfOpenPerHost, "some noise looks like a SYN")
    }

    @Test
    fun closingTheManagerClosesItsStreams() = test { manager ->
        val peers = listOf(peer(2), peer(3))
        val streams = peers.map { it.open(); accepted.receive() }
        val readers = streams.map { async { runCatching { it.readExactly(1) } } }
        val closing = launch { manager.close() }
        for (peer in peers) {
            val fin = peer.next { it.header.type == UtpType.ST_FIN }.header
            assertEquals(peer.theirNext, fin.seqNr)
            peer.send(UtpType.ST_STATE, ack = fin.seqNr)
        }
        closing.join()
        assertTrue(readers.awaitAll().all { it.exceptionOrNull() is UtpEofException })
        assertTrue(streams.all { it.isClosed })
        assertEquals(0, manager.numStreams())
    }

    @Test
    fun aClosingStreamStaysReachable() = test { manager ->
        val peer = peer(2).also { it.open() }
        val stream = accepted.receive()
        manager.disconnect(stream)
        val fin = peer.next { it.header.type == UtpType.ST_FIN }.header
        assertEquals(1, manager.numStreams())
        // the peer still sends, and gets its acknowledgements
        peer.data(byteArrayOf(1, 2))
        peer.nextAck(peer.seq)
        peer.send(UtpType.ST_STATE, ack = fin.seqNr)
        until { manager.numStreams() == 0 }
    }

    @Test
    fun managersTalkToEachOtherByName() = test { manager ->
        val them = FakeNetwork.address(2)
        network.names["peer.example"] = them
        val otherScope = CoroutineScope(Dispatchers.Default + Job())
        val other = UtpSocketManager(network.host(them), otherScope)
        val incoming = CompletableDeferred<UtpStream>()
        other.onIncomingConnection = { incoming.complete(it) }
        other.start()
        val out = manager.connect("peer.example", FakeNetwork.PORT)
        val back = incoming.await()
        // both close at the same time
        val payload = Random(3).nextBytes(300_000)
        launch { out.write(payload); back.write(payload) }
        assertContentEquals(payload, back.readExactly(payload.size))
        assertContentEquals(payload, out.readExactly(payload.size))
        launch { manager.disconnect(out) }
        launch { other.disconnect(back) }
        until { manager.numStreams() == 0 && other.numStreams() == 0 }
        otherScope.cancel()
    }
}
