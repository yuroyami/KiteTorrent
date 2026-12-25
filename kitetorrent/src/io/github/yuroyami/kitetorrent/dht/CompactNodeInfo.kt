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

package io.github.yuroyami.kitetorrent.dht

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder
import io.github.yuroyami.kitetorrent.peer.Endpoint

/**
 * A single entry in a DHT compact `nodes` / `nodes6` list: a 20-byte `NodeId`
 * followed by a compact [Endpoint]. This is the on-wire form produced by
 * libtorrent's `write_nodes_entry` (src/kademlia/node.cpp), which concatenates
 * `id` and `write_endpoint(ep)` for each node.
 *
 * A v4 entry is therefore 26 bytes (20 + 6); a v6 entry is 38 bytes (20 + 18).
 */
public class CompactNode(public val id: Sha1Hash, public val endpoint: Endpoint) {

    override fun equals(other: Any?): Boolean =
        other is CompactNode && id == other.id && endpoint == other.endpoint

    override fun hashCode(): Int = id.hashCode() * 31 + endpoint.hashCode()

    override fun toString(): String = "CompactNode(${id.toHex()}, $endpoint)"
}

/**
 * Encode/decode of the compact `nodes` strings that BEP-5 queries return: the
 * counterpart to libtorrent's `write_nodes_entry` and the inline decode loops in
 * `find_data` / the routing table's `read_nodes`. The IPv4 form ("n4"/`nodes`,
 * 26-byte records) and the IPv6 form ("n6"/`nodes6`, 38-byte records) are encoded
 * here separately because the record width is fixed per family.
 */
public object CompactNodes {

    /** Width of one IPv4 compact node record: 20-byte id + 6-byte endpoint. */
    public const val V4_NODE_SIZE: Int = 26

    /** Width of one IPv6 compact node record: 20-byte id + 18-byte endpoint. */
    public const val V6_NODE_SIZE: Int = 38

    /**
     * The `nodes` string for [nodes]: one 26-byte `id || endpoint` record per node, a port of
     * `write_nodes_entry`. The records carry no length or family, so a reader steps through
     * them at a fixed width.
     *
     * @throws IllegalArgumentException if a node has an IPv6 address.
     */
    public fun encodeV4(nodes: List<CompactNode>): ByteArray = encode(nodes, V4_NODE_SIZE)

    /**
     * The `nodes6` string for [nodes] (BEP 32): one 38-byte `id || endpoint` record per node.
     *
     * @throws IllegalArgumentException if a node has an IPv4 address.
     */
    public fun encodeV6(nodes: List<CompactNode>): ByteArray = encode(nodes, V6_NODE_SIZE)

    private fun encode(nodes: List<CompactNode>, recordSize: Int): ByteArray {
        val out = ByteArrayBuilder(nodes.size * recordSize)
        for (n in nodes) {
            require(20 + n.endpoint.compactSize == recordSize) { "${n.endpoint} is of the wrong address family" }
            out.append(n.id.toByteArray())
            n.endpoint.encodeInto(out)
        }
        return out.toByteArray()
    }

    /**
     * Decode a `nodes` string of fixed-width IPv4 records (26 bytes each). Any
     * trailing partial record is ignored, matching libtorrent's `while (end - in >=
     * 26)` style loops.
     */
    public fun decodeV4(buf: ByteArray): List<CompactNode> = decode(buf, V4_NODE_SIZE, v6 = false)

    /**
     * Decode a `nodes6` string of fixed-width IPv6 records (38 bytes each). Any
     * trailing partial record is ignored.
     */
    public fun decodeV6(buf: ByteArray): List<CompactNode> = decode(buf, V6_NODE_SIZE, v6 = true)

    private fun decode(buf: ByteArray, recordSize: Int, v6: Boolean): List<CompactNode> {
        val out = ArrayList<CompactNode>(buf.size / recordSize)
        var off = 0
        while (off + recordSize <= buf.size) {
            val id = Sha1Hash.of(buf, off)
            val ep = if (v6) Endpoint.decodeV6(buf, off + 20) else Endpoint.decodeV4(buf, off + 20)
            out.add(CompactNode(id, ep))
            off += recordSize
        }
        return out
    }
}
