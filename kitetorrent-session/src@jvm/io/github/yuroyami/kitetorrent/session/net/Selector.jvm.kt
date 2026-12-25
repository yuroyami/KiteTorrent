// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.ktor.network.selector.SelectorManager
import kotlin.coroutines.CoroutineContext

internal actual fun newSelector(context: CoroutineContext): SelectorManager = QuietSelector(SelectorManager(context))
