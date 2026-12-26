package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.LsdMessage
import io.github.yuroyami.kitetorrent.session.net.Multicast
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlinx.coroutines.delay
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
