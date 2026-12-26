// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

internal actual fun openMulticast(group: String, port: Int): Multicast? = JavaMulticast(InetSocketAddress(InetAddress.getByName(group), port))

private class JavaMulticast(private val group: InetSocketAddress) : Multicast {
    private val socket = MulticastSocket(null)
    private val joined = ArrayList<NetworkInterface>()
    private val buffer = ByteArray(MAX_DATAGRAM)

    init {
        try {
            socket.reuseAddress = true // other clients on this device listen there too
            socket.bind(InetSocketAddress(group.port))
            socket.soTimeout = WAIT_MS
            var problem: Exception? = null
            for (network in NetworkInterface.getNetworkInterfaces()) {
                try {
                    if (!network.isUp || network.isLoopback || network.isPointToPoint || !network.supportsMulticast()) continue
                    socket.joinGroup(group, network)
                    joined += network
                } catch (e: IOException) {
                    problem = e // one that has no IPv4 address, for example
                }
            }
            if (joined.isEmpty()) throw IOException("there is no local network", problem)
        } catch (e: Throwable) {
            socket.close()
            throw e
        }
    }

    override fun send(data: ByteArray) {
        var problem: IOException? = null
        var sent = 0
        for (network in joined) {
            try {
                socket.networkInterface = network
                socket.send(DatagramPacket(data, data.size, group))
                sent++
            } catch (e: IOException) {
                problem = e
            }
        }
        if (sent == 0 && problem != null) throw problem
    }

    override fun receive(): UdpPacket? {
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            socket.receive(packet)
        } catch (_: SocketTimeoutException) {
            return null
        }
        return UdpPacket(buffer.copyOf(packet.length), addressLiteral(packet.address.address), packet.port)
    }

    override fun close() = socket.close()

    private companion object {
        const val MAX_DATAGRAM = 1500
        const val WAIT_MS = 500
    }
}
