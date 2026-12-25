package io.github.yuroyami.kitetorrent.session.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TurnsTest {
    @Test
    fun whoeverHadATurnWaitsBehindTheOthers(): Unit = runBlocking {
        val turns = Turns { 2 }
        val had = mutableListOf<Int>()
        coroutineScope {
            repeat(6) { who -> launch { repeat(10) { turns.take { had += who; yield() } } } }
        }
        // In each round everybody has one.
        for (round in had.chunked(6)) assertEquals((0 until 6).toSet(), round.toSet(), "$had")
    }

    @Test
    fun thereAreNeverMoreThanTheLimit(): Unit = runBlocking {
        var limit = 3
        var now = 0
        var most = 0
        val turns = Turns { limit }
        suspend fun all() = coroutineScope {
            repeat(20) { launch { turns.take { most = maxOf(most, ++now); yield(); now-- } } }
        }
        all()
        assertEquals(3, most)
        limit = 7
        most = 0
        all()
        assertEquals(7, most)
    }

    @Test
    fun whoGivesUpTakesNoTurnAway(): Unit = runBlocking {
        val turns = Turns { 1 }
        val done = CompletableDeferred<Unit>()
        val first = launch { turns.take { done.await() } }
        yield()
        var used = false
        val waits = launch { turns.take { used = true } }
        // At that moment it has got the turn of the first one, and has not run yet.
        val _ = first.invokeOnCompletion { waits.cancel() }
        val canceled = launch { turns.take { } }
        yield()
        canceled.cancelAndJoin()
        done.complete(Unit)
        first.join()
        waits.join()
        assertFalse(used)
        var ran = false
        withTimeout(5_000) { turns.take { ran = true } }
        assertTrue(ran)
    }
}
