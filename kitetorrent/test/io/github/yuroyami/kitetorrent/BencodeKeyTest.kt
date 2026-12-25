package io.github.yuroyami.kitetorrent

import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.dht.ImmutableItem
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Dictionary keys are bytes: nothing about them may depend on their being text. */
class BencodeKeyTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** Encodes by hand, so the encoder under test has an independent reference. */
    private fun dictOf(keys: List<ByteArray>): ByteArray {
        var out = "d".encodeToByteArray()
        for (k in keys) out += "${k.size}:".encodeToByteArray() + k + "i1e".encodeToByteArray()
        return out + "e".encodeToByteArray()
    }

    private fun assertRoundTrips(encoded: ByteArray) =
        assertContentEquals(encoded, Bencode.encode(Entry.from(Bdecode.decode(encoded))))

    @Test
    fun keys_that_decode_to_the_same_text_stay_apart() {
        val a = bytes(0xff, 0x41)
        val b = bytes(0xfe, 0x41)
        assertEquals(a.decodeToString(), b.decodeToString())
        val encoded = dictOf(listOf(b, a))
        assertEquals(2, Entry.from(Bdecode.decode(encoded)).dict().size)
        assertRoundTrips(encoded)
    }

    @Test
    fun every_byte_value_survives_as_a_key() {
        assertRoundTrips(dictOf((0..255).map { bytes(it) }))
        assertRoundTrips(dictOf(listOf(ByteArray(256) { it.toByte() })))
        assertRoundTrips(dictOf(listOf(bytes(), bytes(0), bytes(0, 0), bytes('a'.code, 0, 'b'.code))))
    }

    @Test
    fun keys_sort_by_unsigned_bytes() {
        val random = Random(51)
        val texts = listOf("", "a", "ab", "abc", "b", "é", "\u0000", "z", "\uD83D\uDE00", "\uFFFD", "日本")
        val keys = texts.map { it.encodeToByteArray() } + List(200) { random.nextBytes(1 + it % 7) }
        val distinct = keys.distinctBy { it.toList() }
        // Hex text sorts the same way as the unsigned bytes it stands for.
        val expected = distinct.sortedBy { k -> k.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') } }

        val dict = Entry.dict()
        for (k in distinct.shuffled(random)) dict.map[BencodeKey.of(k)] = Entry.of(1L)
        assertContentEquals(dictOf(expected), Bencode.encode(dict))
    }

    @Test
    fun a_key_is_immutable() {
        val source = bytes(1, 2, 3)
        val key = BencodeKey.of(source)
        source[0] = 9
        key.toByteArray()[1] = 9
        assertContentEquals(bytes(1, 2, 3), key.toByteArray())
        assertEquals(BencodeKey.of(bytes(1, 2, 3)), key)
        assertNotEquals(BencodeKey.of(source), key)
    }

    @Test
    fun text_overloads_reach_the_same_entries() {
        val map = Entry.dict().map
        map["name"] = Entry.of("x")
        assertTrue("name" in map)
        assertEquals("x", map[BencodeKey.of("name")]?.string())
        assertEquals("x", map.remove("name")?.string())
        assertNull(map["name"])
    }

    @Test
    fun a_dht_value_can_be_edited_without_touching_its_binary_keys() {
        val original = dictOf(listOf(bytes(0xfe, 0x41), bytes(0xff, 0x41)))
        val item = ImmutableItem.fromBencoded(original)
        assertContentEquals(original, Bencode.encode(item.value))

        val value = item.value
        value["a"] = Entry.of(1L)
        val edited = dictOf(listOf(bytes('a'.code), bytes(0xfe, 0x41), bytes(0xff, 0x41)))
        assertContentEquals(edited, Bencode.encode(value))
        assertContentEquals(edited, ImmutableItem.of(value).bencodedValue)
        assertContentEquals(original, item.bencodedValue)
    }
}
