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

import io.github.yuroyami.kitetorrent.Version
import io.github.yuroyami.kitetorrent.frozen

/**
 * The string-typed session settings: port of `settings_pack::string_types`
 * (`settings_pack.hpp`) together with the `str_settings` default-value table from
 * `settings_pack.cpp`.
 *
 * Each constant is a full 16-bit setting key (`string_type_base | index`), so it can
 * be passed straight to [SettingsPack.getString] / [SettingsPack.setString]. The
 * index positions are kept byte-identical to libtorrent, **including the deprecated
 * `mmap_cache` slot**, so that the serialised names round-trip correctly.
 *
 * Defaults that are a C++ `nullptr` (no default) are represented as `null` in
 * [StringSettingDefaults.DEFAULTS]; libtorrent treats those as the empty string when
 * read.
 */
public object StringSetting {
    private const val B = SettingType.STRING_TYPE_BASE

    /** What trackers and web seeds are told about the client. Nothing in anonymous mode. */
    public const val USER_AGENT: Int = B + 0

    /** Not used by the engine. IP address passed to trackers as `&ip=`. Empty/unset omits the parameter. */
    public const val ANNOUNCE_IP: Int = B + 1

    /** Not used by the engine. Deprecated `mmap_cache` slot (kept to preserve indices). */
    public const val DEPRECATED_MMAP_CACHE: Int = B + 2

    /** Not used by the engine. Client name/version sent to peers in the BT handshake; falls back to [USER_AGENT] if empty. */
    public const val HANDSHAKE_CLIENT_VERSION: Int = B + 3

    /** Not used by the engine. Comma-separated IPs/interface names to bind outgoing TCP peer connections to. */
    public const val OUTGOING_INTERFACES: Int = B + 4

    /**
     * Where to listen for peers, as `address:port`. The engine takes the address of the first one only.
     * The port is the `listenPort` of the engine and not the one in here.
     */
    public const val LISTEN_INTERFACES: Int = B + 5

    /** Name or address of the proxy, see [IntSetting.PROXY_TYPE]. */
    public const val PROXY_HOSTNAME: Int = B + 6

    /** Proxy username. */
    public const val PROXY_USERNAME: Int = B + 7

    /** Proxy password. */
    public const val PROXY_PASSWORD: Int = B + 8

    /** Not used by the engine. i2p SAM bridge hostname (see [IntSetting.I2P_PORT]). */
    public const val I2P_HOSTNAME: Int = B + 9

    /** Not used by the engine. Peer-id fingerprint prefix; if >= 20 bytes it is truncated and used as the whole peer-id. */
    public const val PEER_FINGERPRINT: Int = B + 10

    /** Not used by the engine. Comma-separated host:port DHT bootstrap nodes. */
    public const val DHT_BOOTSTRAP_NODES: Int = B + 11

    /** Address of the router for NAT-PMP. Takes the place of the `gateway` parameter of the engine. */
    public const val NATPMP_GATEWAY: Int = B + 12
}

/**
 * The serialisation names and default values for the string settings, indexed by the
 * 14-bit index (i.e. `key and SettingType.INDEX_MASK`). Mirrors the `str_settings`
 * array in `settings_pack.cpp` one-to-one.
 */
public object StringSettingDefaults {
    /**
     * Names used for bencoded serialisation, in index order. Deprecated entries that
     * libtorrent compiles out keep an empty name (matching `DEPRECATED_SET_STR`).
     */
    public val NAMES: List<String> = listOf(
        "user_agent",
        "announce_ip",
        "", // deprecated mmap_cache
        "handshake_client_version",
        "outgoing_interfaces",
        "listen_interfaces",
        "proxy_hostname",
        "proxy_username",
        "proxy_password",
        "i2p_hostname",
        "peer_fingerprint",
        "dht_bootstrap_nodes",
        "natpmp_gateway",
    ).frozen()

    /**
     * Default values in index order. `null` means "no default" (libtorrent stores a
     * C++ `nullptr` and reports the empty string). [StringSetting.USER_AGENT] embeds
     * the tracked libtorrent version from [Version.LIBTORRENT_VERSION].
     */
    public val DEFAULTS: List<String?> = listOf(
        "libtorrent/" + Version.LIBTORRENT_VERSION, // user_agent
        null,                                        // announce_ip
        null,                                        // deprecated mmap_cache
        null,                                        // handshake_client_version
        "",                                          // outgoing_interfaces
        "0.0.0.0:6881,[::]:6881",                    // listen_interfaces
        "",                                          // proxy_hostname
        "",                                          // proxy_username
        "",                                          // proxy_password
        "",                                          // i2p_hostname
        "-LT20C0-",                                  // peer_fingerprint (libtorrent 2.0, release C)
        "dht.libtorrent.org:25401",                  // dht_bootstrap_nodes
        "",                                          // natpmp_gateway
    ).frozen()

    /** Number of string settings (= libtorrent's `num_string_settings`). */
    public val COUNT: Int get() = NAMES.size
}
