// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting

/** What a [KiteTorrentEngine] makes of a setting. */
public enum class SettingSupport {
    /** It has an effect at once, or the next time that it matters. */
    LIVE,

    /**
     * It has an effect on torrents that are added after it was set. What comes before a torrent uses the
     * new value at once: the handshake of a peer that calls us, and the search for the metadata of a magnet link.
     */
    NEW_TORRENTS,

    /** It has an effect if it is set before the engine starts. */
    AT_START,

    /** It has no effect. The engine does the same whatever the value is. */
    NONE,
}

/**
 * Says which settings of a [SettingsPack] a [KiteTorrentEngine] knows. The pack has every setting of
 * libtorrent, and the engine does not do all that libtorrent does. The page `docs/settings.md` is made
 * from this file by `.github/scripts/settings.py`, which also checks it.
 */
public object EngineSettings {
    private val live = setOf(
        IntSetting.ALERT_MASK,
        BoolSetting.ANONYMOUS_MODE,
        IntSetting.CONNECTIONS_LIMIT,
        IntSetting.DOWNLOAD_RATE_LIMIT,
        IntSetting.UPLOAD_RATE_LIMIT,
        IntSetting.DHT_UPLOAD_RATE_LIMIT,
        IntSetting.UNCHOKE_SLOTS_LIMIT,
        StringSetting.USER_AGENT,
        IntSetting.NUM_WANT,
        IntSetting.STOP_TRACKER_TIMEOUT,
        IntSetting.IN_ENC_POLICY,
        IntSetting.OUT_ENC_POLICY,
        IntSetting.ALLOWED_ENC_LEVEL,
        BoolSetting.ENABLE_UPNP,
        BoolSetting.ENABLE_NATPMP,
        StringSetting.NATPMP_GATEWAY,
        StringSetting.HANDSHAKE_CLIENT_VERSION,
        BoolSetting.PREFER_RC4,
        BoolSetting.ENABLE_INCOMING_TCP,
        BoolSetting.ENABLE_INCOMING_UTP,
        BoolSetting.ENABLE_OUTGOING_TCP,
        BoolSetting.ENABLE_OUTGOING_UTP,
        BoolSetting.SSRF_MITIGATION,
        BoolSetting.ALLOW_IDNA,
        IntSetting.PROXY_TYPE,
        StringSetting.PROXY_HOSTNAME,
        IntSetting.PROXY_PORT,
        StringSetting.PROXY_USERNAME,
        StringSetting.PROXY_PASSWORD,
        BoolSetting.PROXY_PEER_CONNECTIONS,
        BoolSetting.PROXY_TRACKER_CONNECTIONS,
        BoolSetting.PROXY_HOSTNAMES,
        IntSetting.URLSEED_TIMEOUT,
        IntSetting.URLSEED_WAIT_RETRY,
        IntSetting.URLSEED_MAX_REQUEST_BYTES,
        IntSetting.MAX_WEB_SEED_CONNECTIONS,
        IntSetting.UPNP_LEASE_DURATION,
    )

    private val newTorrents = setOf(
        IntSetting.URLSEED_PIPELINE_SIZE,
        IntSetting.HANDSHAKE_TIMEOUT,
        IntSetting.PEER_CONNECT_TIMEOUT,
        IntSetting.PEER_TIMEOUT,
        IntSetting.PIECE_TIMEOUT,
        IntSetting.REQUEST_TIMEOUT,
        IntSetting.REQUEST_QUEUE_TIME,
        IntSetting.MAX_OUT_REQUEST_QUEUE,
        IntSetting.MAX_ALLOWED_IN_REQUEST_QUEUE,
        IntSetting.MAX_SUGGEST_PIECES,
        IntSetting.MAX_FAILCOUNT,
        IntSetting.MIN_RECONNECT_TIME,
        IntSetting.INITIAL_PICKER_THRESHOLD,
        BoolSetting.STRICT_END_GAME_MODE,
        BoolSetting.ALLOW_MULTIPLE_CONNECTIONS_PER_IP,
        IntSetting.INACTIVITY_TIMEOUT,
        IntSetting.UNCHOKE_INTERVAL,
        IntSetting.OPTIMISTIC_UNCHOKE_INTERVAL,
    )

    private val atStart = setOf(
        StringSetting.LISTEN_INTERFACES,
        BoolSetting.ENABLE_DHT,
        BoolSetting.DHT_ENFORCE_NODE_ID,
        BoolSetting.DHT_PREFER_VERIFIED_NODE_IDS,
        BoolSetting.DHT_RESTRICT_ROUTING_IPS,
        BoolSetting.DHT_EXTENDED_ROUTING_TABLE,
        BoolSetting.DHT_READ_ONLY,
        IntSetting.DHT_MAX_FAIL_COUNT,
    )

    /** Settings without an effect where the engine does not do what the default says, and what it does. */
    private val instead = mapOf(
        IntSetting.ALERT_QUEUE_SIZE to 4096,
        IntSetting.CLOSE_FILE_INTERVAL to 120,
        BoolSetting.ENABLE_LSD to false,
        BoolSetting.APPLY_IP_FILTER_TO_TRACKERS to false,
        BoolSetting.SUPPORT_SHARE_MODE to false,
        BoolSetting.LISTEN_SYSTEM_PORT_FALLBACK to false,
        BoolSetting.ANNOUNCE_CRYPTO_SUPPORT to false,
        BoolSetting.REPORT_REDUNDANT_BYTES to false,
        BoolSetting.PREFER_UDP_TRACKERS to false,
        BoolSetting.AUTO_SEQUENTIAL to false,
        BoolSetting.ENABLE_IP_NOTIFIER to false,
        BoolSetting.RATE_LIMIT_IP_OVERHEAD to false,
        BoolSetting.DONT_COUNT_SLOW_TORRENTS to false,
        BoolSetting.CLOSE_REDUNDANT_CONNECTIONS to false,
        BoolSetting.SMOOTH_CONNECTS to false,
        BoolSetting.DHT_IGNORE_DARK_INTERNET to false,
        BoolSetting.NO_ATIME_STORAGE to false,
        BoolSetting.ALWAYS_SEND_USER_AGENT to true,
        BoolSetting.ANNOUNCE_TO_ALL_TIERS to true,
        BoolSetting.PROXY_SEND_HOST_IN_CONNECT to true,
        BoolSetting.REPORT_TRUE_DOWNLOADED to true,
    )

    /** What becomes of the setting [name], which is a key like those in [IntSetting]. */
    public fun supportOf(name: Int): SettingSupport = when (name) {
        in live -> SettingSupport.LIVE
        in newTorrents -> SettingSupport.NEW_TORRENTS
        in atStart -> SettingSupport.AT_START
        else -> SettingSupport.NONE
    }

    /**
     * The settings in [pack] that ask for something that the engine does not do, in numeric order. One
     * that is set to what happens anyway is not among them, and neither is a number or a text that is the
     * default of libtorrent, although the engine may do something else: nobody chooses the default to get something.
     */
    public fun ignoredIn(pack: SettingsPack): List<Int> = buildList {
        pack.forEach { name, value ->
            if (supportOf(name) == SettingSupport.NONE && value != instead[name] && (value is Boolean && name in instead || value != defaultOf(name))) add(name)
        }
    }

    private val defaults = SettingsPack()

    private fun defaultOf(name: Int): Any = when {
        SettingType.isInt(name) -> defaults.getInt(name)
        SettingType.isBool(name) -> defaults.getBool(name)
        else -> defaults.getString(name)
    }
}
