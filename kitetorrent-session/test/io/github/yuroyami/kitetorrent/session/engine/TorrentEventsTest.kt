package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.PieceFinishedAlert
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/** Whoever observes a torrent gets all of it, and can disturb neither the torrent nor the others. */
class TorrentEventsTest {
    private val data = ScriptedPeer.data(4 * ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(data)

    private suspend fun download(session: TorrentSession) = ScriptedPeer.seed(session, done = { session.isSeeding() }) {
        val at = it.piece * ScriptedPeer.PIECE + it.begin
        data.copyOfRange(at, at + it.length)
    }

    /** What goes wrong here would otherwise wait forever. */
    private fun limited(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(60_000, block) }

    private fun state(n: Int) = TorrentEvent.PieceVerified(n)

    @Test
    fun everyObserverAndTheEngineGetEverythingOnceAndInOrder() = limited {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            val engine = ArrayList<Alert>()
            val states = ArrayList<TorrentState>()
            session.links = EngineLinks(onAlert = { engine += it }, onState = { states += it })
            val observers = List(3) { session.observe() }
            download(session)
            session.close()
            val all = observers.map { it.events.toList() }
            assertEquals(all[0], all[1])
            assertEquals(all[0], all[2])
            assertEquals(engine, all[0].filterIsInstance<TorrentEvent.AlertPosted>().map { it.alert })
            assertEquals(states, all[0].filterIsInstance<TorrentEvent.StateChanged>().map { it.state })
            assertEquals(TorrentEvent.StateChanged(TorrentState.CLOSED), all[0].last())
            // The alert about a piece, then the piece. And when it has the last one, it says that it is done.
            val pieces = all[0].mapNotNull {
                (it as? TorrentEvent.PieceVerified)?.piece ?: ((it as? TorrentEvent.AlertPosted)?.alert as? PieceFinishedAlert)?.pieceIndex
            }
            assertEquals(8, pieces.size)
            assertTrue(pieces.chunked(2).all { it[0] == it[1] })
            val seeding = all[0].indexOf(TorrentEvent.StateChanged(TorrentState.SEEDING))
            assertTrue(all[0].lastIndexOf(state(pieces.last())) < seeding)
            assertTrue(all[0].drop(seeding).contains(TorrentEvent.ResumeDataChanged))
        }
    }

    @Test
    fun aBadObserverHurtsOnlyItself() = limited {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            val good = session.observe()
            coroutineScope {
                val stuck = launch(start = CoroutineStart.UNDISPATCHED) { session.events.collect { awaitCancellation() } }
                val throwing = launch(start = CoroutineStart.UNDISPATCHED) {
                    assertFailsWith<IllegalStateException> { session.events.collect { error("the user interface is gone") } }
                }
                val cancelling = launch(start = CoroutineStart.UNDISPATCHED) { session.events.collect { throw CancellationException("enough") } }
                // it calls the torrent from its events, and waits for it
                val calling = launch(start = CoroutineStart.UNDISPATCHED) {
                    session.events.collect { if (it is TorrentEvent.PieceVerified) { session.saveResumeData(); session.setFilePriority(0, 7) } }
                }
                withContext(Dispatchers.Default) { download(session) }
                joinAll(throwing, cancelling)
                stuck.cancelAndJoin()
                calling.cancelAndJoin()
            }
            session.close()
            assertEquals(4, good.events.toList().count { it is TorrentEvent.PieceVerified })
        }
    }

    @Test
    fun aSlowObserverLosesTheOldestAndIsTold() = limited {
        val hub = TorrentEvents()
        val slow = hub.observe(3)
        val fast = hub.observe(10)
        repeat(8) { hub.post(state(it)) }
        assertEquals(listOf(TorrentEvent.Missed(5), state(5), state(6), state(7)), slow.events.take(4).toList())
        hub.end()
        assertEquals((0..7).map(::state), fast.events.toList())
        assertFailsWith<IllegalArgumentException> { hub.observe(0) }
        Unit
    }

    @Test
    fun nothingComesAfterTheEnd() = limited {
        val hub = TorrentEvents()
        val closed = hub.observe(10)
        val other = hub.observe(10)
        hub.post(state(1))
        closed.close()
        closed.close()
        hub.post(state(2))
        assertEquals(emptyList(), closed.events.toList(), "not even what it had not taken yet")
        hub.end()
        hub.post(state(3))
        assertEquals(listOf<TorrentEvent>(state(1), state(2)), other.events.toList())
        assertEquals(emptyList(), hub.observe(10).events.toList(), "a torrent that is over has nothing to say")
    }

    @Test
    fun observersThatComeAndGoLoseNothingForTheOthers() = limited {
        val hub = TorrentEvents()
        val count = 20_000
        val stays = hub.observe(count)
        withTimeout(30_000) {
            withContext(Dispatchers.Default) {
                val visitors = List(4) {
                    launch {
                        while (true) {
                            hub.observe(4).use { hub.observe(1).close() }
                            yield() // a delay of nothing cannot be cancelled
                        }
                    }
                }
                // each collector sees numbers that only go up, wherever it begins and ends
                val readers = List(4) {
                    launch {
                        while (true) {
                            hub.observe(count).use { observer ->
                                launch {
                                    var last = -1
                                    observer.events.collect { event ->
                                        val piece = (event as TorrentEvent.PieceVerified).piece
                                        assertTrue(piece > last)
                                        last = piece
                                    }
                                }
                                delay(1)
                            }
                        }
                    }
                }
                repeat(count) { hub.post(state(it)) }
                (visitors + readers).forEach { it.cancelAndJoin() }
            }
        }
        hub.end()
        assertEquals((0 until count).map(::state), stays.events.toList())
    }

    @Test
    fun nothingComesAfterACloseInTheMiddle() = limited {
        val hub = TorrentEvents()
        val observer = hub.observe(2)
        repeat(5) { hub.post(state(it)) }
        val seen = ArrayList<TorrentEvent>()
        observer.events.collect { event ->
            seen += event
            if (event is TorrentEvent.Missed) observer.close()
        }
        assertEquals(listOf<TorrentEvent>(TorrentEvent.Missed(3)), seen)
    }

    /** It goes on wherever it is woken up, which must not be in the middle of the torrent. */
    @Test
    fun anUnconfinedObserverHoldsNobodyUp() = limited {
        val hub = TorrentEvents()
        val observer = hub.observe(10)
        val gate = CompletableDeferred<Unit>()
        val seen = CompletableDeferred<Unit>()
        val reader = launch(Dispatchers.Unconfined) {
            observer.events.collect {
                seen.complete(Unit)
                runBlocking { gate.await() } // as bad as can be
            }
        }
        withContext(Dispatchers.Default) {
            delay(100) // it waits now
            hub.post(state(1))
            hub.post(state(2))
            seen.await()
            hub.post(state(3))
        }
        gate.complete(Unit)
        hub.end()
        reader.join()
    }
}
