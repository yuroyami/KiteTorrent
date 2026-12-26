package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.ScriptedTransport
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.liveTest
import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.bindLastingUdp
import io.github.yuroyami.kitetorrent.session.net.bindUdp
import io.github.yuroyami.kitetorrent.settings.IntSetting
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The sockets come back after the system has taken them away or the network is another one. */
class NetworkChangeTest {
    private val data = ScriptedPeer.data(300_000)
    private val torrent = testTorrent(data)

    private fun local(port: Int) = HostPort("127.0.0.1", port)

    @Test
    fun aDownloadGoesOnAfterTheNetworkHasChanged() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings { setInt(IntSetting.UPLOAD_RATE_LIMIT, 100_000) }).also { it.start() }
        val seeding = seeder.addTorrent(torrent, InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) })
        val engine = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings { setInt(IntSetting.MIN_RECONNECT_TIME, 1) }).also { it.start() }
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        session.connect(listOf(local(seeder.boundListenPort)))
        until("some of it") { session.bytesDownloaded > 0 }
        val port = seeder.boundListenPort
        seeder.networkChanged()
        assertEquals(port, seeder.boundListenPort)
        engine.networkChanged()
        until("the download") { session.isSeeding() }
        // others still reach it
        val late = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        late.addTorrent(torrent, InMemoryDiskIo(torrent.storage)).connect(listOf(local(port)))
        until("a new peer") { seeding.numPeers() > 0 }
        for (each in listOf(late, engine, seeder)) each.close()
        seeder.networkChanged() // nothing to do any more
    }

    @Test
    fun aUdpSocketComesBackOnItsPort() = liveTest { runtime, scope ->
        val socket = runtime.bindLastingUdp(0, "127.0.0.1")
        val port = socket.localPort
        val received = scope.async { socket.receive() }
        delay(50)
        socket.reopen()
        assertEquals(port, socket.localPort)
        val sender = runtime.bindUdp(0, "127.0.0.1")
        withTimeout(10_000) {
            while (!received.isCompleted) {
                sender.send(byteArrayOf(7), "127.0.0.1", port)
                delay(20)
            }
        }
        assertContentEquals(byteArrayOf(7), received.await().data)
        socket.close()
        sender.close()
    }

    /** Its first datagrams cannot be received. */
    private class Failing(private val network: ScriptedTransport) : DatagramTransport by network {
        var failures = 3

        override suspend fun receive(): UdpPacket = if (failures-- > 0) throw IOException("gone") else network.receive()

        override suspend fun <T> receiveWith(tag: () -> T): Pair<UdpPacket, T> = receive().let { it to tag() }
    }

    @Test
    fun aFailureDoesNotEndTheReceiving() = liveTest { _, scope ->
        val network = ScriptedTransport()
        val manager = UtpSocketManager(Failing(network), scope)
        val other = manager.dhtTransport()
        manager.start()
        network.deliver("d1:q4:pinge".encodeToByteArray(), "10.0.0.9", 7)
        assertTrue(withTimeout(10_000) { other.receive() }.data.isNotEmpty())
        manager.close(0)
    }
}
