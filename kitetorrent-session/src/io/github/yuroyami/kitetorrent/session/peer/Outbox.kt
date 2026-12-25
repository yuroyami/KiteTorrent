// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.peer

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Everything that goes out to one peer, one whole frame after the other.
 *
 * On its own it writes straight to [stream] and makes the callers wait for each other. While
 * [running], a coroutine of its own does the writing: control frames are only queued, so a peer
 * that does not read cannot hold up whoever has something to say to all peers. They go ahead of
 * the bulk frames, which are blocks and other large answers. [sendBulk] waits until its frame is
 * out, so there is never more of those in memory than there are callers.
 *
 * @param writeTimeoutMs how long the peer may take to accept one frame, or 0 for no limit.
 */
internal class Outbox(private val stream: ByteStream, private val writeTimeoutMs: Long = 0) {
    private class Bulk(val frame: ByteArray, val stillWanted: () -> Boolean, val done: CompletableDeferred<Boolean>)

    private val lock = Mutex()
    private val control = ArrayDeque<ByteArray>()
    private var controlBytes = 0
    private val bulk = ArrayDeque<Bulk>()
    private val work = Channel<Unit>(Channel.CONFLATED)

    /** Held while a frame is written, so that none starts inside another. */
    private val writing = Mutex()

    private var queueing = false

    /** Why nothing can be sent any more. A frame that was cut short leaves the stream useless. */
    @Volatile
    private var failure: Throwable? = null
    private val failed = CompletableDeferred<Throwable>()

    /** Send [frame] ahead of any bulk frame. */
    suspend fun send(frame: ByteArray) {
        val queued = lock.withLock {
            check()
            if (!queueing) return@withLock false
            if (controlBytes + frame.size > MAX_CONTROL_BYTES && control.isNotEmpty()) {
                throw fail(ProtocolException("the peer does not read what it is sent"))
            }
            control.addLast(frame)
            controlBytes += frame.size
            true
        }
        if (queued) work.trySend(Unit) else write(frame)
    }

    /**
     * Send [frame] when no control frame is waiting, and return when it is out. If [stillWanted]
     * says no when its turn comes, it is dropped, and the result is false.
     */
    suspend fun sendBulk(frame: ByteArray, stillWanted: () -> Boolean = { true }): Boolean {
        val entry = Bulk(frame, stillWanted, CompletableDeferred())
        val queued = lock.withLock {
            check()
            if (queueing) bulk.addLast(entry)
            queueing
        }
        if (!queued) {
            if (!stillWanted()) return false
            write(frame)
            return true
        }
        work.trySend(Unit)
        try {
            return entry.done.await()
        } finally {
            entry.done.cancel() // the writer skips it if nobody waits any more
        }
    }

    /**
     * Let a coroutine do the writing while [block] runs. What is still queued after that is
     * dropped. When nothing can be sent any more, [block] is cancelled and this throws the reason.
     */
    suspend fun <T> running(block: suspend () -> T): T = coroutineScope {
        lock.withLock { queueing = true }
        val writer = launch { drain() }
        val watcher = launch { throw failed.await() }
        try {
            block()
        } finally {
            watcher.cancel()
            fail(DisconnectedException("the connection is over"))
            writer.cancel()
        }
    }

    /** Wait until everything queued so far is out, or nothing can be sent any more. */
    suspend fun flush() {
        val mark = CompletableDeferred<Boolean>()
        // an empty frame in the bulk queue comes after all that is in either queue
        lock.withLock {
            if (failure != null || !queueing) return
            bulk.addLast(Bulk(ByteArray(0), { true }, mark))
        }
        work.trySend(Unit)
        try {
            mark.await()
        } catch (_: ProtocolException) {
            // there is nobody to send it to
        }
    }

    private fun check() {
        failure?.let { throw cannotSend(it) }
    }

    /** What whoever wants to send gets to see, when [cause] has ended the connection. */
    private fun cannotSend(cause: Throwable?): ProtocolException =
        if (cause is ProtocolException && cause !is DisconnectedException) ProtocolException("cannot send: ${cause.message}")
        else DisconnectedException("cannot send", cause)

    /** Note that it is over, and tell everyone who waits. */
    private fun fail(cause: Throwable): Throwable {
        if (failure == null) failure = cause
        failed.complete(cause)
        return cause
    }

    private suspend fun drain() {
        try {
            while (true) {
                val next = lock.withLock {
                    control.removeFirstOrNull()?.also { controlBytes -= it.size } ?: bulk.removeFirstOrNull()
                }
                when (next) {
                    is ByteArray -> write(next)
                    is Bulk -> {
                        // done is inactive when the caller has gone
                        val wanted = next.done.isActive && next.stillWanted()
                        try {
                            if (wanted && next.frame.isNotEmpty()) write(next.frame)
                        } catch (e: Throwable) {
                            next.done.completeExceptionally(cannotSend(e))
                            throw e
                        }
                        next.done.complete(wanted)
                    }
                    else -> work.receive()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e)
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    val gone = cannotSend(failure)
                    for (entry in bulk) entry.done.completeExceptionally(gone)
                    bulk.clear()
                    control.clear()
                    controlBytes = 0
                }
            }
        }
    }

    private suspend fun write(frame: ByteArray) = writing.withLock {
        check()
        try {
            if (writeTimeoutMs <= 0) stream.write(frame)
            else withTimeoutOrNull(writeTimeoutMs) { stream.write(frame) }
                ?: throw ProtocolException("the peer does not read what it is sent")
        } catch (e: Throwable) {
            fail(e as? ProtocolException ?: DisconnectedException("a message was cut short", e))
            throw e
        }
    }

    companion object {
        /**
         * How many bytes of control frames may wait for one peer. The usual ones have 9 to 17
         * bytes. A single larger one, such as a bitfield, is taken when nothing else waits.
         */
        const val MAX_CONTROL_BYTES = 256 * 1024
    }
}
