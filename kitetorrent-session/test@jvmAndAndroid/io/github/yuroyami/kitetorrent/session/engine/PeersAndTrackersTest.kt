package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.alert.PeerConnectDirection
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.EncLevel
import io.github.yuroyami.kitetorrent.settings.EncPolicy
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What an app can show and change about the peers and trackers of a torrent. */
class PeersAndTrackersTest {
    private val data = ScriptedPeer.data(200_000)
    private val torrent = testTorrent(data)

    private suspend fun full() = InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) }

    private fun local(port: Int) = HostPort("127.0.0.1", port)

    @Test
    @Proves(StringSetting.HANDSHAKE_CLIENT_VERSION)
    fun bothSidesSeeEachOther() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setString(StringSetting.HANDSHAKE_CLIENT_VERSION, "Seeder 1.0") }).also { it.start() }
        val seeding = seeder.addTorrent(torrent, full())
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setString(StringSetting.USER_AGENT, "Leecher 2.0") }).also { it.start() }
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        // slow enough to be watched
        seeder.applySettings(SettingsPack().apply { setInt(IntSetting.UPLOAD_RATE_LIMIT, 20_000) })
        session.connect(listOf(local(seeder.boundListenPort)))
        until("the names") { session.peers().singleOrNull()?.client == "Seeder 1.0" && seeding.peers().singleOrNull()?.client == "Leecher 2.0" }
        until("the data") { (session.peers().singleOrNull()?.downloaded ?: 0) > 0 }
        val seen = session.peers().single()
        assertEquals("127.0.0.1:${seeder.boundListenPort}", seen.endpoint)
        assertEquals(1f, seen.progress)
        assertEquals(PeerConnectDirection.OUT, seen.direction)
        assertEquals(TorrentSession.TCP, seen.socketType)
        assertTrue(seen.isInteresting && !seen.isInterested)
        assertEquals(PeerConnectDirection.IN, seeding.peers().single().direction)
        engine.close()
        seeder.close()
        assertEquals(emptyList(), session.peers())
    }

    @Test
    @Proves(IntSetting.OUT_ENC_POLICY)
    fun theNextConnectionGoesByTheNewEncryptionPolicy() = engineTest { scope ->
        val seeders = List(2) { KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.UPLOAD_RATE_LIMIT, 10_000) }).also { it.start() } }
        for (seeder in seeders) seeder.addTorrent(torrent, full())
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.OUT_ENC_POLICY, EncPolicy.PE_DISABLED); setBool(BoolSetting.ALLOW_MULTIPLE_CONNECTIONS_PER_IP, true) }).also { it.start() }
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        session.connect(listOf(local(seeders[0].boundListenPort)))
        until("the first") { session.numPeers() == 1 }
        engine.applySettings(SettingsPack().apply { setInt(IntSetting.OUT_ENC_POLICY, EncPolicy.PE_FORCED); setInt(IntSetting.ALLOWED_ENC_LEVEL, EncLevel.PE_RC4) })
        session.connect(listOf(local(seeders[1].boundListenPort)))
        until("the second") { session.numPeers() == 2 }
        assertEquals(mapOf(seeders[0].boundListenPort to false, seeders[1].boundListenPort to true), session.peers().associate { it.endpoint.substringAfterLast(':').toInt() to it.isEncrypted })
        for (each in seeders + engine) each.close()
    }

    @Test
    fun aTrackerThatIsAddedDuringTheCheckDoesNotEndIt() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker ->
            val torrent = testTorrent(data)
            val gate = CompletableDeferred<Unit>()
            val memory = full()
            val disk = object : DiskIo by memory {
                override suspend fun checkExistingFiles(): BooleanArray {
                    gate.await()
                    return memory.checkExistingFiles()
                }
            }
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
            val adding = scope.async { engine.addTorrent(torrent, disk) }
            until("the check") { engine.torrents().singleOrNull()?.state == TorrentState.CHECKING }
            val session = engine.torrents().single()
            session.addTracker("http://127.0.0.1:${tracker.port}/announce")
            gate.complete(Unit)
            until("the end of the check") { session.isSeeding() }
            until("the announce") { session.trackers().single().state == TrackerState.WORKING }
            adding.await()
            engine.close()
        }
    }

    @Test
    fun trackersCanBeAddedAndReplaced() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { first ->
            HttpOrigin { null }.use { broken ->
                HttpOrigin { HttpOrigin.announce() }.use { later ->
                    fun url(origin: HttpOrigin) = "http://127.0.0.1:${origin.port}/announce"
                    val torrent = testTorrent(data, listOf(listOf(url(first))))
                    val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
                    val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                    until("the first") { session.trackers().single().state == TrackerState.WORKING }
                    session.addTracker(url(broken))
                    session.addTracker(url(broken))
                    until("the failure") { session.trackers().getOrNull(1)?.run { state == TrackerState.FAILING && fails > 0 } == true }
                    val failing = session.trackers()[1]
                    assertTrue(failing.fails > 0 && failing.error.isNotEmpty() && failing.tier == 1)
                    session.replaceTrackers(listOf(listOf(url(later)), listOf(url(broken))))
                    until("the last") { session.trackers()[0].state == TrackerState.WORKING }
                    until("the goodbye") { first.requests.last().query("event") == "stopped" }
                    assertEquals(listOf(url(later), url(broken)), session.trackers().map { it.url })
                    assertTrue(session.trackers()[1].fails > 0, "it keeps its state")
                    assertEquals("started", later.requests.first().query("event"))
                    engine.close()
                }
            }
        }
    }
}
