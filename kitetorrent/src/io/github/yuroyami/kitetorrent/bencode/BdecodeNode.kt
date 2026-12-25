// Derived from libtorrent 2.0.12: include/libtorrent/bdecode.hpp
// Copyright (c) 2015-2016, Alden Torres
// Copyright (c) 2015-2020, 2022, Arvid Norberg
// Copyright (c) 2017, Pavel Pimenov
// Copyright (c) 2017, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.bencode

import kotlin.concurrent.Volatile

/**
 * A node in the tree produced by [Bdecode]. The port of libtorrent's `bdecode_node`
 * (bdecode.hpp). Every node knows the byte span it occupies in the parsed buffer, so
 * [dataSection] can hand back the exact bytes a node was parsed from. That is what
 * makes correct info-hashing possible: the v1 info-hash is
 * `SHA-1(info-dict's dataSection)`.
 *
 * A node is a small view into a token table shared by the whole document. Holding any
 * node therefore keeps the entire parsed buffer in memory; use [detached] to keep a
 * small part of a large document.
 *
 * ### Ownership
 * It does not change, so any thread may use it.
 */
public class BdecodeNode internal constructor(
    private val buffer: ByteArray,
    private val tokens: TokenTable,
    private val token: Int,
) {
    public enum class Kind { NONE, DICT, LIST, STRING, INT }

    public val type: Kind = tokens.type(token)

    // The tokens of the direct children, keys and values alternating in a dictionary.
    // Built on first use, so walking a list by index does not rescan it every time.
    @Volatile
    private var childTokens: IntArray? = null

    /** True if this is a real node (not the [none] sentinel / a failed lookup). */
    public val isValid: Boolean get() = type != Kind.NONE

    /** Byte offset of this node in the originally parsed buffer. */
    public fun dataOffset(): Int = tokens.start(token)

    /** Number of bytes this node was parsed from, framing included. */
    public fun dataSize(): Int = tokens.end(token) - tokens.start(token)

    /**
     * The exact bytes this node was parsed from, including the framing characters
     * (`d…e`, `l…e`, `i…e`, `<len>:<bytes>`). For the `info` dictionary this is the
     * preimage of the info-hash.
     */
    public fun dataSection(): ByteArray = buffer.copyOfRange(tokens.start(token), tokens.end(token))

    /** This node and its children as a document of its own, which does not hold on to the original buffer. */
    public fun detached(): BdecodeNode {
        if (!isValid) return none
        // These bytes were parsed once already, so only the limits need to be out of the way.
        val limits = BdecodeLimits(maxTokens = Int.MAX_VALUE, maxDepth = Int.MAX_VALUE)
        return Bdecode.decodePrefix(dataSection(), limits).node
    }

    // --- integers --------------------------------------------------------------

    public fun intValue(): Long {
        check(type == Kind.INT) { "node is not an int: $type" }
        // The decoder has already checked the digits and the range.
        var i = tokens.start(token) + 1
        val negative = buffer[i] == '-'.code.toByte()
        if (negative) i++
        var value = 0L
        while (i < tokens.end(token) - 1) value = value * 10 + (buffer[i++] - '0'.code)
        return if (negative) -value else value
    }

    // --- strings ---------------------------------------------------------------

    /** Raw string bytes (not NUL-terminated, may be binary). */
    public fun stringBytes(): ByteArray = buffer.copyOfRange(stringOffset(), tokens.end(token))

    /** String value decoded as UTF-8, for text fields. */
    public fun stringValue(): String = buffer.decodeToString(stringOffset(), tokens.end(token))

    public fun stringLength(): Int = tokens.end(token) - stringOffset()

    /** Byte offset of the string *content* (after the `<len>:`) in the buffer. */
    public fun stringOffset(): Int {
        check(type == Kind.STRING) { "node is not a string: $type" }
        return tokens.start(token) + tokens.extra(token)
    }

    // --- lists -----------------------------------------------------------------

    public fun listSize(): Int {
        check(type == Kind.LIST) { "node is not a list: $type" }
        return children().size
    }

    public fun listAt(i: Int): BdecodeNode {
        check(type == Kind.LIST) { "node is not a list: $type" }
        return nodeAt(children()[checkIndex(i, children().size)])
    }

    public fun listStringValueAt(i: Int, default: String = ""): String {
        val n = listAtOrNone(i)
        return if (n.type == Kind.STRING) n.stringValue() else default
    }

    public fun listIntValueAt(i: Int, default: Long = 0L): Long {
        val n = listAtOrNone(i)
        return if (n.type == Kind.INT) n.intValue() else default
    }

    private fun listAtOrNone(i: Int): BdecodeNode =
        if (type != Kind.LIST || i !in children().indices) none else listAt(i)

    // --- dictionaries ----------------------------------------------------------

    public fun dictSize(): Int {
        check(type == Kind.DICT) { "node is not a dict: $type" }
        return children().size / 2
    }

    /** The i-th (key, value) pair, in parse order. */
    public fun dictAt(i: Int): Pair<ByteArray, BdecodeNode> {
        checkIndex(i, dictSize())
        return nodeAt(children()[2 * i]).stringBytes() to nodeAt(children()[2 * i + 1])
    }

    /** Look up [key]; returns the [none] sentinel if absent or this isn't a dict. */
    public fun dictFind(key: String): BdecodeNode = dictFind(key.encodeToByteArray())

    public fun dictFind(key: ByteArray): BdecodeNode {
        if (type != Kind.DICT) return none
        // Walk the tokens directly: most dictionaries are only ever searched, so there is
        // no reason to build the child index for them.
        var at = token + 1
        while (at < tokens.extra(token)) {
            if (keyEquals(at, key)) return nodeAt(at + 1)
            at = tokens.next(at + 1)
        }
        return none
    }

    public fun dictFindDict(key: String): BdecodeNode = dictFind(key).takeIf { it.type == Kind.DICT } ?: none
    public fun dictFindList(key: String): BdecodeNode = dictFind(key).takeIf { it.type == Kind.LIST } ?: none
    public fun dictFindString(key: String): BdecodeNode = dictFind(key).takeIf { it.type == Kind.STRING } ?: none
    public fun dictFindInt(key: String): BdecodeNode = dictFind(key).takeIf { it.type == Kind.INT } ?: none

    public fun dictFindStringValue(key: String, default: String = ""): String {
        val n = dictFind(key)
        return if (n.type == Kind.STRING) n.stringValue() else default
    }

    public fun dictFindStringBytes(key: String): ByteArray? {
        val n = dictFind(key)
        return if (n.type == Kind.STRING) n.stringBytes() else null
    }

    public fun dictFindIntValue(key: String, default: Long = 0L): Long {
        val n = dictFind(key)
        return if (n.type == Kind.INT) n.intValue() else default
    }

    override fun toString(): String = when (type) {
        Kind.NONE -> "none"
        Kind.INT -> "int(${intValue()})"
        Kind.STRING -> "string(${stringValue()})"
        Kind.LIST -> "list[${listSize()}]"
        Kind.DICT -> "dict{${dictSize()}}"
    }

    // --- internals ---------------------------------------------------------------

    private fun nodeAt(child: Int) = BdecodeNode(buffer, tokens, child)

    private fun children(): IntArray {
        childTokens?.let { return it }
        val end = tokens.extra(token)
        var count = 0
        var at = token + 1
        while (at < end) { count++; at = tokens.next(at) }
        val result = IntArray(count)
        at = token + 1
        for (i in 0 until count) { result[i] = at; at = tokens.next(at) }
        childTokens = result
        return result
    }

    private fun keyEquals(keyToken: Int, key: ByteArray): Boolean {
        val from = tokens.start(keyToken) + tokens.extra(keyToken)
        if (tokens.end(keyToken) - from != key.size) return false
        for (i in key.indices) if (buffer[from + i] != key[i]) return false
        return true
    }

    // Kotlin/JS does not check array bounds, so an index is checked by hand.
    private fun checkIndex(i: Int, size: Int): Int {
        if (i !in 0 until size) throw IndexOutOfBoundsException("index $i, size $size")
        return i
    }

    public companion object {
        /** The sentinel returned for "not found" / default-constructed, type == NONE. */
        public val none: BdecodeNode = BdecodeNode(ByteArray(0), TokenTable().apply { add(Kind.NONE, 0, 0, 0) }, 0)
    }
}
