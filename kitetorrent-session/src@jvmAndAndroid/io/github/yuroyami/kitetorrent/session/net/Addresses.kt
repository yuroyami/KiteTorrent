// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import java.net.InetAddress
import java.net.UnknownHostException

internal actual fun addressesOf(host: String): List<ByteArray> = try {
    InetAddress.getAllByName(host).map { it.address }
} catch (_: UnknownHostException) {
    emptyList()
}

internal actual val reachesIpv6: Boolean get() = true
