// Derived from libtorrent 2.0.12: src/kademlia/find_data.cpp, src/kademlia/get_item.cpp,
//   src/kademlia/get_peers.cpp, src/kademlia/msg.cpp, src/kademlia/node.cpp, src/kademlia/put_data.cpp
// Copyright (c) 2006-2020, Arvid Norberg
// Copyright (c) 2006, Daniel Wallin
// Copyright (c) 2013-2018, Steven Siloti
// Copyright (c) 2015-2019, Alden Torres
// Copyright (c) 2015, Thomas
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016-2017, Pavel Pimenov
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2020, Fonic
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.dht

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.peer.Endpoint

/**
 * The KRPC message model and codec for the BitTorrent DHT: a pure-Kotlin port of
 * the message-building and -parsing code spread across libtorrent's
 * `src/kademlia/node.cpp` (`incoming_request`, the per-query response builders, and
 * the single-bucket-refresh / ping query builders), `find_data.cpp`,
 * `get_peers.cpp`, `get_item.cpp`, `put_data.cpp` and `msg.cpp`.
 *
 * Every DHT packet is a bencoded dictionary with three or four top-level keys
 * (BEP-5 "KRPC Protocol"):
 *
 *  - `t`: the transaction id, an opaque byte string (libtorrent uses 2 random
 *    bytes, see `rpc_manager::invoke`). The responder echoes it verbatim.
 *  - `y`: the message type, either `"q"` query, `"r"` response or `"e"` error.
 *  - `v`: an optional client-version string (not modelled here; libtorrent adds it
 *    at the transport layer).
 *  - `q` + `a`: for a query, the query name and its argument dict.
 *  - `r`: for a response, the response dict.
 *  - `e`: for an error, the `[code, message]` list (`incoming_error`).
 *
 * The argument/response dict for every query carries the sender's own node id under
 * `id` (`rpc_manager::add_our_id` / `node::incoming_request`'s `add_our_id(reply)`).
 *
 * This file provides:
 *  - a sealed [DhtMessage] hierarchy ([Query]/[Response]/[ErrorMessage]) with the
 *    typed argument/response payloads BEP-5/44/51 define,
 *  - `build*Query(...)` and `build*Response(...)` helpers returning an editable
 *    [Entry] (ready for `Bencode.encode`), matching the `e["y"]=…; e["a"][…]=…`
 *    assembly in libtorrent, and
 *  - [DhtMessage.parse], the dual of [verifyMessage]: it reads a decoded
 *    [BdecodeNode] envelope back into a typed [DhtMessage].
 *
 * Reuses `NodeId`/[Sha1Hash], [Endpoint]/[CompactNode] (compact node info),
 * [ImmutableItem]/[MutableItem] (BEP-44 values) and [DhtKeySizes].
 *
 * ### Ownership
 * A message is on its way from or to the wire, so its arrays are not copied: whoever makes it does not
 * change them any more, and neither does whoever gets it.
 */
public sealed class DhtMessage {

    /** The transaction id (`t`): opaque bytes the response echoes back from the query. */
    public abstract val transactionId: ByteArray

    /** The single character carried in `y`: 'q', 'r' or 'e'. */
    public abstract val messageType: Char

    /**
     * A KRPC **query** (`y == "q"`): `{t, y:"q", q:<name>, a:{id, …}}`. The concrete
     * argument payload is one of the nested [Args] types.
     */
    public class Query(
        override val transactionId: ByteArray,
        /** The query name carried in `q` ("ping", "find_node", …). */
        public val query: String,
        /** The sender's node id: `a["id"]`. */
        public val nodeId: Sha1Hash,
        /** The typed `a` payload. */
        public val args: Args,
        /** BEP-43 read-only flag `ro` (top-level, optional). */
        public val readOnly: Boolean = false,
    ) : DhtMessage() {
        override val messageType: Char get() = 'q'
    }

    /**
     * A KRPC **response** (`y == "r"`): `{t, y:"r", r:{id, …}}`. The typed `r`
     * payload is one of the [Reply] types. [raw] keeps the original response dict, so
     * fields this model does not break out (`p`, `ip`, scrape bloom filters, …)
     * remain accessible.
     */
    public class Response(
        override val transactionId: ByteArray,
        /** The responder's node id: `r["id"]`. */
        public val nodeId: Sha1Hash,
        /** The typed `r` payload. */
        public val reply: Reply,
        /** The raw `r` dict node, for fields not lifted into [reply]; null when built locally. */
        public val raw: BdecodeNode? = null,
    ) : DhtMessage() {
        override val messageType: Char get() = 'r'
    }

    /**
     * A KRPC **error** (`y == "e"`): `{t, y:"e", e:[code, message]}`, built by
     * libtorrent's `incoming_error`.
     */
    public class ErrorMessage(
        override val transactionId: ByteArray,
        /** Numeric error code (201 generic, 203 protocol, 205 message-too-big, …). */
        public val code: Int,
        /** Human-readable error message. */
        public val message: String,
    ) : DhtMessage() {
        override val messageType: Char get() = 'e'
    }

    // --- query argument payloads -------------------------------------------------

    /**
     * The typed contents of a query's `a` dictionary, minus the always-present
     * `id`. Each subtype corresponds to one BEP-5/44/51 query.
     */
    public sealed class Args {
        /** `ping`: no arguments beyond `id`. */
        public object Ping : Args()

        /** `find_node {target}`: BEP-5. */
        public class FindNode(public val target: Sha1Hash) : Args()

        /**
         * `get_peers {info_hash}`: BEP-5. [noseed]/[scrape] are libtorrent's optional
         * extension flags (`a["noseed"]`, `a["scrape"]`).
         */
        public class GetPeers(
            public val infoHash: Sha1Hash,
            public val noseed: Boolean = false,
            public val scrape: Boolean = false,
        ) : Args()

        /**
         * `announce_peer {info_hash, port, token, implied_port?, seed?, n?}`: BEP-5.
         * When [impliedPort] is set the responder uses the UDP source port instead of
         * [port] (`a["implied_port"] = 1`), and then [port] may be 0.
         */
        public class AnnouncePeer(
            public val infoHash: Sha1Hash,
            public val port: Int,
            public val token: ByteArray,
            public val impliedPort: Boolean = false,
            public val seed: Boolean = false,
            public val name: String? = null,
        ) : Args()

        /** `get {target, seq?}`: BEP-44. [seq] limits the reply to newer mutable items. */
        public class Get(public val target: Sha1Hash, public val seq: Long? = null) : Args()

        /**
         * `put {token, v, [k, sig, seq, salt, cas]}`: BEP-44. [item] is the value to
         * store; [DhtItem.bencodedValue] is what travels as `a["v"]`, and the mutable
         * extras (`k`/`sig`/`seq`/`salt`) come from a [MutableItem]. [cas] is the
         * optional compare-and-swap expected sequence number.
         *
         * [DhtMessage.parse] checks the shape and the size limits of a received item but not
         * its signature, because the write token is cheaper to check first. Call
         * [MutableItem.verify] before trusting one.
         */
        public class Put(
            public val token: ByteArray,
            public val item: DhtItem,
            public val cas: Long? = null,
        ) : Args()

        /**
         * `sample_infohashes {target, num?}`: BEP-51. [num] is a limit some clients send; the
         * specification leaves the sample size to the responder.
         */
        public class SampleInfohashes(public val target: Sha1Hash, public val num: Int? = null) : Args()

        /**
         * A query that names a method this node does not know, or whose arguments break a
         * rule. [code] and [reason] are the KRPC error to answer with.
         */
        public class Invalid(public val code: Int, public val reason: String) : Args()
    }

    // --- response payloads -------------------------------------------------------

    /** The typed contents of a response's `r` dictionary, minus the always-present `id`. */
    public sealed class Reply {
        /** A bare response carrying only `id`: what `ping` (and `announce_peer`) reply with. */
        public object Pong : Reply()

        /**
         * `find_node` / generic node reply: `r{nodes, nodes6}`. The compact node
         * lists are decoded into [nodes] (from `nodes`) and [nodes6] (from `nodes6`).
         */
        public class Nodes(
            public val nodes: List<CompactNode> = emptyList(),
            public val nodes6: List<CompactNode> = emptyList(),
        ) : Reply()

        /**
         * `get_peers` reply: `r{token, values?, nodes?, nodes6?}`. [values] holds the
         * peer endpoints from the `values` list. [token] is the opaque write token to
         * present on a subsequent `announce_peer`.
         */
        public class Peers(
            public val token: ByteArray?,
            public val values: List<Endpoint> = emptyList(),
            public val nodes: List<CompactNode> = emptyList(),
            public val nodes6: List<CompactNode> = emptyList(),
        ) : Reply()

        /**
         * `get` reply: `r{token, nodes?, nodes6?, seq?, v?, k?, sig?}` (BEP-44). When
         * the responder has the item it includes [value]. Otherwise the reply carries only the
         * token and closer nodes.
         */
        public class Item(
            public val token: ByteArray?,
            public val value: ReceivedValue? = null,
            public val nodes: List<CompactNode> = emptyList(),
            public val nodes6: List<CompactNode> = emptyList(),
            /** The `seq` the responder claims to hold, present even when it withheld the value. */
            public val seq: Long? = null,
        ) : Reply()

        /**
         * `sample_infohashes` reply: `r{interval, num, samples, nodes?, nodes6?}` (BEP-51).
         * [num] is how many info-hashes the responder stores and [interval] how many seconds
         * to wait before asking it again.
         */
        public class Samples(
            public val infoHashes: List<Sha1Hash>,
            public val num: Long,
            public val interval: Long,
            public val nodes: List<CompactNode> = emptyList(),
            public val nodes6: List<CompactNode> = emptyList(),
        ) : Reply()
    }

    /**
     * The value of a `get` reply exactly as it arrived, not yet authenticated. The reply does
     * not say which item it answers for: an immutable value is only right if it hashes to the
     * target that was asked for, and a mutable one was signed over a salt that the reply
     * leaves out. So the requester supplies what it knows and gets an item only if it checks out.
     */
    public class ReceivedValue internal constructor(
        private val value: BdecodeNode,
        private val publicKey: ByteArray?,
        private val signature: ByteArray?,
        private val seq: Long?,
    ) {
        /** The immutable item stored under [target], or null if this value is not that item. */
        public fun immutable(target: Sha1Hash): ImmutableItem? =
            ImmutableItem.of(value).takeIf { it.target == target }

        /** The item signed by [publicKey] under [salt], or null if this value is not that item. */
        public fun mutable(publicKey: ByteArray, salt: ByteArray = DhtItems.EMPTY): MutableItem? {
            if (seq == null || signature == null) return null
            if (this.publicKey == null || !this.publicKey.contentEquals(publicKey)) return null
            return MutableItem.received(value, publicKey, seq, signature, salt)
        }
    }

    public companion object {
        /** Default KRPC error code used by `incoming_error` (protocol error). */
        public const val ERROR_PROTOCOL: Int = 203

        /** The query names a method the node does not implement. */
        public const val ERROR_METHOD_UNKNOWN: Int = 204

        /** A `put` value longer than [DhtKeySizes.MAX_VALUE_LEN] (BEP-44). */
        public const val ERROR_VALUE_TOO_BIG: Int = 205

        /** A `put` whose signature does not verify (BEP-44). */
        public const val ERROR_INVALID_SIGNATURE: Int = 206

        /** A `put` salt longer than [DhtKeySizes.MAX_SALT_LEN] (BEP-44). */
        public const val ERROR_SALT_TOO_BIG: Int = 207

        /** A `put` whose `cas` does not match the stored sequence number (BEP-44). */
        public const val ERROR_CAS_MISMATCH: Int = 301

        /** A `put` older than the stored item (BEP-44). */
        public const val ERROR_OLD_SEQUENCE: Int = 302

        // --- query builders ------------------------------------------------------

        /**
         * Build a `ping` query: `{t, y:"q", q:"ping", a:{id}}`. Mirrors the
         * `e["q"]="ping"` branch of `node::send_single_refresh`.
         */
        public fun buildPingQuery(transactionId: ByteArray, nodeId: Sha1Hash): Entry =
            queryEnvelope(transactionId, "ping", nodeId)

        /**
         * Build a `find_node` query: `a{id, target}`. (libtorrent issues this via
         * `refresh`/`bootstrap`; the argument layout matches `incoming_request`'s
         * `find_node` schema.)
         */
        public fun buildFindNodeQuery(transactionId: ByteArray, nodeId: Sha1Hash, target: Sha1Hash): Entry =
            queryEnvelope(transactionId, "find_node", nodeId) { a ->
                a["target"] = Entry.of(target.toByteArray())
            }

        /**
         * Build a `get_peers` query: `a{id, info_hash, noseed?}`. Port of
         * `get_peers::invoke`: `a["info_hash"]=…; if (noseed) a["noseed"]=1`.
         */
        public fun buildGetPeersQuery(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            infoHash: Sha1Hash,
            noseed: Boolean = false,
            scrape: Boolean = false,
        ): Entry = queryEnvelope(transactionId, "get_peers", nodeId) { a ->
            a["info_hash"] = Entry.of(infoHash.toByteArray())
            if (noseed) a["noseed"] = Entry.of(1L)
            if (scrape) a["scrape"] = Entry.of(1L)
        }

        /**
         * Build an `announce_peer` query: `a{id, info_hash, port, token,
         * implied_port?, seed?, n?}`. Port of the `e["q"]="announce_peer"` assembly
         * in `node::announce`'s callback.
         */
        public fun buildAnnouncePeerQuery(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            infoHash: Sha1Hash,
            port: Int,
            token: ByteArray,
            impliedPort: Boolean = false,
            seed: Boolean = false,
            name: String? = null,
        ): Entry = queryEnvelope(transactionId, "announce_peer", nodeId) { a ->
            require(port in 0..0xFFFF) { "port out of range: $port" }
            a["info_hash"] = Entry.of(infoHash.toByteArray())
            a["port"] = Entry.of(port.toLong())
            a["token"] = Entry.of(token)
            if (impliedPort) a["implied_port"] = Entry.of(1L)
            if (seed) a["seed"] = Entry.of(1L)
            if (name != null) a["n"] = Entry.of(name)
        }

        /**
         * Build a `get` query: `a{id, target, seq?}`. Port of `get_item::invoke`
         * (`a["target"]=target`); [seq] is the optional BEP-44 read filter.
         */
        public fun buildGetQuery(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            target: Sha1Hash,
            seq: Long? = null,
        ): Entry = queryEnvelope(transactionId, "get", nodeId) { a ->
            a["target"] = Entry.of(target.toByteArray())
            if (seq != null) a["seq"] = Entry.of(seq)
        }

        /**
         * Build a `put` query: `a{id, token, v, [k, seq, sig, salt, cas]}`. Faithful
         * to `put_data::invoke`: it splices the value in as its exact bencoding, so
         * the signature still verifies, and it adds the mutable extras only for a
         * [MutableItem].
         *
         * It inserts [DhtItem.bencodedValue] via [Entry.Preformatted] so the `v`
         * bytes are byte-identical to what was signed. Re-encoding could reorder
         * dict keys and break the signature.
         */
        public fun buildPutQuery(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            token: ByteArray,
            item: DhtItem,
            cas: Long? = null,
        ): Entry = queryEnvelope(transactionId, "put", nodeId) { a ->
            a["token"] = Entry.of(token)
            a["v"] = Entry.Preformatted(item.bencodedValue)
            if (item is MutableItem) {
                a["k"] = Entry.of(item.publicKey)
                a["seq"] = Entry.of(item.seq)
                val sig = item.signature
                    ?: throw IllegalArgumentException("mutable put requires a signed item (call sign())")
                a["sig"] = Entry.of(sig)
                if (item.salt.isNotEmpty()) a["salt"] = Entry.of(item.salt)
                if (cas != null) a["cas"] = Entry.of(cas)
            }
        }

        /** Build a `sample_infohashes` query: `a{id, target}` (BEP-51). */
        public fun buildSampleInfohashesQuery(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            target: Sha1Hash,
            num: Int? = null,
        ): Entry = queryEnvelope(transactionId, "sample_infohashes", nodeId) { a ->
            a["target"] = Entry.of(target.toByteArray())
            if (num != null) a["num"] = Entry.of(num.toLong())
        }

        /** Build a [Query] model directly into its bencoded [Entry] envelope. */
        public fun build(query: Query): Entry = when (val a = query.args) {
            Args.Ping -> buildPingQuery(query.transactionId, query.nodeId)
            is Args.FindNode -> buildFindNodeQuery(query.transactionId, query.nodeId, a.target)
            is Args.GetPeers ->
                buildGetPeersQuery(query.transactionId, query.nodeId, a.infoHash, a.noseed, a.scrape)
            is Args.AnnouncePeer -> buildAnnouncePeerQuery(
                query.transactionId, query.nodeId, a.infoHash, a.port, a.token,
                a.impliedPort, a.seed, a.name,
            )
            is Args.Get -> buildGetQuery(query.transactionId, query.nodeId, a.target, a.seq)
            is Args.Put -> buildPutQuery(query.transactionId, query.nodeId, a.token, a.item, a.cas)
            is Args.SampleInfohashes ->
                buildSampleInfohashesQuery(query.transactionId, query.nodeId, a.target, a.num)
            is Args.Invalid -> throw IllegalArgumentException("not a query that can be sent: ${a.reason}")
        }.also { env ->
            if (query.readOnly) env["ro"] = Entry.of(1L)
        }

        // --- response builders ---------------------------------------------------

        /**
         * Build a bare response carrying only `id`: `{t, y:"r", r:{id}}`. This is
         * what `ping`/`announce_peer` reply with (`incoming_request` adds nothing
         * beyond `t` and `id`).
         */
        public fun buildPingResponse(transactionId: ByteArray, nodeId: Sha1Hash): Entry =
            responseEnvelope(transactionId, nodeId)

        /**
         * Build a `find_node`-style response: `r{id, nodes?, nodes6?}`. Mirrors
         * `write_nodes_entries`, which writes the compact list under the protocol's
         * `nodes`/`nodes6` key.
         */
        public fun buildNodesResponse(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            nodes: List<CompactNode> = emptyList(),
            nodes6: List<CompactNode> = emptyList(),
        ): Entry = responseEnvelope(transactionId, nodeId) { r ->
            writeNodes(r, nodes, nodes6)
        }

        /**
         * Build a `get_peers` response: `r{id, token, values?, nodes?, nodes6?}`.
         * Port of `lookup_peers` + `write_nodes_entries`: the `values` list holds one
         * compact endpoint string per peer.
         */
        public fun buildPeersResponse(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            token: ByteArray?,
            values: List<Endpoint> = emptyList(),
            nodes: List<CompactNode> = emptyList(),
            nodes6: List<CompactNode> = emptyList(),
        ): Entry = responseEnvelope(transactionId, nodeId) { r ->
            if (token != null) r["token"] = Entry.of(token)
            if (values.isNotEmpty()) {
                val list = Entry.list()
                for (ep in values) list.items.add(Entry.of(ep.encode()))
                r["values"] = list
            }
            writeNodes(r, nodes, nodes6)
        }

        /**
         * Build a `get` (BEP-44) response: `r{id, token, nodes?, nodes6?, [seq, v,
         * k, sig]}`. Port of the `get` branch of `incoming_request` plus
         * `dht_storage::get_mutable_item`/`get_immutable_item`: an immutable item adds
         * only `v`; a mutable item adds `seq` always and `v`/`sig`/`k` when filled.
         *
         * @param item the stored item to return, or null when only nodes/token apply.
         * @param includeValue for a mutable item, whether to include `v`/`sig`/`k`
         *   (libtorrent withholds them when the requester's `seq` is already current).
         */
        public fun buildItemResponse(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            token: ByteArray?,
            item: DhtItem? = null,
            nodes: List<CompactNode> = emptyList(),
            nodes6: List<CompactNode> = emptyList(),
            includeValue: Boolean = true,
        ): Entry = responseEnvelope(transactionId, nodeId) { r ->
            if (token != null) r["token"] = Entry.of(token)
            writeNodes(r, nodes, nodes6)
            when (item) {
                is MutableItem -> {
                    r["seq"] = Entry.of(item.seq)
                    if (includeValue) {
                        r["v"] = Entry.Preformatted(item.bencodedValue)
                        item.signature?.let { r["sig"] = Entry.of(it) }
                        r["k"] = Entry.of(item.publicKey)
                    }
                }
                is ImmutableItem -> {
                    if (includeValue) r["v"] = Entry.Preformatted(item.bencodedValue)
                }
                null -> { /* nodes/token only */ }
            }
        }

        /**
         * Build an error response: `{t, y:"e", e:[code, message]}`. Direct port of
         * `incoming_error(entry&, char const*, int)`.
         */
        public fun buildError(
            transactionId: ByteArray,
            message: String,
            code: Int = ERROR_PROTOCOL,
        ): Entry {
            val e = Entry.dict()
            e["t"] = Entry.of(transactionId)
            e["y"] = Entry.of("e")
            val list = Entry.list()
            list.items.add(Entry.of(code.toLong()))
            list.items.add(Entry.of(message))
            e["e"] = list
            return e
        }

        /**
         * Build a `sample_infohashes` response: `r{id, interval, num, samples, token?, nodes?,
         * nodes6?}` (BEP-51). [num] is the total stored, which can exceed the sample.
         */
        public fun buildSamplesResponse(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            infoHashes: List<Sha1Hash>,
            num: Int,
            intervalSeconds: Int,
            token: ByteArray? = null,
            nodes: List<CompactNode> = emptyList(),
            nodes6: List<CompactNode> = emptyList(),
        ): Entry = responseEnvelope(transactionId, nodeId) { r ->
            val samples = ByteArray(infoHashes.size * NODE_ID_SIZE)
            infoHashes.forEachIndexed { i, hash -> hash.toByteArray().copyInto(samples, i * NODE_ID_SIZE) }
            r["interval"] = Entry.of(intervalSeconds.toLong())
            r["num"] = Entry.of(num.toLong())
            r["samples"] = Entry.of(samples)
            if (token != null) r["token"] = Entry.of(token)
            writeNodes(r, nodes, nodes6)
        }

        /** Each key holds records of one width, so the encoders refuse a node of the other family. */
        private fun writeNodes(r: Entry, nodes: List<CompactNode>, nodes6: List<CompactNode>) {
            if (nodes.isNotEmpty()) r["nodes"] = Entry.of(CompactNodes.encodeV4(nodes))
            if (nodes6.isNotEmpty()) r["nodes6"] = Entry.of(CompactNodes.encodeV6(nodes6))
        }

        // --- envelope assembly helpers -------------------------------------------

        private inline fun queryEnvelope(
            transactionId: ByteArray,
            query: String,
            nodeId: Sha1Hash,
            fillArgs: (Entry) -> Unit = {},
        ): Entry {
            val e = Entry.dict()
            e["t"] = Entry.of(transactionId)
            e["y"] = Entry.of("q")
            e["q"] = Entry.of(query)
            val a = Entry.dict()
            a["id"] = Entry.of(nodeId.toByteArray())
            fillArgs(a)
            e["a"] = a
            return e
        }

        private inline fun responseEnvelope(
            transactionId: ByteArray,
            nodeId: Sha1Hash,
            fillReply: (Entry) -> Unit = {},
        ): Entry {
            val e = Entry.dict()
            e["t"] = Entry.of(transactionId)
            e["y"] = Entry.of("r")
            val r = Entry.dict()
            r["id"] = Entry.of(nodeId.toByteArray())
            fillReply(r)
            e["r"] = r
            return e
        }

        // --- parsing -------------------------------------------------------------

        /**
         * Parse a decoded KRPC envelope [node] into a typed [DhtMessage], or `null`
         * if the message is malformed (not a dict, missing/!string `t` or `y`,
         * unknown `y`, missing payload, or a 20-byte-id violation).
         *
         * This is the read side of what [verifyMessage] guards on the wire: it does
         * the same `dict_find`/length checks libtorrent does in `incoming_request`
         * and the various `*_observer::reply` handlers, but rather than dispatching
         * side effects it returns the structured message. A query with an unknown name or with bad
         * arguments parses into [Args.Invalid], which carries the error to answer with.
         */
        public fun parse(node: BdecodeNode): DhtMessage? {
            if (node.type != BdecodeNode.Type.DICT) return null
            val t = node.dictFindString("t")
            if (!t.isValid) return null
            val tid = t.stringBytes()
            val y = node.dictFindString("y")
            if (!y.isValid) return null
            return when (y.stringValue()) {
                "q" -> parseQuery(node, tid)
                "r" -> parseResponse(node, tid)
                "e" -> parseError(node, tid)
                else -> null
            }
        }

        private fun parseQuery(node: BdecodeNode, tid: ByteArray): DhtMessage? {
            val q = node.dictFindString("q")
            if (!q.isValid) return null
            val a = node.dictFindDict("a")
            if (!a.isValid) return null
            val id = id20(a, "id") ?: return null
            val readOnly = node.dictFindIntValue("ro", 0L) != 0L
            val name = q.stringValue()
            return Query(tid, name, id, parseArgs(name, a), readOnly)
        }

        private val INVALID_ARGUMENTS = Args.Invalid(ERROR_PROTOCOL, "invalid arguments")

        private fun parseArgs(name: String, a: BdecodeNode): Args = when (name) {
            "ping" -> Args.Ping
            "find_node" -> id20(a, "target")?.let { Args.FindNode(it) } ?: INVALID_ARGUMENTS
            "get_peers" -> id20(a, "info_hash")?.let {
                Args.GetPeers(
                    it,
                    noseed = a.dictFindIntValue("noseed", 0L) != 0L,
                    scrape = a.dictFindIntValue("scrape", 0L) != 0L,
                )
            } ?: INVALID_ARGUMENTS
            "announce_peer" -> parseAnnounceArgs(a)
            "get" -> id20(a, "target")?.let {
                Args.Get(it, a.dictFindInt("seq").takeIf { seq -> seq.isValid }?.intValue())
            } ?: INVALID_ARGUMENTS
            "put" -> parsePutArgs(a)
            "sample_infohashes" -> id20(a, "target")?.let {
                val num = a.dictFindInt("num").takeIf { num -> num.isValid }?.intValue()
                Args.SampleInfohashes(it, num?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt())
            } ?: INVALID_ARGUMENTS
            else -> Args.Invalid(ERROR_METHOD_UNKNOWN, "unknown message")
        }

        private fun parseAnnounceArgs(a: BdecodeNode): Args {
            val infoHash = id20(a, "info_hash") ?: return INVALID_ARGUMENTS
            val token = a.dictFindStringBytes("token") ?: return INVALID_ARGUMENTS
            val portNode = a.dictFindInt("port")
            if (!portNode.isValid) return INVALID_ARGUMENTS
            val impliedPort = a.dictFindIntValue("implied_port", 0L) != 0L
            // Check the range as a Long: narrowing first would turn 2^32 + 6881 into 6881.
            val port = portNode.intValue()
            if (port !in 0L..0xFFFFL || (port == 0L && !impliedPort)) {
                return Args.Invalid(ERROR_PROTOCOL, "invalid port")
            }
            return Args.AnnouncePeer(
                infoHash,
                port = port.toInt(),
                token = token,
                impliedPort = impliedPort,
                seed = a.dictFindIntValue("seed", 0L) != 0L,
                name = a.dictFindString("n").takeIf { it.isValid }?.stringValue(),
            )
        }

        /**
         * Read a `put`. Everything that can be checked by looking is checked here, before
         * anything is hashed or verified, in the order libtorrent uses.
         */
        private fun parsePutArgs(a: BdecodeNode): Args {
            val token = a.dictFindStringBytes("token") ?: return INVALID_ARGUMENTS
            val v = a.dictFind("v")
            if (!v.isValid) return INVALID_ARGUMENTS
            if (v.dataSize() > DhtKeySizes.MAX_VALUE_LEN) {
                return Args.Invalid(ERROR_VALUE_TOO_BIG, "message too big")
            }
            if (!isCanonical(v)) return Args.Invalid(ERROR_PROTOCOL, "value is not canonical bencoding")
            val cas = a.dictFindInt("cas").takeIf { it.isValid }?.intValue()

            // Any of these keys announces a mutable item, and then all three have to be there. Half
            // a mutable item is a mistake, not an immutable one.
            val keyNode = a.dictFind("k")
            val sigNode = a.dictFind("sig")
            val seqNode = a.dictFind("seq")
            val saltNode = a.dictFind("salt")
            if (!keyNode.isValid && !sigNode.isValid && !seqNode.isValid && !saltNode.isValid) {
                return Args.Put(token, ImmutableItem.of(v), cas)
            }
            val salt = when (saltNode.type) {
                BdecodeNode.Type.NONE -> DhtItems.EMPTY
                BdecodeNode.Type.STRING -> {
                    if (saltNode.stringLength() > DhtKeySizes.MAX_SALT_LEN) {
                        return Args.Invalid(ERROR_SALT_TOO_BIG, "salt too big")
                    }
                    saltNode.stringBytes()
                }
                else -> return INVALID_ARGUMENTS
            }
            if (seqNode.type != BdecodeNode.Type.INT) return INVALID_ARGUMENTS
            if (seqNode.intValue() < 0) {
                return Args.Invalid(ERROR_PROTOCOL, "invalid (negative) sequence number")
            }
            val item = MutableItem.unverified(
                value = v,
                publicKey = a.dictFindStringBytes("k") ?: return INVALID_ARGUMENTS,
                seq = seqNode.intValue(),
                signature = a.dictFindStringBytes("sig") ?: return INVALID_ARGUMENTS,
                salt = salt,
            ) ?: return INVALID_ARGUMENTS
            return Args.Put(token, item, cas)
        }

        /** A value that is stored and signed as bytes has to have exactly one encoding. */
        private fun isCanonical(v: BdecodeNode): Boolean =
            Bdecode.decodeExact(v.dataSection(), BdecodeLimits.DATAGRAM).isCanonical

        private fun parseResponse(node: BdecodeNode, tid: ByteArray): DhtMessage? {
            val r = node.dictFindDict("r")
            if (!r.isValid) return null
            val id = id20(r, "id") ?: return null

            val token = r.dictFindString("token").takeIf { it.isValid }?.stringBytes()
            val nodes = r.dictFindString("nodes").takeIf { it.isValid }
                ?.let { CompactNodes.decodeV4(it.stringBytes()) } ?: emptyList()
            val nodes6 = r.dictFindString("nodes6").takeIf { it.isValid }
                ?.let { CompactNodes.decodeV6(it.stringBytes()) } ?: emptyList()

            val valuesNode = r.dictFindList("values")
            val vNode = r.dictFind("v")
            val seqNode = r.dictFindInt("seq")
            val samplesNode = r.dictFindString("samples")

            val reply: Reply = when {
                // get_peers reply: a "values" list present.
                valuesNode.isValid -> Reply.Peers(token, parseValues(valuesNode), nodes, nodes6)

                // BEP-51 sample_infohashes reply.
                samplesNode.isValid -> Reply.Samples(
                    parseInfoHashes(samplesNode.stringBytes()),
                    num = r.dictFindIntValue("num", 0L).coerceAtLeast(0L),
                    interval = r.dictFindIntValue("interval", 0L).coerceAtLeast(0L),
                    nodes = nodes,
                    nodes6 = nodes6,
                )

                // BEP-44 get reply: a value, or a seq (mutable item, possibly value-withheld).
                vNode.isValid || seqNode.isValid -> {
                    Reply.Item(
                        token = token,
                        value = parseReceivedValue(r, vNode, seqNode),
                        nodes = nodes,
                        nodes6 = nodes6,
                        seq = if (seqNode.isValid) seqNode.intValue() else null,
                    )
                }

                // A token but no value/values → a get reply that returned only nodes.
                token != null -> Reply.Item(token, null, nodes, nodes6)

                // Otherwise it's a find_node-style nodes reply, or a bare pong.
                nodes.isNotEmpty() || nodes6.isNotEmpty() -> Reply.Nodes(nodes, nodes6)
                else -> Reply.Pong
            }
            return Response(tid, id, reply, r)
        }

        /** Take the value out of a `get` reply. Null when there is none or BEP-44 does not allow it. */
        private fun parseReceivedValue(r: BdecodeNode, v: BdecodeNode, seq: BdecodeNode): ReceivedValue? {
            if (!v.isValid || v.dataSize() > DhtKeySizes.MAX_VALUE_LEN || !isCanonical(v)) return null
            return ReceivedValue(
                v,
                publicKey = r.dictFindStringBytes("k"),
                signature = r.dictFindStringBytes("sig"),
                seq = if (seq.isValid) seq.intValue() else null,
            )
        }

        /** Split a `samples` string into info-hashes, ignoring a partial one at the end. */
        private fun parseInfoHashes(samples: ByteArray): List<Sha1Hash> =
            List(samples.size / NODE_ID_SIZE) { Sha1Hash.of(samples, it * NODE_ID_SIZE) }

        private fun parseError(node: BdecodeNode, tid: ByteArray): DhtMessage? {
            val e = node.dictFindList("e")
            if (!e.isValid || e.listSize() < 2) return null
            val code = e.listAt(0).takeIf { it.type == BdecodeNode.Type.INT }?.intValue()
                ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt() ?: return null
            val msg = e.listAt(1).takeIf { it.type == BdecodeNode.Type.STRING }?.stringValue() ?: ""
            return ErrorMessage(tid, code, msg)
        }

        /**
         * Read a `values` list into endpoints. Handles both the mainline single
         * concatenated-string form and the uTorrent/libtorrent one-string-per-peer
         * form. This is the port of `get_peers_observer::reply` /
         * `aux::read_endpoint_list`: a 6-byte string is a v4 endpoint, an 18-byte
         * string is v6, and a single longer string splits into 6-byte v4 records.
         */
        private fun parseValues(values: BdecodeNode): List<Endpoint> {
            val out = ArrayList<Endpoint>()
            if (values.type != BdecodeNode.Type.LIST) return out
            val n = values.listSize()
            if (n == 1 && values.listAt(0).type == BdecodeNode.Type.STRING) {
                val s = values.listAt(0).stringBytes()
                if (s.size == Endpoint.V6_SIZE) {
                    out.add(Endpoint.decodeV6(s, 0))
                    return out
                }
                // mainline: one string holding many 6-byte v4 records
                var off = 0
                while (off + Endpoint.V4_SIZE <= s.size) {
                    out.add(Endpoint.decodeV4(s, off))
                    off += Endpoint.V4_SIZE
                }
                return out
            }
            for (i in 0 until n) {
                val item = values.listAt(i)
                if (item.type != BdecodeNode.Type.STRING) continue
                val s = item.stringBytes()
                when (s.size) {
                    Endpoint.V4_SIZE -> out.add(Endpoint.decodeV4(s, 0))
                    Endpoint.V6_SIZE -> out.add(Endpoint.decodeV6(s, 0))
                    else -> { /* skip malformed */ }
                }
            }
            return out
        }

        /**
         * Find [key] in dict [d] and return it as a [Sha1Hash] iff it is a 20-byte
         * string, else null. This is the `string_length() == 20` guard libtorrent
         * applies to every id/target/info_hash field.
         */
        private fun id20(d: BdecodeNode, key: String): Sha1Hash? {
            val s = d.dictFindString(key)
            if (!s.isValid || s.stringLength() != NODE_ID_SIZE) return null
            return Sha1Hash.of(s.stringBytes())
        }
    }
}
