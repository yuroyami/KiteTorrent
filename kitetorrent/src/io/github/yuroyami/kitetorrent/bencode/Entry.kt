// Derived from libtorrent 2.0.12: include/libtorrent/entry.hpp
// Copyright (c) 2003-2009, 2013-2020, Arvid Norberg
// Copyright (c) 2016-2017, Alden Torres
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.bencode

/**
 * One node in a bencoded hierarchy: the owning variant type, the port of libtorrent's
 * `entry` (entry.hpp). Use this to *build* structures (a torrent file, a DHT
 * message, resume data) and hand them to [Bencode.encode].
 *
 * A bencode string is a raw byte buffer, not text (BEP 3). The `pieces` field of a
 * torrent, for example, is a run of concatenated 20-byte SHA-1 hashes. So [Str] holds
 * a [ByteArray]. The `text` and `str` helpers cover the common case of UTF-8 keys and
 * values.
 *
 * Dictionary keys are byte strings too, held as [BencodeKey]. They are nearly always
 * ASCII, so everything that takes a key also takes a [String]. [Bencode.encode] sorts
 * keys by raw byte order (required by the spec, and required for info-hashes to match
 * other clients).
 *
 * ### Ownership
 * One owner at a time: lists and dictionaries can be changed, and take no lock. An entry that
 * nobody changes any more can be read from any thread.
 */
public sealed class Entry {

    /** A 64-bit integer (`i…e`). */
    public data class Int(val value: Long) : Entry()

    /** A byte string (`<len>:<bytes>`). */
    public class Str(public val bytes: ByteArray) : Entry() {
        /** The bytes decoded as UTF-8, for the text fields (announce URLs, names…). */
        public val text: String get() = bytes.decodeToString()
        override fun equals(other: Any?): Boolean = other is Str && bytes.contentEquals(other.bytes)
        override fun hashCode(): kotlin.Int = bytes.contentHashCode()
        override fun toString(): String = "Str(${bytes.decodeToString()})"
    }

    /** An ordered list (`l…e`). */
    public class ListEntry(public val items: MutableList<Entry> = mutableListOf()) : Entry() {
        override fun equals(other: Any?): Boolean = other is ListEntry && items == other.items
        override fun hashCode(): kotlin.Int = items.hashCode()
        override fun toString(): String = "ListEntry($items)"
    }

    /** A dictionary (`d…e`). It iterates in insertion order and encodes in canonical order. */
    public class Dict(public val map: BencodeMap = BencodeMap()) : Entry() {
        override fun equals(other: Any?): Boolean = other is Dict && map == other.map
        override fun hashCode(): kotlin.Int = map.hashCode()
        override fun toString(): String = "Dict($map)"
    }

    /** Raw, already-bencoded bytes spliced in verbatim (libtorrent's `preformatted_type`). */
    public class Preformatted(public val bytes: ByteArray) : Entry() {
        override fun equals(other: Any?): Boolean = other is Preformatted && bytes.contentEquals(other.bytes)
        override fun hashCode(): kotlin.Int = bytes.contentHashCode()
    }

    /** Uninitialized. It encodes as an empty string `0:`, matching libtorrent. */
    public object Undefined : Entry()

    // --- typed accessors; throw if the entry is the wrong type (like libtorrent) ----

    public fun integer(): Long = (this as? Int)?.value
        ?: throw IllegalStateException("entry is not an integer: ${typeName()}")

    public fun stringBytes(): ByteArray = (this as? Str)?.bytes
        ?: throw IllegalStateException("entry is not a string: ${typeName()}")

    public fun string(): String = (this as? Str)?.text
        ?: throw IllegalStateException("entry is not a string: ${typeName()}")

    public fun list(): MutableList<Entry> = (this as? ListEntry)?.items
        ?: throw IllegalStateException("entry is not a list: ${typeName()}")

    public fun dict(): BencodeMap = (this as? Dict)?.map
        ?: throw IllegalStateException("entry is not a dict: ${typeName()}")

    /** Dictionary lookup; returns null if this isn't a dict or the key is absent. */
    public fun findKey(key: String): Entry? = (this as? Dict)?.map?.get(key)

    /** Dictionary index/insert. Throws if this entry is not a dict. */
    public operator fun get(key: String): Entry =
        dict()[key] ?: throw IllegalStateException("key not found: $key")

    public operator fun set(key: String, value: Entry) { dict()[key] = value }

    private fun typeName(): String = when (this) {
        is Int -> "int"; is Str -> "string"; is ListEntry -> "list"
        is Dict -> "dict"; is Preformatted -> "preformatted"; Undefined -> "undefined"
    }

    public companion object {
        /** Build a string entry from UTF-8 text. */
        public fun of(text: String): Entry = Str(text.encodeToByteArray())

        /** Build a string entry from raw bytes. */
        public fun of(bytes: ByteArray): Entry = Str(bytes)

        /** Build an integer entry. */
        public fun of(value: Long): Entry = Int(value)

        /** Build an empty dictionary. */
        public fun dict(): Dict = Dict()

        /** Build an empty list. */
        public fun list(): ListEntry = ListEntry()

        /** Convert a parsed [BdecodeNode] tree into an owning, editable [Entry]. */
        public fun from(node: BdecodeNode): Entry = when (node.type) {
            BdecodeNode.Type.INT -> Int(node.intValue())
            BdecodeNode.Type.STRING -> Str(node.stringBytes())
            BdecodeNode.Type.LIST -> ListEntry(MutableList(node.listSize()) { from(node.listAt(it)) })
            BdecodeNode.Type.DICT -> Dict(BencodeMap().apply {
                for (i in 0 until node.dictSize()) {
                    val (k, v) = node.dictAt(i)
                    // The first of two equal keys wins, as it does in BdecodeNode.dictFind.
                    val key = BencodeKey.of(k)
                    if (key !in this) this[key] = from(v)
                }
            })
            BdecodeNode.Type.NONE -> Undefined
        }
    }
}
