// Derived from libtorrent 2.0.12: src/kademlia/node.cpp
// Copyright (c) 2006-2020, Arvid Norberg
// Copyright (c) 2014-2018, Steven Siloti
// Copyright (c) 2015-2019, Alden Torres
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016-2017, Pavel Pimenov
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2020, Fonic
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.dht

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.SecureRandom
import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.crypto.nextInt
import io.github.yuroyami.kitetorrent.dht.CompactNode
import io.github.yuroyami.kitetorrent.dht.DhtItem
import io.github.yuroyami.kitetorrent.dht.DhtItems
import io.github.yuroyami.kitetorrent.dht.DhtKeySizes
import io.github.yuroyami.kitetorrent.dht.DhtMessage
import io.github.yuroyami.kitetorrent.dht.DhtStorage
import io.github.yuroyami.kitetorrent.dht.ImmutableItem
import io.github.yuroyami.kitetorrent.dht.MutableItem
import io.github.yuroyami.kitetorrent.dht.NODE_ID_SIZE
import io.github.yuroyami.kitetorrent.dht.RoutingTable
import io.github.yuroyami.kitetorrent.dht.generateId
import io.github.yuroyami.kitetorrent.dht.generatePrefixMask
import io.github.yuroyami.kitetorrent.dht.generateRandomId
import io.github.yuroyami.kitetorrent.dht.verifyId
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.RECEIVE_RETRY_MS
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
import io.github.yuroyami.kitetorrent.session.net.canonicalAddress
import io.github.yuroyami.kitetorrent.session.net.hostGroup
import io.github.yuroyami.kitetorrent.session.signal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/**
 * What a `DhtNode` is doing.
 *
 * @property nodes how many nodes it knows.
 * @property pendingQueries queries that wait for an answer.
 * @property answered queries that got one, since the start.
 * @property unanswered queries that got none, or an error, since the start. In a DHT that is normal
 *   for many of them.
 * @property badDatagrams what arrived and could not be handled.
 */
@ConsistentCopyVisibility
public data class DhtStats internal constructor(
    val nodes: Int,
    val pendingQueries: Int,
    val answered: Long,
    val unanswered: Long,
    val badDatagrams: Long,
)

/**
 * A live Kademlia DHT node (BEP-5). This is the networked half of the DHT. It wires the
 * pure [RoutingTable], [DhtMessage], [DhtStorage] and [DhtItem] types to a UDP socket via
 * [DhtRpc] and [TraversalState]. Port of `dht::node`, `dht_tracker` and the
 * `find_data` and `get_peers` traversal algorithms.
 *
 * Drives the two things a client actually needs from the DHT: trackerless peer
 * discovery ([getPeers]) and re-announcing ourselves ([announce]); plus it answers
 * inbound queries so we are a good citizen of the network.
 *
 * **Threading.** libtorrent runs its DHT on one strand. This does the same: every operation, the
 * receive loop included, runs on a dispatcher limited to one worker, so the routing table, the
 * storage and the pending queries are never touched by two threads at once. The public suspend
 * functions hop onto that dispatcher and can be called from anywhere.
 *
 * **Lifetime.** The node runs in a child of [scope] and holds that scope open until [close]. After
 * [close] returns nothing runs any more, and every operation throws [DhtClosedException].
 *
 * @param socket carries the datagrams. It stays open after [close] unless [ownsSocket] is set.
 * @param routingTable belongs to the node once passed in. Do not touch it from outside.
 * @param storage belongs to the node once passed in. Do not touch it from outside.
 * @param timeSource measures how long ago things happened, for expiry and rate windows. Nothing
 *   here needs the time of day.
 */
internal class DhtNode(
    private val socket: DatagramTransport,
    nodeId: Sha1Hash,
    scope: CoroutineScope,
    internal val routingTable: RoutingTable = RoutingTable(nodeId, K_BUCKET),
    internal val storage: DhtStorage = DhtStorage(),
    private val tokens: DhtTokens = DhtTokens(),
    timeSource: TimeSource = TimeSource.Monotonic,
    /**
     * BEP-42 secure node-id enforcement (`enforce_node_id`). When true, a node whose id
     * does not derive from its source IP is kept out of the routing table and its replies are
     * ignored. This makes Sybil attacks harder. It is off by default for compatibility with the
     * many legacy nodes that do not use secure ids.
     */
    private var enforceNodeId: Boolean = false,
    /**
     * BEP-43 read-only mode (`dht_read_only`). When true we tag our own outbound queries
     * with `ro:1` and stop answering inbound queries (so we still learn the network but
     * never serve it). Off by default.
     */
    private var readOnly: Boolean = false,
    /** Source of transaction ids, secure ids and bucket-refresh targets. */
    private val random: SecureRandom = SystemRandom,
    /** Whether [close] also closes [socket]. */
    private val ownsSocket: Boolean = false,
    /** How long to wait for the reply to one query. */
    queryTimeoutMillis: Long = DhtRpc.DEFAULT_TIMEOUT_MILLIS,
    /** How many bytes of answers may be sent in a second (`dht_upload_rate_limit`). */
    private val answerRate: () -> Int = { DEFAULT_ANSWER_RATE },
) {
    /** Our own node id (`m_id`). [enableSecureId] re-derives it from our external address. */
    @Volatile
    var nodeId: Sha1Hash = nodeId
        private set

    private val clock = timeSource
    private val started = clock.markNow()

    /** Seconds since the node was created. */
    private fun now(): Long = started.elapsedNow().inWholeSeconds

    /** Told what other nodes ask us for. Set it before [start]. It must not wait or throw. */
    internal var onGetPeers: (infoHash: Sha1Hash) -> Unit = {}

    /** Told whom other nodes announce to us. Set it before [start]. It must not wait or throw. */
    internal var onAnnounce: (infoHash: Sha1Hash, peer: Endpoint) -> Unit = { _, _ -> }

    /** Told which address of ours the node at `from` sees. Set it before [start]. It must not wait or throw. */
    internal var onExternalAddress: (address: ByteArray, from: String) -> Unit = { _, _ -> }

    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val confined =
        CoroutineScope(scope.coroutineContext + job + Dispatchers.Default.limitedParallelism(1))
    private var receiving: Job? = null

    internal val rpc = DhtRpc(socket, random, queryTimeoutMillis)

    /**
     * Per-source query counters for a simple denial-of-service guard. This is a reduced version
     * of the `dos_blocker` in `node.cpp`. A source that sends more than
     * [DEFAULT_MAX_QUERIES_PER_SOURCE] queries within [DOS_WINDOW_SECONDS] is ignored until the
     * window ends.
     */
    private val sourceQueryCounts = HashMap<String, Int>()
    private var dosWindowStart = 0L

    /** How many bytes of answers may be sent now, and until when that was worked out. In debt while it is negative. */
    private var answerBudget = ANSWER_BURST_SECONDS * answerRate().toLong()
    private var budgetAt = started
    private var lastTokenRotate = 0L
    private var lastStorageTick = 0L

    /** The info-hashes given out for BEP-51, kept for [SAMPLE_INFOHASHES_INTERVAL]. */
    private var sample: List<Sha1Hash> = emptyList()
    private var sampledAt = 0L

    /** Queries of ours that nobody has helped with, see [DhtStats.unanswered]. */
    private var unanswered = 0L
    private var badDatagrams = 0L

    /** What the node is doing. */
    suspend fun stats(): DhtStats =
        onNode { DhtStats(routingTable.size().first, rpc.outstanding(), answers, unanswered, badDatagrams) }

    /** Run [block] on the node's own dispatcher, ending with the node or with the caller. */
    private suspend fun <T> onNode(block: suspend CoroutineScope.() -> T): T {
        if (!job.isActive) throw DhtClosedException()
        val work = confined.async(block = block)
        try {
            return work.await()
        } catch (e: CancellationException) {
            work.cancel()
            // Tell a cancelled caller apart from a closed node.
            currentCoroutineContext().ensureActive()
            throw if (job.isActive) e else DhtClosedException()
        }
    }

    /**
     * Stop the node: no datagram is read any more, every query and lookup ends at once, and the
     * call returns when all of it has. Closes the socket if the node owns it. Calling it again
     * does nothing.
     */
    suspend fun close() {
        cancel()
        job.join()
    }

    /** [close] without waiting for the running work to unwind. */
    internal fun cancel() {
        job.cancel()
        if (ownsSocket) socket.close()
    }

    /**
     * A node confirmed itself by answering us. Only then is it recorded as seen; anything that
     * merely arrived from an address, or was named by someone else, goes through [heardAbout].
     * A node known only by a name is not recorded, because nothing could be sent to it later.
     */
    private fun sawNode(id: Sha1Hash, host: String, port: Int) {
        val address = canonicalAddress(host) ?: return
        if (!dhtNodeAccepted(id, address, enforceNodeId)) return
        routingTable.nodeSeen(id, address, port, RTT_OK)
        if (!knowsNodes.value) knowsNodes.value = routingTable.size().first > 0
    }

    /** Whether some node has answered us, so that a search has a chance. */
    val knowsNodes = MutableStateFlow(false)

    /**
     * The nodes of an earlier run. The table has room for only a few that have not answered yet, so they
     * wait here until enough others have.
     */
    private val restored = LinkedHashMap<Sha1Hash, CompactNode>()

    private fun heardAbout(id: Sha1Hash, host: String, port: Int) {
        if (dhtNodeAccepted(id, host, enforceNodeId)) routingTable.heardAbout(id, host, port)
    }

    /** Peers found for an info-hash, plus the closest responders + their write tokens (for announce). */
    class GetPeersResult(
        val peers: List<Endpoint>,
        val closestWithTokens: List<Pair<CompactNode, ByteArray>>,
    )

    /**
     * Start the inbound receive loop. Responses are routed to the queries waiting for them;
     * queries are answered. Calling it again returns the same loop.
     */
    fun start(): Job = receiving ?: confined.launch {
        while (true) {
            val packet = try {
                socket.receive()
            } catch (_: ClosedReceiveChannelException) {
                break
            } catch (_: Exception) {
                ensureActive()
                delay(RECEIVE_RETRY_MS)
                continue
            }
            // One bad datagram must never end the loop, whatever it managed to trip over.
            try {
                handleDatagram(packet)
            } catch (_: Throwable) {
                ensureActive()
                badDatagrams++
            }
        }
    }.also { receiving = it }

    private suspend fun handleDatagram(packet: UdpPacket) {
        val raw = Bdecode.decodePrefixOrNull(packet.data, BdecodeLimits.DATAGRAM)?.node ?: return
        val message = DhtMessage.parse(raw) ?: return
        if (message !is DhtMessage.Query) {
            if (rpc.dispatchResponse(message, packet.host, packet.port)) {
                // BEP 42: the address and port that the query came from
                raw.dictFindStringBytes("ip")?.takeIf { it.size == 6 }?.let { onExternalAddress(it.copyOf(4), packet.host) }
            }
            return
        }
        // BEP-43: a read-only node never answers queries (it only listens).
        if (readOnly || !admitQuerySource(packet.host) || !mayAnswer()) return
        handleQuery(message, packet.host, packet.port)
    }

    // --- client side -------------------------------------------------------------

    /**
     * Ask the router nodes for their neighbours, then look ourselves up to fill the table. Returns
     * how many of [routers] have answered by then, and how many have a name that nobody knows. The first
     * one that answers is enough to go on.
     */
    suspend fun bootstrap(routers: List<HostPort>): Pair<Int, Int> = onNode {
        var answered = 0
        var unknown = 0
        val hasAnswer = CompletableDeferred<Unit>()
        val asking = launch {
            for ((host, port) in routers) launch {
                val address = resolve(host) ?: return@launch unknown++.let {}
                val response = ask(address, port) { DhtMessage.buildFindNodeQuery(it, nodeId, nodeId) } ?: return@launch
                absorbNodes(response, address, port)
                answered++
                hasAnswer.complete(Unit)
            }
        }
        val _ = asking.invokeOnCompletion { hasAnswer.complete(Unit) }
        hasAnswer.await()
        lookup(nodeId) // populate the routing table around our own id
        // The others know nodes too, but one that is silent must not hold this up.
        val _ = withTimeoutOrNull(SHORT_TIMEOUT_MILLIS) { asking.join() }
        asking.cancelAndJoin()
        answered to unknown
    }

    /** Ping the node at [host]:[port], and remember it if it answers. */
    suspend fun introduce(host: String, port: Int): Unit = onNode {
        val address = resolve(host) ?: return@onNode
        val response = ask(address, port) { DhtMessage.buildPingQuery(it, nodeId) }
        if (response != null) sawNode(response.nodeId, address, port)
    }

    /** The address of [host], [host] itself if only a proxy can resolve it, or null if nobody can. */
    private suspend fun resolve(host: String): String? =
        try {
            socket.resolve(host) ?: host
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            null
        }

    /**
     * Iterative get_peers traversal toward [infoHash]; returns the swarm peers it found. [onPeers] gets
     * the new ones of each answer at once. It must not wait or throw.
     */
    suspend fun getPeers(infoHash: Sha1Hash, maxRounds: Int = 12, onPeers: (List<Endpoint>) -> Unit = {}): GetPeersResult =
        onNode { findPeers(infoHash, maxRounds, onPeers) }

    private suspend fun findPeers(infoHash: Sha1Hash, maxRounds: Int = 12, onPeers: (List<Endpoint>) -> Unit = {}): GetPeersResult {
        val peers = LinkedHashSet<Endpoint>()
        val tokenByNode = HashMap<Sha1Hash, ByteArray>()
        val state = traverse(
            infoHash, maxRounds,
            query = { withWant(DhtMessage.buildGetPeersQuery(it, nodeId, infoHash)) },
        ) { node, response ->
            val reply = response.reply
            val token = when (reply) {
                is DhtMessage.Reply.Peers -> reply.token
                is DhtMessage.Reply.Item -> reply.token // no peers, only closer nodes
                else -> null
            }
            if (token != null) tokenByNode[node.id] = token
            if (reply is DhtMessage.Reply.Peers) {
                val fromLocal = node.endpoint.address.isLocal
                val fresh = ArrayList<Endpoint>()
                for (peer in reply.values) {
                    if (peers.size >= MAX_PEERS_PER_LOOKUP) break
                    if (TraversalState.isReachable(peer, fromLocal) && peers.add(peer)) fresh += peer
                }
                if (fresh.isNotEmpty()) onPeers(fresh)
            }
        }
        return GetPeersResult(peers.toList(), state.closestAlive().withTokens(tokenByNode))
    }

    /**
     * Announce that we are a peer for [infoHash] on [port] to the closest nodes that gave us a
     * token. Returns how many of them accepted.
     */
    suspend fun announce(infoHash: Sha1Hash, port: Int): Int = announce(infoHash, port, getPeers(infoHash).closestWithTokens)

    /** [announce] to [nodes], which are from a [getPeers] of the last minutes. */
    suspend fun announce(infoHash: Sha1Hash, port: Int, nodes: List<Pair<CompactNode, ByteArray>>): Int = onNode {
        nodes.map { (node, token) ->
            async {
                val ep = node.endpoint
                ask(ep.address.toString(), ep.port) {
                    DhtMessage.buildAnnouncePeerQuery(it, nodeId, infoHash, port, token)
                }
            }
        }.awaitAll().count { it != null }
    }

    private suspend fun lookup(target: Sha1Hash, maxRounds: Int = 12) {
        traverse(
            target, maxRounds,
            query = { withWant(DhtMessage.buildFindNodeQuery(it, nodeId, target)) },
        ) { node, response ->
            absorbNodes(response, node.endpoint.address.toString(), node.endpoint.port)
        }
    }

    /**
     * Walk toward [target], asking the closest known nodes first and following the closer ones
     * each reply names. [onReply] sees every usable reply.
     */
    private suspend fun traverse(
        target: Sha1Hash,
        maxRounds: Int,
        query: (ByteArray) -> Entry,
        onReply: (CompactNode, DhtMessage.Response) -> Unit,
    ): TraversalState {
        val state = TraversalState(target)
        seed(state, target)
        val silent = ArrayList<CompactNode>()
        val before = answers
        // Silent nodes cost little, but somebody can name new ones forever.
        val enough = maxRounds * state.branchFactor
        var answered = 0
        var asked = 0
        coroutineScope {
            val changed = Channel<Unit>(Channel.CONFLATED)
            while (!state.isDone()) {
                val batch = if (answered < enough && asked < enough * MAX_SILENT_SHARE) state.next() else emptyList()
                asked += batch.size
                for (c in batch) launch {
                    val impatience = launch {
                        delay(minOf(SHORT_TIMEOUT_MILLIS, rpc.timeoutMillis))
                        state.slow(c)
                        changed.signal()
                    }
                    try {
                        if (askCandidate(state, c, query, onReply)) answered++ else silent += c.node
                    } finally {
                        impatience.cancel()
                        changed.signal()
                    }
                }
                val isStopped = batch.isEmpty() && state.candidates.none { it.status == TraversalState.Status.IN_FLIGHT }
                if (isStopped && (answered >= enough || asked >= enough * MAX_SILENT_SHARE || state.candidates.none { it.status == TraversalState.Status.SLOW })) break
                changed.receive()
            }
            // Those that are still slow have been silent for long enough to count as that.
            for (c in state.candidates) if (c.status == TraversalState.Status.SLOW) silent += c.node
            coroutineContext.cancelChildren()
        }
        if (answers != before) silent.forEach(::nodeFailed)
        return state
    }

    /** Ask [c] for a lookup. False if it was no help. */
    private suspend fun askCandidate(
        state: TraversalState,
        c: TraversalState.Candidate,
        query: (ByteArray) -> Entry,
        onReply: (CompactNode, DhtMessage.Response) -> Unit,
    ): Boolean {
        val ep = c.node.endpoint
        val host = ep.address.toString()
        val response = ask(host, ep.port, query)
        // A different id is a different node: the one we wanted is gone.
        if (response == null || response.nodeId != c.id) {
            state.fail(c)
            if (response != null) sawNode(response.nodeId, host, ep.port)
            return false
        }
        if (!dhtNodeAccepted(response.nodeId, host, enforceNodeId)) {
            state.fail(c)
            return true
        }
        state.alive(c)
        sawNode(response.nodeId, host, ep.port)
        val (nodes, nodes6) = nodesIn(response)
        state.addReply(ep, nodes, nodes6) // BEP-32: both families
        onReply(c.node, response)
        return true
    }

    /**
     * One query to one node. A timeout, a refusal and a network error all mean the same to a
     * lookup, that this node was no help, so all of them come back as null.
     */
    private suspend fun ask(host: String, port: Int, query: (ByteArray) -> Entry): DhtMessage.Response? =
        try {
            rpc.query(host, port) { tid ->
                query(tid).also { if (readOnly) it["ro"] = Entry.of(1L) }
            }.also { if (it != null) answers++ else unanswered++ }
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            unanswered++
            null
        }

    private fun List<CompactNode>.withTokens(tokens: Map<Sha1Hash, ByteArray>): List<Pair<CompactNode, ByteArray>> =
        mapNotNull { node -> tokens[node.id]?.let { node to it } }

    /** Start from the nodes that have answered us, and from hearsay while those are too few. */
    private fun seed(state: TraversalState, target: Sha1Hash) {
        val known = routingTable.findNode(target, K_BUCKET)
        val hearsay =
            if (known.size < K_BUCKET) routingTable.findUnconfirmed(target, MAX_UNCONFIRMED_SEEDS) else emptyList()
        for (entry in known + hearsay) {
            val ep = Endpoint.of(entry.host, entry.port) ?: continue
            state.add(CompactNode(entry.id, ep))
        }
        if (known.size < K_BUCKET) state.addAll(restored.values) else restored.clear()
    }

    private fun nodesIn(response: DhtMessage.Response): Pair<List<CompactNode>, List<CompactNode>> =
        when (val r = response.reply) {
            is DhtMessage.Reply.Nodes -> r.nodes to r.nodes6
            is DhtMessage.Reply.Peers -> r.nodes to r.nodes6
            is DhtMessage.Reply.Item -> r.nodes to r.nodes6
            is DhtMessage.Reply.Samples -> r.nodes to r.nodes6
            DhtMessage.Reply.Pong -> emptyList<CompactNode>() to emptyList()
        }

    private fun absorbNodes(response: DhtMessage.Response, host: String, port: Int) {
        sawNode(response.nodeId, host, port)
        val fromLocal = PeerAddress.parseOrNull(host)?.isLocal == true
        val (nodes, nodes6) = nodesIn(response)
        val limit = TraversalState.MAX_NODES_PER_REPLY
        for (n in nodes.take(limit) + nodes6.take(limit)) {
            if (n.id == nodeId || !TraversalState.isReachable(n.endpoint, fromLocal)) continue
            heardAbout(n.id, n.endpoint.address.toString(), n.endpoint.port)
        }
    }

    /**
     * Append `want:["n4","n6"]` to an outgoing query envelope (BEP-32). We always ask for
     * both families so a responder gives us `nodes` and `nodes6`; the traversal merges
     * whatever it gets. Builds the list on the parsed [Entry] [DhtMessage.build*Query]
     * returned.
     */
    private fun withWant(query: Entry): Entry {
        val list = Entry.list()
        list.items.add(Entry.of("n4"))
        list.items.add(Entry.of("n6"))
        (query.findKey("a") ?: query)["want"] = list
        return query
    }

    /**
     * How many queries were answered. When it did not move while nodes were asked, nobody was
     * heard, and then it is more likely that we are offline than that they are all gone. That is
     * no reason to forget them, or an app started without a network would lose its saved table.
     */
    private var answers = 0L

    /** Drive [RoutingTable.nodeFailed] for a node whose RPC timed out, so it can evict/replace. */
    private fun nodeFailed(node: CompactNode) {
        restored.remove(node.id)
        if (node.id == nodeId) return
        val _ = runCatching { routingTable.nodeFailed(node.id, node.endpoint.address.toString(), node.endpoint.port) }
    }

    // --- server side: answer inbound queries -------------------------------------

    private suspend fun handleQuery(query: DhtMessage.Query, host: String, port: Int) {
        // Anyone can write any source address on a query, so it is hearsay until the node answers us.
        if (!query.readOnly) heardAbout(query.nodeId, host, port)
        val address = PeerAddress.parseOrNull(host)?.bytes ?: ByteArray(0)
        val tid = query.transactionId

        val response: Entry = if (!dhtNodeAccepted(query.nodeId, host, enforceNodeId)) DhtMessage.buildError(tid, "invalid node ID")
        else when (val a = query.args) {
            DhtMessage.Args.Ping -> DhtMessage.buildPingResponse(tid, nodeId)

            is DhtMessage.Args.FindNode -> {
                val (nodes, nodes6) = closestCompact(a.target)
                DhtMessage.buildNodesResponse(tid, nodeId, nodes, nodes6)
            }

            is DhtMessage.Args.GetPeers -> {
                onGetPeers(a.infoHash)
                val peers = storage.getPeers(
                    a.infoHash, wantV4 = address.size == 4, now = now(), noseed = a.noseed,
                )?.peers.orEmpty()
                val (nodes, nodes6) = closestCompact(a.infoHash)
                DhtMessage.buildPeersResponse(
                    tid, nodeId, tokens.generate(address, a.infoHash), peers, nodes, nodes6,
                )
            }

            is DhtMessage.Args.AnnouncePeer -> {
                if (tokens.verify(a.token, address, a.infoHash)) {
                    val endpoint = Endpoint.of(host, if (a.impliedPort) port else a.port)
                    if (endpoint != null) {
                        storage.announcePeer(a.infoHash, endpoint, now(), a.seed, a.name)
                        onAnnounce(a.infoHash, endpoint)
                    }
                    DhtMessage.buildPingResponse(tid, nodeId) // bare {id} ack
                } else {
                    DhtMessage.buildError(tid, "bad token")
                }
            }

            // BEP-44 get: return the stored item (immutable preferred, else mutable),
            // a write token, and the closest nodes. Port of the `get` branch of
            // node::incoming_request.
            is DhtMessage.Args.Get -> {
                val item: DhtItem? = if (a.seq == null) {
                    storage.getImmutableItem(a.target) ?: storage.getMutableItem(a.target)
                } else {
                    storage.getMutableItem(a.target)
                }
                // libtorrent withholds `v`/`sig`/`k` when the requester's seq is already current.
                val storedSeq: Long? = (item as? MutableItem)?.seq
                val reqSeq = a.seq
                val includeValue = reqSeq == null || storedSeq == null || storedSeq > reqSeq
                val (nodes, nodes6) = closestCompact(a.target)
                DhtMessage.buildItemResponse(
                    tid, nodeId, tokens.generate(address, a.target), item, nodes, nodes6, includeValue,
                )
            }

            // BEP-44 put: verify the write token, validate the item, store it (with
            // CAS / old-sequence checks for a mutable put). Port of the `put` branch.
            is DhtMessage.Args.Put -> handlePut(tid, a, address)

            is DhtMessage.Args.SampleInfohashes -> {
                val (nodes, nodes6) = closestCompact(a.target)
                DhtMessage.buildSamplesResponse(
                    tid, nodeId, sampleStored().take(a.num ?: MAX_SAMPLE), storage.torrentCount,
                    SAMPLE_INFOHASHES_INTERVAL, tokens.generate(address, a.target), nodes, nodes6,
                )
            }

            is DhtMessage.Args.Invalid -> DhtMessage.buildError(tid, a.reason, a.code)
        }
        val datagram = Bencode.encode(response)
        answerBudget -= datagram.size
        socket.send(datagram, host, port)
    }

    /**
     * Up to [MAX_SAMPLE] of the stored info-hashes, picked at random. BEP-51 wants the same
     * answer for the whole advertised interval, so the pick is redrawn only when the interval is
     * over, or when it was short and there is more to give now.
     */
    private fun sampleStored(): List<Sha1Hash> {
        val stale = now() - sampledAt >= SAMPLE_INFOHASHES_INTERVAL
        val short = sample.size < minOf(MAX_SAMPLE, storage.torrentCount)
        if (stale || short) {
            val pool = storage.infoHashes().toMutableList()
            val count = minOf(MAX_SAMPLE, pool.size)
            for (i in 0 until count) {
                val j = i + random.nextInt(pool.size - i)
                pool[i] = pool[j].also { pool[j] = pool[i] }
            }
            sample = pool.subList(0, count).toList()
            sampledAt = now()
        }
        return sample
    }

    /**
     * Answer a BEP-44 `put`. Mirrors `node::incoming_request`'s `put` branch. The parser has
     * already checked shape and sizes; here the write token comes first, because it is cheap
     * and only then is a signature worth checking. A mutable put honours `cas` (301 mismatch)
     * and the monotonic-sequence rule (302 old sequence). On success the bare `{id}` ack is sent.
     */
    private fun handlePut(tid: ByteArray, a: DhtMessage.Args.Put, addrBytes: ByteArray): Entry {
        val item = a.item
        // The token is bound to the item's target (info-hash slot), as in libtorrent.
        if (!tokens.verify(a.token, addrBytes, item.target)) {
            return DhtMessage.buildError(tid, "invalid token")
        }
        when (item) {
            is ImmutableItem -> storage.putImmutableItem(item, now())
            is MutableItem -> {
                if (!item.verify()) {
                    return DhtMessage.buildError(tid, "invalid signature", DhtMessage.ERROR_INVALID_SIGNATURE)
                }
                val itemSeq = storage.getMutableItemSeq(item.target)
                if (itemSeq != null) {
                    if (a.cas != null && itemSeq != a.cas) {
                        return DhtMessage.buildError(tid, "CAS mismatch", DhtMessage.ERROR_CAS_MISMATCH)
                    }
                    if (itemSeq > item.seq) {
                        return DhtMessage.buildError(tid, "old sequence number", DhtMessage.ERROR_OLD_SEQUENCE)
                    }
                }
                storage.putMutableItem(item, now())
            }
        }
        return DhtMessage.buildPingResponse(tid, nodeId) // bare {id} ack
    }

    /** The closest nodes we know, split into the lists for `nodes` and `nodes6`. */
    private fun closestCompact(target: Sha1Hash): Pair<List<CompactNode>, List<CompactNode>> =
        routingTable.findNode(target, K_BUCKET)
            .mapNotNull { e -> Endpoint.of(e.host, e.port)?.let { CompactNode(e.id, it) } }
            .partition { it.endpoint.isV4 }

    // --- BEP-44 immutable / mutable get & put ------------------------------------

    /**
     * Fetch the immutable BEP-44 item stored under [target]. A value counts only if it hashes to
     * [target].
     */
    suspend fun getItem(target: Sha1Hash, maxRounds: Int = 12): GetItemResult = onNode {
        val found = findItem(target, null, maxRounds) { it.immutable(target) }
        GetItemResult(found.item, found.nodes.map { it.node to it.token }, null)
    }

    /**
     * Fetch the mutable BEP-44 item that [publicKey] signed under [salt]. Replies do not carry the
     * salt, so it has to be known here; the target follows from the two. Of the replies whose
     * signature checks out, the one with the highest sequence number wins.
     *
     * @param seq if given, nodes that hold nothing newer than this withhold the value.
     */
    suspend fun getItem(
        publicKey: ByteArray,
        salt: ByteArray = ByteArray(0),
        seq: Long? = null,
        maxRounds: Int = 12,
    ): GetItemResult {
        require(salt.size <= DhtKeySizes.MAX_SALT_LEN) { "salt must be at most ${DhtKeySizes.MAX_SALT_LEN} bytes" }
        val target = DhtItems.mutableTargetId(publicKey, salt)
        return onNode {
            val found = findItem(target, seq, maxRounds) { it.mutable(publicKey, salt) }
            GetItemResult(
                found.item,
                found.nodes.map { it.node to it.token },
                (found.item as MutableItem?)?.seq,
            )
        }
    }

    /** A node that will take a `put`, and the sequence number it says it holds. */
    private class StorageNode(val node: CompactNode, val token: ByteArray, val seq: Long?)

    private class FoundItem(val item: DhtItem?, val nodes: List<StorageNode>)

    /** Run a `get` traversal. [authenticate] turns a received value into the wanted item, or null. */
    private suspend fun findItem(
        target: Sha1Hash,
        seq: Long?,
        maxRounds: Int,
        authenticate: (DhtMessage.ReceivedValue) -> DhtItem?,
    ): FoundItem {
        var best: DhtItem? = null
        val storageNodes = HashMap<Sha1Hash, StorageNode>()
        val state = traverse(
            target, maxRounds,
            query = { withWant(DhtMessage.buildGetQuery(it, nodeId, target, seq)) },
        ) { node, response ->
            val reply = response.reply as? DhtMessage.Reply.Item ?: return@traverse
            reply.token?.let { storageNodes[node.id] = StorageNode(node, it, reply.seq) }
            val bestSeq = (best as? MutableItem)?.seq
            // Do not pay for a signature that cannot change the answer.
            if (best != null && (bestSeq == null || (reply.seq ?: -1L) <= bestSeq)) return@traverse
            reply.value?.let(authenticate)?.let { best = it }
        }
        return FoundItem(best, state.closestAlive().mapNotNull { storageNodes[it.id] })
    }

    /**
     * Result of [getItem]: the item (or null), the closest token-bearing nodes, and
     * [observedSeq], the sequence number of a mutable item that was found.
     */
    class GetItemResult(
        val item: DhtItem?,
        val closestWithTokens: List<Pair<CompactNode, ByteArray>>,
        val observedSeq: Long?,
    )

    /**
     * Store a BEP-44 item in the DHT, the client port of `node::put_item`: a `get` traversal
     * locates the closest nodes and their write tokens, then a `put` goes to each. For a mutable
     * [item] each put carries the sequence number that very node reported as `cas`, so a writer
     * that got there in between is not overwritten.
     *
     * @return the number of nodes that accepted the item.
     */
    suspend fun putItem(item: DhtItem): Int {
        require(item.bencodedValue.size <= DhtKeySizes.MAX_VALUE_LEN) {
            "a DHT value must be at most ${DhtKeySizes.MAX_VALUE_LEN} bytes, was ${item.bencodedValue.size}"
        }
        require(item !is MutableItem || item.isSigned) { "sign the item before putting it" }
        return onNode {
            // The value itself is not needed, so the traversal does not check any.
            findItem(item.target, (item as? MutableItem)?.seq, 12) { null }.nodes.map { storageNode ->
                async {
                    val ep = storageNode.node.endpoint
                    val cas = if (item is MutableItem) storageNode.seq else null
                    ask(ep.address.toString(), ep.port) {
                        DhtMessage.buildPutQuery(it, nodeId, storageNode.token, item, cas)
                    }
                }
            }.awaitAll().count { it != null }
        }
    }

    /**
     * BEP-51 client: ask [host]:[port] for a sample of the info-hashes it tracks. Returns
     * the decoded sample (20-byte info-hashes) plus the closest nodes it pointed us at, or
     * null if it did not answer the question.
     */
    suspend fun sampleInfohashes(host: String, port: Int, target: Sha1Hash = generateRandomId(random)): SampleResult? =
        onNode {
            val address = resolve(host) ?: return@onNode null
            val response = ask(address, port) { DhtMessage.buildSampleInfohashesQuery(it, nodeId, target) }
            val reply = response?.reply as? DhtMessage.Reply.Samples ?: return@onNode null
            sawNode(response.nodeId, address, port)
            SampleResult(
                infohashes = reply.infoHashes,
                nodes = reply.nodes + reply.nodes6,
                num = reply.num.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                interval = reply.interval.coerceAtMost(SAMPLE_INFOHASHES_INTERVAL.toLong()).toInt(),
            )
        }

    /** Result of a BEP-51 `sample_infohashes` query. */
    class SampleResult(
        val infohashes: List<Sha1Hash>,
        val nodes: List<CompactNode>,
        val num: Int,
        val interval: Int,
    )

    // --- maintenance -------------------------------------------------------------

    /**
     * Periodic upkeep: the session-layer port of `node::tick` and `dht_tracker`'s timers.
     * Call on a steady cadence (libtorrent ticks the refresh timer every 5 s and the
     * storage/token timers on slower multiples; ~30 s is a sensible single cadence here):
     *
     *  1. **Self-refresh.** When the table is shallow (`depth < 4`) we run a `find_node`
     *     toward a random id in-range of our own, expanding the buckets nearest us.
     *  2. **Stale-bucket refresh.** For a few buckets that were not refreshed for a quarter of an
     *     hour, we pick a random in-range target and run a short lookup, pulling fresh nodes and
     *     exercising the ones we have.
     *  3. **Ping questionable nodes.** Live nodes with at least one failure are re-pinged;
     *     a timeout drives [RoutingTable.nodeFailed] so they evict/replace.
     *  4. **Token + storage ticks.** Rotates the write-token secret every
     *     [TOKEN_ROTATE_SECONDS] and ages out the storage every [STORAGE_TICK_SECONDS].
     *
     * All RPC work is best-effort; a dead node simply marks failed.
     */
    suspend fun maintain(): Unit = onNode {
        val now = now()

        // 4. token rotation + storage expiry.
        if (now - lastTokenRotate >= TOKEN_ROTATE_SECONDS) {
            tokens.rotateSecret()
            lastTokenRotate = now
        }
        if (now - lastStorageTick >= STORAGE_TICK_SECONDS) {
            storage.tick(now)
            lastStorageTick = now
        }

        // 1. self-refresh when the table is shallow.
        if (routingTable.numActiveBuckets() < 4 || routingTable.depth() < 4) {
            val target = randomIdInBucket(minOf(routingTable.numActiveBuckets(), 4))
            lookup(target, maxRounds = 6)
        }

        // 2 + 3. refresh stale buckets and re-ping questionable nodes.
        pingQuestionableNodes()
        refreshBuckets()
    }

    /** Alias for [maintain], named to match [DhtStorage.tick] and [DhtTokens]. */
    suspend fun tick() = maintain()

    /**
     * Re-ping live nodes that have failed at least once (`fail_count > 0`) or are suspect; a timeout
     * drives [RoutingTable.nodeFailed]. Snapshots the table first so we don't iterate it
     * while [nodeFailed] mutates it.
     */
    private suspend fun pingQuestionableNodes() {
        val questionable = ArrayList<CompactNode>()
        routingTable.forEachNode { e ->
            if (e.failCount() > 0 || e.isSuspect) {
                Endpoint.of(e.host, e.port)?.let { questionable.add(CompactNode(e.id, it)) }
            }
        }
        if (questionable.isEmpty()) return
        val before = answers
        val silent = coroutineScope {
            questionable.take(MAX_REFRESH_PINGS).map { node ->
                async {
                    val ep = node.endpoint
                    val resp = ask(ep.address.toString(), ep.port) { DhtMessage.buildPingQuery(it, nodeId) }
                    if (resp != null) sawNode(resp.nodeId, ep.address.toString(), ep.port)
                    node.takeIf { resp == null }
                }
            }.awaitAll().filterNotNull()
        }
        if (answers != before) silent.forEach(::nodeFailed)
    }

    /** When each bucket was refreshed last, by its number. */
    private val refreshedAt = HashMap<Int, Long>()

    /**
     * Send a `find_node` toward a random in-range id of the stalest buckets. This is the
     * port of `node::send_single_refresh`. Keeps every bucket populated and
     * exercises its nodes (timeouts evict via [nodeFailed]).
     */
    private suspend fun refreshBuckets() {
        val now = now()
        val stale = (0 until routingTable.numActiveBuckets())
            .filter { bucket -> refreshedAt[bucket].let { it == null || now - it >= BUCKET_REFRESH_SECONDS } }
            .sortedBy { refreshedAt[it] ?: Long.MIN_VALUE }
            .take(MAX_BUCKET_REFRESHES)
        if (stale.isEmpty()) return
        val before = answers
        for (bucket in stale) refreshedAt[bucket] = now
        coroutineScope {
            stale.map { bucket -> async { lookup(randomIdInBucket(bucket), maxRounds = 4) } }.awaitAll()
        }
        if (answers == before) refreshedAt -= stale // nobody was heard, so they are still to be done
    }

    /**
     * A random node id that shares our own id's top [bucket] bits, so it lands in bucket
     * [bucket] of our routing table. Port of `send_single_refresh`'s
     * `target = (random & ~mask) | (m_id & mask)` with `mask = generate_prefix_mask(bucket+1)`.
     */
    private fun randomIdInBucket(bucket: Int): Sha1Hash {
        val bits = (bucket + 1).coerceIn(0, NODE_ID_SIZE * 8)
        val mask = generatePrefixMask(bits).toByteArray()
        val rnd = generateRandomId(random).toByteArray()
        val myId = nodeId.toByteArray()
        val out = ByteArray(NODE_ID_SIZE)
        for (i in 0 until NODE_ID_SIZE) {
            val m = mask[i].toInt() and 0xff
            out[i] = (((rnd[i].toInt() and m.inv()) or (myId[i].toInt() and m)) and 0xff).toByte()
        }
        return Sha1Hash.of(out)
    }

    // --- BEP-42 secure node id ---------------------------------------------------

    /**
     * Re-derive our node id from our observed external IP per BEP-42 and (optionally) turn
     * on the [enforceNodeId] admission gate. The engine calls this once it learns our
     * external address (e.g. from a router's `ip` reply or the platform). The routing
     * table is rebuilt around the new id ([RoutingTable.updateNodeId]).
     *
     * @param externalIp our external address literal (IPv4 dotted-quad or IPv6 colon-hex).
     * @param enforce whether to also enable the BEP-42 admission gate from now on.
     */
    suspend fun enableSecureId(externalIp: String, enforce: Boolean = true): Unit = onNode {
        val ip = PeerAddress.parseOrNull(externalIp) ?: return@onNode
        val newId = generateId(ip, random)
        nodeId = newId
        routingTable.updateNodeId(newId)
        if (enforce) enforceNodeId = true
    }

    /**
     * Go on as somebody else, for when the others must not recognise us at our new address. The
     * nodes we know are kept, because a table of nodes is nothing that anybody can see.
     */
    internal suspend fun changeIdentity(): Unit = onNode {
        val newId = generateRandomId(random)
        nodeId = newId
        routingTable.updateNodeId(newId)
    }

    /** Turn BEP-43 read-only mode on/off at runtime (`dht_read_only`). */
    suspend fun setReadOnly(enabled: Boolean): Unit = onNode { readOnly = enabled }

    // --- state persistence -------------------------------------------------------

    /**
     * Serialize the node id and the routing-table nodes into a bencoded blob the
     * platform can persist and pass back to [restore] on the next start. This is the
     * KiteTorrent analogue of libtorrent's `dht_state` save (`save_state`, `dht_settings`).
     * Only the id and `(host, port)` of a node is kept; ids are re-confirmed on the next
     * bootstrap, so a stale node simply fails to answer and is dropped. Nodes that have not
     * answered yet are kept too. After a start without a network there are no others.
     */
    suspend fun serialize(): ByteArray = onNode {
        val root = Entry.dict()
        root["node_id"] = Entry.of(nodeId.toByteArray())
        val list = Entry.list()
        val known = HashSet<Sha1Hash>()
        routingTable.forEachNode(includeReplacements = true) { e ->
            Endpoint.of(e.host, e.port)?.let { ep ->
                val n = Entry.dict()
                n["id"] = Entry.of(e.id.toByteArray())
                n["ep"] = Entry.of(ep.encode())
                list.items.add(n)
                known += e.id
            }
        }
        // they have not had their chance yet
        for (node in restored.values) if (node.id !in known) {
            val n = Entry.dict()
            n["id"] = Entry.of(node.id.toByteArray())
            n["ep"] = Entry.of(node.endpoint.encode())
            list.items.add(n)
        }
        root["nodes"] = list
        Bencode.encode(root)
    }

    /**
     * Restore known nodes from a [serialize] blob, re-seeding the routing table (they're
     * added un-pinged via [RoutingTable.heardAbout]; the next lookup confirms them). The
     * node id is **not** changed here. The constructor and [enableSecureId] own id
     * continuity. The saved id is returned, so a caller can reconstruct with it.
     *
     * @return the persisted node id, or null if [data] was not a valid blob.
     */
    suspend fun restore(data: ByteArray): Sha1Hash? = onNode {
        val root = Bdecode.decodePrefixOrNull(data, BdecodeLimits.METAINFO)?.node
        if (root?.type != BdecodeNode.Kind.DICT) return@onNode null
        val list = root.dictFindList("nodes")
        if (list.isValid) {
            for (i in 0 until list.listSize()) {
                val n = list.listAt(i)
                if (n.type != BdecodeNode.Kind.DICT) continue
                val idNode = n.dictFindString("id")
                val epNode = n.dictFindString("ep")
                if (!idNode.isValid || idNode.stringLength() != NODE_ID_SIZE || !epNode.isValid) continue
                val id = Sha1Hash.of(idNode.stringBytes())
                val epBytes = epNode.stringBytes()
                val ep = when (epBytes.size) {
                    Endpoint.V4_SIZE -> Endpoint.decodeV4(epBytes, 0)
                    Endpoint.V6_SIZE -> Endpoint.decodeV6(epBytes, 0)
                    else -> null
                } ?: continue
                heardAbout(id, ep.address.toString(), ep.port)
                if (restored.size < MAX_RESTORED && dhtNodeAccepted(id, ep.address.toString(), enforceNodeId)) restored[id] = CompactNode(id, ep)
            }
        }
        val savedId = root.dictFindString("node_id")
        if (savedId.isValid && savedId.stringLength() == NODE_ID_SIZE) {
            Sha1Hash.of(savedId.stringBytes())
        } else null
    }

    // --- DoS guard ---------------------------------------------------------------

    /**
     * Whether [host] is still within its query budget. An IPv6 /64 counts as one host. The table of
     * counters is bounded: once it is full, no new source is let in until the window ends.
     */
    private fun admitQuerySource(host: String): Boolean {
        val now = now()
        if (now - dosWindowStart >= DOS_WINDOW_SECONDS) {
            sourceQueryCounts.clear()
            dosWindowStart = now
        }
        val source = hostGroup(host)
        val count = sourceQueryCounts[source] ?: 0
        if (count == 0 && sourceQueryCounts.size >= MAX_COUNTED_SOURCES) return false
        sourceQueryCounts[source] = count + 1
        return count < DEFAULT_MAX_QUERIES_PER_SOURCE
    }

    /** Whether the answers of the last seconds leave room for one more, like `dht_tracker::has_quota`. */
    private fun mayAnswer(): Boolean {
        val rate = answerRate().coerceAtLeast(0).toLong()
        val earned = budgetAt.elapsedNow().inWholeMilliseconds.coerceAtMost(60_000L) * rate / 1000
        if (earned > 0 || rate == 0L) budgetAt = clock.markNow()
        answerBudget = minOf(answerBudget + earned, ANSWER_BURST_SECONDS * rate)
        return answerBudget > 0
    }

    companion object {
        const val K_BUCKET = 8
        private const val RTT_OK = 50

        /** Most unconfirmed nodes a lookup starts from. It stops asking once enough of them answer. */
        private const val MAX_UNCONFIRMED_SEEDS = 64

        /** Most info-hashes in one BEP-51 reply (`dht_max_infohashes_sample_count`). */
        const val MAX_SAMPLE: Int = 20

        /** A lookup asks the next node when one has been silent for so long. A late answer still counts. */
        internal const val SHORT_TIMEOUT_MILLIS = 1_000L

        /** A lookup asks at most so many times the nodes that it would need if all of them answered. */
        private const val MAX_SILENT_SHARE = 4

        /** Most nodes of an earlier run that are kept until they are needed. */
        private const val MAX_RESTORED = 1000

        /** Most peers one lookup collects. */
        private const val MAX_PEERS_PER_LOOKUP = 2000

        /** Most sources counted within one [DOS_WINDOW_SECONDS] window. */
        private const val MAX_COUNTED_SOURCES = 4096

        /** Write-token secret rotation cadence (libtorrent: 5 minutes). */
        const val TOKEN_ROTATE_SECONDS: Long = 5L * 60L

        /** Storage expiry cadence (libtorrent ticks storage every ~2 minutes). */
        const val STORAGE_TICK_SECONDS: Long = 2L * 60L

        /** How long a bucket is left alone (BEP 5), and how many are refreshed at once. */
        const val BUCKET_REFRESH_SECONDS = 15 * 60L
        private const val MAX_BUCKET_REFRESHES = 3

        /** BEP-51 `interval` we advertise in a `sample_infohashes` reply (max 21600). */
        const val SAMPLE_INFOHASHES_INTERVAL: Int = 21_600

        /** dos_blocker-lite window length in seconds. */
        const val DOS_WINDOW_SECONDS: Long = 5L

        /** Max queries a single source may send per [DOS_WINDOW_SECONDS] before being dropped. */
        const val DEFAULT_MAX_QUERIES_PER_SOURCE: Int = 30

        /** The default of `dht_upload_rate_limit`. */
        const val DEFAULT_ANSWER_RATE: Int = 8000

        /** For how many seconds an unused [answerRate] is saved up, as in libtorrent. */
        const val ANSWER_BURST_SECONDS: Int = 3

        /** Cap on how many questionable nodes we re-ping in one [maintain] pass. */
        private const val MAX_REFRESH_PINGS = 8
    }
}

/**
 * BEP-42 routing-table admission gate. With [enforce] off, every node is accepted (legacy
 * compatibility); with it on, a node's id must derive from its source IP ([verifyId]). A
 * non-IP [host] (a hostname) can't be verified, so it's allowed.
 */
internal fun dhtNodeAccepted(id: Sha1Hash, host: String, enforce: Boolean): Boolean {
    if (!enforce) return true
    val ip = PeerAddress.parseOrNull(host) ?: return true
    return verifyId(id, ip)
}
