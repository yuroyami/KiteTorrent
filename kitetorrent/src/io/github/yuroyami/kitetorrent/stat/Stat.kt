// Derived from libtorrent 2.0.12: include/libtorrent/stat.hpp
// Copyright (c) 2003-2005, 2007-2012, 2014-2017, 2019, Arvid Norberg
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2016, Alden Torres
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.stat

/**
 * Aggregates the six byte-stream channels of a peer connection (or the whole
 * session). The pure-Kotlin port of libtorrent's `stat` (stat.hpp).
 *
 * The six [StatChannel]s, indexed by the [Kind] enum, split traffic by
 * direction (upload / download) and class (BitTorrent payload, BitTorrent
 * protocol overhead, and IP/TCP overhead). Helpers roll these up into the
 * familiar `upload_rate` / `total_download` / ... figures the rest of libtorrent
 * reports.
 *
 * `second_tick` must be driven once per second (passing the real elapsed
 * milliseconds) so each channel's smoothed rate stays in bytes/second.
 *
 * ### Ownership
 * One owner at a time: it takes no lock, so calls must not overlap. In the session module that is
 * `TorrentSession`, which has one for each peer and uses it under its lock.
 */
public class Stat {

    private val stat = Array(NUM_CHANNELS) { StatChannel() }

    /** The six channels of a [Stat], in their fixed C++ ordinal order. */
    public enum class Kind {
        UPLOAD_PAYLOAD,
        UPLOAD_PROTOCOL,
        DOWNLOAD_PAYLOAD,
        DOWNLOAD_PROTOCOL,
        UPLOAD_IP_PROTOCOL,
        DOWNLOAD_IP_PROTOCOL,
    }

    /** Direct access to a channel, mirroring `stat::operator[]`. */
    public operator fun get(c: Kind): StatChannel = stat[c.ordinal]

    /** Folds every channel of [s] into this one. (`operator+=`) */
    public operator fun plusAssign(s: Stat) {
        for (i in 0 until NUM_CHANNELS) stat[i] += s.stat[i]
    }

    // --- accounting hooks ------------------------------------------------------

    /** Account for sending a TCP SYN (40 bytes IPv4, 60 IPv6). (`sent_syn`) */
    public fun sentSyn(ipv6: Boolean) {
        stat[Kind.UPLOAD_IP_PROTOCOL.ordinal].add(if (ipv6) 60 else 40)
    }

    /** Account for a received SYN-ACK plus the ACK we send back. (`received_synack`) */
    public fun receivedSynack(ipv6: Boolean) {
        val n = if (ipv6) 60 else 40
        stat[Kind.DOWNLOAD_IP_PROTOCOL.ordinal].add(n)
        stat[Kind.UPLOAD_IP_PROTOCOL.ordinal].add(n)
    }

    /** Record received bytes, split into payload and protocol. (`received_bytes`) */
    public fun receivedBytes(bytesPayload: Int, bytesProtocol: Int) {
        require(bytesPayload >= 0)
        require(bytesProtocol >= 0)
        stat[Kind.DOWNLOAD_PAYLOAD.ordinal].add(bytesPayload)
        stat[Kind.DOWNLOAD_PROTOCOL.ordinal].add(bytesProtocol)
    }

    /** Record sent bytes, split into payload and protocol. (`sent_bytes`) */
    public fun sentBytes(bytesPayload: Int, bytesProtocol: Int) {
        require(bytesPayload >= 0)
        require(bytesProtocol >= 0)
        stat[Kind.UPLOAD_PAYLOAD.ordinal].add(bytesPayload)
        stat[Kind.UPLOAD_PROTOCOL.ordinal].add(bytesProtocol)
    }

    /**
     * Charges the IP/TCP overhead of moving [bytesTransferred] bytes to both the
     * upload and download IP-protocol channels, matching `trancieve_ip_packet`.
     *
     * Each 1500-byte-MTU packet (minus a 40/60-byte header and a 20-byte ACK)
     * carries `packetSize` payload bytes; the header cost is charged once per
     * packet, at least once even for a zero-byte transfer.
     */
    public fun trancieveIpPacket(bytesTransferred: Int, ipv6: Boolean) {
        require(bytesTransferred >= 0) { "bytes transferred must be non-negative, was $bytesTransferred" }
        val header = (if (ipv6) 40 else 20) + 20
        val mtu = 1500
        val packetSize = mtu - header
        val overhead = maxOf(1L, (bytesTransferred.toLong() + packetSize - 1) / packetSize).toInt() * header
        stat[Kind.DOWNLOAD_IP_PROTOCOL.ordinal].add(overhead)
        stat[Kind.UPLOAD_IP_PROTOCOL.ordinal].add(overhead)
    }

    /**
     * Seeds the payload totals with [downloaded] / [uploaded] bytes carried over
     * from an earlier connection. (`add_stat`)
     */
    public fun addStat(downloaded: Long, uploaded: Long) {
        stat[Kind.DOWNLOAD_PAYLOAD.ordinal].offset(downloaded)
        stat[Kind.UPLOAD_PAYLOAD.ordinal].offset(uploaded)
    }

    // --- per-second smoothing --------------------------------------------------

    /** Advances every channel's smoothed rate; call once per second. (`second_tick`) */
    public fun secondTick(tickIntervalMs: Int) {
        for (i in 0 until NUM_CHANNELS) stat[i].secondTick(tickIntervalMs)
    }

    // --- rolled-up rates -------------------------------------------------------

    public fun uploadRate(): Int = sumOfRates(Kind.UPLOAD_PAYLOAD, Kind.UPLOAD_PROTOCOL, Kind.UPLOAD_IP_PROTOCOL)

    public fun downloadRate(): Int = sumOfRates(Kind.DOWNLOAD_PAYLOAD, Kind.DOWNLOAD_PROTOCOL, Kind.DOWNLOAD_IP_PROTOCOL)

    public fun lowPassUploadRate(): Int = sumOfRates(Kind.UPLOAD_PAYLOAD, Kind.UPLOAD_PROTOCOL, Kind.UPLOAD_IP_PROTOCOL)

    public fun lowPassDownloadRate(): Int = sumOfRates(Kind.DOWNLOAD_PAYLOAD, Kind.DOWNLOAD_PROTOCOL, Kind.DOWNLOAD_IP_PROTOCOL)

    public fun uploadPayloadRate(): Int = stat[Kind.UPLOAD_PAYLOAD.ordinal].rate()
    public fun downloadPayloadRate(): Int = stat[Kind.DOWNLOAD_PAYLOAD.ordinal].rate()

    private fun sumOfRates(vararg channels: Kind): Int =
        channels.sumOf { this[it].rate().toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun sumOfTotals(vararg channels: Kind): Long =
        channels.fold(0L) { sum, c -> saturatingAdd(sum, this[c].total()) }

    // --- rolled-up totals ------------------------------------------------------

    public fun totalUpload(): Long = sumOfTotals(Kind.UPLOAD_PAYLOAD, Kind.UPLOAD_PROTOCOL, Kind.UPLOAD_IP_PROTOCOL)

    public fun totalDownload(): Long = sumOfTotals(Kind.DOWNLOAD_PAYLOAD, Kind.DOWNLOAD_PROTOCOL, Kind.DOWNLOAD_IP_PROTOCOL)

    public fun totalPayloadUpload(): Long = stat[Kind.UPLOAD_PAYLOAD.ordinal].total()
    public fun totalPayloadDownload(): Long = stat[Kind.DOWNLOAD_PAYLOAD.ordinal].total()

    public fun totalProtocolUpload(): Long = stat[Kind.UPLOAD_PROTOCOL.ordinal].total()
    public fun totalProtocolDownload(): Long = stat[Kind.DOWNLOAD_PROTOCOL.ordinal].total()

    public fun totalTransfer(c: Kind): Long = stat[c.ordinal].total()
    public fun transferRate(c: Kind): Int = stat[c.ordinal].rate()

    // --- current-tick counters / overhead -------------------------------------

    public fun uploadIpOverhead(): Int = stat[Kind.UPLOAD_IP_PROTOCOL.ordinal].counter()
    public fun downloadIpOverhead(): Int = stat[Kind.DOWNLOAD_IP_PROTOCOL.ordinal].counter()

    public fun lastPayloadDownloaded(): Int = stat[Kind.DOWNLOAD_PAYLOAD.ordinal].counter()
    public fun lastPayloadUploaded(): Int = stat[Kind.UPLOAD_PAYLOAD.ordinal].counter()
    public fun lastProtocolDownloaded(): Int = stat[Kind.DOWNLOAD_PROTOCOL.ordinal].counter()
    public fun lastProtocolUploaded(): Int = stat[Kind.UPLOAD_PROTOCOL.ordinal].counter()

    /** Resets all six channels. (`clear`) */
    public fun clear() {
        for (i in 0 until NUM_CHANNELS) stat[i].clear()
    }

    public companion object {
        /** The number of channels a [Stat] tracks; equals `Kind.entries.size`. */
        public const val NUM_CHANNELS: Int = 6
    }
}
