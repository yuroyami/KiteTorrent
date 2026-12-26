package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.blockingCalls
import io.github.yuroyami.kitetorrent.session.engine.engineTest
import io.github.yuroyami.kitetorrent.session.engine.until
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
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

    /** ktor sends what is queued before it closes, and waits for that without a limit. */
    @Test
    fun aPeerThatDoesNotReadCannotKeepAClosedConnection() = engineTest { scope ->
        val network = NetworkRuntime(scope.coroutineContext)
        val server = network.bindTcp(0, "127.0.0.1")
        val clients = List(40) {
            val accepted = scope.async { server.accept() }
            val client = Socket().apply { receiveBufferSize = 4096 }
            client.connect(InetSocketAddress(loopback, server.localPort))
            val connection = accepted.await()
            // More than fits, so the last write waits.
            withTimeoutOrNull(100) { while (true) connection.write(ByteArray(64 * 1024)) }
            connection.close()
            client
        }
        assertTrue(network.openSockets < clients.size, "only a few may linger")
        server.close()
        until("all of them to close", timeoutMs = 10_000) { network.openSockets == 0 }
        clients.forEach(Socket::close)
        network.close()
    }

    @Test
    fun theNextAddressIsTriedWhenOneDoesNotAnswer() = engineTest { scope ->
        val network = NetworkRuntime(scope.coroutineContext)
        val server = network.bindTcp(0, "127.0.0.1")
        val addresses = listOf(ByteArray(16).also { it[15] = 1 }, byteArrayOf(127, 0, 0, 1))
        for (timeout in listOf(0L, 5_000L)) {
            val accepted = scope.async { server.accept() }
            val connection = network.connectToOneOf(addresses, server.localPort, timeout)
            assertEquals("127.0.0.1:${server.localPort}", connection.remoteAddress)
            connection.close()
            accepted.await().close()
        }
        assertFailsWith<IOException> { network.connectToOneOf(addresses.take(1), server.localPort) }
        server.close()
        network.close()
    }

    /** What arrives at the relay's socket is compared with this, so a name would not do. */
    @Test
    fun theRelayOfAProxyIsAlwaysAnAddress() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            val network = NetworkRuntime(scope.coroutineContext)
            proxy.relayAddress = ByteArray(4) // "where you have found me"
            val relay = network.openUdpRelay(Socks5Config("localhost", proxy.port))
            assertEquals("127.0.0.1", relay.relayHost)
            relay.close()
            network.close()
        }
    }

    @Test
    fun whatWasWrittenBeforeTheCloseStillArrives() = engineTest { scope ->
        val network = NetworkRuntime(scope.coroutineContext)
        val server = network.bindTcp(0, "127.0.0.1")
        val accepted = scope.async { server.accept() }
        val client = Socket(loopback, server.localPort)
        accepted.await().run {
            write(ByteArray(300_000) { 7 })
            close()
        }
        assertEquals(300_000, runInterruptible(blockingCalls) { client.getInputStream().readBytes().size })
        client.close()
        server.close()
        network.close()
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
