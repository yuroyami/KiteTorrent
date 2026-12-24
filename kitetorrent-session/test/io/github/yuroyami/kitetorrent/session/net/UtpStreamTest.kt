package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.dht.FakeNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** One stream against a peer that is written out packet by packet. */
class UtpStreamTest {
    private val network = FakeNetwork()
    private val us = FakeNetwork.address(1)
    private val them = FakeNetwork.address(2)
    private var now = 1_000_000L
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /** [block] gets an accepted stream on a clock that stands still, and its peer. */
    private fun test(seq: Int = 1, mtuProbeDelay: Long = 10_000_000, block: suspend CoroutineScope.(UtpStream, UtpPeer) -> Unit) = runBlocking {
        val socket = network.host(us)
        val stream = UtpStream(socket, them, FakeNetwork.PORT, scope, nowMicros = { now }, selfTick = false, mtuProbeDelayMicros = mtuProbeDelay)
        val peer = UtpPeer(network.host(them), us, seq = seq)
        scope.launch { while (true) socket.receive().let { stream.onDatagram(it.data, it.host, it.port) } }
        try {
            withTimeout(30_000) {
                peer.open()
                while (!stream.isConfirmed) delay(1)
                block(stream, peer)
            }
        } finally {
            scope.cancel()
        }
    }

    private fun bytes(n: Int, from: Int = 0) = ByteArray(n) { (it + from).toByte() }

    // ---- the end of the stream ------------------------------------------------------

    @Test
    fun aFinishThatOvertakesDataDoesNotCutItOff() = test { stream, peer ->
        val n = peer.seq
        val reader = async { stream.readExactly(6) }
        peer.data(bytes(2), seq = n)
        peer.send(UtpType.ST_FIN, seq = n + 3)
        peer.data(bytes(2, 4), seq = n + 2)
        peer.nextAck(n)
        delay(50)
        assertTrue(!reader.isCompleted, "the data in between is still to come")
        peer.data(bytes(2, 2), seq = n + 1)
        assertContentEquals(bytes(6), reader.await())
        peer.nextAck(n + 3)
        assertFailsWith<UtpEofException> { stream.readExactly(1) }
    }

    @Test
    fun theEndIsFoundAcrossTheWrapOfTheNumbers() = test(seq = 0xfffd) { stream, peer ->
        val n = peer.seq // 0xfffe
        peer.send(UtpType.ST_FIN, seq = n + 4)
        for (i in listOf(3, 1, 2, 0)) peer.data(bytes(1, i), seq = n + i)
        peer.nextAck(n + 4)
        assertContentEquals(bytes(4), stream.readExactly(4))
        assertFailsWith<UtpEofException> { stream.readExactly(1) }
    }

    @Test
    fun nothingCountsAfterTheFirstFinish() = test { stream, peer ->
        val n = peer.seq
        peer.data(bytes(1, 9), seq = n + 2) // it is past the end that comes next
        peer.send(UtpType.ST_FIN, seq = n + 1)
        peer.send(UtpType.ST_FIN, seq = n + 1)
        peer.send(UtpType.ST_FIN, seq = n + 5)
        peer.data(bytes(1, 8), seq = n + 3)
        peer.data(bytes(1), seq = n)
        peer.nextAck(n + 1)
        assertContentEquals(bytes(1), stream.readExactly(1))
        assertFailsWith<UtpEofException> { stream.readExactly(1) }
        // the peer missed our answer
        peer.send(UtpType.ST_FIN, seq = n + 1)
        peer.nextAck(n + 1)
    }

    // ---- limits on what is kept -----------------------------------------------------

    @Test
    fun aPeerCannotFillTheMemoryAroundAGap() = test { stream, peer ->
        val n = peer.seq
        // far ahead, and too much of it
        peer.data(bytes(1000), seq = n + 5000)
        peer.data(bytes(1000), seq = n + 0x7fff)
        repeat(200) { peer.data(bytes(1000), seq = n + 1 + it) }
        peer.data(bytes(1), seq = n + 900)
        val last = peer.next { it.header.wndSize in 0L..999L }
        assertEquals(n - 1, last.header.ackNr)
        assertTrue(last.sack!!.size <= UtpStream.SACK_MAX_BITS / 8)
        // the gap closes, and exactly what fit the window is there
        peer.data(bytes(1000), seq = n)
        peer.nextAck(n + 65)
        val all = stream.readExactly(66_000)
        assertTrue((0 until 66).all { all.copyOfRange(it * 1000, it * 1000 + 1000).contentEquals(bytes(1000)) })
    }

    @Test
    fun aSlowReaderClosesTheWindowAndOpensItAgain() = test { stream, peer ->
        val n = peer.seq
        repeat(100) { peer.data(bytes(1000), seq = n + it) }
        val full = peer.next { it.header.wndSize == 0L }.header
        assertEquals(n + 65, full.ackNr) // 66 packets for a window of 64 KiB, and no more
        delay(50)
        while (peer.host.inbox.tryReceive().isSuccess) { /* old acknowledgements */ }
        stream.readExactly(40_000)
        val update = peer.next().header
        assertEquals(n + 65, update.ackNr)
        assertTrue(update.wndSize >= 32_768, "${update.wndSize}")
        peer.data(bytes(1000), seq = n + 66)
        assertEquals(27_000, stream.readExactly(27_000).size)
    }

    // ---- sending --------------------------------------------------------------------

    /** Take what the stream sends until [size] bytes are there, and acknowledge all of it. */
    private suspend fun UtpPeer.take(size: Int): ByteArray {
        val got = HashMap<Int, ByteArray>()
        var from = theirNext
        while (got.values.sumOf { it.size } < size) {
            val p = next { it.header.type == UtpType.ST_DATA }
            got[p.header.seqNr] = p.payload
            while (theirNext in got) theirNext = (theirNext + 1) and 0xffff
            send(UtpType.ST_STATE)
        }
        delay(50) // until the last of them is taken in
        var all = ByteArray(0)
        while (from != theirNext) {
            all += got.getValue(from)
            from = (from + 1) and 0xffff
        }
        return all
    }

    @Test
    fun concurrentWritersDoNotMix() = test { stream, peer ->
        val writers = List(20) { w -> async { repeat(5) { stream.write(ByteArray(997) { w.toByte() }) } } }
        val all = peer.take(20 * 5 * 997)
        writers.forEach { it.await() }
        val frames = (all.indices step 997).map { all.copyOfRange(it, it + 997).toSet() }
        assertTrue(frames.all { it.size == 1 }, "every write arrives in one piece")
        assertEquals(20, frames.toSet().size)
    }

    @Test
    fun aPeerThatIsFullIsNotGivenUp() = test { stream, peer ->
        peer.send(UtpType.ST_STATE, window = 0)
        delay(100)
        stream.write(bytes(3000))
        val probe = peer.next { it.header.type == UtpType.ST_DATA }.header
        assertTrue(peer.hearsNothing(), "one packet looks whether the window has opened")
        repeat(20) {
            now += 60_000_000
            stream.tick()
            assertEquals(probe.seqNr, peer.next { it.header.type == UtpType.ST_DATA }.header.seqNr)
            peer.send(UtpType.ST_STATE, window = 0)
            delay(5)
        }
        now += 60_000_000
        stream.tick()
        assertContentEquals(bytes(3000), peer.take(3000))
        // but one that says nothing at all is
        stream.write(bytes(1))
        repeat(10) {
            now += 60_000_000
            stream.tick()
        }
        assertFailsWith<UtpResetException> { stream.write(bytes(1)) }
    }

    @Test
    fun oneLossHalvesTheWindowOnce() = test { stream, peer ->
        stream.write(bytes(60_000))
        while (stream.congestionWindowBytes() < 20 * 1400) {
            val p = peer.next { it.header.type == UtpType.ST_DATA }
            peer.theirNext = p.header.seqNr + 1
            peer.send(UtpType.ST_STATE)
            delay(1)
        }
        delay(50)
        val hole = peer.theirNext and 0xffff
        val before = stream.congestionWindowBytes()
        while (peer.host.inbox.tryReceive().isSuccess) { /* on their way */ }
        for (i in 1..8) peer.send(UtpType.ST_STATE, sack = byteArrayOf(((1 shl i) - 1).toByte(), 0, 0, 0))
        val again = peer.next { it.header.seqNr == hole && it.header.type == UtpType.ST_DATA }
        assertTrue(again.payload.isNotEmpty())
        assertTrue(peer.hearsNothing { it.header.seqNr == hole }, "it is sent again once")
        assertEquals(before / 2, stream.congestionWindowBytes())
    }

    @Test
    fun thePacketSizeRecoversAfterTimeouts() = test { stream, peer ->
        stream.write(bytes(60_000))
        repeat(4) {
            now += 20_000_000
            stream.tick()
        }
        assertEquals(UtpStream.MIN_MSS, stream.currentMss())
        peer.take(60_000)
        assertEquals(UtpStream.MIN_MSS, stream.currentMss(), "it is too early to try")

        now += 10_000_000
        stream.write(bytes(60_000))
        peer.take(60_000)
        assertEquals(UtpStream.DEFAULT_MAX_PAYLOAD, stream.currentMss())
    }

    @Test
    fun aLargerSizeThatDoesNotFitIsTriedLessAndLessOften() = test { stream, peer ->
        stream.write(bytes(60_000))
        repeat(4) {
            now += 20_000_000
            stream.tick()
        }
        peer.take(60_000)

        /** Whether a larger packet is tried after [seconds]. It gets lost, and arrives the second time. */
        suspend fun probedAfter(seconds: Int): Boolean {
            now += seconds * 1_000_000L
            stream.write(bytes(UtpStream.MIN_MSS + 64))
            val first = peer.next { it.header.type == UtpType.ST_DATA }
            val isProbe = first.payload.size > UtpStream.MIN_MSS
            if (isProbe) {
                now += 5_000_000
                stream.tick()
            }
            if (!isProbe) {
                peer.theirNext = first.header.seqNr + 1
                peer.send(UtpType.ST_STATE)
            }
            peer.take(if (isProbe) first.payload.size else 64)
            while (peer.host.inbox.tryReceive().isSuccess) { /* repeats */ }
            return isProbe
        }
        assertTrue(probedAfter(10))
        assertTrue(!probedAfter(10))
        assertTrue(probedAfter(10))
        assertTrue(!probedAfter(30))
        assertEquals(UtpStream.MIN_MSS, stream.currentMss())
    }

    // ---- closing --------------------------------------------------------------------

    @Test
    fun closingSendsTheRestAndWaitsForTheAnswer() = test { stream, peer ->
        stream.write(bytes(1400))
        stream.write(bytes(10)) // held back, because the first is not acknowledged
        val closing = async { stream.close() }
        val first = peer.next { it.header.type == UtpType.ST_DATA }.header.seqNr
        assertEquals(10, peer.next { it.header.type == UtpType.ST_DATA }.payload.size)
        val fin = peer.next { it.header.type == UtpType.ST_FIN }.header.seqNr
        assertEquals((first + 2) and 0xffff, fin)
        delay(50)
        assertTrue(!closing.isCompleted)
        assertFailsWith<UtpEofException> { stream.write(bytes(1)) }
        assertFailsWith<UtpEofException> { stream.readExactly(1) }
        peer.send(UtpType.ST_STATE, ack = fin)
        closing.await()
        assertTrue(stream.isClosed)
        stream.close() // a second time is fine
        assertTrue(peer.hearsNothing())
    }

    @Test
    fun aPeerThatDoesNotAnswerDoesNotHoldUpTheClose() = test { stream, peer ->
        withTimeout(2_000) { stream.close(lingerMs = 100) }
        assertTrue(stream.isClosed)
        peer.next { it.header.type == UtpType.ST_FIN }
    }

    @Test
    fun theFinishIsSentEvenWhenTheScopeHasEnded() = test { stream, peer ->
        val reader = async { runCatching { stream.readExactly(1) } }
        val writer = async { runCatching { while (true) stream.write(bytes(10_000)) } }
        delay(50)
        scope.cancel()
        assertTrue(reader.await().exceptionOrNull() is UtpEofException)
        assertTrue(writer.await().exceptionOrNull() is UtpEofException)
        while (peer.host.inbox.tryReceive().isSuccess) { /* data */ }
        withTimeout(1_000) { stream.close() }
        assertTrue(stream.isClosed)
    }

    @Test
    fun aQuietStreamSaysGoodbyeWithoutItsScope() = test { stream, peer ->
        scope.cancel()
        withTimeout(1_000) { stream.close() }
        peer.next { it.header.type == UtpType.ST_FIN }
    }

    @Test
    fun randomLossReorderingAndRepetitionChangeNothing() = runBlocking {
        val random = Random(42)
        val a = network.host(us)
        val b = network.host(them)
        val left = UtpStream(a, them, FakeNetwork.PORT, scope, minTimeoutMicros = 50_000, tickIntervalMs = 10)
        val right = UtpStream(b, us, FakeNetwork.PORT, scope, minTimeoutMicros = 50_000, tickIntervalMs = 10)
        fun pump(from: FakeNetwork.Host, to: UtpStream, dice: Random) = scope.launch {
            while (true) {
                val packet = from.receive()
                when (dice.nextInt(20)) {
                    0 -> {} // lost
                    1 -> { delay(2); launch { delay(dice.nextLong(20)); to.onDatagram(packet.data) } }
                    2 -> repeat(2) { to.onDatagram(packet.data) }
                    else -> to.onDatagram(packet.data)
                }
            }
        }
        pump(a, left, Random(1))
        pump(b, right, Random(2))
        val payload = random.nextBytes(400_000)
        try {
            withTimeout(60_000) {
                left.connect()
                val sending = launch {
                    var at = 0
                    while (at < payload.size) {
                        val n = minOf(1 + random.nextInt(20_000), payload.size - at)
                        left.write(payload.copyOfRange(at, at + n))
                        at += n
                    }
                    left.close(lingerMs = 20_000)
                }
                assertContentEquals(payload, right.readExactly(payload.size))
                assertFailsWith<UtpEofException> { right.readExactly(1) }
                sending.join()
            }
        } finally {
            scope.cancel()
        }
    }
}
