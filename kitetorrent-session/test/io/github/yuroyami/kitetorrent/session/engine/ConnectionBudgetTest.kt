package io.github.yuroyami.kitetorrent.session.engine

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How the torrents share `connections_limit`. */
class ConnectionBudgetTest {
    @Test
    fun aDownloadGetsItsPartFromATorrentThatHasMore() = runBlocking {
        val budget = ConnectionBudget(8)
        var asked = 0
        val seed = budget.Part(isDownload = { false }, giveBack = { asked++ })
        val download = budget.Part(isDownload = { true }, giveBack = { error("it has no more than its part") })
        seed.join()
        repeat(8) { assertTrue(seed.tryAcquire(), "nobody else wants them") }
        assertFalse(seed.hasRoom())
        download.join()
        repeat(6) { assertTrue(download.hasRoom() && download.tryAcquire()) }
        assertFalse(download.hasRoom())
        assertFalse(download.tryAcquire())
        assertEquals(6, asked)
        assertEquals(6, seed.owed())
        repeat(6) { seed.release() }
        assertEquals(0, seed.owed())
        assertEquals(8, budget.inUse())
        assertFalse(seed.tryAcquire(), "it has its part, which is a quarter")
        repeat(6) { download.release() }
        download.leave()
        assertTrue(seed.tryAcquire())
    }

    @Test
    fun moreTorrentsThanConnectionsTakeNothingFromEachOther() = runBlocking {
        val budget = ConnectionBudget(2)
        val parts = List(4) { budget.Part(isDownload = { true }, giveBack = { error("there is only one to give") }) }
        for (part in parts) part.join()
        assertEquals(listOf(true, true, false, false), parts.map { it.tryAcquire() })
    }
}
