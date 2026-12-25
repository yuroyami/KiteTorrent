// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import android.os.Build
import io.ktor.network.selector.InterestSuspensionsMap
import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedChannelException
import java.nio.channels.Selector
import java.nio.channels.spi.SelectorProvider
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Android 7 has the selector of OpenJDK. The one before that needs [OldAndroidSelector]. */
internal actual fun newSelector(context: CoroutineContext): SelectorManager =
    QuietSelector(if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) OldAndroidSelector(context) else SelectorManager(context))

/**
 * A [SelectorManager] for Android 5 and 6. There, [Selector.select] can throw a [CancelledKeyException] when another
 * thread closes one of the channels at that moment. The manager of ktor takes that for its end, and from then on no
 * socket works any more. This one goes on, because it only says that one channel is closed.
 *
 * [wait] blocks until something is ready, somebody has called [Selector.wakeup], or some time is over.
 */
internal class OldAndroidSelector(
    context: CoroutineContext,
    private val wait: (Selector) -> Unit = { it.select(MAX_WAIT_MS) },
) : SelectorManager {
    override val coroutineContext: CoroutineContext = context + CoroutineName("selector")
    override val provider: SelectorProvider = SelectorProvider.provider()

    private val selector: Selector = provider.openSelector()

    /** Those whose interest has changed. Everybody adds, and only the loop takes. */
    private val changed = ConcurrentLinkedQueue<Selectable>()

    /** Wakes the loop when it has nothing to wait for. */
    private val work = Channel<Unit>(Channel.CONFLATED)

    /** The loop has been told already that there is something in [changed]. */
    private val isAwake = AtomicBoolean()

    @Volatile private var isClosed = false

    /** Nobody takes anything out of [changed] any more. */
    @Volatile private var hasEnded = false

    /** Android 5 throws if somebody wakes a selector that is closed. */
    private val ending = Any()

    private val scope = CoroutineScope(coroutineContext)

    private val loop = scope.launch {
        while (!isClosed) {
            ensureActive()
            isAwake.set(false) // before the look, so that whoever comes after it wakes us again
            while (true) apply(changed.poll() ?: break)
            if (selector.keys().isEmpty()) {
                work.receive()
            } else {
                try {
                    handleReady()
                } catch (_: IOException) {
                    break // the system has nothing left to wait with, so this is the end
                }
            }
        }
    }

    // When the scope ends, the loop may be blocked, and this one is not.
    private val watch = scope.launch {
        try {
            awaitCancellation()
        } finally {
            close()
        }
    }

    init {
        // Not in the loop, because that may end before it has begun.
        val _ = loop.invokeOnCompletion {
            end()
            watch.cancel()
        }
    }

    override suspend fun select(selectable: Selectable, interest: SelectInterest) {
        if (selectable.isClosed) throw IOException("the channel is closed")
        check(selectable.interestedOps and interest.flag != 0) { "$interest is not among what the channel is interested in" }
        suspendCancellableCoroutine { waiting ->
            selectable.suspensions.addSuspension(interest, waiting)
            if (!waiting.isCancelled) {
                changed.add(selectable)
                wake()
                if (hasEnded) failChanged()
            }
        }
    }

    override fun notifyClosed(selectable: Selectable) {
        fail(selectable.suspensions, ClosedChannelException())
        selectable.channel.keyFor(selector)?.cancel()
        wake() // the channel is really closed only when the selector has gone round once more
    }

    override fun close() {
        isClosed = true
        wake()
    }

    private fun wake() {
        if (isAwake.compareAndSet(false, true) || isClosed) {
            val _ = work.trySend(Unit)
            synchronized(ending) { if (!hasEnded) selector.wakeup() }
        }
    }

    private fun apply(selectable: Selectable) {
        // It can have been closed before its waiter was there to be told.
        if (selectable.isClosed) return fail(selectable.suspensions, ClosedChannelException())
        try {
            val channel = selectable.channel
            val key = channel.keyFor(selector)
            val interest = selectable.interestedOps
            if (key != null) {
                key.interestOps(interest)
            } else if (interest != 0) {
                channel.register(selector, interest, selectable)
            }
        } catch (e: Exception) { // it has been closed meanwhile
            fail(selectable.suspensions, e)
        }
    }

    private fun handleReady() {
        try {
            wait(selector)
        } catch (_: CancelledKeyException) {
            // Those that it has found until then are in selectedKeys(), and the next round finds the others.
        }
        val ready = selector.selectedKeys()
        for (key in ready.toList()) {
            val suspensions = (key.attachment() as Selectable).suspensions
            try {
                val now = key.readyOps()
                suspensions.invokeForEachPresent(now) { resume(Unit) }
                key.interestOps(key.interestOps() and now.inv())
            } catch (e: CancelledKeyException) {
                fail(suspensions, e)
            }
        }
        ready.clear()
    }

    private fun end() {
        isClosed = true
        for (key in selector.keys().toList()) fail((key.attachment() as Selectable).suspensions, ended())
        synchronized(ending) {
            hasEnded = true
            selector.close()
        }
        failChanged()
    }

    private fun failChanged() {
        while (true) fail((changed.poll() ?: break).suspensions, ended())
    }

    private fun ended() = IOException("the network has been closed")

    private fun fail(suspensions: InterestSuspensionsMap, cause: Exception) = suspensions.invokeForEachPresent { _ -> resumeWithException(cause) }

    private companion object {
        const val MAX_WAIT_MS = 500L
    }
}
