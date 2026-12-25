package io.github.yuroyami.kitetorrent.peer

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.alert.TrackerEvent
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class EndpointTest {
    @Test
    fun anAddressAndItsTextAreTheSame() {
        for (text in listOf("0.0.0.0", "1.2.3.4", "255.255.255.255", "::", "::1", "1::", "2001:db8::1", "1:2:3:4:5:6:7:8", "1:0:0:2::3", "::ffff:102:304")) {
            val address = PeerAddress.parseOrNull(text)!!
            assertEquals(address, PeerAddress.parseOrNull(address.toString()), text)
            assertEquals(address, PeerAddress.of(address.bytes))
        }
        assertEquals("1::2:0:0:3", PeerAddress.parseOrNull("1:0:0:0:2:0:0:3").toString())
        for (size in listOf(0, 3, 5, 15, 17)) assertFailsWith<IllegalArgumentException> { PeerAddress.of(ByteArray(size)) }
        val bytes = byteArrayOf(1, 2, 3, 4)
        val address = PeerAddress.of(bytes)
        bytes[0] = 9
        assertEquals("1.2.3.4", address.toString(), "it has a copy")
    }

    @Test
    fun theCompactForm() {
        val v4 = Endpoint.of("1.2.3.4", 0xabcd)!!
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 0xab.toByte(), 0xcd.toByte()), v4.encode())
        assertEquals(v4, Endpoint.decodeV4(byteArrayOf(0) + v4.encode() + byteArrayOf(0), 1))
        val v6 = Endpoint.of("2001:db8::1", 1)!!
        assertEquals(Endpoint.V6_SIZE, v6.encode().size)
        assertEquals(v6, Endpoint.decodeV6(v6.encode()))
        assertEquals("1.2.3.4:43981", "$v4")
        assertEquals("[2001:db8::1]:1", "$v6")
        assertNull(Endpoint.of("a.example", 1))
        for (offset in listOf(-1, 1, Int.MAX_VALUE)) assertFailsWith<IllegalArgumentException> { Endpoint.decodeV4(ByteArray(6), offset) }
        assertFailsWith<IllegalArgumentException> { Endpoint(v4.address, 65_536) }
    }

    @Test
    fun aHostAndAPort() {
        assertEquals("a.example:80", "${HostPort("a.example", 80)}")
        assertEquals("[::1]:80", "${HostPort("::1", 80)}")
        assertNotEquals(HostPort("a", 1), HostPort("a", 2))
        assertFailsWith<IllegalArgumentException> { HostPort("", 1) }
        for (port in listOf(-1, 65_536)) assertFailsWith<IllegalArgumentException> { HostPort("a", port) }
    }

    /** The numbers are those of BEP 15, and the texts those of BEP 3. */
    @Test
    fun trackerEvents() {
        val all = mapOf("none" to 0, "completed" to 1, "started" to 2, "stopped" to 3, "paused" to 4)
        assertEquals(all, TrackerEvent.entries.associate { it.label to it.code })
    }
}
