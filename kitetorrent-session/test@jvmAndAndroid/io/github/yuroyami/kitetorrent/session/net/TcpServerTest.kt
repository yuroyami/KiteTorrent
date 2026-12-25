package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.engine.engineTest
import io.github.yuroyami.kitetorrent.session.engine.until
import kotlinx.coroutines.async
import kotlinx.io.IOException
import java.io.File
import java.net.InetAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TcpServerTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    /** The descriptors of this process. Nothing else sees a socket that ktor has lost. */
    private fun descriptors() = File("/dev/fd").list()?.size ?: 0

    @Test
    fun aConnectionThatComesWhileItClosesIsNotLost() = engineTest { scope ->
        val network = NetworkRuntime(scope.coroutineContext)
        val before = descriptors()
        repeat(500) {
            val server = network.bindTcp(0, "127.0.0.1")
            val accepting = scope.async { runCatching { while (true) server.accept().close() } }
            Socket(loopback, server.localPort).close()
            server.close()
            assertTrue(accepting.await().exceptionOrNull() is IOException)
        }
        until("all of them to close") { network.openSockets == 0 && descriptors() < before + 10 }
        network.close()
    }

    @Test
    fun norIfTheWholeNetworkCloses() = engineTest { scope ->
        val before = descriptors()
        repeat(300) {
            val network = NetworkRuntime(scope.coroutineContext)
            val server = network.bindTcp(0, "127.0.0.1")
            val accepting = scope.async { runCatching { while (true) server.accept().close() } }
            Socket(loopback, server.localPort).close()
            network.close()
            assertTrue(accepting.await().exceptionOrNull() is IOException)
            until("its sockets to close") { network.openSockets == 0 }
        }
        until("all of them to close") { descriptors() < before + 10 }
    }

    @Test
    fun whoeverWaitsHearsThatItIsClosed() = engineTest { scope ->
        val network = NetworkRuntime(scope.coroutineContext)
        val server = network.bindTcp(0, "127.0.0.1")
        val stays = scope.async { server.accept() }
        val caller = Socket(loopback, server.localPort)
        stays.await().close()
        server.close()
        server.close()
        assertFailsWith<IOException> { server.accept() }
        network.awaitClosed(server)

        caller.close()
        network.close()
    }
}
