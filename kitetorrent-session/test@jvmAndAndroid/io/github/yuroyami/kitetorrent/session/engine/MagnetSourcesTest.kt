package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where the peers of a magnet link come from must not decide whether the right one is found. */
class MagnetSourcesTest {
    private val data = ScriptedPeer.data(200_000)
    private val torrent = testTorrent(data)

    private fun link(vararg trackers: HttpOrigin) = MagnetUri.parseMagnetUri(
        "magnet:?xt=urn:btih:${torrent.infoHashV1!!.toHex()}" + trackers.joinToString("") { "&tr=http://127.0.0.1:${it.port}/announce" },
    )

    private fun compact(last: Int, port: Int) = byteArrayOf(127, 0, 0, last.toByte(), (port shr 8).toByte(), port.toByte())

    @Test
    fun silentPeersOfOneTrackerDoNotKeepTheOthersWaiting() = engineTest { scope ->
        if (!hasManyLoopbacks()) return@engineTest
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        seeder.addTorrent(torrent, InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) })
        val open = CopyOnWriteArrayList<Socket>()
        ServerSocket(0, 500, InetAddress.getByName("0.0.0.0")).use { silent ->
            thread(isDaemon = true) { runCatching { while (true) open += silent.accept() } }
            HttpOrigin { HttpOrigin.announce(*Array(200) { compact(it + 2, silent.localPort) }) }.use { quick ->
                HttpOrigin { Thread.sleep(300); HttpOrigin.announce(compact(1, seeder.boundListenPort)) }.use { slow ->
                    val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
                    withTimeout(10_000) { engine.addMagnet(link(quick, slow), configure = { it.copy(isPaused = true) }) { InMemoryDiskIo(it.storage) } }
                    engine.close()
                }
            }
        }
        assertTrue(open.size >= 8, "they were asked too")
        open.forEach { it.close() }
        seeder.close()
    }

    /** Each takes a socket, and there is a limit to how many files an app may have open. */
    @Test
    fun aLongListOfTrackersIsAskedAFewAtATime() = engineTest { scope ->
        UdpSink().use { silent ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
            val trackers = List(300) { "udp://127.0.0.1:${silent.port}/$it" }
            val search = scope.launch { engine.discoverPeers(torrent.infoHashV1!!, trackers) }
            fun asked() = silent.received.map { it.fromPort }.toSet().size
            until("the first ones") { silent.received.isNotEmpty() }
            delay(1_500) // each turn takes three seconds
            assertTrue(asked() <= 16)
            until("the next ones") { asked() > 16 }
            search.cancelAndJoin()
            assertTrue(asked() <= 48)
            engine.close()
        }
    }

    @Test
    fun aLongListOfPeersIsAskedToTheEnd() = engineTest { scope ->
        if (!hasManyLoopbacks()) return@engineTest
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        seeder.addTorrent(torrent, InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) })
        val free = ServerSocket(0).use { it.localPort }
        val gone = List(1500) { HostPort("127.2.${it / 250}.${it % 250 + 1}", free) }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        val peers = gone + HostPort("127.0.0.1", seeder.boundListenPort)
        val session = engine.addMagnet(link(), peers, configure = { it.copy(isPaused = true) }) { InMemoryDiskIo(it.storage) }
        assertEquals(torrent.id, session.id)
        session.resume()
        until("the download from the one that had the metadata", 20_000) { session.isSeeding() }
        engine.close()
        seeder.close()
    }

    @Test
    fun theSourcesTakeTurns() = runBlocking {
        fun peers(host: String, count: Int) = List(count) { HostPort(host, it + 1) }
        val all = PeersInTurn()
        all.add(peers("a", 3))
        all.add(emptyList())
        all.add(peers("b", 1))
        assertEquals("a1 b1".split(' '), List(2) { all.next() }.map { it!!.host + it.port })
        all.add(peers("c", 2))
        all.end()
        assertEquals("a2 c1 a3 c2".split(' '), List(4) { all.next() }.map { it!!.host + it.port })
        assertEquals(null, all.next())
    }
}
