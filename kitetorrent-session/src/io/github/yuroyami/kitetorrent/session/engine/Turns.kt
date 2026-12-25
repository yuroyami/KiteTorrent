// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Lets as many do something at the same time as [limit] says, which must be at least 1. It is asked again
 * for each. Whoever comes first gets the next turn: somebody who has just had one waits behind the others.
 */
internal class Turns(private val limit: () -> Int) {
    private class State(val taken: Int, val waiting: List<CompletableDeferred<Unit>>)

    private val state = MutableStateFlow(State(0, emptyList()))

    /** Wait for a turn. If the limit has grown, whoever waits notices it when somebody else comes or is done. */
    suspend fun <T> take(action: suspend () -> T): T {
        val mine = CompletableDeferred<Unit>()
        state.update { State(it.taken, it.waiting + mine) }
        letIn()
        try {
            mine.await()
            return action()
        } finally {
            // Without having waited to the end, it either still waits or has a turn that it does not use.
            state.update { if (mine in it.waiting) State(it.taken, it.waiting - mine) else State(it.taken - 1, it.waiting) }
            letIn()
        }
    }

    private fun letIn() {
        while (true) {
            val now = state.value
            if (now.waiting.isEmpty() || now.taken >= limit()) return
            if (state.compareAndSet(now, State(now.taken + 1, now.waiting.drop(1)))) now.waiting.first().complete(Unit)
        }
    }
}
