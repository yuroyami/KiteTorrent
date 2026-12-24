package io.github.yuroyami.kitetorrent.torrent.resume

import io.github.yuroyami.kitetorrent.peer.PeerAddress

/** An IP address and a port. In resume data that is 6 bytes for IPv4 and 18 for IPv6. */
data class Endpoint(val address: PeerAddress, val port: Int) {
    init {
        require(port in 0..65535) { "a port cannot be $port" }
    }

    val isV6: Boolean get() = address.isV6
}
