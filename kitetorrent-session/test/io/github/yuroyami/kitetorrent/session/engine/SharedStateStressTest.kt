package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.peer.IpFilter
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.tracker.PeerEndpoint
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Everything that can be done to an engine, done at the same time from many threads. A race shows
 * as an exception, as a torrent that says it is in a state in which it is not, or as a hang.
 */
class SharedStateStressTest {
    private val torrents = List(3) { n ->
        val data = ScriptedPeer.data(6 * ScriptedPeer.PIECE + n * 1000 + 1).also { it[0] = n.toByte() }
        (if (n == 1) ScriptedPeer.v2(data) else ScriptedPeer.v1(data)) to data
    }

    private fun settings() = SettingsPack().apply {
        setBool(BoolSetting.SSRF_MITIGATION, false)
        setInt(IntSetting.MIN_RECONNECT_TIME, 1)
    }

    /** Notes what the events say, and whether they contradict each other. */
    private class Observer {
        @Volatile
        var last: TorrentState? = null

        @Volatile
        var complaint: String? = null

        suspend fun watch(observer: TorrentObserver) {
            observer.events.collect { event ->
                if (last == TorrentState.CLOSED) complaint = "$event after the end"
                when (event) {
                    is TorrentEvent.StateChanged -> {
                        if (event.state == last) complaint = "${event.state} twice"
                        last = event.state
                    }
                    is TorrentEvent.Missed -> complaint = "$event"
                    else -> {}
                }
            }
        }
    }

    /** Observers that come and go all the time must not disturb the one that stays. */
    private suspend fun lookIn(session: TorrentSession) {
        session.observe(capacity = 1).use { delay(1) }
        withTimeoutOrNull(1) { session.events.collect { throw CancellationException("seen enough") } }
    }

    private suspend fun disturb(session: TorrentSession, random: Random) {
        when (random.nextInt(9)) {
            0 -> session.pause()
            1 -> session.resume()
            2 -> session.recheck(full = random.nextBoolean())
            3 -> session.setFilePriority(0, random.nextInt(2) * 4)
            4 -> session.setPiecePriority(random.nextInt(session.have.size()), random.nextInt(8))
            5 -> {
                val resume = session.saveResumeData()
                assertTrue(resume.havePieces.size() == 0 || resume.havePieces.size() == session.have.size())
            }
            6 -> assertTrue(session.progress() in 0f..1f)
            7 -> session.updateOptions { it.copy(superSeeding = random.nextBoolean()) }
            else -> session.numPeers()
        }
    }

    private suspend fun disturb(engine: KiteTorrentEngine, random: Random) {
        when (random.nextInt(6)) {
            0 -> engine.activeLimit = random.nextInt(4) - 1
            1 -> engine.applySettings(SettingsPack().apply { setInt(IntSetting.UPLOAD_RATE_LIMIT, random.nextInt(2) * 50_000_000) })
            2 -> engine.ipFilter = IpFilter().apply { addRule("10.0.0.0", "10.0.0.${random.nextInt(255)}", IpFilter.BLOCKED) }
            3 -> engine.voteExternalIp("203.0.113.${random.nextInt(4)}")
            4 -> engine.popAlerts()
            else -> engine.setConnectionsLimit(50 + random.nextInt(50))
        }
    }

    /** A torrent that the application adds and closes again and again. */
    private suspend fun comeAndGo(engine: KiteTorrentEngine, torrent: TorrentInfo, rounds: Int) {
        repeat(rounds) {
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            assertEquals(session, engine.torrentFor(torrent.wireInfoHash()))
            session.close()
            assertEquals(TorrentState.CLOSED, session.state)
            while (engine.torrentFor(torrent.wireInfoHash()) != null) delay(1)
        }
    }

    private suspend fun round(seed: Int) = coroutineScope {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val source = KiteTorrentEngine(scope, listenPort = 0, settings = settings())
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = settings())
        try {
            coroutineScope { repeat(3) { launch(Dispatchers.Default) { source.start(); engine.start() } } }
            val shared = torrents.dropLast(1)
            for ((torrent, data) in shared) {
                source.addTorrent(torrent, InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) })
            }
            val at = listOf(PeerEndpoint("127.0.0.1", source.boundListenPort))
            val sessions = shared.map { (torrent, _) -> engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)) }
            val observers = sessions.map { session ->
                val seen = session.observe(capacity = 100_000)
                Observer().also { launch { it.watch(seen) } }
            }
            coroutineScope {
                for ((n, session) in sessions.withIndex()) repeat(3) { who ->
                    val random = Random(seed * 100 + n * 10 + who)
                    launch(Dispatchers.Default) { repeat(40) { disturb(session, random); lookIn(session); session.connect(at) } }
                }
                launch(Dispatchers.Default) { val random = Random(seed); repeat(120) { disturb(engine, random) } }
                launch(Dispatchers.Default) { comeAndGo(engine, torrents.last().first, 20) }
            }
            // Whatever it went through, it still works, and is in the state that it is told to be in.
            engine.activeLimit = -1
            for ((n, session) in sessions.withIndex()) {
                session.setFilePriority(0, 4)
                session.resume()
                withTimeout(30_000) {
                    while (session.state != TorrentState.SEEDING) {
                        session.connect(at)
                        delay(20)
                    }
                }
                assertTrue(session.isSeeding())
                assertEquals(null, session.storageError)
                withTimeout(5_000) { while (observers[n].last != TorrentState.SEEDING) delay(1) } // told just after
            }
            coroutineScope { repeat(3) { launch(Dispatchers.Default) { engine.close() } } }
            for ((n, session) in sessions.withIndex()) {
                assertEquals(TorrentState.CLOSED, session.state)
                withTimeout(5_000) { while (observers[n].last != TorrentState.CLOSED) delay(1) }
                assertEquals(null, observers[n].complaint)
            }
            assertEquals(0, engine.numConnections())
        } finally {
            engine.close()
            source.close()
            scope.cancel()
        }
    }

    @Test
    fun nothingBreaksWhenAllHappensAtOnce() = runBlocking {
        withContext(Dispatchers.Default) { repeat(6) { seed -> withTimeout(60_000) { round(seed) } } }
    }

    /** What changes the state comes from two sides here, and a pause has to win. */
    @Test
    fun aPausedTorrentStaysPausedWhateverElseHappens() = runBlocking {
        val (torrent, data) = torrents.first()
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) }) { session ->
            session.start()
            withContext(Dispatchers.Default) {
                repeat(300) { n ->
                    session.resume()
                    coroutineScope {
                        launch { session.setPiecePriority(0, n % 2) }
                        launch { session.setFilePriority(0, n % 2 * 4) }
                        launch { session.pause() }
                    }
                    assertEquals(TorrentState.PAUSED, session.state)
                }
            }
        }
    }
}
