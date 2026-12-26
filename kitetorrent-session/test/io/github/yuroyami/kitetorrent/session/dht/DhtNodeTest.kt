package io.github.yuroyami.kitetorrent.session.dht

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Ed25519
import io.github.yuroyami.kitetorrent.dht.CompactNode
import io.github.yuroyami.kitetorrent.dht.DhtItems
import io.github.yuroyami.kitetorrent.dht.DhtMessage
import io.github.yuroyami.kitetorrent.dht.ImmutableItem
import io.github.yuroyami.kitetorrent.dht.MutableItem
import io.github.yuroyami.kitetorrent.dht.generateId
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.session.SeededRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/** [DhtNode] on an in-memory network, mostly against peers that do not play by the rules. */
class DhtNodeTest {

    private val network = FakeNetwork()
    private val tid = byteArrayOf(1, 2)
    private val hash = id(200)

    private fun id(n: Int): Sha1Hash = Sha1Hash.of(ByteArray(20) { (n + it * 7).toByte() })

    /** Runs [block] with a scope for the nodes, which is gone when it returns. */
    private fun dhtTest(block: suspend CoroutineScope.(nodes: CoroutineScope) -> Unit) = runBlocking {
        val nodes = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(30_000) { block(nodes) }
        } finally {
            nodes.cancel()
        }
    }

    private suspend fun node(
        scope: CoroutineScope,
        n: Int,
        timeSource: TimeSource = TimeSource.Monotonic,
        queryTimeoutMillis: Long = DhtRpc.DEFAULT_TIMEOUT_MILLIS,
    ): DhtNode = DhtNode(
        network.host(FakeNetwork.address(n)), id(n), scope,
        timeSource = timeSource, queryTimeoutMillis = queryTimeoutMillis, ownsSocket = true,
    ).also { it.start() }

    /** Send [query] to node [to] and return the parsed answer, or null if there is none. */
    private suspend fun FakeNetwork.Host.ask(to: Int, query: ByteArray, waitMillis: Long = 5_000): DhtMessage? {
        send(query, FakeNetwork.address(to), FakeNetwork.PORT)
        return withTimeoutOrNull(waitMillis) {
            // The node may send queries of its own to an address it has heard from.
            var answer: DhtMessage?
            do answer = DhtMessage.parse(Bdecode.decode(receive().data)) while (answer is DhtMessage.Query)
            answer
        }
    }

    private suspend fun FakeNetwork.Host.ask(to: Int, query: Entry, waitMillis: Long = 5_000): DhtMessage? =
        ask(to, Bencode.encode(query), waitMillis)

    private fun ping() = DhtMessage.buildPingQuery(tid, id(100))

    /** A scripted node at address [n]: [answer] sees each query and returns the reply, or null. */
    private suspend fun CoroutineScope.responder(n: Int, answer: suspend (DhtMessage.Query, FakeNetwork.Host) -> Entry?) {
        val host = network.host(FakeNetwork.address(n))
        launch {
            while (true) {
                val packet = host.receive()
                val query = DhtMessage.parse(Bdecode.decode(packet.data)) as? DhtMessage.Query ?: continue
                answer(query, host)?.let { host.send(Bencode.encode(it), packet.host, packet.port) }
            }
        }
    }

    private suspend fun DhtNode.meet(vararg others: Int) =
        bootstrap(others.map { HostPort(FakeNetwork.address(it), FakeNetwork.PORT) })

    // --- joining the network -----------------------------------------------------

    /** Ten nodes that all know each other, one of which stores a peer for [hash]. */
    private suspend fun swarm(scope: CoroutineScope): List<DhtNode> {
        val nodes = (1..10).map { node(scope, it) }
        for (n in nodes) for (other in 1..10) n.introduce(FakeNetwork.address(other), FakeNetwork.PORT)
        assertEquals(DhtNode.K_BUCKET, nodes[4].announce(hash, 7000)) // each of the closest nodes, once
        return nodes
    }

    @Test
    fun a_router_given_by_name_is_enough_to_join() = dhtTest { scope ->
        network.names["router.example"] = FakeNetwork.address(1)
        swarm(scope)
        val me = node(scope, 50)
        me.bootstrap(listOf(HostPort("nowhere.example", 1), HostPort("router.example", FakeNetwork.PORT)))
        assertTrue(me.routingTable.size().first > 1, "${me.routingTable.size()}")
        assertEquals(1, me.getPeers(hash).peers.size)
    }

    @Test
    fun a_restored_table_works_without_a_bootstrap() = dhtTest { scope ->
        val state = swarm(scope)[2].serialize()
        val me = node(scope, 60)
        me.restore(state)
        assertEquals(0, me.routingTable.size().first)
        assertEquals(1, me.getPeers(hash).peers.size)
        assertTrue(me.routingTable.size().first > 1)
    }

    @Test
    fun hearsay_that_does_not_answer_is_forgotten() = dhtTest { scope ->
        val me = node(scope, 60, queryTimeoutMillis = 50)
        me.restore(swarm(scope)[2].serialize().also { network.disconnect(*listOf(1, 2, 60).map(FakeNetwork::address).toTypedArray()) })
        assertTrue(me.routingTable.size().second > 1)
        me.getPeers(hash)
        assertEquals(0, me.routingTable.size().second)
    }

    @Test
    fun being_offline_does_not_empty_the_table() = dhtTest { scope ->
        val saved = swarm(scope)[2].serialize()
        network.disconnect()
        val me = node(scope, 60, queryTimeoutMillis = 50)
        me.restore(saved)
        val before = me.routingTable.size()
        repeat(3) { me.getPeers(hash) }
        me.maintain()
        assertEquals(before, me.routingTable.size())
        // and neither does saving it in that state
        val later = node(scope, 61)
        later.restore(me.serialize())
        assertEquals(before, later.routingTable.size())
    }

    // ---- silent nodes (#154), saved nodes (#168) ----------------------------------------------

    /** Node [n] answers a search with the nodes [names], and with a peer if it [hasPeer]. */
    private suspend fun CoroutineScope.guide(n: Int, vararg names: Int, hasPeer: Boolean = false) = responder(n) { q, _ ->
        val nodes = names.map { CompactNode(id(it), Endpoint.of(FakeNetwork.address(it), FakeNetwork.PORT)!!) }
        val peers = if (hasPeer) listOf(Endpoint.of("20.9.9.9", 9)!!) else emptyList()
        if (q.args is DhtMessage.Args.GetPeers) DhtMessage.buildPeersResponse(q.transactionId, id(n), byteArrayOf(1), peers, nodes, emptyList())
        else DhtMessage.buildNodesResponse(q.transactionId, id(n), nodes, emptyList())
    }

    @Test
    fun silent_nodes_do_not_hold_up_a_search() = dhtTest { scope ->
        // 10 to 15 are never there, and only 20 has a peer
        guide(2, 10, 11, 12, 13, 14, 15, 20)
        guide(20, hasPeer = true)
        val me = node(scope, 1)
        me.introduce(FakeNetwork.address(2), FakeNetwork.PORT)
        val first = CompletableDeferred<List<Endpoint>>()
        val search = async { me.getPeers(hash) { first.complete(it) } }
        // two rounds of silence at most, where each used to take 15 seconds
        assertEquals("20.9.9.9", withTimeout(8_000) { first.await() }.single().address.toString())
        search.cancel()
        coroutineContext.cancelChildren()
    }

    @Test
    fun an_announce_uses_the_tokens_of_the_search_before() = dhtTest { scope ->
        val nodes = swarm(scope)
        val found = nodes[6].getPeers(hash)
        val other = nodes[6].stats().answered
        assertEquals(DhtNode.K_BUCKET, nodes[6].announce(hash, 7002, found.closestWithTokens))
        assertEquals(other + DhtNode.K_BUCKET, nodes[6].stats().answered)
    }

    @Test
    fun a_silent_router_does_not_hold_up_the_bootstrap() = dhtTest { scope ->
        guide(2, 3)
        guide(3)
        val me = node(scope, 1)
        assertEquals(1 to 0, withTimeout(8_000) { me.meet(2, 99) })
        assertTrue(me.knowsNodes.value)
        coroutineContext.cancelChildren()
    }

    @Test
    fun all_saved_nodes_are_asked_after_a_restart() = dhtTest { scope ->
        // more than fit into a bucket, and only the first one is still there
        val list = Entry.list()
        for (n in 2..60) list.items.add(Entry.dict().also {
            it["id"] = Entry.of(id(n).toByteArray())
            it["ep"] = Entry.of(Endpoint.of(FakeNetwork.address(n), FakeNetwork.PORT)!!.encode())
        })
        val saved = Bencode.encode(Entry.dict().also { it["nodes"] = list })
        guide(2, hasPeer = true)
        val me = node(scope, 1, queryTimeoutMillis = 100)
        me.restore(saved)
        val again = node(scope, 61)
        again.restore(me.serialize()) // saving it before the first search loses none
        assertEquals(1, me.getPeers(hash).peers.size)
        assertEquals(59, Bdecode.decode(again.serialize()).dictFindList("nodes").listSize())
        coroutineContext.cancelChildren()
    }

    @Test
    fun an_item_goes_once_to_each_of_the_closest_nodes() = dhtTest { scope ->
        val nodes = swarm(scope)
        val item = ImmutableItem.of(Entry.of("counted"))
        assertEquals(DhtNode.K_BUCKET, nodes[0].putItem(item))
        assertEquals(DhtNode.K_BUCKET, nodes.count { it.storage.getImmutableItem(item.target) != null })
    }

    @Test
    fun a_reply_under_another_id_does_not_count() = dhtTest { scope ->
        val me = node(scope, 1)
        val claimed = id(3)
        responder(2) { q, _ ->
            DhtMessage.buildNodesResponse(
                q.transactionId, id(2),
                listOf(CompactNode(claimed, Endpoint.of(FakeNetwork.address(3), FakeNetwork.PORT)!!)), emptyList(),
            )
        }
        var asked = 0
        responder(3) { q, _ ->
            asked++
            val peer = Endpoint.of("20.9.9.9", 9)!!
            DhtMessage.buildPeersResponse(q.transactionId, id(33), byteArrayOf(1), listOf(peer), emptyList(), emptyList())
        }
        me.introduce(FakeNetwork.address(2), FakeNetwork.PORT)
        val result = me.getPeers(hash)
        coroutineContext.cancelChildren()
        assertTrue(asked > 0)
        assertTrue(result.peers.isEmpty())
        assertTrue(result.closestWithTokens.isEmpty())
    }

    // --- malformed input ---------------------------------------------------------

    @Test
    fun a_malformed_datagram_never_ends_the_receive_loop() = dhtTest { scope ->
        node(scope, 1)
        val client = network.host(FakeNetwork.address(100))
        val keys = Ed25519.createKeypair(ByteArray(32))

        val token = assertIs<DhtMessage.Reply.Item>(
            assertIs<DhtMessage.Response>(client.ask(1, DhtMessage.buildGetQuery(tid, id(100), hash))).reply,
        ).token!!

        fun put(value: String, salt: ByteArray, seq: Long, edit: (Entry) -> Unit = {}): ByteArray {
            val e = DhtMessage.buildPutQuery(tid, id(100), token, ImmutableItem.of(Entry.of("x")))
            val v = value.encodeToByteArray()
            e["a"]["v"] = Entry.Preformatted(v)
            e["a"]["k"] = Entry.of(keys.first)
            e["a"]["seq"] = Entry.of(seq)
            e["a"]["salt"] = Entry.of(salt)
            e["a"]["sig"] = Entry.of(DhtItems.signMutableItem(v, salt, seq, keys.first, keys.second))
            edit(e["a"])
            return Bencode.encode(e)
        }

        val malformed = listOf(
            put("5:hello", ByteArray(65), 1),
            put("997:" + "x".repeat(997), ByteArray(0), 1),
            put("5:hello", ByteArray(0), -1),
            put("i03e", ByteArray(0), 1),
            put("5:hello", ByteArray(0), 1) { it.dict().remove("sig") },
            put("5:hello", ByteArray(0), 1) { it.dict().remove("k") },
            ByteArray(0),
            "d".encodeToByteArray(),
            "de".encodeToByteArray(),
            "i5e".encodeToByteArray(),
            ByteArray(2000) { 'l'.code.toByte() },
            "d1:ad2:id20:aaaaaaaaaaaaaaaaaaaae1:q4:ping1:t0:1:y1:qe".encodeToByteArray(),
        )
        for ((i, packet) in malformed.withIndex()) {
            val sender = network.host(FakeNetwork.address(101 + i))
            sender.send(packet, FakeNetwork.address(1), FakeNetwork.PORT)
            // An answer to the bad packet, if any, went to its sender and not to this client.
            assertIs<DhtMessage.Response>(client.ask(1, ping()), "dead after malformed packet $i")
        }
    }

    @Test
    fun an_unknown_method_and_bad_arguments_get_an_error() = dhtTest { scope ->
        node(scope, 1)
        val client = network.host(FakeNetwork.address(100))
        val unknown = client.ask(1, ping().also { it["q"] = Entry.of("vote") })
        assertEquals(204, assertIs<DhtMessage.ErrorMessage>(unknown).code)
        val bad = client.ask(1, ping().also { it["q"] = Entry.of("find_node") })
        assertEquals(203, assertIs<DhtMessage.ErrorMessage>(bad).code)
    }

    // --- items -------------------------------------------------------------------

    @Test
    fun items_come_back_with_and_without_a_salt() = dhtTest { scope ->
        val writer = node(scope, 1)
        node(scope, 2)
        node(scope, 3)
        val reader = node(scope, 4)
        writer.meet(2, 3)
        reader.meet(2, 3)
        val keys = Ed25519.createKeypair(ByteArray(32) { 5 })
        val salt = "blog".encodeToByteArray()

        val fixed = ImmutableItem.of(Entry.of("fixed"))
        assertTrue(writer.putItem(fixed) >= 2)
        assertContentEquals(fixed.bencodedValue, reader.getItem(fixed.target).item?.bencodedValue)

        for (s in listOf(ByteArray(0), salt)) {
            val item = MutableItem.of(Entry.of("salt ${s.size}"), keys.first, 7, s).sign(keys.second)
            assertTrue(writer.putItem(item) >= 2)
            val found = reader.getItem(keys.first, s)
            assertContentEquals(item.bencodedValue, found.item?.bencodedValue)
            assertEquals(7L, found.observedSeq)
        }

        assertNull(reader.getItem(keys.first, "other".encodeToByteArray()).item)
        assertNull(reader.getItem(Ed25519.createKeypair(ByteArray(32) { 6 }).first, salt).item)

        // An update replaces the item, and the nodes refuse to go back afterwards.
        val newer = MutableItem.of(Entry.of("newer"), keys.first, 8, salt).sign(keys.second)
        assertTrue(writer.putItem(newer) >= 2)
        val older = MutableItem.of(Entry.of("older"), keys.first, 6, salt).sign(keys.second)
        assertEquals(0, writer.putItem(older))
        assertEquals(8L, reader.getItem(keys.first, salt).observedSeq)
        // Nothing newer than what the reader has, so the value is withheld.
        assertNull(reader.getItem(keys.first, salt, seq = 8).item)
    }

    @Test
    fun the_highest_verified_sequence_number_wins() = dhtTest { scope ->
        val keys = Ed25519.createKeypair(ByteArray(32) { 5 })
        val salt = "s".encodeToByteArray()
        fun signed(seq: Long) = MutableItem.of(Entry.of("v$seq"), keys.first, seq, salt).sign(keys.second)
        val replies = mapOf(2 to signed(3), 3 to signed(9), 4 to signed(5))
        for ((n, item) in replies) responder(n) { q, _ ->
            DhtMessage.buildItemResponse(q.transactionId, id(n), byteArrayOf(1), item)
        }
        // This one claims a higher number than its signature covers.
        responder(5) { q, _ ->
            DhtMessage.buildItemResponse(q.transactionId, id(5), byteArrayOf(1), signed(4))
                .also { it["r"]["seq"] = Entry.of(99L) }
        }
        val reader = node(scope, 1)
        reader.meet(2, 3, 4, 5)
        assertEquals(9L, reader.getItem(keys.first, salt).observedSeq)
        coroutineContext.cancelChildren()
    }

    // --- replies from the wrong place ----------------------------------------------

    @Test
    fun a_reply_from_another_host_or_port_is_ignored_for_every_query() = dhtTest { scope ->
        val forger = network.host(FakeNetwork.address(66))
        val samePlaceOtherPort = network.host(FakeNetwork.address(2), 9999)
        val poison = CompactNode(id(66), Endpoint.of(FakeNetwork.address(66), FakeNetwork.PORT)!!)
        val victim = FakeNetwork.address(1)
        val real = Endpoint.of("20.9.9.9", 1)!!
        val fake = Endpoint.of("20.66.66.66", 1)!!
        val seen = HashSet<String>()

        responder(2) { q, _ ->
            seen += when (q.args) {
                is DhtMessage.Args.FindNode -> "find_node"
                is DhtMessage.Args.GetPeers -> "get_peers"
                is DhtMessage.Args.Get -> "get"
                is DhtMessage.Args.Put -> "put"
                is DhtMessage.Args.AnnouncePeer -> "announce_peer"
                is DhtMessage.Args.SampleInfohashes -> "sample_infohashes"
                else -> "ping"
            }
            val t = q.transactionId
            for (from in listOf(forger, samePlaceOtherPort)) {
                for (e in listOf(
                    DhtMessage.buildError(t, "forged"),
                    DhtMessage.buildPeersResponse(t, id(2), byteArrayOf(6), listOf(fake), listOf(poison)),
                )) from.send(Bencode.encode(e), victim, FakeNetwork.PORT)
            }
            when (q.args) {
                is DhtMessage.Args.GetPeers -> DhtMessage.buildPeersResponse(t, id(2), byteArrayOf(1), listOf(real))
                is DhtMessage.Args.Get -> DhtMessage.buildItemResponse(t, id(2), byteArrayOf(1), null)
                is DhtMessage.Args.SampleInfohashes -> DhtMessage.buildSamplesResponse(t, id(2), listOf(hash), 1, 60)
                is DhtMessage.Args.FindNode -> DhtMessage.buildNodesResponse(t, id(2))
                else -> DhtMessage.buildPingResponse(t, id(2))
            }
        }

        val node = node(scope, 1)
        node.meet(2)
        node.introduce(FakeNetwork.address(2), FakeNetwork.PORT)
        assertEquals(listOf(real), node.getPeers(hash).peers)
        assertEquals(1, node.announce(hash, 6881))
        assertEquals(1, node.putItem(ImmutableItem.of(Entry.of("x"))))
        assertEquals(listOf(hash), node.sampleInfohashes(FakeNetwork.address(2), FakeNetwork.PORT)?.infohashes)

        assertEquals(setOf("ping", "find_node", "get_peers", "announce_peer", "get", "put", "sample_infohashes"), seen)
        val known = ArrayList<Sha1Hash>()
        node.routingTable.forEachNode { known += it.id }
        assertEquals(listOf(id(2)), known)
        coroutineContext.cancelChildren()
    }

    // --- sample_infohashes ---------------------------------------------------------

    @Test
    fun a_sample_holds_what_is_stored_up_to_the_requested_number() = dhtTest { scope ->
        node(scope, 1)
        val client = network.host(FakeNetwork.address(100))
        suspend fun sample(num: Int?) = assertIs<DhtMessage.Reply.Samples>(
            assertIs<DhtMessage.Response>(
                client.ask(1, DhtMessage.buildSampleInfohashesQuery(tid, id(100), hash, num)),
            ).reply,
        )

        sample(null).let {
            assertEquals(emptyList(), it.infoHashes)
            assertEquals(0L, it.num)
        }

        val stored = HashSet<Sha1Hash>()
        for (i in 0 until 25) {
            val from = network.host(FakeNetwork.address(300 + i))
            val h = id(100 + i)
            val announce = DhtMessage.buildAnnouncePeerQuery(tid, id(50), h, 7000, tokenFor(from, h))
            assertIs<DhtMessage.Response>(from.ask(1, announce))
            stored += h
            if (i == 0) assertEquals(listOf(h), sample(null).infoHashes)
        }

        val full = sample(null)
        assertEquals(DhtNode.MAX_SAMPLE, full.infoHashes.size)
        assertEquals(DhtNode.MAX_SAMPLE, full.infoHashes.toSet().size)
        assertTrue(stored.containsAll(full.infoHashes))
        assertEquals(25L, full.num)
        assertEquals(3, sample(3).infoHashes.size)
        assertEquals(full.infoHashes, sample(1000).infoHashes)
    }

    private suspend fun tokenFor(from: FakeNetwork.Host, h: Sha1Hash): ByteArray =
        when (val r = assertIs<DhtMessage.Response>(from.ask(1, DhtMessage.buildGetPeersQuery(tid, id(50), h))).reply) {
            is DhtMessage.Reply.Peers -> r.token!!
            is DhtMessage.Reply.Item -> r.token!!
            else -> error("no token in $r")
        }

    // --- time ----------------------------------------------------------------------

    @Test
    fun a_blocked_source_is_let_back_in_when_the_window_ends() = dhtTest { scope ->
        val time = TestTimeSource()
        node(scope, 1, time)
        val client = network.host(FakeNetwork.address(100))
        repeat(DhtNode.DEFAULT_MAX_QUERIES_PER_SOURCE) { assertNotNull(client.ask(1, ping())) }
        assertNull(client.ask(1, ping(), waitMillis = 200))
        assertNotNull(network.host(FakeNetwork.address(101)).ask(1, ping()))
        time += DhtNode.DOS_WINDOW_SECONDS.seconds
        assertNotNull(client.ask(1, ping()))
    }

    @Test
    fun all_answers_together_have_a_limit() = dhtTest { scope ->
        val time = TestTimeSource()
        node(scope, 1, time)
        val query = Bencode.encode(DhtMessage.buildFindNodeQuery(tid, id(100), hash))
        // Each source is within its own limit.
        val clients = List(200) { network.host(FakeNetwork.address(100 + it)) }
        suspend fun answered(): Int {
            for (client in clients) repeat(10) { client.send(query, FakeNetwork.address(1), FakeNetwork.PORT) }
            while (!network.isIdle(FakeNetwork.address(1))) delay(10)
            delay(100)
            return clients.sumOf { client -> generateSequence { client.inbox.tryReceive().getOrNull() }.sumOf { it.data.size } }
        }
        val burst = DhtNode.ANSWER_BURST_SECONDS * DhtNode.DEFAULT_ANSWER_RATE
        assertTrue(answered() in burst..burst + 1500)
        assertEquals(0, answered())
        time += 1.seconds
        assertTrue(answered() in DhtNode.DEFAULT_ANSWER_RATE - 1500..DhtNode.DEFAULT_ANSWER_RATE + 1500)
    }

    @Test
    fun a_write_token_and_a_stored_peer_expire() = dhtTest { scope ->
        val time = TestTimeSource()
        // the client answers nothing, and that is waited for
        val node = node(scope, 1, time, queryTimeoutMillis = 500)
        val client = network.host(FakeNetwork.address(100))
        val token = tokenFor(client, hash)
        val announce = DhtMessage.buildAnnouncePeerQuery(tid, id(50), hash, 7000, token)

        time += 5.minutes
        node.maintain()
        assertIs<DhtMessage.Response>(client.ask(1, announce)) // the previous secret still counts
        time += 5.minutes
        node.maintain()
        assertIs<DhtMessage.ErrorMessage>(client.ask(1, announce))

        assertEquals(1, node.storage.torrentCount)
        time += 50.minutes
        node.maintain()
        assertEquals(0, node.storage.torrentCount)
    }

    @Test
    fun the_address_in_an_answer_is_passed_on() = dhtTest { scope ->
        val seen = Channel<Pair<List<Byte>, String>>(Channel.UNLIMITED)
        responder(2) { q, _ -> DhtMessage.buildNodesResponse(q.transactionId, id(2)).also { it["ip"] = Entry.of(byteArrayOf(81, 2, 3, 4, 26, 225.toByte())) } }
        val node = DhtNode(network.host(FakeNetwork.address(1)), id(1), scope, ownsSocket = true)
        node.onExternalAddress = { address, from -> seen.trySend(address.toList() to from) }
        node.start()
        node.meet(2)
        assertEquals(listOf<Byte>(81, 2, 3, 4) to FakeNetwork.address(2), seen.receive())
        coroutineContext.cancelChildren()
    }

    @Test
    fun buckets_are_refreshed_only_when_they_are_stale() = dhtTest { scope ->
        val time = TestTimeSource()
        val targets = HashSet<Sha1Hash>()
        responder(2) { q, _ ->
            (q.args as? DhtMessage.Args.FindNode)?.let { targets += it.target }
            DhtMessage.buildNodesResponse(q.transactionId, id(2))
        }
        val node = node(scope, 1, time)
        node.meet(2)
        suspend fun searches(): Int {
            targets.clear()
            node.maintain()
            return targets.size
        }
        // A table as small as this looks for more nodes every time.
        assertEquals(2, searches())
        assertEquals(1, searches())
        time += 14.minutes
        assertEquals(1, searches())
        time += 1.minutes
        assertEquals(2, searches())
        coroutineContext.cancelChildren()
    }

    @Test
    fun an_id_that_does_not_fit_the_address_gets_an_error_if_ids_are_enforced() = dhtTest { scope ->
        val node = DhtNode(network.host(FakeNetwork.address(1)), id(1), scope, enforceNodeId = true, ownsSocket = true).also { it.start() }
        val client = network.host(FakeNetwork.address(100))
        assertIs<DhtMessage.ErrorMessage>(client.ask(1, ping()))
        assertIs<DhtMessage.ErrorMessage>(client.ask(1, DhtMessage.buildFindNodeQuery(tid, id(100), hash)))
        val fitting = generateId(PeerAddress.parseOrNull(FakeNetwork.address(100))!!, SeededRandom(1))
        assertIs<DhtMessage.Response>(client.ask(1, DhtMessage.buildPingQuery(tid, fitting)))
        node.close()
    }

    @Test
    fun a_node_built_without_a_time_source_uses_real_time() = dhtTest { scope ->
        val host = network.host(FakeNetwork.address(1))
        DhtNode(host, id(1), scope).start()
        val client = network.host(FakeNetwork.address(100))
        repeat(DhtNode.DEFAULT_MAX_QUERIES_PER_SOURCE + 5) { client.send(Bencode.encode(ping()), host.host, FakeNetwork.PORT) }
        delay(DhtNode.DOS_WINDOW_SECONDS * 1000 + 1_100)
        while (client.inbox.tryReceive().isSuccess) continue
        assertNotNull(client.ask(1, ping()))
    }

    // --- concurrency and lifetime ----------------------------------------------------

    @Test
    fun concurrent_operations_leave_nothing_behind() = dhtTest { scope ->
        val nodes = (1..12).map { node(scope, it, queryTimeoutMillis = 2_000) }
        for (n in nodes) n.meet(1, 2, 3)
        val keys = Ed25519.createKeypair(ByteArray(32))
        val worker = CoroutineScope(Dispatchers.Default)
        (0 until 48).map { i ->
            worker.async {
                val n = nodes[i % nodes.size]
                when (i % 6) {
                    0 -> n.getPeers(id(i))
                    1 -> n.announce(id(i), 7000)
                    2 -> n.meet(4, 5)
                    3 -> n.maintain()
                    4 -> n.putItem(MutableItem.of(Entry.of("$i"), keys.first, 1, "$i".encodeToByteArray()).sign(keys.second))
                    else -> n.restore(n.serialize())
                }
            }
        }.awaitAll()
        for (n in nodes) assertEquals(0, n.rpc.outstanding())
        worker.cancel()
    }

    @Test
    fun closing_ends_every_outstanding_query_at_once() = dhtTest { scope ->
        val host = network.host(FakeNetwork.address(1))
        val node = DhtNode(host, id(1), scope, ownsSocket = true) // 15 s query timeout
        val loop = node.start()
        assertEquals(loop, node.start())
        val queries = ArrayList<DhtMessage.Query>()
        responder(2) { q, _ ->
            if (queries.isEmpty()) DhtMessage.buildNodesResponse(q.transactionId, id(2)).also { queries += q }
            else null.also { queries += q }
        }
        node.introduce(FakeNetwork.address(2), FakeNetwork.PORT)

        val started = TimeSource.Monotonic.markNow()
        val work = listOf<suspend () -> Any?>(
            { node.getPeers(hash) },
            { node.announce(hash, 7000) },
            { node.getItem(hash) },
            { node.putItem(ImmutableItem.of(Entry.of("x"))) },
            { node.sampleInfohashes(FakeNetwork.address(2), FakeNetwork.PORT) },
            { node.maintain() },
        ).map { op -> scope.async { assertFailsWith<DhtClosedException> { op() } } }
        while (node.rpc.outstanding() < work.size) delay(5)

        node.close()
        node.close()
        work.awaitAll()
        assertTrue(started.elapsedNow() < 10.seconds)
        assertEquals(0, node.rpc.outstanding())
        assertTrue(loop.isCompleted)
        assertTrue(host.closed)

        // A late reply changes nothing, and every later call says why it fails.
        val late = DhtMessage.buildPeersResponse(queries.last().transactionId, id(2), null, listOf(Endpoint.of("20.1.1.1", 1)!!))
        assertEquals(false, node.rpc.dispatchResponse(DhtMessage.parse(Bdecode.decode(Bencode.encode(late)))!!, FakeNetwork.address(2), FakeNetwork.PORT))
        assertFailsWith<DhtClosedException> { node.getPeers(hash) }
        assertFailsWith<DhtClosedException> { node.serialize() }
        coroutineContext.cancelChildren()
    }

    @Test
    fun a_borrowed_socket_stays_open() = dhtTest { scope ->
        val host = network.host(FakeNetwork.address(1))
        val node = DhtNode(host, id(1), scope)
        node.start()
        node.close()
        assertEquals(false, host.closed)
    }

    @Test
    fun cancelling_the_caller_cancels_the_query() = dhtTest { scope ->
        val node = node(scope, 1, queryTimeoutMillis = 60_000)
        val call = scope.launch { node.introduce(FakeNetwork.address(9), FakeNetwork.PORT) }
        while (node.rpc.outstanding() == 0) delay(5)
        call.cancel()
        while (node.rpc.outstanding() != 0) delay(5)
        assertEquals(0, node.getPeers(hash).peers.size) // the node itself is fine
    }
}
