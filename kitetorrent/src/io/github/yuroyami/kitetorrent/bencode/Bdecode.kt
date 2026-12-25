// Derived from libtorrent 2.0.12: src/bdecode.cpp
// Copyright (c) 2015-2020, 2022, Arvid Norberg
// Copyright (c) 2016-2017, 2019, Alden Torres
// Copyright (c) 2016-2017, Andrei Kurushin
// Copyright (c) 2016-2017, Steven Siloti
// Copyright (c) 2017, Pavel Pimenov
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.bencode

/**
 * How much input a decode may accept. Each trust boundary has its own preset, because
 * a UDP datagram from a stranger has no business holding as many values as a torrent.
 *
 * A decoded value costs [Bdecode.BYTES_PER_TOKEN] bytes, and while the token table
 * grows the decoder briefly holds up to three times that. A limit of N tokens therefore
 * means at most `36 * N` bytes on top of the input, whatever the input looks like.
 */
public data class BdecodeLimits(
    /** The largest buffer accepted, in bytes. */
    val maxBytes: Int = Int.MAX_VALUE,
    /** The most values accepted. Every dictionary key counts as one. */
    val maxTokens: Int = Bdecode.DEFAULT_TOKEN_LIMIT,
    /** How deeply lists and dictionaries may nest. */
    val maxDepth: Int = Bdecode.DEFAULT_DEPTH_LIMIT,
) {
    init {
        require(maxBytes >= 0 && maxTokens >= 0 && maxDepth >= 0) { "limits must not be negative" }
    }

    public companion object {
        /** A `.torrent` file or an info dictionary: up to 108 MB of tokens. */
        public val METAINFO: BdecodeLimits = BdecodeLimits(maxBytes = 100 * 1024 * 1024, maxTokens = 3_000_000)

        /**
         * Resume data. It holds a whole info dictionary and then some values for each piece and
         * file, so whatever loads under [METAINFO] has to fit here with room to spare.
         */
        public val RESUME: BdecodeLimits = BdecodeLimits(maxBytes = 200 * 1024 * 1024, maxTokens = 6_000_000)

        /** A tracker reply: up to 9 MB of tokens. */
        public val TRACKER: BdecodeLimits = BdecodeLimits(maxBytes = 4 * 1024 * 1024, maxTokens = 250_000, maxDepth = 10)

        /** An extension message from a peer: up to 144 kB of tokens. */
        public val PEER_MESSAGE: BdecodeLimits = BdecodeLimits(maxBytes = 1024 * 1024, maxTokens = 4_000, maxDepth = 10)

        /** A DHT datagram: up to 36 kB of tokens. */
        public val DATAGRAM: BdecodeLimits = BdecodeLimits(maxBytes = 65_535, maxTokens = 1_000, maxDepth = 20)
    }
}

/** A departure from canonical bencoding that still leaves the meaning readable. */
public enum class BdecodeSoftError {
    /** An integer or string length is written with a leading zero, such as `i03e`. */
    LEADING_ZERO,

    /** The integer `i-0e`. */
    NEGATIVE_ZERO,

    /**
     * A dictionary holds the same key twice in a row. Lookups return the first. Two equal keys
     * with others in between are out of order, and are reported as [UNSORTED_KEYS].
     */
    DUPLICATE_KEY,

    /** The keys of a dictionary are not in ascending byte order. */
    UNSORTED_KEYS,

    /** Bytes remain after the value. Only [Bdecode.decodeExact] reports this. */
    TRAILING_BYTES,
}

/** A decoded value together with what the decoder noticed while reading it. */
public class BdecodeResult internal constructor(
    /** The value. */
    public val node: BdecodeNode,
    /** How many bytes of the input the value occupies. Anything after them was not read. */
    public val consumed: Int,
    /** Every kind of non-canonical encoding seen. */
    public val softErrors: Set<BdecodeSoftError>,
) {
    /** True when encoding the value again would produce the same bytes. */
    public val isCanonical: Boolean get() = softErrors.isEmpty()
}

/**
 * Bencode *decoder*, the port of libtorrent's `bdecode()` (src/bdecode.cpp).
 *
 * Like libtorrent's, it stores the result as a flat table of fixed-size tokens that
 * point into the input, and it keeps its own stack instead of recursing. A
 * [BdecodeNode] is a view of one token, so memory use follows the number of values and
 * not their shape. The input is not copied and must not be modified while a node made
 * from it is in use.
 *
 * Three entry points:
 *  - [decodeExact] when the buffer should hold one value and nothing else;
 *  - [decodePrefix] when raw bytes follow the value, as in a `ut_metadata` message;
 *  - [decode] for the bare value, ignoring what follows it.
 */
public object Bdecode {

    public const val DEFAULT_DEPTH_LIMIT: Int = 100
    public const val DEFAULT_TOKEN_LIMIT: Int = 2_000_000

    /** Memory held for each decoded value: three 32-bit integers. */
    public const val BYTES_PER_TOKEN: Int = 12

    /** Decode [buffer]; throws [BdecodeException] on malformed input. */
    public fun decode(
        buffer: ByteArray,
        depthLimit: Int = DEFAULT_DEPTH_LIMIT,
        tokenLimit: Int = DEFAULT_TOKEN_LIMIT,
    ): BdecodeNode = decodePrefix(buffer, BdecodeLimits(maxTokens = tokenLimit, maxDepth = depthLimit)).node

    /** Decode [buffer]; returns null instead of throwing on malformed input. */
    public fun decodeOrNull(
        buffer: ByteArray,
        depthLimit: Int = DEFAULT_DEPTH_LIMIT,
        tokenLimit: Int = DEFAULT_TOKEN_LIMIT,
    ): BdecodeNode? =
        decodePrefixOrNull(buffer, BdecodeLimits(maxTokens = tokenLimit, maxDepth = depthLimit))?.node

    /**
     * Decode a [buffer] that should hold exactly one value. Bytes after the value are
     * reported as [BdecodeSoftError.TRAILING_BYTES], so a caller that needs canonical
     * input checks [BdecodeResult.isCanonical] and nothing else.
     */
    public fun decodeExact(buffer: ByteArray, limits: BdecodeLimits = BdecodeLimits()): BdecodeResult =
        Parser(buffer, limits).parse(reportTrailing = true)

    /** [decodeExact], returning null instead of throwing on malformed input. */
    public fun decodeExactOrNull(buffer: ByteArray, limits: BdecodeLimits = BdecodeLimits()): BdecodeResult? =
        try { decodeExact(buffer, limits) } catch (_: BdecodeException) { null }

    /** Decode the value at the start of [buffer]. [BdecodeResult.consumed] says where it ends. */
    public fun decodePrefix(buffer: ByteArray, limits: BdecodeLimits = BdecodeLimits()): BdecodeResult =
        Parser(buffer, limits).parse(reportTrailing = false)

    /** [decodePrefix], returning null instead of throwing on malformed input. */
    public fun decodePrefixOrNull(buffer: ByteArray, limits: BdecodeLimits = BdecodeLimits()): BdecodeResult? =
        try { decodePrefix(buffer, limits) } catch (_: BdecodeException) { null }

    private class Parser(private val buf: ByteArray, private val limits: BdecodeLimits) {
        private var pos = 0
        private val tokens = TokenTable()
        private val softErrors = mutableSetOf<BdecodeSoftError>()

        // The open containers, innermost last: each one's token, and the token of the
        // last key read in it (-1 for a list, or before the first key).
        private var stack = IntArray(16)
        private var lastKeys = IntArray(16)
        private var depth = 0

        // The token table indexes with 28 bits, so an unlimited caller is still capped here.
        private val maxTokens = minOf(limits.maxTokens, TokenTable.MAX_EXTRA)

        private fun fail(e: BdecodeError, at: Int): Nothing = throw BdecodeException(e, at)

        fun parse(reportTrailing: Boolean): BdecodeResult {
            if (buf.size > limits.maxBytes) fail(BdecodeError.LIMIT_EXCEEDED, limits.maxBytes)
            do step() while (depth > 0)
            if (reportTrailing && pos < buf.size) softErrors.add(BdecodeSoftError.TRAILING_BYTES)
            return BdecodeResult(BdecodeNode(buf, tokens.trimmed(), 0), pos, softErrors.toSet())
        }

        /** Read one value, or the end of the innermost container. */
        private fun step() {
            if (pos >= buf.size) fail(BdecodeError.UNEXPECTED_EOF, pos)
            if (depth > 0) {
                val inDict = tokens.type(stack[depth - 1]) == BdecodeNode.Type.DICT
                if (buf[pos] == END) {
                    pos++
                    tokens.close(stack[--depth], pos)
                    return
                }
                if (inDict) readKey()
            }
            readValue()
        }

        private fun readKey() {
            // only a digit may start a key, because a key must be a string
            if (buf[pos] !in ZERO..NINE) fail(BdecodeError.EXPECTED_DIGIT, pos)
            val key = readString()
            val previous = lastKeys[depth - 1]
            if (previous >= 0) {
                val order = compareStrings(previous, key)
                if (order == 0) softErrors.add(BdecodeSoftError.DUPLICATE_KEY)
                if (order > 0) softErrors.add(BdecodeSoftError.UNSORTED_KEYS)
            }
            lastKeys[depth - 1] = key
            if (pos >= buf.size || buf[pos] == END) fail(BdecodeError.EXPECTED_VALUE, pos)
        }

        private fun readValue() {
            if (depth >= limits.maxDepth) fail(BdecodeError.DEPTH_EXCEEDED, pos)
            when (buf[pos]) {
                'i'.code.toByte() -> readInt()
                'l'.code.toByte() -> open(BdecodeNode.Type.LIST)
                'd'.code.toByte() -> open(BdecodeNode.Type.DICT)
                in ZERO..NINE -> readString()
                else -> fail(BdecodeError.EXPECTED_VALUE, pos)
            }
        }

        private fun addToken(type: BdecodeNode.Type, start: Int, end: Int, extra: Int): Int {
            if (tokens.size >= maxTokens) fail(BdecodeError.LIMIT_EXCEEDED, start)
            return tokens.add(type, start, end, extra)
        }

        private fun open(type: BdecodeNode.Type) {
            if (depth == stack.size) {
                stack = stack.copyOf(depth * 2)
                lastKeys = lastKeys.copyOf(depth * 2)
            }
            stack[depth] = addToken(type, pos, pos, 0)
            lastKeys[depth] = -1
            depth++
            pos++
        }

        private fun readInt() {
            val start = pos++        // the 'i'
            if (pos >= buf.size) fail(BdecodeError.UNEXPECTED_EOF, pos)
            val negative = buf[pos] == '-'.code.toByte()
            if (negative) pos++
            val digits = pos
            val value = readDigits('e'.code.toByte(), BdecodeError.UNEXPECTED_EOF)
            if (pos == digits) fail(BdecodeError.EXPECTED_DIGIT, pos) // "ie" or "i-e"
            if (negative && value == 0L) softErrors.add(BdecodeSoftError.NEGATIVE_ZERO)
            pos++                    // the 'e'
            addToken(BdecodeNode.Type.INT, start, pos, 0)
        }

        private fun readString(): Int {
            val start = pos          // the first digit of the length
            val length = readDigits(':'.code.toByte(), BdecodeError.EXPECTED_COLON)
            if (length > buf.size - pos - 1) fail(BdecodeError.UNEXPECTED_EOF, pos)
            pos++                    // the ':'
            val content = pos
            if (content - start > TokenTable.MAX_EXTRA) fail(BdecodeError.OVERFLOW, start)
            pos += length.toInt()
            return addToken(BdecodeNode.Type.STRING, start, pos, content - start)
        }

        /** Read digits up to [terminator], leaving [pos] on it. Accumulation is overflow-checked. */
        private fun readDigits(terminator: Byte, onMissing: BdecodeError): Long {
            val start = pos
            var value = 0L
            while (pos < buf.size && buf[pos] != terminator) {
                val d = buf[pos] - ZERO
                if (d < 0 || d > 9) fail(BdecodeError.EXPECTED_DIGIT, pos)
                if (value > (Long.MAX_VALUE - d) / 10) fail(BdecodeError.OVERFLOW, pos)
                value = value * 10 + d
                pos++
            }
            if (pos >= buf.size) fail(onMissing, pos)
            if (pos - start > 1 && buf[start] == ZERO) softErrors.add(BdecodeSoftError.LEADING_ZERO)
            return value
        }

        private fun compareStrings(a: Int, b: Int): Int {
            var i = tokens.start(a) + tokens.extra(a)
            var j = tokens.start(b) + tokens.extra(b)
            val iEnd = tokens.end(a)
            val jEnd = tokens.end(b)
            while (i < iEnd && j < jEnd) {
                val d = (buf[i++].toInt() and 0xff) - (buf[j++].toInt() and 0xff)
                if (d != 0) return d
            }
            return (iEnd - i) - (jEnd - j)
        }
    }

    private const val ZERO = '0'.code.toByte()
    private const val NINE = '9'.code.toByte()
    private const val END = 'e'.code.toByte()
}

/**
 * The flat result of a decode, three integers per token in document order:
 *  - the offset of the token's first byte;
 *  - the offset just past its last byte;
 *  - its type in the low three bits, and above them the distance from the first byte to
 *    a string's content, or the index of the token that follows a container.
 */
internal class TokenTable(private var words: IntArray = IntArray(3 * 16), size: Int = 0) {
    var size: Int = size
        private set

    fun add(type: BdecodeNode.Type, start: Int, end: Int, extra: Int): Int {
        val at = size * 3
        if (at == words.size) words = words.copyOf(words.size * 2)
        words[at] = start
        words[at + 1] = end
        words[at + 2] = type.ordinal or (extra shl TYPE_BITS)
        return size++
    }

    /** Mark container [token] as ending at offset [end], with everything added since inside it. */
    fun close(token: Int, end: Int) {
        words[token * 3 + 1] = end
        words[token * 3 + 2] = type(token).ordinal or (size shl TYPE_BITS)
    }

    fun start(token: Int): Int = words[token * 3]
    fun end(token: Int): Int = words[token * 3 + 1]
    fun extra(token: Int): Int = words[token * 3 + 2] ushr TYPE_BITS
    fun type(token: Int): BdecodeNode.Type = TYPES[words[token * 3 + 2] and ((1 shl TYPE_BITS) - 1)]

    /** The index of the token after [token] and everything inside it. */
    fun next(token: Int): Int = when (type(token)) {
        BdecodeNode.Type.LIST, BdecodeNode.Type.DICT -> extra(token)
        else -> token + 1
    }

    /** The same tokens without the spare room left over from growing. */
    fun trimmed(): TokenTable =
        if (words.size == size * 3) this else TokenTable(words.copyOf(size * 3), size)

    companion object {
        private const val TYPE_BITS = 3

        /** The largest value that fits above the type bits. */
        const val MAX_EXTRA = (1 shl (31 - TYPE_BITS)) - 1

        private val TYPES = BdecodeNode.Type.entries.toTypedArray()
    }
}
