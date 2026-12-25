package io.github.yuroyami.kitetorrent.session.fuzz

import io.github.yuroyami.kitetorrent.session.ScriptedTransport
import io.github.yuroyami.kitetorrent.session.net.UtpEofException
import io.github.yuroyami.kitetorrent.session.net.UtpHeader
import io.github.yuroyami.kitetorrent.session.net.UtpResetException
import io.github.yuroyami.kitetorrent.session.net.UtpStream
import io.github.yuroyami.kitetorrent.session.net.UtpType
import io.github.yuroyami.kitetorrent.session.net.buildUtpPacket
import io.github.yuroyami.kitetorrent.session.net.parseUtpPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.util.TreeMap
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A [UtpStream] with a peer that does anything, and next to it what both sides then have to know. Numbers of
 * packets count from the first one that carries something: the peer's from 1, and ours from 0.
 */
internal class UtpModel private constructor(private val scope: CoroutineScope) {
    private var now = 1_000_000L
    private val socket = ScriptedTransport()
    private val stream = UtpStream(socket, HOST, 1, scope, nowMicros = { now }, selfTick = false, firstSeqNr = FIRST)

    /** What came out, and why it ended. */
    private val read = ByteArrayOutputStream()
    private var end: Exception? = null

    /** The peer's packets that we took, the last one that has all before it, and its FIN. */
    private val taken = TreeMap<Int, ByteArray>()
    private var whole = 0
    private var fin = -1
    private var isOver = false

    /** What we were asked to send, the packets that it went into, and which of them the peer says that it has. */
    private val written = ByteArrayOutputStream()
    private val ours = TreeMap<Int, ByteArray>()
    private val arrived = HashSet<Int>()
    private var acknowledged = -1
    private var window = UtpStream.DEFAULT_SEND_WINDOW

    private var ticksWithoutProgress = 0
    private var hasReset = false
    private var seen = 0

    private fun header(type: UtpType, seq: Int, ack: Int, window: Int) = UtpHeader(
        type = type, connectionId = (ID + 1) and 0xFFFF, timestampMicros = now, timestampDiffMicros = 1, wndSize = window.toLong(),
        seqNr = (PEER_FIRST + seq) and 0xFFFF, ackNr = (FIRST + ack) and 0xFFFF,
    )

    private suspend fun start() {
        stream.onDatagram(buildUtpPacket(header(UtpType.ST_SYN, 0, -1, window).copy(connectionId = ID)))
        look()
        scope.launch(Dispatchers.Unconfined) {
            try {
                while (true) read.write(stream.readExactly(1))
            } catch (e: UtpEofException) {
                end = e
            } catch (e: UtpResetException) {
                end = e
            }
        }
    }

    private suspend fun step(what: Int, a: Int, b: Int, rest: ByteArray) {
        val number = 1 + a
        val ack = (ours.lastEntry()?.key ?: -1) - b % 8
        val told = if (b >= 128) b % 8 * 200 else 100_000
        // Before it has proven that it gets what we send, only what fits exactly counts.
        val counts = !stream.isClosed && (stream.isConfirmed || b % 8 == 0)
        now += 1000
        when (what) {
            0, 2 -> {
                val payload = if (what == 0) peerPayload(number) else ByteArray(0)
                if (counts) {
                    hears(ack, told)
                    takes(number, payload, isFin = what == 2)
                }
                stream.onDatagram(buildUtpPacket(header(if (what == 0) UtpType.ST_DATA else UtpType.ST_FIN, number, ack, told), payload))
                if (counts) assertTrue(socket.sent.size > seen, "there is no answer to packet $number")
            }
            1 -> {
                if (counts) {
                    hears(ack, told)
                    for (i in 0 until 32) if (a shr i % 8 and 1 == 1 && ack + 2 + i in ours) arrived += ack + 2 + i
                }
                stream.onDatagram(buildUtpPacket(header(UtpType.ST_STATE, 1, ack, told), sack = ByteArray(4) { a.toByte() }))
            }
            3 -> tick()
            4 -> if (written.size() < MAX_WRITTEN) write(ByteArray(a * 40) { (written.size() + it).toByte() })
            5 -> now += a * 20_000L
            6 -> if (a == 77) {
                stream.onDatagram(buildUtpPacket(header(UtpType.ST_RESET, 0, ack, told)))
                hasReset = hasReset || counts
                assertTrue(stream.isClosed || !counts, "it goes on after a reset")
            }
            // Something that is not for this stream changes nothing.
            7 -> parseUtpPacket(rest).let { if (it == null || it.header.connectionId !in listOf(ID, (ID + 1) and 0xFFFF)) stream.onDatagram(rest) }
            else -> return
        }
        look()
        val (inbound, waiting) = stream.heldBytes()
        assertEquals(taken.headMap(whole, true).values.sumOf { it.size }, read.size() + inbound, "not all until $whole came out")
        assertEquals(taken.tailMap(whole, false).values.sumOf { it.size }, waiting, "what waits for packet ${whole + 1}")
        assertTrue(inbound + waiting <= UtpStream.DEFAULT_SEND_WINDOW, "it holds $inbound and $waiting bytes")
    }

    private fun hears(ack: Int, told: Int) {
        window = told
        for (number in ours.headMap(ack, true).keys) arrived += number
        if (ack > acknowledged) {
            acknowledged = ack
            ticksWithoutProgress = 0
        }
    }

    private fun takes(number: Int, payload: ByteArray, isFin: Boolean) {
        if (isFin) {
            if (fin >= 0 && fin != number) return
            if (number == whole) isOver = true
            if (number <= whole) return
            fin = number
            taken.tailMap(number, false).clear()
        }
        if (number <= whole || fin in 0 until number || number in taken) return
        if (number > whole + 1 && taken.tailMap(whole, false).values.sumOf { it.size } + payload.size > UtpStream.DEFAULT_SEND_WINDOW) return
        taken[number] = payload
        while (whole + 1 in taken) whole++
        if (whole == fin) isOver = true
    }

    private suspend fun tick() {
        ticksWithoutProgress++
        stream.tick()
    }

    private fun write(bytes: ByteArray) {
        written.write(bytes)
        scope.launch(Dispatchers.Unconfined) {
            try {
                stream.write(bytes)
            } catch (_: UtpEofException) {
            } catch (_: UtpResetException) {
            }
        }
    }

    /** Look at what we have sent since the last time. Returns the numbers of the packets with data. */
    private fun look(): List<Int> {
        val sent = ArrayList<Int>()
        val news = ArrayList<Int>()
        while (seen < socket.sent.size) {
            val packet = assertNotNull(parseUtpPacket(socket.sent[seen++].data), "we sent something that is no packet")
            assertEquals((PEER_FIRST + whole) and 0xFFFF, packet.header.ackNr, "it does not say what has arrived")
            if (packet.header.type == UtpType.ST_STATE) {
                val sack = packet.sack ?: ByteArray(0)
                val named = (0 until sack.size * 8).filter { sack[it / 8].toInt() shr it % 8 and 1 == 1 }.map { whole + 2 + it }
                assertEquals(taken.tailMap(whole, false).keys.filter { it < whole + 2 + UtpStream.SACK_MAX_BITS }, named, "it does not say what waits")
            }
            if (packet.header.type != UtpType.ST_DATA) continue
            val number = (packet.header.seqNr - FIRST) and 0xFFFF
            if (number !in ours) {
                assertEquals(ours.size, number, "a number was left out")
                news += packet.payload.size
            }
            assertContentEquals(ours.getOrPut(number) { packet.payload }, packet.payload, "packet $number was sent with other bytes")
            sent += number
        }
        // One packet may always go, so that the peer can say when it has room again.
        if (news.isNotEmpty()) assertTrue(news.sum() <= maxOf(window, news[0]), "it sent $news when the peer had room for $window")
        return sent
    }

    /** From here on the network and the peer do all right. So everything arrives, unless the stream has ended. */
    private suspend fun finish() {
        var rounds = 0
        while (!stream.isClosed && (ours.values.sumOf { it.size } < written.size() || !arrived.containsAll(ours.keys))) {
            assertTrue(rounds++ < 50 + written.size() / 100, "only ${arrived.size} of ${ours.size} packets arrive, with ${ours.values.sumOf { it.size }} of ${written.size()} bytes")
            now += UtpStream.MAX_TIMEOUT_MICROS + 1
            tick()
            do {
                val news = look()
                arrived += news
                if (stream.isClosed) break
                val ack = generateSequence(0) { it + 1 }.first { it !in arrived } - 1
                hears(ack, 100_000)
                stream.onDatagram(buildUtpPacket(header(UtpType.ST_STATE, whole + 1, ack, 100_000)))
            } while (seen < socket.sent.size)
        }
        yield()
        when (end) {
            null -> assertTrue(!isOver && !stream.isClosed, "the end was not told")
            is UtpEofException -> assertTrue(isOver, "it ended before the peer said so")
            else -> assertTrue(hasReset || ticksWithoutProgress > UtpStream.MAX_TIMEOUTS, "it gave up after $ticksWithoutProgress ticks")
        }
        val all = taken.headMap(whole, true).values.fold(ByteArrayOutputStream()) { out, it -> out.also { _ -> out.write(it) } }.toByteArray()
        assertContentEquals(all.copyOf(read.size()), read.toByteArray())
        val sent = ours.values.fold(ByteArrayOutputStream()) { out, it -> out.also { _ -> out.write(it) } }.toByteArray()
        assertContentEquals(written.toByteArray().copyOf(sent.size), sent)
        stream.abort(UtpEofException("over"))
    }

    companion object {
        private const val HOST = "10.0.0.1"
        private const val ID = 0xFFFF // the numbers wrap early on
        private const val FIRST = 0xFFFE
        private const val PEER_FIRST = 0xFFF0
        private const val MAX_WRITTEN = 100_000

        private fun peerPayload(number: Int) = ByteArray(1 + number * 37 % 700) { (number * 31 + it).toByte() }

        suspend fun play(data: ByteArray) = coroutineScope {
            val model = UtpModel(this)
            model.start()
            fun at(i: Int) = data[i].toInt() and 0xFF
            for (i in 0 until data.size / 3) model.step(at(3 * i), at(3 * i + 1), at(3 * i + 2), data.copyOfRange(3 * i, data.size))
            model.finish()
            coroutineContext.cancelChildren()
        }
    }
}
