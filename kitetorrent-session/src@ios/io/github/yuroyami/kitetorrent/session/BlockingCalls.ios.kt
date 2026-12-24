package io.github.yuroyami.kitetorrent.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val blockingCalls: CoroutineDispatcher get() = Dispatchers.IO
