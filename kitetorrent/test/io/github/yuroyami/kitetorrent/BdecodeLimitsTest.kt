package io.github.yuroyami.kitetorrent

import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeError
import io.github.yuroyami.kitetorrent.bencode.BdecodeException
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeSoftError
import io.github.yuroyami.kitetorrent.bencode.BdecodeSoftError.DUPLICATE_KEY
import io.github.yuroyami.kitetorrent.bencode.BdecodeSoftError.LEADING_ZERO
import io.github.yuroyami.kitetorrent.bencode.BdecodeSoftError.NEGATIVE_ZERO
import io.github.yuroyami.kitetorrent.bencode.BdecodeSoftError.TRAILING_BYTES
import io.github.yuroyami.kitetorrent.bencode.BdecodeSoftError.UNSORTED_KEYS
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BdecodeLimitsTest {

    private fun exact(s: String) = Bdecode.decodeExact(s.encodeToByteArray())
    private fun softErrors(s: String): Set<BdecodeSoftError> = exact(s).softErrors

    @Test
    fun departures_from_canonical_form_are_reported() {
        assertEquals(setOf(), softErrors("d0:0:1:ai0e1:bli-1eee"))
        assertEquals(setOf(LEADING_ZERO), softErrors("i03e"))
        assertEquals(setOf(LEADING_ZERO), softErrors("01:a"))
        assertEquals(setOf(NEGATIVE_ZERO), softErrors("i-0e"))
        assertEquals(setOf(DUPLICATE_KEY), softErrors("d1:ai1e1:ai2ee"))
        assertEquals(setOf(UNSORTED_KEYS), softErrors("d1:bi1e1:ai2ee"))
        assertEquals(setOf(UNSORTED_KEYS), softErrors("d2:aai1e1:ai2ee"))
        assertEquals(setOf(TRAILING_BYTES), softErrors("i1ex"))
        // Order is checked within each dictionary, not across nested ones.
        assertEquals(setOf(), softErrors("d1:bd1:ai1ee1:cd1:ai1eee"))
    }

    @Test
    fun lookups_and_conversion_agree_on_a_duplicate_key() {
        val node = exact("d1:ai1e1:ai2ee").node
        assertEquals(1L, node.dictFindIntValue("a"))
        assertEquals("d1:ai1ee", Bencode.encode(Entry.from(node)).decodeToString())
    }

    @Test
    fun resume_data_may_be_larger_than_the_metadata_inside_it() {
        // One token more than a .torrent may hold, in an unknown key that the reader skips.
        val count = BdecodeLimits.METAINFO.maxTokens + 1
        val list = ByteArray(count * 2) { if (it % 2 == 0) '0'.code.toByte() else ':'.code.toByte() }
        fun withList(head: String) = head.encodeToByteArray() + list + "ee".encodeToByteArray()
        assertEquals(null, Bdecode.decodeExactOrNull(withList("d1:zl"), BdecodeLimits.METAINFO))
        val hash = "a".repeat(20)
        val head = "d11:file-format22:libtorrent resume file12:file-versioni1e9:info-hash20:${hash}2:zzl"
        assertEquals(Digest32.of(hash.encodeToByteArray()), ResumeData.read(withList(head)).infoHashV1)
    }

    @Test
    fun a_prefix_decode_says_where_the_value_ends() {
        val result = Bdecode.decodePrefix("d1:ai1eeRAW".encodeToByteArray())
        assertEquals(8, result.consumed)
        assertTrue(result.isCanonical)
    }

    @Test
    fun each_limit_is_exact() {
        val input = "l1:a1:be".encodeToByteArray()
        fun errorWith(limits: BdecodeLimits) =
            assertFailsWith<BdecodeException> { Bdecode.decodeExact(input, limits) }.error

        Bdecode.decodeExact(input, BdecodeLimits(maxBytes = input.size, maxTokens = 3, maxDepth = 2))
        assertEquals(BdecodeError.LIMIT_EXCEEDED, errorWith(BdecodeLimits(maxBytes = input.size - 1)))
        assertEquals(BdecodeError.LIMIT_EXCEEDED, errorWith(BdecodeLimits(maxTokens = 2)))
        assertEquals(BdecodeError.DEPTH_EXCEEDED, errorWith(BdecodeLimits(maxDepth = 1)))
        assertEquals(BdecodeError.LIMIT_EXCEEDED, errorWith(BdecodeLimits(maxTokens = 0)))
    }

    @Test
    fun nesting_does_not_use_the_call_stack() {
        val depth = 200_000
        val input = ByteArray(2 * depth) { if (it < depth) 'l'.code.toByte() else 'e'.code.toByte() }
        val node = Bdecode.decodeExact(input, BdecodeLimits(maxDepth = depth)).node
        assertEquals(1, node.listSize())
        assertEquals(input.size, node.dataSize())
    }

    @Test
    fun a_detached_node_reads_the_same_without_the_document() {
        val document = "d4:infod1:ali1e2:xyi-7ee1:bd1:k1:vee3:pad5:zzzzze".encodeToByteArray()
        val info = Bdecode.decode(document).dictFindDict("info")
        val detached = info.detached()
        document.fill(0)

        assertEquals(0, detached.dataOffset())
        assertEquals("d1:ali1e2:xyi-7ee1:bd1:k1:vee", detached.dataSection().decodeToString())
        assertEquals(-7L, detached.dictFindList("a").listIntValueAt(2))
        assertEquals("v", detached.dictFindDict("b").dictFindStringValue("k"))
    }

    @Test
    fun children_are_reached_by_index_and_bounds_are_checked() {
        val list = Bdecode.decode("li1el1:ae1:bd1:c0:ee".encodeToByteArray())
        assertEquals(4, list.listSize())
        assertEquals("a", list.listAt(1).listStringValueAt(0))
        assertEquals("b", list.listStringValueAt(2))
        assertEquals(1, list.listAt(3).dictSize())
        assertFailsWith<IndexOutOfBoundsException> { list.listAt(4) }
        assertFailsWith<IndexOutOfBoundsException> { list.listAt(-1) }
    }
}
