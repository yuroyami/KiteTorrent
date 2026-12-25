package io.github.yuroyami.kitetorrent.session.net

import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedSelectorException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What ktor runs for a UDP socket takes an [IOException] for its end. Anything else ends an app for Android. */
class SelectorTest {

    @Test
    fun theEndOfTheSelectorIsAnIoException() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val selector = newSelector(scope.coroutineContext)
        val server = aSocket(selector).tcp().bind(InetSocketAddress("127.0.0.1", 0))
        val waiting = async(Dispatchers.IO) { runCatching { server.accept() } }
        delay(100)
        selector.close()
        withTimeout(10_000) {
            val end = waiting.await().exceptionOrNull()
            assertTrue(end is IOException || end is CancellationException, "$end")
            assertFailsWith<IOException> { server.accept() }
        }
        server.close()
        scope.cancel()
    }

    @Test
    fun otherExceptionsOfJavaAreIoExceptions() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val real = SelectorManager(scope.coroutineContext)
        val server = aSocket(real).tcp().bind(InetSocketAddress("127.0.0.1", 0)) as Selectable
        for (thrown in listOf(CancelledKeyException(), ClosedSelectorException(), IllegalStateException("closed"))) {
            val failing = object : SelectorManager by real {
                override suspend fun select(selectable: Selectable, interest: SelectInterest) = throw thrown
            }
            assertFailsWith<IOException> { QuietSelector(failing).select(server, SelectInterest.ACCEPT) }
        }
        val cancelled = object : SelectorManager by real {
            override suspend fun select(selectable: Selectable, interest: SelectInterest) = throw CancellationException("x")
        }
        val _ = assertFailsWith<CancellationException> { QuietSelector(cancelled).select(server, SelectInterest.ACCEPT) }
        scope.cancel()
    }
}
