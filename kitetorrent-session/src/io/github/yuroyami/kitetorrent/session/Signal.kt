// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session

import kotlinx.coroutines.channels.SendChannel

/** Wake whoever waits. If a signal is in the channel already, or it is closed, there is nothing to do. */
internal fun SendChannel<Unit>.signal() {
    val _ = trySend(Unit)
}
