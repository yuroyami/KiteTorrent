package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.dht.FakeNetwork
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** The other end of one uTP connection, written out by hand. It answers nothing by itself. */
internal class UtpPeer(
    val host: FakeNetwork.Host,
    private val to: String,
    private val toPort: Int = FakeNetwork.PORT,
    /** The connection id that our SYN names, and that the stream sends to. */
    val connectionId: Int = 100,
    var seq: Int = 1,
) {
    /** The number that the stream will give to its next packet, once [open] has learned it. */
    var theirNext = 0

    suspend fun send(
        type: UtpType,
        seq: Int = this.seq,
        ack: Int = theirNext - 1,
        payload: ByteArray = ByteArray(0),
        window: Long = 1_000_000,
        id: Int = if (type == UtpType.ST_SYN) connectionId else connectionId + 1,
        sack: ByteArray? = null,
    ) {
        val header = UtpHeader(type, connectionId = id, timestampMicros = 0, timestampDiffMicros = 0, wndSize = window, seqNr = seq and 0xffff, ackNr = ack and 0xffff)
        host.send(buildUtpPacket(header, payload, sack), to, toPort)
    }

    suspend fun data(payload: ByteArray, seq: Int = this.seq) = send(UtpType.ST_DATA, seq, payload = payload)

    /** Connect, and leave [seq] at the number of our first data packet. */
    suspend fun open() {
        send(UtpType.ST_SYN)
        theirNext = next { it.header.type == UtpType.ST_STATE }.header.seqNr
        seq = (seq + 1) and 0xffff
        send(UtpType.ST_STATE)
    }

    /** The next packet from the stream that passes [filter]. */
    suspend fun next(filter: (UtpPacket) -> Boolean = { true }): UtpPacket = withTimeout(10_000) {
        var packet: UtpPacket
        do packet = parseUtpPacket(host.receive().data)!! while (!filter(packet))
        packet
    }

    suspend fun nextAck(ack: Int): UtpPacket = next { it.header.ackNr == ack and 0xffff && it.header.type == UtpType.ST_STATE }

    /** Whether nothing more arrives for a while. */
    suspend fun hearsNothing(filter: (UtpPacket) -> Boolean = { true }): Boolean = withTimeoutOrNull(300) {
        while (!filter(parseUtpPacket(host.receive().data)!!)) { /* not that one */ }
    } == null
}
