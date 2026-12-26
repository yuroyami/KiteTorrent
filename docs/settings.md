# Every setting

`SettingsPack` has all the settings of libtorrent, by their names and with their defaults. The engine does not do everything that libtorrent does, so many of them have no effect. This page says which. [Engine settings](engine-settings.md) explains how to use the ones that work.

You do not have to look here before you set one. The engine tells you:

- `engine.applySettings(pack)` returns the keys of the settings in `pack` that ask for something that it does not do.
- `engine.ignoredSettings` has the same for all settings in force, those from the constructor included.
- Each of them is counted in `engine.failures` under `Area.SETTINGS`, with a message that names it.
- `EngineSettings.supportOf(key)` answers for a single one, for example to leave it out of a settings screen.

A setting that asks for what happens anyway is not reported, although it has no effect either. With numbers it is the default that is not reported, and what the engine uses in its place can be another number. A proxy type that does not exist here is different: `applySettings` and `start` throw, because without the proxy your address would be visible.

```kotlin
for (key in engine.applySettings(pack)) {
    println("${SettingsPack.nameForSetting(key)} does nothing here")
}
```

*For torrents added later* has an exception. What comes before a torrent uses the new value at once: the handshake of a peer that calls us, and the search for the metadata of a magnet link.

In code the names are in upper case: `piece_timeout` is `IntSetting.PIECE_TIMEOUT`.

<!-- settings.py begins here -->
## What works

| Setting | Type | Takes effect | What it does |
|---|---|---|---|
| `user_agent` | string | at once | What trackers and web seeds are told about the client. Nothing in anonymous mode. |
| `handshake_client_version` | string | at once | The name that peers see and the router lists our ports under. If it is empty, that is `USER_AGENT`. |
| `listen_interfaces` | string | before the engine starts | Where to listen for peers, as `address:port`. The engine takes the address of the first one only. The port is the `listenPort` of the engine and not the one in here. |
| `proxy_hostname` | string | at once | Name or address of the proxy, see `PROXY_TYPE`. |
| `proxy_username` | string | at once | Proxy username. |
| `proxy_password` | string | at once | Proxy password. |
| `natpmp_gateway` | string | at once | Address of the router for NAT-PMP. Takes the place of the `gateway` parameter of the engine. |
| `stop_tracker_timeout` | int | at once | Seconds to wait for a tracker when a torrent stops. 0 means that the trackers are not told at all. |
| `piece_timeout` | int | for torrents added later | Seconds without a block after which a peer that was asked for some counts as stalled. It is then asked for one block at a time. |
| `request_timeout` | int | for torrents added later | Seconds after which a block that a peer does not send is asked for elsewhere. |
| `request_queue_time` | int | for torrents added later | Target request-queue length expressed in seconds of transfer. |
| `max_allowed_in_request_queue` | int | for torrents added later | Max outstanding block requests a peer may queue in us. |
| `max_out_request_queue` | int | for torrents added later | The most requests that wait at a peer, whatever `REQUEST_QUEUE_TIME` asks for. |
| `peer_timeout` | int | for torrents added later | Seconds of peer-connection inactivity before timing it out (protocol: 120). |
| `urlseed_timeout` | int | at once | Like `PEER_TIMEOUT` but for url-seeds (usually lower). |
| `urlseed_pipeline_size` | int | for torrents added later | How many requests a web seed gets at the same time, up to 16. Each has a connection of its own. |
| `urlseed_wait_retry` | int | at once | Seconds to leave a web seed alone after it failed. It gets longer if it fails again: 4 times that, 9 times and so on, up to an hour. |
| `max_failcount` | int | for torrents added later | How often to call a peer again that cannot be reached, or hangs up. |
| `min_reconnect_time` | int | for torrents added later | Seconds to wait before reconnecting (multiplied by failcount). |
| `peer_connect_timeout` | int | for torrents added later | Seconds after initiating a connection before it times out. |
| `inactivity_timeout` | int | for torrents added later | Seconds that a peer may stay while neither side wants anything from the other. It leaves only if there is no room for more peers. |
| `unchoke_interval` | int | for torrents added later | Seconds between two looks at which peers may download from us. |
| `optimistic_unchoke_interval` | int | for torrents added later | Seconds after which another peer gets the slot that does not depend on what a peer gives us. In whole rounds of `UNCHOKE_INTERVAL`. |
| `num_want` | int | at once | How many peers to ask a tracker for (`&numwant=`). Not more than the torrent may have. |
| `initial_picker_threshold` | int | for torrents added later | Pieces picked at random before switching to rarest-first. |
| `handshake_timeout` | int | for torrents added later | Seconds that a handshake may take. For peers that call us it applies at once. |
| `max_suggest_pieces` | int | for torrents added later | Max remembered suggested piece indices from a peer. |
| `upload_rate_limit` | int | at once | The most bytes per second that all torrents together upload (0 = unlimited). |
| `download_rate_limit` | int | at once | The most bytes per second that all torrents together download (0 = unlimited). |
| `dht_upload_rate_limit` | int | at once | Average bytes/s of the answers that the DHT may send. Its own questions do not count. |
| `unchoke_slots_limit` | int | at once | Max unchoked peers of a torrent (-1 = unlimited). |
| `connections_limit` | int | at once | The most peers that all torrents together are connected to. |
| `alert_mask` | int | at once | Which alerts to receive, as the sum of categories from `AlertCategory`. |
| `out_enc_policy` | int | at once | Outgoing-connection encryption policy; see `EncPolicy`. |
| `in_enc_policy` | int | at once | Incoming-connection encryption policy; see `EncPolicy`. |
| `allowed_enc_level` | int | at once | Allowed encryption level; see `EncLevel`. |
| `proxy_type` | int | at once | Proxy type; see `ProxyType`. There is no I2P here: the engine refuses it. |
| `proxy_port` | int | at once | Proxy server port. |
| `urlseed_max_request_bytes` | int | at once | The most bytes that a web seed is asked for in one request. Requests begin at 1 MiB and grow while the server is fast, up to 4 MiB if this is not set. An answer is in memory until it is complete. |
| `max_web_seed_connections` | int | at once | The most requests to all web seeds of a torrent together at the same time. |
| `upnp_lease_duration` | int | at once | Seconds for which the router maps a port over UPnP. It is renewed after half of them. 0 means an hour. |
| `dht_max_fail_count` | int | before the engine starts | Max failed contact attempts before a DHT node is removed. |
| `allow_multiple_connections_per_ip` | bool | for torrents added later | Accept any number of peers with the same address in a torrent (not recommended). Otherwise the engine allows three, because a few people often share an address. An IPv6 address counts as its /64 network. |
| `strict_end_game_mode` | bool | for torrents added later | Only request a block twice once every remaining piece has a request. |
| `enable_outgoing_utp` | bool | at once | Call peers over uTP. The engine also has to be made with `enableUtp = true`. |
| `enable_incoming_utp` | bool | at once | Take calls over uTP. The engine also has to be made with `enableUtp = true`. |
| `enable_outgoing_tcp` | bool | at once | Call peers over TCP. |
| `enable_incoming_tcp` | bool | at once | Take calls over TCP. |
| `anonymous_mode` | bool | at once | Hide who you are. Everything has to go through a proxy, nobody can connect to us, and trackers, web seeds and peers are not told what client this is. |
| `enable_upnp` | bool | at once | Ask the router over UPnP to map our port. |
| `enable_natpmp` | bool | at once | Ask the router over NAT-PMP to map our port. It needs `NATPMP_GATEWAY` or the `gateway` parameter of the engine. |
| `enable_lsd` | bool | at once | Announce torrents in the local network, and find peers there (BEP 14). Never for private torrents, and not on iOS. |
| `enable_dht` | bool | before the engine starts | Take part in the DHT. The engine also has to be made with `enableDht = true`. |
| `prefer_rc4` | bool | at once | Encrypt everything, and not just the handshake, if a peer that calls us lets us choose. |
| `proxy_hostnames` | bool | at once | Leave it to the proxy to look up the names of hosts. |
| `proxy_peer_connections` | bool | at once | Connect to peers through the proxy. |
| `proxy_tracker_connections` | bool | at once | Connect to trackers and web seeds through the proxy. |
| `dht_prefer_verified_node_ids` | bool | before the engine starts | Prefer BEP-42-verified node IDs in the DHT routing table. |
| `dht_restrict_routing_ips` | bool | before the engine starts | Restrict DHT routing-table entries to one per close-CIDR IP. |
| `dht_extended_routing_table` | bool | before the engine starts | Make the first DHT buckets larger (128/64/32/16). |
| `dht_enforce_node_id` | bool | before the engine starts | Reject DHT queries from nodes whose IDs aren't derived from their IP. |
| `dht_read_only` | bool | before the engine starts | Run the DHT in read-only mode (ephemeral/low-power devices). |
| `ssrf_mitigation` | bool | at once | Contact only public addresses for the trackers and web seeds a torrent names, redirects included, and drop peers that others place on this machine, on a link-local address or in a multicast group. Turn it off to use a tracker on your own network. |
| `allow_idna` | bool | at once | Allow IDNA (internationalised) hostnames for trackers/web seeds. |

## What has no effect

*Always* says what the engine does where that is not what the default of libtorrent says.

| Setting | Type | Always | What it does in libtorrent |
|---|---|---|---|
| `announce_ip` | string |  | IP address passed to trackers as `&ip=`. Empty/unset omits the parameter. |
| `deprecated_mmap_cache` | string |  | Deprecated `mmap_cache` slot (kept to preserve indices). |
| `outgoing_interfaces` | string |  | Comma-separated IPs/interface names to bind outgoing TCP peer connections to. |
| `i2p_hostname` | string |  | i2p SAM bridge hostname (see `I2P_PORT`). |
| `peer_fingerprint` | string |  | Peer-id fingerprint prefix; if >= 20 bytes it is truncated and used as the whole peer-id. |
| `dht_bootstrap_nodes` | string |  | Comma-separated host:port DHT bootstrap nodes. |
| `tracker_completion_timeout` | int |  | Seconds before a tracker request is considered timed out (from sending). |
| `tracker_receive_timeout` | int |  | Seconds with no data from a tracker before it times out. |
| `tracker_maximum_response_length` | int |  | Max bytes (uncompressed) accepted in a tracker response. |
| `whole_pieces_threshold` | int |  | If a whole piece downloads within this many seconds, prefer whole-piece requests. |
| `file_pool_size` | int |  | Upper limit on simultaneously open files this session keeps. |
| `connection_speed` | int |  | Connection attempts per second; 0 means no outgoing connections. |
| `allowed_fast_set_size` | int |  | Number of allowed-fast pieces offered to fast-extension peers. |
| `suggest_mode` | int |  | Suggest-message mode; see `SuggestMode`. |
| `max_queued_disk_bytes` | int |  | Max bytes queued for the disk-write thread before peers stop reading sockets. |
| `send_buffer_low_watermark` | int |  | Minimum send-buffer target size in bytes (initial window). |
| `send_buffer_watermark` | int |  | Upper bound on the send-buffer watermark in bytes. |
| `send_buffer_watermark_factor` | int |  | Percentage factor applied to upload rate to compute the send-buffer watermark. |
| `choking_algorithm` | int |  | Downloading-unchoke algorithm; see `ChokingAlgorithm`. |
| `seed_choking_algorithm` | int |  | Seeding-unchoke algorithm; see `SeedChokingAlgorithm`. |
| `disk_io_write_mode` | int |  | How files are opened in read-only vs read/write mode; see `IoBufferMode`. |
| `disk_io_read_mode` | int |  | Read-mode file open behaviour; see `IoBufferMode`. |
| `outgoing_port` | int |  | First port for binding outgoing connections (0 = OS-chosen). |
| `num_outgoing_ports` | int |  | Size of the outgoing-port range starting at `OUTGOING_PORT`. |
| `peer_dscp` | int |  | DSCP field of the IP header for packets to peers (0x01 = Lower Effort). |
| `active_downloads` | int |  | Upper limit on active downloading torrents (auto-managed); -1 = unlimited. |
| `active_seeds` | int |  | Upper limit on active seeding torrents (auto-managed); -1 = unlimited. |
| `active_checking` | int |  | Limit on simultaneously checking torrents. |
| `active_dht_limit` | int |  | Max torrents announced to the DHT. |
| `active_tracker_limit` | int |  | Max torrents announced to their trackers. |
| `active_lsd_limit` | int |  | Max torrents announced over local service discovery. |
| `active_limit` | int |  | Hard limit on active (auto-managed) torrents. |
| `auto_manage_interval` | int |  | Seconds between auto-manage queue updates/rotations. |
| `seed_time_limit` | int |  | Seconds of active seeding before the seed-time criterion is met. |
| `auto_scrape_interval` | int |  | Seconds between scrapes of queued torrents. |
| `auto_scrape_min_interval` | int |  | Minimum seconds between any automatic scrape. |
| `max_peerlist_size` | int |  | Max known peers in the peer list (0 = unlimited). |
| `max_paused_peerlist_size` | int |  | Max peer-list size for paused torrents. |
| `min_announce_interval` | int |  | Minimum allowed tracker announce interval (sanity clamp), in seconds. |
| `auto_manage_startup` | int |  | Seconds a freshly-started torrent stays considered active regardless of rate. |
| `seeding_piece_quota` | int |  | Pieces to send a peer while seeding before rotating the unchoke set. |
| `max_rejects` | int |  | Consecutive rejected requests from a choked peer before it's deemed abusive. |
| `recv_socket_buffer_size` | int |  | Socket receive-buffer size (`SO_RCVBUF`); 0 = OS default. |
| `send_socket_buffer_size` | int |  | Socket send-buffer size (`SO_SNDBUF`); 0 = OS default. |
| `max_peer_recv_buffer_size` | int |  | Max bytes a single peer connection's receive buffer may grow to. |
| `optimistic_disk_retry` | int |  | Seconds from a disk write error until upload-only mode is retried. |
| `local_service_announce_interval` | int |  | Seconds between local-network announces for a torrent. |
| `dht_announce_interval` | int |  | Seconds between DHT announces. |
| `udp_tracker_token_expiry` | int |  | Seconds UDP-tracker connection tokens are kept (protocol: 60). |
| `num_optimistic_unchoke_slots` | int |  | Number of optimistic-unchoke slots (0 = automatic, 20% of upload slots). |
| `max_pex_peers` | int |  | Max peers accepted from a single peer's PEX message. |
| `tick_interval` | int |  | Milliseconds between internal ticks (bandwidth-quota distribution). |
| `share_mode_target` | int |  | Target share ratio for share-mode torrents (e.g. 3 = upload 3x download). |
| `connections_slack` | int |  | Incoming connections accepted above the limit to potentially replace existing ones. |
| `utp_target_delay` | int |  | Target uTP delay in milliseconds. |
| `utp_gain_factor` | int |  | Max bytes the uTP congestion window can grow per RTT. |
| `utp_min_timeout` | int |  | Shortest allowed uTP socket timeout in milliseconds. |
| `utp_syn_resends` | int |  | SYN packets sent (and timed out) before giving up a uTP connect. |
| `utp_fin_resends` | int |  | FIN packets resent before giving up closing a uTP socket. |
| `utp_num_resends` | int |  | Times a uTP packet is resent before closing the connection. |
| `utp_connect_timeout` | int |  | Milliseconds timeout for the initial uTP SYN (doubles per timeout). |
| `utp_loss_multiplier` | int |  | Percentage multiplier for cwnd on uTP packet loss (never > 100). |
| `mixed_mode_algorithm` | int |  | TCP-vs-uTP bandwidth balancing mode; see `MixedModeAlgorithm`. |
| `listen_queue_size` | int |  | Backlog passed to `listen()` for the listen socket. |
| `torrent_connect_boost` | int |  | Peers connected immediately on the first tracker response (<= 255). |
| `alert_queue_size` | int | 4096 | Max alerts queued internally before new alerts are dropped. |
| `max_metadata_size` | int |  | Max bytes accepted by the metadata (magnet) extension. |
| `hashing_threads` | int |  | Disk I/O threads dedicated to piece-hash verification (full checks). |
| `checking_mem_usage` | int |  | Outstanding 16 KiB blocks while checking torrents. |
| `predictive_piece_announce` | int |  | Milliseconds in advance to announce pieces before completion (0 = off). |
| `aio_threads` | int |  | Number of aio (disk) I/O threads. |
| `tracker_backoff` | int |  | Aggressiveness of tracker retry back-off (the `x` in the back-off formula). |
| `share_ratio_limit` | int |  | Share-ratio (up/down) percentage at which a seed is considered done. |
| `seed_time_ratio_limit` | int |  | Seed-time-ratio (seed/leech seconds) percentage at which a seed is considered done. |
| `peer_turnover` | int |  | Percentage of peers to disconnect on each turnover interval. |
| `peer_turnover_cutoff` | int |  | Connection-fill percentage above which turnover disconnects kick in. |
| `peer_turnover_interval` | int |  | Seconds between optimistic turnover disconnects. |
| `connect_seed_every_n_download` | int |  | Every n:th connection attempt is given to a finished torrent. |
| `max_http_recv_buffer_size` | int |  | Max bytes for an HTTP response when announcing or fetching a `.torrent`. |
| `max_retry_port_bind` | int |  | Times to retry a failed port bind (incrementing the port). |
| `inactive_down_rate` | int |  | Download-rate threshold (bytes/s) under which a torrent counts as inactive. |
| `inactive_up_rate` | int |  | Upload-rate threshold (bytes/s) under which a torrent counts as inactive. |
| `i2p_port` | int |  | i2p SAM bridge port. |
| `web_seed_name_lookup_retry` | int |  | Seconds before retrying a web-seed name lookup. |
| `close_file_interval` | int | 120 | Seconds between closing the longest-open file (0 = disabled; portable default). |
| `utp_cwnd_reduce_timer` | int |  | Milliseconds to hold the uTP cwnd reduction after packet loss. |
| `resolver_cache_timeout` | int |  | Seconds before a host-name resolver cache entry is considered stale. |
| `send_not_sent_low_watermark` | int |  | Not-sent low watermark for socket send buffers (`TCP_NOTSENT_LOWAT`). |
| `rate_choker_initial_threshold` | int |  | Start threshold for the rate-based choker. |
| `max_concurrent_http_announces` | int |  | Max concurrent HTTP tracker announces. |
| `dht_max_peers_reply` | int |  | Max peers returned in a DHT `get_peers` reply. |
| `dht_search_branching` | int |  | DHT search branching factor (alpha in the Kademlia paper). |
| `dht_max_torrents` | int |  | Upper limit on torrents tracked from the DHT. |
| `dht_max_dht_items` | int |  | Max items the DHT will store. |
| `dht_max_peers` | int |  | Max peers stored per torrent in the DHT. |
| `dht_max_torrent_search_reply` | int |  | Max torrents returned in a DHT torrent-search reply. |
| `dht_block_timeout` | int |  | Seconds a DHT node is banned after exceeding the rate limit. |
| `dht_block_ratelimit` | int |  | Max packets/s a DHT node may send without being banned. |
| `dht_item_lifetime` | int |  | Seconds an (im)mutable DHT item lives (0 = never expires). |
| `dht_sample_infohashes_interval` | int |  | Info-hashes sample recomputation interval, in seconds (0..21600). |
| `dht_max_infohashes_sample_count` | int |  | Max elements in the sampled info-hashes subset. |
| `max_piece_count` | int |  | Max pieces in metadata received via magnet links. |
| `metadata_token_limit` | int |  | Max bencoded tokens parsed when receiving metadata from peers. |
| `disk_write_mode` | int |  | mmap-vs-pwrite disk-write mode (mmap_disk_io only); see `MmapWriteMode`. |
| `mmap_file_size_cutoff` | int |  | Files smaller than this many 16 KiB blocks are not memory-mapped. |
| `i2p_inbound_quantity` | int |  | i2p inbound tunnel quantity [1..16]. |
| `i2p_outbound_quantity` | int |  | i2p outbound tunnel quantity [1..16]. |
| `i2p_inbound_length` | int |  | i2p inbound tunnel hop count [0..7]. |
| `i2p_outbound_length` | int |  | i2p outbound tunnel hop count [0..7]. |
| `announce_port` | int |  | `port` parameter sent to remote trackers (0 = use the listening port). |
| `i2p_inbound_length_variance` | int |  | Variance for i2p inbound tunnel length [-7..7]. |
| `i2p_outbound_length_variance` | int |  | Variance for i2p outbound tunnel length [-7..7]. |
| `natpmp_lease_duration` | int |  | NAT-PMP / PCP port-mapping lease duration in seconds. |
| `send_redundant_have` | bool |  | Send `have` messages even to peers that already have the piece. |
| `use_dht_as_fallback` | bool |  | Use the DHT only as a fallback when all trackers fail. |
| `upnp_ignore_nonrouters` | bool |  | Ignore UPnP responses from devices not on our subnet. |
| `use_parole_mode` | bool |  | Restrict peers that fail hash checks to whole-piece downloads (parole). |
| `auto_manage_prefer_seeds` | bool |  | Prefer seeding torrents when assigning active slots. |
| `dont_count_slow_torrents` | bool | false | Exempt torrents with no payload transfer from the active-seeds/downloads limits. |
| `close_redundant_connections` | bool | false | Close connections where neither end has anything to gain. |
| `prioritize_partial_pieces` | bool |  | Pick partial pieces before rarer pieces. |
| `rate_limit_ip_overhead` | bool | false | Drain estimated TCP/IP overhead from the rate limiters. |
| `announce_to_all_trackers` | bool |  | Announce to all trackers in a tier in parallel. |
| `announce_to_all_tiers` | bool | true | Announce to one tracker from every tier (uTorrent behaviour). |
| `prefer_udp_trackers` | bool | false | Try UDP trackers before HTTP trackers for the same host. |
| `disable_hash_checks` | bool |  | Assume all downloaded data is correct (testing only). |
| `allow_i2p_mixed` | bool |  | Allow i2p torrents to also use non-anonymous peer sources. |
| `no_atime_storage` | bool | false | Pass `O_NOATIME` when opening files (Linux). |
| `incoming_starts_queued_torrents` | bool |  | Start an auto-managed, paused torrent on an incoming connection. |
| `report_true_downloaded` | bool | true | Include redundant bytes in the `downloaded` figure reported to trackers. |
| `no_recheck_incomplete_resume` | bool |  | Skip full file checks when resume data is incomplete/missing. |
| `report_web_seed_downloads` | bool |  | Report web-seed downloads to the tracker and in stats. |
| `seeding_outgoing_connections` | bool |  | Have seeding/finished torrents make outgoing connections. |
| `no_connect_privileged_ports` | bool |  | Refuse to connect to peers on privileged ports (< 1024). |
| `smooth_connects` | bool | false | Spread connection attempts over time when near the connection limit. |
| `always_send_user_agent` | bool | true | Send the user-agent on every web-seed request, not just the first. |
| `apply_ip_filter_to_trackers` | bool | false | Apply the IP filter to trackers as well as peers. |
| `ban_web_seeds` | bool |  | Ban web seeds that send bad data. |
| `support_share_mode` | bool | false | Advertise share-mode support to peers. |
| `report_redundant_bytes` | bool | false | Send the number of redundant bytes to the tracker. |
| `listen_system_port_fallback` | bool | false | Fall back to an OS-chosen listen port (bind to 0) on failure. |
| `announce_crypto_support` | bool | false | Include `&supportcrypt=1` in HTTP tracker announces. |
| `auto_sequential` | bool | false | Download high-availability torrents sequentially. |
| `enable_ip_notifier` | bool | false | Run the internal IP-route-change notifier. |
| `dht_restrict_search_ips` | bool |  | Prevent DHT searches from adding very-close-CIDR IPs. |
| `dht_aggressive_lookups` | bool |  | Keep `branch_factor` outstanding requests to the closest nodes. |
| `dht_privacy_lookups` | bool |  | Perform privacy-preserving (more expensive) DHT lookups. |
| `dht_ignore_dark_internet` | bool | false | Ignore DHT traffic from parts of the internet we wouldn't expect. |
| `piece_extent_affinity` | bool |  | Create an affinity for downloading 4 MiB extents of adjacent pieces. |
| `validate_https_trackers` | bool |  | Validate HTTPS tracker/web-seed certificates against the system store. |
| `enable_set_file_valid_data` | bool |  | Use `SetFileValidData()` to pre-allocate disk space (Windows, admin only). |
| `socks5_udp_send_local_ep` | bool |  | Include the local endpoint in the SOCKS5 `UDP ASSOCIATE` command. |
| `proxy_send_host_in_connect` | bool | true | Send the target hostname in the HTTP-proxy `CONNECT` command. |
| `disk_disable_copy_on_write` | bool |  | Set the no-copy-on-write flag (`FS_NOCOW_FL`) on downloaded files (Linux). |
| `allow_multiple_connections_per_pid` | bool |  | Accept multiple connections from the same peer-id. |
<!-- settings.py ends here -->
