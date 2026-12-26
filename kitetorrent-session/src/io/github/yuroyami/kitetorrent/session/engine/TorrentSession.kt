// Derived from libtorrent 2.0.12: src/request_blocks.cpp, src/torrent.cpp
// Copyright (c) 2003-2022, Arvid Norberg
// Copyright (c) 2003, Daniel Wallin
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2008, Andrew Resch
// Copyright (c) 2015, Mikhail Titov
// Copyright (c) 2015-2020, Steven Siloti
// Copyright (c) 2016-2020, Alden Torres
// Copyright (c) 2016-2017, Andrei Kurushin
// Copyright (c) 2016, Jonathan McDougall
// Copyright (c) 2016-2018, Pavel Pimenov
// Copyright (c) 2017, 2020, AllSeeingEyeTolledEweSew
// Copyright (c) 2017, Falcosc
// Copyright (c) 2018, Fernando Rodriguez
// Copyright (c) 2020, Paul-Louis Ageneau
// Copyright (c) 2021, AdvenT
// Copyright (c) 2021, Denis Kuzmenok
// Copyright (c) 2021, Joris CARRIER
// Copyright (c) 2024, Elyas EL IDRISSI
// Copyright (c) 2025, Vladimir Golovnev (glassez)
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.AlertTorrentState
import io.github.yuroyami.kitetorrent.alert.FastresumeRejectedAlert
import io.github.yuroyami.kitetorrent.alert.FileCompletedAlert
import io.github.yuroyami.kitetorrent.alert.FileErrorAlert
import io.github.yuroyami.kitetorrent.alert.FileRenameFailedAlert
import io.github.yuroyami.kitetorrent.alert.FileRenamedAlert
import io.github.yuroyami.kitetorrent.alert.HashFailedAlert
import io.github.yuroyami.kitetorrent.alert.PeerBanAlert
import io.github.yuroyami.kitetorrent.alert.PeerBlockReason
import io.github.yuroyami.kitetorrent.alert.PeerBlockedAlert
import io.github.yuroyami.kitetorrent.alert.PeerConnectAlert
import io.github.yuroyami.kitetorrent.alert.PeerConnectDirection
import io.github.yuroyami.kitetorrent.alert.PeerConnectFailedAlert
import io.github.yuroyami.kitetorrent.alert.PeerDisconnectedAlert
import io.github.yuroyami.kitetorrent.alert.PeerErrorAlert
import io.github.yuroyami.kitetorrent.alert.PeerSnubbedAlert
import io.github.yuroyami.kitetorrent.alert.PeerUnsnubbedAlert
import io.github.yuroyami.kitetorrent.alert.PieceFinishedAlert
import io.github.yuroyami.kitetorrent.alert.ProtocolVersion
import io.github.yuroyami.kitetorrent.alert.StateChangedAlert
import io.github.yuroyami.kitetorrent.alert.StorageMovedAlert
import io.github.yuroyami.kitetorrent.alert.StorageMovedFailedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentCheckedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentErrorAlert
import io.github.yuroyami.kitetorrent.alert.TorrentFinishedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentPausedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentRemovedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentResumedAlert
import io.github.yuroyami.kitetorrent.alert.TrackerAnnounceAlert
import io.github.yuroyami.kitetorrent.alert.TrackerErrorAlert
import io.github.yuroyami.kitetorrent.alert.TrackerEvent
import io.github.yuroyami.kitetorrent.alert.TrackerReplyAlert
import io.github.yuroyami.kitetorrent.alert.TrackerWarningAlert
import io.github.yuroyami.kitetorrent.alert.UrlSeedAlert
import io.github.yuroyami.kitetorrent.alert.redactUrls
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.extensions.UtPex
import io.github.yuroyami.kitetorrent.generatePeerId
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.peer.IpFilter
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.peer.identifyClient
import io.github.yuroyami.kitetorrent.picker.DownloadPriority
import io.github.yuroyami.kitetorrent.picker.PieceBlock
import io.github.yuroyami.kitetorrent.picker.PiecePicker
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.protocol.PeerWireException
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.MissingDataException
import io.github.yuroyami.kitetorrent.session.disk.StorageCollisionException
import io.github.yuroyami.kitetorrent.session.net.BlockedDestinationException
import io.github.yuroyami.kitetorrent.session.net.Destinations
import io.github.yuroyami.kitetorrent.session.net.HttpFetcher
import io.github.yuroyami.kitetorrent.session.net.HttpUrl
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.OutboundBlockedException
import io.github.yuroyami.kitetorrent.session.net.TcpConnection
import io.github.yuroyami.kitetorrent.session.net.Traffic
import io.github.yuroyami.kitetorrent.session.net.UdpSocket
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.UtpStream
import io.github.yuroyami.kitetorrent.session.net.addressBytes
import io.github.yuroyami.kitetorrent.session.net.addressLiteral
import io.github.yuroyami.kitetorrent.session.net.blocks
import io.github.yuroyami.kitetorrent.session.net.canonicalAddress
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.net.hostGroup
import io.github.yuroyami.kitetorrent.session.net.hostOf
import io.github.yuroyami.kitetorrent.session.net.openUdp
import io.github.yuroyami.kitetorrent.session.net.parseUdpTrackerUrl
import io.github.yuroyami.kitetorrent.session.net.resolveChecked
import io.github.yuroyami.kitetorrent.session.net.udpTrackerPath
import io.github.yuroyami.kitetorrent.session.net.urlRules
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.Mse
import io.github.yuroyami.kitetorrent.session.peer.PeerConnection
import io.github.yuroyami.kitetorrent.session.peer.ProtocolException
import io.github.yuroyami.kitetorrent.session.peer.WebSeed
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import io.github.yuroyami.kitetorrent.session.peer.upgradeHash
import io.github.yuroyami.kitetorrent.session.signal
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceEntry
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceRequest
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceResponse
import io.github.yuroyami.kitetorrent.session.tracker.HttpTracker
import io.github.yuroyami.kitetorrent.session.tracker.TrackerBackoff
import io.github.yuroyami.kitetorrent.session.tracker.TrackerFailure
import io.github.yuroyami.kitetorrent.session.tracker.TrackerKey
import io.github.yuroyami.kitetorrent.session.tracker.UdpTracker
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.EncPolicy
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.stat.Stat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import io.github.yuroyami.kitetorrent.torrent.resume.TorrentHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What a [TorrentSession] gets from the engine that runs it. */
internal data class EngineLinks(
    /** Makes the requests to web seeds. Without it they are not used. */
    val fetcher: HttpFetcher? = null,
    /** The TCP port that others can reach us on, which a port mapping can change. */
    val advertisedPort: (() -> Int)? = null,
    /** The UDP port of the DHT node, or 0 when there is none. */
    val dhtPort: () -> Int = { 0 },
    /**
     * Tells the DHT about nodes, given as host and port, looks for peers there and announces. Called
     * whenever the torrent becomes active.
     */
    val searchDht: suspend (List<HostPort>) -> Unit = {},
    /** It may be somebody else's turn to run now. */
    val queueChanged: () -> Unit = {},
    /** Gets every alert of the torrent. This and the two below are for the engine alone, and must not throw or wait. */
    val onAlert: (Alert) -> Unit = {},
    /** Gets every new state, before any observer does. */
    val onState: (TorrentState) -> Unit = {},
    /** Gets the address of a DHT node that a peer runs. */
    val onDhtPort: (host: String, port: Int) -> Unit = { _, _ -> },
    /** Gets our public address, as the tracker at `host` sees it. */
    val onExternalAddress: (address: ByteArray, host: String) -> Unit = { _, _ -> },
    /** The announce key for this torrent, or 0 to make one up. */
    val trackerKey: Int = 0,
    /** One permit for each connection that is being set up, over all torrents. */
    val halfOpen: HalfOpen = HalfOpen(),
    /** The one that the engine uses now. */
    val ipFilter: () -> IpFilter? = { null },
    /** Where to count what goes wrong. */
    val failures: FailureLog = FailureLog(),
) {
    companion object {
        /** How many connections may be on their way at a time, from the first packet to the end of the handshakes. */
        internal const val MAX_HALF_OPEN = 64
    }
}

/** The lifecycle state of a torrent. A small port of libtorrent's `torrent_status::state_t`. */
public enum class TorrentState {
    CHECKING,
    DOWNLOADING,

    /** Everything that is wanted is here, but some files are not wanted. What is here is uploaded. */
    FINISHED,

    /** All of the torrent is here, and it is only uploaded. */
    SEEDING,
    PAUSED,

    /** It has ended for good, and its storage is closed. */
    CLOSED;

    /**
     * What alerts call this state, or null for [PAUSED] and [CLOSED], which are not states there.
     * [of] is the way back.
     */
    public fun toAlertState(): AlertTorrentState? = when (this) {
        CHECKING -> AlertTorrentState.CHECKING_FILES
        DOWNLOADING -> AlertTorrentState.DOWNLOADING
        FINISHED -> AlertTorrentState.FINISHED
        SEEDING -> AlertTorrentState.SEEDING
        PAUSED, CLOSED -> null
    }

    public companion object {
        /** The state that [state] of an alert belongs to. There are more of them than here. */
        public fun of(state: AlertTorrentState): TorrentState = when (state) {
            AlertTorrentState.CHECKING_QUEUED,
            AlertTorrentState.CHECKING_FILES,
            AlertTorrentState.CHECKING_RESUME_DATA,
            AlertTorrentState.ALLOCATING -> CHECKING
            AlertTorrentState.DOWNLOADING_METADATA,
            AlertTorrentState.DOWNLOADING -> DOWNLOADING
            AlertTorrentState.FINISHED -> FINISHED
            AlertTorrentState.SEEDING -> SEEDING
        }
    }
}

/**
 * The download/upload engine for a single torrent. It is the live counterpart of
 * libtorrent's `torrent` (torrent.cpp). It wires the pure-core pieces on coroutines:
 * announce → collect peers → run a `PeerConnection` per peer → a [PiecePicker]-driven
 * request pipeline → write blocks to [DiskIo] → verify completed pieces → broadcast
 * `have` → and serve blocks back to peers we've unchoked.
 *
 * Tunables come from the ported [SettingsPack] (the libtorrent defaults), exactly the
 * knobs `torrent`/`peer_connection` read from `m_settings`:
 * `request_timeout`, `piece_timeout`, `request_queue_time`, `max_out_request_queue`,
 * `initial_picker_threshold`, `strict_end_game_mode`, `unchoke_interval`,
 * `optimistic_unchoke_interval`, `unchoke_slots_limit`.
 *
 * The request scheduler is a faithful port of `request_blocks.cpp` + the relevant
 * `peer_connection` machinery:
 *
 *  - **Dynamic request queue** (`update_desired_queue_size`): each peer's pipeline
 *    depth is `request_queue_time × download-rate / block-size`, clamped to
 *    `[2, max_out_request_queue]`. Slow start grows the depth by one per block until
 *    the rate stops climbing. Snubbed or end-game peers drop to 1.
 *  - **True end-game** (`request_a_block`): when the swarm has no free block left for
 *    a peer with an empty queue, the engine re-requests *one* block already asked of
 *    another peer (gated by `strict_end_game_mode`). The first copy to arrive is kept,
 *    and every other holder gets a `cancel` (`torrent::cancel_block`).
 *  - **Snubbing** (`snub_peer`): the engine snubs a peer that has outstanding requests
 *    but sends no payload for `piece_timeout`. A snubbed peer gets queue depth 1 and
 *    *reverse* picking, so it converges on common pieces instead of keeping rare pieces
 *    unavailable. The engine also cancels its newest request when that request blocks a
 *    piece from completing. A replacement is requested first, so the picker cannot hand
 *    the same block back.
 *  - **Choking**: a periodic `Choker` round (`unchoke_interval`) limits uploads to
 *    the fastest peers + one rotating optimistic slot. Choked peers are not served.
 *  - **Rate limiting**: payload moves through the engine's `RateLimiter`, which is the
 *    live [io.github.yuroyami.kitetorrent.bandwidth.BandwidthManager] wiring. Uploads
 *    acquire quota before the send. Downloads acquire it after the receive, and a peer is asked
 *    for more only as earlier blocks get their quota, so the limit holds for the network too.
 *  - **µTP**: with a [UtpSocketManager] attached, outgoing connections try uTP
 *    first and fall back to TCP (`outgoing_utp` + `outgoing_tcp`).
 *  - **Verified resume**, **state machine**, **pause/resume**, **priorities** and
 *    **[options]** as before.
 *
 * ## Lifetime
 *
 * Everything that a torrent runs belongs to it. While it is not paused there is one group of
 * coroutines for its connections, announces, web seeds and tick, and [pause] and [close] end that
 * group and wait for it before they touch the disk. So nothing of it can happen afterwards. The
 * torrent as a whole is a child of the scope it was given: cancelling that ends it as well, and
 * [close] does so properly, with a goodbye to the trackers. Either way its `disk` is closed. After
 * that the torrent never does anything again. Its last numbers can still be read, and whatever would
 * change it throws a [TorrentRemovedException].
 *
 * ## Shared state
 *
 * All functions can be called from any thread. Every piece of state has one owner:
 *
 *  - `lock` guards the picker, the pieces we have, the peer set and all that belongs to a peer.
 *    Sends happen outside of it. What is read without it is volatile, and written under it.
 *  - `transitions` is held while the torrent starts, pauses, resumes or closes, and may be held for
 *    long. Flags such as `paused` change only under it.
 *  - `treeLock` guards the hashes of a v2 torrent, and `announcing` what we know of the trackers.
 *  - `publishing` is held while [state] changes and is told to the observers. So they hear of the
 *    changes in their order.
 *
 * They are taken in this order: `transitions`, `priorityChanges`, then any one of the others, but
 * `treeLock` can also be taken while `lock` is held.
 *
 * What an observer gets is a value or a copy, and it gets it after the change is complete. It runs in
 * its own coroutine, so it can call whatever it likes on the torrent, and nothing here waits for it.
 */
public class TorrentSession internal constructor(
    public val torrent: TorrentInfo,
    internal val disk: DiskIo,
    private val network: NetworkRuntime,
    scope: CoroutineScope,
    peerId: PeerId = generatePeerId(),
    public val listenPort: Int = 6881,
    private val httpTracker: HttpTracker? = null,
    private val defaultMaxPeers: Int = 50,
    private val tickIntervalMs: Long = 1000,
    private val settings: SettingsPack = SettingsPack(),
    private val utp: UtpSocketManager? = null,
    private val limiter: RateLimiter? = null,
    private val torrentBandwidth: TorrentBandwidth = TorrentBandwidth(),
    private val connections: ConnectionBudget? = null,
    /**
     * Fast-resume state from a previous run ([saveResumeData] / `ResumeData.read`). When
     * present, [start] adopts the saved piece bitfield and partial-block progress instead
     * of running a full [recheck], for all files that did not change since then. This is the libtorrent fast-resume path
     * (`torrent::on_resume_data`).
     */
    private val resumeData: ResumeSnapshot? = null,
    /** How much of [resumeData] to believe. */
    private val resumeCheck: ResumeCheck = ResumeCheck.CHANGED_FILES,
    /** Optional IP blocklist consulted before every outbound dial (`apply_ip_filter`). */
    private val ipFilter: IpFilter? = null,
) {
    /** The parent of all that this torrent runs, and with [close] the end of it. */
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + job)

    /** What runs while the torrent is not paused. Only a holder of `transitions` replaces it. */
    @Volatile
    private var activity: CoroutineScope? = null

    /** Who we are to peers and trackers. It changes when the engine becomes anonymous. */
    @Volatile
    public var peerId: PeerId = peerId
        private set

    private val optionsNow = MutableStateFlow(resumeData?.options ?: TorrentRuntimeOptions())

    /** What is in force now of all that can be changed at any time. [updateOptions] changes it. */
    public val options: TorrentRuntimeOptions get() = optionsNow.value

    private val maxPeers: Int get() = options.maxConnections ?: defaultMaxPeers

    /** The most peers to upload to at a time, with the one that is only given a try. Negative means no limit. */
    private val uploadSlots: Int get() = options.maxUploads ?: settings.getInt(IntSetting.UNCHOKE_SLOTS_LIMIT)

    /** Which torrent this is. It stays the same when the torrent is closed, and alerts have it too. */
    public val id: TorrentId = torrent.id

    // the 20-byte wire info-hash: v1 when present, else the truncated v2 hash (BEP-52)
    private val infoHash: Sha1Hash = torrent.wireInfoHash()

    /** What the engine around this torrent provides. The engine sets it before [start]. */
    @Volatile
    internal var links: EngineLinks = EngineLinks()

    /**
     * May peers come from anywhere but the trackers? BEP 27 says no for a private torrent, and
     * that rules out telling a peer that we take part in the DHT or in peer exchange.
     */
    private val openDiscovery: Boolean = !torrent.isPrivate

    /** Whether to look for peers in the DHT, and to be found there. */
    internal val usesDht: Boolean get() = openDiscovery && options.useDht
    private val usesPex: Boolean get() = openDiscovery && options.usePeerExchange
    private val numPieces = torrent.numPieces
    private val blockSize = BLOCK_SIZE

    private val picker = PiecePicker(numPieces, blocksPerPiece = (torrent.pieceLength + blockSize - 1) / blockSize)
    private val pickRandom = Random.Default

    // settings_pack knobs (seconds-valued ones converted to ticks)
    private val maxOutRequestQueue = settings.getInt(IntSetting.MAX_OUT_REQUEST_QUEUE).coerceAtLeast(1)
    private val maxInRequestQueue = settings.getInt(IntSetting.MAX_ALLOWED_IN_REQUEST_QUEUE)
    private val requestQueueTimeSecs = settings.getInt(IntSetting.REQUEST_QUEUE_TIME)
    private val initialPickerThreshold = settings.getInt(IntSetting.INITIAL_PICKER_THRESHOLD)
    private val minReconnectSecs = settings.getInt(IntSetting.MIN_RECONNECT_TIME).coerceAtLeast(1)
    private val maxFailCount = settings.getInt(IntSetting.MAX_FAILCOUNT)
    private val strictEndgame = settings.getBool(BoolSetting.STRICT_END_GAME_MODE)
    private val requestTimeoutTicks = secondsToTicks(settings.getInt(IntSetting.REQUEST_TIMEOUT))
    private val pieceTimeoutTicks = secondsToTicks(settings.getInt(IntSetting.PIECE_TIMEOUT))
    private val allowsManyPerHost = settings.getBool(BoolSetting.ALLOW_MULTIPLE_CONNECTIONS_PER_IP)
    private val unwantedOfferTicks = secondsToTicks(10) // as in libtorrent
    private val inactivityTicks = secondsToTicks(settings.getInt(IntSetting.INACTIVITY_TIMEOUT))
    private val maxSoloTicks = 2 * requestTimeoutTicks
    private val chokeRoundEveryTicks = secondsToTicks(settings.getInt(IntSetting.UNCHOKE_INTERVAL))
    private val pexIntervalTicks = secondsToTicks(PEX_INTERVAL_SECONDS)
    private val closeUnusedTicks = secondsToTicks(CLOSE_UNUSED_SECONDS)
    private val peerTimeoutMs = settings.getInt(IntSetting.PEER_TIMEOUT).coerceAtLeast(1) * 1000L
    private val connectTimeoutMs = settings.getInt(IntSetting.PEER_CONNECT_TIMEOUT).coerceAtLeast(1) * 1000L
    private val handshakeTimeoutMs = settings.getInt(IntSetting.HANDSHAKE_TIMEOUT).coerceAtLeast(1) * 1000L
    private val outEncPolicy get() = settings.getInt(IntSetting.OUT_ENC_POLICY) // MSE: forced/enabled/disabled
    private val allowedEncLevel get() = settings.getInt(IntSetting.ALLOWED_ENC_LEVEL)
    private val maxSuggestPieces = settings.getInt(IntSetting.MAX_SUGGEST_PIECES)
    private val optimisticEveryRounds = maxOf(
        1,
        settings.getInt(IntSetting.OPTIMISTIC_UNCHOKE_INTERVAL) / maxOf(1, settings.getInt(IntSetting.UNCHOKE_INTERVAL)),
    )

    /** The pieces we have. It is replaced under `lock` and never changed, so anyone may read it. */
    @Volatile
    private var verified = Bitfield(numPieces)

    /** The pieces we have verified on disk. This is a copy, which does not change any more. */
    public val have: Bitfield get() = verified.copy()

    private val lock = Mutex()
    private val treeLock = Mutex()
    private val publishing = Mutex()
    private val peers = LinkedHashMap<PeerConnection, PeerContext>()

    /** One change of [filePriorities] at a time, because the disk has to follow. It comes before `lock`. */
    private val priorityChanges = Mutex()

    /** Per-file download priorities (0 = don't download, 4 = normal, up to 7). */
    private val filePriorities = IntArray(torrent.numFiles) { DEFAULT_PRIORITY }

    @Volatile
    private var uploadedBytes = 0L

    @Volatile
    private var downloadedBytes = 0L

    /** What [uploadedBytes] and [downloadedBytes] were when we last began with the trackers. They count from there. */
    @Volatile
    private var uploadedBefore = 0L

    @Volatile
    private var downloadedBefore = 0L

    /**
     * Endpoints that came up already, so that repeated gossip is skipped. Other peers choose what
     * goes in here, so it forgets the oldest ones beyond [MAX_REMEMBERED_ENDPOINTS].
     */
    private val attemptedEndpoints = LinkedHashSet<HostPort>()

    /** [gossip] is the peer that named it, if one did. */
    private class Dial(val peer: HostPort, val discovered: Boolean, val gossip: PeerConnection? = null) {
        /** The application asks for it again, so it does not wait any longer. */
        val now = Channel<Unit>(Channel.CONFLATED)

        /** When the last connection was through with its handshake, in seconds. Null if it never was. */
        @Volatile
        var settledAt: Long? = null

        /** The transport that it answered on last, or null if we do not know. */
        @Volatile
        var worked: String? = null

        /** We have called it before, and it did not work out. */
        @Volatile
        var isRetry = false

        /** We may not call it, so there is no point in trying again. */
        @Volatile
        var isBlocked = false
    }

    /**
     * Peers to connect to as soon as there is room. When there are too many, the oldest are dropped.
     * One of them is either in here or in [called], so a pause at any moment loses none.
     */
    private val waiting = MutableStateFlow<List<Dial>>(emptyList())

    /** The ones that a connection is being made to right now. */
    private val dialing = HashSet<HostPort>()

    /** The ones that we called, from then on until they are gone. After a pause they are called again. */
    private val called = LinkedHashMap<HostPort, Dial>()

    /** The ones we left because we had all that we want. When that changes, they are called again. */
    private val spare = LinkedHashMap<HostPort, Dial>()

    /** Tells the dispatcher of [waiting] that there may be room again. */
    private val roomSignal = Channel<Unit>(Channel.CONFLATED)

    /**
     * The trackers by tier (BEP 12), in the order in which they are tried. The one that answered
     * last is at the front of its tier. Only a holder of `announcing` replaces this.
     */
    @Volatile
    private var tiers: List<List<AnnounceEntry>> =
        torrent.announceTiers.mapIndexed { tier, urls -> urls.distinct().map { AnnounceEntry(it, tier) } }

    private val transitions = Mutex()
    private var started = false

    @Volatile
    private var closed = false

    /** [closed], and everything has been put away. */
    @Volatile
    private var ended = false

    /** [checkFiles] is running. A paused torrent can be checked too. */
    @Volatile
    private var checking = false

    /** Whether we know which pieces are on disk. Until then nobody is told about any. */
    @Volatile
    private var checked = false

    /** Look at every piece in the next check, and not only at those the disk layer may have. */
    private var checkAll = false

    /** Set by resume data: only these pieces need a look, because the rest is known. */
    private var unchecked: List<Int>? = null

    /** Pieces that resume data says we have, but in files that changed. They are hashed before anybody hears of them. */
    private var claimed: List<Int> = emptyList()

    /**
     * Pieces that the storage wrote after the resume data was saved. So they may be there although the data
     * does not know it, or be half of something else. They are looked at first.
     */
    private var writtenSince: Set<Int> = emptySet()

    /** The files that [claimed] is about. */
    private var changedFiles = BooleanArray(torrent.numFiles)

    /** It is paused because of the engine's `active_limit`, and not because someone asked for it. */
    @Volatile
    internal var isQueued = false
        private set

    /** Held for one round of announces at a time. */
    private val announcing = Mutex()

    @Volatile
    private var announceJob: Job? = null

    /** The BEP 7 `key`, which lets a tracker recognise us at another address. */
    @Volatile
    private var trackerKey = 0

    /** Monotonic seconds since session construction, the clock the announce scheduler uses. */
    private val monotonicStart = kotlin.time.TimeSource.Monotonic.markNow()
    private fun nowSecs(): Long = monotonicStart.elapsedNow().inWholeSeconds
    private fun nowMs(): Long = monotonicStart.elapsedNow().inWholeMilliseconds

    /** The download finished and the trackers have to hear about it. Each entry knows whether it has. */
    @Volatile
    private var completedOwed = false

    /** A `completed` event was delivered, in this run or before it. */
    @Volatile
    private var completeSent = false

    private var tickCounter = 0
    private var chokeRoundCounter = 0
    private var currentOptimistic: PeerContext? = null

    @Volatile
    private var paused = resumeData?.isPaused == true

    /**
     * Why the torrent stopped itself: its storage failed, for example because the disk is full
     * or gone. The torrent is paused when this is set, and [resume] clears it and tries again.
     */
    @Volatile
    public var storageError: String? = null
        private set

    /** Pieces that were downloaded and then not found on disk. Losing one twice is a storage error. */
    private val lostPieces = HashSet<Int>()

    /**
     * Which host each block of an unverified piece came from: piece, then block, then host.
     * The host and not the connection, because hanging up must not wash off the blame.
     */
    private val pieceContributors = HashMap<Int, HashMap<Int, String>>()

    /**
     * The blocks of pieces that failed their hash, one list for each time: who sent which bytes. Once the
     * piece is right, the difference shows who sent a wrong block, as in libtorrent's `smart_ban`.
     */
    private val suspectBlocks = HashMap<Int, MutableList<List<SuspectBlock>>>()

    private class SuspectBlock(val index: Int, val hash: Sha1Hash, val host: String)

    /**
     * Pieces that failed with blocks of several hosts in them, and who downloads each one now, or
     * null for nobody yet. One source alone gets such a piece the next time, so that one bad peer
     * cannot spoil it again and again, and if it does fail there is no doubt about whose fault it is.
     */
    private val soloPieces = HashMap<Int, Any?>()

    /** Failed pieces each host sent a block of. It lasts as long as the session. */
    private val hashFails = HashMap<String, Int>()

    /** Hosts that sent too much corrupt data. No connection to or from them is made. */
    private val bannedHosts = LinkedHashSet<String>()

    /** What the torrent has been through in earlier runs, and in this one up to now. Guarded by `lock`. */
    private val past = TorrentPast()

    /** The addresses of web seeds. They are read when the torrent becomes active. */
    @Volatile
    private var webSeeds: List<String> = torrent.webSeeds

    /** DHT nodes to begin with, as the torrent or an earlier run knows them. */
    @Volatile
    private var dhtNodes: List<HostPort> = torrent.dhtNodes

    /** What the application calls the torrent and where it has put it. We only keep these for it. */
    @Volatile
    private var labels: Pair<String, String> = torrent.name to ""
    private var hasMoved = false

    private val stateNow = MutableStateFlow(if (paused) TorrentState.PAUSED else TorrentState.CHECKING)

    /** Current lifecycle state. */
    public val state: TorrentState get() = stateNow.value

    /** [state] as a flow. [TorrentState.CLOSED] is the last one. */
    public val states: StateFlow<TorrentState> = stateNow.asStateFlow()

    private val hub = TorrentEvents()

    /**
     * What happens to the torrent, for any number of observers. Each one that collects this gets
     * everything from the moment it begins to collect, until it stops or the torrent is closed. To miss
     * nothing between two calls of yours, use [observe].
     *
     * Changes of [state] come in the order in which they happen, and so does everything about one piece.
     * The torrent never waits for an observer. One that is slower than the torrent for long loses the
     * oldest events, and gets a [TorrentEvent.Missed] in their place.
     */
    public val events: Flow<TorrentEvent> = flow { observe().use { emitAll(it.events) } }

    /**
     * Begin to observe the torrent at this moment. The result has room for [capacity] events that you have
     * not taken yet. Close it when you do not need it any more. See [events].
     *
     * If you ask for [state] after this, you miss no change, but the first event can be about the state that
     * you have already seen.
     */
    public fun observe(capacity: Int = DEFAULT_EVENT_BUFFER): TorrentObserver = hub.observe(capacity)

    /** True when this torrent carries v2 metadata (advertised on the wire, BEP-52 upgrade bit). */
    private val hasV2: Boolean = torrent.infoHashV2 != null

    /** The v2 hashes, or null if this is not a v2 torrent. Hold `treeLock`. */
    private val roots: PieceRoots? = if (hasV2) PieceRoots(torrent) else null

    /**
     * The pieces that can be checked, or null if that is all of them. After a v2 magnet link we have to
     * ask peers for the hashes first, and until then nothing is downloaded that could be wrong.
     * It is replaced and never changed.
     */
    @Volatile
    private var checkable: Bitfield? = null

    init {
        resumeData?.let { requireOurs(torrent, it) }
        resumeData?.let(::adoptPolicyLocked)
        applyRateLimits()
        updateCheckable()
        for (piece in if (torrent.storage.piecesEndWithFiles) 0 until numPieces else numPieces - 1 until numPieces) {
            picker.setBlocksInPiece(piece, (torrent.storage.pieceSize(piece) + blockSize - 1) / blockSize)
        }
        // The storage hears of them at the start.
        resumeData?.let(::adoptPrioritiesLocked)
        // The scope may be cancelled without a word to us, and the disk has to be closed even so.
        work.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                nonCancellable { transitions.withLock { endLocked(RemoveTorrentOptions(tellTrackers = false)) } }
            }
        }
    }

    /** Hold `treeLock`. A v1 hash is there for every piece, so those of v2 are only needed without them. */
    private fun updateCheckable() {
        checkable = if (torrent.isV1) null else roots?.checkable()
    }

    /**
     * For each file one of its pieces that was not here when we last looked. While that is so, there is no need
     * to look at the others. Hold `lock`.
     */
    private val gapInFile = IntArray(torrent.numFiles) { torrent.storage.pieceRangeForFile(it).first }

    /** The files that [piece], which has just come, was the last one of. Hold `lock`. */
    private fun filesCompletedByLocked(piece: Int): List<Int> {
        val files = torrent.storage.files
        val end = (piece + 1L) * torrent.pieceLength
        val completed = ArrayList<Int>()
        for (index in torrent.storage.fileForPiece(piece) until files.size) {
            if (files[index].offset >= end) break
            if (files[index].isPadFile || files[index].size == 0L) continue
            if (!picker.havePiece(gapInFile[index])) continue
            val pieces = torrent.storage.pieceRangeForFile(index)
            // The pieces before the gap were here the last time. They are looked at only in the end, since they can be lost.
            val gap = (gapInFile[index]..pieces.last).firstOrNull { !picker.havePiece(it) } ?: pieces.firstOrNull { !picker.havePiece(it) }
            if (gap == null) completed += index else gapInFile[index] = gap
        }
        return completed
    }

    private fun secondsToTicks(seconds: Int): Int =
        maxOf(1, (seconds * 1000L / tickIntervalMs).toInt())

    // --- progress ----------------------------------------------------------------

    public val bytesDownloaded: Long get() = downloadedBytes
    public val bytesUploaded: Long get() = uploadedBytes
    public suspend fun numHave(): Int = lock.withLock { picker.numHave() }

    /** Whether every piece is here, whether it is wanted or not. */
    public suspend fun isSeeding(): Boolean = lock.withLock { picker.isSeeding() }

    /** Whether every piece that is wanted is here. If all files are wanted, it is the same as [isSeeding]. */
    public suspend fun isFinished(): Boolean = lock.withLock { picker.isFinished() }

    /** The share of the wanted pieces that is here, from 0 to 1. It is 1 exactly when [isFinished] is true. */
    public suspend fun progress(): Float = lock.withLock {
        if (picker.isFinished()) 1f
        else minOf(ALMOST_ONE, (picker.numWant() - picker.numWantLeft()).toFloat() / picker.numWant())
    }
    public suspend fun numPeers(): Int = lock.withLock { peers.size }

    /** The peers that are connected now, in no particular order. */
    public suspend fun peers(): List<PeerInfo> = lock.withLock {
        peers.values.filter { !it.leaving }.map { ctx ->
            val state = ctx.pc.state
            PeerInfo(
                endpoint = endpointLabel(ctx),
                client = ctx.client ?: ctx.pc.remotePeerId?.let(::identifyClient).orEmpty(),
                socketType = ctx.transport,
                direction = if (ctx.reachable != null) PeerConnectDirection.OUT else PeerConnectDirection.IN,
                isEncrypted = ctx.pc.isEncrypted,
                progress = if (state.theirSeed) 1f else minOf(ALMOST_ONE, state.theirPieceCount.toFloat() / numPieces),
                downloadRate = ctx.stat.downloadPayloadRate(),
                uploadRate = ctx.stat.uploadPayloadRate(),
                downloaded = ctx.stat.totalPayloadDownload(),
                uploaded = ctx.stat.totalPayloadUpload(),
                isInteresting = state.amInterested,
                isInterested = state.theirInterested,
                isChoked = ctx.amChoking,
                isChoking = state.theirChoking,
                isSnubbed = ctx.snubbed,
            )
        }
    }

    /** Blocks that peers have been asked for and have not sent yet. */
    public suspend fun numRequested(): Int = lock.withLock { peers.values.sumOf { it.inflight.size } }

    /** For every piece, how many connected peers have it (`torrent::piece_availability`). */
    public suspend fun pieceAvailability(): IntArray = lock.withLock { picker.availability() }

    /** Peers currently snubbed (no payload despite outstanding requests). */
    public suspend fun numSnubbedPeers(): Int = lock.withLock { peers.values.count { it.snubbed } }

    /** Peers we're currently uploading to (unchoked), never more than `maxUploads` after a choke round. */
    public suspend fun numUnchoked(): Int = lock.withLock { peers.values.count { !it.amChoking } }

    /** True while any peer is in end-game mode (double-requesting the last blocks). */
    public suspend fun inEndgame(): Boolean = lock.withLock { peers.values.any { it.endgameMode } }

    /** What the torrent has been through, over all runs. */
    public suspend fun history(): TorrentHistory = lock.withLock { historyLocked() }

    private fun historyLocked(): TorrentHistory {
        val counts = tiers.flatten()
        return past.toHistory(uploadedBytes, downloadedBytes, seeds = counts.maxOfOrNull { it.seeds } ?: -1, leechers = counts.maxOfOrNull { it.leechers } ?: -1)
    }

    // --- options -----------------------------------------------------------------

    /**
     * Change the options of the torrent. [change] gets those in force and returns the new ones. It may
     * be called more than once, if somebody else changes them at the same moment.
     *
     * Limits on connections and uploads close nothing that is there. The next peer and the next round
     * of choosing whom to upload to go by them. Peer exchange can only be switched on for connections
     * that are made after that.
     *
     * @throws TorrentRemovedException if the torrent is closed.
     */
    public fun updateOptions(change: (TorrentRuntimeOptions) -> TorrentRuntimeOptions) {
        requireOpen()
        val before = optionsNow.getAndUpdate(change)
        optionsChanged(before)
    }

    private fun optionsChanged(before: TorrentRuntimeOptions) {
        applyRateLimits()
        if (!before.useDht && usesDht) activity?.launch { searchDht() }
        roomSignal.signal()
        links.queueChanged()
    }

    private fun applyRateLimits() {
        do {
            val now = options
            torrentBandwidth.setUploadLimit(now.uploadLimit)
            torrentBandwidth.setDownloadLimit(now.downloadLimit)
        } while (options !== now) // somebody else was faster, and must not be undone
    }

    /** Ticks of the engine since the last search in the DHT, or null if none has reached anybody yet. */
    internal val minutesSinceDht = MutableStateFlow<Int?>(null)

    /** It has something to download, and few to download from. */
    internal suspend fun needsPeers(): Boolean = lock.withLock { !picker.isFinished() && peers.size < FEW_PEERS }

    /** Look for peers in the DHT, which hears of the nodes that we know. */
    private suspend fun searchDht() {
        links.searchDht(dhtNodes)
    }

    // --- lifecycle ---------------------------------------------------------------

    /**
     * Start, and return after the first round of announces. The pieces on disk are checked first.
     * With resume data these are only the pieces in files that changed since it was saved, which is what
     * makes a fast resume fast. Peers passed to [connect] before this are connected to now.
     *
     * If the disk fails during the check, the torrent is paused and [storageError] says why. Does
     * nothing if it has started already. A paused torrent starts when it is resumed.
     */
    public suspend fun start() {
        val round = transitions.withLock {
            requireOpen()
            if (started) return
            // Half a start would be the end of it, because it is not begun a second time.
            nonCancellable {
                deactivateLocked() // somebody may have asked for a check before
                started = true
                adoptOwnResumeDataLocked()
                continueLocked() // also a check that was asked for before
            } ?: return
        }
        round.join() // it goes on if whoever waits for it is cancelled
    }

    /**
     * Adopt [resumeData], but only once. It says what was true before this session, so it must not
     * undo what a check has found out since. Hold `transitions`, with nothing running.
     */
    private suspend fun adoptOwnResumeDataLocked() {
        if (resumeAdopted) return
        resumeAdopted = true
        resumeData?.let { adoptResumeData(it, resumeCheck) }
    }

    private var resumeAdopted = false

    /**
     * Nothing has been done with [resumeData] yet, or it could not be taken over. Then it is the best that
     * we know, until the files have been checked.
     */
    @Volatile
    private var isAsGiven = resumeData != null

    /** The storage knows the names in [resumeData], although nothing else of that has been taken over. Guarded by `priorityChanges`. */
    private var knowsNames = false

    /** The priorities are not those in [resumeData] any more, because the application has changed them. */
    @Volatile
    private var hasOtherPriorities = false

    /**
     * Begin all that a torrent does while it is not paused. The result is the start of it, which
     * ends with the first round of announces. Hold `transitions`, with nothing running.
     */
    private suspend fun activateLocked(): Job {
        val scope = CoroutineScope(work.coroutineContext + SupervisorJob(job))
        activity = scope
        publishState()
        part?.join()
        return scope.launch {
            part?.let { scope.launch { giveBackConnections(it) } }
            if (!checked && !checkFiles()) return@launch
            scope.launch { runTicks() }
            scope.launch { dispatchDials(scope) }
            startWebSeeds(scope)
            if (usesDht) scope.launch { searchDht() }
            // on its own, because it can be cut short, and the rest must not be
            scope.launch { announceRound() }.also { announceJob = it }.join()
        }
    }

    /** End all that [activateLocked] began, and wait until it is over. Hold `transitions`. */
    private suspend fun deactivateLocked() {
        val scope = activity ?: return
        activity = null
        scope.coroutineContext.job.cancelAndJoin()
        part?.leave()
        checking = false
        lock.withLock {
            dialing.clear()
            // First those that we were connected to. They are the best that we know, and many others may be waiting.
            val again = called.values.sortedByDescending { it.settledAt != null }
            if (!ended) waiting.update { (again + it).take(MAX_QUEUED_DIALS) }
            called.clear()
        }
    }

    /** What [state] is when nothing special is going on. */
    @Volatile
    private var idleState = TorrentState.DOWNLOADING

    /** Others need connections that this torrent has beyond its part, see [ConnectionBudget]. */
    private val giveBackSignal = Channel<Unit>(Channel.CONFLATED)

    /** This torrent's part of [connections]. */
    private val part = connections?.Part(isDownload = { idleState == TorrentState.DOWNLOADING }, giveBack = { giveBackSignal.signal() })

    /** End as many connections as others got from us, those that are of the least use first. */
    private suspend fun giveBackConnections(part: ConnectionBudget.Part) {
        while (true) {
            giveBackSignal.receive()
            val over = lock.withLock {
                val (leaving, staying) = peers.values.filter { it.countsAsConnection }.partition { it.leaving }
                staying.sortedWith(compareByDescending<PeerContext> { it.idleTicks }.thenBy { it.roundDownloaded + it.roundUploaded })
                    .take((part.owed() - leaving.size).coerceAtLeast(0))
                    .onEach { it.leaving = true }
            }
            for (ctx in over) drop(ctx)
        }
    }

    /**
     * Go on from [atp] instead of from what is known here. All that it says is taken over, except for
     * whether the torrent is paused, which stays as it is.
     *
     * A piece counts without being hashed only if all of its files are as they were when the data was
     * saved. The others are hashed first, and with [ResumeCheck.EVERYTHING] that is all of them. Blocks of an
     * unfinished piece need no such care, because the piece is hashed once it is complete.
     *
     * This returns when all of that is done. As with [recheck], the connections are closed meanwhile. If
     * the files cannot get the names that it says, this throws and nothing has changed.
     *
     * @throws IllegalArgumentException if [atp] belongs to another torrent.
     * @throws UnsupportedResumeException if it asks for something that we cannot do.
     */
    public suspend fun applyResumeData(atp: ResumeSnapshot, check: ResumeCheck = ResumeCheck.CHANGED_FILES) {
        requireOurs(torrent, atp)
        checkAnew {
            val cutShort = !checked && (started || checkOwed)
            adoptResumeData(atp, check) {
                resumeAdopted = true
                val before = optionsNow.getAndUpdate { atp.options }
                announcing.withLock { lock.withLock { adoptPolicyLocked(atp) } }
                optionsChanged(before)
            }
            if (cutShort) unchecked = null // then the check looks at everything that it would have
        }
    }

    /**
     * Take over what [atp] says about how the torrent behaves and about its past. Hold `announcing` and
     * `lock`, with nothing running.
     */
    private fun adoptPolicyLocked(atp: ResumeSnapshot) {
        // one that we know already keeps what we know of it
        val known = tiers.flatten().associateBy { it.url }
        tiers = (atp.trackers ?: torrent.trackers).mapIndexed { tier, inTier ->
            inTier.distinct().map { known[it]?.takeIf { entry -> entry.tier == tier } ?: AnnounceEntry(it, tier) }
        }
        webSeeds = atp.webSeeds ?: torrent.webSeeds
        dhtNodes = (atp.dhtNodes + torrent.dhtNodes).distinct().take(MAX_DHT_NODES)
        // after a move we know better than [atp], which may be from before that
        labels = atp.name.ifEmpty { torrent.name } to (if (hasMoved) labels.second else atp.savePath)
        for (peer in atp.bannedPeers) bannedHosts += identityOf(addressLiteral(peer.address.bytes))
        past.takeOver(atp.history)
    }

    /** For each file whether its pieces have to be hashed, or null if none has to. */
    private suspend fun findChangedFiles(atp: ResumeSnapshot, check: ResumeCheck): BooleanArray? {
        val files = torrent.storage.files
        if (check == ResumeCheck.EVERYTHING) return BooleanArray(files.size) { !files[it].isPadFile }
        val then = atp.fileFingerprints
        val own = disk.writtenSince(then) // before the next line, because that begins a new count
        val now = disk.fingerprints() ?: return null
        writtenSince = own?.pieces.orEmpty().filterTo(HashSet()) { it in 0 until numPieces }
        return BooleanArray(files.size) { !files[it].isPadFile && it !in own?.files.orEmpty() && (now[it].isEmpty() || now[it] != then.getOrNull(it)) }
    }

    /**
     * Take over what [atp] says. This looks at the files, but does not read them, so a queued torrent can do
     * it too. [andPolicy] runs when nothing can fail any more.
     */
    private suspend fun adoptResumeData(atp: ResumeSnapshot, check: ResumeCheck, andPolicy: suspend () -> Unit = {}) {
        try {
            priorityChanges.withLock { adoptResumeDataLocked(atp, check, andPolicy) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val path = (e as? StorageCollisionException)?.path.orEmpty()
            alert(FastresumeRejectedAlert(torrent.name, id, "adopt", path, e.message ?: e::class.simpleName ?: "it cannot be used"))
            throw e
        }
        if (claimed.isEmpty() || check == ResumeCheck.EVERYTHING) return // the check was asked for, so nothing is wrong
        val file = firstChangedFileIn(claimed.first())
        val reason = if (atp.fileFingerprints.getOrNull(file).isNullOrEmpty()) "it does not say what the files were like" else "files have changed since"
        alert(FastresumeRejectedAlert(torrent.name, id, "check", torrent.files[file].path, "$reason, so ${claimed.size} pieces are checked again"))
    }

    /** [piece] is one of [claimed], so there is one. */
    private fun firstChangedFileIn(piece: Int): Int {
        val files = torrent.storage.files
        return (torrent.storage.fileForPiece(piece) until files.size).first { changedFiles[it] && files[it].size > 0 }
    }

    /** Hold `priorityChanges`. */
    private suspend fun adoptResumeDataLocked(atp: ResumeSnapshot, check: ResumeCheck, andPolicy: suspend () -> Unit) {
        // What the application has renamed since then keeps its new name.
        if (atp.renamedFiles.isEmpty() || (isAsGiven && knowsNames && atp === resumeData)) return adoptNamedResumeDataLocked(atp, check, andPolicy)
        val names = disk.renamedFiles()
        val before = atp.renamedFiles.mapValues { (file, _) -> names[file] ?: torrent.files.getOrNull(file)?.path.orEmpty() }
        try {
            disk.restoreNames(atp.renamedFiles) // before the storage is used in any other way
            adoptNamedResumeDataLocked(atp, check, andPolicy)
        } catch (e: Exception) {
            nonCancellable { links.failures.quietly(Area.STORAGE) { disk.restoreNames(before) } }
            throw e
        }
    }

    /** The files have the names that [atp] says. Hold `priorityChanges`. */
    private suspend fun adoptNamedResumeDataLocked(atp: ResumeSnapshot, check: ResumeCheck, andPolicy: suspend () -> Unit) {
        atp.torrent?.let { info ->
            treeLock.withLock {
                roots?.adoptLayers(info)
                updateCheckable()
            }
        }
        // Those of the last run are known since the beginning. What the application has changed since then stays.
        val areKnown = isAsGiven && atp === resumeData
        val priorities = if (areKnown) filePriorities.copyOf() else filePrioritiesWith(atp)
        val doubted = Bitfield(numPieces)
        writtenSince = emptySet()
        val changed = try {
            if (if (areKnown) priorities.any { it != DEFAULT_PRIORITY } else !priorities.contentEquals(filePriorities)) disk.setFilePriorities(priorities)
            val changed = if (atp.havePieces.noneSet()) null else findChangedFiles(atp, check)
            if (changed != null) for (file in changed.indices) if (changed[file]) for (i in torrent.storage.pieceRangeForFile(file)) doubted.setBit(i)
            for (piece in writtenSince) doubted.setBit(piece)
            andPolicy()
            changed
        } catch (e: Exception) {
            // The storage must not go on with other priorities than the torrent.
            if (!priorities.contentEquals(filePriorities)) nonCancellable { links.failures.quietly(Area.STORAGE) { disk.setFilePriorities(filePriorities.copyOf()) } }
            throw e
        }
        lock.withLock {
            isAsGiven = false
            val hp = atp.havePieces
            val have = verified.copy()
            changedFiles = changed ?: BooleanArray(torrent.numFiles)
            claimed = (0 until minOf(numPieces, hp.size())).filter { hp.getBit(it) && doubted.getBit(it) && it !in writtenSince && !picker.havePiece(it) }
            for (i in 0 until minOf(numPieces, hp.size())) {
                if (hp.getBit(i) && !doubted.getBit(i) && !picker.havePiece(i)) {
                    picker.pieceFlushed(i)
                    have.setBit(i)
                }
            }
            verified = have
            for ((piece, blocks) in atp.unfinishedPieces) {
                if (piece < 0 || piece >= numPieces || picker.havePiece(piece)) continue
                val n = minOf(picker.blocksInPiece(piece), blocks.size())
                for (b in 0 until n) {
                    if (blocks.getBit(b)) picker.markAsFinished(PieceBlock(piece, b))
                }
            }
            if (!areKnown) adoptPrioritiesLocked(atp)
            idleState = idleStateLocked() // it was finished before, so that is no news
            // a negative total means nothing
            val downloaded = atp.history.totalDownloaded.coerceAtLeast(0L)
            val uploaded = atp.history.totalUploaded.coerceAtLeast(0L)
            // Trackers hear only of what is transferred here.
            downloadedBefore += downloaded - downloadedBytes
            uploadedBefore += uploaded - uploadedBytes
            downloadedBytes = downloaded
            uploadedBytes = uploaded
            // It was saved between the last block and the check of the piece, which nobody else will do.
            // Params that say nothing about pieces come from someone who has not looked at the files.
            unchecked = if (hp.isEmpty() && atp.unfinishedPieces.isEmpty()) null else atp.unfinishedPieces.keys.filter { it in 0 until numPieces && !picker.havePiece(it) && picker.isPieceWritten(it) }
        }
        checked = false
        // An anonymous torrent gets a new key every time, because the old one would connect the runs.
        if (atp.trackerKey != 0 && !anonymous()) trackerKey = atp.trackerKey
        completeSent = atp.completeSent
        completedOwed = !completeSent && downloadedBytes > 0 && lock.withLock { picker.isFinished() && picker.numWant() > 0 }
        // The application saved them, so they count as its own. They are called once the torrent is active.
        await(atp.peers.filter { it.port != 0 }.map { Dial(HostPort(addressLiteral(it.address.bytes), it.port), discovered = false) })
    }

    private fun filePrioritiesWith(atp: ResumeSnapshot): IntArray {
        val priorities = filePriorities.copyOf()
        for (i in 0 until minOf(priorities.size, atp.filePriorities.size)) {
            // the file may have been damaged or edited
            if (atp.filePriorities[i] in PRIORITIES) priorities[i] = atp.filePriorities[i]
        }
        return priorities
    }

    /** Hold `lock`. */
    private fun adoptPrioritiesLocked(atp: ResumeSnapshot) {
        if (atp.filePriorities.isNotEmpty()) {
            filePrioritiesWith(atp).copyInto(filePriorities)
            applyFilePrioritiesLocked()
        }
        // after those of the files, because these are more exact
        for (p in 0 until minOf(numPieces, atp.piecePriorities.size)) {
            if (atp.piecePriorities[p] in PRIORITIES) picker.setPiecePriority(p, atp.piecePriorities[p])
        }
    }

    /** What the user wants. It can also have paused because it waits for its turn, or because of its storage. */
    @Volatile
    private var pausedByUser = resumeData?.isPaused == true

    /**
     * Capture the current piece state as fast-resume [ResumeSnapshot]. This is the port
     * of `save_resume_data` / `write_resume_data`. The result round-trips through
     * `ResumeData.write`/`read` (embedding the raw `info` dict so the torrent reloads
     * without its `.torrent` file) and goes into a [TorrentAddSpec] on the next run.
     *
     * @param savePath where the files are, for whoever reads the data later. The torrent does not know
     *   it. Null keeps what the data of the last run said.
     * @throws TorrentRemovedException if the torrent is closed. [KiteTorrentEngine.removeTorrent] can
     *   return the data of its last moment.
     */
    public suspend fun saveResumeData(savePath: String? = null): ResumeSnapshot {
        // The end waits for this lock before it closes the storage, which is asked for its files here.
        return priorityChanges.withLock {
            requireOpen()
            // The engine shows a torrent before it starts, and what is saved then must not lose what it was given.
            (whatItWasGiven(savePath) ?: resumeDataNow(savePath, isPaused = pausedByUser)).also { requireOpen() }
        }
    }

    /** [resumeData] as long as that is the best we know, with what has been changed since, or null. */
    private suspend fun whatItWasGiven(savePath: String?): ResumeSnapshot? {
        val given = resumeData?.takeIf { isAsGiven } ?: return null
        var names = given.renamedFiles
        if (knowsNames) links.failures.quietly(Area.STORAGE) { names = disk.renamedFiles() }
        val movedTo = lock.withLock { labels.second.takeIf { hasMoved } }
        val now = given.copy(torrent = given.torrent ?: torrent, savePath = savePath ?: movedTo ?: given.savePath, renamedFiles = names, isPaused = pausedByUser)
        if (!hasOtherPriorities) return now
        return lock.withLock { now.copy(filePriorities = filePriorities.toList(), piecePriorities = picker.piecePriorities().toList()) }
    }

    private suspend fun resumeDataNow(savePath: String?, isPaused: Boolean): ResumeSnapshot {
        // Before the pieces: what is written in between then looks like a change, and not the other way round.
        val verifiedBefore = lock.withLock { verified }
        val fingerprints = ArrayList<String>()
        var names = emptyMap<Int, String>()
        var isKnown = true
        try {
            names = disk.renamedFiles()
            disk.flush() // most of it, so that the one below is quick
            fingerprints += disk.fingerprints().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            links.failures.record(Area.STORAGE, e)
            isKnown = false // then everything has to be hashed
        }
        // Everything else waits for the lock, so what is copied here is small, and the rest comes after it.
        var haveBf: Bitfield
        var unfinished: Map<Int, Bitfield>
        val fileRanks: IntArray
        val pieceRanks: IntArray
        val reachable: List<HostPort>
        val history: TorrentHistory
        val banned: List<String>
        lock.withLock {
            // Without a look at the files we know nothing. To say that there is nothing would be wrong.
            val known = isKnown && (checked || unchecked != null)
            haveBf = if (known) have.copy().also { for (piece in claimed) it.setBit(piece) } else Bitfield()
            // nobody has looked at these yet, so they must not be believed the next time either
            if (claimed.isNotEmpty()) for (file in fingerprints.indices) if (changedFiles[file]) fingerprints[file] = ""
            unfinished = if (known) picker.finishedBlocks() else emptyMap()
            fileRanks = filePriorities.copyOf()
            pieceRanks = picker.piecePriorities()
            // With those that will be called when it goes on. While it is paused that is all of them.
            reachable = (peers.values.mapNotNull { it.reachable } + called.keys + waiting.value.map { it.peer }).distinct().take(MAX_SAVED_PEERS)
            history = historyLocked()
            banned = bannedHosts.toList().takeLast(MAX_SAVED_PEERS)
        }
        // What was verified since the first one has to be on the device too before we say that it is there.
        if (isKnown) try {
            disk.flush()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            links.failures.record(Area.STORAGE, e)
            haveBf = Bitfield()
            unfinished = emptyMap()
        }
        if (isKnown && !closed) lookForMissingFiles(fingerprints, verifiedBefore)
        // for warm reconnect on next run
        val peerEndpoints = reachable.mapNotNull { r -> PeerAddress.parseOrNull(r.host)?.let { Endpoint(it, r.port) } }
        val layers = treeLock.withLock { roots?.layers().orEmpty() }
        return ResumeSnapshot(
            torrent = if (torrent.hasPieceLayers || layers.isEmpty()) torrent else torrent.withPieceLayers(layers),
            name = labels.first,
            savePath = savePath ?: labels.second,
            // in the order in which they are tried
            trackers = tiers.map { tier -> tier.map { it.url } },
            webSeeds = webSeeds,
            dhtNodes = dhtNodes,
            peers = peerEndpoints,
            bannedPeers = banned.mapNotNull { host -> PeerAddress.parseOrNull(host)?.let { Endpoint(it, 0) } },
            havePieces = haveBf,
            unfinishedPieces = unfinished,
            renamedFiles = names,
            fileFingerprints = fingerprints,
            filePriorities = fileRanks.toList(),
            piecePriorities = pieceRanks.toList(),
            options = options,
            isPaused = isPaused,
            history = history,
            completeSent = completeSent,
            trackerKey = if (anonymous()) 0 else announceKey(),
        )
    }

    /**
     * Compare what is on disk with the hashes of the torrent, and return when that is done. What
     * does not match any more is downloaded again. The connections are closed for the time it
     * takes. [full] looks at every piece, which is right after a crash. Otherwise only the ones the
     * disk layer may have are read.
     */
    public suspend fun recheck(full: Boolean = false): Unit = checkAnew {
        adoptOwnResumeDataLocked() // before the check, because it knows less than that
        checked = false
        checkAll = checkAll || full // one that has not come to its end is still owed
        unchecked = null
        claimed = emptyList()
        writtenSince = emptySet()
    }

    /** Stop everything, call [prepare], which says what has to be checked, and return when that is done. */
    private suspend fun checkAnew(prepare: suspend () -> Unit) {
        val check = transitions.withLock {
            requireOpen()
            // Half of it would leave a torrent that neither runs nor is paused.
            nonCancellable {
                deactivateLocked()
                try {
                    prepare()
                } catch (e: Throwable) {
                    continueLocked()
                    throw e
                }
                // whoever still waits for an earlier one gets this one
                val done = checkDone?.takeIf { it.isActive } ?: CompletableDeferred<Unit>().also { checkDone = it }
                continueLocked()
                done
            }
        }
        check.await()
        requireOpen() // it may have ended because the torrent has
    }

    private fun requireOpen() {
        if (closed) throw TorrentRemovedException(id)
    }

    /** Check the files of a torrent that does nothing else. Hold `transitions`. */
    private fun checkWhilePausedLocked() {
        val scope = CoroutineScope(work.coroutineContext + SupervisorJob(job))
        activity = scope
        scope.launch { checkFiles() }
    }

    /** Completed when [checkFiles] is through, or when a pause has cut it short. */
    @Volatile
    private var checkDone: CompletableDeferred<Unit>? = null

    /** Find out which pieces we have. False if the disk failed, and then the torrent stops. */
    private suspend fun checkFiles(): Boolean {
        checking = true
        publishState()
        try {
            val known = unchecked
            if (known != null && !checkAll) {
                for (piece in known) verifyPiece(piece)
                checkPieces(writtenSince)
                checkPieces(claimed)
            } else {
                val candidates = if (checkAll) null else disk.checkExistingFiles()
                val _ = treeLock.withLock { roots?.forgetComputed() }
                checkPieces(0 until numPieces) { candidates == null || it < candidates.size && candidates[it] }
            }
        } catch (e: CancellationException) {
            checking = false
            throw e
        } catch (e: Exception) {
            storageFailed("check", "the check of the files failed: ${e.message}", e)
        }
        if (storageError != null) {
            checking = false
            publishState()
            checkDone?.complete(Unit)
            return false
        }
        // Not half of this: whoever goes on after a pause sees that it is checked, and does not do the rest.
        nonCancellable {
            checked = true
            isAsGiven = false
            unchecked = null
            claimed = emptyList()
            writtenSince = emptySet()
            checkAll = false
            lock.withLock {
                idleState = idleStateLocked()
                recallSpareLocked()
            }
            checking = false
            publishState()
            alert(TorrentCheckedAlert(torrent.name, id))
            checkDone?.complete(Unit)
        }
        return true
    }

    /** Hash [pieces], except for those that are not even [there]. */
    private suspend fun checkPieces(pieces: Iterable<Int>, there: (Int) -> Boolean = { true }) {
        val all = pieces.toList()
        val next = MutableStateFlow(0)
        coroutineScope {
            repeat(minOf(CHECKS_AT_ONCE, all.size)) {
                launch { while (true) checkPiece(all.getOrNull(next.getAndUpdate { it + 1 }) ?: break, there) }
            }
        }
        adoptConfirmed()
    }

    private suspend fun checkPiece(i: Int, there: (Int) -> Boolean) {
        val matches = if (!there(i)) false else try {
            pieceHashMatches(i)
        } catch (_: MissingDataException) {
            false // not downloaded yet, which is what this is here to find out
        }
        lock.withLock {
            if (matches && !picker.havePiece(i)) {
                picker.pieceFlushed(i)
                verified = verified.copy().also { it.setBit(i) }
            } else if (!matches && picker.havePiece(i)) {
                picker.weDontHave(i)
                verified = verified.copy().also { it.clearBit(i) }
            }
        }
    }

    /**
     * Take the pieces whose hashes we knew before we knew what they should be. The result is who has to
     * be told about them.
     */
    private suspend fun adoptConfirmed() {
        val roots = roots ?: return
        val confirmed = treeLock.withLock {
            updateCheckable()
            roots.takeConfirmed()
        }
        if (confirmed.isEmpty()) return
        val (new, notify) = lock.withLock {
            val new = confirmed.filter { !picker.havePiece(it) }
            for (piece in new) picker.pieceFlushed(piece)
            verified = verified.copy().also { for (piece in new) it.setBit(piece) }
            new to peers.keys.toList()
        }
        for (piece in new) for (pc in notify) tell { pc.sendHave(piece) }
    }

    /**
     * Compare piece [i] on disk with the hashes of the torrent. A hybrid torrent has two for each
     * piece, and it takes only one of them to say that a piece is wrong.
     *
     * @throws InconsistentHashesException if they contradict each other.
     */
    private suspend fun pieceHashMatches(i: Int): Boolean {
        val hashes = disk.hashPiece(i)
        val v1 = torrent.pieceHashV1(i)?.let { hashes.v1 == it }
        val roots = roots ?: return v1 == true
        val v2 = treeLock.withLock { roots.judge(i, roots.rootOf(i, hashes.v2Leaves), v1) }
        if (v1 != null && v2 != null && v1 != v2) throw InconsistentHashesException(i)
        return v1 ?: v2 ?: false
    }

    /**
     * Connect to the given endpoints, as far as there is room for them, now or when others leave.
     * They are taken as they are: an application may well know a peer on this very machine. While
     * the torrent is paused or has not started, they wait.
     */
    public fun connect(peers: List<HostPort>) {
        requireOpen()
        await(peers.distinct().map { Dial(it, discovered = false) })
    }

    /**
     * Connect to endpoints that someone else named: a tracker, a peer or the DHT. They are not
     * trusted, and what cannot be a peer is dropped.
     */
    internal fun connectDiscovered(peers: List<HostPort>) = connectDiscovered(peers, gossip = null)

    private fun connectDiscovered(peers: List<HostPort>, gossip: PeerConnection?) {
        val (usable, blocked) = peers.distinct().partition(::mayBePeer)
        for (peer in blocked) if (peer.port in 1..0xffff) alertBlocked(peer, PeerBlockReason.SSRF_MITIGATION)
        await(usable.map { Dial(it, discovered = true, gossip) })
    }

    /** Trackers and peers can name any number of them, and must not drown out the other alerts. */
    private fun alertBlocked(peer: HostPort, reason: PeerBlockReason) {
        if (blockedLimit.allow()) alert(PeerBlockedAlert(torrent.name, id, peer.label(), reason))
    }

    private val blockedLimit = AlertLimit(MAX_BLOCKED_ALERTS, TimeSource.Monotonic)
    private val failedCallLimit = AlertLimit(MAX_FAILED_CALL_ALERTS, TimeSource.Monotonic)

    /**
     * If there are too many, those that a peer has named give way first. Then the oldest do, and of the new ones
     * those at the end.
     */
    private fun await(dials: List<Dial>) {
        if (dials.isEmpty() || ended) return
        waiting.update { before ->
            val all = before + dials.take(MAX_QUEUED_DIALS)
            var tooMany = all.size - MAX_QUEUED_DIALS
            if (tooMany <= 0) all else all.filter { it.gossip == null || --tooMany < 0 }.takeLast(MAX_QUEUED_DIALS)
        }
    }

    /** Take peers from [waiting] whenever there is room for one more. */
    private suspend fun dispatchDials(scope: CoroutineScope) {
        while (true) {
            val _ = waiting.first { it.isNotEmpty() }
            while (!hasRoom()) {
                val _ = withTimeoutOrNull(tickIntervalMs) { roomSignal.receive() }
            }
            // It can be cancelled before this or after it, and not in between.
            val dial = lock.withLock {
                // What a peer has named comes last, because it can name whatever it likes.
                fun next(all: List<Dial>) = all.firstOrNull { it.gossip == null } ?: all.firstOrNull()
                val dial = next(waiting.getAndUpdate { all -> next(all)?.let { all - it } ?: all }) ?: return@withLock null
                val known = called[dial.peer]
                if (known != null && !dial.discovered) known.now.signal()
                val fresh = known == null && peers.values.none { it.reachable == dial.peer } && dialing.add(dial.peer)
                if (fresh) called[dial.peer] = dial
                dial.takeIf { fresh }
            } ?: continue
            scope.launch {
                try {
                    callPeer(dial)
                } finally {
                    val ended = coroutineContext.job.isActive // and not because the torrent is paused
                    nonCancellable {
                        lock.withLock {
                            dialing.remove(dial.peer)
                            if (ended) called.remove(dial.peer)
                        }
                    }
                    roomSignal.signal()
                }
            }
        }
    }

    /**
     * Stay with a peer, and call it again when the connection ends or does not come about, as long
     * as there is something to download. `max_failcount` says how often, and `min_reconnect_time`
     * how long to wait. Only the first time it does not take as long: a peer that we have just left
     * may not have noticed it yet, and refuses us because it thinks that we are still there.
     */
    private suspend fun callPeer(dial: Dial) {
        var fails = 0
        while (true) {
            dial.settledAt = null
            runPeer(dial)
            if (dial.isBlocked) return
            if (dial.gossip != null && dial.settledAt == null) return // there may be nobody at all
            val _ = lock.withLock { dialing.remove(dial.peer) }
            roomSignal.signal()
            val connected = dial.settledAt?.let { nowSecs() - it } ?: 0
            if (connected >= minReconnectSecs) fails = 0 // that was a real connection
            if (++fails > maxFailCount) return
            dial.isRetry = true
            val wait = if (fails == 1) minOf(FIRST_RECONNECT_MS, minReconnectSecs * 1000L) else minReconnectSecs * 1000L * (fails - 1)
            val _ = withTimeoutOrNull(wait) { dial.now.receive() }
            while (!hasRoom()) delay(tickIntervalMs)
            lock.withLock {
                // It may have called us meanwhile.
                if (peers.values.any { it.reachable == dial.peer }) return
                if (picker.isFinished()) {
                    spare[dial.peer] = dial
                    if (spare.size > MAX_SPARE_PEERS) spare.remove(spare.keys.first())
                    return
                }
                if (!dialing.add(dial.peer)) return
            }
        }
    }

    private suspend fun hasRoom(): Boolean =
        part?.hasRoom() != false && lock.withLock { peers.size + dialing.size < maxPeers }

    /** False for an endpoint that is no peer's. A name still has to be looked up, which [runPeer] does. */
    private fun mayBePeer(peer: HostPort): Boolean {
        if (peer.port !in 1..0xffff) return false
        if (!settings.getBool(BoolSetting.SSRF_MITIGATION)) return true
        val address = PeerAddress.parseOrNull(peer.host) ?: return true
        return Destinations.isPeer(address.bytes)
    }

    /** Remember [peer]. False if it was known. Hold `lock`. */
    private fun rememberEndpointLocked(peer: HostPort): Boolean {
        val fresh = attemptedEndpoints.add(peer)
        if (attemptedEndpoints.size > MAX_REMEMBERED_ENDPOINTS) attemptedEndpoints.remove(attemptedEndpoints.first())
        return fresh
    }

    /**
     * Pause: end all connections and announces, and return when they are over. Sends
     * `event=stopped` to the trackers and flushes the disk so partial-piece progress is durable.
     * Idempotent.
     */
    public suspend fun pause() {
        transitions.withLock {
            isQueued = false
            pausedByUser = true
            pauseLocked()
        }
    }

    /** Like [pause], but the engine may resume it when there is a slot again. */
    internal suspend fun pauseForQueue() = transitions.withLock {
        if (paused || closed) return@withLock
        isQueued = true
        pauseLocked()
    }

    /** Begin as a queued torrent. This has to come before [start]. */
    internal fun startInQueue() {
        isQueued = true
        paused = true
        stateNow.value = TorrentState.PAUSED
    }

    /** Once begun this goes on to the end, so that the torrent is never half paused. Hold `transitions`. */
    private suspend fun pauseLocked() {
        if (paused || closed) return
        nonCancellable {
            lock.withLock { paused = true }
            checking = false // it is cut short
            publishState()
            deactivateLocked()
            publishState() // a check may just have begun, and then it has said so
            checkDone?.complete(Unit)
            links.failures.quietly(Area.STORAGE) { disk.flush() }
            links.failures.quietly(Area.STORAGE) { disk.closeUnusedFiles(Duration.ZERO) }
            announceStopped()
            alert(TorrentPausedAlert(torrent.name, id))
        }
    }

    /**
     * Resume after a [pause], and return after the first round of announces. Peers that we had
     * called before are called again. If the caller is cancelled, the torrent goes on all the same.
     *
     * @throws TorrentRemovedException if the torrent is closed.
     */
    public suspend fun resume() {
        (transitions.withLock { pausedByUser = false; resumeLocked() } ?: return).join()
    }

    /** Resume it if the queue still holds it. This does not wait for the trackers. */
    internal suspend fun resumeFromQueue() {
        transitions.withLock { if (isQueued && !closed) resumeLocked() }
    }

    private suspend fun resumeLocked(): Job? {
        requireOpen()
        // It may have failed just now, and not have got around to pausing.
        if (!paused && storageError == null) return null
        lock.withLock {
            storageError = null
            lostPieces.clear()
        }
        if (!paused && checked) return null // still running, and the next tick asks for blocks again
        return nonCancellable {
            deactivateLocked()
            isQueued = false
            if (paused) {
                paused = false
                alert(TorrentResumedAlert(torrent.name, id))
            }
            continueLocked()
        }
    }

    /** Whoever called [recheck] waits for a check that has not come to its end. */
    private val checkOwed: Boolean get() = checkDone?.isActive == true

    /** Begin again what [deactivateLocked] has ended. Hold `transitions`. */
    private suspend fun continueLocked(): Job? {
        if (started && !paused) return activateLocked()
        if (checkOwed) checkWhilePausedLocked()
        return null
    }

    /**
     * Drop all connections and start over as [newPeerId]. This is for when the way out has changed
     * so much that nothing of the old one may stay, such as when the engine becomes anonymous.
     * [change] is called in between, when nothing of this torrent is connected any more.
     *
     * @param newPeerId null to stay who we are. The trackers then hear the new address, and no second start.
     */
    internal suspend fun startOver(newPeerId: PeerId?, change: suspend () -> Unit) = transitions.withLock {
        nonCancellable {
            deactivateLocked()
            change()
            if (closed) return@nonCancellable
            if (newPeerId != null) {
                peerId = newPeerId
                trackerKey = 0
                forgetAnnounces()
            } else {
                announceAgain()
            }
            continueLocked()
        }
    }

    /**
     * End the torrent for good: disconnect the peers, send `event=stopped` to the trackers, flush
     * and close the disk, and return when all of it is over. The trackers get no more than
     * `stop_tracker_timeout`. Idempotent. Do not call it from a coroutine of the torrent itself. This
     * also takes it out of the engine, as [KiteTorrentEngine.removeTorrent] does.
     */
    public suspend fun close() {
        end(RemoveTorrentOptions())
    }

    /** [close], or null if somebody else has done that. Either way it is over when this returns. */
    internal suspend fun end(options: RemoveTorrentOptions): RemoveTorrentResult.Removed? {
        val result = nonCancellable { transitions.withLock { endLocked(options) } }
        job.cancelAndJoin()
        return result
    }

    /** Somebody has closed it, or is about to. It does nothing by itself any more. */
    internal val isClosed: Boolean get() = closed

    /** Wait until everything of a torrent that was closed is over. */
    internal suspend fun awaitEnd() = job.join()

    /** Like [close], but at once and without a word to the trackers. It does not wait until it is over. */
    public fun cancel() {
        job.cancel()
    }

    /** Hold `transitions`. */
    private suspend fun endLocked(options: RemoveTorrentOptions): RemoveTorrentResult.Removed? {
        if (closed) return null
        closed = true
        isQueued = false
        lock.withLock { paused = true }
        deactivateLocked()
        // A change that has begun goes on to its end, and one that comes later sees that it is closed.
        priorityChanges.withLock { }
        if (options.tellTrackers) announceStopped()
        val failures = ArrayList<Failure>()
        suspend fun put(away: suspend () -> Unit) = try {
            away()
        } catch (e: Exception) {
            failures += links.failures.record(Area.STORAGE, e)
        }
        put { disk.flush() }
        // It may never have started, and then all we know is in what it was given.
        if (options.saveResumeData) put { adoptOwnResumeDataLocked() }
        // If that has failed, nothing was done with the files, and what it was given is still the best we know.
        val given = if (options.saveResumeData) whatItWasGiven(null) else null
        var saved = if (options.saveResumeData) given ?: resumeDataNow(null, pausedByUser) else null
        put { disk.close() }
        // Nobody knows what has reached the disk, so all of it has to be hashed the next time.
        if (failures.isNotEmpty() && given == null) saved = saved?.copy(havePieces = Bitfield(), unfinishedPieces = emptyMap(), fileFingerprints = emptyList())
        waiting.value = emptyList()
        ended = true
        alert(TorrentRemovedAlert(torrent.name, id)) // whoever sees the state may add it again at once
        publishState()
        checkDone?.complete(Unit)
        return RemoveTorrentResult.Removed(id, saved, failures)
    }

    /** Run [block] as a part of what this torrent does. It is cut short when that ends, and left out if it is paused. */
    internal suspend fun whileActive(block: suspend () -> Unit) {
        val scope = activity ?: return
        joinOrCancel(scope.launch { block() })
    }

    // --- files --------------------------------------------------------------------

    /**
     * Move all files of the torrent to the directory [newSavePath], while it goes on. Either all are moved
     * or, if this throws, none. It replaces nothing that is there already. See [DiskIo.move].
     *
     * On one volume this is quick. To another one every byte is copied, which can take minutes. Nothing stops
     * that, not even cancelling: [pause], [close] and the end of the engine wait for it.
     *
     * @throws TorrentRemovedException if the torrent is closed.
     */
    public suspend fun moveStorage(newSavePath: String): Unit = withStorage {
        try {
            disk.move(newSavePath)
        } catch (e: Exception) {
            val path = (e as? StorageCollisionException)?.path.orEmpty()
            alert(StorageMovedFailedAlert(torrent.name, id, "move", path, e.message ?: e::class.simpleName ?: "it failed"))
            throw e
        }
        val before = lock.withLock { labels.second.also { labels = labels.first to newSavePath; hasMoved = true } }
        alert(StorageMovedAlert(torrent.name, id, newPath = newSavePath, oldPath = before))
    }

    /**
     * Give the file at [fileIndex] the path [newName], below the directory of the storage. It replaces
     * nothing that is there already. Resume data has the new name. See [DiskIo.rename].
     *
     * @throws TorrentRemovedException if the torrent is closed.
     */
    public suspend fun renameFile(fileIndex: Int, newName: String) {
        require(fileIndex in 0 until torrent.numFiles) { "file index $fileIndex out of range" }
        withStorage {
            val pieces = torrent.storage.pieceRangeForFile(fileIndex)
            val saved = resumeData
            val hasData = lock.withLock { pieces.any { picker.havePiece(it) } } ||
                saved != null && pieces.any { it < saved.havePieces.size() && saved.havePieces.getBit(it) || it in saved.unfinishedPieces }
            val before = try {
                if (hasData) disk.adoptFile(fileIndex)
                (disk.renamedFiles()[fileIndex] ?: torrent.files[fileIndex].path).also { disk.rename(fileIndex, newName) }
            } catch (e: Exception) {
                alert(FileRenameFailedAlert(torrent.name, id, fileIndex, e.message ?: e::class.simpleName ?: "it failed"))
                throw e
            }
            alert(FileRenamedAlert(torrent.name, id, fileIndex, newName = newName, oldName = before))
        }
    }

    /** The files that have another path than in the torrent. */
    public suspend fun renamedFiles(): Map<Int, String> = withStorage { disk.renamedFiles() }

    /** Run [block] to its end, and before the storage is closed. The files have the names that they had in the last run, even before the start. */
    private suspend fun <T> withStorage(block: suspend () -> T): T = priorityChanges.withLock {
        requireOpen()
        nonCancellable {
            nameFilesAsGiven()
            block()
        }
    }

    /** Before the start, tell the storage the names in [resumeData]. Hold `priorityChanges`. */
    private suspend fun nameFilesAsGiven() {
        if (!isAsGiven || knowsNames) return
        resumeData?.renamedFiles?.takeIf { it.isNotEmpty() }?.let { disk.restoreNames(it) }
        knowsNames = true
    }

    // --- priorities ---------------------------------------------------------------

    /** Set a single piece's priority (0 = don't download, 7 = highest). */
    public suspend fun setPiecePriority(piece: Int, priority: Int): Boolean {
        return priorityChanges.withLock {
            requireOpen()
            nonCancellable {
                lock.withLock { picker.setPiecePriority(piece, priority) }.also {
                    hasOtherPriorities = true
                    wantedChanged()
                }
            }
        }
    }

    /**
     * Set a file's download priority. A piece shared by two files takes the *higher* of
     * the two files' priorities (libtorrent's rule), recomputed across all files.
     */
    public suspend fun setFilePriority(fileIndex: Int, priority: Int) {
        require(fileIndex in 0 until torrent.numFiles) { "file index $fileIndex out of range" }
        changeFilePriorities { it[fileIndex] = priority }
    }

    /**
     * Set the priorities of all files at once, which is much faster than one after the other. The
     * storage follows before anything is requested, see [DiskIo.setFilePriorities]. If it cannot, or
     * if anything about [priorities] is not valid, this throws and nothing has changed.
     */
    public suspend fun setFilePriorities(priorities: IntArray) {
        require(priorities.size == torrent.numFiles) { "${priorities.size} priorities for ${torrent.numFiles} files" }
        changeFilePriorities { priorities.copyInto(it) }
    }

    private suspend fun changeFilePriorities(change: (IntArray) -> Unit) = priorityChanges.withLock {
        requireOpen()
        val priorities = filePriorities.copyOf().also(change)
        for (priority in priorities) require(priority in PRIORITIES) { "priority $priority is outside $PRIORITIES" }
        nonCancellable {
            nameFilesAsGiven()
            disk.setFilePriorities(priorities)
            hasOtherPriorities = true
            lock.withLock {
                priorities.copyInto(filePriorities)
                applyFilePrioritiesLocked()
            }
            wantedChanged()
        }
    }

    /** Call the peers again that we left alone while there was nothing to download. Hold `lock`. */
    private fun recallSpareLocked() {
        if (picker.isFinished()) return
        await(spare.values.toList())
        spare.clear()
    }

    /** There may be more to download now, or nothing any more. */
    private suspend fun wantedChanged() {
        updateIdleState()
        lock.withLock { recallSpareLocked() }
        // Peers that had nothing left to be asked for do not have to wait for the next tick.
        if (checked) for (ctx in snapshotPeers()) if (lock.withLock { ctx.inflight.isEmpty() }) maybeRequest(ctx)
    }

    private fun idleStateLocked(): TorrentState = when {
        picker.isSeeding() -> TorrentState.SEEDING
        picker.isFinished() -> TorrentState.FINISHED
        else -> TorrentState.DOWNLOADING
    }

    /** Find out whether the torrent is finished, and tell everyone if that is new. */
    private suspend fun updateIdleState() {
        val finished = lock.withLock {
            val before = idleState
            idleState = idleStateLocked()
            if (before == idleState) return
            // Trackers count downloads, and there was none if nothing is wanted or all was here before.
            // Those that have heard it are not told again when more is wanted later.
            completedOwed = idleState != TorrentState.DOWNLOADING && !completeSent &&
                (completedOwed || (downloadedBytes > 0 && picker.numWant() > 0))
            before == TorrentState.DOWNLOADING
        }
        if (finished) {
            var isMissing = false
            links.failures.quietly(Area.STORAGE) {
                disk.flush()
                val before = lock.withLock { verified }
                isMissing = lookForMissingFiles(disk.fingerprints().orEmpty(), before)
            }
            if (isMissing) return
            alert(TorrentFinishedAlert(torrent.name, id))
        }
        // a check goes on with the other pieces, and says how it went at the end
        publishState()
    }

    /**
     * Find files that somebody has deleted while we had them open, which no read or write notices on most
     * systems. An empty one of [fingerprints] is a file that is not there, and it should be if we had one of its
     * pieces [before] they were taken. The torrent stops then. When it goes on it looks at these files once
     * more, because a drive can come back, and downloads what is really gone.
     */
    private suspend fun lookForMissingFiles(fingerprints: List<String>, before: Bitfield): Boolean {
        val missing = lock.withLock {
            if (!checked || checking) return false
            val missing = fingerprints.indices.filter { file ->
                val entry = torrent.files[file]
                fingerprints[file].isEmpty() && entry.size > 0 && !entry.isPadFile && filePriorities[file] > 0 &&
                    torrent.storage.pieceRangeForFile(file).any { before[it] && verified[it] }
            }
            if (missing.isEmpty()) return false
            val have = verified.copy()
            for (file in missing) for (piece in torrent.storage.pieceRangeForFile(file)) {
                picker.weDontHave(piece)
                have.clearBit(piece)
            }
            verified = have
            idleState = idleStateLocked()
            if (idleState == TorrentState.DOWNLOADING) completedOwed = false // it is not complete after all
            unchecked = emptyList()
            // like those that resume data claims, so that it says so too if it is saved now
            claimed = (claimed + missing.flatMap { torrent.storage.pieceRangeForFile(it) }.filter { before[it] }).distinct()
            for (file in missing) changedFiles[file] = true
            checked = false
            missing
        }
        val path = torrent.files[missing.first()].path
        storageFailed("file_missing", "$path is not there any more", MissingDataException("${missing.size} files are not there any more"), path)
        if (paused) publishState() // otherwise the pause that comes now does it
        return true
    }

    private fun applyFilePrioritiesLocked() {
        val pieces = IntArray(numPieces) // 0 = don't download until a file claims it
        for ((idx, f) in torrent.files.withIndex()) {
            val pr = filePriorities[idx]
            // The zeros of a pad file are never a reason to download the piece they are in.
            if (pr <= 0 || f.size <= 0 || f.isPadFile) continue
            val first = (f.offset / torrent.pieceLength).toInt()
            val last = ((f.offset + f.size - 1) / torrent.pieceLength).toInt()
            for (p in first..last) if (pr > pieces[p]) pieces[p] = pr
        }
        for (p in 0 until numPieces) picker.setPiecePriority(p, pieces[p])
    }

    // --- trackers ----------------------------------------------------------------

    internal val isActive: Boolean get() = !paused && !closed

    /** It is active, and only as long as the engine has room for it. */
    internal val takesTurns: Boolean get() = isActive && options.isAutoManaged

    private fun anonymous(): Boolean = settings.getBool(BoolSetting.ANONYMOUS_MODE)

    private fun announceKey(): Int {
        if (trackerKey == 0) trackerKey = links.trackerKey.takeIf { it != 0 && !anonymous() } ?: TrackerKey.generate()
        return trackerKey
    }

    private suspend fun joinOrCancel(round: Job) {
        try {
            round.join()
        } catch (e: CancellationException) {
            round.cancel() // whoever asked for it has gone
            throw e
        }
    }

    /** The trackers of the torrent and how they are doing, tier by tier. */
    public fun trackers(): List<TrackerInfo> {
        val now = nowSecs()
        return tiers.flatten().map {
            TrackerInfo(
                it.url, it.tier,
                state = if (it.fails > 0) TrackerState.FAILING else if (it.startSent) TrackerState.WORKING else TrackerState.WAITING,
                it.fails, it.lastError,
                nextAnnounceIn = (it.nextAnnounceEpochSecs - now).coerceAtLeast(0).seconds,
                seeds = it.seeds.takeIf { n -> n >= 0 }, leechers = it.leechers.takeIf { n -> n >= 0 },
            )
        }
    }

    /**
     * Use these trackers from now on, in tiers, in place of those that there are. One that stays keeps its
     * state, and one that goes is told that we leave. The new ones are asked soon. Resume data has them too.
     *
     * @throws TorrentRemovedException if the torrent is closed.
     */
    public suspend fun replaceTrackers(trackers: List<List<String>>): Unit = changeTrackers { trackers }

    /**
     * Add the tracker [url], unless the torrent has it. By default it gets a tier of its own after the
     * others, so that it is asked even if they work. Otherwise it is the last one of [tier].
     *
     * @throws TorrentRemovedException if the torrent is closed.
     */
    public suspend fun addTracker(url: String, tier: Int? = null): Unit = changeTrackers { now ->
        when {
            now.any { url in it } -> now
            tier == null || tier !in now.indices -> now + listOf(listOf(url))
            else -> now.mapIndexed { index, urls -> if (index == tier) urls + url else urls }
        }
    }

    /** Ask the trackers and the DHT for peers now, or as soon as a tracker allows it. This does nothing while the torrent is paused. */
    public fun announceNow() {
        announceAgain()
        if (usesDht) activity?.launch { searchDht() }
    }

    private suspend fun changeTrackers(change: (List<List<String>>) -> List<List<String>>) {
        requireOpen()
        announceJob?.cancel() // a dead tracker could take a minute, and the next tick goes on with it
        announcing.withLock {
            val known = tiers.flatten().associateBy { it.url }
            val seen = HashSet<String>()
            tiers = change(tiers.map { tier -> tier.map { it.url } })
                .map { urls -> urls.filter { it.isNotBlank() && seen.add(it) } }.filter { it.isNotEmpty() }
                .mapIndexed { tier, urls -> urls.map { url -> known[url]?.also { it.tier = tier } ?: AnnounceEntry(url, tier) } }
            val gone = known.values.filter { it.url !in seen && it.startSent }
            val timeout = settings.getInt(IntSetting.STOP_TRACKER_TIMEOUT) * 1000L
            if (gone.isNotEmpty() && timeout > 0) activity?.launch {
                val _ = withTimeoutOrNull(timeout) {
                    withUdpTracker { udp -> coroutineScope { for (entry in gone) launch { announceOne(entry, TrackerEvent.STOPPED, udp) } } }
                }
            }
        }
    }

    /** The event [entry] has to be sent next. It stays the same until the tracker has accepted it. */
    private fun nextEvent(entry: AnnounceEntry): TrackerEvent = when {
        !entry.startSent -> TrackerEvent.STARTED
        completedOwed && !entry.completeSent -> TrackerEvent.COMPLETED
        else -> TrackerEvent.NONE
    }

    /**
     * The first tracker of [tier] to ask now, or null if there is none. A tracker that works
     * speaks for the whole tier, so the ones behind it are left alone even while it is not due.
     */
    private fun nextInTier(tier: List<AnnounceEntry>, now: Long, tried: Set<AnnounceEntry> = emptySet()): AnnounceEntry? {
        for (entry in tier) {
            // finishing is worth telling at once, unless the tracker is failing
            val due = entry.nextAnnounceEpochSecs <= now || (nextEvent(entry) == TrackerEvent.COMPLETED && entry.fails == 0)
            if (due && entry !in tried) return entry
            if (entry.isWorking && entry.startSent) return null
        }
        return null
    }

    /**
     * Announce to every tier that is due, as BEP 12 describes: the trackers of a tier are tried
     * in order, and the first one that answers moves to its front and ends the tier. One that
     * fails is left alone for a while that grows with every failure. The tiers do not wait for each
     * other, and the peers of each answer are used at once.
     */
    private suspend fun announceRound() = announcing.withLock {
        if (outdated) {
            outdated = false
            for (entry in tiers.flatten()) {
                entry.nextAnnounceEpochSecs = minOf(entry.nextAnnounceEpochSecs, entry.minAnnounceEpochSecs)
            }
        }
        withUdpTracker { udp ->
            val asked = coroutineScope { tiers.map { tier -> async { announceTo(tier, udp) } }.awaitAll() }
            tiers = tiers.zip(asked) { tier, answered -> if (answered == null) tier else listOf(answered) + (tier - answered) }
        }
        // For the next run: everyone who knows us has heard. A tier that never answered does not count.
        if (completedOwed) completeSent = tiers.all { tier -> tier.none { it.startSent } || tier.any { it.completeSent } }
    }

    /** The tracker of [tier] that has answered, or null if none has or none was due. */
    private suspend fun announceTo(tier: List<AnnounceEntry>, udp: suspend () -> UdpTracker): AnnounceEntry? {
        val tried = HashSet<AnnounceEntry>()
        while (!paused) {
            val entry = nextInTier(tier, nowSecs(), tried) ?: break
            tried += entry
            val response = tiersAtOnce.withPermit { announceOne(entry, nextEvent(entry), udp) } ?: continue
            connectDiscovered(response.peers)
            return entry
        }
        return null
    }

    /**
     * Tell every tracker that knows us that we leave, all at the same time, so that a silent one
     * does not use up the others' share. They get `stop_tracker_timeout` and no more. With 0 none is told.
     */
    private suspend fun announceStopped() {
        val timeout = settings.getInt(IntSetting.STOP_TRACKER_TIMEOUT) * 1000L
        if (timeout <= 0) return
        val _ = withTimeoutOrNull(timeout) {
            announcing.withLock {
                coroutineScope {
                    for (entry in tiers.flatten()) if (entry.startSent) launch {
                        withUdpTracker { udp -> announceOne(entry, TrackerEvent.STOPPED, udp) }
                    }
                }
            }
        }
        // Whoever missed it will time us out. A resume starts over either way.
        forgetAnnounces()
    }

    /** Begin again with every tracker, as if none had ever heard of us. */
    private suspend fun forgetAnnounces() = announcing.withLock {
        uploadedBefore = uploadedBytes
        downloadedBefore = downloadedBytes
        for (entry in tiers.flatten()) {
            entry.startSent = false
            entry.nextAnnounceEpochSecs = 0
        }
    }

    /**
     * Ask the trackers again as soon as they allow it, because what they were told is out of date,
     * such as the port others can reach us on. The next tick sees to it. An announce that is on its
     * way right now may have the old port, so it does not count.
     */
    internal fun announceAgain() {
        outdated = true
    }

    /** What the trackers were told is out of date, see [announceAgain]. */
    @Volatile
    private var outdated = false

    /** The hash that peers and trackers know the torrent by. A hybrid one goes by that of v1. */
    internal val announcedAs = if (torrent.isV1) ProtocolVersion.V1 else ProtocolVersion.V2

    /** Each of these has a socket of its own. */
    private val httpAnnounces = Semaphore(MAX_HTTP_ANNOUNCES)

    /** A torrent can come with thousands of tiers. */
    private val tiersAtOnce = Semaphore(MAX_TIERS_AT_ONCE)

    /** One UDP socket serves a whole round. It is bound on first use and never outlives it. */
    private suspend fun withUdpTracker(block: suspend (udp: suspend () -> UdpTracker) -> Unit) {
        var socket: UdpSocket? = null
        try {
            var tracker: UdpTracker? = null
            val opening = Mutex()
            block {
                opening.withLock {
                    tracker ?: UdpTracker(network.openUdp(Traffic.TRACKER).also { socket = it }, allow = settings.urlRules().allow)
                        .also { tracker = it }
                }
            }
        } finally {
            socket?.close()
        }
    }

    /**
     * Announce [event] to [entry] by the scheme of its URL, and note how it went. Null if it
     * failed. Every failure ends up in an alert, whatever its cause.
     */
    private suspend fun announceOne(
        entry: AnnounceEntry,
        event: TrackerEvent,
        udp: suspend () -> UdpTracker,
    ): AnnounceResponse? {
        val port = links.advertisedPort?.invoke() ?: listenPort
        val req = AnnounceRequest(
            infoHash = infoHash,
            peerId = peerId,
            // Nobody can connect to an anonymous peer. Trackers tend to refuse port 0, so it is 1.
            port = if (anonymous()) 1 else port,
            uploaded = uploadedBytes - uploadedBefore,
            downloaded = downloadedBytes - downloadedBefore,
            left = bytesLeft(),
            event = event,
            numWant = if (event == TrackerEvent.STOPPED) 0 else minOf(maxPeers, settings.getInt(IntSetting.NUM_WANT)),
            key = announceKey(),
            trackerId = entry.trackerId,
        )
        alert(TrackerAnnounceAlert(torrent.name, id, entry.url, "", event, announcedAs))
        val failure: Exception = try {
            val url = entry.url
            val response = when {
                url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) ->
                    httpAnnounces.withPermit { (httpTracker ?: throw OutboundBlockedException("there is no HTTP tracker client")).announce(url, req) }
                url.startsWith("udp://", ignoreCase = true) -> {
                    val (host, trackerPort) = parseUdpTrackerUrl(url)
                        ?: throw TorrentException(LibtorrentError.URL_PARSE_ERROR)
                    settings.urlRules().check(host)
                    udp().announce(host, trackerPort, req, udpTrackerPath(url))
                }
                else -> throw TorrentException(LibtorrentError.UNSUPPORTED_URL_PROTOCOL)
            }
            entry.markWorking(nowSecs(), response.interval, response.minInterval, response.trackerId.ifEmpty { entry.trackerId })
            addressBytes(response.externalIp)?.let { links.onExternalAddress(it, HttpUrl.parse(entry.url)?.host ?: entry.url) }
            entry.lastEvent = event
            entry.seeds = response.seeders
            entry.leechers = response.leechers
            when (event) {
                TrackerEvent.STARTED -> entry.startSent = true
                TrackerEvent.COMPLETED -> entry.completeSent = true
                else -> {}
            }
            if (response.warning.isNotEmpty()) alert(TrackerWarningAlert(torrent.name, id, entry.url, "", response.warning, announcedAs))
            alert(TrackerReplyAlert(torrent.name, id, entry.url, "", response.peers.size, announcedAs))
            return response
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        val message = redactUrls(failure.message ?: failure::class.simpleName ?: "announce failed", entry.url)
        entry.lastError = message
        // now, because an announce can take a while
        entry.markFailed(nowSecs(), retryIntervalSecs = (failure as? TrackerFailure)?.retrySecs ?: 0)
        links.failures.record(Area.TRACKER, failure, entry.url)
        alert(
            TrackerErrorAlert(
                torrent.name, id, entry.url, "", entry.fails,
                errorMessage = message,
                failureReason = (failure as? TrackerFailure)?.reason.orEmpty(),
                version = announcedAs,
            ),
        )
        return null
    }

    /**
     * What is still to be downloaded: the pieces that are wanted and not verified, less their
     * blocks that are on disk already. Nothing here depends on how much went over the wire, so
     * corrupt and repeated data does not count.
     */
    internal suspend fun bytesLeft(): Long = lock.withLock {
        var left = 0L
        for (piece in 0 until numPieces) {
            if (picker.havePiece(piece) || picker.piecePriority(piece) == 0) continue
            left += torrent.storage.pieceSize(piece)
            if (!picker.isDownloading(piece)) continue
            for (b in 0 until picker.blocksInPiece(piece)) {
                val block = PieceBlock(piece, b)
                if (picker.isFinished(block)) left -= blockLength(block)
            }
        }
        left
    }

    /** Announce if any tracker is due. The tick does not wait for it: a dead tracker takes its time. */
    private fun maybeReannounce() {
        if (paused || announceJob?.isActive == true) return
        val now = nowSecs()
        if (outdated || tiers.any { nextInTier(it, now) != null }) {
            announceJob = activity?.launch { announceRound() }
        }
    }

    // --- web seeds (BEP 19) ---------------------------------------------------------

    /** Download from the torrent's web seeds, next to its peers, until the torrent is paused. */
    private fun startWebSeeds(scope: CoroutineScope) {
        val fetcher = links.fetcher ?: return
        val urls = webSeeds.distinct().take(MAX_WEB_SEEDS)
        val turns = Turns { settings.getInt(IntSetting.MAX_WEB_SEED_CONNECTIONS).coerceAtLeast(1) }
        for (url in urls) scope.launch {
            runWebSeed(WebSeed(fetcher, url, torrent) { settings.getInt(IntSetting.URLSEED_TIMEOUT).coerceAtLeast(1) * 1000L }, turns)
        }
    }

    /**
     * One web seed as a peer that has everything and never chokes us. Several requests are under way at a
     * time, as many as `urlseed_pipeline_size` says, but only one until the server has shown that it works.
     */
    private suspend fun runWebSeed(seed: WebSeed, turns: Turns) {
        val source = seed.url // identifies it in the picker, and to blame it for corrupt pieces
        val works = MutableStateFlow(false)
        lock.withLock { picker.incRefcountAll(source) }
        try {
            coroutineScope {
                val first = launch { askWebSeed(seed, turns, isFirst = true, works) }
                repeat(settings.getInt(IntSetting.URLSEED_PIPELINE_SIZE).coerceIn(1, MAX_WEB_SEED_REQUESTS) - 1) {
                    launch { askWebSeed(seed, turns, isFirst = false, works) }
                }
                first.join() // it ends when the seed is banned, and then the others end too
                coroutineContext.cancelChildren()
            }
        } finally {
            seed.close()
            nonCancellable {
                lock.withLock {
                    releaseSoloLocked(source)
                    picker.clearPeer(source)
                    picker.decRefcountAll(source)
                }
            }
        }
    }

    /**
     * Take a run of free blocks from the picker, fetch it as one range, hand the blocks in like a peer does,
     * and start again. The runs get longer while the server is fast. After a failure only the [isFirst] goes on.
     */
    private suspend fun askWebSeed(seed: WebSeed, turns: Turns, isFirst: Boolean, works: MutableStateFlow<Boolean>) {
        val source = seed.url
        var fails = 0
        var most = FIRST_WEB_SEED_REQUEST
        var asked = emptyList<PieceBlock>()
        try {
            while (!paused) {
                if (!isFirst) { val _ = works.first { it } }
                if (lock.withLock { source in bannedHosts }) return
                asked = emptyList()
                var start = TimeSource.Monotonic.markNow()
                val data = try {
                    // It picks when it has its turn: whoever waits must not keep blocks from the others.
                    turns.take {
                        start = TimeSource.Monotonic.markNow() // the wait for the turn says nothing about the server
                        val limit = webSeedLimit()
                        val blocks = lock.withLock { if (source in bannedHosts) emptyList() else pickRunLocked(source, minOf(most, limit) / blockSize) }
                        asked = blocks
                        val first = blocks.firstOrNull() ?: return@take null
                        seed.fetchBlock(first.pieceIndex, first.blockIndex * blockSize, blocks.sumOf(::blockLength))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lock.withLock {
                        for (block in asked) picker.abortDownload(block, source)
                        for (piece in asked.map { it.pieceIndex }.toSet()) if (soloPieces[piece] == source) soloPieces[piece] = null
                    }
                    works.value = false
                    most = FIRST_WEB_SEED_REQUEST
                    links.failures.record(Area.WEB_SEED, e, seed.url)
                    val message = redactUrls(e.message ?: e::class.simpleName ?: "request failed", seed.url)
                    alert(UrlSeedAlert(torrent.name, id, seed.url, message))
                    if (isFirst) delay(webSeedRetrySecs(++fails) * 1000)
                    continue
                }
                if (data == null) {
                    if (isFirst) seed.closeIdle()
                    delay(tickIntervalMs)
                    continue
                }
                fails = 0
                works.value = true
                limiter?.acquireDownload(data.size, torrentBandwidth)
                lock.withLock {
                    downloadedBytes += data.size
                    past.lastDownloadAt = epochSeconds()
                }
                val time = start.elapsedNow()
                if (time < 1.seconds) most *= 2 else if (time > 4.seconds) most /= 2
                most = most.coerceIn(blockSize, webSeedLimit())
                var at = 0
                for (block in asked) {
                    val length = blockLength(block)
                    storeBlock(source, source, block, data.copyOfRange(at, at + length))
                    at += length
                }
            }
        } finally {
            // no effect on the ones that did arrive
            nonCancellable { lock.withLock { for (block in asked) picker.abortDownload(block, source) } }
        }
    }

    /** The most bytes for one request. Without a word from the application it is less than in libtorrent, because a phone has little memory. */
    private fun webSeedLimit(): Int {
        val limit = settings.getInt(IntSetting.URLSEED_MAX_REQUEST_BYTES)
        return (if (settings.hasVal(IntSetting.URLSEED_MAX_REQUEST_BYTES)) limit else minOf(limit, USUAL_WEB_SEED_LIMIT)).coerceAtLeast(blockSize)
    }

    /** How long to leave a web seed alone after it has failed [fails] times in a row: longer each time, up to an hour. */
    internal fun webSeedRetrySecs(fails: Int): Long {
        val first = settings.getInt(IntSetting.URLSEED_WAIT_RETRY).coerceAtLeast(1).toLong()
        return (first * fails * fails).coerceAtMost(maxOf(first, TrackerBackoff.MAX_DELAY_SECS.toLong()))
    }

    /**
     * Up to [most] free blocks in a row, marked for [source]. They begin where the picker says, and can go on
     * into the pieces behind that. Hold `lock`.
     */
    private fun pickRunLocked(source: Any, most: Int): List<PieceBlock> {
        if (storageError != null || picker.isFinished()) return emptyList()
        val order = if (options.sequentialDownload) PiecePicker.OPTION_SEQUENTIAL else PiecePicker.OPTION_RAREST_FIRST
        val everything = Bitfield(numPieces).also { it.setAll() }.onlyCheckable().withoutSoloOfOthers(source)
        val run = ArrayList<PieceBlock>()

        fun take(block: PieceBlock): Boolean {
            if (run.size >= most || picker.numPeers(block) > 0) return false // a peer is already at it
            if (!picker.markAsDownloading(block, source)) return false
            claimSolo(block.pieceIndex, source)
            return run.add(block)
        }

        val picked = picker.pickPieces(everything, most, order, pickRandom, numPeers = peers.size + 1, requesterPeer = source)
        for (block in picked) {
            val previous = run.lastOrNull()
            if (previous != null && block != PieceBlock(previous.pieceIndex, previous.blockIndex + 1)) break
            if (!take(block)) break
        }
        while (true) {
            val last = run.lastOrNull() ?: break
            val next = last.pieceIndex + 1
            if (last.blockIndex + 1 < picker.blocksInPiece(last.pieceIndex) || next >= numPieces) break
            if (!everything.getBit(next) || picker.havePiece(next) || picker.isDownloading(next) || picker.piecePriority(next) == 0) break
            if (!(0 until picker.blocksInPiece(next)).all { take(PieceBlock(next, it)) }) break
        }
        return run
    }

    // --- the maintenance tick: stats, snubbing, timeouts, choking -----------------

    private suspend fun runTicks() {
        while (true) {
            delay(tickIntervalMs)
            onTick()
        }
    }

    private suspend fun onTick() {
        val cancels = ArrayList<Triple<PeerConnection, PieceBlock, Int>>()
        val sends = ArrayList<Pair<PeerContext, List<PieceBlock>>>()
        var sendKeepAlives = false
        var runChoke = false
        var runPex = false
        var closeUnused = false
        var stopSeeding = false
        var useless: PeerContext? = null
        lock.withLock {
            tickCounter++
            for (solo in soloPieces.entries) {
                val ctx = peers[solo.value as? PeerConnection ?: continue]
                // a peer that is not downloading its solo piece any more leaves it to the next one
                when {
                    ctx == null -> solo.setValue(null)
                    ctx.inflight.keys.any { it.pieceIndex == solo.key } -> ctx.soloTicks++
                    // it did its part, and we are not done with that
                    ctx.unstored.any { it.pieceIndex == solo.key } || picker.isPieceWritten(solo.key) -> {}
                    else -> {
                        solo.setValue(null)
                        ctx.soloTicks = 0
                        ctx.soloFailures++
                    }
                }
            }
            for (ctx in peers.values) {
                // ---- per-second stats + dynamic queue (peer_connection::second_tick)
                val payloadThisTick = ctx.stat.lastPayloadDownloaded()
                if (ctx.slowStart && !ctx.pc.theirChoking && ctx.prevTickPayload > 0 &&
                    ctx.prevTickPayload + SLOW_START_SLACK_BYTES >= payloadThisTick
                ) {
                    ctx.slowStart = false // the rate stopped climbing, so slow start is over
                }
                ctx.prevTickPayload = payloadThisTick
                ctx.stat.secondTick(tickIntervalMs.toInt())
                updateDesiredQueueSize(ctx)

                updateInterestLocked(ctx)
                if (ctx.pc.amInterested || ctx.pc.theirInterested) ctx.idleTicks = 0 else ctx.idleTicks++

                ctx.offerTicks++
                offerLocked(ctx)

                // ---- piece timeout → snub (second_tick → snub_peer)
                ctx.ticksSinceLastPiece++
                if (ctx.inflight.isNotEmpty() && ctx.ticksSinceLastPiece >= pieceTimeoutTicks) {
                    snubPeerLocked(ctx, cancels, sends)
                }
                // It holds up everyone else, so it may not take as long as it likes.
                if (ctx.snubbed || ctx.soloTicks > maxSoloTicks) giveUpSoloLocked(ctx, cancels)

                // ---- request_timeout sweep: recycle requests stuck too long
                val it = ctx.inflight.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    e.setValue(e.value + 1)
                    if (e.value > requestTimeoutTicks) {
                        picker.abortDownload(e.key, ctx.pc)
                        cancels.add(Triple(ctx.pc, e.key, blockLength(e.key)))
                        it.remove()
                    }
                }
            }
            // inactivity_timeout: whoever has no use for us, nor we for it, makes room for another peer
            if (peers.size >= maxPeers || connections?.isFull() == true) {
                useless = peers.values.filter { !it.leaving && it.idleTicks >= inactivityTicks }.maxByOrNull { it.idleTicks }
            }
            runChoke = tickCounter % chokeRoundEveryTicks == 0
            sendKeepAlives = tickCounter % KEEP_ALIVE_TICKS == 0
            runPex = tickCounter % pexIntervalTicks == 0
            closeUnused = tickCounter % closeUnusedTicks == 0

            past.tick(tickIntervalMs, state)
            if (runChoke && (picker.isSeeding() || peers.values.any { it.countedPieces.allSet() })) past.lastSeenCompleteAt = epochSeconds()

            // share-ratio / seed-time limits: pause once a finished torrent hits its cap
            if (state == TorrentState.SEEDING || state == TorrentState.FINISHED) {
                stopSeeding = SeedingLimits.shouldStopSeeding(
                    uploaded = uploadedBytes,
                    downloaded = downloadedBytes,
                    totalSize = if (options.shareRatioLimit == SeedingLimits.UNLIMITED) 0L else bytesHereLocked(),
                    seedingSeconds = past.finishedMs / 1000,
                    ratioLimitPerMille = options.shareRatioLimit,
                    seedTimeLimitSeconds = options.seedTimeLimitSeconds,
                )
            }
        }
        useless?.let { drop(it) }
        for ((ctx, blocks) in sends) sendRequests(ctx, blocks)
        for ((pc, b, len) in cancels) tell { pc.sendCancel(b.pieceIndex, b.blockIndex * blockSize, len) }
        // Blocks can become free without anybody noticing, as when a peer leaves. So whoever has
        // nothing to do is asked again, and everybody is when requests were given up just now.
        val idle = lock.withLock { peers.values.filter { cancels.isNotEmpty() || it.inflight.isEmpty() } }
        for (ctx in idle) maybeRequest(ctx)
        requestMissingHashes()
        if (sendKeepAlives) snapshotPeers().forEach { tell { it.pc.sendKeepAlive() } }
        // never let a throw here kill the maintenance tick (the loop would exit permanently)
        if (runChoke) links.failures.quietly(Area.INTERNAL) { runChokeRound() }
        if (runPex) links.failures.quietly(Area.INTERNAL) { runPexRound() }
        if (closeUnused) links.failures.quietly(Area.STORAGE) { disk.closeUnusedFiles(FILE_UNUSED_TIME) }
        // periodic tracker re-announce: any tracker whose interval has elapsed, plus the
        // once-only event=completed when this torrent first finishes.
        maybeReannounce()
        // Reached the share-ratio or seed-time limit. Not from here, because pausing waits for the tick.
        if (stopSeeding) work.launch { pause() }
    }

    /**
     * Port of `update_desired_queue_size`: snubbed → 1; otherwise during slow start
     * keep the grown value, after it derive the depth from the measured payload rate
     * (`request_queue_time` seconds' worth of blocks), clamped to
     * `[MIN_REQUEST_QUEUE, max_out_request_queue]`.
     */
    private fun updateDesiredQueueSize(ctx: PeerContext) {
        if (ctx.snubbed) {
            ctx.desiredQueueSize = 1
            return
        }
        if (!ctx.slowStart) {
            val rate = ctx.stat.downloadPayloadRate()
            ctx.desiredQueueSize = (requestQueueTimeSecs.toLong() * rate / blockSize).toInt()
        }
        // what the peer can take comes last, because it drops whatever is above that
        ctx.desiredQueueSize = minOf(maxOf(ctx.desiredQueueSize, MIN_REQUEST_QUEUE), ctx.mostRequests)
    }

    /** The live queue cap: end-game and snubbed peers trickle one block at a time. */
    private fun effectiveQueueSize(ctx: PeerContext): Int =
        if (ctx.endgameMode || ctx.snubbed) 1 else minOf(ctx.desiredQueueSize, ctx.mostRequests)

    /**
     * Port of `peer_connection::snub_peer`. Flags the peer and drops its queue to one.
     * Then, only when its newest stalled request *blocks a piece from completing* (no
     * free blocks remain in that piece), it requests a replacement first and aborts the
     * stalled block afterwards, so other peers can pick it. Requesting before aborting
     * stops the picker handing the same block straight back, the stall documented in
     * upstream's block-request-time-outs note.
     */
    private fun snubPeerLocked(
        ctx: PeerContext,
        cancels: MutableList<Triple<PeerConnection, PieceBlock, Int>>,
        sends: MutableList<Pair<PeerContext, List<PieceBlock>>>,
    ) {
        if (!ctx.snubbed) {
            ctx.snubbed = true
            ctx.slowStart = false
            alert(PeerSnubbedAlert(torrent.name, id, endpointLabel(ctx)))
        }
        ctx.desiredQueueSize = 1

        val newest = ctx.inflight.keys.lastOrNull() ?: return
        // still free blocks in that piece → it isn't blocking completion; leave it
        if (picker.numFreeBlocksIn(newest.pieceIndex) > 0) return

        // request a replacement before aborting (dqs briefly 2, like upstream)
        val replacement = pickRequestsLocked(ctx, queueCap = ctx.inflight.size + 1)
        if (replacement.isNotEmpty()) sends.add(ctx to replacement)

        picker.abortDownload(newest, ctx.pc)
        ctx.inflight.remove(newest)
        cancels.add(Triple(ctx.pc, newest, blockLength(newest)))
    }

    /** One tit-for-tat unchoke round, in which one of the slots is the rotating optimistic one. */
    internal suspend fun runChokeRound() {
        val refused = ArrayList<Pair<PeerContext, PeerMessage.Request>>()
        lock.withLock {
            chokeRoundCounter++
            val finished = picker.isFinished()
            val interested = peers.values.filter { it.pc.theirInterested }
            val rates = interested.associateWith { if (finished) it.roundUploaded else it.roundDownloaded }

            // rotate the optimistic pick every few rounds; otherwise keep the prior one
            val optimistic =
                if (chokeRoundCounter % optimisticEveryRounds == 0) {
                    interested.filter { it.amChoking }.randomOrNull()
                } else {
                    // if there is only one slot, it is not for a guess all the time
                    currentOptimistic?.takeIf { peers.containsKey(it.pc) && it.pc.theirInterested && uploadSlots != 1 }
                }
            currentOptimistic = optimistic

            val unchokeSet = Choker.chooseUnchoked(rates, uploadSlots, optimistic)
            for (ctx in peers.values) {
                val shouldUnchoke = ctx in unchokeSet
                if (shouldUnchoke && ctx.amChoking) {
                    ctx.amChoking = false
                    tell { ctx.pc.sendUnchoke() }
                } else if (!shouldUnchoke && !ctx.amChoking) {
                    ctx.amChoking = true
                    tell { ctx.pc.sendChoke() }
                    ctx.requests.mapTo(refused) { ctx to it }
                    ctx.requests.clear()
                }
                ctx.roundDownloaded = 0
                ctx.roundUploaded = 0
            }
        }
        for ((ctx, request) in refused) rejectRequest(ctx, request)
    }

    // --- per-peer connection lifecycle -------------------------------------------

    private suspend fun runPeer(dial: Dial) {
        var peer = dial.peer
        if (dial.discovered && settings.getBool(BoolSetting.SSRF_MITIGATION) && PeerAddress.parseOrNull(peer.host) == null) {
            // A name from someone else: find out where it leads before anything is sent there.
            val host = try {
                withTimeoutOrNull(connectTimeoutMs) { network.resolveChecked(peer.host, Traffic.PEER, Destinations::isPeer) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BlockedDestinationException) {
                links.failures.record(Area.PEER_CONNECT, e)
                dial.isBlocked = true
                alertBlocked(peer, PeerBlockReason.SSRF_MITIGATION)
                return
            } catch (e: Exception) {
                links.failures.record(Area.PEER_CONNECT, e)
                return
            }
            if (host == null) {
                links.failures.record(Area.PEER_CONNECT, FailureKind.NAME_LOOKUP, "the lookup took too long")
                return
            }
            peer = HostPort(host, peer.port)
        }
        if ((links.ipFilter() ?: ipFilter)?.blocks(peer.host) == true) {
            dial.isBlocked = true
            alertBlocked(peer, PeerBlockReason.IP_FILTER)
            return // blocklisted peer
        }
        if (lock.withLock { rememberEndpointLocked(peer); identityOf(peer.host) in bannedHosts }) return
        // out_enc_policy: encrypted first, and plaintext over a new connection if a peer that can be
        // reached does not know about encryption.
        val attempts = when (outEncPolicy) {
            EncPolicy.PE_DISABLED -> listOf(false)
            EncPolicy.PE_FORCED -> listOf(true)
            else -> listOf(true, false)
        }
        for (encrypted in attempts) if (!tryPeer(peer, dial, encrypted)) return
    }

    /** Connect to [peer] and stay with it. True if another attempt in another way is worth it. */
    private suspend fun tryPeer(peer: HostPort, offered: Dial, encrypted: Boolean): Boolean {
        val permit = links.halfOpen.acquire(this, isDownload = idleState == TorrentState.DOWNLOADING, offered.isRetry)
        var transport: PeerTransport? = null
        try {
            transport = dial(peer, offered) ?: return false
            val stream = if (encrypted) encrypt(transport.stream) ?: return true else transport.stream
            val pc = newConnection(stream)
            val onSettled = {
                permit.release()
                offered.settledAt = nowSecs()
            }
            runConnectedPeer(PeerContext(pc, transport.close, transport.kind, peer, offered.peer), onSettled) { pc.performHandshake() }
            return false
        } finally {
            permit.release()
            nonCancellable { transport?.let { links.failures.quietly(Area.PEER) { it.close() } } }
        }
    }

    /** Null if the peer does not manage the encryption handshake in time. */
    private suspend fun encrypt(stream: ByteStream): ByteStream? {
        try {
            withTimeoutOrNull(handshakeTimeoutMs) { Mse.initiate(stream, infoHash, allowedEncLevel = allowedEncLevel) }?.let { return it }
            links.failures.record(Area.PEER_HANDSHAKE, FailureKind.TIMEOUT, "no answer to the encryption handshake")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            links.failures.record(Area.PEER_HANDSHAKE, e)
        }
        return null
    }

    private fun newConnection(stream: ByteStream) = PeerConnection(
        stream, infoHash, peerId, numPieces, hasV2, torrent.id.upgradeHash, dhtPort() != 0, writeTimeoutMs = peerTimeoutMs, readTimeoutMs = peerTimeoutMs,
    )

    /** Null if [peer] cannot be reached. */
    private suspend fun dial(peer: HostPort, offered: Dial): PeerTransport? = try {
        val timeout = if (links.halfOpen.isCrowded) minOf(connectTimeoutMs, BUSY_CONNECT_TIMEOUT_MS) else connectTimeoutMs
        network.connectToPeer(peer, utp, settings, timeout, only = offered.worked).also { offered.worked = it.kind }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        offered.worked = null
        val failure = links.failures.record(Area.PEER_CONNECT, e)
        if (failedCallLimit.allow()) alert(PeerConnectFailedAlert(torrent.name, id, peer.label(), errorMessage = failure.message))
        null
    }

    /** Inbound TCP peer: the engine's accept loop read the [remote] handshake off [conn]. */
    internal suspend fun acceptInbound(conn: TcpConnection, remote: Handshake) =
        acceptInbound(conn.asByteStream(), { conn.close() }, remote)

    /**
     * Inbound peer over any transport (TCP or µTP). [stream] must be positioned just
     * past the remote's 68-byte handshake; [close] tears the transport down.
     */
    internal suspend fun acceptInbound(stream: ByteStream, close: suspend () -> Unit, remote: Handshake) =
        acceptInbound(stream, close, remote, if (stream is UtpStream) UTP else TCP, onSettled = {})

    /**
     * [onSettled] is called as soon as the peer is either one of ours or turned away. This returns
     * when the connection is over.
     */
    internal suspend fun acceptInbound(stream: ByteStream, close: suspend () -> Unit, remote: Handshake, transport: String, onSettled: () -> Unit) {
        try {
            val scope = activity
            if (scope == null || !checked) return
            joinOrCancel(
                scope.launch {
                    val pc = newConnection(stream)
                    runConnectedPeer(PeerContext(pc, close, transport), onSettled) { pc.completeInboundHandshake(remote) }
                },
            )
        } finally {
            onSettled()
            nonCancellable { links.failures.quietly(Area.PEER) { close() } }
        }
    }

    /** Whoever calls this closes the transport afterwards. */
    private suspend fun runConnectedPeer(ctx: PeerContext, onSettled: () -> Unit, handshake: suspend () -> Unit) {
        val pc = ctx.pc
        var isKnown = false
        var reason = "connection closed"
        try {
            if (withTimeoutOrNull(handshakeTimeoutMs) { handshake() } == null) {
                links.failures.record(Area.PEER_HANDSHAKE, FailureKind.TIMEOUT, "no answer to the handshake")
                return
            }
            isKnown = true
            pc.withWriter { runAdmittedPeer(ctx, onSettled) }
        } catch (e: CancellationException) {
            // structured-concurrency cancellation must propagate (rethrown after cleanup
            // in finally); never swallow it.
            throw e
        } catch (e: Exception) {
            // It may have hung up while we were sending to it, and that is no failure.
            if (!isKnown || !e.isHangUp()) {
                reason = links.failures.record(if (isKnown) Area.PEER else Area.PEER_HANDSHAKE, e).message
            }
        } finally {
            // per-peer cleanup runs even on cancellation/exception: drop the peer from every
            // index and release the picker refcounts it held.
            val wasMember = nonCancellable { lock.withLock {
                val present = peers.remove(pc) != null
                if (currentOptimistic === ctx) currentOptimistic = null
                // what it still owed us is free for the others
                releaseInflightLocked(ctx)
                for (block in ctx.unstored) picker.markAsCanceled(block)
                ctx.unstored.clear()
                picker.clearPeer(pc)
                picker.decRefcount(ctx.countedPieces, pc)
                releaseSoloLocked(pc)
                val _ = treeLock.withLock { roots?.picker?.onPeerGone(pc) }
                if (ctx.countsAsConnection) part?.release()
                present
            } }
            pc.disconnect()
            if (wasMember) {
                roomSignal.signal()
                alert(PeerDisconnectedAlert(torrent.name, id, endpointLabel(ctx), socketType = ctx.transport, errorMessage = reason))
            }
        }
    }

    /** Admit [ctx] if there is room, introduce ourselves, and handle what it sends until it is gone. */
    private suspend fun runAdmittedPeer(ctx: PeerContext, onSettled: () -> Unit) {
        val pc = ctx.pc
        var replaced: PeerContext? = null
        val added = try {
            lock.withLock {
                // errors::self_connection and errors::duplicate_peer_id
                if (paused || ctx.host in bannedHosts || pc.isSelfConnect) return@withLock false
                val same = peers.values.filter { !it.leaving && it.pc.remotePeerId == pc.remotePeerId }
                if (same.any { !canStayWith(ctx, it) && !takesPrecedence(ctx, it) }) return@withLock false
                val other = same.firstOrNull { !canStayWith(ctx, it) }
                // per-torrent connection cap (max_connections): reject once we're full
                if (other == null && peers.size >= maxPeers) return@withLock false
                if (other != null) {
                    ctx.countsAsConnection = other.countsAsConnection
                    other.countsAsConnection = false
                    other.leaving = true
                    releaseInflightLocked(other)
                    replaced = other
                } else {
                    if (!sharesAddress(ctx)) return@withLock false
                    // connections_limit: only a peer that has shown who it is takes one of these
                    if (part?.tryAcquire() == false) return@withLock false
                    ctx.countsAsConnection = part != null
                }
                peers[pc] = ctx
                ctx.offered?.let(dialing::remove)
                // What we have comes before any other message, so nobody else may send to it first.
                // super-seeding: advertise "have none" then hand out a single rarest piece.
                if (isSuperSeedingLocked()) {
                    ctx.shown = Bitfield(numPieces)
                    pc.sendAvailability(Bitfield(numPieces))
                    offerLocked(ctx)
                } else {
                    pc.sendAvailability(verified)
                }
                true
            }
        } finally {
            onSettled()
            // Also when the new one has broken in the middle of this. The old one has given up its place already.
            nonCancellable { replaced?.let { drop(it) } }
        }
        if (!added) return
        alert(
            PeerConnectAlert(
                torrent.name, id, endpointLabel(ctx),
                direction = if (ctx.reachable != null) PeerConnectDirection.OUT else PeerConnectDirection.IN,
                socketType = ctx.transport,
            ),
        )
        // BEP-5: advertise our DHT listen port to a DHT-capable peer. It comes after the
        // availability, which BEP 6 wants first.
        val dhtPort = dhtPort()
        if (pc.supportsDht && dhtPort != 0) pc.sendPort(dhtPort)
        if (pc.supportsExtended) {
            pc.sendExtended(
                ExtensionHandshake.HANDSHAKE_ID,
                ExtensionHandshake.build(
                    metadataSize = if (torrent.isPrivate) null else torrent.infoSize.toLong(),
                    clientVersion = settings.clientName(),
                    listenPort = if (anonymous()) null else links.advertisedPort?.invoke() ?: listenPort,
                    supportUtPex = usesPex,
                    requestQueue = maxInRequestQueue,
                    supportUtMetadata = !torrent.isPrivate,
                ),
            )
        }
        coroutineScope {
            // The disk, the hashes and the rate limits take their time, and the peer's other
            // messages do not wait for them.
            val serving = launch {
                launch { serveQuestions(ctx) }
                serveRequests(ctx)
            }
            val storing = launch { storeBlocks(ctx) }
            try {
                pc.receiveLoop { msg -> handleMessage(ctx, msg) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: PeerWireException) {
                throw e
            } catch (e: Exception) {
                if (!e.isHangUp()) links.failures.record(Area.INTERNAL, e)
                // It has hung up. It may still be reading, and what it sent before counts.
                lock.withLock {
                    ctx.leaving = true
                    releaseInflightLocked(ctx)
                }
                ctx.arrived.close()
                ctx.requestSignal.close()
                val _ = ctx.questions.close()
                if (!ctx.dropped) {
                    val _ = withTimeoutOrNull(FAREWELL_MS) {
                        serving.join()
                        pc.flush()
                    }
                }
                serving.cancel()
                storing.join()
            }
            serving.cancel()
            storing.cancel()
        }
    }

    /**
     * Whether there may be one more peer with the address of [ctx]. Otherwise one host could take all the places
     * in a torrent. Our own machine may. Hold `lock`.
     */
    private fun sharesAddress(ctx: PeerContext): Boolean {
        if (allowsManyPerHost) return true
        val address = canonicalAddress(ctx.host) ?: return true
        if (address == "::1" || address.startsWith("127.")) return true
        val group = hostGroup(address)
        return peers.values.count { !it.leaving && hostGroup(canonicalAddress(it.host) ?: it.host) == group } < MAX_PEERS_PER_HOST
    }

    /** Whatever [ctx] still owes us is free for the others. Hold `lock`. */
    private fun releaseInflightLocked(ctx: PeerContext) {
        for (block in ctx.inflight.keys) picker.abortDownload(block, ctx.pc)
        ctx.inflight.clear()
    }

    /**
     * Whether [new] takes the place of [old], a connection to the same peer. If two peers call each
     * other at the same moment, both have to keep the same one of the two connections, or none is
     * left. That is the one that was begun by the peer with the greater id. If both came from the
     * same side, that is the older one.
     */
    private fun takesPrecedence(new: PeerContext, old: PeerContext): Boolean {
        val theirs = new.pc.remotePeerId ?: return false
        val oursIsNew = new.reachable != null
        if (oursIsNew == (old.reachable != null)) return false
        return oursIsNew == peerId > theirs
    }

    /**
     * Whether we have both [new] and [old], which have the same peer id, if one of them was begun by
     * us and the other was not. From different addresses they need not be the same peer, because a
     * stranger can give itself any id, and must not push out another one with it. If they are the
     * same, it may see only one address of ours. It ends one of the two then, and we must not end the other.
     */
    private fun canStayWith(new: PeerContext, old: PeerContext): Boolean =
        (new.reachable != null) != (old.reachable != null) && hostOf(new.pc.remoteAddress) != hostOf(old.pc.remoteAddress)

    /** Close the connection from our side. */
    private suspend fun drop(ctx: PeerContext) {
        ctx.dropped = true
        ctx.pc.disconnect()
        links.failures.quietly(Area.PEER) { ctx.close() }
    }

    /** The UDP port of our DHT node, or 0 when this torrent has nothing to do with the DHT. */
    private fun dhtPort(): Int = if (usesDht) links.dhtPort() else 0

    /**
     * Bring the picker's availability counts in line with what this peer has now. The
     * counts remember nothing about who raised them, so [PeerContext.countedPieces] records
     * exactly what was counted for this peer: repeating a message then changes nothing, and
     * a disconnect takes back precisely what was added. Hold `lock`.
     */
    private fun syncAvailabilityLocked(ctx: PeerContext) {
        picker.decRefcount(ctx.countedPieces, ctx.pc)
        ctx.countedPieces = ctx.pc.theirBitfield
        picker.incRefcount(ctx.countedPieces, ctx.pc)
    }

    private suspend fun handleMessage(ctx: PeerContext, msg: PeerMessage) {
        if (msg.isFastExtension && !ctx.pc.supportsFast) {
            throw ProtocolException("peer sent message ${msg.id} without negotiating the fast extension")
        }
        when (msg) {
            // the connection has already applied these to theirBitfield, or ignored a repeat
            is PeerMessage.Bitfield, PeerMessage.HaveAll, PeerMessage.HaveNone -> {
                if (ctx.saidWhatItHas) return // nothing has changed, and counting again is work for every piece
                ctx.saidWhatItHas = true
                lock.withLock {
                    syncAvailabilityLocked(ctx)
                    updateInterestLocked(ctx)
                    offerLocked(ctx) // it may have the piece that it was offered already
                }
                maybeRequest(ctx)
                requestHashes(ctx)
            }
            is PeerMessage.Have -> {
                if (msg.piece >= numPieces) throw ProtocolException("peer has piece ${msg.piece} of $numPieces")
                lock.withLock {
                    if (!ctx.countedPieces[msg.piece]) {
                        ctx.countedPieces.setBit(msg.piece)
                        picker.incRefcount(msg.piece, ctx.pc)
                        if (!ctx.pc.amInterested && !picker.havePiece(msg.piece)) updateInterestLocked(ctx)
                        offerLocked(ctx)
                    }
                }
                maybeRequest(ctx)
            }
            PeerMessage.Unchoke -> maybeRequest(ctx)
            is PeerMessage.Piece -> onBlockReceived(ctx, msg)
            PeerMessage.Interested -> onInterested(ctx)
            is PeerMessage.Request -> onRequest(ctx, msg)
            is PeerMessage.Cancel -> onCancel(ctx, msg)
            is PeerMessage.Extended -> handleExtended(ctx, msg)
            is PeerMessage.RejectRequest -> onRejectRequest(ctx, msg)
            is PeerMessage.AllowedFast -> {
                if (msg.piece in 0 until numPieces) {
                    val _ = lock.withLock { ctx.allowedFast.add(msg.piece) }
                    maybeRequest(ctx) // we may now request this piece even while choked
                }
            }
            is PeerMessage.Suggest -> {
                // a hint, so one that names no piece we could want is dropped (incoming_suggest)
                if (msg.piece < numPieces) {
                    lock.withLock { rememberSuggestionLocked(ctx, msg.piece) }
                    maybeRequest(ctx)
                }
            }
            is PeerMessage.Port -> {
                // BEP-5: feed a DHT-capable peer's advertised UDP node to the engine DHT.
                // It has one, so saying it again and again is not worth any work.
                if (usesDht && ctx.pc.supportsDht && msg.port in 1..0xffff && !ctx.namedDhtPort) {
                    ctx.namedDhtPort = true
                    ctx.reachable?.let { links.onDhtPort(it.host, msg.port) }
                }
            }
            is PeerMessage.Hashes -> onHashes(ctx, msg)
            is PeerMessage.HashReject -> if (treeLock.withLock { roots?.picker?.onHashReject(ctx.pc, msg, nowMs()) } == true) requestHashes(ctx)
            is PeerMessage.HashRequest -> if (!ctx.questions.trySend { serveHashRequest(ctx, msg) }.isSuccess) refuseHashes(ctx, msg)
            else -> {} // choke is applied by the connection
        }
    }

    /**
     * Tell [ctx] whether it has something for us, if that has changed (`peer_connection::do_update_interest`).
     * What we want and have changes in many places, so [onTick] calls this for everyone. Hold `lock`.
     */
    private suspend fun updateInterestLocked(ctx: PeerContext) {
        if (ctx.leaving) return
        val isInteresting = picker.lacksAnyOf(ctx.countedPieces)
        if (isInteresting == ctx.pc.amInterested) return
        tell { if (isInteresting) ctx.pc.sendInterested() else ctx.pc.sendNotInterested() }
    }

    /** Keep the newest `max_suggest_pieces` suggestions for pieces we still lack. Hold `lock`. */
    private fun rememberSuggestionLocked(ctx: PeerContext, piece: Int) {
        if (maxSuggestPieces <= 0 || picker.havePiece(piece)) return
        ctx.suggested.remove(piece)
        ctx.suggested.add(piece)
        if (ctx.suggested.size > maxSuggestPieces) ctx.suggested.remove(ctx.suggested.first())
    }

    /**
     * Inbound `hash_request` (BEP-52, id 21): a peer wants the hashes of pieces or blocks, with a proof
     * that they belong to the file. Mirrors `bt_peer_connection::on_hash_request`. We only send hashes
     * that lead to the root of the file, and a `hash_reject` if we do not have them.
     */
    private suspend fun serveHashRequest(ctx: PeerContext, msg: PeerMessage.HashRequest) {
        val hashes = roots?.let { hashesFor(ctx, it, msg) } ?: return refuseHashes(ctx, msg)
        limiter?.acquireUpload(hashes.size * Sha256Hash.SIZE, torrentBandwidth)
        tell {
            ctx.pc.sendHashes(
                PeerMessage.Hashes(
                    msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers,
                    hashes.map { it.toByteArray() },
                ),
            )
        }
    }

    private suspend fun refuseHashes(ctx: PeerContext, msg: PeerMessage.HashRequest) = tell {
        ctx.pc.sendHashReject(PeerMessage.HashReject(msg.piecesRoot, msg.baseLayer, msg.index, msg.length, msg.proofLayers))
    }

    /**
     * Answer what [ctx] asks for besides blocks, one after the other. It waits for the upload limit, and the
     * peer's other messages must not wait for that.
     */
    private suspend fun serveQuestions(ctx: PeerContext) {
        for (answer in ctx.questions) answer()
    }

    private suspend fun hashesFor(ctx: PeerContext, roots: PieceRoots, msg: PeerMessage.HashRequest): List<Sha256Hash>? {
        treeLock.withLock { roots.answer(msg) }?.let { return it }
        // We do not keep the hashes of blocks, so this means reading a piece. As with blocks, not for everyone.
        val piece = roots.pieceToHash(msg) ?: return null
        if (lock.withLock { ctx.amChoking || !picker.havePiece(piece) }) return null
        val blocks = try {
            hashingForPeers.withLock {
                hashedForPeers[piece] ?: run {
                    if (!ctx.hashLimit.allow()) return null
                    disk.hashPiece(piece).v2Leaves.also {
                        hashedForPeers[piece] = it
                        if (hashedForPeers.size > MAX_HASHED_PIECES) hashedForPeers.remove(hashedForPeers.keys.first())
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            links.failures.record(Area.STORAGE, e)
            return null
        }
        return treeLock.withLock { roots.answer(msg, blocks) } ?: run {
            // it is damaged on the disk, and may be repaired
            hashingForPeers.withLock { val _ = hashedForPeers.remove(piece) }
            null
        }
    }

    /** One piece at a time, so that the questions of peers do not keep the disk busy. */
    private val hashingForPeers = Mutex()

    /** The hashes of the blocks of the last pieces that peers asked for. Guarded by [hashingForPeers]. */
    private val hashedForPeers = LinkedHashMap<Int, List<Sha256Hash>>()

    /**
     * Ask [ctx] for hashes that we need, see [checkable]. Only for pieces that it has, because then it
     * must have had the hashes to check them.
     */
    private suspend fun requestHashes(ctx: PeerContext) {
        val roots = roots ?: return
        if (checkable == null || paused || storageError != null || !(ctx.pc.supportsV2 || !torrent.isV1)) return
        while (true) {
            val request = lock.withLock {
                if (peers[ctx.pc] !== ctx || ctx.leaving) return
                treeLock.withLock {
                    roots.picker.pick(ctx.pc, nowMs()) { ctx.countedPieces[it] && !picker.havePiece(it) && picker.piecePriority(it) > 0 }
                }
            } ?: return
            try {
                ctx.pc.sendHashRequest(request)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { // the peer is gone, see [tell]
                treeLock.withLock { roots.picker.onPeerGone(ctx.pc) }
                return
            }
        }
    }

    /** Requests that got no answer are given up, and then everyone is asked again. */
    private suspend fun requestMissingHashes() {
        if (checkable == null) return
        val peers = snapshotPeers()
        val failures = treeLock.withLock {
            val picker = roots?.picker ?: return
            picker.expire(nowMs())
            peers.associateWith { picker.failuresOf(it.pc) }
        }
        // First those that have not kept us waiting yet.
        for (ctx in peers.sortedBy(failures::getValue)) requestHashes(ctx)
    }

    /**
     * Inbound `reject_request` (BEP-6): the peer refused a block we asked for. Re-queue it so the picker can hand it to another peer (`peer_connection::incoming_reject_request`).
     */
    private suspend fun onRejectRequest(ctx: PeerContext, msg: PeerMessage.RejectRequest) {
        if (msg.begin % blockSize != 0) return
        val block = PieceBlock(msg.piece, msg.begin / blockSize)
        val askAgain = lock.withLock {
            if (ctx.inflight.remove(block) == null) return
            picker.abortDownload(block, ctx.pc)
            // whatever it offered before, it does not give this piece
            if (ctx.pc.theirChoking) ctx.allowedFast.remove(msg.piece)
            ctx.suggested.remove(msg.piece)
            if (soloPieces[msg.piece] == ctx.pc) {
                soloPieces[msg.piece] = null
                ctx.soloFailures++ // so that others come first
            }
            ++ctx.rejectsInARow <= MAX_REJECTS_IN_A_ROW
        }
        // A peer that refuses everything would keep us both busy. The tick gives it another chance.
        if (askAgain) maybeRequest(ctx)
    }

    /** The answer to [requestHashes]. */
    private suspend fun onHashes(ctx: PeerContext, msg: PeerMessage.Hashes) {
        val roots = roots ?: return
        if (!treeLock.withLock { roots.onHashes(ctx.pc, msg, nowMs()) }) return
        adoptConfirmed()
        updateIdleState()
        requestHashes(ctx)
        for (other in snapshotPeers()) maybeRequest(other) // there are more pieces to choose from
    }

    private fun isSuperSeedingLocked(): Boolean = options.superSeeding && picker.isSeeding()

    /**
     * Super-seeding (`torrent::superseed_picking`): offer [ctx] a piece that it does not know we have, unless
     * it still has to get the last one. A piece that nobody was offered comes first, and of those the rarest.
     * Once super-seeding is over, it hears about all pieces. Hold `lock`.
     */
    private suspend fun offerLocked(ctx: PeerContext) {
        val shown = ctx.shown ?: return
        if (!isSuperSeedingLocked()) {
            ctx.shown = null
            ctx.offer = -1
            val others = (0 until numPieces).filter { verified[it] && !shown[it] && !ctx.countedPieces[it] }
            for (some in others.chunked(HAVES_AT_ONCE)) {
                // It does not hear of them if it has asked too much, but then it does not listen either.
                val _ = ctx.questions.trySend { tell { ctx.pc.sendHaves(some) } }
            }
            return
        }
        if (ctx.countedPieces.allSet()) return
        val isPending = ctx.offer >= 0 && !ctx.countedPieces[ctx.offer]
        if (isPending && (ctx.pc.theirInterested || ctx.offerTicks < unwantedOfferTicks)) return
        val known = shown.copy()
        for (piece in 0 until numPieces) if (ctx.countedPieces[piece]) known.setBit(piece)
        val offered = peers.values.mapTo(HashSet()) { it.offer }
        val best = picker.rarestToOffer(known, pickRandom) { it in offered }.takeIf { it >= 0 } ?: picker.rarestToOffer(known, pickRandom) { false }
        if (best < 0) return
        ctx.offer = best
        ctx.offerTicks = 0
        shown.setBit(best)
        tell { ctx.pc.sendHave(best) }
    }

    /** Fast-path unchoke: if there's a free upload slot, unchoke an interested peer at once. */
    private suspend fun onInterested(ctx: PeerContext) {
        lock.withLock {
            if (!ctx.amChoking || (uploadSlots >= 0 && peers.values.count { !it.amChoking } >= uploadSlots)) return
            ctx.amChoking = false
            tell { ctx.pc.sendUnchoke() }
        }
    }

    /** Queue a peer's request for [serveRequests], or refuse it. Choked peers get nothing. */
    private suspend fun onRequest(ctx: PeerContext, request: PeerMessage.Request) {
        // --- inbound REQUEST validation (peer_connection::on_request) ---
        // out-of-range piece, negative/zero/oversized length, or a window that runs past the
        // piece are protocol violations. Refuse them and (for the bad ones) disconnect.
        if (request.piece < 0 || request.piece >= numPieces ||
            request.begin < 0 || request.length <= 0 ||
            request.length > blockSize || request.length > MAX_REQUEST_LENGTH
        ) {
            drop(ctx)
            alert(PeerErrorAlert(torrent.name, id, endpointLabel(ctx), errorMessage = "invalid request"))
            return
        }
        val pieceSize = torrent.storage.pieceSize(request.piece)
        // subtraction, because begin + length can wrap; both are non-negative here
        if (request.length > pieceSize - request.begin) {
            drop(ctx)
            alert(PeerErrorAlert(torrent.name, id, endpointLabel(ctx), errorMessage = "request past end of piece"))
            return
        }

        val outcome = lock.withLock {
            when {
                ctx.amChoking || !picker.havePiece(request.piece) -> RequestOutcome.REFUSED
                // per-peer cap on outstanding inbound requests (max_allowed_in_request_queue)
                // The handshake told the peer. One that does not listen at all is not worth it.
                ctx.requests.size >= maxInRequestQueue ->
                    if (++ctx.excessRequests > maxInRequestQueue) RequestOutcome.FLOOD else RequestOutcome.REFUSED
                else -> RequestOutcome.QUEUED.also {
                    ctx.excessRequests = 0
                    ctx.requests.addLast(request)
                }
            }
        }
        when (outcome) {
            RequestOutcome.QUEUED -> ctx.requestSignal.signal()
            // refuse, out loud if the peer negotiated BEP 6
            RequestOutcome.REFUSED -> rejectRequest(ctx, request)
            RequestOutcome.FLOOD -> {
                drop(ctx)
                alert(PeerErrorAlert(torrent.name, id, endpointLabel(ctx), errorMessage = "request flood"))
            }
        }
    }

    private enum class RequestOutcome { QUEUED, REFUSED, FLOOD }

    /** The peer does not want a block any more. BEP 6 wants an answer to that as well. */
    private suspend fun onCancel(ctx: PeerContext, msg: PeerMessage.Cancel) {
        val request = PeerMessage.Request(msg.piece, msg.begin, msg.length)
        val waiting = lock.withLock {
            // the one being served is refused by [serveRequests], unless it is out already
            if (ctx.serving == request) ctx.servingCancelled = true
            ctx.requests.remove(request)
        }
        if (waiting) rejectRequest(ctx, request)
    }

    /** Upload: answer the queued requests of [ctx], one after the other. */
    private suspend fun serveRequests(ctx: PeerContext) {
        while (true) {
            val request = lock.withLock {
                ctx.requests.removeFirstOrNull().also {
                    ctx.serving = it
                    ctx.servingCancelled = false
                }
            }
            if (request == null) {
                if (ctx.requestSignal.receiveCatching().isClosed) return
                continue
            }
            serveBlock(ctx, request)
        }
    }

    private suspend fun serveBlock(ctx: PeerContext, request: PeerMessage.Request) {
        fun stillWanted() = !ctx.amChoking && !ctx.servingCancelled
        val block = try {
            disk.read(request.piece, request.begin, request.length)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            rejectRequest(ctx, request)
            storageFailed("file_read", "disk read failed: ${e.message}", e, fileAt(request.piece, request.begin, request.length)) // the peers would only ask again
            return
        }
        if (stillWanted()) limiter?.acquireUpload(block.size, torrentBandwidth) // upload rate limit
        if (!ctx.pc.sendPiece(request.piece, request.begin, block, ::stillWanted)) {
            rejectRequest(ctx, request)
            return
        }
        lock.withLock {
            uploadedBytes += block.size
            past.lastUploadAt = epochSeconds()
            ctx.roundUploaded += block.size
            ctx.stat.sentBytes(block.size, PIECE_MESSAGE_OVERHEAD)
        }
    }

    /** Refuse [request]. BEP 3 has no message for that, so without BEP 6 it is silently dropped. */
    private suspend fun rejectRequest(ctx: PeerContext, request: PeerMessage.Request) {
        if (!ctx.pc.supportsFast) return
        tell { ctx.pc.sendRejectRequest(request.piece, request.begin, request.length) }
    }

    /** A short endpoint label for alerts; the dialed endpoint when known, else the wire address. */
    private fun endpointLabel(ctx: PeerContext): String =
        ctx.reachable?.label() ?: ctx.pc.remoteAddress

    private suspend fun onBlockReceived(ctx: PeerContext, msg: PeerMessage.Piece) {
        if (paused || storageError != null) return // asked for before the torrent stopped
        // --- received PIECE validation (peer_connection::incoming_piece) ---
        // piece in range, block-aligned begin, expected block length, and the (piece,begin)
        // must be an outstanding request to THIS peer. Otherwise ignore (no finish, no write).
        if (msg.piece < 0 || msg.piece >= numPieces || msg.begin < 0 || msg.begin % blockSize != 0) return
        val block = PieceBlock(msg.piece, msg.begin / blockSize)
        if (block.blockIndex < 0 || block.blockIndex >= picker.blocksInPiece(msg.piece)) return
        if (msg.block.size != blockLength(block)) return
        val alsoAsked = lock.withLock {
            if (ctx.inflight.remove(block) == null) return // unsolicited or already-cancelled block, so drop it
            downloadedBytes += msg.block.size
            past.lastDownloadAt = epochSeconds()
            ctx.roundDownloaded += msg.block.size
            ctx.stat.receivedBytes(msg.block.size, PIECE_MESSAGE_OVERHEAD)
            ctx.ticksSinceLastPiece = 0
            if (ctx.snubbed) alert(PeerUnsnubbedAlert(torrent.name, id, endpointLabel(ctx)))
            ctx.snubbed = false
            ctx.rejectsInARow = 0
            // Taken from now on, however long it waits for the disk, so that nobody asks for it again.
            claimLocked(block, ctx.pc)?.also { ctx.unstored.add(block) }
        }
        if (alsoAsked != null) {
            sendCancels(block, alsoAsked)
            val _ = ctx.arrived.trySend(ArrivedBlock(block, msg.block))
        }
        maybeRequest(ctx)
    }

    /** Store the blocks that came from [ctx], one after the other, as fast as the download limit allows. */
    private suspend fun storeBlocks(ctx: PeerContext) {
        for (arrived in ctx.arrived) {
            if (lock.withLock { ctx.host !in bannedHosts }) limiter?.acquireDownload(arrived.data.size, torrentBandwidth)
            val wanted = lock.withLock {
                // Slow start: every block grows the pipeline by one. Not when it arrives, because
                // then the queue would grow at the speed of the peer, whatever our limit is.
                if (ctx.slowStart && ctx.desiredQueueSize < ctx.mostRequests) ctx.desiredQueueSize++
                val wanted = !paused && storageError == null && ctx.host !in bannedHosts
                if (!wanted && ctx.unstored.remove(arrived.block)) picker.markAsCanceled(arrived.block)
                wanted
            }
            if (wanted) writeBlock(ctx.pc, ctx.host, arrived.block, arrived.data, ctx.unstored)
            maybeRequest(ctx) // there is room for another one
        }
    }

    /**
     * Take [block] for [requester], who has delivered it, or null if somebody else did before.
     * The result is who was also asked for it, and gets a cancel (`torrent::cancel_block`).
     * Hold `lock`.
     */
    private fun claimLocked(block: PieceBlock, requester: Any): List<PeerContext>? {
        if (picker.havePiece(block.pieceIndex) || picker.isDownloaded(block)) return null
        // almost always nobody else, and then there is no need to look at every peer
        val asked = picker.numPeers(block)
        val isOnlyOne = asked == 0 || asked == 1 && picker.getDownloader(block) == requester
        picker.markAsWriting(block, requester)
        if (isOnlyOne) return emptyList()
        return peers.values.filter { it.inflight.remove(block) != null }
    }

    private suspend fun sendCancels(block: PieceBlock, to: List<PeerContext>) {
        for (other in to) tell {
            other.pc.sendCancel(block.pieceIndex, block.blockIndex * blockSize, blockLength(block))
        }
    }

    /** A block from a source that is no peer. It is dropped if someone else delivered it first. */
    private suspend fun storeBlock(source: Any, host: String, block: PieceBlock, data: ByteArray) = nonCancellable {
        val alsoAsked = lock.withLock { claimLocked(block, source) } ?: return@nonCancellable
        sendCancels(block, alsoAsked)
        writeBlock(source, host, block, data)
    }

    /**
     * Write a block that [requester] has delivered and [claimLocked] has taken, and verify its
     * piece if that completes it. [host] is who gets the blame when it does not match. The block
     * leaves [unstored] together with the claim.
     *
     * Once begun this goes on to the end, even if the peer leaves or the torrent pauses. Nobody
     * else would finish the block, or check the piece that it completes.
     */
    private suspend fun writeBlock(
        requester: Any,
        host: String,
        block: PieceBlock,
        data: ByteArray,
        unstored: MutableSet<PieceBlock>? = null,
    ) = nonCancellable {
        val piece = block.pieceIndex
        // disk-write safety: only mark the block FINISHED *after* the write succeeds. On a
        // write failure free it (markAsCanceled), so the picker can hand it out again after a
        // resume, and stop the torrent. Never advance the piece on un-persisted data.
        try {
            disk.write(piece, block.blockIndex * blockSize, data)
        } catch (e: Exception) {
            lock.withLock {
                unstored?.remove(block)
                picker.markAsCanceled(block)
            }
            storageFailed("file_write", "disk write failed: ${e.message}", e, fileAt(piece, block.blockIndex * blockSize, data.size))
            return@nonCancellable
        }
        val complete = lock.withLock {
            unstored?.remove(block)
            picker.markAsFinished(block, requester)
            pieceContributors.getOrPut(piece) { HashMap() }[block.blockIndex] = host
            picker.isPieceWritten(piece) && !picker.havePiece(piece)
        }
        if (complete) verifyPiece(piece)
    }

    /**
     * Fill a peer's request pipeline. This is the port of `request_a_block`
     * (request_blocks.cpp). Picks free blocks up to the peer's [effectiveQueueSize].
     * When the swarm can't supply them and this peer has nothing outstanding, the engine
     * re-requests one *busy* block (already requested from another peer), which is
     * end-game mode. `strict_end_game_mode` forbids busy picks while untouched pieces
     * still exist.
     */
    private suspend fun maybeRequest(ctx: PeerContext) {
        val pc = ctx.pc
        if (paused || storageError != null) return
        // While choked we may still request pieces the peer granted via allowed_fast (BEP-6),
        // provided we still need them. Otherwise a choked peer gets nothing.
        val choked = pc.theirChoking
        val toSend: List<PieceBlock>
        lock.withLock {
            if (picker.isFinished()) return
            if (choked && ctx.allowedFast.none { !picker.havePiece(it) }) return
            // What waits for the disk or the download limit counts as well. So a peer sends no more
            // than we can take, and its other messages never have to wait behind blocks.
            if (ctx.unstored.size >= MAX_UNSTORED_BLOCKS) return
            toSend = pickRequestsLocked(ctx, effectiveQueueSize(ctx) - ctx.unstored.size, allowedFastOnly = choked)
        }
        sendRequests(ctx, toSend)
    }

    /**
     * The pick-and-mark core of [maybeRequest]; the caller holds `lock` and sends. When
     * [allowedFastOnly] is set (the peer is choking us but granted `allowed_fast` pieces) only
     * blocks belonging to a granted allowed-fast piece are picked (BEP-6).
     */
    private fun pickRequestsLocked(
        ctx: PeerContext,
        queueCap: Int,
        allowedFastOnly: Boolean = false,
    ): List<PieceBlock> {
        val pc = ctx.pc
        if (peers[pc] !== ctx || ctx.leaving) return emptyList() // gone, and nobody would free what it is given now
        val want = queueCap - ctx.inflight.size
        if (want <= 0) return emptyList()

        // gates computed at entry, exactly like request_a_block's dont_pick_busy_blocks
        val hadOutstanding = ctx.inflight.isNotEmpty()
        val dontPickBusy = hadOutstanding ||
            (strictEndgame && picker.downloadQueueSize() < picker.numWantLeft())

        val pickable =
            (if (allowedFastOnly) ctx.countedPieces.onlyThese(ctx.allowedFast) else ctx.countedPieces).onlyCheckable().withoutSoloOfOthers(pc)
        fun pick(from: Bitfield) = picker.pickPieces(
            from, want,
            options = pickerOptionsLocked(ctx),
            random = pickRandom,
            numPeers = peers.size,
            requesterPeer = pc,
        )
        // suggested pieces come first, unless the user asked for the pieces in order
        ctx.suggested.removeAll { picker.havePiece(it) }
        val hinted =
            if (options.sequentialDownload || ctx.suggested.isEmpty()) emptyList()
            // only the free ones, because a busy block must not take the place of one that is not
            else pick(pickable.onlyThese(ctx.suggested)).filter { picker.numPeers(it) == 0 }
        val picked = if (hinted.size >= want) hinted else hinted + pick(pickable)

        val toSend = ArrayList<PieceBlock>(minOf(want, picked.size))
        for (b in picked) {
            if (toSend.size >= want) break
            if (b in ctx.inflight) continue
            if (picker.numPeers(b) > 0) {
                // busy block: only as the single end-game request of an idle peer
                if (dontPickBusy || toSend.isNotEmpty()) continue
            }
            if (picker.markAsDownloading(b, pc)) {
                claimSolo(b.pieceIndex, pc)
                ctx.inflight[b] = 0
                toSend.add(b)
            }
        }
        // The wait for a block begins now, and not when the last one came before our own limit held us up.
        if (!hadOutstanding && toSend.isNotEmpty()) ctx.ticksSinceLastPiece = 0
        // couldn't fill the queue from the swarm → end-game (request_a_block's tail)
        ctx.endgameMode = toSend.size < want
        return toSend
    }

    /**
     * This bitfield less the [soloPieces] that somebody other than [requester] is downloading, or
     * that somebody more reliable could download.
     */
    private fun Bitfield.withoutSoloOfOthers(requester: Any): Bitfield {
        if (soloPieces.isEmpty()) return this
        // A snub counts like one failure and no more. It only ends when a block arrives, so a peer
        // that is never asked again could not end it.
        fun badness(ctx: PeerContext) = ctx.soloFailures + if (ctx.snubbed) 1 else 0
        val own = peers[requester]?.let(::badness) ?: 0
        val taken = soloPieces.filter { (piece, owner) ->
            if (owner != null) owner != requester
            else own > 0 && peers.values.any { badness(it) < own && !it.pc.theirChoking && it.countedPieces[piece] }
        }.keys
        if (taken.isEmpty()) return this
        return Bitfield.fromBytes(data(), size()).also { for (piece in taken) it.clearBit(piece) }
    }

    /** Take the solo pieces away from [ctx]. Others come first from now on, see [withoutSoloOfOthers]. */
    private fun giveUpSoloLocked(ctx: PeerContext, cancels: MutableList<Triple<PeerConnection, PieceBlock, Int>>) {
        ctx.soloTicks = 0
        for (solo in soloPieces.entries) {
            if (solo.value != ctx.pc) continue
            ctx.soloFailures++
            solo.setValue(null)
            for (block in ctx.inflight.keys.filter { it.pieceIndex == solo.key }) {
                ctx.inflight.remove(block)
                picker.abortDownload(block, ctx.pc)
                cancels += Triple(ctx.pc, block, blockLength(block))
            }
        }
    }

    private fun claimSolo(piece: Int, requester: Any) {
        if (piece in soloPieces) soloPieces[piece] = requester
    }

    private fun Bitfield.onlyCheckable(): Bitfield {
        val mask = checkable?.data() ?: return this
        val bytes = data()
        for (i in bytes.indices) bytes[i] = (bytes[i].toInt() and mask[i].toInt()).toByte()
        return Bitfield.fromBytes(bytes, size())
    }

    /** The pieces in this bitfield that are also in [wanted]. */
    private fun Bitfield.onlyThese(wanted: Set<Int>): Bitfield {
        val out = Bitfield(size())
        for (piece in wanted) if (piece in 0 until size() && getBit(piece)) out.setBit(piece)
        return out
    }

    /** `picker_options()`: sequential / random-below-threshold / rarest (+reverse when snubbed). */
    private fun pickerOptionsLocked(ctx: PeerContext): Int {
        var options = 0
        if (this.options.sequentialDownload) {
            options = options or PiecePicker.OPTION_SEQUENTIAL
        } else if (picker.numHave() < initialPickerThreshold) {
            // too few pieces to know what's rare, so pick at random and finish partials first
            options = options or PiecePicker.OPTION_PRIORITIZE_PARTIALS
        } else {
            options = options or PiecePicker.OPTION_RAREST_FIRST
            if (ctx.snubbed) options = options or PiecePicker.OPTION_REVERSE
        }
        return options
    }

    private suspend fun sendRequests(ctx: PeerContext, blocks: List<PieceBlock>) {
        for (b in blocks) tell {
            ctx.pc.sendRequest(b.pieceIndex, b.blockIndex * blockSize, blockLength(b))
        }
    }

    /** Stop the torrent, because nothing more can be stored. [resume] starts it again. */
    private suspend fun storageFailed(operation: String, message: String, cause: Exception, file: String = "") {
        val first = lock.withLock { (storageError == null).also { if (it) storageError = message } }
        links.failures.record(Area.STORAGE, cause)
        if (!first) return
        alert(FileErrorAlert(torrent.name, id, operation, file, message))
        alert(TorrentErrorAlert(torrent.name, id, errorMessage = message, filename = file))
        // Not from here: pausing closes the connection that this coroutine is reading from.
        // By the time it is done the torrent may have been resumed, which clears the error.
        work.launch { transitions.withLock { if (storageError != null) pauseLocked() } }
    }

    /** The path of the file that these bytes belong to, or empty if they belong to more than one. */
    private fun fileAt(piece: Int, begin: Int, length: Int): String {
        val from = piece.toLong() * torrent.pieceLength + begin
        val rest = torrent.files.subList(torrent.storage.fileForPiece(piece), torrent.numFiles)
        return rest.firstOrNull { from < it.offset + it.size }?.takeIf { from + length <= it.offset + it.size }?.path.orEmpty()
    }

    private suspend fun verifyPiece(piece: Int) {
        val matches = try {
            pieceHashMatches(piece)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // our disk failed, so no peer is to blame; free the piece to be fetched again
            val lostBefore = lock.withLock {
                picker.weDontHave(piece)
                recallSpareLocked()
                pieceContributors.remove(piece)
                !lostPieces.add(piece)
            }
            // A file cut short under us is worth one more download. Anything else would only
            // repeat, and each round costs the whole piece.
            val message = if (e is InconsistentHashesException) e.message!! else "disk read failed: ${e.message}"
            if (e is MissingDataException && !lostBefore) {
                links.failures.record(Area.STORAGE, e)
                alert(FileErrorAlert(torrent.name, id, "file_read", fileAt(piece, 0, torrent.storage.pieceSize(piece)), message))
            } else storageFailed("file_read", message, e, fileAt(piece, 0, torrent.storage.pieceSize(piece)))
            return
        }
        if (matches) {
            val (notify, completed) = lock.withLock {
                picker.piecePassed(piece)
                verified = verified.copy().also { it.setBit(piece) }
                pieceContributors.remove(piece) // good piece: clear blame bookkeeping
                peers.keys.toList() to filesCompletedByLocked(piece)
            }
            convictSuspects(piece)
            for (p in notify) tell { p.sendHave(piece) }
            alert(PieceFinishedAlert(torrent.name, id, piece))
            hub.post(TorrentEvent.PieceVerified(piece))
            // The parts of a file that is not wanted are not in that file, see [FileDiskIo].
            for (file in completed) if (filePriorities[file] != DownloadPriority.DONT_DOWNLOAD) alert(FileCompletedAlert(torrent.name, id, file))
            updateIdleState()
        } else {
            alert(HashFailedAlert(torrent.name, id, piece))
            val contributors = lock.withLock { pieceContributors.remove(piece).orEmpty() }
            val hosts = contributors.values.toSet()
            // Blocks nobody is known for came from a former run, and may have been wrong on disk.
            val certain = contributors.size == picker.blocksInPiece(piece) && hosts.size == 1
            val suspects = if (certain) emptyList() else suspectsIn(piece, contributors)
            val toBan = lock.withLock {
                picker.weDontHave(piece)
                recallSpareLocked()
                if (certain) {
                    strikeLocked(hosts.associateWith { 1 })
                } else {
                    soloPieces[piece] = null
                    val known = suspectBlocks.getOrPut(piece) { ArrayList() }
                    if (known.size < MAX_SUSPECT_ROUNDS) known += suspects
                    emptyMap()
                }
            }
            ban(toBan)
        }
    }

    /** Hash the blocks of [piece] as they are on disk. Not one that cannot be read. */
    private suspend fun suspectsIn(piece: Int, contributors: Map<Int, String>): List<SuspectBlock> =
        contributors.mapNotNull { (index, host) ->
            hashOfBlock(PieceBlock(piece, index))?.let { SuspectBlock(index, it, host) }
        }

    private suspend fun hashOfBlock(block: PieceBlock): Sha1Hash? = try {
        Hasher.hash(disk.read(block.pieceIndex, block.blockIndex * blockSize, blockLength(block)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        links.failures.record(Area.STORAGE, e)
        null
    }

    /** [piece] is right now, so whoever sent something else for a block of it before was wrong. */
    private suspend fun convictSuspects(piece: Int) {
        val rounds = lock.withLock {
            soloPieces.remove(piece)
            suspectBlocks.remove(piece)
        } ?: return
        val right = rounds.flatten().map { it.index }.toSet().associateWith { hashOfBlock(PieceBlock(piece, it)) }
        val strikes = HashMap<String, Int>()
        for (round in rounds) {
            val guilty = round.filter { right[it.index].let { hash -> hash != null && hash != it.hash } }
            for (host in guilty.map { it.host }.toSet()) strikes[host] = (strikes[host] ?: 0) + 1
        }
        ban(lock.withLock { strikeLocked(strikes) })
    }

    /**
     * Count how often each host provably spoiled a piece. The result is who has to go now, with
     * their connections. Hold `lock`.
     */
    private fun strikeLocked(strikes: Map<String, Int>): Map<String, List<PeerContext>> = strikes.filter { (host, more) ->
        val fails = (hashFails[host] ?: 0) + more
        hashFails[host] = fails
        fails >= MAX_HASH_FAILS_BEFORE_BAN && bannedHosts.add(host)
    }.keys.associateWith { host -> peers.values.filter { it.host == host } }

    /** Let go of the solo pieces of [source]. Hold `lock`. */
    private fun releaseSoloLocked(source: Any) {
        for (solo in soloPieces.entries) if (solo.value == source) solo.setValue(null)
    }

    private suspend fun ban(hosts: Map<String, List<PeerContext>>) {
        for ((host, connected) in hosts) {
            for (c in connected) {
                drop(c)
            }
            alert(PeerBanAlert(torrent.name, id, connected.firstOrNull()?.let(::endpointLabel) ?: host))
        }
    }

    // --- extension protocol (BEP-10) + metadata serving (BEP-9) -------------------

    private suspend fun handleExtended(ctx: PeerContext, msg: PeerMessage.Extended) {
        if (!ctx.pc.supportsExtended) throw ProtocolException("peer sent an extended message without negotiating BEP 10")
        when (msg.extId) {
            ExtensionHandshake.HANDSHAKE_ID ->
                // a later handshake only changes the extensions it names; id 0 turns one off
                ExtensionHandshake.parse(msg.payload)?.let { p ->
                    if (ExtensionHandshake.UT_METADATA in p.named) ctx.metadataId = p.utMetadataId
                    if (ExtensionHandshake.UT_PEX in p.named) ctx.pexId = p.utPexId
                    p.clientVersion?.let { name ->
                        val shown = name.filter { !it.isISOControl() }.take(MAX_CLIENT_NAME)
                        lock.withLock { ctx.client = shown }
                    }
                    p.requestQueue?.let { ctx.mostRequests = minOf(it, maxOutRequestQueue) }
                }
            // ut_pex arrives under the id we advertised (UT_PEX_ID): gossip new peers in (BEP-11)
            ExtensionHandshake.UT_PEX_ID -> {
                if (!ctx.pexLimit.allow()) throw ProtocolException("peer sends ut_pex too often")
                ingestPex(ctx, msg.payload)
            }
            ExtensionHandshake.UT_METADATA_ID -> {
                val m = UtMetadata.parse(msg.payload) ?: return
                if (m.type != UtMetadata.Kind.REQUEST || torrent.isPrivate) return // only its tracker may give it away
                val isWaiting = m.piece < UtMetadata.pieceCount(torrent.infoSize) && ctx.questions.trySend { serveMetadata(ctx, m.piece) }.isSuccess
                if (!isWaiting) sendMetadataTo(ctx, UtMetadata.encodeReject(m.piece))
            }
        }
    }

    private suspend fun serveMetadata(ctx: PeerContext, piece: Int) {
        if (ctx.metadataId == null) return
        val size = torrent.infoSize
        val length = UtMetadata.pieceLength(piece, size)
        limiter?.acquireUpload(length, torrentBandwidth)
        tell { sendMetadataTo(ctx, UtMetadata.encodeData(piece, size.toLong(), torrent.infoBytes(piece * UtMetadata.PIECE_SIZE, length))) }
    }

    /** Answer under the id the peer chose. One that never named `ut_metadata` cannot read an answer. */
    private suspend fun sendMetadataTo(ctx: PeerContext, payload: ByteArray) {
        ctx.pc.sendExtended(ctx.metadataId ?: return, payload)
    }

    // --- peer exchange (BEP-11 ut_pex) --------------------------------------------

    /**
     * Ingest a received `ut_pex` message: dial the freshly-advertised peers (the
     * `add_peer` side of `ut_pex_peer_plugin::on_extended`). New endpoints are deduped
     * against everything we've already tried and capped by [maxPeers]; the dropped list
     * is informational only (we don't force-disconnect on a peer's say-so).
     */
    private suspend fun ingestPex(ctx: PeerContext, payload: ByteArray) {
        if (paused || !usesPex) return // it was not offered, so it is unasked for
        val m = UtPex.parse(payload) ?: return
        // BEP 11 allows 50 of each family in a message
        val advertised = m.added.asSequence().take(2 * UtPex.MAX_ADDED_ENTRIES)
            .map { HostPort(it.host, it.port) }.filter(::mayBePeer).toList()
        val fresh = lock.withLock {
            if (peers.size >= maxPeers) return
            // One peer gets only a part of the queue.
            val room = MAX_GOSSIP_DIALS - waiting.value.count { it.gossip === ctx.pc }
            advertised.take(room.coerceAtLeast(0)).filter(::rememberEndpointLocked)
        }
        if (fresh.isNotEmpty()) connectDiscovered(fresh, ctx.pc)
    }

    /**
     * One PEX round (`ut_pex_plugin::tick`, ~once a minute): tell each peer that
     * advertised `ut_pex` about the *connectable* peers it hasn't heard from us yet.
     * Only outbound peers (with a known [PeerContext.reachable] listen endpoint) are
     * gossiped; inbound peers' listen ports are unknown so we never relay them. Built
     * under `lock`, sent outside it.
     */
    private suspend fun runPexRound() {
        if (!usesPex) return
        val sends = ArrayList<Triple<PeerContext, Int, ByteArray>>()
        lock.withLock {
            val reachableAll = peers.values.mapNotNull { it.reachable }.toHashSet()
            for (ctx in peers.values) {
                val pid = ctx.pexId ?: continue
                val add = pexEntries(
                    // the rest comes in the next round
                    reachableAll.filter { it != ctx.reachable && it !in ctx.pexAdvertised }.take(MAX_PEX_PEERS),
                )
                if (add.isEmpty()) continue
                ctx.pexAdvertised.addAll(add.keys)
                sends.add(Triple(ctx, pid, UtPex.encode(add.values.toList(), includeEmpty = false)))
            }
        }
        for ((ctx, pid, bytes) in sends) tell { ctx.pc.sendExtended(pid, bytes) }
    }

    // --- helpers ------------------------------------------------------------------

    /** Tell those that observe this torrent and those that wait for the alerts of the engine. It does not wait. */
    internal fun alert(a: Alert) {
        links.onAlert(a)
        hub.post(TorrentEvent.AlertPosted(a))
    }

    /**
     * Send something to a peer. If that fails the peer is gone, and the loop that reads from it ends
     * the connection and says why, so there is nothing to do about it here.
     */
    private suspend inline fun tell(send: () -> Unit) {
        try {
            send()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun snapshotPeers(): List<PeerContext> = lock.withLock { peers.values.toList() }

    /** The size of the pieces that are here. */
    private fun bytesHereLocked(): Long =
        (0 until numPieces).sumOf { if (picker.havePiece(it)) torrent.storage.pieceSize(it).toLong() else 0L }

    /** The last [state] that libtorrent knows too. Being paused is none to it. Hold `publishing`. */
    private var alertedState = AlertTorrentState.CHECKING_FILES

    /**
     * Work out [state] anew after something that it depends on has changed, and tell everyone if it
     * is different. The result depends only on what is true now and not on who called this. So of
     * two changes at the same time, such as the last piece and a pause, neither can undo the other.
     */
    private suspend fun publishState(): Unit = publishing.withLock {
        val now = when {
            ended -> TorrentState.CLOSED
            closed -> return // that it was paused for this is nobody's business
            checking -> TorrentState.CHECKING
            paused -> TorrentState.PAUSED
            !checked -> TorrentState.CHECKING
            else -> idleState
        }
        if (now == state) return
        stateNow.value = now
        links.onState(now)
        hub.post(TorrentEvent.StateChanged(now))
        now.toAlertState()?.let {
            val before = alertedState
            alertedState = it
            if (it != before) alert(StateChangedAlert(torrent.name, id, state = it, prevState = before))
        }
        if (now == TorrentState.CLOSED) hub.end()
        // finishing or pausing makes the on-disk resume data stale, so ask to re-save
        if (now == TorrentState.SEEDING || now == TorrentState.FINISHED || now == TorrentState.PAUSED) {
            hub.post(TorrentEvent.ResumeDataChanged)
        }
    }

    private fun blockLength(b: PieceBlock): Int {
        val pieceSize = torrent.storage.pieceSize(b.pieceIndex)
        return minOf(blockSize, pieceSize - b.blockIndex * blockSize)
    }

    private class ArrivedBlock(val block: PieceBlock, val data: ByteArray)

    /** All mutable per-peer state. Lives in [peers] under `lock`. */
    private inner class PeerContext(
        val pc: PeerConnection,
        val close: suspend () -> Unit,
        /** [TCP] or [UTP]. */
        val transport: String,
        /** This peer's reachable (connectable) endpoint, when known: the address we dialed
         *  for outbound peers, and null for inbound peers (their listen port is unknown).
         *  PEX only gossips reachable endpoints onward. */
        val reachable: HostPort? = null,
        /** The same as it was offered to us, which may have been by name. */
        val offered: HostPort? = null,
    ) {
        /** It has told us the port of its DHT node. */
        var namedDhtPort = false

        /** A `bitfield`, `have_all` or `have_none` has come. The connection ignores another one. */
        var saidWhatItHas = false

        /** It holds one of the engine's connections, which has to be given back. */
        var countsAsConnection = false

        /** Blocks requested from this peer → age in ticks (for request timeouts). */
        val inflight = LinkedHashMap<PieceBlock, Int>()

        /** What it calls itself. */
        var client: String? = null

        @Volatile
        var metadataId: Int? = null

        /** The id this peer wants `ut_pex` messages sent under (their handshake `m["ut_pex"]`). */
        @Volatile
        var pexId: Int? = null

        /** BEP 11 wants one message a minute. libtorrent disconnects at the seventh too. */
        val pexLimit = AlertLimit(MAX_PEX_MESSAGES, TimeSource.Monotonic)

        /** Reachable endpoints we've already advertised to this peer (PEX delta tracking). */
        val pexAdvertised = HashSet<HostPort>()

        @Volatile
        var amChoking: Boolean = true // BEP-3: connections start choked
        var roundDownloaded: Long = 0L
        var roundUploaded: Long = 0L

        /** Per-peer transfer statistics (`m_statistics`), which drive the dynamic queue. */
        val stat = Stat()

        /** `m_desired_queue_size`: starts at 4 like upstream, then adapts. */
        var desiredQueueSize: Int = minOf(4, maxOutRequestQueue)

        /** The most that this peer lets wait, as far as our own setting allows it. */
        var mostRequests: Int = maxOutRequestQueue

        /** `m_slow_start`: grow the queue per block until the rate stops climbing. */
        var slowStart: Boolean = true

        /** Payload bytes seen in the previous tick window (slow-start exit check). */
        var prevTickPayload: Int = 0

        /** Ticks since one of us was last interested in the other. */
        var idleTicks: Int = 0

        /** Ticks since this peer last delivered a payload block (`m_last_piece`). */
        var ticksSinceLastPiece: Int = 0

        /** `m_snubbed`: outstanding requests but no payload for piece_timeout. */
        var snubbed: Boolean = false

        /** Ticks for which this peer has held a solo piece, and how many it did not finish. */
        var soloTicks: Int = 0
        var soloFailures: Int = 0

        /** `m_endgame_mode`: the swarm had no free block left for this peer. */
        var endgameMode: Boolean = false

        /** Super-seeding: the pieces that it knows we have, or null if it knows of all. */
        var shown: Bitfield? = null

        /** Super-seeding: the piece that it was offered last (`m_superseed_piece`), or -1, and for how many ticks. */
        var offer: Int = -1
        var offerTicks: Int = 0

        /** Requests this peer refused since it last sent a block. */
        var rejectsInARow: Int = 0

        /** Pieces this peer has granted us via `allowed_fast` (BEP-6), requestable while choked. */
        val allowedFast = HashSet<Int>()

        /** Pieces this peer suggested (BEP-6), oldest first. They are picked before others. */
        val suggested = LinkedHashSet<Int>()

        /** What the picker's availability counts contain on behalf of this peer. */
        var countedPieces = Bitfield(pc.state.numPieces)

        /** What this peer asked for and has not got yet. [requestSignal] wakes [serveRequests]. */
        val requests = ArrayDeque<PeerMessage.Request>()
        val requestSignal = Channel<Unit>(Channel.CONFLATED)

        /** The request that is being answered, and whether the peer has taken it back since. */
        var serving: PeerMessage.Request? = null

        @Volatile
        var servingCancelled = false

        /** The answers to what this peer asked for besides blocks: hashes and metadata. See [serveQuestions]. */
        val questions = Channel<suspend () -> Unit>(MAX_QUESTIONS)

        /** How often a piece may be read only to tell this peer the hashes of its blocks. */
        val hashLimit = AlertLimit(MAX_HASHED_FOR_PEER, TimeSource.Monotonic)

        /** Requests beyond our limit since the last one within it. */
        var excessRequests = 0

        /** Blocks from this peer on their way to the disk. There are never more than it was asked for. */
        val arrived = Channel<ArrivedBlock>(Channel.UNLIMITED)

        /** The same blocks. For the picker they are being written. */
        val unstored = HashSet<PieceBlock>()

        /** It has hung up, and only what it sent before is still being stored. */
        var leaving = false

        /** We closed the connection. */
        @Volatile
        var dropped = false

        /** Who this is for the purpose of blame: the address, whatever port it uses this time. */
        val host: String = identityOf(reachable?.host ?: hostOf(pc.remoteAddress) ?: pc.remoteAddress)
    }

    public companion object {
        internal const val BLOCK_SIZE = 16 * 1024

        internal const val DEFAULT_PRIORITY = 4

        /** More than this of the name that a peer gives itself is of no use. */
        private const val MAX_CLIENT_NAME = 100

        /** The number just below 1, so that rounding never makes a download look finished. */
        private const val ALMOST_ONE = 0.99999994f

        /** How many addresses that we do not call get an alert in a minute. */
        private const val MAX_BLOCKED_ALERTS = 100

        /** How alerts call the transports, as in libtorrent. */
        internal const val TCP = "TCP"
        internal const val UTP = "uTP"
        private const val FIRST_RECONNECT_MS = 2_000L
        private val PRIORITIES = 0..7

        /** `min_request_queue`: the dynamic queue never drops below this (except snub/end-game). */
        internal const val MIN_REQUEST_QUEUE = 2

        /** Slow start ends when a tick grows payload by less than this (upstream's 5000-byte slack). */
        internal const val SLOW_START_SLACK_BYTES = 5000

        /** Frame overhead of a `piece` message (4 length + 1 id + 8 piece/begin). */
        internal const val PIECE_MESSAGE_OVERHEAD = 13

        /** Keep-alives go out roughly every 75 s of ticks, like `write_keepalive`'s cadence. */
        internal const val KEEP_ALIVE_TICKS = 75

        /** How many pieces are hashed at the same time when files are checked. */
        private const val CHECKS_AT_ONCE = 4

        /** With fewer peers than this the DHT is searched more often. */
        private const val FEW_PEERS = 20

        /** A file that nobody has used for so long is closed. */
        internal val FILE_UNUSED_TIME = 2.minutes

        /** How often to look for those. */
        internal const val CLOSE_UNUSED_SECONDS = 30

        /** PEX gossip cadence: libtorrent's `ut_pex_plugin` ticks once a minute (60 s min). */
        internal const val PEX_INTERVAL_SECONDS = 60

        /** How many HTTP trackers of one torrent are asked at the same time. */
        private const val MAX_HTTP_ANNOUNCES = 8
        private const val MAX_TIERS_AT_ONCE = 16

        /** See [webSeedLimit]. */
        private const val USUAL_WEB_SEED_LIMIT = 4 * 1024 * 1024

        /** How long an outgoing µTP SYN may wait before falling back to TCP. */
        internal const val UTP_CONNECT_TIMEOUT_MS = 3000L

        /** How long a TCP connection may take while others wait for their turn. */
        private const val BUSY_CONNECT_TIMEOUT_MS = 5000L

        /** How many [PeerConnectFailedAlert]s a torrent sends in a minute. */
        private const val MAX_FAILED_CALL_ALERTS = 60

        /** How many peers may wait for a connection to them. */
        internal const val MAX_QUEUED_DIALS = 1000

        /** How many peers a finished torrent remembers, in case it wants more later. */
        internal const val MAX_SPARE_PEERS = 200

        /**
         * Hard ceiling on the byte length of an inbound `request`. libtorrent rejects requests
         * larger than a single block; we bound by 128 KiB defensively.
         */
        internal const val MAX_REQUEST_LENGTH = 128 * 1024

        /** With this many blocks waiting for the disk or the download limit, 1 MiB, a peer is not asked for more. */
        private const val MAX_UNSTORED_BLOCKS = 64

        /** The most peers in one PEX message, so that it goes ahead of the blocks like any short message. */
        private const val MAX_PEX_PEERS = 50

        /** How many `ut_pex` messages a peer may send in a minute, and how many of its peers may wait for a call. */
        private const val MAX_PEX_MESSAGES = 6
        private const val MAX_GOSSIP_DIALS = 100

        /** How many `have` go out together when super-seeding ends, about as much as a block. */
        private const val HAVES_AT_ONCE = 2_000

        /** Peers with one address in a torrent, without `allow_multiple_connections_per_ip`. */
        private const val MAX_PEERS_PER_HOST = 3

        /** Enough for all pieces of the metadata at once, even if they are 32 MiB. */
        private const val MAX_QUESTIONS = 2048

        /** See [hashedForPeers], and how many pieces are read in a minute for one peer. */
        private const val MAX_HASHED_PIECES = 8
        private const val MAX_HASHED_FOR_PEER = 60

        /** How long a peer that has hung up may take to read what it asked for before. */
        private const val FAREWELL_MS = 2_000L

        /** One spelling per address, so a peer is recognized however it connects. */
        private fun identityOf(host: String): String = canonicalAddress(host) ?: host.lowercase()

        /** Refused requests after which a peer is asked once per tick, and not at once. */
        internal const val MAX_REJECTS_IN_A_ROW = 16

        /** Pieces that a peer provably sent wrong data for before it is banned. */
        internal const val MAX_HASH_FAILS_BEFORE_BAN = 3

        /** How many failures of one piece are remembered. */
        private const val MAX_SUSPECT_ROUNDS = 16

        /**
         * What of [peers] fits into one peer exchange message. Each address family has a list and
         * a limit of its own there. A peer known by name has no place in it.
         */
        internal fun pexEntries(peers: Collection<HostPort>): Map<HostPort, UtPex.PexPeer> {
            val (v4, v6) = peers.mapNotNull { peer ->
                PeerAddress.parseOrNull(peer.host)?.let { peer to UtPex.PexPeer(it.bytes, peer.port) }
            }.partition { (_, entry) -> entry.isV4 }
            return (v4.take(UtPex.MAX_ADDED_ENTRIES) + v6.take(UtPex.MAX_ADDED_ENTRIES)).toMap()
        }

        /** The most peers in the resume data. */
        private const val MAX_SAVED_PEERS = 200

        /** How many events wait for an observer before the oldest are lost. */
        internal const val DEFAULT_EVENT_BUFFER = 1024

        /** A torrent file can name any number of DHT nodes, and each one may be a name to look up. */
        private const val MAX_DHT_NODES = 50

        /** How many offered endpoints are remembered. */
        internal const val MAX_REMEMBERED_ENDPOINTS = 10_000

        /** Web seeds beyond this many are ignored. The list comes from the torrent file. */
        internal const val MAX_WEB_SEEDS = 20

        /** What a web seed is asked for at first, in bytes. */
        private const val FIRST_WEB_SEED_REQUEST = 1024 * 1024

        /** The most requests that one web seed gets at a time, whatever the settings say. */
        private const val MAX_WEB_SEED_REQUESTS = 16
    }
}
