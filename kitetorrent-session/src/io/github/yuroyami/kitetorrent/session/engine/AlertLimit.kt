package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Lets [most] alerts through in each [window]. It is for those that a stranger can cause as often as they
 * like. Without it they would push everything else out of the queue.
 */
internal class AlertLimit(private val most: Int, private val timeSource: TimeSource, private val window: Duration = 1.minutes) {
    private class Round(val began: TimeMark, val count: Int)

    private val round = MutableStateFlow(Round(timeSource.markNow(), 0))

    /** Whether there may be one more now. */
    fun allow(): Boolean {
        while (true) {
            val now = round.value
            val next = when {
                now.began.elapsedNow() >= window -> Round(timeSource.markNow(), 1)
                now.count < most -> Round(now.began, now.count + 1)
                else -> return false
            }
            if (round.compareAndSet(now, next)) return true
        }
    }
}

/** How an alert names a peer. */
internal fun HostPort.label(): String = if (':' in host) "[$host]:$port" else "$host:$port"
