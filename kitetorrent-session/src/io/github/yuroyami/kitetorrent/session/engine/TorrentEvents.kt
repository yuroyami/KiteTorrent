// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import kotlin.concurrent.Volatile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Something that has happened to a torrent, see [TorrentSession.events]. */
public sealed interface TorrentEvent {
    /** The torrent went to [state]. [TorrentState.CLOSED] is the last event of all. */
    public data class StateChanged(val state: TorrentState) : TorrentEvent

    /** The piece number [piece] is here and right. It was so when this was sent, and can be lost again later. */
    public data class PieceVerified(val piece: Int) : TorrentEvent

    /**
     * The torrent has finished or was paused, so this is a good moment to call
     * [TorrentSession.saveResumeData] and to write down what it returns.
     */
    public data object ResumeDataChanged : TorrentEvent

    /** Something of lesser interest, such as a peer that came or a tracker that has answered. */
    public data class AlertPosted(val alert: Alert) : TorrentEvent

    /** The observer was too slow, and [count] events were lost for it, at about this place. */
    public data class Missed(val count: Long) : TorrentEvent
}

/**
 * One observer of a torrent. It gets everything that happens from the moment it was made until it is
 * closed, also what happens before [events] is collected. It has a buffer of its own, so it disturbs
 * neither the torrent nor other observers, however slow it is.
 */
public class TorrentObserver internal constructor(capacity: Int, private val leave: (TorrentObserver) -> Unit) : AutoCloseable {
    private val missed = MutableStateFlow(0L)

    @Volatile
    private var closed = false
    private val channel = Mailbox<TorrentEvent>(capacity) { missed.update { it + 1 } }

    /**
     * What happens, in order. When several things happen at once, two observers can see them in a different
     * order, and [TorrentEvent.PieceVerified] can come after the state that it led to. It ends when the observer or the torrent is closed. Collect it once, in a
     * coroutine of yours: an exception in there is yours too.
     */
    public val events: Flow<TorrentEvent> = object : Flow<TorrentEvent> {
        // Not `flow { }`: that looks again whether the collector is cancelled, and the event would be lost.
        override suspend fun collect(collector: FlowCollector<TorrentEvent>) {
            while (true) {
                val event = channel.next() ?: break
                if (closed) break
                reportMissed()?.let { collector.emit(it) }
                if (closed) break // that may have been too much for them
                collector.emit(event)
            }
        }
    }

    private fun reportMissed(): TorrentEvent.Missed? =
        missed.getAndUpdate { 0 }.takeIf { it > 0 }?.let { TorrentEvent.Missed(it) }

    internal fun post(event: TorrentEvent) {
        channel.post(event)
    }

    /** The torrent is over. What is in the buffer can still be taken. */
    internal fun end() {
        channel.close()
    }

    /** Stop observing. Nothing comes after this, not even what is in the buffer. */
    override fun close() {
        closed = true
        leave(this)
        channel.close()
    }
}

/** Hands the events of one torrent to all who observe it. Nothing here waits or runs foreign code. */
internal class TorrentEvents {
    /** Null when the torrent is over. */
    private val observers = MutableStateFlow<List<TorrentObserver>?>(emptyList())

    fun observe(capacity: Int): TorrentObserver {
        require(capacity > 0) { "a buffer of $capacity events holds none" }
        val observer = TorrentObserver(capacity) { gone -> observers.update { all -> all?.filter { it !== gone } } }
        observers.update { it?.plus(observer) }
        if (observers.value == null) observer.end()
        return observer
    }

    fun post(event: TorrentEvent) {
        for (observer in observers.value.orEmpty()) observer.post(event)
    }

    /** Nothing comes after this. */
    fun end() {
        for (observer in observers.getAndUpdate { null }.orEmpty()) observer.end()
    }
}
