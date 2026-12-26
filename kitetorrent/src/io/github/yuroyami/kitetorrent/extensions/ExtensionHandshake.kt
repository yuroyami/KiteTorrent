// Derived from libtorrent 2.0.12: src/bt_peer_connection.cpp
// Copyright (c) 2006-2022, Arvid Norberg
// Copyright (c) 2007, Un Shyam
// Copyright (c) 2015, Mikhail Titov
// Copyright (c) 2016-2020, Alden Torres
// Copyright (c) 2016-2017, Andrei Kurushin
// Copyright (c) 2016-2018, Pavel Pimenov
// Copyright (c) 2016-2020, Steven Siloti
// Copyright (c) 2017, Antoine Dahan
// Copyright (c) 2018, Greg Hazel
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.extensions

import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry

/**
 * The BEP-10 extension-protocol handshake: the bencoded dict exchanged as `extended`
 * message id 0 right after the BitTorrent handshake (when the extension reserved bit is
 * set). Port of libtorrent's `bt_peer_connection::write_extensions` /
 * `parse_extensions`.
 *
 * The `m` dict maps extension names → the message id the *sender* wants the peer to use
 * when sending it that extension. So when we receive a peer's handshake, `m[UT_METADATA]`
 * is the id WE must put on `extended` messages we send them; the ids in [build] are the
 * ones we ask them to use toward us.
 */
public object ExtensionHandshake {
    /** `extended` message id reserved for the handshake itself. */
    public const val HANDSHAKE_ID: Int = 0

    /** Ids we advertise for peers to use when sending these extensions to us. */
    public const val UT_METADATA_ID: Int = 1
    public const val UT_PEX_ID: Int = 2

    /** The ids a peer may assign to an extension. Id 0 is the handshake, and turns an extension off. */
    public val MESSAGE_IDS: IntRange = 1..255

    /** The names these extensions go by in the `m` dictionary. */
    public const val UT_METADATA: String = "ut_metadata"
    public const val UT_PEX: String = "ut_pex"

    /** What we call ourselves in `v`. */
    public const val CLIENT_VERSION: String = "KiteTorrent"

    /**
     * Build our handshake payload. [metadataSize] is included only when we know the info size, and an empty
     * [clientVersion] is left out. A private torrent names neither `ut_pex` nor `ut_metadata`.
     */
    public fun build(
        metadataSize: Long? = null,
        clientVersion: String = CLIENT_VERSION,
        listenPort: Int? = null,
        supportUtPex: Boolean = true,
        requestQueue: Int? = null,
        supportUtMetadata: Boolean = true,
    ): ByteArray {
        require(metadataSize == null || metadataSize > 0) { "metadataSize must be positive, was $metadataSize" }
        require(listenPort == null || listenPort in 0..0xffff) { "listenPort $listenPort does not fit in 16 bits" }
        val m = Entry.dict()
        if (supportUtMetadata) m[UT_METADATA] = Entry.of(UT_METADATA_ID.toLong())
        if (supportUtPex) m[UT_PEX] = Entry.of(UT_PEX_ID.toLong())
        val d = Entry.dict()
        d["m"] = m
        if (metadataSize != null) d["metadata_size"] = Entry.of(metadataSize)
        if (clientVersion.isNotEmpty()) d["v"] = Entry.of(clientVersion)
        if (listenPort != null) d["p"] = Entry.of(listenPort.toLong())
        if (requestQueue != null) d["reqq"] = Entry.of(requestQueue.toLong())
        return Bencode.encode(d)
    }

    /** A peer's parsed handshake: the ids to use toward them + the metadata size they reported. */
    public data class Parsed(
        val utMetadataId: Int?,
        val utPexId: Int?,
        val metadataSize: Long?,
        val clientVersion: String?,
        /**
         * Every extension name in the peer's `m` dictionary, usable or not. A later handshake
         * may leave names out, which changes nothing, or give one the id 0, which turns it off.
         */
        val named: Set<String> = emptySet(),
        /** How many requests the peer lets wait (`reqq`). */
        val requestQueue: Int? = null,
    ) {
        val supportsMetadata: Boolean get() = utMetadataId != null
    }

    /**
     * Read a peer's handshake, or null if [payload] is not a bencoded dictionary.
     *
     * A field that cannot be right is reported as absent, because the rest of the handshake
     * is still good: an extension id outside [MESSAGE_IDS], an id that the peer gave to more
     * than one extension (a message sent under it would be ambiguous), and a metadata size
     * that is not between 1 and [maxMetadataSize].
     */
    public fun parse(payload: ByteArray, maxMetadataSize: Int = UtMetadata.MAX_METADATA_SIZE): Parsed? {
        val node = Bdecode.decodePrefixOrNull(payload, BdecodeLimits.PEER_MESSAGE)?.node ?: return null
        if (node.type != BdecodeNode.Kind.DICT) return null
        val m = node.dictFindDict("m")
        val ids = if (m.isValid) usableIds(m) else emptyMap()
        val named = if (m.isValid) (0 until m.dictSize()).mapTo(HashSet()) { m.dictAt(it).first.decodeToString() } else emptySet()
        val size = node.dictFindIntValue("metadata_size", 0L).takeIf { it in 1..maxMetadataSize }
        val version = node.dictFindString("v").takeIf { it.isValid }?.stringValue()
        val queue = node.dictFindIntValue("reqq", 0L).takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
        return Parsed(ids[UT_METADATA], ids[UT_PEX], size, version, named, queue)
    }

    private fun usableIds(m: BdecodeNode): Map<String, Int> {
        val byId = HashMap<Int, MutableSet<String>>()
        for (i in 0 until m.dictSize()) {
            val (name, value) = m.dictAt(i)
            if (value.type != BdecodeNode.Kind.INT) continue
            val id = value.intValue()
            if (id in MESSAGE_IDS.first..MESSAGE_IDS.last) {
                byId.getOrPut(id.toInt()) { HashSet() }.add(name.decodeToString())
            }
        }
        return byId.entries.filter { it.value.size == 1 }.associate { (id, names) -> names.single() to id }
    }
}
