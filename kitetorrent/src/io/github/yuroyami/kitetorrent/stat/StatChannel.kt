// Derived from libtorrent 2.0.12: include/libtorrent/stat.hpp, src/stat.cpp
// Copyright (c) 2003-2005, 2007-2012, 2014-2017, 2019, Arvid Norberg
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2016, Alden Torres
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.stat

import io.github.yuroyami.kitetorrent.ExperimentalKiteTorrentApi

/**
 * Tracks the throughput of a single byte stream: pure-Kotlin port of libtorrent's
 * `stat_channel` (stat.hpp, stat.cpp).
 *
 * Each channel keeps three numbers:
 *  - a 64-bit running [total] of every byte ever counted,
 *  - a [counter] accumulating the bytes seen *this tick* (reset each
 *    [secondTick]), and
 *  - a 32-bit exponentially-smoothed [rate] in bytes/second.
 *
 * libtorrent uses one of these per direction-and-class (payload vs protocol vs IP
 * overhead); [Stat] bundles six of them. Where the C++ asserts that nothing overflows,
 * the numbers here saturate: they feed scheduling decisions, and one that is too large
 * is harmless there while one that wrapped to negative is not.
 *
 * ### Ownership
 * It belongs to its [Stat].
 */
@ExperimentalKiteTorrentApi
public class StatChannel {

    /** 64-bit running total of all bytes counted. (`m_total_counter`) */
    private var totalCounter: Long = 0L

    /** Bytes accumulated during the current tick, reset by [secondTick]. (`m_counter`) */
    private var counter: Long = 0L

    /** Exponentially-smoothed rate, bytes/second. (`m_5_sec_average`) */
    private var fiveSecAverage: Int = 0

    /** Counts [count] freshly transferred bytes into this channel. Must be >= 0. */
    public fun add(count: Int) {
        require(count >= 0) { "stat add count must be non-negative, was $count" }
        accumulate(count.toLong())
    }

    /**
     * Folds another channel's *current-tick* contribution into this one, mirroring
     * `stat_channel::operator+=`. Note libtorrent adds the source's [counter] to
     * both this counter and this total (it does **not** add the source total).
     */
    public operator fun plusAssign(s: StatChannel) {
        accumulate(s.counter)
    }

    private fun accumulate(count: Long) {
        counter = saturatingAdd(counter, count)
        totalCounter = saturatingAdd(totalCounter, count)
    }

    /**
     * Advances the smoothed [rate] and resets the per-tick [counter]. Should be
     * called once per "second", with the real elapsed [tickIntervalMs] so the rate
     * is normalised to bytes/second even when ticks drift.
     *
     * Faithful to `stat_channel::second_tick`:
     * ```
     * sample        = counter * 1000 / tickIntervalMs   (64-bit, truncated)
     * fiveSecAvg    = fiveSecAvg * 4 / 5 + sample / 5    (truncated to int32)
     * counter       = 0
     * ```
     */
    public fun secondTick(tickIntervalMs: Int) {
        require(tickIntervalMs > 0) { "tick interval must be positive, was $tickIntervalMs" }
        val sample = minOf(counter, Long.MAX_VALUE / 1000L) * 1000L / tickIntervalMs
        fiveSecAverage = (fiveSecAverage.toLong() * 4L / 5L + sample / 5L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        counter = 0L
    }

    /** The smoothed transfer rate in bytes/second. (`rate()`) */
    public fun rate(): Int = fiveSecAverage

    /** Alias for [rate]; libtorrent keeps `low_pass_rate()` as a synonym. */
    public fun lowPassRate(): Int = fiveSecAverage

    /** All-time total bytes counted. (`total()`) */
    public fun total(): Long = totalCounter

    /** Bytes counted during the current (not-yet-ticked) interval. (`counter()`) */
    public fun counter(): Int = counter.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /**
     * Adjusts [total] by [c] without touching the per-tick counter or rate. Used to
     * seed a fresh connection's stats with bytes from earlier sessions, so [c] must
     * not be negative. (`offset()`)
     */
    public fun offset(c: Long) {
        require(c >= 0) { "stat offset must be non-negative, was $c" }
        totalCounter = saturatingAdd(totalCounter, c)
    }

    /** Resets all three numbers to zero. (`clear()`) */
    public fun clear() {
        counter = 0
        fiveSecAverage = 0
        totalCounter = 0
    }
}

/** The sum of two non-negative numbers, or [Long.MAX_VALUE] if it does not fit. */
internal fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
