package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.session.engine.RateLimiter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * The [RateLimiter] adapter over the ported `bandwidth_manager`: unlimited
 * channels grant instantly, limited ones park the acquirer until [RateLimiter.update]
 * rounds (the `update_quotas` cadence) have refilled enough quota, and [RateLimiter.close]
 * releases everything. The test drives updates manually to stay deterministic, with
 * no wall-clock timing involved.
 */
class RateLimiterTest {

    @Test
    fun unlimitedDirectionGrantsImmediately() = runBlocking {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers) // no limits set
        withTimeout(1_000) { limiter.acquireUpload(1 shl 20) } // must not suspend on quota
        workers.cancel()
    }

    @Test
    fun limitedAcquireParksUntilQuotaAccrues() = runBlocking {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers)
        limiter.setUploadLimit(10_000) // bytes/second

        var granted = false
        val job = workers.launch {
            limiter.acquireUpload(25_000)
            granted = true
        }
        // let the acquire reach the manager queue
        repeat(10) { yield() }
        assertFalse(granted, "25k against an empty 10k/s bucket must queue")

        limiter.update(1_000) // +10k: not enough
        repeat(10) { yield() }
        assertFalse(granted)

        limiter.update(1_000) // +10k = 20k, still short
        limiter.update(1_000) // +10k = 25k assigned, so it is dispatched
        withTimeout(2_000) { job.join() }
        assertTrue(granted, "three seconds of quota must satisfy a 25k request at 10k/s")

        workers.cancel()
    }

    @Test
    fun perTorrentChannelIsTheTighterConstraint() = runBlocking {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers)
        limiter.setUploadLimit(1_000_000) // generous global
        val torrent = limiter.newTorrentChannels()
        torrent.setUploadLimit(10_000) // tight per-torrent

        var granted = false
        val job = workers.launch {
            limiter.acquireUpload(20_000, torrent)
            granted = true
        }
        repeat(10) { yield() }
        assertFalse(granted, "the per-torrent channel must constrain the request")

        limiter.update(1_000)
        limiter.update(1_000) // 2 s × 10k/s covers the 20k
        withTimeout(2_000) { job.join() }
        assertTrue(granted)

        workers.cancel()
    }

    @Test
    fun closeReleasesParkedWaiters() = runBlocking {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers)
        limiter.setDownloadLimit(1_000)

        val job = workers.launch { limiter.acquireDownload(1 shl 20) }
        repeat(10) { yield() }
        assertFalse(job.isCompleted)

        limiter.close()
        withTimeout(2_000) { job.join() } // released with whatever it had, so no hang
        workers.cancel()
    }

    @Test
    fun startingTwiceDoesNotRefillTwice() = runBlocking {
        val clock = TestTimeSource()
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers, updateIntervalMs = 10, timeSource = clock)
        coroutineScope { repeat(5) { launch { limiter.start() } } }
        assertEquals(1, workers.coroutineContext.job.children.count())
        limiter.close()
        withTimeout(2_000) { workers.coroutineContext.job.children.forEach { it.join() } }
        workers.cancel()
    }

    @Test
    fun aTickerThatWasHeldUpMakesUpForIt() = runBlocking {
        val clock = TestTimeSource()
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers, updateIntervalMs = 10, timeSource = clock)
        limiter.setUploadLimit(10_000)
        limiter.start()
        val job = workers.launch { limiter.acquireUpload(20_000) }
        delay(100) // many ticks, and no time has passed by the clock
        assertFalse(job.isCompleted)
        clock += 2.seconds // one tick has to account for all of it
        withTimeout(2_000) { job.join() }
        limiter.close()
        workers.cancel()
    }

    @Test
    fun whoeverStopsWaitingGivesBackWhatItHad() = runBlocking {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers)
        limiter.setUploadLimit(10_000)
        val gone = workers.launch { limiter.acquireUpload(30_000) }
        repeat(10) { yield() }
        limiter.update(1_000)
        gone.cancelAndJoin()
        // the next one gets what the other had, and does not stand behind it
        val next = workers.launch { limiter.acquireUpload(10_000) }
        repeat(10) { yield() }
        limiter.update(1)
        withTimeout(2_000) { next.join() }
        workers.cancel()
    }

    @Test
    fun aScopeThatEndsReleasesThoseWhoWaitElsewhere() = runBlocking {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers, updateIntervalMs = 10)
        limiter.setDownloadLimit(1)
        limiter.start()
        val job = launch { limiter.acquireDownload(1 shl 20) }
        delay(50)
        assertFalse(job.isCompleted)
        workers.cancel()
        withTimeout(2_000) { job.join() }
    }

    @Test
    fun aNewRateHoldsForThoseWhoWaitAlready() = runBlocking {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers)
        limiter.setUploadLimit(100)
        val job = workers.launch { limiter.acquireUpload(50_000) }
        repeat(10) { yield() }
        limiter.update(1_000)
        repeat(10) { yield() }
        assertFalse(job.isCompleted)
        limiter.setUploadLimit(100_000)
        limiter.update(1_000)
        withTimeout(2_000) { job.join() }
        workers.cancel()
    }

    @Test
    fun theAverageIsTheLimitAndABurstIsThreeSecondsOfIt() = runBlocking {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val limiter = RateLimiter(workers)
        limiter.setUploadLimit(16_000)
        var sent = 0
        workers.launch { while (true) { limiter.acquireUpload(1_000); sent += 1_000 } }
        repeat(40) { limiter.update(250); repeat(20) { yield() } } // it keeps a second's worth in reserve first
        sent = 0
        repeat(100) { limiter.update(250); repeat(20) { yield() } }
        assertTrue(sent in 16_000 * 25 - 2_000..16_000 * 25 + 2_000, "$sent in 25 seconds")
        workers.coroutineContext.job.children.forEach { it.cancelAndJoin() }

        // Nobody sends for a minute. That does not add up to a minute's worth.
        sent = 0
        limiter.update(60_000)
        workers.launch { while (true) { limiter.acquireUpload(1_000); sent += 1_000 } }
        repeat(50) { yield() }
        limiter.update(60_000)
        repeat(500) { yield() }
        assertTrue(sent in 1_000..16_000 * 3 + 1_000, "a burst of $sent")
        workers.cancel()
    }
}
