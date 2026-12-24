package io.github.yuroyami.kitetorrent.session

import kotlinx.coroutines.CoroutineDispatcher

/**
 * Threads for calls that block, such as a name lookup or file access. There are more of them than
 * processors, so a slow disk or resolver does not hold up the coroutines that only compute.
 */
internal expect val blockingCalls: CoroutineDispatcher
