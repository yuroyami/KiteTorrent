// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

/** A socket that sends to a group of the local network and hears what others send there. */
internal interface Multicast {
    /** Send [data] to the group over every network that this device is in. */
    fun send(data: ByteArray)

    /** Wait a moment for a datagram. Null if none has come. This blocks. */
    fun receive(): UdpPacket?

    fun close()
}

/**
 * Join [group] on [port]. This blocks. Null where the platform does not let every app do that: iOS wants an
 * entitlement for it, which Apple grants on request.
 *
 * @throws Exception if there is no network to do it on.
 */
internal expect fun openMulticast(group: String, port: Int): Multicast?
