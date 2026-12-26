// Derived from libtorrent 2.0.12: src/session_impl.cpp
// Copyright (c) 2003, Magnus Jonsson
// Copyright (c) 2006-2022, Arvid Norberg
// Copyright (c) 2009, Andrew Resch
// Copyright (c) 2014-2020, Steven Siloti
// Copyright (c) 2015-2021, Alden Torres
// Copyright (c) 2015, Mikhail Titov
// Copyright (c) 2015, Thomas
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016-2017, Andrei Kurushin
// Copyright (c) 2016, Falcosc
// Copyright (c) 2016-2017, Pavel Pimenov
// Copyright (c) 2018, Xiyue Deng
// Copyright (c) 2020, Fonic
// Copyright (c) 2020, Paul-Louis Ageneau
// Copyright (c) 2022, Vladimir Golovnev (glassez)
// Copyright (c) 2023, Joris Carrier
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Digest
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.alert.AddTorrentAlert
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.DhtAnnounceAlert
import io.github.yuroyami.kitetorrent.alert.DhtBootstrapAlert
import io.github.yuroyami.kitetorrent.alert.DhtErrorAlert
import io.github.yuroyami.kitetorrent.alert.DhtGetPeersAlert
import io.github.yuroyami.kitetorrent.alert.DhtReplyAlert
import io.github.yuroyami.kitetorrent.alert.ExternalIpAlert
import io.github.yuroyami.kitetorrent.alert.IncomingConnectionAlert
import io.github.yuroyami.kitetorrent.alert.ListenFailedAlert
import io.github.yuroyami.kitetorrent.alert.ListenSucceededAlert
import io.github.yuroyami.kitetorrent.alert.MetadataFailedAlert
import io.github.yuroyami.kitetorrent.alert.MetadataReceivedAlert
import io.github.yuroyami.kitetorrent.alert.PeerBlockReason
import io.github.yuroyami.kitetorrent.alert.PeerBlockedAlert
import io.github.yuroyami.kitetorrent.alert.PeerConnectAlert
import io.github.yuroyami.kitetorrent.alert.PeerDisconnectedAlert
import io.github.yuroyami.kitetorrent.alert.PortmapAlert
import io.github.yuroyami.kitetorrent.alert.PortmapErrorAlert
import io.github.yuroyami.kitetorrent.alert.PortmapTransport
import io.github.yuroyami.kitetorrent.alert.ProtocolVersion
import io.github.yuroyami.kitetorrent.alert.ScrapeFailedAlert
import io.github.yuroyami.kitetorrent.alert.ScrapeReplyAlert
import io.github.yuroyami.kitetorrent.alert.TrackerEvent
import io.github.yuroyami.kitetorrent.alert.UdpErrorAlert
import io.github.yuroyami.kitetorrent.alert.redactUrls
import io.github.yuroyami.kitetorrent.crypto.MseCrypto
import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.crypto.nextBytes
import io.github.yuroyami.kitetorrent.dht.CompactNode
import io.github.yuroyami.kitetorrent.dht.RoutingTable
import io.github.yuroyami.kitetorrent.dht.RoutingTableSettings
import io.github.yuroyami.kitetorrent.dht.generateRandomId
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.generatePeerId
import io.github.yuroyami.kitetorrent.peer.IpFilter
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.picker.DownloadPriority
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.session.dht.DhtClosedException
import io.github.yuroyami.kitetorrent.session.dht.DhtNode
import io.github.yuroyami.kitetorrent.session.dht.DhtStats
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.net.AddressVotes
import io.github.yuroyami.kitetorrent.session.net.Destinations
import io.github.yuroyami.kitetorrent.session.net.HttpFetcher
import io.github.yuroyami.kitetorrent.session.net.HttpProxyConfig
import io.github.yuroyami.kitetorrent.session.net.IgdControl
import io.github.yuroyami.kitetorrent.session.net.LocalDiscovery
import io.github.yuroyami.kitetorrent.session.net.LsdMessage
import io.github.yuroyami.kitetorrent.session.net.Multicast
import io.github.yuroyami.kitetorrent.session.net.NAT_PMP_PORT
import io.github.yuroyami.kitetorrent.session.net.NatPmp
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.OutboundBlockedException
import io.github.yuroyami.kitetorrent.session.net.ProxyConfig
import io.github.yuroyami.kitetorrent.session.net.Socks4Config
import io.github.yuroyami.kitetorrent.session.net.Socks5Config
import io.github.yuroyami.kitetorrent.session.net.TcpServer
import io.github.yuroyami.kitetorrent.session.net.Traffic
import io.github.yuroyami.kitetorrent.session.net.UdpSocket
import io.github.yuroyami.kitetorrent.session.net.Upnp
import io.github.yuroyami.kitetorrent.session.net.UpnpMapping
import io.github.yuroyami.kitetorrent.session.net.UrlRules
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.UtpStats
import io.github.yuroyami.kitetorrent.session.net.UtpStream
import io.github.yuroyami.kitetorrent.session.net.addressBytes
import io.github.yuroyami.kitetorrent.session.net.awaitClosed
import io.github.yuroyami.kitetorrent.session.net.bindLastingUdp
import io.github.yuroyami.kitetorrent.session.net.bindTcp
import io.github.yuroyami.kitetorrent.session.net.blocks
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.net.hostOf
import io.github.yuroyami.kitetorrent.session.net.openMulticast
import io.github.yuroyami.kitetorrent.session.net.openUdp
import io.github.yuroyami.kitetorrent.session.net.openUdpRelay
import io.github.yuroyami.kitetorrent.session.net.parseUdpTrackerUrl
import io.github.yuroyami.kitetorrent.session.net.resolveChecked
import io.github.yuroyami.kitetorrent.session.net.udpTrackerPath
import io.github.yuroyami.kitetorrent.session.net.urlRules
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.MetadataExchange
import io.github.yuroyami.kitetorrent.session.peer.Mse
import io.github.yuroyami.kitetorrent.session.peer.MseException
import io.github.yuroyami.kitetorrent.session.peer.PeerConnection
import io.github.yuroyami.kitetorrent.session.peer.PrefixedByteStream
import io.github.yuroyami.kitetorrent.session.peer.ProtocolException
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import io.github.yuroyami.kitetorrent.session.peer.upgradeHash
import io.github.yuroyami.kitetorrent.session.signal
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceRequest
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceResponse
import io.github.yuroyami.kitetorrent.session.tracker.HttpTracker
import io.github.yuroyami.kitetorrent.session.tracker.ScrapeResponse
import io.github.yuroyami.kitetorrent.session.tracker.TrackerKey
import io.github.yuroyami.kitetorrent.session.tracker.UdpTracker
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.EncPolicy
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import io.github.yuroyami.kitetorrent.torrent.MagnetLink
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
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
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The top-level engine, the KiteTorrent equivalent of libtorrent's `session`. It owns
 * the shared [NetworkRuntime], the `RateLimiter`, the `ConnectionBudget`, an optional
 * `DhtNode` and [UtpSocketManager], and the set of active [TorrentSession]s. This is
 * the single object an app talks to.
 *
 * Configuration flows through the ported [SettingsPack], exactly like
 * `session(settings_pack)`: `connections_limit` caps the session-wide peer count,
 * `upload_rate_limit`/`download_rate_limit` seed the limiter (also settable live via
 * [setUploadRateLimit]/[setDownloadRateLimit]), and the per-torrent engine reads its
 * request/choke/timeout knobs from the same pack.
 *
 * With `enableUtp`, one UDP socket on [listenPort] carries µTP: outgoing connections
 * dial uTP first (TCP fallback) and inbound uTP connects are accepted and routed by
 * info-hash exactly like the TCP accept loop. When the DHT is enabled too, both share
 * that socket through the manager's demultiplexer. This is libtorrent's
 * single-listen-socket model.
 *
 * ## Lifetime
 *
 * [start] it once, add torrents, and [close] it when done. The engine is a child of the scope it
 * is given: everything it runs ends with that scope, and its sockets and the torrents' storage
 * are closed then too. But only [close] also says goodbye to trackers, peers and the router. It
 * returns when nothing of the engine is running any more.
 *
 * ## Who closes what
 *
 *  - The scope is yours. The engine only ever ends its own part of it.
 *  - The storage of a torrent belongs to the torrent from the moment that it is added, see
 *    [TorrentAddSpec.storage]. It is closed when the torrent is removed, and with the engine.
 *  - The client for `https` is closed or not as [HttpsClient] says.
 *  - Sockets, the bandwidth limits and everything else are the engine's own.
 *
 * ## Shared state
 *
 * `lifecycle` is held for the length of a start, a close and a change of the network settings.
 * The torrents are in an immutable `Registry`, which is replaced under `registryLock`. Whoever
 * only reads takes the one that is there. The rest are independent flags.
 *
 * ## When something fails
 *
 * What you asked for either works or throws. What the engine does by itself, such as asking a
 * tracker or calling a peer, goes on without the part that failed. That is counted in [failures],
 * once for each time, and where it matters for a user there is also an alert. [status] says which
 * parts work.
 *
 * @param timeSource measures elapsed time for DHT and tracker expiry. Only tests need to pass one.
 */
public class KiteTorrentEngine(
    scope: CoroutineScope,
    public val peerId: PeerId = generatePeerId(),
    public val listenPort: Int = 6881,
    /** For `https` trackers and web seeds, and who closes it. Everything else works without. */
    https: HttpsClient? = null,
    private val enableDht: Boolean = false,
    private val enableUtp: Boolean = false,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    public val settings: SettingsPack = SettingsPack(),
    /**
     * The LAN default-gateway IPv4 literal (e.g. `"192.168.1.1"`) for NAT-PMP. KMP common code has
     * no portable route-table query, so the platform supplies it; null disables NAT-PMP.
     */
    private val gateway: String? = null,
) {
    @Volatile
    private var phase = EnginePhase.NEW

    /** Tests have a gateway of their own. The real port may be taken on their machine. */
    internal var natPmpPort: Int = NAT_PMP_PORT
    private val lifecycle = Mutex()

    /** Before there is a job that somebody would have to end, because it may refuse. */
    private val ownHttps: HttpsClient? = https?.take()?.takeIf { it.isOwned }

    /** The parent of all that the engine runs. */
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + job)

    /** What [bringUp] began, apart from the torrents. */
    private var services: CoroutineScope? = null

    internal val network = NetworkRuntime(work.coroutineContext)

    /** The session-wide bandwidth scheduler (the live `bandwidth_manager` wiring). */
    internal val rateLimiter = RateLimiter(work)

    private val connections = ConnectionBudget(settings.getInt(IntSetting.CONNECTIONS_LIMIT))
    private val halfOpen = HalfOpen()
    internal val inboundGate = InboundGate()

    /**
     * The addresses that we neither connect to nor accept connections from. To change them, fill a
     * new [IpFilter] and set it here. One that is in use must not be changed. It applies to new
     * connections, and does not end those that are there.
     */
    @Volatile
    public var ipFilter: IpFilter = IpFilter()

    /** The torrents in the order in which they were added, which is also their order in the queue. */
    private class Registry(val sessions: Map<Sha1Hash, TorrentSession> = emptyMap()) {
        /** Hybrid torrents by the second info-hash that a peer may use for them. */
        private val upgraded = sessions.values.mapNotNull { session -> session.id.upgradeHash?.let { it to session } }.toMap()
        private val byStreamKey = (sessions.keys + upgraded.keys).associateBy(MseCrypto::req2StreamKeyHash)

        /** The torrent that a peer means with [infoHash] in its handshake. */
        fun find(infoHash: Sha1Hash): TorrentSession? = sessions[infoHash] ?: upgraded[infoHash]

        /** The info-hash that an encrypted connection asks for, see [Mse.accept]. */
        fun findStreamKey(request: Sha1Hash): Sha1Hash? = byStreamKey[request]
    }

    /** Those that are being removed, and are not in the [registry] any more. Guarded by `registryLock`. */
    private val leaving = HashMap<Sha1Hash, TorrentSession>()

    @Volatile
    private var registry = Registry()
    private val registryLock = Mutex()

    /**
     * Max concurrently-*active* (non-paused) torrents (`active_limit`); -1 = unlimited. Torrents
     * added past the limit are queued (paused), and the oldest queued one resumes whenever an
     * active torrent pauses. This is the port of libtorrent's auto-managed torrent queue. A queued
     * torrent touches neither the disk nor the network.
     */
    @Volatile
    public var activeLimit: Int = -1
        set(value) {
            field = value
            queueSignal.signal()
        }

    /** Tells the one coroutine that looks after the queue to do so. */
    private val queueSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    internal var dht: DhtNode? = null
        private set

    @Volatile
    private var utpManager: UtpSocketManager? = null

    /** The actual TCP port we're listening on (resolved after [start]; equals [listenPort] unless it was 0). */
    @Volatile
    public var boundListenPort: Int = listenPort
        private set

    // --- alert delivery (port of session_impl's alert_manager queue) ----------------
    private val alertsDropped = MutableStateFlow(0L)
    private val alertsWaiting = MutableStateFlow(0)
    private val alerts = Mailbox<Alert>(ALERT_QUEUE_SIZE) {
        alertsDropped.update { it + 1 }
        alertsWaiting.update { it - 1 }
    }

    /**
     * The alerts that anybody can cause, if only by calling and hanging up again, each kind with a limit
     * of its own. So they need more than a minute to fill the queue, and an app that empties it more often
     * than that misses nothing else.
     */
    private val limits = listOf(
        PeerBlockedAlert.ALERT_TYPE, IncomingConnectionAlert.ALERT_TYPE, PeerConnectAlert.ALERT_TYPE, PeerDisconnectedAlert.ALERT_TYPE,
        DhtGetPeersAlert.ALERT_TYPE, DhtAnnounceAlert.ALERT_TYPE,
    ).associateWith { AlertLimit(MAX_ALERTS_OF_STRANGERS, timeSource) }

    /** How many alerts were lost so far, because nobody took them with [popAlerts] in time or strangers caused too many. */
    public val droppedAlerts: Long get() = alertsDropped.value

    private val log = FailureLog()

    /**
     * What has failed so far, for each [Area]: how often, and the last one. The keys of a map that is
     * here never change. See [Failure] for what may be in it.
     */
    public val failures: StateFlow<Map<Area, FailureRecord>> get() = log.all

    /** Why each of these does not work, or null if it does or was not tried. */
    @Volatile
    private var listenFailure: Failure? = null

    @Volatile
    private var upnpFailure: Failure? = null

    @Volatile
    private var natPmpFailure: Failure? = null

    // --- NAT traversal bookkeeping --------------------------------------------------
    private var natJob: Job? = null

    /** Gateways are not asked more often than this, however short their leases. Tests lower it. */
    internal var minLeaseRefreshMs = 60_000L

    /** Tests lower this too. */
    internal var dhtMaintainIntervalMs = DHT_MAINTAIN_INTERVAL_MS

    /** What the UPnP gateway has mapped for us, or may have, as long as it has not answered. */
    @Volatile
    private var upnpMapping: UpnpMapping? = null
    private var natpmpSocket: UdpSocket? = null

    /** The router that was asked for mappings, and so the one to ask to remove them. */
    private var natpmpRouter: String? = null

    /** The mapping that the application was told about. */
    @Volatile
    private var upnpReported: UpnpMapping? = null

    /** When [upnpReported] ends, unless it is renewed. */
    private var upnpEnd: TimeMark? = null

    /** Whether each protocol (TCP or not) was asked for over NAT-PMP, answered or not. */
    private val natpmpAsked = HashSet<Boolean>()

    /** A port the gateway has given us, for as long as it said. */
    private class Lease(val grant: NatPmp.MapGrant, val end: TimeMark)

    @Volatile
    private var natpmpTcp: Lease? = null

    @Volatile
    private var natpmpUdp: Lease? = null

    // --- DHT maintenance, the shared UDP socket and its way out ---------------------
    @Volatile
    private var sharedUdp: UdpSocket? = null

    @Volatile
    private var routeJob: Job? = null

    /** [close] was called, so nobody waits for a proxy any more. */
    @Volatile
    private var closing = false

    /**
     * Connections that belong to no torrent: peers that call us and have not said for which one, and
     * those that are asked for the metadata of a magnet link. All of it ends when the engine becomes
     * anonymous, or stops being so, see [onThisRoute].
     */
    @Volatile
    private var strangers = CoroutineScope(work.coroutineContext + SupervisorJob(job))

    @Volatile
    private var server: TcpServer? = null

    /** The anonymous mode that is in force. The setting may be ahead of it for a moment. */
    private var isAnonymous = settings.getBool(BoolSetting.ANONYMOUS_MODE)

    /**
     * Why peers and the DHT cannot use UDP right now: the proxy refuses or cannot carry it, or
     * anonymous mode has no proxy. Null when all is well. Nothing is sent around the problem, and
     * [UdpErrorAlert] reports it as well.
     */
    public val proxyError: String? get() = proxyFailure?.message

    @Volatile
    private var proxyFailure: Failure? = null

    /** Whether the shared UDP socket has a way out. */
    @Volatile
    private var isRouted = false

    /** Keeps announce keys of different installations and runs apart. See [TrackerKey.derive]. */
    private val keySecret = ByteArray(20).also(SystemRandom::nextBytes)

    private val fetcher = HttpFetcher(
        client = https?.client,
        network = network,
        clientUsesProxy = https?.goesThroughProxy == true,
        userAgent = ::userAgent,
        rules = settings::urlRules,
    )
    private val httpTracker: HttpTracker =
        HttpTracker(https?.client, clientUsesProxy = https?.goesThroughProxy == true).through(network, ::userAgent, settings::urlRules)

    /** Requests to the router. It is on this network by nature, and [Upnp] checks where it is. */
    private val gatewayFetcher = HttpFetcher(client = null, network = network) { UrlRules(publicOnly = false) }

    // --- external-IP voter (port of session_impl::ip_voter / external_ip) -----------
    private val addressVotes = AddressVotes(timeSource)
    private val votesLock = Mutex()

    /** The current external-IP majority winner, fed to DHT secure-id + self-connect suppression. */
    @Volatile
    public var externalIp: String? = null
        private set

    init {
        // When the last coroutine is over, which is the end of a close and also of the scope.
        val _ = ownHttps?.let { job.invokeOnCompletion { _ -> it.client.close() } }
        rateLimiter.setUploadLimit(settings.getInt(IntSetting.UPLOAD_RATE_LIMIT))
        rateLimiter.setDownloadLimit(settings.getInt(IntSetting.DOWNLOAD_RATE_LIMIT))
        // The proxy is set up in [start]. Whatever is asked for before that may not go around it.
        network.requireProxy = isAnonymous || settings.getInt(IntSetting.PROXY_TYPE) != ProxyType.NONE
        // The scope may be cancelled without a word to us, and the sockets have to be closed even so.
        work.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                nonCancellable { lifecycle.withLock { if (phase != EnginePhase.CLOSED) endLocked(goodbye = false) } }
            }
        }
    }

    /** True when libtorrent's `anonymous_mode` is set: force-proxy, suppress identity, do not listen. */
    private fun anonymousMode(): Boolean = settings.getBool(BoolSetting.ANONYMOUS_MODE)

    /** An anonymous client does not say what it is. */
    private fun userAgent(): String = when {
        anonymousMode() -> ""
        settings.hasVal(StringSetting.USER_AGENT) -> settings.getString(StringSetting.USER_AGENT)
        else -> "KiteTorrent"
    }

    /**
     * Bring up the listen socket(s) and the DHT (if enabled). Call [bootstrapDht] to join the DHT.
     * Does nothing when it is running already. When it fails, everything is taken down again, and
     * it can be tried once more.
     *
     * When there is a proxy, this waits until UDP can go through it or has failed to, which
     * [proxyError] tells. It keeps trying after that.
     *
     * @throws IllegalStateException if the engine is closed or its scope has ended.
     */
    public suspend fun start(): Unit = lifecycle.withLock {
        if (phase == EnginePhase.RUNNING) return
        check(phase != EnginePhase.CLOSED && job.isActive) { "the engine is closed" }
        try {
            bringUp()
            check(job.isActive) { "the scope of the engine has ended" }
            rateLimiter.start()
        } catch (e: Throwable) {
            nonCancellable { takeDown() }
            throw e
        }
        phase = EnginePhase.RUNNING
        queueSignal.signal()
        // NAT traversal (UPnP + NAT-PMP). Never in anonymous mode: it would reveal our presence.
        if (!isAnonymous) startNatTraversal()
    }

    private suspend fun bringUp() {
        // map settings_pack PROXY_* onto the runtime proxy before any dial happens.
        applyNetworkSettings(SettingsPack())
        warnOfIgnored(ignoredSettings)
        val services = CoroutineScope(work.coroutineContext + SupervisorJob(job)).also { services = it }
        services.launch {
            while (true) {
                queueSignal.receive()
                reconcileQueue()
            }
        }
        bindListenSockets(services)
        // UDP (µTP + DHT) uses the same port number TCP resolved to, so peers reach
        // both transports on the one advertised port. This is libtorrent's listen model.
        // Its socket stays the same for good. Only its route changes, see [rerouteUdp].
        server?.let { alertListening(it.localPort, TorrentSession.TCP) }
        sharedUdp?.let { alertListening(it.localPort, "UDP") }
        startLocalDiscovery(services)
        val shared = sharedUdp ?: return
        rerouteUdp()
        // Also when both directions are switched off for now, because either can be switched on at any time.
        if (enableUtp) {
            utpManager = UtpSocketManager(shared, services).also { mgr ->
                mgr.onIncomingConnection = { stream -> acceptUtpPeer(mgr, stream) }
                mgr.acceptsIncoming = { settings.getBool(BoolSetting.ENABLE_INCOMING_UTP) }
                mgr.onOverflow = { log.record(Area.DHT, FailureKind.OTHER, "more messages came in than can be answered") }
                mgr.start()
            }
        }
        if (wantsDht()) {
            // share the µTP socket when there is one (session_impl routes both over the listen
            // socket); otherwise the shared socket goes straight to the DHT.
            val transport = utpManager?.dhtTransport() ?: shared
            val id = generateRandomId()
            val enforcesIds = settings.getBool(BoolSetting.DHT_ENFORCE_NODE_ID)
            val rules = RoutingTableSettings(
                maxFailCount = settings.getInt(IntSetting.DHT_MAX_FAIL_COUNT).coerceAtLeast(1),
                restrictRoutingIps = settings.getBool(BoolSetting.DHT_RESTRICT_ROUTING_IPS),
                extendedRoutingTable = settings.getBool(BoolSetting.DHT_EXTENDED_ROUTING_TABLE),
                preferVerifiedNodeIds = settings.getBool(BoolSetting.DHT_PREFER_VERIFIED_NODE_IDS),
                enforceNodeId = enforcesIds,
            )
            val node = DhtNode(
                transport, id, services, RoutingTable(id, DhtNode.K_BUCKET, rules),
                timeSource = timeSource, enforceNodeId = enforcesIds, readOnly = settings.getBool(BoolSetting.DHT_READ_ONLY),
                answerRate = { settings.getInt(IntSetting.DHT_UPLOAD_RATE_LIMIT) },
            )
            node.onGetPeers = { infoHash -> postAlert(DhtGetPeersAlert(infoHash)) }
            node.onAnnounce = { infoHash, peer -> postAlert(DhtAnnounceAlert(peer.address.toString(), peer.port, infoHash)) }
            node.onExternalAddress = { address, from -> work.launch { voteExternalIp { node(address, from) } } }
            node.start()
            dht = node
            services.launch { maintainDht(node) }
            services.launch { searchDhtAgain(node) }
        }
    }

    /** Takes the place of the local network in tests. */
    internal var openLocalNetwork: () -> Multicast? = { openMulticast(LsdMessage.GROUP, LsdMessage.PORT) }

    @Volatile
    private var localDiscovery: LocalDiscovery? = null

    private fun startLocalDiscovery(services: CoroutineScope) {
        val discovery = LocalDiscovery(
            torrents = ::announcedLocally,
            onPeer = { infoHash, peer -> registry.find(infoHash)?.connectDiscovered(listOf(peer)) },
            onFailure = { log.record(Area.LOCAL_DISCOVERY, it) },
            open = openLocalNetwork,
        )
        localDiscovery = discovery
        services.launch { discovery.run() }
    }

    /**
     * The torrents that the local network may hear of, with our port. BEP 27 keeps private ones out. Whoever wants
     * to go through a proxy or to stay anonymous does not want to be seen here either.
     */
    private fun announcedLocally(): Map<Sha1Hash, Int> {
        val port = boundListenPort
        if (port == 0 || !settings.getBool(BoolSetting.ENABLE_LSD) || isAnonymous || routeOf(Traffic.PEER) != Route.DIRECT) return emptyMap()
        return torrents().filter { it.isActive && !it.torrent.isPrivate }.associate { it.id.wire to port }
    }

    private fun wantsDht() = enableDht && settings.getBool(BoolSetting.ENABLE_DHT)

    /** Bind TCP, unless we are anonymous, and UDP if anything needs it, both to one port. */
    private suspend fun bindListenSockets(services: CoroutineScope) {
        val needsUdp = enableUtp || wantsDht()
        var triesLeft = if (listenPort == 0 && needsUdp) MAX_PORT_TRIES else 1
        while (true) {
            // anonymous_mode: refuse to even open a listen socket (no inbound, no identifying port).
            if (!isAnonymous) startListening(services, listenPort)
            if (!needsUdp) return
            try {
                val port = server?.localPort ?: listenPort
                sharedUdp = network.bindLastingUdp(port, host = listenBindHost()).also { socket ->
                    socket.block()
                    socket.onOutage = { if (it == null) listenFailure = null else listenFailed(socket.localPort, "UDP", it) }
                }
                boundListenPort = sharedUdp!!.localPort
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The system chose a port that is free for TCP and not for UDP. Another one may do.
                if (--triesLeft <= 0) {
                    listenFailed(server?.localPort ?: listenPort, "UDP", e)
                    throw e
                }
                stopListening()
            }
        }
    }

    private fun alertListening(port: Int, socketType: String) = postAlert(ListenSucceededAlert(listenBindHost(), port, socketType))

    private fun listenFailed(port: Int, socketType: String, cause: Exception) {
        val failure = log.record(Area.LISTEN, cause)
        listenFailure = failure
        val interfaces = settings.getString(StringSetting.LISTEN_INTERFACES)
        postAlert(ListenFailedAlert(interfaces, listenBindHost(), port, "sock_bind", socketType, failure.message))
    }

    /** Undo [bringUp], however far it got. */
    private suspend fun takeDown() {
        stopListeningFully()
        dht?.close()
        dht = null
        utpManager?.close()
        utpManager = null
        sharedUdp?.close()
        sharedUdp = null
        routeJob?.cancelAndJoin()
        strangers.coroutineContext.job.cancelAndJoin()
        strangers = CoroutineScope(work.coroutineContext + SupervisorJob(job))
        services?.coroutineContext?.job?.cancelAndJoin()
        services = null
    }

    /**
     * Run [block], which talks to peers or trackers for no torrent in particular. If the engine
     * becomes anonymous meanwhile, or stops being so, it is cut short and starts over after that.
     */
    private suspend fun <T> onThisRoute(block: suspend () -> T): T {
        while (true) {
            val scope = strangers
            val attempt = scope.async { block() }
            try {
                return attempt.await()
            } catch (e: CancellationException) {
                attempt.cancel()
                currentCoroutineContext().ensureActive()
                if (scope.isActive) throw e // a time limit of its own
                check(phase != EnginePhase.CLOSED && job.isActive) { "the engine is closed" }
                lifecycle.withLock { } // until the change is through
            }
        }
    }

    /**
     * Point the shared UDP socket where the current proxy settings want it, and wait for the
     * outcome. Nothing goes in or out in between, so no datagram takes the old way. With
     * [asSomebodyElse] nobody can tell from what we send that it is still us. Hold `lifecycle`.
     */
    private suspend fun rerouteUdp(asSomebodyElse: Boolean = false) {
        val socket = sharedUdp ?: return
        socket.block()
        routeJob?.cancelAndJoin()
        socket.block() // the old one may have opened a way since
        // The last ones that came. For their peers we have moved as well.
        utpManager?.abortAll()
        if (asSomebodyElse) {
            votesLock.withLock {
                addressVotes.clear()
                externalIp = null
            }
            dht?.changeIdentity()
        }
        // Whatever failed was on the old way.
        isRouted = false
        proxyFailure = null
        val settled = CompletableDeferred<Unit>()
        val routing = work.launch { routeUdp(socket) { settled.complete(Unit) } }
        val _ = routing.invokeOnCompletion { settled.complete(Unit) }
        routeJob = routing
        if (closing) routeJob?.cancel()
        settled.await()
    }

    /** Keep [socket] on its way through the proxy for as long as this runs. It is blocked whenever there is none. */
    private suspend fun routeUdp(socket: UdpSocket, onSettled: () -> Unit) {
        var fails = 0
        while (true) {
            val problem = try {
                val proxy = network.proxyFor(Traffic.PEER)
                if (proxy == null) {
                    socket.goDirect()
                    isRouted = true
                    return
                }
                val relay = network.openUdpRelay(proxy)
                socket.goThrough(relay)
                proxyFailure = null
                isRouted = true
                fails = 0
                onSettled()
                relay.awaitEnd()
                Failure(Area.PROXY, FailureKind.PROXY, proxyUrl(), "the proxy closed the UDP relay")
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutboundBlockedException) {
                // Trying again will not help. A change of the settings starts this over.
                socket.block()
                proxyFailed(failureOf(Area.PROXY, e, proxyUrl()))
                return
            } catch (e: Exception) {
                failureOf(Area.PROXY, e, proxyUrl())
            }
            socket.block()
            proxyFailed(problem)
            onSettled()
            delay(minOf(MAX_PROXY_RETRY_MS, 1_000L shl minOf(fails++, 6)))
        }
    }

    private fun proxyFailed(failure: Failure) {
        isRouted = false
        proxyFailure = log.record(failure)
        postAlert(UdpErrorAlert(proxyUrl()?.substringAfter("://").orEmpty(), "proxy", failure.message))
    }

    private fun proxyUrl(): String? = network.proxy?.let { proxy ->
        val scheme = when (proxy) {
            is Socks5Config -> "socks5"
            is Socks4Config -> "socks4"
            is HttpProxyConfig -> "http"
        }
        "$scheme://" + if (':' in proxy.host) "[${proxy.host}]:${proxy.port}" else "${proxy.host}:${proxy.port}"
    }

    /**
     * The bind address for the listen sockets, honouring `listen_interfaces`: the first interface's
     * address when set (and a literal), else the IPv4 wildcard. A bare `"[::]"`/`"::"` requests the
     * IPv6 dual-stack wildcard (libtorrent's `listen_interface` address-family selection).
     */
    private fun listenBindHost(): String {
        val ifaces = settings.getString(StringSetting.LISTEN_INTERFACES)
        if (ifaces.isBlank()) return "0.0.0.0"
        // listen_interfaces is "addr:port[,addr:port…]"; take the first address component.
        val first = ifaces.split(',').firstOrNull()?.trim() ?: return "0.0.0.0"
        return when {
            first.startsWith("[") -> first.substringAfter('[').substringBefore(']') // [::]:port
            first == "::" -> "::"
            else -> first.substringBeforeLast(':', first).ifBlank { "0.0.0.0" }
        }
    }

    /**
     * Route peers, trackers, web seeds and the DHT through a SOCKS5 proxy (RFC 1928; RFC-1929
     * username/password auth when [username] is given). Pass null to go direct. UDP goes through
     * the proxy's relay. The port of `settings_pack`'s proxy_* knobs.
     *
     * Open connections stay as they are, as in libtorrent.
     */
    public suspend fun setSocks5Proxy(host: String?, port: Int = 0, username: String? = null, password: String? = null) {
        useProxy(ProxyType.SOCKS5, host, port, username, password)
    }

    /**
     * Route all TCP connections through an HTTP CONNECT proxy (HTTP Basic auth when given). It
     * cannot carry UDP, so µTP, the DHT and UDP trackers stop.
     */
    public suspend fun setHttpProxy(host: String?, port: Int = 0, username: String? = null, password: String? = null) {
        useProxy(ProxyType.HTTP, host, port, username, password)
    }

    /**
     * Route all TCP connections through a SOCKS4/4a proxy ([username] = SOCKS4 USERID). It cannot
     * carry UDP, so µTP, the DHT and UDP trackers stop.
     */
    public suspend fun setSocks4Proxy(host: String?, port: Int = 0, username: String? = null) {
        useProxy(ProxyType.SOCKS4, host, port, username, null)
    }

    /** This goes by way of the settings, so that the next [applySettings] or [start] keeps it. */
    private suspend fun useProxy(type: Int, host: String?, port: Int, username: String?, password: String?) {
        applySettings(
            SettingsPack().apply {
                setInt(IntSetting.PROXY_TYPE, if (host == null) ProxyType.NONE else type)
                setString(StringSetting.PROXY_HOSTNAME, host.orEmpty())
                setInt(IntSetting.PROXY_PORT, port)
                setString(StringSetting.PROXY_USERNAME, username.orEmpty())
                setString(StringSetting.PROXY_PASSWORD, password.orEmpty())
            },
        )
    }

    /** The proxy that [from] describes, the port of `session_impl::update_proxy`. */
    private fun proxyIn(from: SettingsPack): ProxyConfig? {
        val type = from.getInt(IntSetting.PROXY_TYPE)
        val host = from.getString(StringSetting.PROXY_HOSTNAME)
        val port = from.getInt(IntSetting.PROXY_PORT)
        val user = from.getString(StringSetting.PROXY_USERNAME).ifEmpty { null }
        val pass = from.getString(StringSetting.PROXY_PASSWORD).ifEmpty { null }
        require(type == ProxyType.NONE || host.isNotBlank()) { "proxy_type is set and proxy_hostname is not" }
        return when (type) {
            ProxyType.NONE -> null
            ProxyType.SOCKS4 -> Socks4Config(host, port, user)
            ProxyType.SOCKS5, ProxyType.SOCKS5_PW -> Socks5Config(host, port, user, pass)
            ProxyType.HTTP, ProxyType.HTTP_PW -> HttpProxyConfig(host, port, user, pass)
            else -> throw IllegalArgumentException("proxy_type $type is not supported")
        }
    }

    private fun SettingsPack.copyFrom(other: SettingsPack) = other.forEach { name, value ->
        when (value) {
            is Int -> setInt(name, value)
            is Boolean -> setBool(name, value)
            is String -> setString(name, value)
        }
    }

    /**
     * Take over [change], and point the network where the settings then want it. Everything is
     * checked before anything changes, and at no point is there less protection than before or
     * after. Hold `lifecycle`.
     */
    private suspend fun applyNetworkSettings(change: SettingsPack) {
        val next = SettingsPack().also { it.copyFrom(settings); it.copyFrom(change) }
        val proxy = proxyIn(next)
        val anonymous = next.getBool(BoolSetting.ANONYMOUS_MODE)
        val running = phase == EnginePhase.RUNNING
        val switches = anonymous != isAnonymous
        suspend fun switch() {
            val before = listOf(network.requireProxy, network.proxyPeers, network.proxy)
            val reroutes = before != listOf(anonymous, next.getBool(BoolSetting.PROXY_PEER_CONNECTIONS), proxy)
            // To the peers we have another address afterwards, and they would not know what the packets belong to.
            if (reroutes) {
                utpManager?.closeAll(GOODBYE_MS)
                // Those that came meanwhile. Without a goodbye, a peer would refuse us when we call it again.
                utpManager?.closeAll(SHORT_GOODBYE_MS)
            }
            if (anonymous) network.requireProxy = true
            settings.copyFrom(change)
            network.proxyPeers = settings.getBool(BoolSetting.PROXY_PEER_CONNECTIONS)
            network.proxyTrackers = settings.getBool(BoolSetting.PROXY_TRACKER_CONNECTIONS)
            network.proxyHostnames = settings.getBool(BoolSetting.PROXY_HOSTNAMES)
            network.proxy = proxy
            network.requireProxy = anonymous
            isAnonymous = anonymous
            if (reroutes) rerouteUdp(asSomebodyElse = switches)
        }
        nonCancellable {
            if (switches && running) startOverWith(anonymous, asSomebodyElse = true, ::switch) else switch()
        }
    }

    /**
     * Accept connections again after anonymous mode, on the port that the DHT and µTP have kept if
     * they are in use. If the port is taken, the next [applySettings] tries again. Hold `lifecycle`.
     */
    private suspend fun listenAgain() {
        if (phase != EnginePhase.RUNNING || isAnonymous || server != null) return
        val before = advertisedPort()
        startListening(services ?: return, if (sharedUdp != null) boundListenPort else listenPort)
        server?.let { alertListening(it.localPort, TorrentSession.TCP) }
        // The torrents have been running since before that, and may have told the trackers the old one.
        if (advertisedPort() != before) for (session in torrents()) if (session.isActive) session.announceAgain()
        startNatTraversal()
    }

    /**
     * End every connection, call [switch], and begin again. With [asSomebodyElse] that is with other peer
     * ids: those that were connected know us by our address or by our id, and must not see the other one.
     * A torrent that is added meanwhile waits, so that it cannot begin with what was true before. Hold `lifecycle`.
     */
    private suspend fun startOverWith(anonymous: Boolean, asSomebodyElse: Boolean, switch: suspend () -> Unit) = registryLock.withLock {
        if (anonymous) stopListeningFully()
        val known = strangers // those that come from now on do not even begin
        known.coroutineContext.job.cancelAndJoin()
        val switched = CompletableDeferred<Unit>()
        try {
            coroutineScope {
                val ended = (registry.sessions.values + leaving.values).map { session ->
                    val end = CompletableDeferred<Unit>()
                    val restart = launch {
                        session.startOver(if (!asSomebodyElse) null else if (anonymous) randomPeerId() else peerId) {
                            end.complete(Unit)
                            switched.await()
                        }
                    }
                    val _ = restart.invokeOnCompletion { end.complete(Unit) }
                    end
                }
                val _ = ended.awaitAll()
                // The router can only be told while we may still talk to it directly.
                try {
                    if (anonymous) stopNatTraversal()
                    switch()
                } finally {
                    switched.complete(Unit)
                }
            }
        } finally {
            strangers = CoroutineScope(work.coroutineContext + SupervisorJob(job))
        }
    }

    /**
     * Tell the engine that the way to the network is another one now, for example because the device has
     * gone from Wi-Fi to mobile data, or has slept. The engine does not notice that by itself. It drops all
     * connections, opens its sockets again on the same ports, connects to its peers again, tells the trackers
     * and the DHT, and asks the router for new port mappings. The torrents keep what they have.
     *
     * It returns when the sockets are open again. If a port cannot be had, the engine goes on trying, and
     * [status] says so. This does nothing while the engine is not running.
     */
    public suspend fun networkChanged(): Unit = lifecycle.withLock {
        if (phase != EnginePhase.RUNNING) return
        nonCancellable {
            localDiscovery?.networkChanged()
            startOverWith(isAnonymous, asSomebodyElse = isAnonymous) {
                forgetNatTraversal() // the router that had them may be out of reach
                votesLock.withLock {
                    addressVotes.clear()
                    externalIp = null
                }
                if (server != null) {
                    stopListeningFully()
                    log.quietly(Area.LISTEN) { services?.let { startListening(it, boundListenPort) } }
                }
                sharedUdp?.let { socket ->
                    socket.block()
                    // It goes on in the background if the port is taken.
                    val _ = withTimeoutOrNull(REOPEN_TIMEOUT_MS) { socket.reopen() }
                }
                rerouteUdp(asSomebodyElse = isAnonymous)
            }
            if (isAnonymous) return@nonCancellable
            if (server == null) services?.launch { listenUntilItWorks(null) }
            startNatTraversal()
        }
    }

    /** Listen again in place of [dead], and try that until it works or somebody else has done it. */
    private suspend fun listenUntilItWorks(dead: TcpServer?) {
        var pause = MIN_LISTEN_RETRY_MS
        while (true) {
            val isOver = lifecycle.withLock {
                if (phase != EnginePhase.RUNNING || isAnonymous || server !== dead && server != null) return
                nonCancellable {
                    stopListeningFully()
                    try {
                        listenAgain()
                        true
                    } catch (_: Exception) { // it is in the log
                        false
                    }
                }
            }
            if (isOver) return
            delay(pause)
            pause = minOf(pause * 2, MAX_LISTEN_RETRY_MS)
        }
    }

    /** Cap session-wide upload at [bytesPerSecond] (0 = unlimited). `upload_rate_limit`. */
    public fun setUploadRateLimit(bytesPerSecond: Int) {
        settings.setInt(IntSetting.UPLOAD_RATE_LIMIT, bytesPerSecond)
        rateLimiter.setUploadLimit(bytesPerSecond)
    }

    /** Cap session-wide download at [bytesPerSecond] (0 = unlimited). `download_rate_limit`. */
    public fun setDownloadRateLimit(bytesPerSecond: Int) {
        settings.setInt(IntSetting.DOWNLOAD_RATE_LIMIT, bytesPerSecond)
        rateLimiter.setDownloadLimit(bytesPerSecond)
    }

    /**
     * Update the session-wide `connections_limit` live, for all torrents. When it goes below the
     * number of connections there are, nobody is disconnected, but no new one is made until enough
     * peers have left. The port of `session_impl::update_connections_limit`.
     */
    public fun setConnectionsLimit(limit: Int) {
        settings.setInt(IntSetting.CONNECTIONS_LIMIT, limit)
        connections.limit = limit
    }

    // --- live settings re-application (port of session_impl::apply_settings) ---------

    /**
     * Re-apply a (possibly partial) [pack] of settings to the running engine and its
     * sessions. This is the port of `session::apply_settings`. It copies every override in [pack] into this engine's
     * live [settings]. [EngineSettings.supportOf] says when each of them has an effect.
     *
     * When only the proxy changes, open TCP connections stay as they are, as in libtorrent. Those
     * over µTP end, because their packets would come from another address, and the peers are called
     * again. When anonymous mode is switched on or off, all of them end, and the torrents start over.
     *
     * @return the settings in [pack] that ask for something that this engine does not do, see
     *   [EngineSettings.ignoredIn]. It would be wrong to promise a user what they say.
     * @throws IllegalArgumentException if a proxy type is set that has no host or is not supported.
     *   Nothing has changed then, so a mistake here does not expose anything.
     * @throws Exception if anonymous mode was switched off and the listen port is taken by now. All
     *   the settings are in force then, and the next call tries to listen again.
     */
    public suspend fun applySettings(pack: SettingsPack): List<Int> = lifecycle.withLock {
        val mappingBefore = wantsUpnp() to natPmpGateway()
        applyNetworkSettings(pack)
        if (phase == EnginePhase.RUNNING && !isAnonymous && mappingBefore != wantsUpnp() to natPmpGateway()) {
            val port = advertisedPort()
            stopNatTraversal()
            startNatTraversal()
            tellPort(port)
        }
        rateLimiter.setUploadLimit(settings.getInt(IntSetting.UPLOAD_RATE_LIMIT))
        rateLimiter.setDownloadLimit(settings.getInt(IntSetting.DOWNLOAD_RATE_LIMIT))
        connections.limit = settings.getInt(IntSetting.CONNECTIONS_LIMIT)
        listenAgain()
        EngineSettings.ignoredIn(pack).also(::warnOfIgnored)
    }

    /** The settings in force that ask for something that this engine does not do, see [EngineSettings.ignoredIn]. */
    public val ignoredSettings: List<Int> get() = EngineSettings.ignoredIn(settings)

    private fun warnOfIgnored(names: List<Int>) {
        for (name in names) log.record(Area.SETTINGS, FailureKind.UNSUPPORTED, "${SettingsPack.nameForSetting(name).ifEmpty { name.toString() }} has no effect")
    }

    // --- alert delivery -------------------------------------------------------------

    /**
     * Buffer one alert (off the hot path). The alerts of all torrents come here too. Honours the
     * `alert_mask` from [settings]: an alert whose [Alert.category] shares no bit with the mask is
     * dropped (mirroring `alert_manager::should_post`), and with a mask of 0 that is every one. When
     * nobody takes them, the oldest are lost, whatever they are about, and counted in [droppedAlerts]. So
     * are those that go over the limit for what strangers can cause, see [limits].
     */
    internal fun postAlert(a: Alert) {
        val mask = settings.getInt(IntSetting.ALERT_MASK)
        if ((a.category and mask) == 0) return // filtered out by alert_mask
        if (limits[a.type]?.allow() == false) return alertsDropped.update { it + 1 }
        alertsWaiting.update { it + 1 }
        if (!alerts.post(a)) alertsWaiting.update { it - 1 } // the engine is closed
    }

    /**
     * Drain and return all buffered alerts, oldest first (the port of `session::pop_alerts`). The
     * queue is emptied; a fresh batch accumulates for the next call.
     */
    public fun popAlerts(): List<Alert> = buildList {
        while (size < ALERT_QUEUE_SIZE) add(alerts.poll() ?: break)
        alertsWaiting.update { it - size }
    }

    /**
     * The alerts as they come, instead of [popAlerts]. Each alert goes to one taker only, so collect
     * this in one place. It ends when the engine is closed and the last alert was taken.
     */
    public val alertFlow: Flow<Alert> = object : Flow<Alert> {
        // Not `flow { }`: that looks again whether the collector is cancelled, and the alert would be lost.
        override suspend fun collect(collector: FlowCollector<Alert>) {
            while (true) {
                val alert = alerts.next() ?: break
                alertsWaiting.update { it - 1 }
                collector.emit(alert)
            }
        }
    }

    // --- session control ------------------------------------------------------------

    /**
     * Pause every torrent (`session::pause`). Each torrent sends event=stopped and flushes. It is as if you
     * had paused each of them, so resume data that is saved after this says so too.
     */
    public suspend fun pauseSession() {
        coroutineScope { for (t in torrents()) launch { t.pause() } }
    }

    /** Resume every torrent (`session::resume`). One that is closed at that moment stays so. */
    public suspend fun resumeSession() {
        coroutineScope { for (t in torrents()) launch { log.quietly(Area.INTERNAL) { t.resume() } } }
    }

    /** Accept inbound TCP peers and route each to the matching torrent by info-hash. */
    private suspend fun startListening(services: CoroutineScope, port: Int) {
        val listening = try {
            network.bindTcp(port, host = listenBindHost())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            listenFailed(port, TorrentSession.TCP, e)
            throw e
        }
        listenFailure = null
        server = listening
        boundListenPort = listening.localPort
        services.launch {
            var failures = 0 // in a row
            while (true) {
                val conn = try {
                    listening.accept().also { failures = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (server !== listening) break // closed by us
                    log.record(Area.ACCEPT, e)
                    // Out of open files, for example. A caller that has hung up already is one as well, and nobody
                    // else should have to wait for that.
                    if (++failures > 1) delay(ACCEPT_RETRY_MS)
                    if (failures < MAX_ACCEPT_FAILURES) continue
                    // The system has taken the socket away, as iOS does when it suspends an app.
                    services.launch { listenUntilItWorks(listening) }
                    break
                }
                val ticket = admit(conn.remoteAddress)
                if (ticket == null) {
                    conn.close()
                    continue
                }
                val routing = strangers.launch { routeInbound(conn.asByteStream(), TorrentSession.TCP, { conn.close() }) { ticket.leave() } }
                val _ = routing.invokeOnCompletion {
                    ticket.leave() // it may not even have begun
                    conn.close()
                }
            }
        }
    }

    private fun stopListening() {
        val listening = server
        server = null
        listening?.close()
    }

    /** Like [stopListening], but when it returns, nobody can connect any more and the port is free. */
    private suspend fun stopListeningFully() {
        val listening = server ?: return
        stopListening()
        network.awaitClosed(listening)
    }

    /** A place in the gate for a connection from [address], or null if there is none. */
    private fun admit(address: String): InboundGate.Ticket? = inboundGate.enter(hostOf(address).orEmpty()).also {
        if (it == null) log.record(Area.INBOUND, FailureKind.REFUSED, "too many connections are in their handshakes")
    }

    /** Accept one inbound µTP peer: detect plaintext/MSE and route by info-hash. */
    private suspend fun acceptUtpPeer(mgr: UtpSocketManager, stream: UtpStream) {
        try {
            if (anonymousMode()) return // it does not accept anyone over TCP either
            val ticket = admit(stream.remoteAddress) ?: return
            val routing = strangers.launch { routeInbound(stream, TorrentSession.UTP, { mgr.disconnect(stream) }, ticket::leave) }
            val _ = routing.invokeOnCompletion { ticket.leave() }
            try {
                routing.join()
            } finally {
                routing.cancel()
            }
        } finally {
            nonCancellable { mgr.disconnect(stream) }
        }
    }

    /**
     * Route one inbound connection (over any transport): find out which torrent it is for, and hand
     * it to that one. Returns when the connection is over. The caller closes it then, and [close] is
     * for the torrent, if it wants to end it before. [onSettled] is called once the handshakes are over.
     */
    private suspend fun routeInbound(stream: ByteStream, transport: String, close: suspend () -> Unit, onSettled: () -> Unit) {
        try {
            if (transport == TorrentSession.TCP && !settings.getBool(BoolSetting.ENABLE_INCOMING_TCP)) {
                log.record(Area.INBOUND, FailureKind.BLOCKED, "enable_incoming_tcp is off")
                return
            }
            if (hostOf(stream.remoteAddress)?.let(::isFiltered) == true) {
                postAlert(PeerBlockedAlert(null, null, stream.remoteAddress, PeerBlockReason.IP_FILTER))
                return
            }
            postAlert(IncomingConnectionAlert(stream.remoteAddress, transport))
            val timeoutMs = settings.getInt(IntSetting.HANDSHAKE_TIMEOUT).coerceAtLeast(1) * 1000L
            val answer = withTimeoutOrNull(timeoutMs) { Hello(readHello(stream)) }
            if (answer == null) {
                log.record(Area.INBOUND, FailureKind.TIMEOUT, "no handshake")
                return
            }
            val (secured, hello) = answer.of ?: run {
                log.record(Area.INBOUND, FailureKind.PROTOCOL, "no usable handshake, or an encryption that is not allowed")
                return
            }
            // It stays in the gate until the torrent has admitted it or turned it away.
            val session = registry.find(hello.infoHash)
            val magnet = if (session == null) magnets.value.firstOrNull { it.wireHash == hello.infoHash } else null
            when {
                session != null -> session.acceptInbound(secured, close, hello, transport, onSettled)
                magnet != null -> takeMetadataFrom(secured, hello, magnet)
                else -> log.record(Area.INBOUND, FailureKind.REFUSED, "it wants a torrent that is not here")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.record(Area.INBOUND, e)
        }
    }

    /** A magnet link that waits for its metadata. Peers that call us can bring it as well. */
    private class MagnetWait(val wireHash: Sha1Hash, val verifyHashes: List<Digest>) {
        val streamKey = MseCrypto.req2StreamKeyHash(wireHash)
        val metadata = CompletableDeferred<ByteArray>()

        /** They keep their place among the callers meanwhile, so there are not many. */
        val askers = Semaphore(MAX_METADATA_CALLERS)
    }

    private val magnets = MutableStateFlow(emptyList<MagnetWait>())

    /** Ask a peer that has called us for the metadata of [magnet]. */
    private suspend fun takeMetadataFrom(stream: ByteStream, hello: Handshake, magnet: MagnetWait) {
        if (!magnet.askers.tryAcquire()) return
        try {
            val metadata = withTimeoutOrNull(METADATA_TIMEOUT_MS) {
                coroutineScope {
                    val asking = async { fetchMetadataOver(stream, magnet.wireHash, magnet.verifyHashes) { it.completeInboundHandshake(hello) } }
                    select {
                        asking.onAwait { it }
                        magnet.metadata.onAwait { null } // from somebody else
                    }.also { asking.cancel() }
                }
            }
            if (metadata != null) magnet.metadata.complete(metadata)
        } finally {
            magnet.askers.release()
        }
    }

    private fun isFiltered(host: String): Boolean = ipFilter.blocks(host)

    /** Tells an answer of null apart from none. */
    private class Hello(val of: Pair<ByteStream, Handshake>?)

    /**
     * Read the opening bytes, tell a plaintext BitTorrent handshake from an MSE/PE DH key, and do
     * the encryption handshake if there is one. Null if `in_enc_policy` does not allow it.
     */
    private suspend fun readHello(stream: ByteStream): Pair<ByteStream, Handshake>? {
        val first = stream.readExactly(Handshake.LENGTH)
        val policy = settings.getInt(IntSetting.IN_ENC_POLICY)
        if (Mse.looksLikePlaintextHandshake(first)) {
            if (policy == EncPolicy.PE_FORCED) return null // encryption required
            return Handshake.decode(first)?.let { stream to it }
        }
        if (policy == EncPolicy.PE_DISABLED) return null // encryption refused
        val (secured, selected) = Mse.accept(
            PrefixedByteStream(first, stream),
            allowedEncLevel = settings.getInt(IntSetting.ALLOWED_ENC_LEVEL),
            preferRc4 = settings.getBool(BoolSetting.PREFER_RC4),
            find = { key -> registry.findStreamKey(key) ?: magnets.value.firstOrNull { it.streamKey == key }?.wireHash },
        )
        // the key proves knowledge of one torrent, so the handshake may not name another
        val hello = Handshake.decode(secured.readExactly(Handshake.LENGTH)) ?: return null
        val session = registry.find(selected)
        val isSame = if (session == null) hello.infoHash == selected else registry.find(hello.infoHash) === session
        return if (isSame) secured to hello else null
    }

    /**
     * Join the DHT via well-known router nodes (e.g. `router.bittorrent.com:6881`). Returns how many
     * of them have answered, which is 0 when the DHT is off. One is enough.
     */
    public suspend fun bootstrapDht(routers: List<HostPort>): Int {
        val (answered, unknown) = (dht ?: return 0).bootstrap(routers)
        if (answered == 0 && routers.isNotEmpty()) {
            val failure =
                if (unknown == routers.size) log.record(Area.DHT, FailureKind.NAME_LOOKUP, "none of the ${routers.size} routers was found")
                else log.record(Area.DHT, FailureKind.TIMEOUT, "none of the ${routers.size} routers has answered")
            postAlert(DhtErrorAlert("bootstrap", failure.message))
        }
        if (answered > 0) postAlert(DhtBootstrapAlert())
        return answered
    }

    /**
     * Add a torrent as [spec] says, and begin with it unless it is to be paused. Everything in [spec] is
     * in force before anybody hears of the torrent. This returns after the first round of announces, or at
     * once if it is paused or has to wait for its turn, see [activeLimit].
     *
     * If the caller is cancelled meanwhile, the torrent is taken out again and closed. If the same torrent
     * is just being removed, this waits until that is over, so that they do not share the files.
     *
     * @throws IllegalStateException if the engine is not running.
     * @throws TorrentRemovedException if somebody removes it before it has started.
     * @throws TorrentException with [LibtorrentError.DUPLICATE_TORRENT] if it is there already, and
     *   [TorrentAddSpec.ifPresent] does not say to take that one. With
     *   [LibtorrentError.REQUIRES_SSL_CONNECTION] if it is an SSL torrent.
     * @throws IllegalArgumentException if the resume data belongs to another torrent.
     * @throws UnsupportedResumeException if the resume data asks for something that we cannot do.
     */
    public suspend fun addTorrent(spec: TorrentAddSpec): TorrentSession {
        var isNew = false
        val session = try {
            if (spec.torrent.sslCertificate != null) throw TorrentException(LibtorrentError.REQUIRES_SSL_CONNECTION, "KiteTorrent has no TLS between peers")
            val snapshot = spec.snapshot()
            requireOurs(spec.torrent, snapshot) // before there is a storage that somebody would have to close
            register(spec.torrent, spec.ifPresent) {
                newSession(spec.torrent, spec.storage(spec.torrent), snapshot, spec.resumeCheck).also { isNew = true }
            }
        } catch (e: Exception) {
            alertNotAdded(spec.torrent, e)
            throw e
        }
        if (!isNew) return session
        try {
            session.connect(spec.peers) // they wait until it has started
            session.start()
        } catch (e: Throwable) {
            alertNotAdded(spec.torrent, e) // which takes back that it was added
            removeTorrent(session)
            throw e
        }
        return session
    }

    private fun alertNotAdded(torrent: TorrentInfo, e: Throwable) {
        if (e is CancellationException) return
        val category = if (e is TorrentException) "libtorrent" else "system"
        postAlert(AddTorrentAlert(torrent.name, torrent.id, e.message ?: e::class.simpleName ?: "it failed", category))
    }

    /**
     * Add a torrent with its [disk], and begin downloading it. This is short for a [TorrentAddSpec] with
     * nothing else in it. If it is refused, because it is a duplicate, the engine is not running, or
     * [resume] is not acceptable, [disk] is still yours. Later exceptions come after it was closed.
     */
    public suspend fun addTorrent(
        torrent: TorrentInfo,
        disk: DiskIo,
        resume: ResumeSnapshot? = null,
        resumeCheck: ResumeCheck = ResumeCheck.CHANGED_FILES,
    ): TorrentSession = addTorrent(TorrentAddSpec(torrent, { disk }, resume, resumeCheck))

    /** Put the torrent that [create] makes into the [registry], if it is not there yet. */
    private suspend fun register(torrent: TorrentInfo, ifPresent: IfPresent, create: () -> TorrentSession): TorrentSession {
        val infoHash = torrent.id.wire
        while (true) {
            val old = registryLock.withLock {
                check(phase == EnginePhase.RUNNING) { "the engine is not running" }
                // One that has ended is still in there for a moment, while a new one may have taken its place.
                val gone = leaving[infoHash]?.takeIf { it.state != TorrentState.CLOSED }
                val old = gone ?: registry.sessions[infoHash]
                if (old == null || old.state == TorrentState.CLOSED) {
                    val others = registry.sessions - infoHash
                    val limit = activeLimit
                    return create().also {
                        // It is decided here whether it has to wait, before it has done anything.
                        if (limit >= 0 && it.takesTurns && others.values.count { other -> other.takesTurns } >= limit) it.startInQueue()
                        registry = Registry(others + (infoHash to it))
                        // A slot may have become free since it was counted, when nobody knew yet that this one waits.
                        if (it.isQueued) queueSignal.signal()
                        postAlert(AddTorrentAlert(torrent.name, torrent.id))
                    }
                }
                val isLeaving = old.isClosed || old === gone
                if (!isLeaving && ifPresent == IfPresent.RETURN_EXISTING) return old
                old.takeIf { isLeaving }
            }
            if (old == null) throw TorrentException(LibtorrentError.DUPLICATE_TORRENT)
            old.awaitEnd()
        }
    }

    private fun newSession(torrent: TorrentInfo, disk: DiskIo, resume: ResumeSnapshot?, resumeCheck: ResumeCheck): TorrentSession {
        val session = TorrentSession(
            torrent = torrent,
            disk = disk,
            network = network,
            scope = work,
            // anonymous_mode: use a fresh per-torrent random peer-id (no engine-wide identifying id).
            peerId = if (anonymousMode()) randomPeerId() else peerId,
            listenPort = boundListenPort,
            httpTracker = httpTracker,
            settings = settings,
            utp = utpManager,
            limiter = rateLimiter,
            torrentBandwidth = rateLimiter.newTorrentChannels(),
            connections = connections,
            resumeData = resume,
            resumeCheck = resumeCheck,
        )
        session.links = EngineLinks(
            fetcher = fetcher,
            advertisedPort = ::advertisedPort,
            dhtPort = { if (dht == null || anonymousMode()) 0 else natpmpUdp?.grant?.externalPort ?: upnpReported?.udpPort ?: sharedUdp?.localPort ?: 0 },
            searchDht = { nodes -> findOnDht(session, nodes) },
            queueChanged = { queueSignal.signal() },
            onAlert = ::postAlert,
            onExternalAddress = { address, host -> work.launch { voteExternalIp { tracker(address, host) } } },
            onDhtPort = { host, port -> work.launch { log.quietly(Area.DHT) { feedDhtNode(host, port) } } },
            onState = { state ->
                queueSignal.signal()
                // the application may have closed it by itself
                if (state == TorrentState.CLOSED) work.launch { unregister(session) }
            },
            trackerKey = TrackerKey.derive(keySecret, torrent.wireInfoHash()),
            halfOpen = halfOpen,
            ipFilter = { ipFilter },
            failures = log,
        )
        return session
    }

    /**
     * Take a torrent out of the engine for good. First nothing leads to it any more: no incoming
     * connection, no lookup, and no place in the queue. Then all that it does is ended, the trackers
     * are told, and its storage is written out and closed. When this returns, all of that is over, and
     * the same torrent can be added again. The files stay.
     *
     * If several remove or close it at the same time, one of them gets [RemoveTorrentResult.Removed].
     * The others wait too, and get [RemoveTorrentResult.NotFound]. Once begun it is not cancelled.
     * [session] can still be asked for its last numbers after that. Everything that would change it
     * throws a [TorrentRemovedException].
     */
    public suspend fun removeTorrent(session: TorrentSession, options: RemoveTorrentOptions = RemoveTorrentOptions()): RemoveTorrentResult {
        val infoHash = session.id.wire
        val notFound = RemoveTorrentResult.NotFound(session.id)
        return nonCancellable {
            val isOurs = registryLock.withLock {
                val isOurs = registry.sessions[infoHash] === session
                if (isOurs) {
                    registry = Registry(registry.sessions - infoHash)
                    leaving[infoHash] = session
                }
                isOurs || leaving[infoHash] === session
            }
            if (!isOurs) {
                if (session.isClosed) session.awaitEnd()
                return@nonCancellable notFound
            }
            queueSignal.signal()
            try {
                session.end(options) ?: notFound
            } finally {
                registryLock.withLock { if (leaving[infoHash] === session) leaving.remove(infoHash) }
            }
        }
    }

    /** Remove the torrent [id], see the other [removeTorrent]. */
    public suspend fun removeTorrent(id: TorrentId, options: RemoveTorrentOptions = RemoveTorrentOptions()): RemoveTorrentResult =
        // also one that somebody else is removing, because then this has to wait
        registryLock.withLock { listOfNotNull(registry.sessions[id.wire], leaving[id.wire]).firstOrNull { it.id == id } }
            ?.let { removeTorrent(it, options) } ?: RemoveTorrentResult.NotFound(id)

    /** Take [session] out, so that nothing leads to it any more. */
    private suspend fun unregister(session: TorrentSession) {
        registryLock.withLock {
            val rest = registry.sessions.filterValues { it !== session }
            if (rest.size < registry.sessions.size) registry = Registry(rest)
        }
        queueSignal.signal()
    }

    /** The TCP port peers can reach us on. A gateway may have given us another than ours. */
    private fun advertisedPort(): Int = externalPort()?.port ?: boundListenPort

    /** The port of the router that leads to ours, for peers over TCP. */
    private fun externalPort(): ExternalPort? =
        natpmpTcp?.grant?.let { ExternalPort(it.externalPort, PortmapTransport.NATPMP) }
            ?: upnpReported?.tcpPort?.let { ExternalPort(it, PortmapTransport.UPNP) }

    /**
     * Tell [node] of [nodes]. If it knows no others, this waits until it does, because a search would find
     * nobody before that. The rest of them get their time in the scope that this is called in.
     */
    private suspend fun CoroutineScope.introduceTo(node: DhtNode, nodes: List<HostPort>) {
        val all = nodes.map { (host, port) -> launch { log.quietly(Area.DHT) { feedDhtNode(host, port) } } }
        // Somebody else may tell it of others meanwhile, so it is asked and not only [nodes].
        while (statsOf(node)?.nodes == 0 && all.any { it.isActive }) delay(DHT_POLL_MS)
    }

    /**
     * Look [session] up in the DHT, connect to what is found, and announce it there. The DHT hears of
     * [nodes] first.
     */
    private suspend fun findOnDht(session: TorrentSession, nodes: List<HostPort> = emptyList()): Unit = coroutineScope {
        val node = dht ?: return@coroutineScope
        session.minutesSinceDht.value = 0 // so that nobody else does it as well
        introduceTo(node, nodes)
        val infoHash = session.torrent.wireInfoHash()
        var closest = emptyList<Pair<CompactNode, ByteArray>>()
        orAlert(session, "get_peers") {
            val result = node.getPeers(infoHash) { peers -> session.connectDiscovered(peers.map { HostPort(it.address.toString(), it.port) }) }
            closest = result.closestWithTokens
            session.minutesSinceDht.value = if (closest.isEmpty()) null else 0
            if (closest.isEmpty()) session.alert(DhtErrorAlert("get_peers", "no node has answered", session.id))
            else session.alert(DhtReplyAlert(session.torrent.name, session.id, result.peers.size))
        }
        orAlert(session, "announce") {
            if (closest.isNotEmpty() && !anonymousMode() && session.usesDht && node.announce(infoHash, advertisedPort(), closest) == 0) {
                session.alert(DhtErrorAlert("announce", "no node has accepted it", session.id))
            }
        }
    }

    /** Run [block], and say what has gone wrong with [operation] if it fails. */
    private suspend fun orAlert(session: TorrentSession, operation: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // or something was closed under us
        } catch (_: DhtClosedException) {
        } catch (e: Exception) {
            session.alert(DhtErrorAlert(operation, log.record(Area.DHT, e).message, session.id))
        }
    }

    /**
     * Bring the active-torrent count in line with [activeLimit]: pause the newest running
     * torrents over the limit (queue them), and resume the oldest queued ones when slots free. A
     * torrent the app paused itself stays paused, and its freed slot goes to the queue.
     *
     * Only one coroutine does this, one round after the other, so a decision is carried out before
     * the next one is made.
     */
    private suspend fun reconcileQueue() {
        val limit = activeLimit
        val all = torrents()
        val active = all.filter(TorrentSession::takesTurns)
        coroutineScope {
            for (session in all) if (session.isQueued && !session.options.isAutoManaged) launch { session.resumeFromQueue() }
            if (limit >= 0 && active.size > limit) {
                for (session in active.drop(limit)) launch { session.pauseForQueue() }
            } else {
                val room = if (limit < 0) all.size else limit - active.size
                for (session in all.filter { it.isQueued && it.options.isAutoManaged }.take(room)) launch { session.resumeFromQueue() }
            }
        }
    }

    /**
     * Start a download from a magnet link. Connects to [peers] (from the magnet's
     * trackers or the DHT, since discovery is the caller's or the engine's job), fetches the
     * metadata from the first cooperative peer via BEP-9 `ut_metadata`, builds a
     * [TorrentInfo], then begins a normal download with the disk [diskFactory] produces.
     * Several are asked at a time, and it gives up after five minutes.
     *
     * The torrent begins with the web seeds, the DHT nodes and the choice of files in [magnet]. To begin
     * with something else, such as other options, change the [TorrentAddSpec] in [configure]. It is in
     * force before the torrent does anything, but only after the search for the metadata.
     *
     * @throws EngineException with [EngineException.Reason.NO_METADATA] if no peer could supply the
     *   metadata, or with [EngineException.Reason.NO_PEERS] if [peers] is empty.
     * @throws IllegalArgumentException if [magnet] has no info-hash.
     * @throws TorrentException if the metadata makes no usable torrent, or the torrent is there already.
     */
    public suspend fun addMagnet(
        magnet: MagnetLink,
        peers: List<HostPort>,
        configure: (TorrentAddSpec) -> TorrentAddSpec = { it },
        diskFactory: (TorrentInfo) -> DiskIo,
    ): TorrentSession = addMagnet(magnet, Attempt(log), configure, diskFactory) { found -> found(peers, false) }

    /** Tells of peers, and whether they come from the DHT. */
    private fun interface OnFound {
        suspend operator fun invoke(peers: List<HostPort>, fromDht: Boolean)
    }

    /** All peers come from [search], and each is asked as soon as it is known. */
    private suspend fun addMagnet(
        magnet: MagnetLink,
        attempt: Attempt,
        configure: (TorrentAddSpec) -> TorrentAddSpec,
        diskFactory: (TorrentInfo) -> DiskIo,
        search: suspend (OnFound) -> Unit,
    ): TorrentSession {
        // A btmh-only (v2) magnet has no v1 hash. The metadata must fit every hash that the link has.
        val wireHash = wireHashOf(magnet)
        val verifyHashes: List<Digest> = listOfNotNull(magnet.infoHashV1, magnet.infoHashV2)
        val id = TorrentId(magnet.infoHashV1, magnet.infoHashV2)
        val fromDht = MutableStateFlow(emptySet<HostPort>())
        val fromElsewhere = MutableStateFlow(emptySet<HostPort>())
        val (torrent, source) = try {
            val metadata = onThisRoute {
                fromDht.value = emptySet()
                fromElsewhere.value = emptySet()
                fetchMetadata(wireHash, verifyHashes, attempt) { onNew ->
                    search { peers, isDht ->
                        val fresh = peers.toSet() - fromDht.value - fromElsewhere.value
                        (if (isDht) fromDht else fromElsewhere).update { (it + peers).take(MAX_DISCOVERED_PEERS).toSet() }
                        onNew(fresh)
                    }
                }
            }
            if (metadata == null) {
                val isAnyone = fromDht.value.isNotEmpty() || fromElsewhere.value.isNotEmpty()
                throw EngineException(if (isAnyone) EngineException.Reason.NO_METADATA else EngineException.Reason.NO_PEERS, attempt.failures)
            }
            TorrentInfo.fromInfoDict(metadata.first, magnet.trackers.map(::listOf)) to metadata.second
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            postAlert(MetadataFailedAlert(magnet.displayName, id, e.message ?: e::class.simpleName ?: "it failed"))
            throw e
        }
        postAlert(MetadataReceivedAlert(torrent.name, torrent.id))
        // They have the data too, first of all the one that had the metadata, which need not be among those
        // that we kept. That a torrent is private shows only now, and then the DHT does not count.
        val first = setOfNotNull(source)
        val peers = when {
            torrent.isPrivate && source !in fromElsewhere.value -> fromElsewhere.value
            torrent.isPrivate -> first + fromElsewhere.value
            else -> first + fromElsewhere.value + fromDht.value
        }.toList()
        return addTorrent(
            configure(
                TorrentAddSpec(
                    torrent, diskFactory,
                    webSeeds = magnet.webSeeds,
                    dhtNodes = magnet.dhtNodes,
                    peers = peers,
                    filePriorities = magnet.selectOnly?.let { wanted -> List(torrent.numFiles) { if (it in wanted) DownloadPriority.DEFAULT_PRIORITY else DownloadPriority.DONT_DOWNLOAD } },
                ),
            ),
        )
    }

    /** The 20 bytes by which peers and trackers know the torrent, also when it has only a v2 hash. */
    private fun wireHashOf(magnet: MagnetLink): Sha1Hash =
        requireNotNull(magnet.infoHashV1 ?: magnet.infoHashV2?.truncated()) { "the magnet link has no info-hash" }

    /**
     * Ask the peers that [search] finds for the metadata, a few at a time, until one has it. When the
     * search is over there is a limit to how long the rest may take.
     */
    private suspend fun fetchMetadata(
        wireHash: Sha1Hash,
        verifyHashes: List<Digest>,
        attempt: Attempt,
        search: suspend (onNew: (Collection<HostPort>) -> Unit) -> Unit,
    ): Pair<ByteArray, HostPort?>? {
        val wait = MagnetWait(wireHash, verifyHashes)
        magnets.update { it + wait }
        try {
            return fetchMetadata(wait, attempt, search)
        } finally {
            magnets.update { it - wait }
        }
    }

    private suspend fun fetchMetadata(
        wait: MagnetWait,
        attempt: Attempt,
        search: suspend (onNew: (Collection<HostPort>) -> Unit) -> Unit,
    ): Pair<ByteArray, HostPort?>? = coroutineScope {
        val rest = PeersInTurn()
        var isAnyone = false
        val searching = launch {
            search { peers ->
                if (peers.isNotEmpty()) isAnyone = true
                rest.add(peers)
            }
            rest.end()
        }
        val result = async {
            channelFlow {
                val turns = Semaphore(MAX_METADATA_PEERS)
                val all = Semaphore(MAX_SLOW_METADATA_PEERS)
                while (true) {
                    all.acquire()
                    turns.acquire()
                    val peer = rest.next() ?: break
                    launch {
                        // Whoever takes long loses its turn to somebody else, but may still turn up.
                        val turn = launch(start = CoroutineStart.UNDISPATCHED) { try { delay(METADATA_TURN_MS) } finally { turns.release() } }
                        try {
                            fetchMetadataFrom(peer, wait.wireHash, wait.verifyHashes, attempt)?.let { send(it to peer) }
                        } finally {
                            turn.cancel()
                            all.release()
                        }
                    }
                }
            }.firstOrNull()
        }
        val brought = async { wait.metadata.await() to null }
        val any = async {
            select<Pair<ByteArray, HostPort?>?> {
                result.onAwait { it }
                brought.onAwait { it }
            }
        }
        val called = select {
            any.onAwait { it }
            searching.onJoin { withTimeoutOrNull(MAGNET_TIMEOUT_MS) { any.await() } }
        }
        any.cancel()
        // Somebody has it, but cannot be called. It may call us.
        val metadata = called ?: if (isAnyone && !anonymousMode()) withTimeoutOrNull(INCOMING_METADATA_MS) { brought.await() } else null
        brought.cancel()
        searching.cancel()
        result.cancel()
        metadata
    }

    /**
     * Convenience magnet add with built-in peer discovery. Peers come from the magnet itself, from its
     * trackers and from the DHT (when `enableDht`). Each is asked for the metadata (BEP-9 `ut_metadata`)
     * as soon as it is known, so a tracker that does not answer holds nobody up. Then the download starts.
     * [diskFactory] has the limits of [TorrentAddSpec.storage].
     *
     * @throws EngineException with [EngineException.Reason.NO_PEERS] if nobody was found, or with
     *   [EngineException.Reason.NO_METADATA] if none of them could supply the metadata. Its
     *   failures say what went wrong with the trackers and the peers.
     * @throws IllegalArgumentException if [magnet] has no info-hash.
     * @throws TorrentException if the metadata makes no usable torrent, or the torrent is there already.
     */
    public suspend fun addMagnet(
        magnet: MagnetLink,
        configure: (TorrentAddSpec) -> TorrentAddSpec = { it },
        diskFactory: (TorrentInfo) -> DiskIo,
    ): TorrentSession {
        val attempt = Attempt(log)
        val named = magnet.peers.mapNotNull(::endpointOf).take(MAX_DISCOVERED_PEERS)
        return addMagnet(magnet, attempt, configure, diskFactory) { found ->
            coroutineScope {
                // those with a name have to be looked up, which can take a while
                for (some in named.partition { PeerAddress.parseOrNull(it.host) != null }.toList()) launch { found(usable(some), false) }
                discover(wireHashOf(magnet), magnet.trackers, magnet.dhtNodes.take(MAX_MAGNET_NODES), attempt, found)
            }
        }
    }

    /**
     * Best-effort peer discovery for [infoHash]: a DHT `get_peers` lookup (when the DHT
     * is up) unioned with announces to [trackers] (http/https via the injected
     * [HttpTracker], udp via an ephemeral `UdpTracker`). The result is the union without
     * duplicates, and what went wrong with single sources. This only throws when it is cancelled
     * or the engine is closed.
     */
    public suspend fun discoverPeers(
        infoHash: Sha1Hash,
        trackers: List<String> = emptyList(),
    ): DiscoveredPeers {
        val attempt = Attempt(log)
        val found = MutableStateFlow(emptySet<HostPort>())
        onThisRoute { discover(infoHash, trackers, emptyList(), attempt) { peers, _ -> found.update { it + peers } } }
        return DiscoveredPeers(found.value.toList(), attempt.failures)
    }

    /** Ask all trackers and the DHT at once, and tell [found] what each has said. The DHT hears of [nodes] first. */
    private suspend fun discover(infoHash: Sha1Hash, trackers: List<String>, nodes: List<HostPort>, attempt: Attempt, found: OnFound) {
        coroutineScope {
            val whole = this
            dht?.let { node ->
                launch {
                    introduceTo(node, nodes)
                    val peers = orEmpty({ attempt.failed(Area.DHT, it) }) {
                        if (statsOf(node)?.nodes == 0) throw IOException("the DHT knows no node yet, so call bootstrapDht or restoreDhtState first")
                        node.getPeers(infoHash) { some -> whole.launch { found(usable(some.map { HostPort(it.address.toString(), it.port) }), true) } }
                            .peers.map { HostPort(it.address.toString(), it.port) }
                    }
                    currentCoroutineContext().cancelChildren() // the rest of [nodes] do not matter any more
                    found(usable(peers), true)
                }
            }
            // metadata not yet known, so announce as a leecher
            val request = requestFor(infoHash, left = Long.MAX_VALUE, event = TrackerEvent.STARTED)
            val turns = Semaphore(MAX_ANNOUNCES)
            val all = Semaphore(MAX_SLOW_ANNOUNCES)
            for (url in trackers.distinct().take(MAX_DISCOVERY_TRACKERS)) {
                all.acquire()
                turns.acquire()
                launch {
                    // As in [fetchMetadata]: one that takes long keeps its socket, but not its turn.
                    val turn = launch(start = CoroutineStart.UNDISPATCHED) { try { delay(ANNOUNCE_TURN_MS) } finally { turns.release() } }
                    val peers = try {
                        orEmpty({ attempt.failed(Area.TRACKER, it, url) }) { announceForPeers(url, request).peers }
                    } finally {
                        turn.cancel()
                        all.release()
                    }
                    found(usable(peers), false)
                }
            }
        }
    }

    /** The peer in `host:port` or `[host]:port`, or null if it is something else. */
    private fun endpointOf(text: String): HostPort? {
        val port = text.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..0xffff } ?: return null
        val host = text.substringBeforeLast(':').removeSurrounding("[", "]")
        return if (host.isEmpty()) null else HostPort(host, port)
    }

    private suspend fun orEmpty(onFailure: (Exception) -> Unit, block: suspend () -> List<HostPort>): List<HostPort> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onFailure(e)
        emptyList()
    }

    /**
     * The ones of [found] that can be a peer, with their names looked up. Someone else chose the
     * names, so there is a limit to how many are looked up at a time and to how long it may take.
     */
    private suspend fun usable(found: List<HostPort>): List<HostPort> {
        val peers = found.asSequence().distinct().take(MAX_DISCOVERED_PEERS).toList()
        val (literal, named) = peers.partition { PeerAddress.parseOrNull(it.host) != null }
        val known = literal.mapNotNull { checkedPeer(it) }
        val lookups = Semaphore(MAX_LOOKUPS)
        val lookedUp = MutableStateFlow(emptyList<HostPort>())
        val _ = withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
            for (peer in named) launch {
                val checked = lookups.withPermit { checkedPeer(peer) } ?: return@launch
                lookedUp.update { it + checked }
            }
        }
        return known + lookedUp.value
    }

    /** [peer] with its name looked up, or null if it is nowhere a peer can be. */
    private suspend fun checkedPeer(peer: HostPort): HostPort? {
        if (!settings.getBool(BoolSetting.SSRF_MITIGATION)) return peer
        return try {
            peer.copy(host = network.resolveChecked(peer.host, Traffic.PEER, Destinations::isPeer))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.record(Area.PEER_CONNECT, e)
            null
        }
    }

    /** Who we are to a tracker outside of any session. An anonymous client is someone else every time. */
    private fun requestFor(infoHash: Sha1Hash, left: Long, event: TrackerEvent = TrackerEvent.NONE) = AnnounceRequest(
        infoHash = infoHash,
        peerId = if (anonymousMode()) randomPeerId() else peerId,
        port = if (anonymousMode()) 1 else advertisedPort(),
        uploaded = 0L,
        downloaded = 0L,
        left = left,
        event = event,
        numWant = settings.getInt(IntSetting.NUM_WANT),
        key = if (anonymousMode()) TrackerKey.generate() else TrackerKey.derive(keySecret, infoHash),
    )

    /**
     * Scrape swarm statistics (seeders / completed / leechers) for [infoHash] from the first
     * responsive entry in [trackers]: UDP via an ephemeral socket (BEP-15), HTTP via the
     * injected client (BEP-48). The counterpart of libtorrent's `tracker_manager` scrape path.
     *
     * @throws EngineException with [EngineException.Reason.NO_TRACKER] if none has answered. Its
     *   failures say why, one for each tracker.
     */
    public suspend fun scrape(infoHash: Sha1Hash, trackers: List<String>): ScrapeResponse {
        val attempt = Attempt(log)
        return onThisRoute { scrapeAny(infoHash, trackers, attempt) }
            ?: throw EngineException(EngineException.Reason.NO_TRACKER, attempt.failures)
    }

    private suspend fun scrapeAny(infoHash: Sha1Hash, trackers: List<String>, attempt: Attempt): ScrapeResponse? {
        val req = requestFor(infoHash, left = 0L)
        for (url in trackers) {
            var problem = ""
            val resp = try {
                if (url.startsWith("udp://", ignoreCase = true)) {
                    withUdpTracker(url) { tracker, host, port -> tracker.scrape(host, port, req) }
                } else {
                    httpTracker.scrape(url, listOf(infoHash))[infoHash]
                        .also {
                            if (it != null) return@also
                            problem = "it cannot be scraped, or does not know the torrent"
                            attempt.failed(Area.SCRAPE, FailureKind.REFUSED, problem, url)
                        }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt.failed(Area.SCRAPE, e, url)
                problem = redactUrls(e.message ?: e::class.simpleName ?: "the scrape failed", url)
                null // the next one may answer
            }
            val session = registry.sessions[infoHash]
            val alert =
                if (resp == null) ScrapeFailedAlert(session?.torrent?.name, session?.id, url, "", problem)
                else ScrapeReplyAlert(session?.torrent?.name, session?.id, url, "", resp.leechers, resp.seeders, session?.announcedAs ?: ProtocolVersion.V1)
            if (session == null) postAlert(alert) else session.alert(alert)
            if (resp != null) return resp
        }
        return null
    }

    /** Route an announce to the right tracker transport by URL scheme. */
    private suspend fun announceForPeers(url: String, req: AnnounceRequest): AnnounceResponse =
        if (url.startsWith("udp://", ignoreCase = true)) {
            withUdpTracker(url) { tracker, host, port -> tracker.announce(host, port, req, udpTrackerPath(url)) }
        } else {
            httpTracker.announce(url, req)
        }

    /** Run [block] with a UDP tracker client on a socket of its own, which goes through the proxy if it has to. */
    private suspend fun <T> withUdpTracker(url: String, block: suspend (UdpTracker, host: String, port: Int) -> T): T {
        val (host, port) = parseUdpTrackerUrl(url) ?: throw TorrentException(LibtorrentError.URL_PARSE_ERROR)
        val rules = settings.urlRules()
        rules.check(host)
        val socket = network.openUdp(Traffic.TRACKER)
        try {
            return block(UdpTracker(socket, timeSource = timeSource, allow = rules.allow), host, port)
        } finally {
            socket.close()
        }
    }

    /**
     * Fetch the `info` dict from [peer] via BEP-9: handshake under the 20-byte [wireHash] (what the
     * peer expects on the wire), then verify the assembled metadata against all [verifyHashes]: the
     * v1 SHA-1 and the v2 SHA-256 of the magnet link, as far as it has them.
     */
    private suspend fun fetchMetadataFrom(
        peer: HostPort,
        wireHash: Sha1Hash,
        verifyHashes: List<Digest>,
        attempt: Attempt,
    ): ByteArray? {
        if (isFiltered(peer.host)) {
            postAlert(PeerBlockedAlert(null, null, peer.label(), PeerBlockReason.IP_FILTER))
            attempt.failed(Area.METADATA, FailureKind.REFUSED, "the IP filter blocks a peer")
            return null
        }
        try {
            val bytes = withTimeoutOrNull(METADATA_TIMEOUT_MS) { fetchMetadataFrom(peer, wireHash, verifyHashes) }
            if (bytes == null) attempt.failed(Area.METADATA, FailureKind.TIMEOUT, "no metadata in time")
            return bytes
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            attempt.failed(Area.METADATA, e)
            return null
        }
    }

    private suspend fun fetchMetadataFrom(peer: HostPort, wireHash: Sha1Hash, verifyHashes: List<Digest>): ByteArray {
        // The same rules as for the peers of a torrent, see TorrentSession.runPeer.
        val policy = settings.getInt(IntSetting.OUT_ENC_POLICY)
        var only: String? = null
        if (policy != EncPolicy.PE_DISABLED) {
            val conn = dialForMetadata(peer, only = null)
            only = conn.kind
            try {
                val secured = encryptForMetadata(conn.stream, wireHash)
                if (secured != null) return fetchMetadataOver(secured, wireHash, verifyHashes) { it.performHandshake() }
            } finally {
                nonCancellable { conn.close() }
            }
            if (policy == EncPolicy.PE_FORCED) throw MseException("the peer does not do the encryption that we need")
        }
        val conn = dialForMetadata(peer, only)
        try {
            return fetchMetadataOver(conn.stream, wireHash, verifyHashes) { it.performHandshake() }
        } finally {
            nonCancellable { conn.close() }
        }
    }

    /** Null if the peer does not manage it, and then it may be asked in the clear. */
    private suspend fun encryptForMetadata(stream: ByteStream, wireHash: Sha1Hash): ByteStream? =
        withTimeoutOrNull(settings.getInt(IntSetting.HANDSHAKE_TIMEOUT).coerceAtLeast(1) * 1000L) {
            try {
                Mse.initiate(stream, wireHash, allowedEncLevel = settings.getInt(IntSetting.ALLOWED_ENC_LEVEL))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    private suspend fun dialForMetadata(peer: HostPort, only: String?): PeerTransport =
        network.connectToPeer(peer, utpManager, settings, settings.getInt(IntSetting.PEER_CONNECT_TIMEOUT).coerceAtLeast(1) * 1000L, only)

    private suspend fun fetchMetadataOver(
        stream: ByteStream,
        wireHash: Sha1Hash,
        verifyHashes: List<Digest>,
        handshake: suspend (PeerConnection) -> Unit,
    ): ByteArray {
        // The torrent connects to the same peer right after this, which may not have noticed yet that
        // this connection is gone. With one id for both it would refuse the second as a duplicate.
        val ourId = if (anonymousMode()) randomPeerId() else generatePeerId()
        val pc = PeerConnection(stream, wireHash, ourId, numPieces = 0)
        handshake(pc)
        return MetadataExchange(pc, verifyHashes, settings.clientName()).fetch(METADATA_TIMEOUT_MS)
            ?: throw ProtocolException("the peer has no metadata, or it was wrong")
    }

    /** The torrent [id], or null if it is not here. */
    public fun torrentFor(id: TorrentId): TorrentSession? = registry.sessions[id.wire]?.takeIf { it.id == id && !it.isClosed }

    /** The torrent with this v1 info-hash, which may be a hybrid one, or null if it is not here. */
    public fun torrentFor(infoHashV1: Sha1Hash): TorrentSession? = torrents().firstOrNull { it.id.v1 == infoHashV1 }

    /** The torrent with this v2 info-hash, which may be a hybrid one, or null if it is not here. */
    public fun torrentFor(infoHashV2: Sha256Hash): TorrentSession? = torrents().firstOrNull { it.id.v2 == infoHashV2 }

    /** All torrents, the paused ones too, in the order in which they were added. */
    public fun torrents(): List<TorrentSession> = registry.sessions.values.filter { !it.isClosed }

    /** Connections currently held against `connections_limit` (observability/tests). */
    public suspend fun numConnections(): Int = connections.inUse()

    /** Live µTP streams (0 when µTP is disabled). */
    public suspend fun numUtpStreams(): Int = utpManager?.numStreams() ?: 0

    /**
     * What the engine is doing now, and which parts of it work. After [close] the phase is
     * [EnginePhase.CLOSED], everything else is off, and it stays that way.
     */
    public suspend fun status(): EngineStatus {
        val isUp = phase == EnginePhase.RUNNING
        val sessions = torrents()
        val dhtStats = if (isUp) dht?.let { statsOf(it) } else null
        val waiting = rateLimiter.waiting()
        return EngineStatus(
            phase = phase,
            tcp = part(isUp && !isAnonymous, server != null, listenFailure),
            udp = part(isUp && sharedUdp != null, works = isRouted, proxyFailure),
            dht = part(dhtStats != null, works = dhtStats != null && dhtStats.nodes > 0 && isRouted, proxyFailure),
            upnp = part(isUp && natJob != null && wantsUpnp(), upnpReported != null && upnpFailure == null, upnpFailure),
            natPmp = part(isUp && natJob != null && natPmpGateway() != null, natpmpTcp != null && natPmpFailure == null, natPmpFailure),
            externalPort = if (isUp) externalPort() else null,
            https = httpsStatus(isUp),
            peerRoute = routeOf(Traffic.PEER),
            trackerRoute = routeOf(Traffic.TRACKER),
            torrents = sessions.size,
            connections = connections.inUse(),
            dialing = halfOpen.inUse,
            inboundHandshakes = inboundGate.size,
            blocksRequested = sessions.sumOf { it.numRequested() },
            openSockets = network.openSockets,
            openFiles = sessions.sumOf { it.disk.openFiles() },
            utp = if (isUp) utpStats() else null,
            dhtStats = dhtStats,
            uploadsWaiting = waiting.first,
            downloadsWaiting = waiting.second,
            alertsWaiting = alertsWaiting.value,
            alertsDropped = droppedAlerts,
            failures = failures.value,
        )
    }

    /**
     * [status] again and again, every [interval], but only when it has changed. It ends after the
     * engine is closed, and [EnginePhase.CLOSED] is in the last one. Nothing is measured while nobody
     * collects this.
     */
    public fun statusUpdates(interval: Duration = 1.seconds): Flow<EngineStatus> = flow {
        while (true) {
            val now = status()
            emit(now)
            if (now.phase == EnginePhase.CLOSED) break
            delay(interval)
        }
    }.distinctUntilChanged()

    private fun part(wanted: Boolean, works: Boolean, failure: Failure?): PartStatus = when {
        !wanted -> PartStatus(PartState.OFF)
        works -> PartStatus(PartState.WORKING)
        failure != null -> PartStatus(PartState.FAILED, failure)
        else -> PartStatus(PartState.WAITING)
    }

    private suspend fun statsOf(node: DhtNode): DhtStats? = try {
        node.stats()
    } catch (_: DhtClosedException) {
        null // the engine is being closed
    }

    private fun httpsStatus(isUp: Boolean): PartStatus {
        if (!isUp || httpTracker.client == null) return PartStatus(PartState.OFF)
        val problem = try {
            if (network.proxyFor(Traffic.TRACKER) == null || httpTracker.clientUsesProxy) return PartStatus(PartState.WORKING)
            "the HttpClient does not go through the proxy"
        } catch (e: OutboundBlockedException) {
            e.message.orEmpty()
        }
        return PartStatus(PartState.FAILED, Failure(Area.TRACKER, FailureKind.BLOCKED, null, problem))
    }

    private fun routeOf(traffic: Traffic): Route = try {
        if (network.proxyFor(traffic) == null) Route.DIRECT else Route.PROXY
    } catch (_: OutboundBlockedException) {
        Route.BLOCKED
    }

    // --- DHT-port feed --------------------------------------------------------------

    /** Introduce a DHT node learned from a peer's BEP-5 `port` message into our routing table. */
    private suspend fun feedDhtNode(host: String, port: Int) {
        if (port !in 1..0xffff || checkedPeer(HostPort(host, port)) == null) return
        dht?.introduce(host, port)
    }

    // --- external-IP voter (session_impl::external_ip / ip_voter) -------------------

    /**
     * Somebody has told us our public address: [cast] gives that to the votes, and returns true if we have
     * another one now. The id of our DHT node depends on it (BEP 42).
     */
    internal suspend fun voteExternalIp(cast: AddressVotes.() -> Boolean) {
        val winner = votesLock.withLock {
            if (!addressVotes.cast()) return
            addressVotes.current.also { externalIp = it } ?: return
        }
        postAlert(ExternalIpAlert(winner))
        log.quietly(Area.DHT) { dht?.enableSecureId(winner, enforce = false) }
    }

    // --- NAT traversal: UPnP + NAT-PMP (session_impl start_natpmp/start_upnp) -------

    /**
     * Map the listen port on the gateway via UPnP and NAT-PMP
     * (when a [gateway] literal was supplied), and do it again at half the lease, so that the
     * mappings never lapse. Best-effort: a gateway that does not play along changes nothing.
     */
    private fun startNatTraversal() {
        val wantUpnp = wantsUpnp()
        val natpmpGateway = natPmpGateway()
        if ((!wantUpnp && natpmpGateway == null) || natJob?.isActive == true) return
        natJob = work.launch {
            while (true) {
                var leaseSeconds = Upnp.DEFAULT_LEASE_SECONDS.toLong()
                if (wantUpnp) {
                    upnpFailure = mapping(PortmapTransport.UPNP, { leaseSeconds = minOf(leaseSeconds, it) }) { mapOverUpnp() }
                    if (upnpFailure != null && upnpEnd?.hasPassedNow() == true) {
                        val before = advertisedPort()
                        upnpReported = null
                        tellPort(before)
                    }
                }
                if (natpmpGateway != null) {
                    natPmpFailure = mapping(PortmapTransport.NATPMP, { leaseSeconds = minOf(leaseSeconds, it) }) { mapOverNatPmp(natpmpGateway) }
                }
                delay(maxOf(minLeaseRefreshMs, leaseSeconds * 1000 / 2))
            }
        }
    }

    private fun wantsUpnp(): Boolean = settings.getBool(BoolSetting.ENABLE_UPNP)

    private fun natPmpGateway(): String? =
        (settings.getString(StringSetting.NATPMP_GATEWAY).ifEmpty { null } ?: gateway).takeIf { settings.getBool(BoolSetting.ENABLE_NATPMP) }

    /**
     * Run [block], and report it if the router does not do all that it asks for. The result is why.
     * [onLease] gets the seconds that what is mapped lasts.
     */
    private suspend fun mapping(transport: PortmapTransport, onLease: (Long) -> Unit, block: suspend () -> Long): Failure? = try {
        onLease(block())
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val failure = log.record(if (e is NotMappedException) e.failure else failureOf(Area.PORT_MAPPING, e))
        if (e is NotMappedException && e.leaseSeconds != null) onLease(e.leaseSeconds)
        postAlert(PortmapErrorAlert(transport, failure.message))
        failure
    }

    /** [leaseSeconds] says when to try again: with half of it gone, like a renewal. */
    private class NotMappedException(kind: FailureKind, message: String, val leaseSeconds: Long? = null) : Exception(message) {
        val failure = Failure(Area.PORT_MAPPING, kind, null, message)
    }

    /** Create or renew the UPnP mappings. Returns the lease in seconds. */
    private suspend fun mapOverUpnp(): Long {
        val lease = settings.getInt(IntSetting.UPNP_LEASE_DURATION).takeIf { it > 0 } ?: Upnp.DEFAULT_LEASE_SECONDS
        val known = upnpMapping
        if (known != null) {
            val renewed = Upnp.mapTcpAndUdp(gatewayFetcher, known.igd, boundListenPort, lease, known, settings.clientName(), ::upnpAsked)
            if (renewed.tcpPort != null || renewed.udpPort != null) {
                learnAddress(known.igd)
                upnpMapped(renewed)
                return lease.toLong()
            }
        }
        // The first time, or the gateway or our address has changed since.
        val socket = network.openUdp(Traffic.GATEWAY)
        try {
            val igd = Upnp.discoverIgd(gatewayFetcher, socket)
                ?: throw NotMappedException(FailureKind.TIMEOUT, "no router that can map ports has answered", lease.toLong())
            // If this is cut short, the gateway may do it all the same, and somebody has to undo it.
            upnpMapping = UpnpMapping(igd, boundListenPort, lease, tcpPort = null, udpPort = null)
            val mapping = Upnp.mapTcpAndUdp(gatewayFetcher, igd, boundListenPort, lease, name = settings.clientName(), onAsk = ::upnpAsked)
            learnAddress(igd)
            upnpMapped(mapping)
        } finally {
            socket.close()
        }
        return lease.toLong()
    }

    private suspend fun learnAddress(igd: IgdControl) {
        Upnp.externalAddress(gatewayFetcher, igd)?.let(::addressBytes)?.let { voteExternalIp { router(it) } }
    }

    /** The gateway is about to be asked for [externalPort], and may map it without telling us. */
    private fun upnpAsked(tcp: Boolean, externalPort: Int) {
        upnpMapping = upnpMapping?.let { if (tcp) it.copy(tcpPort = externalPort) else it.copy(udpPort = externalPort) }
    }

    private fun upnpMapped(now: UpnpMapping) {
        val before = upnpReported
        val advertised = advertisedPort()
        upnpMapping = now
        upnpReported = now
        upnpEnd = timeSource.markNow() + now.leaseSeconds.seconds
        for ((tcp, external) in listOf(true to now.tcpPort, false to now.udpPort)) {
            if (external != null && (before?.port != now.port || external != (if (tcp) before.tcpPort else before.udpPort))) {
                postAlert(PortmapAlert(PortmapTransport.UPNP, external, tcp))
            }
        }
        tellPort(advertised)
        if (now.tcpPort == null || now.udpPort == null) {
            val what = listOfNotNull("TCP".takeIf { now.tcpPort == null }, "UDP".takeIf { now.udpPort == null }).joinToString(" and ")
            throw NotMappedException(FailureKind.REFUSED, "the router did not map the $what port", now.leaseSeconds.toLong())
        }
    }

    /** Create or renew the NAT-PMP mappings and learn our public address. Returns the lease in seconds. */
    private suspend fun mapOverNatPmp(gateway: String): Long {
        val socket = natpmpSocket ?: network.openUdp(Traffic.GATEWAY).also { natpmpSocket = it }
        val natpmp = NatPmp(socket, gateway, natPort = natPmpPort)
        natpmpRouter = gateway
        natpmp.externalAddress()?.let(::addressBytes)?.let { voteExternalIp { router(it) } }
        val before = advertisedPort()
        // Ask for the port we were given last time, so that it stays the same if it can.
        natpmpAsked += true
        val tcp = natpmp.map(boundListenPort, natpmpTcp?.grant?.externalPort ?: boundListenPort, tcp = true)
        natpmpAsked += false
        val udp = natpmp.map(boundListenPort, natpmpUdp?.grant?.externalPort ?: boundListenPort, tcp = false)
        for ((old, new) in listOf(natpmpTcp to tcp, natpmpUdp to udp)) {
            if (new != null && new.externalPort != old?.grant?.externalPort) postAlert(PortmapAlert(PortmapTransport.NATPMP, new.externalPort, new.tcp))
        }
        natpmpTcp = renewed(natpmpTcp, tcp)
        natpmpUdp = renewed(natpmpUdp, udp)
        tellPort(before)
        // One answer was lost and we still have the port: ask again soon, before the lease ends.
        val soon = (tcp == null && natpmpTcp != null) || (udp == null && natpmpUdp != null)
        if (natpmpTcp == null || natpmpUdp == null) {
            val what = listOfNotNull("TCP".takeIf { natpmpTcp == null }, "UDP".takeIf { natpmpUdp == null }).joinToString(" and ")
            throw NotMappedException(
                FailureKind.REFUSED, "the router did not map the $what port, or has not answered",
                if (soon) 0 else (tcp ?: udp)?.lifetimeSeconds,
            )
        }
        if (soon) return 0
        return listOfNotNull(tcp?.lifetimeSeconds, udp?.lifetimeSeconds).minOrNull() ?: Upnp.DEFAULT_LEASE_SECONDS.toLong()
    }

    /** Announce again if peers have to call another port than [before]. */
    private fun tellPort(before: Int) {
        if (advertisedPort() == before) return
        for (session in torrents()) if (session.isActive) {
            session.announceAgain()
            if (session.usesDht) work.launch { session.whileActive { findOnDht(session) } }
        }
    }

    /** What we hold after asking for a renewal of [old] and getting [grant]. No answer does not end a lease. */
    private fun renewed(old: Lease?, grant: NatPmp.MapGrant?): Lease? =
        if (grant != null) Lease(grant, timeSource.markNow() + grant.lifetimeSeconds.seconds)
        else old?.takeIf { it.end.hasNotPassedNow() }

    /** Stop renewing the mappings, and forget them. */
    private suspend fun forgetNatTraversal() {
        natJob?.cancelAndJoin()
        natJob = null
        upnpMapping = null
        upnpReported = null
        upnpFailure = null
        natPmpFailure = null
        natpmpTcp = null
        natpmpUdp = null
        natpmpAsked.clear()
        natpmpSocket?.close()
        natpmpSocket = null
        natpmpRouter = null
    }

    /**
     * Take the mappings off the gateway, as far as it answers. One that is gone must not hold up a
     * shutdown, and the lease ends the mappings anyway.
     */
    private suspend fun stopNatTraversal() {
        natJob?.cancelAndJoin()
        val mapping = upnpMapping
        val socket = natpmpSocket
        val router = natpmpRouter
        val granted = listOfNotNull(natpmpTcp?.grant, natpmpUdp?.grant)
        // Those that were not answered may be granted all the same. Nobody waits to hear about them.
        val open = natpmpAsked - granted.map { it.tcp }.toSet()
        val _ = withTimeoutOrNull(NAT_TEARDOWN_TIMEOUT_MS) {
            if (mapping != null) log.quietly(Area.PORT_MAPPING) { Upnp.removeMapping(gatewayFetcher, mapping) }
            if (socket != null && router != null) {
                for (tcp in open) log.quietly(Area.PORT_MAPPING) { NatPmp(socket, router, natPort = natPmpPort).unmap(boundListenPort, tcp) }
                // A mapping is removed by asking for it with no lifetime, and port 0 as RFC 6886 wants.
                for (grant in granted) log.quietly(Area.PORT_MAPPING) {
                    NatPmp(socket, router, natPort = natPmpPort).map(grant.internalPort, 0, grant.tcp, lifetimeSeconds = 0)
                }
            }
        }
        forgetNatTraversal()
    }

    // --- DHT maintenance + state persistence ----------------------------------------

    /**
     * Drive [DhtNode.maintain] (self-refresh, bucket refresh, token rotation, storage expiry,
     * DoS-window reset) on a periodic tick. This is the port of `node::tick`.
     */
    private suspend fun maintainDht(node: DhtNode) {
        while (true) {
            delay(dhtMaintainIntervalMs)
            log.quietly(Area.DHT) { node.maintain() }
        }
    }

    /**
     * Search and announce the active torrents again: every [DHT_REANNOUNCE_EVERY_TICKS] ticks, more often
     * those that need peers, and at once those whose first search came before the DHT knew any node. This
     * is what session_impl's `dht_announce` does.
     */
    private suspend fun searchDhtAgain(node: DhtNode): Unit = coroutineScope {
        val turns = Semaphore(MAX_DHT_SEARCHES)
        val _ = node.knowsNodes.first { it }
        while (true) {
            for (session in torrents()) if (session.isActive && session.usesDht) {
                val since = session.minutesSinceDht.value
                val isDue = since == null || since >= DHT_REANNOUNCE_EVERY_TICKS || (since >= DHT_SEARCH_EVERY_TICKS && session.needsPeers())
                if (!isDue) continue
                turns.acquire()
                launch {
                    try {
                        // as a part of the torrent, so that it is over when that is removed or paused
                        session.whileActive { log.quietly(Area.DHT) { findOnDht(session) } }
                    } finally {
                        turns.release()
                    }
                }
            }
            delay(dhtMaintainIntervalMs)
            for (session in torrents()) session.minutesSinceDht.update { it?.plus(1) }
        }
    }

    /** What uTP is doing, the packet sizes it has found out included. Null when it is not in use. */
    public suspend fun utpStats(): UtpStats? = utpManager?.stats()

    /** Serialize live DHT routing state for the platform to persist; null when the DHT is off. */
    public suspend fun saveDhtState(): ByteArray? = dht?.serialize()

    /** Re-seed the DHT routing table from a [saveDhtState] blob; no-op when the DHT is off. */
    public suspend fun restoreDhtState(data: ByteArray) {
        dht?.restore(data)
    }

    /**
     * End the engine for good. This says goodbye to the trackers and the router, closes all
     * torrents with their storage, releases the sockets, and returns when nothing of it is running
     * any more. None of the others get more than a few seconds, so it does not take long. Only a
     * [TorrentSession.moveStorage] to another volume is waited for until it is done. There is a
     * [io.github.yuroyami.kitetorrent.alert.TorrentRemovedAlert] for each torrent here too, which does
     * not mean that the user wants to be rid of it.
     *
     * Returns the state of the DHT for [restoreDhtState], or null when there is none. Calling this
     * again returns the same. Do not call it from a coroutine of the engine itself.
     */
    public suspend fun close(): ByteArray? {
        // Whoever holds the lock may be waiting for a proxy that does not answer.
        closing = true
        routeJob?.cancel()
        nonCancellable {
            lifecycle.withLock { if (phase != EnginePhase.CLOSED) endLocked(goodbye = true) }
        }
        job.cancelAndJoin()
        return finalDhtState
    }

    @Volatile
    private var finalDhtState: ByteArray? = null

    /**
     * End the engine at once and without a word to anyone, as when its scope is cancelled. The
     * sockets and the storage are closed as well, but this does not wait for it.
     */
    public fun cancel() {
        job.cancel()
    }

    /** Hold `lifecycle`. */
    private suspend fun endLocked(goodbye: Boolean) {
        phase = EnginePhase.CLOSED
        if (goodbye) stopListeningFully() else stopListening()
        // nothing is added after this, because the phase is looked at under the same lock
        val sessions = registryLock.withLock { (registry.sessions.values + leaving.values).also { registry = Registry() } }
        if (goodbye) {
            log.quietly(Area.DHT) { finalDhtState = dht?.serialize() }
            coroutineScope {
                launch { stopNatTraversal() }
                for (session in sessions) launch { session.close() }
            }
            takeDown()
        } else {
            // They are children of the same job, so they are ending already.
            dht?.cancel()
            utpManager?.cancel()
            sharedUdp?.close()
        }
        forgetNatTraversal()
        rateLimiter.close()
        network.close()
        alerts.close() // those that are in it can still be taken
    }

    public companion object {
        /** How long peers over µTP get to hear that we leave before the way out changes. */
        private const val GOODBYE_MS = 1_000L
        private const val SHORT_GOODBYE_MS = 200L

        /** The most peers taken from one [discoverPeers]. */
        private const val MAX_DISCOVERED_PEERS = 1000

        /** How long a peer keeps others waiting that could be asked for metadata. */
        private const val METADATA_TURN_MS = 2_000L

        /** How many peers are asked for metadata at a time, with those that have had their turn. */
        private const val MAX_SLOW_METADATA_PEERS = 50
        private const val MAX_MAGNET_NODES = 50

        /**
         * How many trackers are asked for the peers of a magnet link, and how many at a time. Each takes a
         * socket, and an app may have only 256 files open. One that takes long makes way for the next one.
         */
        private const val MAX_DISCOVERY_TRACKERS = 100
        private const val MAX_ANNOUNCES = 16
        private const val MAX_SLOW_ANNOUNCES = 48
        private const val ANNOUNCE_TURN_MS = 3_000L
        private const val DHT_POLL_MS = 20L
        private const val MAX_LOOKUPS = 16
        private const val LOOKUP_TIMEOUT_MS = 10_000L

        /** What one peer gets to send the metadata of a magnet link, from the first packet on. */
        private const val METADATA_TIMEOUT_MS = 30_000L
        private const val MAX_METADATA_CALLERS = 16

        /** How long to wait for a peer that calls us when none that we know can be reached. */
        private const val INCOMING_METADATA_MS = 5_000L

        /** What all of them get together. */
        private const val MAGNET_TIMEOUT_MS = 300_000L
        private const val MAX_METADATA_PEERS = 8
        private const val ACCEPT_RETRY_MS = 10L

        /** A socket that fails this often in a row is replaced. */
        private const val MAX_ACCEPT_FAILURES = 50

        /** How long to wait before the next try to listen. */
        private const val MIN_LISTEN_RETRY_MS = 1_000L
        private const val MAX_LISTEN_RETRY_MS = 60_000L

        /** How long [networkChanged] waits for the UDP port. */
        private const val REOPEN_TIMEOUT_MS = 2_000L

        /** How often another port is tried when the system chooses one that is not free for UDP. */
        private const val MAX_PORT_TRIES = 10

        /** How many alerts are kept for [popAlerts], libtorrent's `alert_queue_size`. */
        internal const val ALERT_QUEUE_SIZE = 4096

        /** How many alerts of one kind that strangers can cause are taken at once, and in a minute after that. */
        internal const val MAX_ALERTS_OF_STRANGERS = 300
        private const val MAX_PROXY_RETRY_MS = 60_000L
        private const val NAT_TEARDOWN_TIMEOUT_MS = 5_000L

        /** How often the engine drives [DhtNode.maintain] (libtorrent's ~6s node tick, scaled up). */
        internal const val DHT_MAINTAIN_INTERVAL_MS = 60_000L

        /** DHT re-announce cadence in maintenance ticks (~15 min at [DHT_MAINTAIN_INTERVAL_MS]). */
        internal const val DHT_REANNOUNCE_EVERY_TICKS = 15

        /** How often to search for a torrent that needs peers, in the same ticks. */
        internal const val DHT_SEARCH_EVERY_TICKS = 5

        /** Torrents that are searched for at the same time. */
        private const val MAX_DHT_SEARCHES = 8
    }
}

/** One that does not tell which client this is. */
private fun randomPeerId(): PeerId = PeerId.of(SystemRandom.nextBytes(PeerId.SIZE))
