package io.github.yuroyami.kitetorrent.dht

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Ed25519
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the DHT codec makes of messages that break a rule. */
class HostileDhtMessageTest {

    private val tid = byteArrayOf(1, 2)
    private val id = Sha1Hash.of(ByteArray(20) { 7 })
    private val hash = Sha1Hash.of(ByteArray(20) { 9 })
    private val token = byteArrayOf(4, 4, 4, 4)
    private val keys = Ed25519.createKeypair(ByteArray(32) { it.toByte() })

    private fun parse(e: Entry) = DhtMessage.parse(Bdecode.decode(Bencode.encode(e)))
    private fun argsOf(e: Entry) = assertIs<DhtMessage.Query>(parse(e)).args

    private fun assertInvalid(code: Int, e: Entry) =
        assertEquals(code, assertIs<DhtMessage.Args.Invalid>(argsOf(e)).code)

    private fun announce(port: Long, implied: Boolean = false): Entry =
        DhtMessage.buildAnnouncePeerQuery(tid, id, hash, 1, token, impliedPort = implied)
            .also { it["a"]["port"] = Entry.of(port) }

    /** A `put` with a correct signature over whatever it is given. */
    private fun put(
        value: ByteArray = "5:hello".encodeToByteArray(),
        salt: ByteArray = ByteArray(0),
        seq: Long = 1,
        edit: (Entry) -> Unit = {},
    ): Entry {
        val query = DhtMessage.buildPutQuery(tid, id, token, ImmutableItem.of(Entry.of("x")))
        val a = query["a"]
        a["v"] = Entry.Preformatted(value)
        a["k"] = Entry.of(keys.first)
        a["seq"] = Entry.of(seq)
        a["sig"] = Entry.of(DhtItems.signMutableItem(value, salt, seq, keys.first, keys.second))
        if (salt.isNotEmpty()) a["salt"] = Entry.of(salt)
        edit(a)
        return query
    }

    // --- ports -------------------------------------------------------------------

    @Test
    fun a_port_is_checked_before_it_is_narrowed() {
        for (port in listOf(-1L, 0L, 65_536L, 4_294_974_177L, Long.MAX_VALUE, -Long.MAX_VALUE, -4_294_960_415L)) {
            assertInvalid(203, announce(port))
        }
        assertEquals(6881, assertIs<DhtMessage.Args.AnnouncePeer>(argsOf(announce(6881))).port)
        assertEquals(65_535, assertIs<DhtMessage.Args.AnnouncePeer>(argsOf(announce(65_535))).port)
    }

    @Test
    fun an_implied_port_may_come_with_port_zero_but_not_with_a_wrong_one() {
        assertIs<DhtMessage.Args.AnnouncePeer>(argsOf(announce(0, implied = true)))
        assertInvalid(203, announce(4_294_974_177L, implied = true))
    }

    // --- put ---------------------------------------------------------------------

    @Test
    fun the_reference_put_is_accepted() {
        val item = assertIs<MutableItem>(assertIs<DhtMessage.Args.Put>(argsOf(put(salt = ByteArray(64) { 1 }))).item)
        assertTrue(item.verify())
        assertIs<DhtMessage.Args.Put>(argsOf(put(value = "996:".encodeToByteArray() + ByteArray(996))))
        assertIs<DhtMessage.Args.Put>(argsOf(put(seq = 0)))
        assertIs<DhtMessage.Args.Put>(argsOf(put(seq = Long.MAX_VALUE)))
    }

    @Test
    fun a_signed_put_over_a_limit_is_refused_and_does_not_throw() {
        assertInvalid(207, put(salt = ByteArray(65) { 1 }))
        assertInvalid(205, put(value = "997:".encodeToByteArray() + ByteArray(997)))
        assertInvalid(203, put(seq = -1))
        assertInvalid(203, put(seq = -Long.MAX_VALUE))
    }

    @Test
    fun a_signed_value_has_to_be_canonical() {
        for (v in listOf("i03e", "i-0e", "01:a", "d1:bi1e1:ai2ee", "d1:ai1e1:ai2ee", "l05:helloe")) {
            assertInvalid(203, put(value = v.encodeToByteArray()))
        }
    }

    @Test
    fun half_a_mutable_item_is_not_an_immutable_one() {
        for (missing in listOf("k", "sig", "seq")) assertInvalid(203, put { it.dict().remove(missing) })
        assertInvalid(203, put(salt = byteArrayOf(1)) { a -> listOf("k", "sig", "seq").forEach { a.dict().remove(it) } })
        assertInvalid(203, put { it["k"] = Entry.of(ByteArray(31)) })
        assertInvalid(203, put { it["sig"] = Entry.of(ByteArray(65)) })
        assertInvalid(203, put { it["seq"] = Entry.of("1") })
        assertInvalid(203, put { it["salt"] = Entry.of(1L) })
    }

    @Test
    fun rebuilding_an_item_with_a_wrong_width_returns_null() {
        val v = Bdecode.decode("5:hello".encodeToByteArray())
        val sig = DhtItems.signMutableItem(v.dataSection(), ByteArray(65), 1, keys.first, keys.second)
        assertNull(MutableItem.received(v, keys.first, 1, sig, ByteArray(65)))
        assertNull(MutableItem.received(v, ByteArray(31), 1, sig))
        assertNull(MutableItem.received(v, keys.first, 1, ByteArray(63)))
        assertNull(MutableItem.received(v, keys.first, -1, sig))
    }

    // --- get replies -------------------------------------------------------------

    private fun reply(item: DhtItem, includeValue: Boolean = true): DhtMessage.Reply.Item {
        val e = DhtMessage.buildItemResponse(tid, id, token, item, includeValue = includeValue)
        return assertIs(assertIs<DhtMessage.Response>(parse(e)).reply)
    }

    @Test
    fun a_mutable_reply_verifies_only_with_the_right_key_and_salt() {
        val salt = "test".encodeToByteArray()
        val item = MutableItem.of(Entry.of("value"), keys.first, 3, salt).apply { sign(keys.second) }
        val value = assertNotNull(reply(item).value)

        assertEquals(item.target, assertNotNull(value.mutable(keys.first, salt)).target)
        assertNull(value.mutable(keys.first))
        assertNull(value.mutable(keys.first, "other".encodeToByteArray()))
        assertNull(value.mutable(Ed25519.createKeypair(ByteArray(32)).first, salt))
        // It is no immutable item either, whatever target is claimed for it.
        assertNull(value.immutable(item.target))
    }

    @Test
    fun an_immutable_reply_has_to_hash_to_the_target() {
        val item = ImmutableItem.of(Entry.of("value"))
        val value = assertNotNull(reply(item).value)
        assertContentEquals(item.bencodedValue, assertNotNull(value.immutable(item.target)).bencodedValue)
        assertNull(value.immutable(hash))
        assertNull(value.mutable(keys.first))
    }

    @Test
    fun a_withheld_value_still_reports_its_sequence_number() {
        val item = MutableItem.of(Entry.of("value"), keys.first, 3).apply { sign(keys.second) }
        val reply = reply(item, includeValue = false)
        assertNull(reply.value)
        assertEquals(3L, reply.seq)
    }

    // --- node lists --------------------------------------------------------------

    private val v4 = CompactNode(id, Endpoint(PeerAddress.of(ByteArray(4) { 1 }), 1))
    private val v6 = CompactNode(id, Endpoint(PeerAddress.of(ByteArray(16) { 1 }), 1))

    @Test
    fun each_node_list_takes_one_address_family() {
        assertEquals(26, CompactNodes.encodeV4(listOf(v4)).size)
        assertEquals(38, CompactNodes.encodeV6(listOf(v6)).size)
        assertFailsWith<IllegalArgumentException> { CompactNodes.encodeV4(listOf(v4, v6)) }
        assertFailsWith<IllegalArgumentException> { CompactNodes.encodeV6(listOf(v6, v4)) }
        assertFailsWith<IllegalArgumentException> { DhtMessage.buildNodesResponse(tid, id, nodes = listOf(v6)) }
        assertFailsWith<IllegalArgumentException> { DhtMessage.buildPeersResponse(tid, id, null, nodes6 = listOf(v4)) }
        assertFailsWith<IllegalArgumentException> { DhtMessage.buildItemResponse(tid, id, null, nodes = listOf(v6)) }
    }

    // --- sample_infohashes and unknown methods -------------------------------------

    @Test
    fun sample_infohashes_round_trips_in_both_directions() {
        val args = assertIs<DhtMessage.Args.SampleInfohashes>(
            argsOf(DhtMessage.buildSampleInfohashesQuery(tid, id, hash, num = 10)),
        )
        assertEquals(hash, args.target)
        assertEquals(10, args.num)

        val e = DhtMessage.buildSamplesResponse(
            tid, id, listOf(hash, id), num = 40, intervalSeconds = 60, nodes = listOf(v4), nodes6 = listOf(v6),
        )
        val reply = assertIs<DhtMessage.Reply.Samples>(assertIs<DhtMessage.Response>(parse(e)).reply)
        assertEquals(listOf(hash, id), reply.infoHashes)
        assertEquals(40L, reply.num)
        assertEquals(60L, reply.interval)
        assertEquals(1, reply.nodes.size)
        assertEquals(1, reply.nodes6.size)
    }

    @Test
    fun an_unknown_method_carries_the_error_to_answer_with() {
        val e = DhtMessage.buildPingQuery(tid, id).also { it["q"] = Entry.of("vote") }
        assertInvalid(204, e)
        assertInvalid(203, DhtMessage.buildPingQuery(tid, id).also { it["q"] = Entry.of("find_node") })
    }

    @Test
    fun an_error_code_outside_the_int_range_is_dropped() {
        val e = DhtMessage.buildError(tid, "no")
        (e["e"] as Entry.ListEntry).items[0] = Entry.of(4_294_967_499L)
        assertNull(parse(e))
    }
}
