package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.PeerConnectDirection
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration

/** What an app is told about peers and trackers. `PeersAndTrackersTest` does it with two engines. */
class PeerAndTrackerListsTest {
    private val data = ScriptedPeer.data(100_000)

    @Test
    fun aPeerIsListedAsLongAsItIsThere(): Unit = runBlocking {
        val torrent = ScriptedPeer.v1(data)
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            assertEquals(emptyList(), session.peers())
            val isSeen = CompletableDeferred<Unit>()
            launch {
                ScriptedPeer.seed(session, "10.0.0.7:5000", { isSeen.isCompleted }) { r ->
                    // the first block, and then nothing, so that it stays
                    if (r.piece == 0 && r.begin == 0) data.copyOf(r.length) else null
                }
            }
            while ((session.peers().singleOrNull()?.downloaded ?: 0) == 0L) delay(5)
            val peer = session.peers().single()
            assertEquals(1f, peer.progress)
            assertEquals(PeerConnectDirection.IN, peer.direction)
            assertEquals(16 * 1024L to 0L, peer.downloaded to peer.uploaded)
            assertTrue(peer.isInteresting && !peer.isInterested && !peer.isChoking && !peer.isEncrypted && !peer.isSnubbed)
            isSeen.complete(Unit)
            while (session.peers().isNotEmpty()) delay(5)
            session.close()
        }
    }

    @Test
    fun trackersKeepTheirTiers(): Unit = runBlocking {
        val torrent = testTorrent(data, listOf(listOf("http://a.test/", "http://b.test/"), listOf("http://c.test/")))
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            fun tiers() = session.trackers().groupBy({ it.tier }) { it.url.removePrefix("http://").first() }.values.map { it.sorted().joinToString("") }
            assertEquals(listOf("ab", "c"), tiers())
            session.addTracker("http://d.test/")
            session.addTracker("http://e.test/", tier = 1)
            session.addTracker("http://a.test/", tier = 1)
            session.addTracker("http://f.test/", tier = 9)
            assertEquals(listOf("ab", "ce", "d", "f"), tiers())
            session.replaceTrackers(listOf(listOf("http://c.test/", " "), emptyList(), listOf("http://g.test/", "http://c.test/")))
            assertEquals(listOf("c", "g"), tiers())
            val first = session.trackers().first()
            assertEquals(TrackerState.WAITING to 0, first.state to first.fails)
            assertEquals(listOf(null, null, "", Duration.ZERO), listOf(first.seeds, first.leechers, first.error, first.nextAnnounceIn))
            session.close()
            assertFailsWith<TorrentRemovedException> { session.addTracker("http://h.test/") }
        }
    }
}
