// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent

/**
 * Where to reach a peer, a DHT node or a tracker: an IP address or a name, and a port. An IPv6 address
 * has no brackets here. [io.github.yuroyami.kitetorrent.peer.Endpoint] is for what can only be an address.
 */
public data class HostPort(val host: String, val port: Int) {
    init {
        require(host.isNotEmpty()) { "the host is empty" }
        require(port in 0..65535) { "a port cannot be $port" }
    }

    override fun toString(): String = if (':' in host && !host.startsWith('[')) "[$host]:$port" else "$host:$port"
}
