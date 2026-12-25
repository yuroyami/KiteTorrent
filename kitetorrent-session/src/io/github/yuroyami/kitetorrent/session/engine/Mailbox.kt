// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** A queue that never makes the sender wait. When it is full, the oldest entry is lost, and [onLost] hears of it. */
internal class Mailbox<T : Any>(capacity: Int, private val onLost: () -> Unit) {
    private val channel = Channel<T>(capacity, BufferOverflow.DROP_OLDEST) { onLost() }

    /** Changes whenever there may be something new to see in [channel]. */
    private val changes = MutableStateFlow(0L)

    /** False if it is closed. */
    fun post(value: T): Boolean = channel.trySend(value).isSuccess.also { changes.update { it + 1 } }

    /** Nothing can be posted any more. What is in here can still be taken. */
    fun close() {
        channel.close()
        changes.update { it + 1 }
    }

    fun poll(): T? = channel.tryReceive().getOrNull()

    /**
     * What comes next, or null at the end. Whoever is on `Dispatchers.Unconfined` would go on wherever it
     * was sent, which is inside the torrent with its locks held. So the waiting is done elsewhere, but only
     * the waiting: something that was taken there would be lost if the caller is cancelled on the way back.
     */
    suspend fun next(): T? {
        while (true) {
            currentCoroutineContext().ensureActive()
            val seen = changes.value
            val result = channel.tryReceive()
            if (result.isSuccess || result.isClosed) return result.getOrNull()
            withContext(Dispatchers.Default) { changes.first { it != seen } }
        }
    }
}
