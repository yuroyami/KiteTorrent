package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The messages of BEP 14, and who is heard. Two engines that find each other are in `LocalDiscoveryTest`. */
class LsdMessageTest {
    @Test
    fun onlyTheLocalNetworkIsHeard(): Unit = runBlocking {
        val hash = Sha1Hash.of(ByteArray(20) { 1 })
        val message = LsdMessage.build(hash, 6881, "other")
        val inbox = LinkedBlockingQueue(listOf("8.8.8.8", "192.168.1.7").map { UdpPacket(message, it, LsdMessage.PORT) })
        val heard = CopyOnWriteArrayList<HostPort>()
        val socket = object : Multicast {
            override fun send(data: ByteArray) = Unit
            override fun receive(): UdpPacket? = inbox.poll(50, TimeUnit.MILLISECONDS)
            override fun close() = Unit
        }
        val discovery = LocalDiscovery({ mapOf(hash to 1) }, { _, peer -> heard += peer }, { throw it }, open = { socket })
        val job = launch(Dispatchers.Default) { discovery.run() }
        withTimeout(20_000) { while (heard.isEmpty()) delay(5) }
        job.cancelAndJoin()
        assertEquals(listOf(HostPort("192.168.1.7", 6881)), heard.toList())
    }

    @Test
    fun whatAMessageSays() {
        val hash = Sha1Hash.of(ByteArray(20) { it.toByte() })
        val parsed = assertNotNull(LsdMessage.parse(LsdMessage.build(hash, 6881, "me")))
        assertEquals(listOf(hash), parsed.infoHashes)
        assertEquals(6881, parsed.port)
        assertEquals("me", parsed.cookie)
        // others write the names in other ways, and may put several into one
        val other = "BT-SEARCH * HTTP/1.1\r\nhost: x\r\nPORT: 1\r\nInfohash: ${hash.toHex().uppercase()}\r\nInfohash: ${hash.toHex()}\r\n\r\n"
        assertEquals(2, assertNotNull(LsdMessage.parse(other.encodeToByteArray())).infoHashes.size)
        for (wrong in listOf("", "GET / HTTP/1.1\r\n\r\n", "BT-SEARCH * HTTP/1.1\r\nPort: 0\r\nInfohash: ${hash.toHex()}\r\n", "BT-SEARCH * HTTP/1.1\r\nPort: 5\r\nInfohash: ${"zz".repeat(20)}\r\n")) {
            assertNull(LsdMessage.parse(wrong.encodeToByteArray()), wrong)
        }
        assertTrue(LsdMessage.build(hash, 6881, "me").size < 1400)
    }
}
