package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import kotlin.concurrent.Volatile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Something that has happened to a torrent, see [TorrentSession.events]. */
sealed interface TorrentEvent {
    /** The torrent went to [state]. [TorrentState.CLOSED] is the last event of all. */
    data class StateChanged(val state: TorrentState) : TorrentEvent

    /** The piece number [piece] is here and right. It was so when this was sent, and can be lost again later. */
    data class PieceVerified(val piece: Int) : TorrentEvent

    /**
     * The torrent has finished or was paused, so this is a good moment to call
     * [TorrentSession.saveResumeData] and to write down what it returns.
     */
    data object ResumeDataChanged : TorrentEvent

    /** Something of lesser interest, such as a peer that came or a tracker that has answered. */
    data class AlertPosted(val alert: Alert) : TorrentEvent

    /** The observer was too slow, and [count] events were lost for it, at about this place. */
    data class Missed(val count: Long) : TorrentEvent
}

/**
 * One observer of a torrent. It gets everything that happens from the moment it was made until it is
 * closed, also what happens before [events] is collected. It has a buffer of its own, so it disturbs
 * neither the torrent nor other observers, however slow it is.
 */
class TorrentObserver internal constructor(capacity: Int, private val leave: (TorrentObserver) -> Unit) : AutoCloseable {
    private val missed = MutableStateFlow(0L)

    @Volatile
    private var closed = false
    private val channel = Channel<TorrentEvent>(capacity, BufferOverflow.DROP_OLDEST) { missed.update { it + 1 } }

    /**
     * What happens, in order. When several things happen at once, two observers can see them in a different
     * order, and [TorrentEvent.PieceVerified] can come after the state that it led to. It ends when the observer or the torrent is closed. Collect it once, in a
     * coroutine of yours: an exception in there is yours too.
     */
    val events: Flow<TorrentEvent> = flow {
        while (true) {
            val event = channel.next() ?: break
            if (closed) break
            reportMissed()?.let { emit(it) }
            if (closed) break // that may have been too much for them
            emit(event)
        }
    }

    private fun reportMissed(): TorrentEvent.Missed? =
        missed.getAndUpdate { 0 }.takeIf { it > 0 }?.let { TorrentEvent.Missed(it) }

    internal fun post(event: TorrentEvent) {
        channel.trySend(event)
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

/**
 * What comes next, or null at the end. Whoever is on `Dispatchers.Unconfined` would go on wherever it was
 * sent, which is inside the torrent with its locks held. So the waiting is done elsewhere.
 */
internal suspend fun <T : Any> ReceiveChannel<T>.next(): T? =
    (tryReceive().takeIf { it.isSuccess || it.isClosed } ?: withContext(Dispatchers.Default) { receiveCatching() })
        .also { result -> result.exceptionOrNull()?.let { throw it } }.getOrNull()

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
