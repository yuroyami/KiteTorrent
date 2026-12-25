// Derived from libtorrent 2.0.12: include/libtorrent/aux_/bandwidth_socket.hpp
// Copyright (c) 2009, 2015, 2017-2018, 2020, Arvid Norberg
// Copyright (c) 2016, 2020, Alden Torres
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.bandwidth

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi

/**
 * The callback surface a bandwidth consumer exposes to a [BandwidthManager]:
 * pure-Kotlin port of libtorrent's `bandwidth_socket` (aux_/bandwidth_socket.hpp).
 *
 * In libtorrent the only implementer is `peer_connection`. The manager is a pure
 * scheduling algorithm and never touches sockets directly; it just calls back
 * through this interface to hand assigned quota to the consumer and to ask whether
 * the consumer is shutting down. Keeping it abstract lets the limiter be tested in
 * isolation and ported without any I/O.
 */
@InternalKiteTorrentApi
public interface BandwidthSocket {
    /**
     * Hands [amount] bytes of quota to this consumer on bandwidth [channel]
     * (upload or download). The manager calls this once the consumer's outstanding
     * request has been fully satisfied or has run out of time-to-live.
     */
    public fun assignBandwidth(channel: Int, amount: Int)

    /** True if the consumer is disconnecting; its quota will be reclaimed. */
    public fun isDisconnecting(): Boolean
}
