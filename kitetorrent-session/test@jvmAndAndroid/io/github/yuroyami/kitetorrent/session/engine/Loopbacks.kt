package io.github.yuroyami.kitetorrent.session.engine

import java.net.InetAddress
import java.net.ServerSocket

/** Whether all of 127.x.x.x is this machine, as on Linux. macOS has only 127.0.0.1, so a test that needs more does nothing there. */
fun hasManyLoopbacks(): Boolean = runCatching { ServerSocket(0, 1, InetAddress.getByName("127.2.0.1")).close() }.isSuccess
    .also { if (!it) println("skipped: this system has no other loopback address than 127.0.0.1") }
