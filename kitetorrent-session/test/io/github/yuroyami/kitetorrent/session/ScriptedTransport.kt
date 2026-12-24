package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
import kotlinx.coroutines.channels.Channel

/** An in-memory [DatagramTransport]: it records what is sent, and [onSend] can queue replies. */
class ScriptedTransport(
    private val onSend: ScriptedTransport.(UdpPacket) -> Unit = {},
) : DatagramTransport {
    /** Every datagram sent. Host and port are the destination. */
    val sent = mutableListOf<UdpPacket>()
    private val inbox = Channel<UdpPacket>(Channel.UNLIMITED)
    var closed = false
        private set

    override val localPort: Int get() = 6881

    /** Queue a datagram that arrives from [host]:[port]. */
    fun deliver(data: ByteArray, host: String, port: Int) {
        inbox.trySend(UdpPacket(data, host, port))
    }

    override suspend fun send(data: ByteArray, host: String, port: Int) {
        val packet = UdpPacket(data, host, port)
        sent += packet
        onSend(packet)
    }

    override suspend fun receive(): UdpPacket = inbox.receive()

    override fun close() {
        closed = true
        inbox.close()
    }
}
