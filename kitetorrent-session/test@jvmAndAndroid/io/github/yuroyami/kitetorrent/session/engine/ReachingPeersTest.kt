package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Which way a peer is reached, and what happens when there are too many of them. */
class ReachingPeersTest {
    private val data = ScriptedPeer.data(200_000)
    private val torrent = testTorrent(data)
    private val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:${torrent.infoHashV1!!.toHex()}")

    private fun local(port: Int) = HostPort("127.0.0.1", port)
    private suspend fun full() = InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) }

    @Test
    fun aPeerWithoutUtpIsCalledOverTcpSoon() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        seeder.addTorrent(torrent, full())
        // somebody takes the packets of µTP and says nothing
        DatagramSocket(seeder.boundListenPort, InetAddress.getByName("127.0.0.1")).use {
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings()).also { it.start() }
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            val start = TimeSource.Monotonic.markNow()
            session.connect(listOf(local(seeder.boundListenPort)))
            until("the connection") { session.numPeers() == 1 }
            assertTrue(start.elapsedNow() < 2.5.seconds, "it took ${start.elapsedNow()}")
            engine.close()
        }
        seeder.close()
    }

    @Test
    fun theFailureOfTheLastWayCounts() = runBlocking<Unit> {
        val e = assertFailsWith<IOException> { connectToPeer(utp = { throw IOException("no uTP") }, disconnect = {}, tcp = { throw IOException("no TCP") }) }
        assertEquals("no TCP", e.message)
        assertEquals("no uTP", assertFailsWith<IOException> { connectToPeer(utp = { throw IOException("no uTP") }, disconnect = {}, tcp = null) }.message)
        assertFailsWith<IOException> { connectToPeer(utp = null, disconnect = {}, tcp = null) }
        assertEquals("no TCP", assertFailsWith<IOException> { connectToPeer(utp = { awaitCancellation() }, disconnect = {}, tcp = { throw IOException("no TCP") }) }.message)
    }

    @Test
    fun aMagnetLinkGetsItsMetadataOverUtp() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings { setBool(BoolSetting.ENABLE_INCOMING_TCP, false) }).also { it.start() }
        seeder.addTorrent(torrent, full())
        val engine = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings { setBool(BoolSetting.ENABLE_OUTGOING_TCP, false) }).also { it.start() }
        val session = engine.addMagnet(magnet, listOf(local(seeder.boundListenPort))) { InMemoryDiskIo(it.storage) }
        until("the download") { session.isSeeding() }
        engine.close()
        seeder.close()
    }

    @Test
    fun aPeerThatCallsUsBringsTheMetadata() = engineTest { scope ->
        val free = ServerSocket(0).use { it.localPort }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        val adding = scope.async { engine.addMagnet(magnet, listOf(local(free)), configure = { it.copy(isPaused = true) }) { InMemoryDiskIo(it.storage) } }
        val caller = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.MIN_RECONNECT_TIME, 1) }).also { it.start() }
        val session = caller.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        session.connect(listOf(local(engine.boundListenPort)))
        assertEquals(torrent.id, adding.await().id)
        engine.close()
        caller.close()
    }

    @Test
    fun aDownloadGetsConnectionsThatASeedHadBeforeIt() = engineTest { scope ->
        val settings = localSettings {
            setInt(IntSetting.CONNECTIONS_LIMIT, 2)
            setInt(IntSetting.UPLOAD_RATE_LIMIT, 2_000) // so that nobody is done soon
            setBool(BoolSetting.ALLOW_MULTIPLE_CONNECTIONS_PER_IP, true)
        }
        val seed = KiteTorrentEngine(scope, listenPort = 0, settings = settings).also { it.start() }
        val uploading = seed.addTorrent(torrent, full())
        val other = testTorrent(ScriptedPeer.data(150_000), name = "other")
        val wants = List(2) { KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() } }
        for (engine in wants) engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)).connect(listOf(local(seed.boundListenPort)))
        until("both uploads") { uploading.numPeers() == 2 }
        val has = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        has.addTorrent(other, InMemoryDiskIo(other.storage).also { ScriptedPeer.fill(it, other, ScriptedPeer.data(150_000)) })
        val download = seed.addTorrent(other, InMemoryDiskIo(other.storage))
        download.connect(listOf(local(has.boundListenPort)))
        until("the download") { download.isSeeding() }
        until("the limit") { seed.numConnections() <= 2 } // the one that gave its slot away has to end first
        for (engine in wants + seed + has) engine.close()
    }
}
