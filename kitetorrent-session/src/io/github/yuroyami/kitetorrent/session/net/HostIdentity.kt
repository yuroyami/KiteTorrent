// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.peer.IpFilter
import io.github.yuroyami.kitetorrent.peer.PeerAddress

/**
 * One spelling for each address, so that the source of a datagram can be compared with the
 * host it was sent to. Brackets and an IPv6 zone are dropped, IPv6 is compressed the same way
 * every time, and an IPv4 address written as IPv6 (`::ffff:1.2.3.4`, which a dual-stack
 * socket reports) becomes plain IPv4. Null when [host] is a name and not an address.
 */
internal fun canonicalAddress(host: String): String? {
    val literal = host.removePrefix("[").substringBefore(']').substringBefore('%')
    val bytes = PeerAddress.parseOrNull(literal)?.bytes ?: return null
    return addressLiteral(bytes)
}

/** The 4 or 16 bytes of [literal], or null if it is no address. */
internal fun addressBytes(literal: String): ByteArray? = PeerAddress.parseOrNull(literal.trim())?.bytes

/** The [canonicalAddress] of an address given as 4 or 16 raw bytes. */
internal fun addressLiteral(bytes: ByteArray): String {
    val mapped = bytes.size == 16 && (0 until 10).all { bytes[it].toInt() == 0 } &&
        bytes[10].toInt() == -1 && bytes[11].toInt() == -1
    return PeerAddress.of(if (mapped) bytes.copyOfRange(12, 16) else bytes).toString()
}

/** Whether this filter blocks [host] in any spelling. A name is not blocked, because only addresses can be. */
internal fun IpFilter.blocks(host: String): Boolean = canonicalAddress(host)?.let { access(it) == IpFilter.BLOCKED } ?: false

/** The host in a `host:port` or `[v6]:port` remote address, or null when it has none. */
internal fun hostOf(remoteAddress: String): String? {
    // ktor/Java socket addresses stringify as "/127.0.0.1:54321", so drop the leading slash
    val s = remoteAddress.removePrefix("/")
    if (s.startsWith("[")) return s.substringAfter('[').substringBefore(']')
    return s.substringBeforeLast(':', s).ifEmpty { null }
}
