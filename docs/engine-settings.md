# Engine settings

Tune the KiteTorrent engine through a `SettingsPack` plus a few direct engine setters. This page covers the settings model, rate limiting, the TCP and uTP transports, the DHT node, trackers, proxies, encryption, and port mapping. You configure all of it from shared Kotlin code, and it behaves the same on every target the session module ships for.

## Where settings live

KiteTorrent has two kinds of configuration, and the split matters:

| Kind | Set where | Examples |
|---|---|---|
| **Engine-level** | `KiteTorrentEngine(...)` constructor or direct setters | `listenPort`, `enableDht`, `enableUtp`, `https`, rate limits, connection cap |
| **`SettingsPack`** | a `SettingsPack` passed at construction or applied later | `piece_timeout`, `request_queue_time`, `strict_end_game_mode`, `connections_limit` |

`SettingsPack` holds the protocol and scheduler knobs. A key that is not set has the default of libtorrent. Not every one has an effect, see [Which settings work](#which-settings-work). Some constructor parameters are not in `SettingsPack` at all: `peerId`, `listenPort`, `https`, `enableDht`, `enableUtp`, `timeSource` and `gateway`. Those are engine wiring, not settings.

```kotlin
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.settings.SettingsPack

val engine = KiteTorrentEngine(
    scope        = scope,
    listenPort   = 6881,
    https  = HttpsClient.default(),
    enableDht    = true,
    enableUtp    = true,
    settings     = SettingsPack(),   // libtorrent defaults
)
engine.start()
```

### Constructor parameters

| Parameter | Default | What it does |
|---|---|---|
| `scope` | required | The `CoroutineScope` every engine coroutine runs in. |
| `peerId` | random | The 20-byte peer ID advertised in handshakes. |
| `listenPort` | `6881` | Requested TCP/UDP listen port. The actual port lands in `boundListenPort`. |
| `https` | `null` | An `HttpsClient` for `https://` trackers and web seeds (see [Trackers](#trackers)). Everything else works without. |
| `enableDht` | `false` | Brings up the live DHT node, unless `enable_dht` is off in the settings. |
| `enableUtp` | `false` | Enables the uTP transport (BEP-29). `enable_outgoing_utp` and `enable_incoming_utp` in the settings can switch off one direction. |
| `timeSource` | `TimeSource.Monotonic` | Measures elapsed time for DHT and tracker expiry. Only tests need to pass one. |
| `settings` | `SettingsPack()` | The settings to begin with. |
| `gateway` | `null` | LAN default-gateway IPv4 literal for NAT-PMP. `natpmp_gateway` in the settings takes its place. Without either there is no NAT-PMP. |

!!! note
    The session engine lives in `:kitetorrent-session`. It targets Android, iOS and Kotlin/JVM. There is no Kotlin/JS target: browsers have no raw TCP/UDP sockets, so a live engine cannot run there. The pure `:kitetorrent` core (which is where `SettingsPack` is defined) does compile for Kotlin/JS, so you can build and inspect a settings pack anywhere.

## SettingsPack

`SettingsPack` is a typed map keyed by integer setting IDs. You read and write through three primitive accessors, one per value type:

```kotlin
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.BoolSetting

val pack = SettingsPack()

pack.setInt(IntSetting.PIECE_TIMEOUT, 15)
pack.setInt(IntSetting.REQUEST_QUEUE_TIME, 3)
pack.setInt(IntSetting.CONNECTIONS_LIMIT, 200)
pack.setBool(BoolSetting.STRICT_END_GAME_MODE, true)

val timeout = pack.getInt(IntSetting.PIECE_TIMEOUT)
val strict  = pack.getBool(BoolSetting.STRICT_END_GAME_MODE)
```

The Kotlin constants are the upper-case form of libtorrent's setting names: `piece_timeout` is `IntSetting.PIECE_TIMEOUT`, `strict_end_game_mode` is `BoolSetting.STRICT_END_GAME_MODE`, and so on. This page uses the libtorrent names in prose and the Kotlin constants in code.

The setting keys are grouped by value type into three objects:

- `StringSetting`: string-valued keys
- `IntSetting`: integer-valued keys
- `BoolSetting`: boolean-valued keys

Other members let you query and clear entries:

```kotlin
pack.hasVal(IntSetting.PIECE_TIMEOUT)   // is this key set?
pack.clear(IntSetting.PIECE_TIMEOUT)    // unset one key
pack.clear()                            // unset everything
```

!!! tip
    A `SettingsPack` only holds the keys you set. Anything you leave untouched falls through to libtorrent's compiled-in default, so you only have to override what you actually want to change.

### Which settings work

`SettingsPack` has all the settings of libtorrent, and the engine does not do everything that libtorrent does. [Every setting](settings.md) lists those that work, from when on, and those that have no effect. These are the ones you are most likely to need:

| Setting | What it controls |
|---|---|
| `connections_limit` | The most peers that all torrents together are connected to (default 200). |
| `download_rate_limit` / `upload_rate_limit` | Limits in bytes per second for all torrents together (see [Rate limiting](#rate-limiting)). |
| `unchoke_slots_limit` | The most peers of a torrent that may download from us at the same time. -1 means no limit. |
| `alert_mask` | Which [alerts](alerts.md) you get. |
| `piece_timeout`, `request_timeout` | When a slow peer is asked for less, and when somebody else is asked. |
| `request_queue_time`, `max_out_request_queue` | How far ahead a peer is asked for blocks. |

### Applying settings after start

Pass a pack at construction for the initial configuration, or apply a new one at runtime:

```kotlin
val newPack = SettingsPack().apply {
    setInt(IntSetting.CONNECTIONS_LIMIT, 400)
    setBool(BoolSetting.STRICT_END_GAME_MODE, false)
}
val ignored = engine.applySettings(newPack)
for (key in ignored) println("${SettingsPack.nameForSetting(key)} does nothing here")
```

`applySettings` is a `suspend` function: call it from a coroutine. It returns the settings that ask for something the engine does not do. `engine.ignoredSettings` has them for all settings in force, and each is counted in `engine.failures` under `Area.SETTINGS`.

Some settings only matter to torrents that are added later, and some only before the start. [Every setting](settings.md) says which.

## Rate limiting

The engine runs a live bandwidth manager. There are two scopes:

- **Session-wide**: one global cap shared across every torrent.
- **Per-torrent**: each torrent draws from its own channel under the global one.

Enforcement happens on both sides of the wire. Uploads are gated before the send; a peer is asked for more blocks only as earlier ones get their share of the limit, so a capped download actually slows the peer rather than buffering without bound. A connection starts with a few requests at once, so the first second can be above the limit.

Set the session-wide caps directly on the engine, in bytes per second:

```kotlin
engine.setDownloadRateLimit(2_000_000)   // 2 MB/s down
engine.setUploadRateLimit(500_000)       // 500 KB/s up
```

Pass `0` to mean unlimited. The same limits are also reachable as `download_rate_limit` / `upload_rate_limit` in `SettingsPack`; the direct setters are the convenient path for the common case.

!!! note
    Rate limits feed back into the scheduler. The per-peer request queue depth is derived from the measured rate, so a tighter cap naturally shrinks each peer's pipeline rather than fighting it.

## Transports

KiteTorrent speaks two peer transports, and they coexist on the same engine. `enable_outgoing_tcp`, `enable_incoming_tcp`, `enable_outgoing_utp` and `enable_incoming_utp` can each be switched off, while the engine runs too. Connections that are open stay.

### TCP

The default. Standard BitTorrent over TCP, inbound and outbound, on the engine's listen port.

### uTP (BEP-29)

Enable uTP at construction with `enableUtp = true`. With it on:

- **Outgoing** dials try uTP first and fall back to TCP if the uTP handshake does not take.
- **Inbound** uTP connections are accepted and routed to the right torrent by info-hash, the same way inbound TCP is.
- **The DHT shares the same UDP socket.** uTP and DHT packets arrive on one UDP port and are demultiplexed by inspecting the packet; you do not run a second socket for the DHT.

`engine.utpStats()` tells how many uTP streams there are, and how large the packets are that they have found to fit their paths.

```kotlin
val engine = KiteTorrentEngine(
    scope     = scope,
    enableUtp = true,
    enableDht = true,   // shares the uTP UDP socket
)
engine.start()
```

You can observe how many connections are using each transport:

```kotlin
val total = engine.numConnections()   // suspend: all peer connections
val utp   = engine.numUtpStreams()    // suspend: just the uTP streams
```

!!! note "Congestion control"
    The uTP stream runs LEDBAT. It tracks a rolling-minimum base delay and measures queuing delay against a 100 ms target. It then scales the send window by the distance between the measurement and that target, so uTP slows down when the link starts to queue. Slow-start exits either at `ssthresh` or as soon as queuing delay crosses the target, and the window only grows while the writer is actually saturating it. Around that sit a retransmission timer with exponential backoff, selective ACK in both directions, duplicate-ACK fast resend, and Nagle coalescing. Repeated timeouts make the packets smaller, and larger ones are tried again after a quiet while.

## DHT

Set `enableDht = true` to bring up the live DHT node. A new node knows no other nodes and finds nobody, so call `bootstrapDht` after `start()`, or restore a saved state. After that it runs `get_peers` to find swarms, and `announce`s your presence for torrents you are sharing.

Bootstrap into the public routers (or your own):

```kotlin
engine.bootstrapDht(
    listOf(
        HostPort("router.bittorrent.com", 6881),
        HostPort("dht.transmissionbt.com", 6881),
        HostPort("router.utorrent.com", 6881),
    )
)
```

`bootstrapDht` is a `suspend` function.

### Persisting DHT state

A warm routing table makes the next launch faster. Serialize it before you close the engine and restore it on the next start:

```kotlin
val state: ByteArray? = engine.saveDhtState()   // null without a DHT
// ...persist `state` to disk...

// next launch:
if (state != null) engine.restoreDhtState(state)
```

The restored nodes are not trusted until they answer. The next lookup asks them first, so `bootstrapDht` is only needed when none of them is left.

`close()` returns the serialized DHT state as well, so closing the engine gives you the snapshot in one call. See [Magnet links](magnets.md) for how the DHT feeds peer discovery when you start from a magnet.

## Trackers

The engine announces over both tracker transports:

- **HTTP/HTTPS** trackers. `https://` needs the `https` parameter of the constructor.
- **UDP** trackers (BEP-15).

The engine speaks `udp://` and plain `http://` by itself. An `https://` tracker needs a ktor client, because the library has no TLS of its own. Without one, each `https://` announce fails with a `TrackerErrorAlert` that says so.

```kotlin

val engine = KiteTorrentEngine(
    scope,
    https = HttpsClient.default(),
    enableDht = true,
)
```

`HttpsClient` says which client that is, and who closes it:

| | |
|---|---|
| `HttpsClient.default()` | A new client with the ktor engine in your build: `ktor-client-cio` for Kotlin/JVM and Android, or `ktor-client-darwin` for iOS. Add one of them, and for Android 5 and 6 also [core library desugaring](mobile.md#android). The engine closes it. |
| `HttpsClient.owned(client)` | A client that you have configured. It is for one engine, which closes it. |
| `HttpsClient.borrowed(client)` | A client that something else uses too, or several engines. It is never closed for you. |

The session module exports `ktor-client-core`, so you can configure a client without adding that. With a borrowed client, close it after the engine:

```kotlin
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO

val client = HttpClient(CIO)
try {
    val engine = KiteTorrentEngine(scope, https = HttpsClient.borrowed(client))
    engine.start()
    try {
        // ...
    } finally {
        engine.close()
    }
} finally {
    client.close()
}
```

Trackers are tried as BEP 12 describes. The trackers of a tier are asked in order until one answers, and that one is asked first from then on. Every tier is announced to, all at the same time, and the peers of each answer are used at once. A tracker that fails is left alone for a while that grows with each failure, and each failure raises a `TrackerErrorAlert` with the cause.

The URLs in a torrent come from strangers, so by default (`BoolSetting.SSRF_MITIGATION`) only public addresses are contacted for them, redirects included. Turn it off to use a tracker or a web seed on your own network. Peers on your network are fine either way, but peers on this machine are not unless you pass them to `connect` yourself.

For most flows you do not touch the tracker classes directly; you add a torrent and the engine announces to the trackers in its metadata. When you do want to drive discovery by hand, the engine exposes it:

```kotlin
// Announce and collect peers (DHT + the given trackers)
val found: DiscoveredPeers =
    engine.discoverPeers(infoHash, trackers = listOf("udp://tracker.example:1337"))
println("${found.peers.size} peers, ${found.failures.size} sources failed")

// Scrape seeder/leecher counts without announcing
val counts: ScrapeResponse =
    engine.scrape(infoHash, trackers = listOf("https://tracker.example/announce"))
```

Both are `suspend` functions. `ScrapeResponse` carries `seeders`, `leechers`, and `completed`. When no tracker answers, `scrape` throws an `EngineException` with a list of `failures`, one for each tracker.

## When something does not work

What you ask for either works or throws. What the engine does by itself goes on without the part that failed, and each failure is counted once under its `Area`:

```kotlin
val status = engine.status()
println("DHT: ${status.dht.state}, peers go ${status.peerRoute}")
if (status.udp.state == PartState.FAILED) println(status.udp.failure)

for ((area, record) in engine.failures.value) println("$area: ${record.count} times, last ${record.last}")
```

`status()` says which parts work (`tcp`, `udp`, `dht`, `upnp`, `natPmp`, `https`), whether traffic goes direct or through the proxy, and how much is going on: connections, sockets, files, requests, waiting transfers and alerts. `statusUpdates()` is the same as a flow. It ends after the engine is closed, and `EnginePhase.CLOSED` is final. `engine.failures` is a `StateFlow`, and so is `session.states`.

| What fails | `Area` | What else you see |
|---|---|---|
| The listen port is taken | `LISTEN` | `ListenFailedAlert`, and `start()` or `applySettings()` throws |
| Accepting a connection | `ACCEPT` | nothing, it is tried again |
| Someone calls and does not get through the handshake | `INBOUND` | nothing |
| A peer cannot be reached, or fails the handshake | `PEER_CONNECT`, `PEER_HANDSHAKE` | nothing |
| A peer breaks the rules | `PEER` | `PeerDisconnectedAlert` with the reason |
| An announce | `TRACKER` | `TrackerErrorAlert` |
| A scrape | `SCRAPE` | `ScrapeFailedAlert`, and in the `EngineException` if none answers |
| A web seed | `WEB_SEED` | `UrlSeedAlert` |
| The DHT | `DHT` | `DhtErrorAlert`, `status().dht`, and `bootstrapDht()` returns 0 if no router answers |
| Metadata of a magnet link | `METADATA` | `MetadataFailedAlert`, and in the `EngineException` if no peer has it |
| Nobody can be looked for in the local network | `LOCAL_DISCOVERY` | |
| The router does not map a port | `PORT_MAPPING` | `PortmapErrorAlert`, `status().upnp` and `natPmp` |
| UDP through the proxy | `PROXY` | `UdpErrorAlert`, `engine.proxyError`, `status().udp` |
| A setting asks for what the engine does not do | `SETTINGS` | `applySettings()` returns it, and `engine.ignoredSettings` has it |
| Files | `STORAGE` | `FileErrorAlert`, and if the torrent has to stop `TorrentErrorAlert` and `session.storageError` |

`FailureKind` says why: a name that does not resolve, TLS, a time limit, a refusal, and so on. `BLOCKED` means that your settings forbid it, and nothing was sent. A coroutine that you cancel has not failed, and is not counted.

A `Failure` can go into a log as it is. It names trackers and proxies by host only, and neither peers nor torrents. The `message()` of an alert does not show the path of a tracker URL either, because private trackers put your passkey there. The fields of the alert have the whole URL.

## Proxies

Peers, trackers, web seeds and the DHT can go through a proxy. Three kinds are implemented in `session.net`: SOCKS5 (RFC 1928, with RFC 1929 username/password auth), SOCKS4/4a, and HTTP CONNECT.

You can set it in the settings pack:

```kotlin
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.StringSetting

val pack = SettingsPack().apply {
    setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5_PW)
    setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
    setInt(IntSetting.PROXY_PORT, 1080)
    setString(StringSetting.PROXY_USERNAME, "user")
    setString(StringSetting.PROXY_PASSWORD, "secret")
}
```

`ProxyType` values are `NONE`, `SOCKS4`, `SOCKS5`, `SOCKS5_PW`, `HTTP`, `HTTP_PW` and `I2P_PROXY`. `NONE` clears any proxy. The I2P type is not supported. Setting it, or a type without a hostname, throws an `IllegalArgumentException` and leaves the proxy as it was.

There are setters as well. They write the same settings:

```kotlin
engine.setSocks5Proxy("127.0.0.1", 1080, username = "user", password = "secret")
engine.setSocks4Proxy("127.0.0.1", 1080, username = "user")
engine.setHttpProxy("proxy.example", 3128)
```

A configured proxy is never gone around:

- With SOCKS5, UDP goes through the proxy's relay: uTP, the DHT and UDP trackers. If the relay cannot be opened or breaks, UDP stops until it is back. The engine keeps trying.
- SOCKS4 and HTTP CONNECT cannot carry UDP, so uTP, the DHT and UDP trackers do not work with them.
- `https://` goes through your ktor client, and the engine cannot see where that connects. So with a proxy set, `https://` trackers and web seeds are refused unless you give the client the same proxy and say so with `HttpsClient.owned(client, goesThroughProxy = true)`.

`engine.proxyError` says why UDP does not work, and is null when it does. A `UdpErrorAlert` reports it too.

`BoolSetting.PROXY_PEER_CONNECTIONS` and `PROXY_TRACKER_CONNECTIONS` choose what uses the proxy, and web seeds count as trackers. `PROXY_HOSTNAMES` (on by default) leaves name lookups to the proxy. Changing the proxy does not affect TCP connections that are already open. Those over uTP end, and the peers are called again.

### anonymous_mode

`BoolSetting.ANONYMOUS_MODE` hides who you are, as far as the library can:

- Everything has to go through a proxy. Without one, nothing is sent at all.
- There is no listen socket and no port mapping, so nobody can connect to you.
- Each torrent gets a random peer ID and announce key of its own.
- Trackers, web seeds and peers are not told the client's name, its version or a listen port.

You can switch it with `applySettings` while the engine runs. All connections end then, port mappings are removed, and every torrent starts over with a new peer ID.

`applySettings` checks the proxy settings before it changes anything. If they make no sense it throws, and the old settings stay in force.

### Private torrents

A torrent with the private flag (BEP 27) finds peers through its trackers alone. It is not looked up or announced in the DHT, and does not exchange peers with others.

## Encryption (MSE)

Message Stream Encryption runs on live connections in both directions. The first bytes of an inbound connection show whether it is encrypted. Four settings decide what happens. The first two take the values `EncPolicy.PE_FORCED`, `PE_ENABLED` and `PE_DISABLED`:

| Setting | Effect |
|---|---|
| `IntSetting.OUT_ENC_POLICY` | Whether outgoing connections are encrypted, attempt encryption with a plaintext fallback, or stay plaintext. |
| `IntSetting.IN_ENC_POLICY` | `PE_FORCED` drops an inbound plaintext handshake; `PE_DISABLED` drops an inbound encrypted one. |
| `IntSetting.ALLOWED_ENC_LEVEL` | What may follow the encrypted handshake: `EncLevel.PE_PLAINTEXT`, `PE_RC4` or `PE_BOTH`. We offer only this when dialing and accept only this from others. |
| `BoolSetting.PREFER_RC4` | Which one an inbound connection gets when both sides allow both: RC4 when true, plaintext when false. |

An inbound encrypted connection is dropped when the handshake inside it names another torrent than the key it was encrypted with.

## Port mapping

To accept inbound connections behind a home router, the listen port needs to be forwarded. KiteTorrent implements both mapping protocols:

- **UPnP**
- **NAT-PMP**

Both are on by default, and the settings `enable_upnp` and `enable_natpmp` switch them off. UPnP looks for the router with multicast. On iOS that takes a usage text for the local network (`NSLocalNetworkUsageDescription`) and Apple's multicast entitlement. Without them the search finds nothing, so switch UPnP off there if you do not have them. NAT-PMP needs the LAN gateway address, which common Kotlin cannot look up, so you pass it as `gateway` or set `natpmp_gateway`. Without either there is no NAT-PMP.

```kotlin
val engine = KiteTorrentEngine(
    scope       = scope,
    listenPort  = 6881,
    https = HttpsClient.default(),
    gateway     = "192.168.1.1",     // NAT-PMP is skipped without this
)
```

The mappings are renewed at half their lease and removed by `close()`. A NAT-PMP gateway may give out another port than the one asked for. Trackers, peers and the DHT are told the port that was given.

After `start()`, the actual bound port is available as `boundListenPort` (it differs from `listenPort` only if that is 0, which takes any free port). If the port is taken, `start()` throws. The engine's discovered public address, when known, is `externalIp`.

## The connection cap

The session enforces a single connection budget shared by every torrent. It is `connections_limit` in the settings pack (default 200) and is checked on both dial and accept, so neither outbound dials nor inbound accepts can push the session over its budget.

Set it through the pack, or use the direct engine setter:

```kotlin
engine.setConnectionsLimit(300)
```

Lowering it disconnects nobody. New connections are made again once enough peers have left.

Per-torrent limits sit underneath the session cap. Each torrent has its own, in its `TorrentRuntimeOptions`:

```kotlin
val session = engine.addTorrent(torrent, disk)
session.updateOptions { it.copy(maxConnections = 60, maxUploads = 8, uploadLimit = 100_000) }
```

A torrent never exceeds its own `maxConnections`, and the whole session never exceeds `connections_limit`.

## Blocking addresses

`engine.ipFilter` holds the addresses that the engine neither connects to nor accepts connections from. Fill a filter first, and then set it:

```kotlin
engine.ipFilter = IpFilter().apply {
    addRule("10.0.0.0", "10.255.255.255", IpFilter.BLOCKED)
}
```

It applies to new connections. Do not add rules to a filter that is in use; make a new one instead.

## Putting it together

A fully configured engine, start to finish:

```kotlin
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.BoolSetting

val settings = SettingsPack().apply {
    setInt(IntSetting.CONNECTIONS_LIMIT, 200)
    setInt(IntSetting.PIECE_TIMEOUT, 15)
    setInt(IntSetting.REQUEST_QUEUE_TIME, 3)
    setBool(BoolSetting.STRICT_END_GAME_MODE, true)
}

val engine = KiteTorrentEngine(
    scope       = scope,
    listenPort  = 6881,
    https = HttpsClient.default(),
    enableDht   = true,
    enableUtp   = true,
    gateway     = "192.168.1.1",
    settings    = settings,
)
engine.start()

engine.setDownloadRateLimit(2_000_000)
engine.setUploadRateLimit(500_000)

engine.bootstrapDht(
    listOf(HostPort("router.bittorrent.com", 6881))
)
```

## Status

The settings model, rate limiter, both transports, the DHT node, both tracker types, and port mapping all run today and are exercised by tests on loopback, port mapping against a simulated gateway, with dedicated tests for a rate-limited download and for the connection cap.

uTP congestion control is in: LEDBAT against a 100 ms target delay, a retransmission timer with exponential backoff, selective ACK both ways, duplicate-ACK fast resend, and packet size probing, covered by `UtpStreamTest`, `UtpManagerTest`, `UtpLedbatTest`, `UtpCongestionTest`, `UtpRetransmitTest`, `UtpFastResendTest` and `UtpFlowControlTest`. Proxies are in: SOCKS5 including UDP ASSOCIATE, SOCKS4/4a and HTTP CONNECT, covered by `Socks5Test`, `Socks5UdpTest`, `Socks4Test`, `HttpProxyTest`, `HttpTrackerProxyTest` and `PrivacyTest`. MSE runs on live connections in both directions with plaintext sniffing on the inbound path, covered by `MseHandshakeTest` and `TwoEngineExchangeTest.twoEnginesExchangeWithEncryptionForced`.

What is not here: there is no threaded disk cache, so writes go straight through to the file handle with no batching. [Alerts](alerts.md) lists what is reported. The full list of limits is in [About and status](about.md).

## Related

- [Getting started](getting-started.md): your first download in a few lines.
- [Downloading](downloading.md): add a `.torrent`, watch progress, save resume data.
- [Magnet links](magnets.md): fetch metadata over DHT and trackers, then download.
- [Seeding](seeding.md): serve pieces, choking, and upload slots.
- [API reference](https://yuroyami.github.io/KiteTorrent/api/): every type and signature.
