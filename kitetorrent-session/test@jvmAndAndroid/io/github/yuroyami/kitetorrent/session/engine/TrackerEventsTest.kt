package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import io.github.yuroyami.kitetorrent.torrent.resume.TorrentHistory
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What trackers are told, and when. */
class TrackerEventsTest {
    private val data = ScriptedPeer.data(100_000)

    private fun HttpOrigin.events() = requests.filter { it.path == "/announce" }.map { it.query("event") }

    @Test
    fun everyTierHearsOnceThatTheDownloadIsComplete() = engineTest { scope ->
        HttpOrigin { HttpOrigin.range(it, data) }.use { seed ->
            HttpOrigin { HttpOrigin.announce() }.use { one ->
                HttpOrigin { HttpOrigin.announce() }.use { two ->
                    val torrent = testTorrent(
                        data, listOf(one, two).map { listOf("http://127.0.0.1:${it.port}/announce") }, listOf("http://127.0.0.1:${seed.port}/t.bin"),
                    )
                    val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
                    engine.start()
                    val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                    for (tracker in listOf(one, two)) until("completed") { "completed" in tracker.events() }
                    val last = one.requests.last { it.query("event") == "completed" }
                    assertEquals("0", last.query("left"))
                    session.pause()
                    session.resume()
                    delay(200)
                    for (tracker in listOf(one, two)) {
                        assertEquals(listOf("started", "completed", "stopped", "started"), tracker.events().filter { !it.isNullOrEmpty() })
                    }
                    val resume = session.saveResumeData()
                    engine.close()

                    // Another run with the same data does not complete it again.
                    val next = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
                    next.start()
                    val before = one.requests.size
                    val again = next.addTorrent(torrent, session.disk, resume)
                    assertTrue(again.isSeeding())
                    delay(200)
                    assertTrue("completed" !in one.events().drop(before))
                    next.close()
                }
            }
        }
    }

    @Test
    fun aDownloadOfSomeFilesIsCompleteOnce() = engineTest { scope ->
        HttpOrigin { HttpOrigin.range(it, data.copyOfRange(if ("/b" in it.target) 65536 else 0, if ("/b" in it.target) data.size else 65536)) }.use { seed ->
            HttpOrigin { HttpOrigin.announce() }.use { tracker ->
                fun file(name: String, size: Int) = Entry.dict().apply {
                    this["length"] = Entry.of(size.toLong())
                    this["path"] = Entry.list().apply { items.add(Entry.of(name)) }
                }
                val torrent = testTorrent(
                    data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")), listOf("http://127.0.0.1:${seed.port}/"),
                    files = listOf(file("a", 65536), file("b", data.size - 65536)), name = "t",
                )
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
                engine.start()
                val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage), ResumeSnapshot(filePriorities = mutableListOf(4, 0)))
                until("completed") { "completed" in tracker.events() }
                assertEquals("0", tracker.requests.last { it.query("event") == "completed" }.query("left"))
                assertEquals(TorrentState.FINISHED, session.state)
                session.setFilePriority(1, 4)
                until("the rest") { session.isSeeding() }
                delay(1_500) // a tick
                assertEquals(1, tracker.events().count { it == "completed" })
                engine.close()
            }
        }
    }

    @Test
    fun aSilentTrackerDoesNotKeepTheOthersFromHearingThatWeStop() = engineTest { scope ->
        val hang = CountDownLatch(1)
        HttpOrigin { if ("event=stopped" in it.target) hang.await(); HttpOrigin.announce() }.use { silent ->
            HttpOrigin { HttpOrigin.announce() }.use { good ->
                val torrent = testTorrent(data, listOf(silent, good).map { listOf("http://127.0.0.1:${it.port}/announce") })
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.STOP_TRACKER_TIMEOUT, 1) })
                engine.start()
                val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                withTimeout(4_000) { session.pause() }
                assertTrue("stopped" in good.events())
                engine.close()
                hang.countDown()
            }
        }
    }
    @Test
    fun aSilentTrackerDoesNotHoldUpThePeersOfTheOthers() = engineTest { scope ->
        val torrent = { trackers: List<String> -> testTorrent(data, trackers.map { listOf(it) }) }
        val seed = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        val disk = InMemoryDiskIo(torrent(emptyList()).storage)
        ScriptedPeer.fill(disk, torrent(emptyList()), data)
        seed.addTorrent(torrent(emptyList()), disk)
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
            HttpOrigin { HttpOrigin.announce(byteArrayOf(127, 0, 0, 1, (seed.boundListenPort shr 8).toByte(), seed.boundListenPort.toByte())) }.use { good ->
                val all = torrent(listOf("udp://127.0.0.1:${silent.localPort}/announce", "http://127.0.0.1:${good.port}/announce"))
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
                val adding = scope.launch { engine.addTorrent(all, InMemoryDiskIo(all.storage)) }
                until("the download", timeoutMs = 10_000) { engine.torrentFor(all.id)?.isSeeding() == true }
                assertTrue(adding.isActive, "the silent tracker still has time")
                engine.close()
            }
        }
        seed.close()
    }

    @Test
    fun aTrackerHearsOnlyWhatWasTransferredSinceTheStart() = engineTest { scope ->
        HttpOrigin { HttpOrigin.range(it, data) }.use { seed ->
            HttpOrigin { HttpOrigin.announce() }.use { tracker ->
                val torrent = testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")), listOf("http://127.0.0.1:${seed.port}/t.bin"))
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
                engine.start()
                val before = ResumeSnapshot(history = TorrentHistory(totalUploaded = 1_000_000_000, totalDownloaded = 2_000_000_000))
                val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage), before)
                until("completed") { "completed" in tracker.events() }
                fun told() = tracker.requests.map { Triple(it.query("event"), it.query("uploaded"), it.query("downloaded")) }
                assertEquals(Triple("started", "0", "0"), told().first())
                assertEquals("${data.size}", tracker.requests.last { it.query("event") == "completed" }.query("downloaded"))
                assertEquals(2_000_000_000L + data.size, session.bytesDownloaded)
                session.pause()
                session.resume()
                until("a second start") { told().count { it.first == "started" } == 2 }
                assertEquals(Triple("started", "0", "0"), told().last { it.first == "started" })
                engine.close()
            }
        }
    }

}
