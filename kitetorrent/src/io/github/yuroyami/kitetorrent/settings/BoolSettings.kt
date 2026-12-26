// Derived from libtorrent 2.0.12: include/libtorrent/settings_pack.hpp, src/settings_pack.cpp
// Copyright (c) 2014-2022, Arvid Norberg
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016-2018, Alden Torres
// Copyright (c) 2017, Andrei Kurushin
// Copyright (c) 2017, Steven Siloti
// Copyright (c) 2018, TheOriginalWinCat
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2022, Kevin Bracey
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.settings

import io.github.yuroyami.kitetorrent.frozen

/**
 * The boolean-typed session settings, the port of `settings_pack::bool_types`
 * (`settings_pack.hpp`) together with the `bool_settings` default-value table from
 * `settings_pack.cpp`.
 *
 * Each constant is a full 16-bit setting key (`bool_type_base | index`). The index
 * positions are kept byte-identical to libtorrent, **including every deprecated
 * slot** (e.g. the old disk-cache flags), because the C++ enum is positional and the
 * defaults table is indexed by that same position. Deprecated slots are not given a
 * named constant here, but they still occupy their index in
 * [BoolSettingDefaults.NAMES] / [BoolSettingDefaults.DEFAULTS].
 */
public object BoolSetting {
    private const val B = SettingType.BOOL_TYPE_BASE

    /**
     * Accept any number of peers with the same address in a torrent (not recommended). Otherwise the engine
     * allows three, because a few people often share an address. An IPv6 address counts as its /64 network.
     */
    public const val ALLOW_MULTIPLE_CONNECTIONS_PER_IP: Int = B + 0

    /** Not used by the engine. Send `have` messages even to peers that already have the piece. */
    public const val SEND_REDUNDANT_HAVE: Int = B + 2

    /** Not used by the engine. Use the DHT only as a fallback when all trackers fail. */
    public const val USE_DHT_AS_FALLBACK: Int = B + 4

    /** Not used by the engine. Ignore UPnP responses from devices not on our subnet. */
    public const val UPNP_IGNORE_NONROUTERS: Int = B + 5

    /** Not used by the engine. Restrict peers that fail hash checks to whole-piece downloads (parole). */
    public const val USE_PAROLE_MODE: Int = B + 6

    /** Not used by the engine. Prefer seeding torrents when assigning active slots. */
    public const val AUTO_MANAGE_PREFER_SEEDS: Int = B + 12

    /** Not used by the engine. Exempt torrents with no payload transfer from the active-seeds/downloads limits. */
    public const val DONT_COUNT_SLOW_TORRENTS: Int = B + 13

    /** Not used by the engine. Close connections where neither end has anything to gain. */
    public const val CLOSE_REDUNDANT_CONNECTIONS: Int = B + 14

    /** Not used by the engine. Pick partial pieces before rarer pieces. */
    public const val PRIORITIZE_PARTIAL_PIECES: Int = B + 15

    /** Not used by the engine. Drain estimated TCP/IP overhead from the rate limiters. */
    public const val RATE_LIMIT_IP_OVERHEAD: Int = B + 16

    /** Not used by the engine. Announce to all trackers in a tier in parallel. */
    public const val ANNOUNCE_TO_ALL_TRACKERS: Int = B + 17

    /** Not used by the engine. Announce to one tracker from every tier (uTorrent behaviour). */
    public const val ANNOUNCE_TO_ALL_TIERS: Int = B + 18

    /** Not used by the engine. Try UDP trackers before HTTP trackers for the same host. */
    public const val PREFER_UDP_TRACKERS: Int = B + 19

    /** Not used by the engine. Assume all downloaded data is correct (testing only). */
    public const val DISABLE_HASH_CHECKS: Int = B + 22

    /** Not used by the engine. Allow i2p torrents to also use non-anonymous peer sources. */
    public const val ALLOW_I2P_MIXED: Int = B + 23

    /** Not used by the engine. Pass `O_NOATIME` when opening files (Linux). */
    public const val NO_ATIME_STORAGE: Int = B + 27

    /** Not used by the engine. Start an auto-managed, paused torrent on an incoming connection. */
    public const val INCOMING_STARTS_QUEUED_TORRENTS: Int = B + 28

    /** Not used by the engine. Include redundant bytes in the `downloaded` figure reported to trackers. */
    public const val REPORT_TRUE_DOWNLOADED: Int = B + 29

    /** Only request a block twice once every remaining piece has a request. */
    public const val STRICT_END_GAME_MODE: Int = B + 30

    /** Call peers over uTP. The engine also has to be made with `enableUtp = true`. */
    public const val ENABLE_OUTGOING_UTP: Int = B + 32

    /** Take calls over uTP. The engine also has to be made with `enableUtp = true`. */
    public const val ENABLE_INCOMING_UTP: Int = B + 33

    /** Call peers over TCP. */
    public const val ENABLE_OUTGOING_TCP: Int = B + 34

    /** Take calls over TCP. */
    public const val ENABLE_INCOMING_TCP: Int = B + 35

    /** Not used by the engine. Skip full file checks when resume data is incomplete/missing. */
    public const val NO_RECHECK_INCOMPLETE_RESUME: Int = B + 37

    /**
     * Hide who you are. Everything has to go through a proxy, nobody can connect to us, and trackers, web
     * seeds and peers are not told what client this is.
     */
    public const val ANONYMOUS_MODE: Int = B + 38

    /** Not used by the engine. Report web-seed downloads to the tracker and in stats. */
    public const val REPORT_WEB_SEED_DOWNLOADS: Int = B + 39

    /** Not used by the engine. Have seeding/finished torrents make outgoing connections. */
    public const val SEEDING_OUTGOING_CONNECTIONS: Int = B + 42

    /** Not used by the engine. Refuse to connect to peers on privileged ports (< 1024). */
    public const val NO_CONNECT_PRIVILEGED_PORTS: Int = B + 43

    /** Not used by the engine. Spread connection attempts over time when near the connection limit. */
    public const val SMOOTH_CONNECTS: Int = B + 44

    /** Not used by the engine. Send the user-agent on every web-seed request, not just the first. */
    public const val ALWAYS_SEND_USER_AGENT: Int = B + 45

    /** Not used by the engine. Apply the IP filter to trackers as well as peers. */
    public const val APPLY_IP_FILTER_TO_TRACKERS: Int = B + 46

    /** Not used by the engine. Ban web seeds that send bad data. */
    public const val BAN_WEB_SEEDS: Int = B + 50

    /** Not used by the engine. Advertise share-mode support to peers. */
    public const val SUPPORT_SHARE_MODE: Int = B + 53

    /** Not used by the engine. Send the number of redundant bytes to the tracker. */
    public const val REPORT_REDUNDANT_BYTES: Int = B + 55

    /** Not used by the engine. Fall back to an OS-chosen listen port (bind to 0) on failure. */
    public const val LISTEN_SYSTEM_PORT_FALLBACK: Int = B + 56

    /** Not used by the engine. Include `&supportcrypt=1` in HTTP tracker announces. */
    public const val ANNOUNCE_CRYPTO_SUPPORT: Int = B + 58

    /** Ask the router over UPnP to map our port. */
    public const val ENABLE_UPNP: Int = B + 59

    /**
     * Ask the router over NAT-PMP to map our port. It needs [StringSetting.NATPMP_GATEWAY] or the
     * `gateway` parameter of the engine.
     */
    public const val ENABLE_NATPMP: Int = B + 60

    /** Announce torrents in the local network, and find peers there (BEP 14). Never for private torrents, and not on iOS. */
    public const val ENABLE_LSD: Int = B + 61

    /** Take part in the DHT. The engine also has to be made with `enableDht = true`. */
    public const val ENABLE_DHT: Int = B + 62

    /** Encrypt everything, and not just the handshake, if a peer that calls us lets us choose. */
    public const val PREFER_RC4: Int = B + 63

    /** Leave it to the proxy to look up the names of hosts. */
    public const val PROXY_HOSTNAMES: Int = B + 64

    /** Connect to peers through the proxy. */
    public const val PROXY_PEER_CONNECTIONS: Int = B + 65

    /** Not used by the engine. Download high-availability torrents sequentially. */
    public const val AUTO_SEQUENTIAL: Int = B + 66

    /** Connect to trackers and web seeds through the proxy. */
    public const val PROXY_TRACKER_CONNECTIONS: Int = B + 67

    /** Not used by the engine. Run the internal IP-route-change notifier. */
    public const val ENABLE_IP_NOTIFIER: Int = B + 68

    /** Prefer BEP-42-verified node IDs in the DHT routing table. */
    public const val DHT_PREFER_VERIFIED_NODE_IDS: Int = B + 69

    /** Restrict DHT routing-table entries to one per close-CIDR IP. */
    public const val DHT_RESTRICT_ROUTING_IPS: Int = B + 70

    /** Not used by the engine. Prevent DHT searches from adding very-close-CIDR IPs. */
    public const val DHT_RESTRICT_SEARCH_IPS: Int = B + 71

    /** Make the first DHT buckets larger (128/64/32/16). */
    public const val DHT_EXTENDED_ROUTING_TABLE: Int = B + 72

    /** Not used by the engine. Keep `branch_factor` outstanding requests to the closest nodes. */
    public const val DHT_AGGRESSIVE_LOOKUPS: Int = B + 73

    /** Not used by the engine. Perform privacy-preserving (more expensive) DHT lookups. */
    public const val DHT_PRIVACY_LOOKUPS: Int = B + 74

    /** Reject DHT queries from nodes whose IDs aren't derived from their IP. */
    public const val DHT_ENFORCE_NODE_ID: Int = B + 75

    /** Not used by the engine. Ignore DHT traffic from parts of the internet we wouldn't expect. */
    public const val DHT_IGNORE_DARK_INTERNET: Int = B + 76

    /** Run the DHT in read-only mode (ephemeral/low-power devices). */
    public const val DHT_READ_ONLY: Int = B + 77

    /** Not used by the engine. Create an affinity for downloading 4 MiB extents of adjacent pieces. */
    public const val PIECE_EXTENT_AFFINITY: Int = B + 78

    /** Not used by the engine. Validate HTTPS tracker/web-seed certificates against the system store. */
    public const val VALIDATE_HTTPS_TRACKERS: Int = B + 79

    /**
     * Contact only public addresses for the trackers and web seeds a torrent names, redirects
     * included, and drop peers that others place on this machine, on a link-local address or in
     * a multicast group. Turn it off to use a tracker on your own network.
     */
    public const val SSRF_MITIGATION: Int = B + 80

    /** Allow IDNA (internationalised) hostnames for trackers/web seeds. */
    public const val ALLOW_IDNA: Int = B + 81

    /** Not used by the engine. Use `SetFileValidData()` to pre-allocate disk space (Windows, admin only). */
    public const val ENABLE_SET_FILE_VALID_DATA: Int = B + 82

    /** Not used by the engine. Include the local endpoint in the SOCKS5 `UDP ASSOCIATE` command. */
    public const val SOCKS5_UDP_SEND_LOCAL_EP: Int = B + 83

    /** Not used by the engine. Send the target hostname in the HTTP-proxy `CONNECT` command. */
    public const val PROXY_SEND_HOST_IN_CONNECT: Int = B + 84

    /** Not used by the engine. Set the no-copy-on-write flag (`FS_NOCOW_FL`) on downloaded files (Linux). */
    public const val DISK_DISABLE_COPY_ON_WRITE: Int = B + 85

    /** Not used by the engine. Accept multiple connections from the same peer-id. */
    public const val ALLOW_MULTIPLE_CONNECTIONS_PER_PID: Int = B + 86
}

/**
 * The serialisation names and default values for the boolean settings, indexed by
 * the 14-bit index (`key and SettingType.INDEX_MASK`). Mirrors the `bool_settings`
 * array in `settings_pack.cpp` one-to-one, deprecated slots included.
 */
public object BoolSettingDefaults {
    /**
     * Names used for bencoded serialisation, in index order. Deprecated slots keep an
     * empty name (matching `DEPRECATED_SET` under the default ABI), so they are never
     * looked up by name but still hold their index.
     */
    public val NAMES: List<String> = listOf(
        "allow_multiple_connections_per_ip", // 0
        "",                                  // 1  deprecated ignore_limits_on_local_network
        "send_redundant_have",               // 2
        "",                                  // 3  deprecated lazy_bitfields
        "use_dht_as_fallback",               // 4
        "upnp_ignore_nonrouters",            // 5
        "use_parole_mode",                   // 6
        "",                                  // 7  deprecated use_read_cache
        "",                                  // 8  deprecated use_write_cache
        "",                                  // 9  deprecated dont_flush_write_cache
        "",                                  // 10 deprecated coalesce_reads
        "",                                  // 11 deprecated coalesce_writes
        "auto_manage_prefer_seeds",          // 12
        "dont_count_slow_torrents",          // 13
        "close_redundant_connections",       // 14
        "prioritize_partial_pieces",         // 15
        "rate_limit_ip_overhead",            // 16
        "announce_to_all_trackers",          // 17
        "announce_to_all_tiers",             // 18
        "prefer_udp_trackers",               // 19
        "",                                  // 20 deprecated strict_super_seeding
        "",                                  // 21 deprecated lock_disk_cache
        "disable_hash_checks",               // 22
        "allow_i2p_mixed",                   // 23
        "",                                  // 24 deprecated low_prio_disk
        "",                                  // 25 deprecated volatile_read_cache
        "",                                  // 26 deprecated guided_read_cache
        "no_atime_storage",                  // 27
        "incoming_starts_queued_torrents",   // 28
        "report_true_downloaded",            // 29
        "strict_end_game_mode",              // 30
        "",                                  // 31 deprecated broadcast_lsd
        "enable_outgoing_utp",               // 32
        "enable_incoming_utp",               // 33
        "enable_outgoing_tcp",               // 34
        "enable_incoming_tcp",               // 35
        "",                                  // 36 deprecated ignore_resume_timestamps
        "no_recheck_incomplete_resume",      // 37
        "anonymous_mode",                    // 38
        "report_web_seed_downloads",         // 39
        "",                                  // 40 deprecated rate_limit_utp
        "",                                  // 41 deprecated announce_double_nat
        "seeding_outgoing_connections",      // 42
        "no_connect_privileged_ports",       // 43
        "smooth_connects",                   // 44
        "always_send_user_agent",            // 45
        "apply_ip_filter_to_trackers",       // 46
        "",                                  // 47 deprecated use_disk_read_ahead
        "",                                  // 48 deprecated lock_files
        "",                                  // 49 deprecated contiguous_recv_buffer
        "ban_web_seeds",                     // 50
        "",                                  // 51 deprecated allow_partial_disk_writes
        "",                                  // 52 deprecated force_proxy
        "support_share_mode",                // 53
        "",                                  // 54 deprecated support_merkle_torrents
        "report_redundant_bytes",            // 55
        "listen_system_port_fallback",       // 56
        "",                                  // 57 deprecated use_disk_cache_pool
        "announce_crypto_support",           // 58
        "enable_upnp",                       // 59
        "enable_natpmp",                     // 60
        "enable_lsd",                        // 61
        "enable_dht",                        // 62
        "prefer_rc4",                        // 63
        "proxy_hostnames",                   // 64
        "proxy_peer_connections",            // 65
        "auto_sequential",                   // 66
        "proxy_tracker_connections",         // 67
        "enable_ip_notifier",                // 68
        "dht_prefer_verified_node_ids",      // 69
        "dht_restrict_routing_ips",          // 70
        "dht_restrict_search_ips",           // 71
        "dht_extended_routing_table",        // 72
        "dht_aggressive_lookups",            // 73
        "dht_privacy_lookups",               // 74
        "dht_enforce_node_id",               // 75
        "dht_ignore_dark_internet",          // 76
        "dht_read_only",                     // 77
        "piece_extent_affinity",             // 78
        "validate_https_trackers",           // 79
        "ssrf_mitigation",                   // 80
        "allow_idna",                        // 81
        "enable_set_file_valid_data",        // 82
        "socks5_udp_send_local_ep",          // 83
        "proxy_send_host_in_connect",        // 84
        "disk_disable_copy_on_write",        // 85
        "allow_multiple_connections_per_pid", // 86
    ).frozen()

    /**
     * Default values in index order, matching `bool_settings` in `settings_pack.cpp`.
     * Deprecated slots keep the historical default the C++ table records for them.
     */
    public val DEFAULTS: List<Boolean> = booleanArrayOf(
        false, // 0  allow_multiple_connections_per_ip
        true,  // 1  ignore_limits_on_local_network (deprecated)
        true,  // 2  send_redundant_have
        false, // 3  lazy_bitfields (deprecated)
        false, // 4  use_dht_as_fallback
        false, // 5  upnp_ignore_nonrouters
        true,  // 6  use_parole_mode
        true,  // 7  use_read_cache (deprecated)
        true,  // 8  use_write_cache (deprecated)
        false, // 9  dont_flush_write_cache (deprecated)
        false, // 10 coalesce_reads (deprecated)
        false, // 11 coalesce_writes (deprecated)
        false, // 12 auto_manage_prefer_seeds
        true,  // 13 dont_count_slow_torrents
        true,  // 14 close_redundant_connections
        false, // 15 prioritize_partial_pieces
        true,  // 16 rate_limit_ip_overhead
        false, // 17 announce_to_all_trackers
        false, // 18 announce_to_all_tiers
        true,  // 19 prefer_udp_trackers
        false, // 20 strict_super_seeding (deprecated)
        false, // 21 lock_disk_cache (deprecated)
        false, // 22 disable_hash_checks
        false, // 23 allow_i2p_mixed
        true,  // 24 low_prio_disk (deprecated)
        false, // 25 volatile_read_cache (deprecated)
        false, // 26 guided_read_cache (deprecated)
        true,  // 27 no_atime_storage
        false, // 28 incoming_starts_queued_torrents
        false, // 29 report_true_downloaded
        true,  // 30 strict_end_game_mode
        true,  // 31 broadcast_lsd (deprecated)
        true,  // 32 enable_outgoing_utp
        true,  // 33 enable_incoming_utp
        true,  // 34 enable_outgoing_tcp
        true,  // 35 enable_incoming_tcp
        false, // 36 ignore_resume_timestamps (deprecated)
        false, // 37 no_recheck_incomplete_resume
        false, // 38 anonymous_mode
        true,  // 39 report_web_seed_downloads
        true,  // 40 rate_limit_utp (deprecated)
        false, // 41 announce_double_nat (deprecated)
        true,  // 42 seeding_outgoing_connections
        false, // 43 no_connect_privileged_ports
        true,  // 44 smooth_connects
        false, // 45 always_send_user_agent
        true,  // 46 apply_ip_filter_to_trackers
        true,  // 47 use_disk_read_ahead (deprecated)
        false, // 48 lock_files (deprecated)
        true,  // 49 contiguous_recv_buffer (deprecated)
        true,  // 50 ban_web_seeds
        true,  // 51 allow_partial_disk_writes (deprecated)
        false, // 52 force_proxy (deprecated)
        true,  // 53 support_share_mode
        false, // 54 support_merkle_torrents (deprecated)
        true,  // 55 report_redundant_bytes
        true,  // 56 listen_system_port_fallback
        false, // 57 use_disk_cache_pool (deprecated)
        true,  // 58 announce_crypto_support
        true,  // 59 enable_upnp
        true,  // 60 enable_natpmp
        true,  // 61 enable_lsd
        true,  // 62 enable_dht
        false, // 63 prefer_rc4
        true,  // 64 proxy_hostnames
        true,  // 65 proxy_peer_connections
        true,  // 66 auto_sequential
        true,  // 67 proxy_tracker_connections
        true,  // 68 enable_ip_notifier
        true,  // 69 dht_prefer_verified_node_ids
        true,  // 70 dht_restrict_routing_ips
        true,  // 71 dht_restrict_search_ips
        true,  // 72 dht_extended_routing_table
        true,  // 73 dht_aggressive_lookups
        false, // 74 dht_privacy_lookups
        false, // 75 dht_enforce_node_id
        true,  // 76 dht_ignore_dark_internet
        false, // 77 dht_read_only
        false, // 78 piece_extent_affinity
        true,  // 79 validate_https_trackers
        true,  // 80 ssrf_mitigation
        false, // 81 allow_idna
        false, // 82 enable_set_file_valid_data
        false, // 83 socks5_udp_send_local_ep
        false, // 84 proxy_send_host_in_connect
        false, // 85 disk_disable_copy_on_write
        false, // 86 allow_multiple_connections_per_pid
    ).asList().frozen()

    /** Number of bool settings (= libtorrent's `num_bool_settings`). */
    public val COUNT: Int get() = DEFAULTS.size
}
