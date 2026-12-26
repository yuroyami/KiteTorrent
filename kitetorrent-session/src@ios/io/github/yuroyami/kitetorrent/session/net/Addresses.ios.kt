// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.memset
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6

@OptIn(ExperimentalForeignApi::class)
internal actual fun addressesOf(host: String): List<ByteArray> = memScoped {
    val hints = alloc<addrinfo>()
    memset(hints.ptr, 0, sizeOf<addrinfo>().toULong())
    hints.ai_socktype = SOCK_STREAM // otherwise each address comes once for every kind of socket
    val first = alloc<CPointerVar<addrinfo>>()
    if (getaddrinfo(host, null, hints.ptr, first.ptr) != 0) return emptyList()
    try {
        buildList {
            var at: CPointer<addrinfo>? = first.value
            while (at != null) {
                val address = at.pointed.ai_addr
                if (address != null) when (at.pointed.ai_family) {
                    AF_INET -> add(address.reinterpret<sockaddr_in>().pointed.sin_addr.ptr.readBytes(4))
                    AF_INET6 -> add(address.reinterpret<sockaddr_in6>().pointed.sin6_addr.ptr.readBytes(16))
                }
                at = at.pointed.ai_next
            }
        }
    } finally {
        freeaddrinfo(first.value)
    }
}

internal actual val reachesIpv6: Boolean get() = false
