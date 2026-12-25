// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Lets [most] alerts through at once, and after that as many as come to [most] in a [window], one after the
 * other. It is for those that a stranger can cause as often as they like. Without it they would push
 * everything else out of the queue.
 */
internal class AlertLimit(private val most: Int, private val timeSource: TimeSource, private val window: Duration = 1.minutes) {
    /** How much of [most] was left at a time. It grows from then on. */
    private class Room(val left: Double, val at: TimeMark)

    private val room = MutableStateFlow(Room(most.toDouble(), timeSource.markNow()))

    /** Whether there may be one more now. */
    fun allow(): Boolean {
        while (true) {
            val then = room.value
            val now = timeSource.markNow()
            val left = (then.left + then.at.elapsedNow() / window * most).coerceAtMost(most.toDouble())
            if (left < 1) return false
            if (room.compareAndSet(then, Room(left - 1, now))) return true
        }
    }
}

/** How an alert names a peer. */
internal fun HostPort.label(): String = if (':' in host) "[$host]:$port" else "$host:$port"
