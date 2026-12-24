package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.settings.IntSetting
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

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
}
