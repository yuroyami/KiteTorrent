package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * Run [block], which uses real sockets, with a network and a scope for what goes on in the background.
 * However it ends, both are closed after it, and with them every socket and coroutine that it started.
 */
fun liveTest(block: suspend CoroutineScope.(NetworkRuntime, CoroutineScope) -> Unit): Unit = runBlocking {
    val network = NetworkRuntime(Dispatchers.IO)
    val workers = CoroutineScope(coroutineContext + SupervisorJob())
    try {
        withTimeout(60.seconds) { block(network, workers) }
    } finally {
        workers.coroutineContext.job.cancelAndJoin()
        network.close()
    }
}
