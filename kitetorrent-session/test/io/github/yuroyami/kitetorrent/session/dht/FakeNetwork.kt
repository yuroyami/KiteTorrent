package io.github.yuroyami.kitetorrent.session.dht

import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
import io.github.yuroyami.kitetorrent.session.net.canonicalAddress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Several in-memory [DatagramTransport]s that reach each other by address. Safe from any thread. */
class FakeNetwork {
    private val lock = Mutex()
    private val hosts = HashMap<Pair<String, Int>, Host>()

    /** What the resolver answers. Fill it in before any node starts. */
    val names = HashMap<String, String>()

    /** A transport at [host]:[port]. Datagrams to an address nobody holds are lost. */
    suspend fun host(host: String, port: Int = PORT): Host =
        lock.withLock { Host(host, port).also { hosts[host to port] = it } }

    /** From now on every datagram is lost, but for those to [except]. */
    suspend fun disconnect(vararg except: String) = lock.withLock { hosts.keys.retainAll { it.first in except } }

    /** Whether everything that was sent to [host] has been received. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun isIdle(host: String): Boolean = lock.withLock { hosts.getValue(host to PORT).inbox.isEmpty }

    suspend fun deliver(data: ByteArray, from: Pair<String, Int>, to: Pair<String, Int>) {
        lock.withLock { hosts[to] }?.inbox?.trySend(UdpPacket(data, from.first, from.second))
    }

    inner class Host(val host: String, override val localPort: Int) : DatagramTransport {
        val inbox = Channel<UdpPacket>(Channel.UNLIMITED)
        var closed = false
            private set

        override suspend fun send(data: ByteArray, host: String, port: Int) =
            deliver(data, this.host to localPort, host to port)

        override suspend fun receive(): UdpPacket = inbox.receive()

        override suspend fun resolve(host: String): String =
            canonicalAddress(host) ?: names[host] ?: throw IllegalStateException("cannot resolve $host")

        override fun close() {
            closed = true
            inbox.close()
        }
    }

    companion object {
        const val PORT = 6881

        /** A public address in a /24 of its own. */
        fun address(n: Int): String = "20.${n / 256}.${n % 256}.1"
    }
}
