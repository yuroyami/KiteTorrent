package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.dht.FakeNetwork
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
        assertTrue(eve.hearsNothing { it.header.type != UtpType.ST_RESET })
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
        // in 20,000 tries one or two guess the 16 bits that open a connection
        assertTrue(manager.numStreams() <= UtpLimits().halfOpenPerHost + 3, "some noise looks like a SYN: ${manager.stats()}")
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

    @Test
    fun forgedSynsDoNotKeepTheirVictimOut() = test(UtpLimits(halfOpen = 16, halfOpenPerHost = 4)) { manager ->
        val victim = network.host(FakeNetwork.address(2))
        val address = FakeNetwork.address(2)
        // it does not know of these, and gets the answers to them
        repeat(50) { network.deliver(syn(id = 1000 + 2 * it, seq = it), address to FakeNetwork.PORT, us to FakeNetwork.PORT) }
        until { manager.stats().halfOpen == 4 }
        val real = UtpPeer(victim, us, connectionId = 100, seq = 777)
        repeat(50) { if (it % 10 == 0) delay(1); victim.inbox.tryReceive() }
        delay(100)
        while (victim.inbox.tryReceive().isSuccess) { /* answers to the forged ones */ }
        real.open()
        val stream = accepted.receive()
        real.data(byteArrayOf(5, 6))
        assertContentEquals(byteArrayOf(5, 6), stream.readExactly(2))
        stream.write(byteArrayOf(7))
        assertContentEquals(byteArrayOf(7), real.next { it.header.type == UtpType.ST_DATA }.payload)
        assertEquals(4, manager.stats().halfOpen)
        assertEquals(5, manager.stats().streams)
    }

    @Test
    fun aFloodOfSynsKeepsNobodyOut() = test(UtpLimits(halfOpen = 16)) { manager ->
        repeat(16) { peer(100 + it).send(UtpType.ST_SYN) }
        until { manager.stats().halfOpen == 16 }
        for (n in 1..20) {
            val real = peer(10 + n, seq = 0xffff)
            repeat(50) { peer(200 + it, port = n).send(UtpType.ST_SYN) }
            real.send(UtpType.ST_SYN)
            real.theirNext = real.next { it.header.type == UtpType.ST_STATE }.header.seqNr
            repeat(50) { peer(200 + it, port = n).send(UtpType.ST_SYN) }
            // its first packet gets lost, and the second is the one that shows who it is
            real.data(byteArrayOf(2), seq = 1)
            real.data(byteArrayOf(1), seq = 0)
            assertContentEquals(byteArrayOf(1, 2), accepted.receive().readExactly(2))
        }
        assertEquals(36, manager.stats().streams)
    }

    @Test
    fun anAnswerThatWasMadeUpMakesNoConnection() = test(UtpLimits(halfOpen = 0)) { manager ->
        val peer = peer(2)
        peer.send(UtpType.ST_SYN)
        peer.theirNext = peer.next().header.seqNr
        val right = peer.theirNext
        for (off in listOf(1, -1, 500)) {
            peer.theirNext = right + off
            peer.data(byteArrayOf(1), seq = 2)
        }
        delay(100)
        assertEquals(0, manager.stats().streams)
        val thief = peer(3).also { it.theirNext = right }
        thief.data(byteArrayOf(1), seq = 2)
        delay(100)
        assertEquals(0, manager.stats().streams, "the number is for one address")
        peer.theirNext = right
        peer.data(byteArrayOf(1), seq = 2)
        accepted.receive()
    }

    @Test
    fun thereIsAnEndToWhatIsAccepted() = test(UtpLimits(accepted = 3)) { manager ->
        repeat(3) { peer(10 + it).open() }
        val late = peer(20)
        late.send(UtpType.ST_SYN)
        assertTrue(late.hearsNothing())
        assertEquals(3, manager.numStreams())
    }

    @Test
    fun oneIpv6CustomerIsOneHost() = test(UtpLimits(acceptedPerHost = 2)) { manager ->
        suspend fun from(host: String) = UtpPeer(network.host(host), us)
        repeat(2) { from("2001:db8:1:1::${it + 1}").open() }
        val same = from("2001:db8:1:1:ffff::9")
        same.send(UtpType.ST_SYN)
        assertTrue(same.hearsNothing())
        from("2001:db8:1:2::1").open()
        assertEquals(3, manager.numStreams())
    }

    @Test
    fun withoutAListenerNobodyIsAccepted() = test { manager ->
        manager.onIncomingConnection = null
        val peer = peer(2)
        peer.send(UtpType.ST_SYN)
        assertTrue(peer.hearsNothing())
        assertEquals(0, manager.numStreams())
    }

    @Test
    fun aFailedConnectLeavesNothing() = test { manager ->
        assertNull(withTimeoutOrNull(200) { manager.connect(FakeNetwork.address(99), 1) })
        assertEquals(0, manager.numStreams())
        assertEquals(UtpStats(0, 0, 0, 0, 0, 0), manager.stats())
    }

    @Test
    fun whoAsksForAStreamThatIsGoneIsTold() = test { manager ->
        val peer = peer(2).also { it.open() }
        accepted.receive()
        peer.data(byteArrayOf(1), seq = 5) // so that it is there for sure
        val stranger = peer(3)
        stranger.data(byteArrayOf(1), seq = 7)
        val reset = stranger.next().header
        assertEquals(UtpType.ST_RESET, reset.type)
        assertEquals(stranger.connectionId + 1 to 7, reset.connectionId to reset.ackNr)
        stranger.send(UtpType.ST_RESET)
        assertTrue(stranger.hearsNothing(), "a reset gets no answer")
        repeat(5_000) { stranger.data(byteArrayOf(1)) }
        until { network.isIdle(us) }
        var answers = 0
        while (stranger.host.inbox.tryReceive().isSuccess) answers++
        assertTrue(answers <= 800, "$answers")
        assertEquals(1, manager.numStreams())
    }

    @Test
    fun whoeverClosesSecondDoesNotWait() = test { manager ->
        val otherScope = CoroutineScope(Dispatchers.Default + Job())
        val other = UtpSocketManager(network.host(FakeNetwork.address(2)), otherScope).also { it.start() }
        val out = other.connect(us, FakeNetwork.PORT)
        val back = accepted.receive()
        out.close()
        other.disconnect(out)
        until { other.numStreams() == 0 }
        withTimeout(1_500) { back.close() }
        otherScope.cancel()
    }

    @Test
    fun aHundredConnectionsLeaveNoJobs() = test { manager ->
        val job = SupervisorJob()
        val other = UtpSocketManager(network.host(FakeNetwork.address(2)), CoroutineScope(Dispatchers.Default + job)).also { it.start() }
        fun jobs(of: Job): Int = of.children.sumOf { 1 + jobs(it) }
        delay(50)
        val before = jobs(job)
        repeat(100) {
            val out = other.connect(us, FakeNetwork.PORT)
            val back = accepted.receive()
            out.write(byteArrayOf(1))
            other.disconnect(out)
            manager.disconnect(back)
        }
        until { other.numStreams() == 0 && jobs(job) == before }
        other.close()
        assertEquals(0, jobs(job))
    }

    private fun syn(id: Int, seq: Int) = buildUtpPacket(UtpHeader(UtpType.ST_SYN, connectionId = id, timestampMicros = 0, timestampDiffMicros = 0, wndSize = 100_000, seqNr = seq, ackNr = 0))
}
