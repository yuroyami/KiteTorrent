// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

/** All addresses that the system knows for [host], the best one first, or none. This blocks. */
internal expect fun addressesOf(host: String): List<ByteArray>

/**
 * Whether ktor can use IPv6 addresses on this platform. On Apple systems, ktor 3.6.3 does not pass them on to
 * the system, so nothing may be sent to one.
 */
internal expect val reachesIpv6: Boolean
