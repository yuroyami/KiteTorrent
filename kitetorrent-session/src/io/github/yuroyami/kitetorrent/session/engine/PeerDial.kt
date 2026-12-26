// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.OutboundBlockedException
import io.github.yuroyami.kitetorrent.session.net.TcpConnection
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.UtpStream
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** A connection to a peer over [TorrentSession.TCP] or [TorrentSession.UTP]. */
internal class PeerTransport(val stream: ByteStream, val kind: String, val close: suspend () -> Unit)

/**
 * Connect to a peer over µTP, and over TCP as well when µTP has been silent for a moment or has failed. The
 * first connection counts. [utp] and [tcp] are null for what may not be used.
 *
 * @throws OutboundBlockedException if both are null.
 * @throws TorrentException with [LibtorrentError.TIMED_OUT] if nobody has answered in time.
 */
internal suspend fun connectToPeer(
    utp: (suspend () -> UtpStream)?,
    disconnect: suspend (UtpStream) -> Unit,
    tcp: (suspend () -> TcpConnection)?,
): PeerTransport {
    if (utp == null && tcp == null) throw OutboundBlockedException("enable_outgoing_tcp is off")
    val winner = CompletableDeferred<PeerTransport>()
    var failure: Exception? = null
    var isTaken = false

    /** Take [made], or close it if the other one was faster. */
    suspend fun offer(made: PeerTransport) {
        if (!winner.complete(made)) nonCancellable { made.close() }
    }

    suspend fun overUtp(connect: suspend () -> UtpStream) {
        var stream: UtpStream? = null
        try {
            val _ = withTimeoutOrNull(TorrentSession.UTP_CONNECT_TIMEOUT_MS) { stream = connect() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (tcp == null) failure = e // otherwise it is the failure of TCP that counts
        } finally {
            stream?.let { made -> offer(PeerTransport(made, TorrentSession.UTP) { disconnect(made) }) }
        }
    }

    suspend fun overTcp(connect: suspend () -> TcpConnection) {
        try {
            val made = connect()
            offer(PeerTransport(made.asByteStream(), TorrentSession.TCP) { made.close() })
        } catch (_: TimeoutCancellationException) {
            failure = TorrentException(LibtorrentError.TIMED_OUT)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
    }

    try {
        coroutineScope {
            val first = utp?.let { launch { overUtp(it) } }
            val attempts = launch {
                if (tcp != null) {
                    if (first != null) { val _ = withTimeoutOrNull(UTP_HEAD_START_MS) { first.join() } }
                    if (!winner.isCompleted) overTcp(tcp)
                }
                first?.join()
            }
            // until there is a connection, or nothing is left to try
            select {
                winner.onAwait {}
                attempts.onJoin {}
            }
            coroutineContext.job.cancelChildren()
        }
        if (!winner.isCompleted) throw failure ?: TorrentException(LibtorrentError.TIMED_OUT)
        return winner.await().also { isTaken = true }
    } finally {
        if (!isTaken && winner.isCompleted) nonCancellable { winner.await().close() }
    }
}

/**
 * The same with all that the settings allow. If [only] is not null, the peer was reached over that
 * transport before, and the other one is left out as long as this one is allowed.
 */
internal suspend fun NetworkRuntime.connectToPeer(peer: HostPort, utp: UtpSocketManager?, settings: SettingsPack, timeoutMs: Long, only: String?): PeerTransport {
    val mayUtp = utp != null && settings.getBool(BoolSetting.ENABLE_OUTGOING_UTP)
    val mayTcp = settings.getBool(BoolSetting.ENABLE_OUTGOING_TCP)
    return connectToPeer(
        utp = if (utp != null && mayUtp && !(mayTcp && only == TorrentSession.TCP)) ({ utp.connect(peer.host, peer.port) }) else null,
        disconnect = { utp?.disconnect(it) },
        tcp = if (mayTcp && !(mayUtp && only == TorrentSession.UTP)) ({ connectTcp(peer.host, peer.port, timeoutMs) }) else null,
    )
}

/** How long µTP may take before TCP is tried as well. */
internal const val UTP_HEAD_START_MS = 500L
