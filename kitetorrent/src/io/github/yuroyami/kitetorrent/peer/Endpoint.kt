// Derived from libtorrent 2.0.12: include/libtorrent/socket_io.hpp
// Copyright (c) 2009, 2013-2019, Arvid Norberg
// Copyright (c) 2016-2017, Alden Torres
// Copyright (c) 2016, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.peer

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder

/**
 * An IP address and a port, as they are in DHT messages and resume data. The compact form is the address
 * in network byte order and the port in big-endian: 6 bytes for IPv4 and 18 for IPv6. This is what
 * `aux::write_endpoint` and `aux::read_v4_endpoint` (include/libtorrent/socket_io.hpp) deal with.
 * [io.github.yuroyami.kitetorrent.HostPort] is for what may also be a name.
 */
public data class Endpoint(val address: PeerAddress, val port: Int) {
    init {
        require(port in 0..65535) { "a port cannot be $port" }
    }

    val isV4: Boolean get() = address.isV4

    val isV6: Boolean get() = address.isV6

    /** The size of the compact form: 6 for IPv4, 18 for IPv6. */
    val compactSize: Int get() = address.raw.size + 2

    /** Append the compact form to [out]. */
    @InternalKiteTorrentApi
    public fun encodeInto(out: ByteArrayBuilder) {
        out.append(address.raw)
        out.append((port ushr 8).toByte())
        out.append(port.toByte())
    }

    /** The compact form. */
    public fun encode(): ByteArray {
        val out = ByteArrayBuilder(compactSize)
        encodeInto(out)
        return out.toByteArray()
    }

    override fun toString(): String = if (isV4) "$address:$port" else "[$address]:$port"

    public companion object {
        /** The compact size of an IPv4 endpoint. */
        public const val V4_SIZE: Int = 6

        /** The compact size of an IPv6 endpoint. */
        public const val V6_SIZE: Int = 18

        /** Read the 6 bytes of an IPv4 endpoint from [buf] at [offset]. */
        public fun decodeV4(buf: ByteArray, offset: Int = 0): Endpoint = decode(buf, offset, V4_SIZE)

        /** Read the 18 bytes of an IPv6 endpoint from [buf] at [offset]. */
        public fun decodeV6(buf: ByteArray, offset: Int = 0): Endpoint = decode(buf, offset, V6_SIZE)

        /** The endpoint with the address [host], or null if that is a name. */
        public fun of(host: String, port: Int): Endpoint? = PeerAddress.parseOrNull(host)?.let { Endpoint(it, port) }

        private fun decode(buf: ByteArray, offset: Int, size: Int): Endpoint {
            require(offset >= 0 && offset <= buf.size - size) { "need $size bytes at $offset, there are ${buf.size}" }
            val end = offset + size - 2
            val port = ((buf[end].toInt() and 0xFF) shl 8) or (buf[end + 1].toInt() and 0xFF)
            return Endpoint(PeerAddress.of(buf.copyOfRange(offset, end)), port)
        }
    }
}
