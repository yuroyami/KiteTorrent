package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Digest32
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.UdpErrorAlert
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.dht.generateRandomId
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.generatePeerId
import io.github.yuroyami.kitetorrent.peer.IpFilter
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.session.dht.DhtNode
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.net.Destinations
import io.github.yuroyami.kitetorrent.session.net.HttpFetcher
import io.github.yuroyami.kitetorrent.session.net.HttpProxyConfig
import io.github.yuroyami.kitetorrent.session.net.NatPmp
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.OutboundBlockedException
import io.github.yuroyami.kitetorrent.session.net.Socks4Config
import io.github.yuroyami.kitetorrent.session.net.Socks5Config
import io.github.yuroyami.kitetorrent.session.net.TcpConnection
import io.github.yuroyami.kitetorrent.session.net.TcpServer
import io.github.yuroyami.kitetorrent.session.net.Traffic
import io.github.yuroyami.kitetorrent.session.net.UdpSocket
import io.github.yuroyami.kitetorrent.session.net.Upnp
import io.github.yuroyami.kitetorrent.session.net.UpnpMapping
import io.github.yuroyami.kitetorrent.session.net.UrlRules
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.UtpStream
import io.github.yuroyami.kitetorrent.session.net.bindTcp
import io.github.yuroyami.kitetorrent.session.net.bindUdp
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.net.hostOf
import io.github.yuroyami.kitetorrent.session.net.openUdp
import io.github.yuroyami.kitetorrent.session.net.openUdpRelay
import io.github.yuroyami.kitetorrent.session.net.parseUdpTrackerUrl
import io.github.yuroyami.kitetorrent.session.net.resolveChecked
import io.github.yuroyami.kitetorrent.session.net.urlRules
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.MetadataExchange
import io.github.yuroyami.kitetorrent.session.peer.Mse
import io.github.yuroyami.kitetorrent.session.peer.PeerConnection
import io.github.yuroyami.kitetorrent.session.peer.PrefixedByteStream
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceRequest
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceResponse
import io.github.yuroyami.kitetorrent.session.tracker.HttpTracker
import io.github.yuroyami.kitetorrent.session.tracker.PeerEndpoint
import io.github.yuroyami.kitetorrent.session.tracker.ScrapeResponse
import io.github.yuroyami.kitetorrent.session.tracker.TrackerEvent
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
import io.github.yuroyami.kitetorrent.torrent.resume.AddTorrentParams
import io.ktor.client.HttpClient
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The top-level engine, the KiteTorrent equivalent of libtorrent's `session`. It owns
 * the shared [NetworkRuntime], the [RateLimiter], the [ConnectionBudget], an optional
 * [DhtNode] and [UtpSocketManager], and the set of active [TorrentSession]s. This is
 * the single object an app talks to.
 *
 * Configuration flows through the ported [SettingsPack], exactly like
 * `session(settings_pack)`: `connections_limit` caps the session-wide peer count,
 * `upload_rate_limit`/`download_rate_limit` seed the limiter (also settable live via
 * [setUploadRateLimit]/[setDownloadRateLimit]), and the per-torrent engine reads its
 * request/choke/timeout knobs from the same pack.
 *
 * With [enableUtp], one UDP socket on [listenPort] carries µTP: outgoing connections
 * dial uTP first (TCP fallback) and inbound uTP connects are accepted and routed by
 * info-hash exactly like the TCP accept loop. When the DHT is enabled too, both share
 * that socket through the manager's demultiplexer. This is libtorrent's
 * single-listen-socket model.
 *
 * @param timeSource measures elapsed time for DHT and tracker expiry. Only tests need to pass one.
 */
class KiteTorrentEngine(
    private val scope: CoroutineScope,
    val peerId: Sha1Hash = generatePeerId(),
    val listenPort: Int = 6881,
    httpTracker: HttpTracker? = null,
    private val enableDht: Boolean = false,
    private val enableUtp: Boolean = false,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    val settings: SettingsPack = SettingsPack(),
    /**
     * The ktor client for `https` trackers and web seeds. The one inside [httpTracker] is used when
     * this is null. Plain `http` needs neither. Port mapping over UPnP runs only when it is set.
     */
    private val httpClient: HttpClient? = null,
    /**
     * The LAN default-gateway IPv4 literal (e.g. `"192.168.1.1"`) for NAT-PMP. KMP common code has
     * no portable route-table query, so the platform supplies it; null disables NAT-PMP.
     */
    private val gateway: String? = null,
    /**
     * Your promise that [httpClient] goes through a proxy of its own. An engine with a proxy, or in
     * anonymous mode, refuses `https` without it, because it cannot see where the client connects.
     */
    httpClientUsesProxy: Boolean = false,
) {
    val network = NetworkRuntime(scope.coroutineContext)

    /** The session-wide bandwidth scheduler (the live `bandwidth_manager` wiring). */
    val rateLimiter = RateLimiter(scope)

    // The shared connection budget. A val per-budget (ConnectionBudget.limit is immutable in its
    // owning file), so a live connections_limit change recreates it for *future* torrents; the
    // current count and already-running sessions keep the previous budget (see setConnectionsLimit).
    private var connections = ConnectionBudget(settings.getInt(IntSetting.CONNECTIONS_LIMIT))

    /** Session-wide IP blocklist. Add ranges via [IpFilter.addRule]. Enforced on dial and accept. */
    val ipFilter = IpFilter()

    /**
     * Max concurrently-*active* (non-paused) torrents (`active_limit`); -1 = unlimited. Torrents
     * added past the limit are queued (paused), and the oldest queued one resumes whenever an
     * active torrent pauses. This is the port of libtorrent's auto-managed torrent queue.
     */
    var activeLimit: Int = -1
        set(value) { field = value; scope.launch { reconcileQueue() } }
    private val queueMutex = Mutex()
    private val managedOrder = ArrayList<TorrentSession>() // add order == queue priority (FIFO)
    private val queuePaused = HashSet<TorrentSession>()    // sessions WE paused for the queue
    private val torrents = LinkedHashMap<String, TorrentSession>()
    private var dht: DhtNode? = null
    private var utpManager: UtpSocketManager? = null

    /** The actual TCP port we're listening on (resolved after [start]; equals [listenPort] unless it was 0). */
    var boundListenPort: Int = listenPort
        private set

    // --- alert delivery (port of session_impl's alert_manager queue) ----------------
    private val alertLock = Mutex()
    private val alertQueue = ArrayDeque<Alert>()

    /** Bound on the buffered-alert backlog; oldest are dropped past this (alert_queue_size). */
    private val maxAlertQueue = 4096

    // --- NAT traversal bookkeeping --------------------------------------------------
    private var natJob: Job? = null

    /** Gateways are not asked more often than this, however short their leases. Tests lower it. */
    internal var minLeaseRefreshMs = 60_000L
    private var upnpMapping: UpnpMapping? = null
    private var natpmpSocket: UdpSocket? = null
    private var natpmpTcp: NatPmp.MapGrant? = null
    private var natpmpUdp: NatPmp.MapGrant? = null

    // --- DHT maintenance, the shared UDP socket and its way out ---------------------
    private var dhtMaintainJob: Job? = null
    private var sharedUdp: UdpSocket? = null
    private var routeJob: Job? = null
    private var server: TcpServer? = null

    /**
     * Why peers and the DHT cannot use UDP right now: the proxy refuses or cannot carry it, or
     * anonymous mode has no proxy. Null when all is well. Nothing is sent around the problem, and
     * [UdpErrorAlert] reports it as well.
     */
    @Volatile
    var proxyError: String? = null
        private set

    /** Keeps announce keys of different installations and runs apart. See [TrackerKey.derive]. */
    private val keySecret = ByteArray(20).also(SystemRandom::nextBytes)

    private val fetcher = HttpFetcher(
        client = httpClient ?: httpTracker?.client,
        network = network,
        clientUsesProxy = if (httpClient != null) httpClientUsesProxy else httpTracker?.clientUsesProxy == true,
        userAgent = ::userAgent,
        rules = settings::urlRules,
    )
    private val httpTracker: HttpTracker =
        (httpTracker ?: HttpTracker(httpClient, clientUsesProxy = httpClientUsesProxy))
            .through(network, ::userAgent, settings::urlRules)

    /** Requests to the router. It is on this network by nature, and [Upnp] checks where it is. */
    private val gatewayFetcher = HttpFetcher(client = null, network = network) { UrlRules(publicOnly = false) }

    // --- external-IP voter (port of session_impl::ip_voter / external_ip) -----------
    private val ipVotes = HashMap<String, Int>()
    /** The current external-IP majority winner, fed to DHT secure-id + self-connect suppression. */
    var externalIp: String? = null
        private set

    init {
        rateLimiter.setUploadLimit(settings.getInt(IntSetting.UPLOAD_RATE_LIMIT))
        rateLimiter.setDownloadLimit(settings.getInt(IntSetting.DOWNLOAD_RATE_LIMIT))
    }

    /** True when libtorrent's `anonymous_mode` is set: force-proxy, suppress identity, gate listen/LSD. */
    private fun anonymousMode(): Boolean = settings.getBool(BoolSetting.ANONYMOUS_MODE)

    /** An anonymous client does not say what it is. */
    private fun userAgent(): String = when {
        anonymousMode() -> ""
        settings.hasVal(StringSetting.USER_AGENT) -> settings.getString(StringSetting.USER_AGENT)
        else -> "KiteTorrent"
    }

    /**
     * Bring up the listen socket(s) and the DHT (if enabled). Call [bootstrapDht] to join the DHT.
     *
     * When there is a proxy, this waits until UDP can go through it or has failed to, which
     * [proxyError] tells. It keeps trying after that.
     */
    suspend fun start() {
        // map settings_pack PROXY_* onto the runtime proxy before any dial happens.
        applyProxyFromSettings()
        // anonymous_mode: refuse to even open a listen socket (no inbound, no identifying port).
        if (!anonymousMode()) startListening()
        rateLimiter.start()
        // UDP (µTP + DHT) binds the same port number TCP resolved to, so peers reach
        // both transports on the one advertised port. This is libtorrent's listen model.
        // Its socket stays the same for good. Only its route changes, see [rerouteUdp].
        if (enableUtp || enableDht) {
            val shared = sharedUdp ?: network.bindUdp(boundListenPort, host = listenBindHost()).also {
                it.block()
                sharedUdp = it
            }
            rerouteUdp()
            if (enableUtp && utpManager == null) {
                utpManager = UtpSocketManager(shared, scope).also { mgr ->
                    mgr.onIncomingConnection = { stream -> acceptUtpPeer(mgr, stream) }
                    mgr.start()
                }
            }
            if (enableDht && dht == null) {
                // share the µTP socket when there is one (session_impl routes both over the listen
                // socket); otherwise the shared socket goes straight to the DHT.
                val transport = utpManager?.dhtTransport() ?: shared
                dht = DhtNode(transport, generateRandomId(), scope, timeSource = timeSource).also { it.start() }
                startDhtMaintenance()
            }
        }
        // NAT traversal (UPnP + NAT-PMP). Never in anonymous mode: it would reveal our presence.
        if (!anonymousMode()) startNatTraversal()
    }

    /**
     * Point the shared UDP socket where the current proxy settings want it, and wait for the
     * outcome. Nothing goes in or out in between, so no datagram takes the old way.
     */
    private suspend fun rerouteUdp() {
        val socket = sharedUdp ?: return
        socket.block()
        val previous = routeJob
        val settled = CompletableDeferred<Unit>()
        routeJob = scope.launch {
            previous?.cancelAndJoin()
            routeUdp(socket) { settled.complete(Unit) }
        }.also { job -> job.invokeOnCompletion { settled.complete(Unit) } }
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
                    proxyError = null
                    return
                }
                val relay = network.openUdpRelay(proxy)
                socket.goThrough(relay)
                proxyError = null
                fails = 0
                onSettled()
                relay.awaitEnd()
                "the proxy closed the UDP relay"
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutboundBlockedException) {
                // Trying again will not help. A change of the settings starts this over.
                socket.block()
                proxyFailed(e.message ?: "UDP is blocked")
                return
            } catch (e: Exception) {
                e.message ?: "the proxy failed"
            }
            socket.block()
            proxyFailed(problem)
            onSettled()
            delay(minOf(MAX_PROXY_RETRY_MS, 1_000L shl minOf(fails++, 6)))
        }
    }

    private fun proxyFailed(message: String) {
        proxyError = message
        val proxy = network.proxy
        postAlert(UdpErrorAlert(proxy?.let { "${it.host}:${it.port}" } ?: "", "proxy", message))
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
    suspend fun setSocks5Proxy(host: String?, port: Int = 0, username: String? = null, password: String? = null) {
        useProxy(ProxyType.SOCKS5, host, port, username, password)
    }

    /**
     * Route all TCP connections through an HTTP CONNECT proxy (HTTP Basic auth when given). It
     * cannot carry UDP, so µTP, the DHT and UDP trackers stop.
     */
    suspend fun setHttpProxy(host: String?, port: Int = 0, username: String? = null, password: String? = null) {
        useProxy(ProxyType.HTTP, host, port, username, password)
    }

    /**
     * Route all TCP connections through a SOCKS4/4a proxy ([username] = SOCKS4 USERID). It cannot
     * carry UDP, so µTP, the DHT and UDP trackers stop.
     */
    suspend fun setSocks4Proxy(host: String?, port: Int = 0, username: String? = null) {
        useProxy(ProxyType.SOCKS4, host, port, username, null)
    }

    /** This goes by way of the settings, so that the next [applySettings] or [start] keeps it. */
    private suspend fun useProxy(type: Int, host: String?, port: Int, username: String?, password: String?) {
        settings.setInt(IntSetting.PROXY_TYPE, if (host == null) ProxyType.NONE else type)
        settings.setString(StringSetting.PROXY_HOSTNAME, host.orEmpty())
        settings.setInt(IntSetting.PROXY_PORT, port)
        settings.setString(StringSetting.PROXY_USERNAME, username.orEmpty())
        settings.setString(StringSetting.PROXY_PASSWORD, password.orEmpty())
        applyProxyFromSettings()
    }

    /**
     * Map the `settings_pack` PROXY_* knobs (proxy_type / proxy_hostname / proxy_port /
     * proxy_username / proxy_password, and which traffic uses the proxy) onto [network], the port
     * of `session_impl::update_proxy`. proxy_type NONE clears any proxy. Anonymous mode makes a
     * proxy mandatory.
     *
     * @throws IllegalArgumentException if a proxy type is set that has no host or is not supported.
     *   The previous proxy stays, so a mistake here does not expose anything.
     */
    suspend fun applyProxyFromSettings() {
        val type = settings.getInt(IntSetting.PROXY_TYPE)
        val host = settings.getString(StringSetting.PROXY_HOSTNAME)
        val port = settings.getInt(IntSetting.PROXY_PORT)
        val user = settings.getString(StringSetting.PROXY_USERNAME).ifEmpty { null }
        val pass = settings.getString(StringSetting.PROXY_PASSWORD).ifEmpty { null }
        require(type == ProxyType.NONE || host.isNotBlank()) { "proxy_type is set and proxy_hostname is not" }
        val proxy = when (type) {
            ProxyType.NONE -> null
            ProxyType.SOCKS4 -> Socks4Config(host, port, user)
            ProxyType.SOCKS5, ProxyType.SOCKS5_PW -> Socks5Config(host, port, user, pass)
            ProxyType.HTTP, ProxyType.HTTP_PW -> HttpProxyConfig(host, port, user, pass)
            else -> throw IllegalArgumentException("proxy_type $type is not supported")
        }
        val before = listOf(network.requireProxy, network.proxyPeers)
        // The strict part first: at no point may there be less protection than before or after.
        network.requireProxy = network.requireProxy || anonymousMode()
        network.proxyPeers = settings.getBool(BoolSetting.PROXY_PEER_CONNECTIONS)
        network.proxyTrackers = settings.getBool(BoolSetting.PROXY_TRACKER_CONNECTIONS)
        network.proxyHostnames = settings.getBool(BoolSetting.PROXY_HOSTNAMES)
        val changed = proxy != network.proxy
        network.proxy = proxy
        network.requireProxy = anonymousMode()
        if (changed || before != listOf(network.requireProxy, network.proxyPeers)) rerouteUdp()
    }

    /** Cap session-wide upload at [bytesPerSecond] (0 = unlimited). `upload_rate_limit`. */
    fun setUploadRateLimit(bytesPerSecond: Int) {
        settings.setInt(IntSetting.UPLOAD_RATE_LIMIT, bytesPerSecond)
        rateLimiter.setUploadLimit(bytesPerSecond)
    }

    /** Cap session-wide download at [bytesPerSecond] (0 = unlimited). `download_rate_limit`. */
    fun setDownloadRateLimit(bytesPerSecond: Int) {
        settings.setInt(IntSetting.DOWNLOAD_RATE_LIMIT, bytesPerSecond)
        rateLimiter.setDownloadLimit(bytesPerSecond)
    }

    /**
     * Update the session-wide `connections_limit` live. The shared [ConnectionBudget] holds an
     * immutable limit (owned elsewhere), so this records the new value in [settings] and recreates
     * the budget for *future* torrents; torrents already running keep the prior budget object. Once
     * the owning class grows a `setLimit`, swap this to mutate in place. The port of
     * `session_impl::update_connections_limit`.
     */
    fun setConnectionsLimit(limit: Int) {
        settings.setInt(IntSetting.CONNECTIONS_LIMIT, limit)
        connections = ConnectionBudget(limit)
    }

    // --- live settings re-application (port of session_impl::apply_settings) ---------

    /**
     * Re-apply a (possibly partial) [pack] of settings to the running engine and its
     * sessions. This is the port of `session::apply_settings`. It copies every override in [pack] into this engine's
     * live [settings], then re-drives the knobs that are wired here: rate limits, connections_limit,
     * proxy_*, per-torrent unchoke slots and connection caps. Knobs read once at construction time
     * (request/choke timeouts) take effect for torrents added afterwards.
     */
    suspend fun applySettings(pack: SettingsPack) {
        pack.forEach { name, value ->
            when (value) {
                is Int -> settings.setInt(name, value)
                is Boolean -> settings.setBool(name, value)
                is String -> settings.setString(name, value)
            }
        }
        // rate limits
        rateLimiter.setUploadLimit(settings.getInt(IntSetting.UPLOAD_RATE_LIMIT))
        rateLimiter.setDownloadLimit(settings.getInt(IntSetting.DOWNLOAD_RATE_LIMIT))
        // connections_limit
        if (pack.hasVal(IntSetting.CONNECTIONS_LIMIT)) {
            setConnectionsLimit(settings.getInt(IntSetting.CONNECTIONS_LIMIT))
        }
        applyProxyFromSettings()
        if (pack.hasVal(BoolSetting.ANONYMOUS_MODE)) {
            if (anonymousMode()) {
                stopNatTraversal()
                server?.close()
                server = null
            } else if (server == null && sharedUdp != null) {
                startListening()
                startNatTraversal()
            }
        }
        // per-torrent live knobs: unchoke slots (max_uploads) + connection cap (max_connections)
        val slots = settings.getInt(IntSetting.UNCHOKE_SLOTS_LIMIT)
        val connLimit = settings.getInt(IntSetting.CONNECTIONS_LIMIT)
        for (t in torrents.values) {
            if (pack.hasVal(IntSetting.UNCHOKE_SLOTS_LIMIT)) t.uploadSlots = slots
            if (pack.hasVal(IntSetting.CONNECTIONS_LIMIT) && connLimit > 0) {
                t.maxPeers = minOf(t.maxPeers, connLimit)
            }
        }
    }

    // --- alert delivery -------------------------------------------------------------

    /**
     * Buffer one alert (off the hot path). Called by each [TorrentSession.onAlert] hook. Honours the
     * `alert_mask` from [settings]: an alert whose [Alert.category] shares no bit with the mask is
     * dropped (mirroring `alert_manager::should_post`). The oldest are evicted past [maxAlertQueue].
     */
    fun postAlert(a: Alert) {
        val mask = settings.getInt(IntSetting.ALERT_MASK)
        if (mask != 0 && (a.category and mask) == 0) return // filtered out by alert_mask
        scope.launch {
            alertLock.withLock {
                alertQueue.addLast(a)
                while (alertQueue.size > maxAlertQueue) alertQueue.removeFirst()
            }
        }
    }

    /**
     * Drain and return all buffered alerts, oldest first (the port of `session::pop_alerts`). The
     * queue is emptied; a fresh batch accumulates for the next call.
     */
    suspend fun popAlerts(): List<Alert> = alertLock.withLock {
        if (alertQueue.isEmpty()) emptyList()
        else ArrayList<Alert>(alertQueue.size).also { it.addAll(alertQueue); alertQueue.clear() }
    }

    // --- session control ------------------------------------------------------------

    /** Pause every torrent (`session::pause`). Each torrent sends event=stopped and flushes. */
    suspend fun pauseSession() {
        for (t in torrents.values) runCatching { t.pause() }
    }

    /** Resume every torrent (`session::resume`). */
    suspend fun resumeSession() {
        for (t in torrents.values) runCatching { t.resume() }
    }

    /** Accept inbound TCP peers and route each to the matching torrent by info-hash. */
    private suspend fun startListening() {
        val server = network.bindTcp(listenPort, host = listenBindHost()).also { server = it }
        boundListenPort = server.localPort
        scope.launch {
            while (isActive) {
                val conn = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                scope.launch { routeInbound(conn.asByteStream()) { conn.close() } }
            }
        }
    }

    /** Accept one inbound µTP peer: detect plaintext/MSE and route by info-hash. */
    private suspend fun acceptUtpPeer(mgr: UtpSocketManager, stream: UtpStream) {
        if (anonymousMode()) return mgr.disconnect(stream) // it does not accept anyone over TCP either
        routeInbound(stream) { mgr.disconnect(stream) }
    }

    /**
     * Route one inbound connection (over any transport): peek the opening bytes, tell a
     * plaintext BitTorrent handshake from an MSE/PE DH key, honour `in_enc_policy`, and
     * hand the (possibly decrypting) stream to the matching torrent's accept path.
     */
    private suspend fun routeInbound(stream: ByteStream, close: suspend () -> Unit) {
        hostOf(stream.remoteAddress)?.let { host ->
            // IpFilter.access throws on a non-literal host; treat unfilterable hosts as allowed
            if (runCatching { ipFilter.access(host) }.getOrDefault(0) == IpFilter.BLOCKED) {
                runCatching { close() }; return // blocklisted
            }
        }
        val first = try {
            stream.readExactly(Handshake.LENGTH)
        } catch (_: Throwable) {
            runCatching { close() }; return
        }
        val inPolicy = settings.getInt(IntSetting.IN_ENC_POLICY)
        try {
            if (Mse.looksLikePlaintextHandshake(first)) {
                if (inPolicy == EncPolicy.PE_FORCED) { close(); return } // encryption required
                val hs = Handshake.decode(first)
                val session = hs?.let { torrents[it.infoHash.toHex()] }
                if (session == null) close() else session.acceptInbound(stream, close, hs)
            } else {
                if (inPolicy == EncPolicy.PE_DISABLED) { close(); return } // encryption refused
                val candidates = torrents.values.map { it.torrent.wireInfoHash() }
                val (enc, selected) = Mse.accept(
                    PrefixedByteStream(first, stream), candidates,
                    allowedEncLevel = settings.getInt(IntSetting.ALLOWED_ENC_LEVEL),
                    preferRc4 = settings.getBool(BoolSetting.PREFER_RC4),
                )
                // the key proves knowledge of one torrent, so the handshake may not name another
                val hs = Handshake.decode(enc.readExactly(Handshake.LENGTH))?.takeIf { it.infoHash == selected }
                val session = hs?.let { torrents[it.infoHash.toHex()] }
                if (session == null) close() else session.acceptInbound(enc, close, hs)
            }
        } catch (_: Throwable) {
            runCatching { close() }
        }
    }

    /** Join the DHT via well-known router nodes (e.g. `router.bittorrent.com:6881`). */
    suspend fun bootstrapDht(routers: List<Pair<String, Int>>) {
        dht?.bootstrap(routers)
    }

    /**
     * Add a torrent and begin downloading it. Announces to trackers immediately. When the
     * DHT is running it also starts a `get_peers` lookup and feeds those results in.
     *
     * Pass [resume] (from [TorrentSession.saveResumeData] / `ResumeData.read`) to restore a
     * previous run's progress without re-hashing the data on disk. This is the fast-resume path.
     */
    suspend fun addTorrent(
        torrent: TorrentInfo,
        disk: DiskIo,
        resume: AddTorrentParams? = null,
    ): TorrentSession {
        // anonymous_mode: use a fresh per-torrent random peer-id (no engine-wide identifying id).
        val sessionPeerId = if (anonymousMode()) generateRandomId() else peerId
        val session = TorrentSession(
            torrent = torrent,
            disk = disk,
            network = network,
            scope = scope,
            peerId = sessionPeerId,
            listenPort = boundListenPort,
            httpTracker = httpTracker,
            settings = settings,
            utp = utpManager,
            limiter = rateLimiter,
            torrentBandwidth = rateLimiter.newTorrentChannels(),
            connections = connections,
            resumeData = resume,
            ipFilter = ipFilter,
        )
        session.links = EngineLinks(
            fetcher = fetcher,
            advertisedPort = ::advertisedPort,
            dhtPort = { if (dht == null || anonymousMode()) 0 else natpmpUdp?.externalPort ?: boundListenPort },
            trackerKey = TrackerKey.derive(keySecret, torrent.wireInfoHash()),
        )
        // funnel per-torrent events into the session-wide alert queue.
        session.onAlert = { a -> postAlert(a) }
        // feed a BEP-5 `port` peer's advertised UDP node to the DHT, if any.
        session.onDhtPort = { host, port -> scope.launch { runCatching { feedDhtNode(host, port) } } }
        // key by the 20-byte WIRE info-hash (v1, or truncated v2). Inbound handshakes carry
        // that hash, so v1, hybrid and v2-only torrents all route correctly
        torrents[torrent.wireInfoHash().toHex()] = session
        session.start()

        registerForQueue(session)

        // the DHT keys torrents by the 20-byte hash: v1, or truncated v2 for a v2-only torrent
        if (dht != null && !torrent.isPrivate) scope.launch { findOnDht(session) }
        return session
    }

    /** The TCP port peers can reach us on. A NAT-PMP gateway may have given us another than ours. */
    private fun advertisedPort(): Int = natpmpTcp?.externalPort ?: boundListenPort

    /** Look [session] up in the DHT, connect to what is found, and announce it there. */
    private suspend fun findOnDht(session: TorrentSession) {
        val node = dht ?: return
        val infoHash = session.torrent.wireInfoHash()
        // a failure here must not lose the announce
        runCatching {
            val result = node.getPeers(infoHash)
            session.connectDiscovered(result.peers.map { PeerEndpoint(it.addressLiteral(), it.port) })
            if (!anonymousMode()) node.announce(infoHash, advertisedPort())
        }
    }

    /**
     * Enrol [session] in the auto-managed queue: hook its state changes (via the internal
     * hook, so the app's [TorrentSession.onStateChanged] stays free) to re-reconcile, then
     * reconcile once. The hook schedules reconcile *asynchronously* so a pause/resume issued
     * by reconcile can't re-enter [reconcileQueue] and deadlock.
     */
    private suspend fun registerForQueue(session: TorrentSession) {
        session.onStateChangedInternal = { scope.launch { reconcileQueue() } }
        queueMutex.withLock { managedOrder.add(session) }
        reconcileQueue()
    }

    /**
     * Bring the active-torrent count in line with [activeLimit]: pause the newest running
     * torrents over the limit (queue them), and resume the oldest queue-paused ones when slots
     * free. Idempotent and serialized by [queueMutex]: decisions are made under the lock,
     * and pause or resume is applied after release. A torrent the app paused itself stays paused (it's
     * never in [queuePaused], so reconcile won't resume it) and its freed slot goes to the queue.
     */
    private suspend fun reconcileQueue() {
        if (activeLimit < 0) return
        val toPause = ArrayList<TorrentSession>()
        val toResume = ArrayList<TorrentSession>()
        queueMutex.withLock {
            managedOrder.retainAll { torrents.containsValue(it) } // drop removed torrents
            val running = managedOrder.filter { it.state != TorrentState.PAUSED }
            val over = running.size - activeLimit
            when {
                over > 0 -> running.takeLast(over).forEach { toPause.add(it); queuePaused.add(it) }
                over < 0 -> managedOrder.filter { it in queuePaused }.take(-over)
                    .forEach { toResume.add(it); queuePaused.remove(it) }
            }
        }
        for (s in toPause) runCatching { s.pause() }
        for (s in toResume) runCatching { s.resume() }
    }

    /**
     * Start a download from a magnet link. Connects to [peers] (from the magnet's
     * trackers or the DHT, since discovery is the caller's or the engine's job), fetches the
     * metadata from the first cooperative peer via BEP-9 `ut_metadata`, builds a
     * [TorrentInfo], then begins a normal download with the disk [diskFactory] produces.
     * Returns null if no peer could supply the metadata.
     */
    suspend fun addMagnet(
        magnet: MagnetLink,
        peers: List<PeerEndpoint>,
        diskFactory: (TorrentInfo) -> DiskIo,
    ): TorrentSession? {
        // v1-or-v2: a btmh-only (v2) magnet has no v1 hash, so fetch and verify against the v2 SHA-256.
        // For a hybrid magnet prefer v1 (the metadata verifies against either; v1 is the wire hash).
        val verifyHash: Digest32 = magnet.infoHashV1 ?: magnet.infoHashV2 ?: return null
        // the hash we present to the wire/peer-connection is always the 20-byte form.
        val wireHash: Sha1Hash = magnet.infoHashV1 ?: truncateToWire(magnet.infoHashV2!!)
        for (peer in peers) {
            val infoBytes = fetchMetadataFrom(peer, wireHash, verifyHash) ?: continue
            // Splice the verified info bytes in verbatim (Preformatted) so the info-hash
            // is preserved exactly; attach the magnet's trackers.
            val root = Entry.dict()
            root.map["info"] = Entry.Preformatted(infoBytes)
            if (magnet.trackers.isNotEmpty()) {
                root.map["announce-list"] = Entry.ListEntry(
                    magnet.trackers.mapTo(ArrayList()) { Entry.ListEntry(mutableListOf(Entry.of(it))) },
                )
            }
            val torrent = TorrentInfo.parse(Bencode.encode(root))
            val session = addTorrent(torrent, diskFactory(torrent))
            session.connect(peers) // now download the data from the same peers
            return session
        }
        return null
    }

    /**
     * Convenience magnet add with built-in peer discovery. Pools peers for the magnet's
     * info-hash from the DHT (when [enableDht]) and from the magnet's trackers, then
     * delegates to the peer-list [addMagnet] overload, which fetches the metadata via
     * BEP-9 `ut_metadata` and starts the download. Returns null if no peer was reachable
     * or none could supply the metadata.
     */
    suspend fun addMagnet(
        magnet: MagnetLink,
        diskFactory: (TorrentInfo) -> DiskIo,
    ): TorrentSession? {
        // accept a btmh-only (v2) magnet: discover against the 20-byte wire hash (v1, or truncated v2).
        if (magnet.infoHashV1 == null && magnet.infoHashV2 == null) return null
        val wireHash: Sha1Hash = magnet.infoHashV1 ?: truncateToWire(magnet.infoHashV2!!)
        val peers = discoverPeers(wireHash, magnet.trackers)
        if (peers.isEmpty()) return null
        return addMagnet(magnet, peers, diskFactory)
    }

    /** The 20-byte wire and DHT form of a v2 (SHA-256) info-hash: the v2 hash truncated (BEP-52). */
    private fun truncateToWire(v2: Sha256Hash): Sha1Hash =
        Digest32.sha1(v2.toByteArray().copyOf(Digest32.SHA1_SIZE))

    /**
     * Best-effort peer discovery for [infoHash]: a DHT `get_peers` lookup (when the DHT
     * is up) unioned with announces to [trackers] (http/https via the injected
     * [HttpTracker], udp via an ephemeral [UdpTracker]). Any single source failing is
     * swallowed; the deduplicated union is returned.
     */
    suspend fun discoverPeers(
        infoHash: Sha1Hash,
        trackers: List<String> = emptyList(),
    ): List<PeerEndpoint> {
        val pooled = LinkedHashSet<PeerEndpoint>()

        dht?.let { node ->
            runCatching { node.getPeers(infoHash) }.getOrNull()?.peers?.forEach {
                pooled += PeerEndpoint(it.addressLiteral(), it.port)
            }
        }

        if (trackers.isNotEmpty()) {
            // metadata not yet known, so announce as a leecher
            val req = requestFor(infoHash, left = Long.MAX_VALUE, event = TrackerEvent.STARTED)
            for (url in trackers) {
                runCatching { announceForPeers(url, req) }.getOrNull()?.let { pooled += it.peers }
            }
        }

        return pooled.asSequence().take(MAX_DISCOVERED_PEERS).toList().mapNotNull { checkedPeer(it) }
    }

    /** [peer] with its name looked up, or null if it is nowhere a peer can be. */
    private suspend fun checkedPeer(peer: PeerEndpoint): PeerEndpoint? {
        if (!settings.getBool(BoolSetting.SSRF_MITIGATION)) return peer
        return try {
            peer.copy(host = network.resolveChecked(peer.host, Traffic.PEER, Destinations::isPeer))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Who we are to a tracker outside of any session. An anonymous client is someone else every time. */
    private fun requestFor(infoHash: Sha1Hash, left: Long, event: TrackerEvent = TrackerEvent.NONE) = AnnounceRequest(
        infoHash = infoHash,
        peerId = if (anonymousMode()) generateRandomId() else peerId,
        port = if (anonymousMode()) 1 else advertisedPort(),
        uploaded = 0L,
        downloaded = 0L,
        left = left,
        event = event,
        key = if (anonymousMode()) TrackerKey.generate() else TrackerKey.derive(keySecret, infoHash),
    )

    /**
     * Scrape swarm statistics (seeders / completed / leechers) for [infoHash] from the first
     * responsive entry in [trackers]: UDP via an ephemeral socket (BEP-15), HTTP via the
     * injected client (BEP-48). Returns null if no tracker answered. The counterpart of
     * libtorrent's `tracker_manager` scrape path.
     */
    suspend fun scrape(infoHash: Sha1Hash, trackers: List<String>): ScrapeResponse? {
        val req = requestFor(infoHash, left = 0L)
        for (url in trackers) {
            val resp = runCatching {
                if (url.startsWith("udp://", ignoreCase = true)) {
                    withUdpTracker(url) { tracker, host, port -> tracker.scrape(host, port, req) }
                } else {
                    httpTracker.scrape(url, listOf(infoHash))[infoHash]
                }
            }.getOrNull()
            if (resp != null) return resp
        }
        return null
    }

    /** Route an announce to the right tracker transport by URL scheme. */
    private suspend fun announceForPeers(url: String, req: AnnounceRequest): AnnounceResponse =
        if (url.startsWith("udp://", ignoreCase = true)) {
            withUdpTracker(url) { tracker, host, port -> tracker.announce(host, port, req) }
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
     * peer expects on the wire), then verify the assembled metadata against [verifyHash]. That is
     * the v1 SHA-1 for a v1 or hybrid magnet, and the v2 SHA-256 for a btmh-only magnet ([MetadataExchange]
     * dispatches on digest width). Defaults [verifyHash] to [wireHash] for the v1 callers.
     */
    private suspend fun fetchMetadataFrom(
        peer: PeerEndpoint,
        wireHash: Sha1Hash,
        verifyHash: Digest32 = wireHash,
    ): ByteArray? {
        // The same rules as for the peers of a torrent, see TorrentSession.runPeer.
        val policy = settings.getInt(IntSetting.OUT_ENC_POLICY)
        if (policy != EncPolicy.PE_DISABLED) {
            val conn = dialForMetadata(peer) ?: return null
            val secured = try {
                Mse.initiate(conn.asByteStream(), wireHash, allowedEncLevel = settings.getInt(IntSetting.ALLOWED_ENC_LEVEL))
            } catch (e: CancellationException) {
                conn.close()
                throw e
            } catch (_: Exception) {
                null
            }
            if (secured != null) return fetchMetadataOver(secured, conn, wireHash, verifyHash)
            conn.close()
            if (policy == EncPolicy.PE_FORCED) return null
        }
        val conn = dialForMetadata(peer) ?: return null
        return fetchMetadataOver(conn.asByteStream(), conn, wireHash, verifyHash)
    }

    private suspend fun dialForMetadata(peer: PeerEndpoint): TcpConnection? = try {
        network.connectTcp(peer.host, peer.port)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** Fetch over [stream], which runs on [conn], and close it. */
    private suspend fun fetchMetadataOver(
        stream: ByteStream,
        conn: TcpConnection,
        wireHash: Sha1Hash,
        verifyHash: Digest32,
    ): ByteArray? {
        return try {
            val ourId = if (anonymousMode()) generateRandomId() else peerId
            val pc = PeerConnection(stream, wireHash, ourId, numPieces = 0)
            pc.performHandshake()
            MetadataExchange(pc, verifyHash).fetch()
        } catch (_: Exception) {
            null
        } finally {
            conn.close()
        }
    }

    /** The active torrent for [infoHash], or null. */
    fun torrentFor(infoHash: Sha1Hash): TorrentSession? = torrents[infoHash.toHex()]

    /** All active torrents. */
    fun torrents(): List<TorrentSession> = torrents.values.toList()

    /** Connections currently held against `connections_limit` (observability/tests). */
    suspend fun numConnections(): Int = connections.inUse()

    /** Live µTP streams (0 when µTP is disabled). */
    suspend fun numUtpStreams(): Int = utpManager?.numStreams() ?: 0

    // --- DHT-port feed --------------------------------------------------------------

    /** Introduce a DHT node learned from a peer's BEP-5 `port` message into our routing table. */
    private suspend fun feedDhtNode(host: String, port: Int) {
        if (port !in 1..0xffff || checkedPeer(PeerEndpoint(host, port)) == null) return
        dht?.introduce(host, port)
    }

    // --- external-IP voter (session_impl::external_ip / ip_voter) -------------------

    /**
     * Record an external-IP observation (from a DHT `ip` reply, a tracker's `external ip`, or a
     * port-mapper's reported address) into the majority vote. When a new winner emerges it is
     * adopted as [externalIp] and propagated to the DHT secure-id derivation (BEP-42). Minimal
     * inline [io.github.yuroyami.kitetorrent.session.dht] `ip_voter`: the address with the
     * most votes wins.
     */
    suspend fun voteExternalIp(address: String) {
        if (address.isBlank()) return
        val n = (ipVotes[address] ?: 0) + 1
        ipVotes[address] = n
        val winner = ipVotes.maxByOrNull { it.value }?.key ?: return
        if (winner != externalIp) {
            externalIp = winner
            // re-derive a BEP-42 secure node id around the new external address.
            runCatching { dht?.enableSecureId(winner, enforce = false) }
        }
    }

    // --- NAT traversal: UPnP + NAT-PMP (session_impl start_natpmp/start_upnp) -------

    /**
     * Map the listen port on the gateway via UPnP (when an [httpClient] is available) and NAT-PMP
     * (when a [gateway] literal was supplied), and do it again at half the lease, so that the
     * mappings never lapse. Best-effort: a gateway that does not play along changes nothing.
     */
    private fun startNatTraversal() {
        val wantUpnp = settings.getBool(BoolSetting.ENABLE_UPNP) && httpClient != null
        val natpmpGateway = gateway?.takeIf { settings.getBool(BoolSetting.ENABLE_NATPMP) }
        if ((!wantUpnp && natpmpGateway == null) || natJob?.isActive == true) return
        natJob = scope.launch {
            while (true) {
                var leaseSeconds = Upnp.DEFAULT_LEASE_SECONDS.toLong()
                if (wantUpnp) bestEffort { leaseSeconds = minOf(leaseSeconds, mapOverUpnp()) }
                if (natpmpGateway != null) bestEffort { leaseSeconds = minOf(leaseSeconds, mapOverNatPmp(natpmpGateway)) }
                delay(maxOf(minLeaseRefreshMs, leaseSeconds * 1000 / 2))
            }
        }
    }

    private suspend fun bestEffort(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // no gateway, or one that misbehaves
        }
    }

    /** Create or renew the UPnP mappings. Returns the lease in seconds. */
    private suspend fun mapOverUpnp(): Long {
        val lease = settings.getInt(IntSetting.UPNP_LEASE_DURATION).takeIf { it > 0 } ?: Upnp.DEFAULT_LEASE_SECONDS
        val known = upnpMapping?.igd
        if (known != null) {
            val renewed = Upnp.mapTcpAndUdp(gatewayFetcher, known, boundListenPort, lease)
            upnpMapping = renewed
            if (renewed.tcpMapped || renewed.udpMapped) return lease.toLong()
        }
        // The first time, or the gateway or our address has changed since.
        val socket = network.openUdp(Traffic.GATEWAY)
        try {
            val igd = Upnp.discoverIgd(gatewayFetcher, socket) ?: return lease.toLong()
            upnpMapping = Upnp.mapTcpAndUdp(gatewayFetcher, igd, boundListenPort, lease)
        } finally {
            socket.close()
        }
        return lease.toLong()
    }

    /** Create or renew the NAT-PMP mappings and learn our public address. Returns the lease in seconds. */
    private suspend fun mapOverNatPmp(gateway: String): Long {
        val socket = natpmpSocket ?: network.openUdp(Traffic.GATEWAY).also { natpmpSocket = it }
        val natpmp = NatPmp(socket, gateway)
        natpmp.externalAddress()?.let { voteExternalIp(it) }
        val before = advertisedPort()
        // Ask for the port we were given last time, so that it stays the same if it can.
        val tcp = natpmp.map(boundListenPort, natpmpTcp?.externalPort ?: boundListenPort, tcp = true)
        val udp = natpmp.map(boundListenPort, natpmpUdp?.externalPort ?: boundListenPort, tcp = false)
        natpmpTcp = tcp
        natpmpUdp = udp
        if (advertisedPort() != before) {
            for (session in torrents.values.toList()) {
                session.announceAgain()
                if (dht != null && !session.torrent.isPrivate) scope.launch { findOnDht(session) }
            }
        }
        return listOfNotNull(tcp?.lifetimeSeconds, udp?.lifetimeSeconds).minOrNull() ?: Upnp.DEFAULT_LEASE_SECONDS.toLong()
    }

    /** Stop renewing the mappings, and forget them. */
    private fun forgetNatTraversal() {
        natJob?.cancel()
        natJob = null
        upnpMapping = null
        natpmpTcp = null
        natpmpUdp = null
        natpmpSocket?.close()
        natpmpSocket = null
    }

    /**
     * Take the mappings off the gateway, as far as it answers. One that is gone must not hold up a
     * shutdown, and the lease ends the mappings anyway.
     */
    private suspend fun stopNatTraversal() {
        natJob?.cancelAndJoin()
        val mapping = upnpMapping
        val socket = natpmpSocket
        val granted = listOfNotNull(natpmpTcp, natpmpUdp)
        withTimeoutOrNull(NAT_TEARDOWN_TIMEOUT_MS) {
            if (mapping != null) bestEffort { Upnp.removeMapping(gatewayFetcher, mapping) }
            if (socket != null && gateway != null) {
                // A mapping is removed by asking for it with no lifetime, and port 0 as RFC 6886 wants.
                for (grant in granted) bestEffort {
                    NatPmp(socket, gateway).map(grant.internalPort, 0, grant.tcp, lifetimeSeconds = 0)
                }
            }
        }
        forgetNatTraversal()
    }

    // --- DHT maintenance + state persistence ----------------------------------------

    /**
     * Drive [DhtNode.maintain] (self-refresh, bucket refresh, token rotation, storage expiry,
     * DoS-window reset) on a periodic tick, and re-announce all active torrents on the DHT
     * announce interval. This is the port of session_impl's `dht_announce` and `node::tick` cadence.
     */
    private fun startDhtMaintenance() {
        if (dhtMaintainJob != null) return
        dhtMaintainJob = scope.launch {
            var sinceAnnounce = 0
            try {
                while (isActive) {
                    delay(DHT_MAINTAIN_INTERVAL_MS)
                    val node = dht ?: continue
                    runCatching { node.maintain() }
                    sinceAnnounce++
                    if (sinceAnnounce >= DHT_REANNOUNCE_EVERY_TICKS) {
                        sinceAnnounce = 0
                        val hashes = torrents.values.filter { !it.torrent.isPrivate }.map { it.torrent.wireInfoHash() }
                        if (hashes.isNotEmpty() && !anonymousMode()) runCatching { node.reannounce(hashes, advertisedPort()) }
                    }
                }
            } catch (_: Throwable) { /* scope cancelled */ }
        }
    }

    /** Serialize live DHT routing state for the platform to persist; null when the DHT is off. */
    suspend fun saveDhtState(): ByteArray? = dht?.serialize()

    /** Re-seed the DHT routing table from a [saveDhtState] blob; no-op when the DHT is off. */
    suspend fun restoreDhtState(data: ByteArray) {
        dht?.restore(data)
    }

    /**
     * Graceful async teardown: delete NAT mappings, persist DHT state (returned for the caller to
     * write), shut every torrent down cleanly, close the proxy UDP relay, then release sockets.
     * Complements the synchronous [shutdown]. Returns the serialized DHT state (or null).
     */
    suspend fun shutdownGraceful(): ByteArray? {
        val dhtState = runCatching { saveDhtState() }.getOrNull()
        stopNatTraversal()
        dhtMaintainJob?.cancel(); dhtMaintainJob = null
        for (t in torrents.values) runCatching { t.shutdown() }
        dht?.close()
        utpManager?.close()
        shutdown()
        return dhtState
    }

    /** Stop everything and release the sockets. */
    fun shutdown() {
        rateLimiter.close()
        forgetNatTraversal()
        routeJob?.cancel()
        dhtMaintainJob?.cancel(); dhtMaintainJob = null
        dht?.cancel()
        utpManager?.cancel()
        utpManager = null
        sharedUdp?.close()
        sharedUdp = null
        server?.close()
        server = null
        network.close()
        torrents.clear()
        managedOrder.clear()
        queuePaused.clear()
        dht = null
    }

    companion object {
        /** The most peers taken from one [discoverPeers]. */
        private const val MAX_DISCOVERED_PEERS = 1000
        private const val MAX_PROXY_RETRY_MS = 60_000L
        private const val NAT_TEARDOWN_TIMEOUT_MS = 5_000L

        /** How often the engine drives [DhtNode.maintain] (libtorrent's ~6s node tick, scaled up). */
        const val DHT_MAINTAIN_INTERVAL_MS = 60_000L

        /** DHT re-announce cadence in maintenance ticks (~15 min at [DHT_MAINTAIN_INTERVAL_MS]). */
        const val DHT_REANNOUNCE_EVERY_TICKS = 15
    }
}
