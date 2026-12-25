// Derived from libtorrent 2.0.12: include/libtorrent/aux_/bandwidth_queue_entry.hpp,
//   src/bandwidth_queue_entry.cpp
// Copyright (c) 2007, 2009, 2012, 2014-2017, 2019-2020, Arvid Norberg
// Copyright (c) 2009, Georg Rudoy
// Copyright (c) 2016, 2018, 2020, Alden Torres
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.bandwidth

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi

/**
 * One consumer's outstanding bandwidth request: pure-Kotlin port of libtorrent's
 * `bw_request` (aux_/bandwidth_queue_entry.hpp, bandwidth_queue_entry.cpp).
 *
 * A request asks for [requestSize] bytes on behalf of [peer], competing at the
 * given [priority] (1 is normal). It belongs to up to [MAX_BANDWIDTH_CHANNELS]
 * [BandwidthChannel]s, the channels that need to ration it (its own limit, its
 * torrent's, the global one, …). The [BandwidthManager] accumulates [assigned]
 * bytes across rounds until it reaches [requestSize] or [ttl] runs out, then fires
 * the consumer's `assignBandwidth` callback.
 *
 * ### Ownership
 * It belongs to the [BandwidthManager] that it is queued in.
 */
@InternalKiteTorrentApi
public class BwRequest(
    /** The consumer awaiting bandwidth. */
    public val peer: BandwidthSocket,
    /** Total bytes requested. (`request_size`) */
    public val requestSize: Int,
    /** Scheduling priority; 1 is normal, higher gets a larger share. (`priority`) */
    public val priority: Int,
) {
    init {
        require(requestSize > 0) { "bandwidth request size must be positive, was $requestSize" }
        require(priority > 0) { "bandwidth request priority must be positive, was $priority" }
    }

    /** Bytes assigned to this request so far. (`assigned`) */
    public var assigned: Int = 0
        internal set

    /**
     * Remaining scheduling rounds before the request is force-dispatched even if
     * only partially filled. This guarantees progress at very low rate limits.
     * Starts at 20, matching libtorrent. (`ttl`)
     */
    public var ttl: Int = 20
        internal set

    /**
     * The channels rationing this request, in order. libtorrent uses a fixed array
     * of 10 slots terminated by a null; a list of at most [MAX_BANDWIDTH_CHANNELS]
     * is the faithful equivalent.
     */
    public val channels: List<BandwidthChannel> get() = rationing

    private val rationing = ArrayList<BandwidthChannel>(2)

    /** Let [channel] ration this request too. */
    public fun addChannel(channel: BandwidthChannel) {
        check(rationing.size < MAX_BANDWIDTH_CHANNELS) { "a request may belong to at most $MAX_BANDWIDTH_CHANNELS channels" }
        rationing.add(channel)
    }

    /**
     * Assigns one round's worth of bandwidth from the most-limiting channel and
     * withdraws it from every channel. Returns the number of bytes assigned this
     * call. Faithful to `bw_request::assign_bandwidth`:
     *
     * - the request can take at most `requestSize - assigned` more bytes;
     * - each channel's share is `distributeQuota * priority / tmp`, and the channel
     *   that allows the least caps the assignment (this skips unlimited channels,
     *   which have throttle 0, and channels with no competing priority);
     * - [ttl] decrements every call regardless.
     */
    public fun assignBandwidth(): Int {
        var quota = requestSize - assigned
        ttl--
        if (quota == 0) return quota

        for (ch in channels) {
            if (ch.throttle() == 0) continue
            if (ch.tmp == 0L) continue
            val share = (ch.distributeQuota.toLong() * priority.toLong() / ch.tmp).toInt()
            quota = minOf(share, quota)
        }
        assigned += quota
        for (ch in channels) ch.useQuota(quota)
        return quota
    }

    public companion object {
        /** A consumer belongs to at most this many channels. (`max_bandwidth_channels`) */
        public const val MAX_BANDWIDTH_CHANNELS: Int = 10
    }
}
