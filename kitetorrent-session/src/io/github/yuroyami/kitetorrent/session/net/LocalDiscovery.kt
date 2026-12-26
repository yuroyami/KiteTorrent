// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.session.blockingCalls
import io.github.yuroyami.kitetorrent.session.engine.AlertLimit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** The messages of local service discovery (BEP 14). They look like HTTP. */
internal object LsdMessage {
    const val GROUP = "239.192.152.143"
    const val PORT = 6771
    private const val MAX_HASHES = 100

    class Parsed(val port: Int, val infoHashes: List<Sha1Hash>, val cookie: String?)

    fun build(infoHash: Sha1Hash, port: Int, cookie: String): ByteArray =
        "BT-SEARCH * HTTP/1.1\r\nHost: $GROUP:$PORT\r\nPort: $port\r\nInfohash: ${infoHash.toHex()}\r\ncookie: $cookie\r\n\r\n\r\n".encodeToByteArray()

    /** Null for anything that is not such a message. */
    fun parse(data: ByteArray): Parsed? {
        val lines = data.decodeToString().split("\r\n")
        if (!lines[0].startsWith("BT-SEARCH ", ignoreCase = true)) return null
        val headers = lines.drop(1).filter { ':' in it }.map { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        val port = headers.firstOrNull { it.first == "port" }?.second?.toIntOrNull()?.takeIf { it in 1..0xffff } ?: return null
        val hashes = headers.filter { it.first == "infohash" && it.second.length == 2 * Sha1Hash.SIZE }.take(MAX_HASHES)
            .mapNotNull { (_, hex) -> if (hex.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) Sha1Hash.fromHex(hex) else null }
        return if (hashes.isEmpty()) null else Parsed(port, hashes, headers.firstOrNull { it.first == "cookie" }?.second)
    }
}

/**
 * Tells the local network which torrents we have, and hears of the others there (BEP 14).
 *
 * @param torrents what may be announced now, each with the port that we listen on. Empty when it is switched off
 *   or not allowed, and then there is no socket either.
 * @param onPeer somebody at an address of the local network says that they have a torrent.
 */
internal class LocalDiscovery(
    private val torrents: () -> Map<Sha1Hash, Int>,
    private val onPeer: (Sha1Hash, HostPort) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val open: () -> Multicast? = { openMulticast(LsdMessage.GROUP, LsdMessage.PORT) },
) {
    /** By this we know our own messages, which come back to us. */
    private val cookie = Random.nextInt().toUInt().toString(16)

    /** Anybody in the network can send as many as they like. */
    private val limit = AlertLimit(MAX_HEARD, timeSource)

    /** The network is another one, so everything has to begin again. */
    @Volatile
    private var isOutdated = false

    fun networkChanged() {
        isOutdated = true
    }

    /** This goes on until it is cancelled, or ends if the platform cannot do it. */
    suspend fun run() {
        while (true) {
            if (torrents().isEmpty()) {
                delay(TICK)
                continue
            }
            var hasFailed = false
            var opened: Multicast? = null // also if this is cancelled just after it was
            try {
                isOutdated = false
                withContext(blockingCalls) { opened = open() }
                talk(opened ?: return)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(e)
                hasFailed = true
            } finally {
                opened?.let { nonCancellable { withContext(blockingCalls) { it.close() } } }
            }
            if (hasFailed) delay(RETRY)
        }
    }

    /** Use [socket] for as long as there is something to announce. */
    private suspend fun talk(socket: Multicast) = coroutineScope {
        val hearing = launch(blockingCalls) {
            while (true) {
                val packet = socket.receive()
                delay(1) // so that this can be cancelled
                if (packet != null) hear(packet)
            }
        }
        val told = HashMap<Sha1Hash, TimeMark>()
        while (!isOutdated) {
            val now = torrents()
            if (now.isEmpty()) break
            told.keys.retainAll(now.keys)
            val due = now.entries.filter { (hash, _) -> told[hash]?.let { it.elapsedNow() >= INTERVAL } ?: true }
            for ((hash, port) in due.take(MAX_AT_ONCE)) {
                withContext(blockingCalls) { socket.send(LsdMessage.build(hash, port, cookie)) }
                told[hash] = timeSource.markNow()
            }
            delay(TICK)
        }
        hearing.cancelAndJoin()
    }

    private fun hear(packet: UdpPacket) {
        // the socket also hears what somebody far away sends to this port
        if (PeerAddress.parseOrNull(packet.host)?.isLocal != true) return
        val message = LsdMessage.parse(packet.data)?.takeIf { it.cookie != cookie } ?: return
        if (!limit.allow()) return
        val here = torrents()
        for (hash in message.infoHashes) if (hash in here) onPeer(hash, HostPort(packet.host, message.port))
    }

    companion object {
        private val TICK = 1.seconds
        private val RETRY = 1.minutes

        /** What BEP 14 wants. */
        private val INTERVAL = 5.minutes
        private const val MAX_AT_ONCE = 10
        private const val MAX_HEARD = 300
    }
}
