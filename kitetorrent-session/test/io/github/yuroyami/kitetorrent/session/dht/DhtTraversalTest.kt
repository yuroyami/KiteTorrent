package io.github.yuroyami.kitetorrent.session.dht

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.dht.CompactNode
import io.github.yuroyami.kitetorrent.dht.DhtEndpoint
import io.github.yuroyami.kitetorrent.dht.DhtMessage
import io.github.yuroyami.kitetorrent.session.ScriptedTransport
import io.github.yuroyami.kitetorrent.session.SeededRandom
import io.github.yuroyami.kitetorrent.crypto.nextBytes
import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What one lookup lets the nodes it asks do to it. */
class DhtTraversalTest {

    private val random = SeededRandom(1)
    private val target = Sha1Hash.sha1(ByteArray(20))
    private val responder = DhtEndpoint.of("20.0.0.1", 1)!!

    private fun randomId() = Sha1Hash.sha1(random.nextBytes(20))
    private fun node(host: String, port: Int = 1, id: Sha1Hash = randomId()) = CompactNode(id, DhtEndpoint.of(host, port)!!)

    /** An id at distance [n] from the all-zero target. */
    private fun at(n: Int) = Sha1Hash.sha1(ByteArray(20).also { it[18] = (n shr 8).toByte(); it[19] = n.toByte() })

    @Test
    fun the_list_keeps_the_closest_hundred_over_many_replies() {
        val state = TraversalState(target)
        var subnet = 0
        for (round in 0 until 500) {
            // Every reply is closer than the last one, so that nothing is turned away for being far.
            val nodes = List(16) { node("20.${subnet / 256 % 256}.${subnet++ % 256}.1", id = at(9000 - round * 16 - it)) }
            state.addReply(responder, nodes, emptyList())
            assertTrue(state.candidates.size <= TraversalState.DEFAULT_MAX_CANDIDATES)
        }
        assertEquals((1001..1100).map { at(it) }, state.candidates.map { it.id })
        assertFalse(state.add(node("99.0.0.1", id = at(5000))))
    }

    @Test
    fun one_reply_adds_a_bounded_number_of_distinct_nodes() {
        val state = TraversalState(target)
        state.addReply(responder, List(1000) { node("20.1.$it.1".takeIf { _ -> it < 256 } ?: "20.2.${it % 256}.1") }, emptyList())
        assertEquals(TraversalState.MAX_NODES_PER_REPLY, state.candidates.size)

        val same = TraversalState(target)
        val twin = node("20.1.1.1")
        same.addReply(responder, List(16) { twin }, emptyList())
        assertEquals(1, same.candidates.size)
    }

    @Test
    fun one_subnet_gets_one_candidate() {
        val state = TraversalState(target)
        state.addReply(
            responder,
            List(16) { node("20.1.1.${it + 1}") },
            List(16) { node("2001:db9:1:1::${it + 1}") } + node("2001:db9:1:2::1"),
        )
        assertEquals(2, state.candidates.size)
        // A seed from our own table counts against its subnet as well.
        val seeded = TraversalState(target)
        seeded.add(node("20.1.1.1"))
        seeded.addReply(responder, listOf(node("20.1.1.2")), emptyList())
        assertEquals(1, seeded.candidates.size)
    }

    @Test
    fun addresses_no_one_can_reach_are_dropped() {
        val state = TraversalState(target)
        val bad = listOf("0.0.0.0", "0.1.2.3", "224.0.0.1", "240.0.0.1", "255.255.255.255", "127.0.0.1", "192.168.1.1", "10.0.0.1")
        state.addReply(responder, bad.map { node(it) } + node("20.1.1.1", port = 0), emptyList())
        state.addReply(responder, emptyList(), listOf("::", "::1", "ff02::1", "fe80::1", "::ffff:20.1.1.1").map { node(it) })
        assertEquals(0, state.candidates.size)

        // On a home network the neighbours do have local addresses, and share a subnet.
        state.addReply(DhtEndpoint.of("192.168.1.9", 1)!!, listOf(node("192.168.1.1"), node("192.168.1.2")), emptyList())
        assertEquals(2, state.candidates.size)
    }

    // --- the pending query map -----------------------------------------------------

    @Test
    fun a_query_that_cannot_be_built_or_sent_leaves_nothing_pending() = runBlocking {
        val rpc = DhtRpc(ScriptedTransport { error("no route") })
        assertFailsWith<IllegalStateException> { rpc.query("20.0.0.1", 1) { DhtMessage.buildPingQuery(it, target) } }
        assertEquals(0, rpc.outstanding())
        assertFailsWith<IllegalArgumentException> { rpc.query("20.0.0.1", 1) { throw IllegalArgumentException() } }
        assertEquals(0, rpc.outstanding())
    }

    @Test
    fun a_reply_matches_however_its_address_is_spelled() = runBlocking {
        for ((asked, answered) in listOf(
            "20.0.0.1" to "::ffff:20.0.0.1",
            "[2001:db8:0:0::1]" to "2001:db8::1",
            "fe80::1%eth0" to "fe80::1",
        )) {
            lateinit var rpc: DhtRpc
            rpc = DhtRpc(ScriptedTransport { sent ->
                rpc.dispatchResponse(DhtMessage.Response(tidOf(sent.data), target, DhtMessage.Reply.Pong, raw(sent.data)), answered, 1)
            }, timeoutMillis = 1_000)
            assertEquals(target, rpc.query(asked, 1) { DhtMessage.buildPingQuery(it, target) }?.nodeId, asked)
        }
    }

    private fun raw(data: ByteArray) = io.github.yuroyami.kitetorrent.bencode.Bdecode.decode(data)
    private fun tidOf(data: ByteArray) = raw(data).dictFindString("t").stringBytes()

    @Test
    fun behind_a_proxy_that_resolves_names_the_port_and_id_decide() = runBlocking {
        lateinit var rpc: DhtRpc
        val transport = ScriptedTransport { sent ->
            val answer = DhtMessage.Response(tidOf(sent.data), target, DhtMessage.Reply.Pong, raw(sent.data))
            assertEquals("router.example", sent.host)
            assertFalse(rpc.dispatchResponse(answer, "20.0.0.7", 2))
            assertTrue(rpc.dispatchResponse(answer, "20.0.0.7", 1))
        }
        val proxied = object : DatagramTransport by transport {
            override suspend fun resolve(host: String): String? = null
        }
        rpc = DhtRpc(proxied, timeoutMillis = 1_000)
        assertEquals(target, rpc.query("router.example", 1) { DhtMessage.buildPingQuery(it, target) }?.nodeId)
    }
}
