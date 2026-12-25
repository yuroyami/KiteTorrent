// Derived from libtorrent 2.0.12: include/libtorrent/settings_pack.hpp
// Copyright (c) 2014-2022, Arvid Norberg
// Copyright (c) 2016-2018, Alden Torres
// Copyright (c) 2017, Andrei Kurushin
// Copyright (c) 2017, Steven Siloti
// Copyright (c) 2018, TheOriginalWinCat
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2022, Kevin Bracey
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.settings

/**
 * The bit layout that distinguishes the three categories of session settings:
 * port of the `settings_pack::type_bases` enum in `settings_pack.hpp`.
 *
 * Setting names (indices) are 16-bit. The two most-significant bits encode the
 * value type (string / int / bool); the low 14 bits are the position within that
 * category's table. This is exactly the scheme libtorrent uses for serialising a
 * settings dictionary, so the numeric keys here are byte-compatible with the C++
 * library and with `setting_by_name` / `name_for_setting`.
 *
 * ```
 *  string keys: 0x0000 .. 0x3fff
 *  int    keys: 0x4000 .. 0x7fff
 *  bool   keys: 0x8000 .. 0xbfff
 * ```
 */
public object SettingType {
    public const val STRING_TYPE_BASE: Int = 0x0000
    public const val INT_TYPE_BASE: Int = 0x4000
    public const val BOOL_TYPE_BASE: Int = 0x8000

    /** Mask selecting the two type bits. */
    public const val TYPE_MASK: Int = 0xc000

    /** Mask selecting the 14-bit index within a category. */
    public const val INDEX_MASK: Int = 0x3fff

    /** True if [name] is a string-typed setting key. */
    public fun isString(name: Int): Boolean = (name and TYPE_MASK) == STRING_TYPE_BASE

    /** True if [name] is an int-typed setting key. */
    public fun isInt(name: Int): Boolean = (name and TYPE_MASK) == INT_TYPE_BASE

    /** True if [name] is a bool-typed setting key. */
    public fun isBool(name: Int): Boolean = (name and TYPE_MASK) == BOOL_TYPE_BASE

    /** The position of [name] within its category's table. */
    public fun index(name: Int): Int = name and INDEX_MASK
}

/**
 * Enumerated values for the integer settings that select an algorithm or mode:
 * port of the small `enum`s nested in `settings_pack` (`settings_pack.hpp`). These
 * are plain `Int` constants because the settings store keeps everything as `Int`;
 * the values match libtorrent's enumerators exactly (note the deliberate gaps, e.g.
 * [ChokingAlgorithm.RATE_BASED_CHOKER] is 2, not 1).
 */
public object SuggestMode {
    /** `suggest_mode_t::no_piece_suggestions`: never send suggest messages. */
    public const val NO_PIECE_SUGGESTIONS: Int = 0

    /** `suggest_mode_t::suggest_read_cache`: suggest the most recent read-cache pieces. */
    public const val SUGGEST_READ_CACHE: Int = 1
}

/** Port of `settings_pack::choking_algorithm_t` (for [IntSetting.CHOKING_ALGORITHM]). */
public object ChokingAlgorithm {
    /** Fixed number of unchoke slots, as set by `unchoke_slots_limit`. */
    public const val FIXED_SLOTS_CHOKER: Int = 0

    /** Open unchoke slots based on achieved upload rate. */
    public const val RATE_BASED_CHOKER: Int = 2

    /** Deprecated BitTyrant choker (kept for value fidelity). */
    public const val BITTYRANT_CHOKER: Int = 3
}

/** Port of `settings_pack::seed_choking_algorithm_t` (for [IntSetting.SEED_CHOKING_ALGORITHM]). */
public object SeedChokingAlgorithm {
    /** Round-robin the unchoked peers, distributing upload uniformly. */
    public const val ROUND_ROBIN: Int = 0

    /** Unchoke the peers we can send to fastest. */
    public const val FASTEST_UPLOAD: Int = 1

    /** Prioritise peers that just started or are about to finish. */
    public const val ANTI_LEECH: Int = 2
}

/**
 * Port of `settings_pack::io_buffer_mode_t` (for [IntSetting.DISK_IO_WRITE_MODE] /
 * [IntSetting.DISK_IO_READ_MODE]).
 */
public object IoBufferMode {
    /** OS caches reads and writes normally. */
    public const val ENABLE_OS_CACHE: Int = 0

    /** No-cache mode: don't let file blocks linger in the OS cache. */
    public const val DISABLE_OS_CACHE: Int = 2

    /** Flush pieces to disk as they complete validation. */
    public const val WRITE_THROUGH: Int = 3
}

/** Port of `settings_pack::mmap_write_mode_t` (for [IntSetting.DISK_WRITE_MODE]). */
public object MmapWriteMode {
    /** Always use normal `pwrite`, never mmap. */
    public const val ALWAYS_PWRITE: Int = 0

    /** Prefer memory-mapped writes (at least for large files). */
    public const val ALWAYS_MMAP_WRITE: Int = 1

    /** Decide between pwrite and mmap based on the backing storage. */
    public const val AUTO_MMAP_WRITE: Int = 2
}

/** Port of `settings_pack::bandwidth_mixed_algo_t` (for [IntSetting.MIXED_MODE_ALGORITHM]). */
public object MixedModeAlgorithm {
    /** Disable the mixed-mode bandwidth balancing (favour TCP). */
    public const val PREFER_TCP: Int = 0

    /** Throttle TCP to the same proportion of throughput as there are TCP connections. */
    public const val PEER_PROPORTIONAL: Int = 1
}

/**
 * Port of `settings_pack::enc_policy`: the encryption policy for incoming /
 * outgoing connections ([IntSetting.OUT_ENC_POLICY] / [IntSetting.IN_ENC_POLICY]).
 */
public object EncPolicy {
    /** Only encrypted connections are allowed. */
    public const val PE_FORCED: Int = 0

    /** Encryption preferred, but plaintext connections are accepted/attempted as fallback. */
    public const val PE_ENABLED: Int = 1

    /** Only non-encrypted connections are allowed. */
    public const val PE_DISABLED: Int = 2
}

/** Port of `settings_pack::enc_level` (for [IntSetting.ALLOWED_ENC_LEVEL]). Note: values start at 1. */
public object EncLevel {
    /** Plain-text encryption only. */
    public const val PE_PLAINTEXT: Int = 1

    /** RC4 encryption only. */
    public const val PE_RC4: Int = 2

    /** Allow both plaintext and RC4. */
    public const val PE_BOTH: Int = 3
}

/** Port of `settings_pack::proxy_type_t` (for [IntSetting.PROXY_TYPE]). */
public object ProxyType {
    /** No proxy; all other proxy fields ignored. */
    public const val NONE: Int = 0

    /** SOCKS4 server (requires a username). */
    public const val SOCKS4: Int = 1

    /** SOCKS5 server, no authentication. */
    public const val SOCKS5: Int = 2

    /** SOCKS5 server with username/password authentication. */
    public const val SOCKS5_PW: Int = 3

    /** HTTP proxy, no authorization. */
    public const val HTTP: Int = 4

    /** HTTP proxy requiring username/password authorization. */
    public const val HTTP_PW: Int = 5

    /** Internal i2p SAM-bridge proxy. The engine refuses it, because it has no I2P. */
    public const val I2P_PROXY: Int = 6
}
