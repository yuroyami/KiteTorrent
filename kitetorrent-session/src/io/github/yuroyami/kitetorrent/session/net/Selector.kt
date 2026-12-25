// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.ktor.network.selector.SelectorManager
import kotlin.coroutines.CoroutineContext

/** What waits for the sockets of a [NetworkRuntime]. It blocks a thread of [context] for up to half a second at a time. */
internal expect fun newSelector(context: CoroutineContext): SelectorManager
