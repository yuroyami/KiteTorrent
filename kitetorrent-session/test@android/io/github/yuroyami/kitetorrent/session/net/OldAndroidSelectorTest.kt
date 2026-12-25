package io.github.yuroyami.kitetorrent.session.net

import android.os.Build
import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.channels.CancelledKeyException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The selector for Android 5 and 6. All other tests with sockets use it too when they run for Android on a build machine. */
class OldAndroidSelectorTest {

    private suspend fun exchange(selector: OldAndroidSelector) {
        val server = aSocket(selector).tcp().bind(InetSocketAddress("127.0.0.1", 0))
        val ours = aSocket(selector).tcp().connect(server.localAddress)
        val theirs = server.accept()
        ours.openWriteChannel(autoFlush = true).writeFully(ByteArray(300_000) { it.toByte() })
        val got = ByteArray(300_000)
        theirs.openReadChannel().readFully(got)
        assertTrue(got.withIndex().all { (i, one) -> one == i.toByte() })
        ours.close()
        theirs.close()
        server.close()
    }

    @Test
    fun aKeyThatIsCancelledMeanwhileIsNotTheEnd() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val rounds = AtomicInteger()
        val selector = OldAndroidSelector(scope.coroutineContext, wait = {
            val ready = it.select(500)
            // like the one of Android 5, now after it has found something and now before
            if (rounds.incrementAndGet() % 2 == 0 || ready == 0) throw CancelledKeyException()
        })
        withTimeout(30_000) { repeat(20) { exchange(selector) } }
        assertTrue(rounds.get() > 1)
        selector.close()
        withTimeout(5_000) { scope.coroutineContext.job.children.forEach { it.join() } }
        scope.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun aSystemThatCannotWaitIsTheEnd() = runBlocking {
        val uncaught = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.IO + Job() + CoroutineExceptionHandler { _, _ -> uncaught.incrementAndGet() })
        val selector = OldAndroidSelector(scope.coroutineContext, wait = { throw IOException("no memory") })
        val server = aSocket(selector).tcp().bind(InetSocketAddress("127.0.0.1", 0))
        withTimeout(5_000) { assertFailsWith<IOException> { server.accept() } }
        server.close()
        scope.coroutineContext.job.cancelAndJoin()
        assertEquals(0, uncaught.get())
    }

    /** The close comes between the look at the channel and the wait for it. */
    @Test
    fun aSocketThatIsClosedMeanwhileIsNotWaitedFor() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val selector = OldAndroidSelector(scope.coroutineContext)
        val real = aSocket(selector).tcp().bind(InetSocketAddress("127.0.0.1", 0)) as Selectable
        val looks = AtomicInteger()
        val closing = object : Selectable by real {
            override val isClosed: Boolean get() = looks.getAndIncrement() > 0
            override val interestedOps: Int get() = if (looks.get() > 1) 0 else SelectInterest.ACCEPT.flag
        }
        withTimeout(5_000) { assertFailsWith<IOException> { selector.select(closing, SelectInterest.ACCEPT) } }
        scope.coroutineContext.job.cancelAndJoin()
    }

    /** The build machine says that its Android is version 0. */
    @Test
    fun onlyAnOldAndroidGetsIt() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val name = (newSelector(scope.coroutineContext) as QuietSelector).real::class.java.simpleName
        assertEquals(if (Build.VERSION.SDK_INT < 24) "OldAndroidSelector" else "ActorSelectorManager", name)
        scope.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun whoWaitsHearsOfTheEnd() = runBlocking {
        for (end in listOf<(OldAndroidSelector, CoroutineScope) -> Unit>({ selector, _ -> selector.close() }, { _, scope -> scope.coroutineContext.job.cancel() })) {
            val scope = CoroutineScope(Dispatchers.IO + Job())
            val selector = OldAndroidSelector(scope.coroutineContext)
            val server = aSocket(selector).tcp().bind(InetSocketAddress("127.0.0.1", 0))
            val waiting = async(Dispatchers.IO) { runCatching { server.accept() } }
            exchange(selector) // by now the other one waits
            end(selector, scope)
            withTimeout(5_000) {
                assertTrue(waiting.await().isFailure)
                assertFails { server.accept() }
                scope.coroutineContext.job.children.forEach { it.join() }
            }
            server.close()
        }
    }

    @Test
    fun whoeverClosesASocketEndsTheWaitForIt() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val selector = OldAndroidSelector(scope.coroutineContext)
        withTimeout(10_000) {
            val server = aSocket(selector).tcp().bind(InetSocketAddress("127.0.0.1", 0))
            val ours = aSocket(selector).tcp().connect(server.localAddress)
            val theirs = server.accept()
            val waiting = async(Dispatchers.IO) { runCatching { server.accept() } }
            theirs.close()
            assertEquals(-1, ours.openReadChannel().let { runCatching { it.readFully(ByteArray(1)) }.fold({ 0 }, { -1 }) })
            server.close()
            assertTrue(waiting.await().isFailure)
            ours.close()
        }
        scope.coroutineContext.job.cancelAndJoin()
    }
}
