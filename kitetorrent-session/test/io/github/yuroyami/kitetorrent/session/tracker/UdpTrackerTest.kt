package io.github.yuroyami.kitetorrent.session.tracker

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.session.ScriptedTransport
import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
import io.github.yuroyami.kitetorrent.session.net.udpTrackerPath
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/** [UdpTracker] against trackers, and people pretending to be trackers. */
class UdpTrackerTest {

    private val hash = Sha1Hash.of(ByteArray(20) { it.toByte() })
    private val request = AnnounceRequest(hash, PeerId.of(ByteArray(20)), port = 6881, uploaded = 0, downloaded = 0, left = 0)

    private fun int(v: Long) = ByteArray(4) { (v shr (24 - 8 * it)).toByte() }
    private fun action(p: UdpPacket) = p.data[11].toInt()
    private fun tid(p: UdpPacket) = p.data.copyOfRange(12, 16)

    private fun connectReply(p: UdpPacket, id: Byte = 7) = int(0) + tid(p) + ByteArray(8) { id }
    private fun announceReply(p: UdpPacket, interval: Long = 1800, peers: ByteArray = ByteArray(0)) =
        int(1) + tid(p) + int(interval) + int(2) + int(3) + peers

    /** Answers from the address that was asked. */
    private fun tracker(interval: Long = 1800, peers: ByteArray = ByteArray(0)) = ScriptedTransport { p ->
        deliver(if (action(p) == 0) connectReply(p) else announceReply(p, interval, peers), p.host, p.port)
    }

    /** [this], with every name resolving to [address]. */
    private fun DatagramTransport.resolving(address: String?): DatagramTransport {
        val inner = this
        return object : DatagramTransport by inner {
            override suspend fun resolve(host: String) = address
            override suspend fun resolveAll(host: String) = address?.let(::listOf)
        }
    }

    private fun announce(transport: DatagramTransport, host: String = "20.0.0.1") = runBlocking {
        UdpTracker(transport, baseTimeoutMs = 200, maxAttempts = 2).announce(host, 80, request)
    }

    @Test
    fun replies_from_elsewhere_are_ignored() {
        val poison = byteArrayOf(66, 66, 66, 66, 0, 1)
        val transport = ScriptedTransport { p ->
            val error = int(3) + tid(p) + "forged".encodeToByteArray()
            for ((host, port) in listOf("20.0.0.2" to 80, "20.0.0.1" to 81)) {
                deliver(error, host, port)
                deliver(if (action(p) == 0) connectReply(p, 66) else announceReply(p, peers = poison), host, port)
            }
            val good = byteArrayOf(20, 1, 1, 1, 0, 9)
            deliver(if (action(p) == 0) connectReply(p) else announceReply(p, peers = good), "20.0.0.1", 80)
        }
        assertEquals(listOf(HostPort("20.1.1.1", 9)), announce(transport).peers)
        assertEquals(7, transport.sent[1].data[0]) // the real connection id, not the forged one
    }

    @Test
    fun the_next_address_is_asked_when_the_first_one_is_silent() {
        val transport = ScriptedTransport { p ->
            if (p.host == "20.0.0.2") deliver(if (action(p) == 0) connectReply(p) else announceReply(p), p.host, p.port)
        }
        val named = object : DatagramTransport by transport {
            override suspend fun resolveAll(host: String) = listOf("10.0.0.1", "20.0.0.1", "20.0.0.2")
        }
        runBlocking {
            val clock = TestTimeSource()
            val tracker = UdpTracker(named, baseTimeoutMs = 100, maxAttempts = 1, timeSource = clock, allow = { it[0].toInt() == 20 })
            tracker.announce("t.example", 80, request)
            assertEquals(listOf("20.0.0.1", "20.0.0.2", "20.0.0.2"), transport.sent.map { it.host }, "not the private one")
            transport.sent.clear()
            clock += 10.minutes
            tracker.announce("t.example", 80, request)
            assertEquals(listOf("20.0.0.2", "20.0.0.2"), transport.sent.map { it.host }, "the one that has answered comes first")
        }
    }

    @Test
    fun the_address_family_comes_from_the_reply_and_not_from_the_url() {
        val v6 = byteArrayOf(0x20, 1, 0x0d, 0xb8.toByte()) + ByteArray(11) + 5 + byteArrayOf(0, 9)
        val peers = announce(tracker(peers = v6).resolving("2001:db8::1"), "tracker.example").peers
        assertEquals(listOf(HostPort("2001:db8:0:0:0:0:0:5", 9)), peers)
        // An IPv4 tracker on a dual-stack socket may show up as IPv6. It still sends IPv4 peers.
        val mapped = ScriptedTransport { p ->
            val good = byteArrayOf(20, 1, 1, 1, 0, 9)
            deliver(if (action(p) == 0) connectReply(p) else announceReply(p, peers = good), "::ffff:20.0.0.1", 80)
        }
        assertEquals("20.1.1.1", announce(mapped).peers.single().host)
    }

    @Test
    fun an_interval_is_held_to_the_policy_range() {
        assertEquals(1800, announce(tracker(1800)).interval)
        assertEquals(AnnounceInterval.MIN_SECONDS, announce(tracker(0)).interval)
        assertEquals(AnnounceInterval.MAX_SECONDS, announce(tracker(0x7fffffff)).interval)
        assertEquals(AnnounceInterval.MIN_SECONDS, announce(tracker(0xffffffff)).interval) // minus one
    }

    @Test
    fun a_peer_list_of_the_wrong_length_or_with_port_zero_is_not_used() {
        assertFailsWith<TorrentException> { announce(tracker(peers = ByteArray(7) { 1 })) }
        assertEquals(1, announce(tracker(peers = byteArrayOf(20, 1, 1, 1, 0, 0, 20, 1, 1, 2, 0, 1))).peers.size)
    }

    @Test
    fun a_silent_tracker_costs_the_retries_and_no_more_than_the_deadline() = runBlocking {
        val silent = ScriptedTransport()
        val e = assertFailsWith<TorrentException> {
            UdpTracker(silent, baseTimeoutMs = 20, maxAttempts = 3).announce("20.0.0.1", 80, request)
        }
        assertEquals(LibtorrentError.TIMED_OUT, e.error)
        assertEquals(3, silent.sent.size)

        val started = TimeSource.Monotonic.markNow()
        val late = assertFailsWith<TorrentException> {
            UdpTracker(silent, operationTimeoutMs = 100).announce("20.0.0.1", 80, request)
        }
        assertEquals(LibtorrentError.TIMED_OUT, late.error)
        assertTrue(started.elapsedNow() < 10.seconds)
    }

    @Test
    fun cancelling_the_caller_ends_the_announce() = runBlocking {
        val silent = ScriptedTransport()
        val job = launch { UdpTracker(silent).announce("20.0.0.1", 80, request) }
        while (silent.sent.isEmpty()) delay(5)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, silent.sent.size)
    }

    @Test
    fun a_connection_id_is_reused_for_a_minute_and_dropped_after_a_failure() = runBlocking {
        val time = TestTimeSource()
        var fail = false
        val transport = ScriptedTransport { p ->
            deliver(
                when {
                    action(p) == 0 -> connectReply(p)
                    fail -> int(3) + tid(p)
                    else -> announceReply(p)
                },
                p.host, p.port,
            )
        }
        val tracker = UdpTracker(transport, timeSource = time)
        suspend fun connects(): Int {
            transport.sent.clear()
            runCatching { tracker.announce("20.0.0.1", 80, request) }
            return transport.sent.count { it.data.size == UdpTrackerCodec.CONNECT_PACKET_SIZE }
        }
        assertEquals(1, connects())
        time += 59.seconds
        assertEquals(0, connects())
        time += 1.seconds
        assertEquals(1, connects())
        fail = true
        assertEquals(0, connects())
        assertEquals(1, connects())
    }

    @Test
    fun an_old_connection_id_is_not_sent_again() = runBlocking {
        val time = TestTimeSource()
        var silent = false
        val transport = ScriptedTransport { p ->
            when {
                p.data.size == UdpTrackerCodec.CONNECT_PACKET_SIZE -> {
                    silent = false
                    deliver(connectReply(p), p.host, p.port)
                }
                silent -> time += 5.seconds // the id is 64 seconds old when the attempt times out
                else -> deliver(announceReply(p), p.host, p.port)
            }
        }
        val tracker = UdpTracker(transport, baseTimeoutMs = 50, timeSource = time)
        tracker.announce("20.0.0.1", 80, request)
        time += 59.seconds
        silent = true
        transport.sent.clear()
        tracker.announce("20.0.0.1", 80, request)
        val sizes = transport.sent.map { it.data.size == UdpTrackerCodec.CONNECT_PACKET_SIZE }
        assertEquals(listOf(false, true, false), sizes) // announce, then connect and announce anew
    }

    @Test
    fun a_scrape_counts_only_from_the_tracker() = runBlocking {
        fun counts(p: UdpPacket, n: Long) = int(2) + tid(p) + int(n) + int(n) + int(n)
        val transport = ScriptedTransport { p ->
            if (action(p) == 0) {
                deliver(connectReply(p), p.host, p.port)
            } else {
                deliver(counts(p, 66), "20.0.0.2", 80)
                deliver(counts(p, 5), "20.0.0.1", 80)
            }
        }
        assertEquals(5, UdpTracker(transport, baseTimeoutMs = 200).scrape("20.0.0.1", 80, request).seeders)
    }

    // --- HTTP ----------------------------------------------------------------------

    private fun http(body: String) = HttpTrackerCodec.parseAnnounceResponse(body.encodeToByteArray())

    @Test
    fun a_refusal_says_why() = runBlocking {
        val transport = ScriptedTransport { p ->
            deliver(if (action(p) == 0) connectReply(p) else int(3) + tid(p) + "not registered".encodeToByteArray(), p.host, p.port)
        }
        val tracker = UdpTracker(transport, baseTimeoutMs = 200)
        assertEquals("not registered", assertFailsWith<TrackerFailure> { tracker.announce("20.0.0.1", 80, request) }.reason)
        assertEquals("not registered", assertFailsWith<TrackerFailure> { tracker.scrape("20.0.0.1", 80, request) }.reason)
    }

    @Test
    fun a_silent_tracker_does_not_hold_up_another_on_the_same_socket() = runBlocking {
        val transport = ScriptedTransport { p ->
            if (p.host != "20.0.0.1") deliver(if (action(p) == 0) connectReply(p) else announceReply(p, interval = 100L + p.host.last().digitToInt()), p.host, p.port)
        }
        val tracker = UdpTracker(transport)
        val silent = launch { tracker.announce("20.0.0.1", 80, request) }
        withTimeout(5_000) {
            val all = (2..9).map { n -> async { tracker.announce("20.0.0.$n", 80, request).interval } }.awaitAll()
            assertEquals((102..109).toList(), all)
        }
        assertTrue(silent.isActive)
        silent.cancel()
    }

    @Test
    fun an_answer_counts_even_if_it_is_there_before_the_request_has_returned() = runBlocking {
        val transport = ScriptedTransport { p ->
            if (p.host != "20.0.0.1") deliver(if (action(p) == 0) connectReply(p) else announceReply(p), p.host, p.port)
        }
        val slow = object : DatagramTransport by transport {
            override suspend fun send(data: ByteArray, host: String, port: Int) {
                transport.send(data, host, port)
                delay(100) // the one that waits for the silent tracker receives the answer now
            }
        }
        val tracker = UdpTracker(slow, baseTimeoutMs = 3_000, maxAttempts = 1)
        val silent = launch { runCatching { tracker.announce("20.0.0.1", 80, request) } }
        delay(300)
        assertEquals(1800, tracker.announce("20.0.0.2", 80, request).interval)
        silent.cancel()
    }

    @Test
    fun the_tracker_gets_the_path_of_its_url() {
        for ((url, path) in listOf(
            "udp://t.example:80" to "", "udp://t.example:80/" to "", "udp://t.example:80/announce" to "/announce",
            "udp://t.example:80/a?key=1#x" to "/a?key=1", "udp://[::1]:80?key=1" to "?key=1",
        )) assertEquals(path, udpTrackerPath(url), url)

        fun options(path: String) = UdpTrackerCodec.buildAnnounceRequest(1, 2, request, path).let { it.copyOfRange(98, it.size).toList() }
        assertEquals(emptyList(), options(""))
        assertEquals(listOf<Byte>(2, 3) + "/ab".encodeToByteArray().toList(), options("/ab"))
        val long = options("/" + "a".repeat(299))
        assertEquals(listOf<Byte>(2, -1), long.take(2))
        assertEquals(listOf<Byte>(2, 45), long.subList(257, 259))
        assertEquals(304, long.size)
        assertEquals(4 * 257, options("a".repeat(5000)).size)
    }

    @Test
    fun an_http_interval_and_count_survive_any_integer() {
        for ((sent, used) in listOf(
            Long.MAX_VALUE to AnnounceInterval.MAX_SECONDS,
            4_294_967_297L to AnnounceInterval.MAX_SECONDS,
            -5L to AnnounceInterval.MIN_SECONDS,
            900L to 900,
        )) assertEquals(used, http("d8:intervali${sent}e5:peers0:e").interval)
        assertEquals(0, http("d12:min intervali-1e5:peers0:e").minInterval)
        assertEquals(Int.MAX_VALUE, http("d8:completei4294967296e5:peers0:e").seeders)
        assertEquals(-1, http("d8:completei-7e5:peers0:e").seeders)
    }

    @Test
    fun an_http_peer_needs_a_real_port() {
        fun peer(port: Long) = "d2:ip8:20.1.1.14:porti${port}ee"
        val body = "d5:peersl" + listOf(0L, -1L, 65_536L, 4_294_967_297L, 7L).joinToString("") { peer(it) } + "ee"
        assertEquals(listOf(HostPort("20.1.1.1", 7)), http(body).peers)
    }

    @Test
    fun the_next_announce_waits_for_the_minimum_interval() {
        val entry = AnnounceEntry("udp://t")
        entry.markWorking(nowEpochSecs = 10, interval = 60, minInterval = 900)
        assertEquals(910, entry.nextAnnounceEpochSecs)
    }

    @Test
    fun a_tracker_that_refuses_is_left_alone_for_as_long_as_it_says() {
        for ((body, wait) in listOf("d14:failure reason2:no8:intervali900ee" to 900, "d14:failure reason2:noe" to 1800)) {
            val refusal = assertFailsWith<TrackerFailure> { http(body) }
            assertEquals(wait, refusal.retrySecs)
            val entry = AnnounceEntry("http://t")
            entry.markFailed(nowEpochSecs = 10, retryIntervalSecs = refusal.retrySecs)
            assertEquals(10L + wait, entry.nextAnnounceEpochSecs)
        }
    }
}
