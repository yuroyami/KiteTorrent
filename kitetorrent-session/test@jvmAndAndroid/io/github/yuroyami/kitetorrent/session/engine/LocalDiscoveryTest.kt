package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.LocalDiscovery
import io.github.yuroyami.kitetorrent.session.net.LsdMessage
import io.github.yuroyami.kitetorrent.session.net.Multicast
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Two engines in one local network find each other without a tracker (BEP 14). */
class LocalDiscoveryTest {
    private val data = ScriptedPeer.data(100_000)

    /** A local network in memory. Everybody in it is at 127.0.0.1. */
    private class Network {
        val members = CopyOnWriteArrayList<LinkedBlockingQueue<ByteArray>>()
        val sent = CopyOnWriteArrayList<ByteArray>()

        fun join() = object : Multicast {
            private val inbox = LinkedBlockingQueue<ByteArray>().also { members += it }

            override fun send(data: ByteArray) {
                sent += data
                for (member in members) member += data
            }

            override fun receive(): UdpPacket? = inbox.poll(50, TimeUnit.MILLISECONDS)?.let { UdpPacket(it, "127.0.0.1", LsdMessage.PORT) }

            override fun close() {
                members -= inbox
            }
        }
    }

    @Test
    @Proves(BoolSetting.ENABLE_LSD)
    fun twoEnginesFindEachOther() = engineTest { scope ->
        for ((isOn, isPrivate) in listOf(true to false, true to true, false to false)) {
            val network = Network()
            val torrent = testTorrent(data, private = isPrivate)
            val engines = List(2) {
                KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setBool(BoolSetting.ENABLE_LSD, isOn) }).also {
                    it.openLocalNetwork = network::join
                    it.start()
                }
            }
            engines[0].addTorrent(torrent, InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) })
            val session = engines[1].addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            if (isOn && !isPrivate) {
                until("the download") { session.isSeeding() }
                engines[1].applySettings(SettingsPack().apply { setBool(BoolSetting.ENABLE_LSD, false) })
                until("one that has left") { network.members.size == 1 }
            } else {
                delay(1_500)
                assertEquals(0, network.sent.size)
                assertEquals(0, session.numPeers())
            }
            for (engine in engines) engine.close()
            assertEquals(0, network.members.size)
        }
    }

    @Test
    fun onlyTheLocalNetworkIsHeard() = engineTest { scope ->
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
        val job = scope.launch { discovery.run() }
        until("the neighbour") { heard.isNotEmpty() }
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
