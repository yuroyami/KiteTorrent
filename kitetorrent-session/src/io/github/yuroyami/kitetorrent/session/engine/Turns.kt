// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/** Lets as many do something at the same time as [limit] says, which must be at least 1. It is asked again for each. */
internal class Turns(private val limit: () -> Int) {
    private val taken = MutableStateFlow(0)

    /** Wait for a turn. If the limit has grown, whoever waits notices it when somebody else is done. */
    suspend fun <T> take(action: suspend () -> T): T {
        while (true) {
            val now = taken.first { it < limit() }
            if (taken.compareAndSet(now, now + 1)) break
        }
        try {
            return action()
        } finally {
            taken.update { it - 1 }
        }
    }
}
