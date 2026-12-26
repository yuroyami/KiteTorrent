// Derived from libtorrent 2.0.12: src/utp_stream.cpp
// Copyright (c) 2010-2021, Arvid Norberg
// Copyright (c) 2015-2018, Alden Torres
// Copyright (c) 2016, Pavel Pimenov
// Copyright (c) 2017, Andrei Kurushin
// Copyright (c) 2017, Steven Siloti
// Copyright (c) 2018, V.G. Bulavintsev
// Copyright (c) 2020, Paul-Louis Ageneau
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.KiteTorrentException
import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.crypto.nextInt
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.signal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * One uTP connection (Micro Transport Protocol, BEP 29) to `(remoteHost, remotePort)`: the port of
 * libtorrent's `utp_socket_impl` (`src/utp_stream.cpp`). It is a [ByteStream], so a
 * `PeerConnection` runs over it as it does over TCP.
 *
 * uTP is connectionless at the socket, so many streams share one. This class only sends on it.
 * [UtpSocketManager] receives, and hands each datagram to its stream with [onDatagram].
 *
 * ### How it works
 * - **Ids.** Whoever connects picks `send_id` and receives on `send_id - 1`, which is what the SYN
 *   carries. The other side swaps the two.
 * - **Sequence numbers** are 16-bit counters that wrap, see `seqLessWrap`. SYN, DATA and FIN use
 *   one up. Both sides start at a random one: an acknowledgement of it proves that the peer
 *   receives what we send to its address, so an accepted stream is [isConfirmed] by the first.
 * - **Sending.** [write] appends to a queue, and `pump` cuts it into packets as far as the window
 *   allows. A short last packet waits for more data while others are unacknowledged (Nagle).
 * - **Loss.** A packet is sent again when three later ones have arrived (SACK or duplicate
 *   acknowledgements), or when its timer runs out, which doubles each time.
 * - **Congestion.** LEDBAT: the window grows while packets queue for less than 100 ms on their
 *   way and shrinks beyond that, so uTP yields to other traffic. Loss halves it, a timeout resets it.
 * - **Packet size** starts at [MIN_MSS], which fits every path, and is probed upwards. A probe is
 *   an ordinary packet filled up with padding. If it gets lost it is sent again without that, so a
 *   size that does not fit costs one packet. Repeated timeouts make the size shrink again. There
 *   is no way to forbid fragmentation here, so a size is judged by whether its packets arrive.
 * - **Limits.** What waits for the reader takes no more than one advertised window, and what waits
 *   for a gap to close no more than another. A single packet may go beyond. The window gets smaller
 *   when the streams together hold much, see [UtpMemory].
 *
 * @param socket the shared socket to send on.
 * @param scope runs the retransmission timer. When it ends, reads and writes fail.
 * @param nowMicros a microsecond clock. The peer sees its readings.
 * @param connectionId our `send_id` for [connect].
 * @param minTimeoutMicros the shortest retransmission timeout. Tests lower it.
 * @param selfTick run the timer. Tests that call [tick] by hand pass false.
 * @param nagleEnabled hold back short packets while others are on their way.
 * @param memory what this stream shares with others. By default it has all of one for itself.
 * @param mtuProbeDelayMicros how long the packet size stays reduced before a larger one is tried.
 */
@InternalKiteTorrentApi
public class UtpStream(
    private val socket: DatagramTransport,
    private val remoteHost: String,
    private val remotePort: Int,
    private val scope: CoroutineScope,
    private val nowMicros: () -> Long = MonotonicMicros(),
    connectionId: Int = SystemRandom.nextInt(0x10000),
    private val minTimeoutMicros: Long = DEFAULT_MIN_TIMEOUT_MICROS,
    private val selfTick: Boolean = true,
    private val tickIntervalMs: Long = DEFAULT_TICK_INTERVAL_MS,
    private val nagleEnabled: Boolean = true,
    private val mtuProbeDelayMicros: Long = DEFAULT_MTU_PROBE_DELAY_MICROS,
    /** The number of our first packet. Nobody else should be able to guess it. */
    firstSeqNr: Int = SystemRandom.nextInt(0x10000),
    memory: UtpMemory = UtpMemory(),
) : ByteStream {

    private enum class State { NONE, SYN_SENT, CONNECTED, FIN_SENT }

    /** Guards everything below that is not volatile or a channel. */
    private val lock = Mutex()
    private var state = State.NONE

    // An accepted stream takes these over from the SYN.
    private var sendId = connectionId and ACK_MASK
    private var recvId = (connectionId - 1) and ACK_MASK

    /** The number of the next packet we send. */
    private var seqNr = firstSeqNr and ACK_MASK
    /** The last of the peer's packets that arrived with all before it. */
    private var ackNr = 0
    /** The last of our packets that the peer has acknowledged with all before it. */
    private var ackedSeqNr = (seqNr - 1) and ACK_MASK

    /** Completes when the peer has acknowledged something that only we could have sent it. */
    private val connected = CompletableDeferred<Unit>()

    /** Completes when nothing more will be sent or received. */
    private val finished = CompletableDeferred<Unit>()

    /** Why reads and writes fail. */
    @Volatile private var errored: Throwable? = null

    /** The owner has called [close]: send what is queued and then a FIN. */
    private var closing = false

    /** The number of the peer's FIN, or -1. The stream ends there, and not where the FIN arrives. */
    private var eofSeqNr = -1
    /** Everything up to the peer's FIN has arrived. */
    private var remoteFinished = false

    // ---- sending ----------------------------------------------------------------
    /** Keeps the frames of concurrent writers in one piece. */
    private val writeLock = Mutex()
    private val sendQueue = ByteQueue()
    /** Woken when [sendQueue] got shorter. */
    private val writeSignal = Channel<Unit>(Channel.CONFLATED)
    /** Some coroutine is in `pump`. A second one would only put the packets out of order. */
    private var pumping = false

    /**
     * A packet that is not acknowledged yet. The header is built anew for each transmission, so
     * that its acknowledgement, window and time are current.
     */
    private class OutPacket(val seqNr: Int, val type: UtpType, val payload: ByteArray, val probedSize: Int = 0) {
        /** Its first transmission is as large as a packet with [probedSize] bytes of payload. */
        val isMtuProbe get() = probedSize > 0
        var sendTimeMicros = 0L
        var transmissions = 0
        /** The peer has it, though something before it is missing. */
        var sacked = false
        /** Given up as lost, and to be sent again. */
        var lost = false
    }

    /** The unacknowledged packets, oldest first. */
    private val outBuf = LinkedHashMap<Int, OutPacket>()
    /** The payload of the packets that are on their way: neither [OutPacket.sacked] nor [OutPacket.lost]. */
    private var bytesInFlight = 0

    /** Smoothed round trip time and its mean deviation (Jacobson/Karels; `m_rtt`). */
    private var rttMeanMicros = 0L
    private var rttVarMicros = 0L
    private var rttSamples = 0

    /** Timeouts in a row without progress. */
    private var numTimeouts = 0
    /** The peer has sent something since the last timeout. */
    private var heardSinceTimeout = false
    private var dupAckCount = 0
    /** The window was already halved for losses up to this packet, or -1. */
    private var recoverySeqNr = -1

    @Volatile private var ticker: Job? = null

    // ---- packet size (utp_socket_impl m_mtu) --------------------------------------
    private var mss = MIN_MSS
    /** Timeouts in a row that the packet size may be to blame for. */
    private var mtuShrinkRounds = 0
    private var mtuProbeInFlight = false
    private var mtuProbeDelay = mtuProbeDelayMicros
    private var nextMtuProbeMicros = 0L

    // ---- congestion window --------------------------------------------------------
    /**
     * The peer's last-advertised receive window (`wnd_size`): flow control. We never keep
     * more bytes in flight than `min(cwnd, peerWindow)`, so we never overrun a slow receiver.
     * Seeded optimistically until the first packet arrives with the peer's real value.
     */
    private var peerWindow = GUARANTEED_WINDOW

    /**
     * Congestion window in bytes (`m_cwnd`). A timeout collapses it to one MSS and a
     * fast-resend halves it, TCP-style. The increase is LEDBAT's, not TCP's:
     * [growCwndLocked] scales each step by how far the measured queuing delay sits from
     * the 100 ms [TARGET_DELAY_MICROS], so the window shrinks once the path starts
     * queuing and uTP yields to other traffic on the same link.
     */
    private var cwnd = INIT_CWND
    /** Slow-start threshold: the cwnd at which we switch from exponential to linear growth. */
    private var ssthresh = MAX_CWND
    /** True while in slow-start (exponential growth); false in congestion-avoidance. */
    private var slowStart = true

    // ---- LEDBAT delay-based control (the uplink-friendly part) ---------------
    /**
     * The one-way-delay measurement we owe the peer: `our_recv_time − their_send_timestamp`
     * for the last data packet we received (uint32, network units). We echo it in the
     * `timestamp_difference` field of every packet we send, so the peer can run LEDBAT on
     * the delay *we* impose on it. (utp: `reply_micro`.)
     */
    private var lastTimestampDiffToEcho = 0L

    /** Rolling-minimum base delay (= propagation + the constant clock offset, which it cancels). */
    private var baseDelay = 0L
    private var haveBase = false
    /**
     * Time-bucketed rolling-min history for [baseDelay]: each entry is the minimum delay seen
     * within one ~1-minute bucket; the base is the min across all live buckets. Bucketing by
     * time and aging out old buckets lets the base track slow clock drift. (libtorrent
     * `delay_hist` / `m_delay_base_history`.)
     */
    private val baseBuckets = ArrayDeque<Long>()
    /** Wall time (from [nowMicros]) the current (newest) bucket began; 0 until the first sample. */
    private var baseBucketStartMicros = 0L
    /** Latest queuing delay = peer-reported delay − [baseDelay], clamped ≥ 0 (microseconds). */
    private var currentQueuingDelay = 0L
    private var haveDelaySample = false

    // ---- receiving ----------------------------------------------------------------
    private val share = memory.Share()

    /** How much may wait here now. */
    private val recvWindowBytes: Int get() = minOf(GUARANTEED_WINDOW + share.room, DEFAULT_SEND_WINDOW.toLong()).toInt()
    /** Payloads that wait for a missing packet before them, by number. */
    private val reorder = HashMap<Int, ByteArray>()
    private var reorderBytes = 0
    /** Payload in order, for [readExactly]. */
    private val inbound = ByteQueue()
    /** The window the peer was told last. */
    private var advertisedWindow = recvWindowBytes.toLong()
    /** Woken when [inbound] grew or the stream ended. */
    private val readSignal = Channel<Unit>(Channel.CONFLATED)

    override val remoteAddress: String = if (':' in remoteHost) "[$remoteHost]:$remotePort" else "$remoteHost:$remotePort"

    /** The peer has proven that it receives what we send to its address. */
    public val isConfirmed: Boolean get() = connected.isCompleted && errored == null

    /** Nothing more will be sent or received. */
    public val isClosed: Boolean get() = finished.isCompleted

    // The timer dies with the scope, and then nothing would ever wake a reader or a writer again.
    private val scopeWatch = scope.coroutineContext[Job]?.invokeOnCompletion { fail(UtpEofException("uTP stopped")) }

    // =========================================================================
    //  Opening and closing
    // =========================================================================

    /**
     * Open the connection: send a SYN, and wait until the peer acknowledges it. Datagrams have to
     * reach [onDatagram] meanwhile.
     */
    public suspend fun connect() {
        val syn = lock.withLock {
            check(state == State.NONE) { "connect() was already called" }
            errored?.let { throw it }
            state = State.SYN_SENT
            sendLocked(UtpType.ST_SYN, EMPTY_BYTES)
        }
        socket.send(syn, remoteHost, remotePort) // an error here means there is no way to the peer
        startTicker()
        connected.await()
    }

    /**
     * Send what was written, then a FIN, and wait up to [lingerMs] until the peer has all of it.
     * Then the stream is gone. It is safe to call this more than once. When the scope of the
     * stream has ended, one FIN is sent and nothing is waited for.
     */
    public suspend fun close(lingerMs: Long = CLOSE_LINGER_MS): Unit = nonCancellable<Unit> {
        val open = lock.withLock {
            closing = true
            !isClosed && connected.isCompleted && state != State.SYN_SENT
        }
        fail(UtpEofException("uTP stream is closed"))
        if (open) {
            pump()
            if (scope.isActive) {
                val _ = withTimeoutOrNull(lingerMs) { finished.await() }
            }
            // Without this it would not know that the rest is not coming.
            val reset = lock.withLock { if (isClosed || state == State.FIN_SENT) null else buildUtpPacket(stateHeaderLocked(UtpType.ST_RESET)) }
            reset?.let { send(it) }
        }
        abort(UtpEofException("uTP stream is closed"))
        ticker?.cancelAndJoin()
    }

    /** End the stream now, without telling the peer. */
    internal fun abort(cause: Throwable) {
        fail(cause)
        finished.complete(Unit)
        share.end()
        scopeWatch?.dispose()
        ticker?.cancel()
    }

    /** Let reads and writes fail from now on. */
    private fun fail(cause: Throwable) {
        if (errored == null) errored = cause
        connected.completeExceptionally(cause)
        readSignal.signal()
        writeSignal.signal()
    }

    // =========================================================================
    //  ByteStream
    // =========================================================================

    /** Queue [bytes] for sending. This waits while the queue is full, and not until they are sent. */
    override suspend fun write(bytes: ByteArray): Unit = writeLock.withLock {
        connected.await()
        while (true) {
            val queued = lock.withLock {
                errored?.let { throw it }
                // All of it or nothing, so that a cancelled write never leaves half a message.
                (sendQueue.size < SEND_BUFFER_BYTES).also { if (it) sendQueue.add(bytes) }
            }
            if (queued) break
            writeSignal.receive()
        }
        pump()
    }

    /**
     * Wait for [n] bytes and return them.
     *
     * @throws KiteTorrentException if the stream ends before.
     */
    override suspend fun readExactly(n: Int): ByteArray {
        val out = ByteArray(n)
        var filled = 0
        while (true) {
            var update: ByteArray? = null
            lock.withLock {
                filled += inbound.take(out, filled, n - filled)
                shareLocked()
                if (filled < n) {
                    errored?.let { throw it }
                    if (remoteFinished) throw UtpEofException("uTP stream closed by peer after $filled/$n bytes")
                }
                // A sender that saw the window (nearly) closed waits until it hears otherwise.
                if (advertisedWindow < 2 * DEFAULT_MAX_PAYLOAD && recvWindow() >= GUARANTEED_WINDOW / 2) update = ackLocked()
            }
            update?.let { send(it) }
            if (filled == n) return out
            readSignal.receive()
        }
    }

    // =========================================================================
    //  Receiving
    // =========================================================================

    /**
     * Take in one datagram for this stream. What is malformed, does not come from the peer's
     * address, or cannot belong to this connection is ignored.
     */
    public suspend fun onDatagram(raw: ByteArray, fromHost: String = remoteHost, fromPort: Int = remotePort) {
        if (fromPort != remotePort || fromHost != remoteHost) return
        val packet = parseUtpPacket(raw) ?: return
        val h = packet.header
        if (h.version != UTP_VERSION) return
        val answer: ByteArray? = lock.withLock {
            if (isClosed) return
            if (h.type == UtpType.ST_SYN) return@withLock acceptLocked(h)
            if (h.type == UtpType.ST_RESET) {
                // libutp puts in the id of the packet it does not want, which is not the one it
                // usually sends to, and acknowledges the number in it, also that of an ACK.
                val isForUs = h.connectionId == recvId || h.connectionId == sendId
                if (state != State.NONE && isForUs && (isPlausibleAck(h.ackNr) || h.ackNr == seqNr)) {
                    abort(UtpResetException("uTP connection reset by peer"))
                }
                return
            }
            if (state == State.NONE || h.connectionId != recvId || !isPlausibleAck(h.ackNr)) return
            val isNew = state == State.SYN_SENT
            if (isNew) {
                // Only this says where the peer's numbers start. Data that overtook it is sent again.
                if (h.type != UtpType.ST_STATE) return
                state = State.CONNECTED
                ackNr = (h.seqNr - 1) and ACK_MASK
            }
            connected.complete(Unit)

            heardSinceTimeout = true
            val now = nowMicros()
            if (h.type == UtpType.ST_DATA) lastTimestampDiffToEcho = (now - h.timestampMicros) and 0xFFFFFFFFL
            if (h.timestampDiffMicros != 0L) updateDelayLocked(h.timestampDiffMicros)
            acknowledgedLocked(h, packet.sack, now)
            val isFin = h.type == UtpType.ST_FIN
            if (isFin || h.type == UtpType.ST_DATA) receivedLocked(h.seqNr, packet.payload, isFin)
            if (state == State.FIN_SENT && outBuf.isEmpty()) finished.complete(Unit)
            // The first answer tells an accepting side that we are real, even if we say nothing yet.
            if (isNew || isFin || h.type == UtpType.ST_DATA) ackLocked() else null
        }
        answer?.let { send(it) }
        readSignal.signal()
        startTicker()
        pump()
    }

    /** Take the connection that [h] offers, or repeat the answer if the peer did not get it. Hold [lock]. */
    private fun acceptLocked(h: UtpHeader): ByteArray? {
        when {
            state == State.NONE -> {
                sendId = h.connectionId
                recvId = (h.connectionId + 1) and ACK_MASK
                ackNr = h.seqNr
                state = State.CONNECTED
                lastTimestampDiffToEcho = (nowMicros() - h.timestampMicros) and 0xFFFFFFFFL
            }
            connected.isCompleted || state != State.CONNECTED || h.connectionId != sendId || h.seqNr != ackNr -> return null
        }
        return ackLocked()
    }

    /**
     * Whether the peer can have sent [ack]: it names a packet that we did send, not long ago. This
     * keeps out most of what somebody makes up who cannot see our packets. Hold [lock].
     */
    private fun isPlausibleAck(ack: Int): Boolean {
        val behind = (seqNr - 1 - ack) and ACK_MASK
        if (!connected.isCompleted) return behind == 0
        val outstanding = (seqNr - 1 - ackedSeqNr) and ACK_MASK
        return behind <= outstanding + MAX_ACK_LAG
    }

    /** Take in what [h] says about the packets we sent. Hold [lock]. */
    private fun acknowledgedLocked(h: UtpHeader, sack: ByteArray?, now: Long) {
        val windowBefore = peerWindow
        peerWindow = h.wndSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val advanced = seqLessWrap(ackedSeqNr, h.ackNr)
        if (advanced) {
            var freed = 0
            while (ackedSeqNr != h.ackNr) {
                ackedSeqNr = (ackedSeqNr + 1) and ACK_MASK
                val p = outBuf.remove(ackedSeqNr) ?: continue
                if (!p.sacked && !p.lost) bytesInFlight -= p.payload.size
                freed += p.payload.size
                // Karn: the answer to a packet that was sent twice does not say which one it is for
                if (p.transmissions == 1) sampleRtt(now - p.sendTimeMicros)
                if (p.isMtuProbe) mtuProbeAnsweredLocked(p)
            }
            if (seqLessWrap(recoverySeqNr, ackedSeqNr)) recoverySeqNr = -1
            numTimeouts = 0
            mtuShrinkRounds = 0
            dupAckCount = 0
            growCwndLocked(freed)
        }
        if (outBuf.isEmpty()) return
        val sackedNow = sack != null && applySackLocked(h.ackNr, sack)
        // An acknowledgement that opens the window says something new, even if it repeats the number.
        if (!advanced && h.type == UtpType.ST_STATE && h.ackNr == ackedSeqNr && peerWindow <= windowBefore) dupAckCount++
        if (sackedNow || dupAckCount >= DUP_ACK_LIMIT) findLossesLocked(now)
    }

    /** Mark the packets that a SACK names. Bit `i` stands for `ack + 2 + i`. Returns whether any is new. Hold [lock]. */
    private fun applySackLocked(ack: Int, sack: ByteArray): Boolean {
        var found = false
        for (i in 0 until minOf(sack.size * 8, SACK_MAX_BITS)) {
            if ((sack[i ushr 3].toInt() ushr (i and 7)) and 1 == 0) continue
            val p = outBuf[(ack + 2 + i) and ACK_MASK] ?: continue
            if (p.sacked) continue
            p.sacked = true
            if (p.lost) p.lost = false else bytesInFlight -= p.payload.size
            found = true
        }
        return found
    }

    /**
     * Give up the packets that enough later ones have overtaken. One that was sent again already
     * gets the time to arrive. Hold [lock].
     */
    private fun findLossesLocked(now: Long) {
        var later = 0
        for (p in outBuf.values.reversed()) {
            if (p.sacked) {
                later++
                continue
            }
            val isOldest = p.seqNr == ((ackedSeqNr + 1) and ACK_MASK)
            if (later < DUP_ACK_LIMIT && !(isOldest && dupAckCount >= DUP_ACK_LIMIT)) continue
            if (p.lost || (p.transmissions > 1 && now - p.sendTimeMicros < maxOf(2 * rttMeanMicros, minTimeoutMicros / 4))) continue
            loseLocked(p)
            // A probe was most likely too large, which says nothing about how busy the path is.
            if (p.isMtuProbe && p.transmissions == 1) continue
            // Once for each window of packets. The losses in it have one cause.
            if (recoverySeqNr < 0 || seqLessWrap(recoverySeqNr, p.seqNr)) {
                recoverySeqNr = (seqNr - 1) and ACK_MASK
                onFastResendLossLocked()
            }
        }
    }

    private fun loseLocked(p: OutPacket) {
        p.lost = true
        bytesInFlight -= p.payload.size
        if (p.isMtuProbe && mtuProbeInFlight) {
            mtuProbeInFlight = false
            mtuProbeDelay = minOf(2 * mtuProbeDelay, MAX_MTU_PROBE_DELAY_MICROS)
            nextMtuProbeMicros = nowMicros() + mtuProbeDelay
        }
    }

    /**
     * Take in packet [seq]. In order it goes to the reader, with all that waited for it. Out of
     * order it waits, within limits. Either way the peer sends again what was not taken. Hold [lock].
     */
    private fun receivedLocked(seq: Int, payload: ByteArray, isFin: Boolean) {
        val ahead = (seq - ackNr) and ACK_MASK
        if (isFin) {
            if (eofSeqNr >= 0 && eofSeqNr != seq) return
            // some give the FIN the number of the last packet before it
            if (ahead == 0) remoteFinished = true
            if (ahead !in 0..MAX_REORDER_PACKETS) return
            eofSeqNr = seq // nobody reads what comes after it
            for (late in reorder.keys.filter { seqLessWrap(seq, it) }) reorderBytes -= reorder.remove(late)!!.size
        }
        if (ahead !in 1..MAX_REORDER_PACKETS || (eofSeqNr >= 0 && seqLessWrap(eofSeqNr, seq))) return
        if (ahead == 1) {
            if (payload.isNotEmpty() && inbound.size >= recvWindowBytes) return
            var next: ByteArray? = payload
            while (next != null) {
                // nobody reads after a close, but the peer may finish what it is sending
                if (!closing) inbound.add(next)
                ackNr = (ackNr + 1) and ACK_MASK
                if (ackNr == eofSeqNr) remoteFinished = true
                next = reorder.remove((ackNr + 1) and ACK_MASK)?.also { reorderBytes -= it.size }
            }
        } else if (seq !in reorder && inbound.size + reorderBytes + payload.size <= recvWindowBytes) {
            reorder[seq] = payload
            reorderBytes += payload.size
        }
        shareLocked()
    }

    // =========================================================================
    //  Sending
    // =========================================================================

    /** Send all that the window allows. */
    private suspend fun pump() {
        lock.withLock {
            if (pumping) return // that one looks again before it ends
            pumping = true
        }
        try {
            while (true) {
                val batch = lock.withLock { nextBatchLocked().also { if (it.isEmpty()) pumping = false } }
                if (batch.isEmpty()) return
                for (packet in batch) send(packet)
            }
        } catch (e: Throwable) {
            nonCancellable { lock.withLock { pumping = false } }
            throw e
        }
    }

    /** The packets that may be sent now: first those that were lost, then new ones. Hold [lock]. */
    private fun nextBatchLocked(): List<ByteArray> {
        val batch = ArrayList<ByteArray>()
        if (isClosed || state == State.NONE) return batch
        for (p in outBuf.values) {
            if (!p.lost) continue
            // The one that everything else waits for does not wait itself.
            val isOldest = p.seqNr == ((ackedSeqNr + 1) and ACK_MASK)
            if (!isOldest && bytesInFlight > 0 && bytesInFlight + p.payload.size > cwnd) return batch
            p.lost = false
            bytesInFlight += p.payload.size
            batch.add(buildPacketLocked(p))
        }
        if (state != State.CONNECTED || !connected.isCompleted) return batch
        while (sendQueue.size > 0 && outBuf.size < MAX_REORDER_PACKETS * 3 / 4) {
            val size = minOf(mss, sendQueue.size)
            // With nothing on its way, one packet goes out regardless, to find out about a closed window.
            if (bytesInFlight > 0) {
                if (bytesInFlight + size > minOf(cwnd, peerWindow)) break
                if (size < mss && nagleEnabled && !closing) break
            }
            val probe = size == mss && mss < DEFAULT_MAX_PAYLOAD && !mtuProbeInFlight && numTimeouts == 0 && nowMicros() >= nextMtuProbeMicros
            mtuProbeInFlight = mtuProbeInFlight || probe
            batch.add(sendLocked(UtpType.ST_DATA, sendQueue.take(size), if (probe) minOf(mss + MSS_SHRINK_STEP, DEFAULT_MAX_PAYLOAD) else 0))
        }
        if (batch.isNotEmpty()) writeSignal.signal()
        if (closing && sendQueue.size == 0) {
            state = State.FIN_SENT
            batch.add(sendLocked(UtpType.ST_FIN, EMPTY_BYTES))
        }
        return batch
    }

    /** Give the next number to a new packet, and keep it until it is acknowledged. Hold [lock]. */
    private fun sendLocked(type: UtpType, payload: ByteArray, probedSize: Int = 0): ByteArray {
        val p = OutPacket(seqNr, type, payload, probedSize)
        seqNr = (seqNr + 1) and ACK_MASK
        outBuf[p.seqNr] = p
        bytesInFlight += payload.size
        return buildPacketLocked(p)
    }

    /** The bytes of [p] for one more transmission. Hold [lock]. */
    private fun buildPacketLocked(p: OutPacket): ByteArray {
        val now = nowMicros()
        p.sendTimeMicros = now
        p.transmissions++
        val isSyn = p.type == UtpType.ST_SYN
        val header = UtpHeader(
            type = p.type,
            connectionId = if (isSyn) recvId else sendId,
            timestampMicros = now and 0xFFFFFFFFL,
            timestampDiffMicros = lastTimestampDiffToEcho,
            wndSize = advertiseLocked(),
            seqNr = p.seqNr,
            ackNr = ackNr,
        )
        val padding = if (p.isMtuProbe && p.transmissions == 1) p.probedSize - p.payload.size else 0
        return buildUtpPacket(header, p.payload, padding = padding)
    }

    /** An acknowledgement of what has arrived, with a SACK if there is a gap. Hold [lock]. */
    private fun ackLocked(): ByteArray = buildUtpPacket(stateHeaderLocked(UtpType.ST_STATE), sack = buildSackLocked())

    /** The header of a packet that does not use up a number. Hold [lock]. */
    private fun stateHeaderLocked(type: UtpType) = UtpHeader(
        type = type,
        connectionId = sendId,
        timestampMicros = nowMicros() and 0xFFFFFFFFL,
        timestampDiffMicros = lastTimestampDiffToEcho,
        wndSize = advertiseLocked(),
        // Nothing comes after a FIN, and libtorrent ignores what claims to.
        seqNr = if (state == State.FIN_SENT) (seqNr - 1) and ACK_MASK else seqNr,
        ackNr = ackNr,
    )

    /** Tell the other streams what this one takes away from them. Hold [lock]. */
    private fun shareLocked() = share.hold((inbound.size + reorderBytes - GUARANTEED_WINDOW).coerceAtLeast(0).toLong())

    private fun recvWindow(): Long = (recvWindowBytes - inbound.size - reorderBytes).coerceAtLeast(0).toLong()

    private fun advertiseLocked(): Long = recvWindow().also { advertisedWindow = it }

    /** Send [packet]. A failure is a loss like any other, and the timer takes care of those. */
    private suspend fun send(packet: ByteArray) {
        try {
            socket.send(packet, remoteHost, remotePort)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    // =========================================================================
    //  Timer (packet_timeout, m_rtt)
    // =========================================================================

    /** Look at the clock: give up packets that were not acknowledged in time, or the whole stream. */
    public suspend fun tick() {
        lock.withLock {
            if (isClosed || state == State.NONE) return
            val now = nowMicros()
            val oldest = outBuf.values.firstOrNull { !it.sacked && !it.lost } ?: return@withLock
            if (now - oldest.sendTimeMicros < packetTimeoutMicros()) return@withLock
            // A peer whose buffer is full refuses data and is well otherwise.
            val isFull = peerWindow < mss && connected.isCompleted
            if (isFull && !heardSinceTimeout || !isFull) numTimeouts++
            heardSinceTimeout = false
            if (numTimeouts > MAX_TIMEOUTS) {
                abort(UtpResetException("uTP timed out (no ack after $numTimeouts retransmits)"))
                return
            }
            onTimeoutLossLocked()
            recoverySeqNr = -1
            dupAckCount = 0
            if (!isFull) shrinkMssOnLossLocked(now)
            for (p in outBuf.values) if (!p.sacked && !p.lost) loseLocked(p)
        }
        pump()
    }

    private suspend fun startTicker() {
        if (!selfTick) return
        lock.withLock {
            if (ticker != null || isClosed || !connected.isCompleted && state != State.SYN_SENT) return
            ticker = scope.launch {
                while (!isClosed) {
                    delay(tickIntervalMs)
                    tick()
                }
            }
        }
    }

    /**
     * `packet_timeout()`: `max(min_timeout, srtt + 4·rttvar)`, doubled for each timeout in a row.
     * Before there is a measurement it is [minTimeoutMicros].
     */
    private fun packetTimeoutMicros(): Long {
        val base =
            if (rttSamples == 0) minTimeoutMicros
            else maxOf(minTimeoutMicros, rttMeanMicros + 4 * rttVarMicros)
        return minOf(base shl minOf(numTimeouts, MAX_BACKOFF_SHIFT), MAX_TIMEOUT_MICROS)
    }

    /** Fold one RTT [micros] sample into the smoothed estimate (Jacobson/Karels `m_rtt`). */
    private fun sampleRtt(micros: Long) {
        if (micros < 0) return
        if (rttSamples == 0) {
            rttMeanMicros = micros
            rttVarMicros = micros / 2
        } else {
            val delta = micros - rttMeanMicros
            rttMeanMicros += delta / 8
            rttVarMicros += (kotlin.math.abs(delta) - rttVarMicros) / 4
        }
        rttSamples++
    }

    /**
     * Build the SACK bitmask for our current reorder buffer, or null if there's no hole.
     * Bit `i` represents seq `ack_nr + 2 + i` (the bit for `ack_nr+1` is implicit, since
     * that is the packet we're missing), LSB-first within each byte, length padded to a
     * multiple of 4 bytes. Exactly the layout libtorrent reads in `incoming_packet`. Hold
     * [lock].
     */
    private fun buildSackLocked(): ByteArray? {
        if (reorder.isEmpty()) return null
        val base = (ackNr + 2) and ACK_MASK
        var maxBit = -1
        for (seq in reorder.keys) {
            val bit = (seq - base) and ACK_MASK
            if (bit in 0 until SACK_MAX_BITS && bit > maxBit) maxBit = bit
        }
        if (maxBit < 0) return null
        val nbytes = ((maxBit / 8) + 1 + 3) / 4 * 4   // pad up to a multiple of 4 bytes
        val mask = ByteArray(nbytes)
        for (seq in reorder.keys) {
            val bit = (seq - base) and ACK_MASK
            if (bit in 0 until nbytes * 8) {
                mask[bit ushr 3] = (mask[bit ushr 3].toInt() or (1 shl (bit and 7))).toByte()
            }
        }
        return mask
    }

    // =========================================================================
    //  Congestion window and packet size
    // =========================================================================

    /**
     * Grow `cwnd` for [acked] freshly-acknowledged bytes: exponential in slow-start
     * (`cwnd += acked`), ~one MSS per RTT in congestion-avoidance
     * (`cwnd += MSS·acked/cwnd`). Crosses into congestion-avoidance at [ssthresh],
     * capped at [MAX_CWND]. Hold [lock].
     */
    private fun growCwndLocked(acked: Int, saturatedOverride: Boolean? = null) {
        if (acked <= 0) return
        // do_ledbat: only open the window when the upper layer is actually pushing enough
        // data to be cwnd-limited; otherwise an idle/slow writer would inflate cwnd for free.
        // (utp_stream.cpp:3245: cwnd_saturated = bytes_in_flight + acked + mss > cwnd)
        val cwndSaturated = saturatedOverride ?: (bytesInFlight + acked + mss > cwnd)
        // leave slow-start at ssthresh, or as soon as queuing delay crosses the target.
        // On a delay-driven exit, ssthresh = cwnd/2 (do_ledbat: m_ssthres = (cwnd>>16)/2).
        if (slowStart && haveDelaySample && currentQueuingDelay > TARGET_DELAY_MICROS) {
            slowStart = false
            ssthresh = maxOf(cwnd / 2, 2 * mss)
        }
        if (!cwndSaturated) {
            // not link-limited: hold the window, but still clamp to valid bounds below.
        } else if (slowStart) {
            cwnd += acked
            if (cwnd >= ssthresh) slowStart = false
        } else {
            // LEDBAT: scale the window by how far queuing delay sits from the 100 ms target.
            // off_target > 0 (below target) grows the window; < 0 (above target) shrinks it.
            // That is how uTP backs off and yields to other traffic. ~1 MSS/RTT bound.
            val offTarget = (TARGET_DELAY_MICROS - currentQueuingDelay).toDouble()
            val windowFactor = acked.toDouble() / maxOf(cwnd, mss)
            val gain = mss.toDouble() * windowFactor * (offTarget / TARGET_DELAY_MICROS)
            cwnd = (cwnd + gain).toInt()
        }
        if (cwnd < mss) cwnd = mss   // never below one MSS
        if (cwnd > MAX_CWND) cwnd = MAX_CWND
    }

    /**
     * Fold one peer-reported delay [sample] (the `timestamp_difference` they echoed for our
     * packets) into the LEDBAT estimate. We track a rolling-minimum [baseDelay], which cancels
     * the constant offset between the two unsynchronised clocks. The current queuing delay is
     * then `sample − baseDelay`. Hold [lock].
     */
    private fun updateDelayLocked(sample: Long) {
        // Time-bucketed rolling minimum (libtorrent's delay_hist): the base delay is the
        // minimum one-way delay observed across a sliding set of ~1-minute buckets. Bucketing
        // by *time* (not sample count) keeps the window's real duration constant regardless of
        // packet rate, and rotating the buckets lets the base *rise* again to track slow clock
        // drift between the two unsynchronised endpoints. A fixed all-time minimum would stay
        // pinned to one early low sample on a drifting clock.
        val now = nowMicros()
        if (baseBucketStartMicros == 0L) baseBucketStartMicros = now
        // advance buckets for any elapsed minute(s), dropping the oldest so the base can rise
        while (now - baseBucketStartMicros >= BASE_DELAY_BUCKET_MICROS) {
            if (baseBuckets.size >= BASE_DELAY_BUCKETS) baseBuckets.removeFirst()
            baseBuckets.addLast(Long.MAX_VALUE)
            baseBucketStartMicros += BASE_DELAY_BUCKET_MICROS
        }
        if (baseBuckets.isEmpty()) baseBuckets.addLast(Long.MAX_VALUE)
        // fold this sample into the current (newest) bucket's minimum
        val last = baseBuckets.removeLast()
        baseBuckets.addLast(minOf(last, sample))
        // base delay = the minimum over all live buckets
        var minOver = Long.MAX_VALUE
        for (b in baseBuckets) if (b < minOver) minOver = b
        baseDelay = minOver
        haveBase = true
        currentQueuingDelay = (sample - baseDelay).coerceAtLeast(0)
        haveDelaySample = true
    }

    /** Test seam: drive one LEDBAT delay sample + ack through the real controller. */
    internal suspend fun feedDelayAndAckForTest(sampleMicros: Long, ackedBytes: Int) = lock.withLock {
        updateDelayLocked(sampleMicros)
        // The controller test drives the delay response directly without filling the window,
        // so force the cwnd_saturated gate open, otherwise the gate (correctly) suppresses
        // growth for an unsaturated link and the test cannot observe the delay behaviour.
        growCwndLocked(ackedBytes, saturatedOverride = true)
    }

    /** Test seam: drop straight into congestion-avoidance (skip slow-start). */
    internal suspend fun forceCongestionAvoidanceForTest() = lock.withLock { slowStart = false }

    /** Test seam: set the peer's advertised receive window directly. */
    internal suspend fun feedPeerWindowForTest(wnd: Long) =
        lock.withLock { peerWindow = wnd.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt() }

    /** Test seam: the effective send window = min(cwnd, peer's receive window). */
    internal suspend fun effectiveSendWindowForTest(): Int = lock.withLock { minOf(cwnd, peerWindow) }

    /** Timeout loss (`experienced_loss` via RTO): halve ssthresh, collapse to one MSS, re-slow-start. */
    private fun onTimeoutLossLocked() {
        ssthresh = maxOf(cwnd / 2, 2 * mss)
        cwnd = mss
        slowStart = true
    }

    /** Fast-resend loss (3 dup-ACKs / SACK): multiplicative decrease, stay in congestion-avoidance. */
    private fun onFastResendLossLocked() {
        ssthresh = maxOf(cwnd / 2, 2 * mss)
        cwnd = ssthresh
        slowStart = false
    }

    /** Current congestion window in bytes, for tests and observability. */
    public suspend fun congestionWindowBytes(): Int = lock.withLock { cwnd }

    /** The current discovered maximum payload per packet (MSS), for tests and observability. */
    public suspend fun currentMss(): Int = lock.withLock { mss }

    /** How much has arrived and was not read, and how much more waits for what comes before it. */
    internal suspend fun heldBytes(): Pair<Int, Int> = lock.withLock { inbound.size to reorderBytes }

    /**
     * Reduce the packet size by a step, as far as [MIN_MSS], when timeouts repeat: larger packets
     * may not fit the path. The first timeout counts as ordinary loss. Hold [lock].
     */
    private fun shrinkMssOnLossLocked(now: Long) {
        mtuShrinkRounds++
        if (mtuShrinkRounds < MTU_SHRINK_AFTER) return
        mss = maxOf(MIN_MSS, mss - MSS_SHRINK_STEP)
        cwnd = maxOf(cwnd, mss)
        nextMtuProbeMicros = now + mtuProbeDelay
    }

    /** A packet larger than [mss] has arrived. If that worked at once, try the next size. Hold [lock]. */
    private fun mtuProbeAnsweredLocked(probe: OutPacket) {
        if (!mtuProbeInFlight || probe.transmissions > 1) return
        mtuProbeInFlight = false
        mss = maxOf(mss, probe.probedSize)
        cwnd = maxOf(cwnd, mss)
        mtuProbeDelay = mtuProbeDelayMicros
        nextMtuProbeMicros = nowMicros()
    }

    public companion object {
        /** ACK_MASK from utp_stream.cpp: seq/ack numbers are 16-bit wrap counters. */
        public const val ACK_MASK: Int = 0xFFFF

        /** Our advertised receive window / the cwnd ceiling (bytes). */
        public const val DEFAULT_SEND_WINDOW: Int = 1024 * 1024

        /** The part of the receive window that a stream has whatever the others hold (bytes). */
        public const val GUARANTEED_WINDOW: Int = 64 * 1024

        /** The largest payload that is tried (1500 - IP/UDP/uTP, with some room for tunnels). */
        public const val DEFAULT_MAX_PAYLOAD: Int = 1400

        /**
         * Floor the discovered MSS can shrink to (`mtu_floor`): a safe payload for the
         * IPv6 minimum MTU (1280) minus IPv6+UDP+uTP overhead (40+8+20). Below this we
         * stop shrinking, since essentially every path carries at least this.
         */
        public const val MIN_MSS: Int = 1280 - 40 - 8 - 20   // = 1212

        /** Bytes the MSS drops per shrink step when repeated loss suggests over-MTU packets. */
        public const val MSS_SHRINK_STEP: Int = 64

        /** Consecutive RTO rounds before the first MSS shrink (treat the first round as plain loss). */
        public const val MTU_SHRINK_AFTER: Int = 2

        /** Initial congestion window: two MSS, the conventional slow-start start. */
        public const val INIT_CWND: Int = 2 * DEFAULT_MAX_PAYLOAD

        /** Cap on cwnd growth (bytes). The peer's advertised `wnd_size` caps it further. */
        public const val MAX_CWND: Int = DEFAULT_SEND_WINDOW

        /** LEDBAT target queuing delay: 100 ms, the BEP-29 / libtorrent `target_delay`. */
        public const val TARGET_DELAY_MICROS: Long = 100_000L

        /** Duration of one base-delay bucket (~1 minute), matching libtorrent's delay-base update. */
        public const val BASE_DELAY_BUCKET_MICROS: Long = 60_000_000L

        /** Number of live base-delay buckets kept (the rolling window the base-min spans). */
        public const val BASE_DELAY_BUCKETS: Int = 13

        /** RTO floor (`min_timeout`): 500 ms, matching libtorrent's `min_timeout`. */
        public const val DEFAULT_MIN_TIMEOUT_MICROS: Long = 500_000L

        /** Internal retransmission ticker cadence (ms). */
        public const val DEFAULT_TICK_INTERVAL_MS: Long = 100L

        /** Give up (fail the socket) after this many consecutive RTO retransmits. */
        public const val MAX_TIMEOUTS: Int = 6

        /** The most bytes [write] queues before it waits, short of one whole write more. */
        public const val SEND_BUFFER_BYTES: Int = 64 * 1024

        /** How far ahead of the first missing packet one may be and still be kept. */
        public const val MAX_REORDER_PACKETS: Int = 1024

        /** How far behind the newest an acknowledgement may be before it counts as made up. */
        public const val MAX_ACK_LAG: Int = 512

        /** How long [close] waits for the peer to take the rest and the FIN. */
        public const val CLOSE_LINGER_MS: Long = 3_000L

        /** How long the packet size stays reduced before a larger one is tried (doubles with each failure). */
        public const val DEFAULT_MTU_PROBE_DELAY_MICROS: Long = 10_000_000L
        public const val MAX_MTU_PROBE_DELAY_MICROS: Long = 600_000_000L

        /** Dup-ACK / SACKed-above threshold that triggers a fast retransmit (`dup_ack_limit`). */
        public const val DUP_ACK_LIMIT: Int = 3

        /** Max bits a SACK bitmask can carry (32 bytes × 8), per libtorrent. */
        public const val SACK_MAX_BITS: Int = 256

        /** Cap the exponential backoff shift so the timeout can't run away. */
        public const val MAX_BACKOFF_SHIFT: Int = 5

        /** Absolute ceiling on a single RTO interval (60 s). */
        public const val MAX_TIMEOUT_MICROS: Long = 60_000_000L
    }
}

/**
 * `compare_less_wrap(lhs, rhs, ACK_MASK)` from `utp_stream.cpp`: true iff [lhs] is
 * "less than" [rhs] in 16-bit sequence space, treating the shorter walking direction
 * as the ordering. The exact C++ logic:
 * ```
 * dist_down = (lhs - rhs) & mask;
 * dist_up   = (rhs - lhs) & mask;
 * return dist_up < dist_down;
 * ```
 */
internal fun seqLessWrap(lhs: Int, rhs: Int, mask: Int = UtpStream.ACK_MASK): Boolean {
    val distDown = (lhs - rhs) and mask
    val distUp = (rhs - lhs) and mask
    return distUp < distDown
}

/**
 * A deterministic microsecond source for tests. Each call returns the previous value
 * plus one. It is not a wall clock and it is not a monotonic clock.
 *
 * Do not use this in production. [UtpStream] stamps every outgoing packet with this
 * value. The peer subtracts that stamp from its own clock and echoes the difference
 * back. [UtpStream] feeds the echoed difference into its queuing-delay estimate.
 * LEDBAT then scales the congestion window by the distance between that estimate and
 * [UtpStream.TARGET_DELAY_MICROS]. A counter makes the estimate meaningless, so the
 * window stops tracking real congestion.
 *
 * Production streams must inject [MonotonicMicros].
 */
internal class MicrosCounter(start: Long = 0L) : () -> Long {
    private var n = start
    override fun invoke(): Long = n++
}

/**
 * A real monotonic microsecond clock. Use this for every production [UtpStream].
 *
 * RTT samples and the RTO timer then measure elapsed time rather than a call count.
 * The timestamps peers read for one-way delay also become meaningful, which is what
 * LEDBAT needs to size the congestion window. Built on
 * [kotlin.time.TimeSource.Monotonic], which every Kotlin Multiplatform target
 * provides.
 */
internal class MonotonicMicros : () -> Long {
    private val start = kotlin.time.TimeSource.Monotonic.markNow()
    override fun invoke(): Long = start.elapsedNow().inWholeMicroseconds
}

/** Raised by [UtpStream.readExactly] when the peer closes the stream early. */
internal class UtpEofException(message: String) : KiteTorrentException(message)

/** Raised when the peer sends ST_RESET. */
internal class UtpResetException(message: String) : KiteTorrentException(message)
