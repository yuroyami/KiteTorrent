package io.github.yuroyami.kitetorrent.session.net

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** An app may run the engine on its only thread, such as the main thread of a phone. */
class CallerThreadTest {
    @Test
    fun waitingForSocketsDoesNotBlockTheCallersThread() = runBlocking {
        val network = NetworkRuntime(coroutineContext)
        val server = network.bindTcp(0, "127.0.0.1")
        val waiting = async { runCatching { server.accept() } }
        delay(50)
        var worst = 0.milliseconds
        repeat(40) {
            val start = TimeSource.Monotonic.markNow()
            delay(5)
            worst = maxOf(worst, start.elapsedNow())
        }
        server.close()
        waiting.cancel()
        network.close()
        assertTrue(worst < 400.milliseconds, "the thread was blocked for $worst")
    }
}
