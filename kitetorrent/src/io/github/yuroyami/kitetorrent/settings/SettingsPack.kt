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

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update

/**
 * A collection of session-setting overrides. The pure-Kotlin port of libtorrent's
 * `settings_pack` (`settings_pack.hpp` / `settings_pack.cpp`).
 *
 * A [SettingsPack] stores only the settings that have been *explicitly* set on it
 * (mirroring the C++ `m_strings` / `m_ints` / `m_bools` vectors). Reading a setting
 * that has not been overridden falls back to the libtorrent default value for that
 * key (see [StringSettingDefaults], [IntSettingDefaults], [BoolSettingDefaults]).
 *
 * Keys are the 16-bit values from [StringSetting], [IntSetting] and [BoolSetting];
 * the top two bits select the value type (see [SettingType]). Passing a key of the
 * wrong type to a typed accessor is a no-op for setters and returns the type's zero
 * value for getters, matching the defensive behaviour of the C++ accessors.
 *
 * Unlike the C++ version, which keeps its vectors sorted for binary search, this port
 * uses hash maps. The semantics (override-or-default, last-write-wins) are
 * identical, and so is the order in which [forEach] goes through them.
 *
 * ### Ownership
 * The maps are replaced and never changed, so a pack can be read while it is written to: a
 * reader sees each setting as it was before or as it is after. Several can write at the same time
 * too, and nothing that they set is lost.
 */
@OptIn(ExperimentalAtomicApi::class)
public class SettingsPack {

    private val stringsRef = AtomicReference<Map<Int, String>>(emptyMap())
    private val strings: Map<Int, String> get() = stringsRef.load()

    private val intsRef = AtomicReference<Map<Int, Int>>(emptyMap())
    private val ints: Map<Int, Int> get() = intsRef.load()

    private val boolsRef = AtomicReference<Map<Int, Boolean>>(emptyMap())
    private val bools: Map<Int, Boolean> get() = boolsRef.load()

    // ---- string accessors ------------------------------------------------------

    /** Override the string setting [name] (a [StringSetting] key). No-op if [name] isn't a string key. */
    public fun setString(name: Int, value: String) {
        if (!SettingType.isString(name)) return
        stringsRef.update { it + (name to value) }
    }

    /**
     * The current value of string setting [name]: the override if set, otherwise the
     * libtorrent default (which may be the empty string if the default is "no value").
     */
    public fun getString(name: Int): String {
        if (!SettingType.isString(name)) return ""
        strings[name]?.let { return it }
        val idx = SettingType.index(name)
        return if (idx < StringSettingDefaults.DEFAULTS.size)
            (StringSettingDefaults.DEFAULTS[idx] ?: "")
        else ""
    }

    // ---- int accessors ---------------------------------------------------------

    /** Override the int setting [name] (an [IntSetting] key). No-op if [name] isn't an int key. */
    public fun setInt(name: Int, value: Int) {
        if (!SettingType.isInt(name)) return
        intsRef.update { it + (name to value) }
    }

    /** The current value of int setting [name]: the override if set, otherwise the default. */
    public fun getInt(name: Int): Int {
        if (!SettingType.isInt(name)) return 0
        ints[name]?.let { return it }
        val idx = SettingType.index(name)
        return if (idx < IntSettingDefaults.DEFAULTS.size) IntSettingDefaults.DEFAULTS[idx] else 0
    }

    // ---- bool accessors --------------------------------------------------------

    /** Override the bool setting [name] (a [BoolSetting] key). No-op if [name] isn't a bool key. */
    public fun setBool(name: Int, value: Boolean) {
        if (!SettingType.isBool(name)) return
        boolsRef.update { it + (name to value) }
    }

    /** The current value of bool setting [name]: the override if set, otherwise the default. */
    public fun getBool(name: Int): Boolean {
        if (!SettingType.isBool(name)) return false
        bools[name]?.let { return it }
        val idx = SettingType.index(name)
        return if (idx < BoolSettingDefaults.DEFAULTS.size) BoolSettingDefaults.DEFAULTS[idx] else false
    }

    // ---- pack management (port of has_val / clear) -----------------------------

    /** True if [name] has an explicit override in this pack (port of `settings_pack::has_val`). */
    public fun hasVal(name: Int): Boolean = when {
        SettingType.isString(name) -> strings.containsKey(name)
        SettingType.isInt(name) -> ints.containsKey(name)
        SettingType.isBool(name) -> bools.containsKey(name)
        else -> false
    }

    /** Remove all overrides (port of `settings_pack::clear()`). */
    public fun clear() {
        stringsRef.store(emptyMap())
        intsRef.store(emptyMap())
        boolsRef.store(emptyMap())
    }

    /** Remove the override for a single setting [name] (port of `settings_pack::clear(int)`). */
    public fun clear(name: Int) {
        when {
            SettingType.isString(name) -> stringsRef.update { it - name }
            SettingType.isInt(name) -> intsRef.update { it - name }
            SettingType.isBool(name) -> boolsRef.update { it - name }
        }
    }

    /** Total number of overrides currently held. */
    public val size: Int get() = strings.size + ints.size + bools.size

    /**
     * Visit every override in this pack (port of `settings_pack::for_each`). The
     * callback receives the 16-bit key and the value (`String`, `Int` or `Boolean`).
     *
     * The keys come in numeric order, so all strings are first, then the ints, then the bools. The order
     * is the same on every platform, whatever they were set in.
     */
    public fun forEach(action: (name: Int, value: Any) -> Unit) {
        for (values in listOf(strings, ints, bools)) for (name in values.keys.sorted()) action(name, values.getValue(name))
    }

    public companion object {
        /**
         * A [SettingsPack] with every setting set to its libtorrent default value.
         * The port of the free function `default_settings()` in `settings_pack.cpp`.
         *
         * Like the C++ version, string settings whose default is "no value"
         * (`nullptr`) are *not* added to the pack.
         */
        public fun defaults(): SettingsPack {
            val pack = SettingsPack()
            for (i in StringSettingDefaults.DEFAULTS.indices) {
                val d = StringSettingDefaults.DEFAULTS[i] ?: continue
                pack.setString(SettingType.STRING_TYPE_BASE + i, d)
            }
            for (i in IntSettingDefaults.DEFAULTS.indices) {
                pack.setInt(SettingType.INT_TYPE_BASE + i, IntSettingDefaults.DEFAULTS[i])
            }
            for (i in BoolSettingDefaults.DEFAULTS.indices) {
                pack.setBool(SettingType.BOOL_TYPE_BASE + i, BoolSettingDefaults.DEFAULTS[i])
            }
            return pack
        }

        /**
         * Look up the 16-bit setting key for a serialisation [name], or `-1` if the
         * name is unknown. The port of `setting_by_name()` (`settings_pack.cpp`),
         * including the `"peer_tos"` backwards-compatibility alias for `peer_dscp`.
         */
        public fun settingByName(name: String): Int {
            for (k in StringSettingDefaults.NAMES.indices) {
                if (StringSettingDefaults.NAMES[k].isNotEmpty() && StringSettingDefaults.NAMES[k] == name)
                    return SettingType.STRING_TYPE_BASE + k
            }
            for (k in IntSettingDefaults.NAMES.indices) {
                if (IntSettingDefaults.NAMES[k].isNotEmpty() && IntSettingDefaults.NAMES[k] == name)
                    return SettingType.INT_TYPE_BASE + k
            }
            for (k in BoolSettingDefaults.NAMES.indices) {
                if (BoolSettingDefaults.NAMES[k].isNotEmpty() && BoolSettingDefaults.NAMES[k] == name)
                    return SettingType.BOOL_TYPE_BASE + k
            }
            if (name == "peer_tos") return IntSetting.PEER_DSCP
            return -1
        }

        /**
         * The serialisation name for a 16-bit setting key [name], or the empty string
         * if the key is out of range. The port of `name_for_setting()`
         * (`settings_pack.cpp`).
         */
        public fun nameForSetting(name: Int): String {
            val idx = SettingType.index(name)
            return when {
                SettingType.isString(name) ->
                    if (idx < StringSettingDefaults.NAMES.size) StringSettingDefaults.NAMES[idx] else ""
                SettingType.isInt(name) ->
                    if (idx < IntSettingDefaults.NAMES.size) IntSettingDefaults.NAMES[idx] else ""
                SettingType.isBool(name) ->
                    if (idx < BoolSettingDefaults.NAMES.size) BoolSettingDefaults.NAMES[idx] else ""
                else -> ""
            }
        }
    }
}

/**
 * Umbrella re-export of the most commonly used setting keys, so call sites can write
 * `Settings.ENABLE_DHT` instead of remembering which of the three category objects a
 * key lives in. Every value here is identical to the corresponding constant in
 * [StringSetting] / [IntSetting] / [BoolSetting]; this object adds no new settings.
 */
public object Settings {
    // strings
    public const val USER_AGENT: Int = StringSetting.USER_AGENT
    public const val PEER_FINGERPRINT: Int = StringSetting.PEER_FINGERPRINT
    public const val LISTEN_INTERFACES: Int = StringSetting.LISTEN_INTERFACES
    public const val DHT_BOOTSTRAP_NODES: Int = StringSetting.DHT_BOOTSTRAP_NODES
    public const val PROXY_HOSTNAME: Int = StringSetting.PROXY_HOSTNAME

    // ints
    public const val CONNECTIONS_LIMIT: Int = IntSetting.CONNECTIONS_LIMIT
    public const val UNCHOKE_SLOTS_LIMIT: Int = IntSetting.UNCHOKE_SLOTS_LIMIT
    public const val UPLOAD_RATE_LIMIT: Int = IntSetting.UPLOAD_RATE_LIMIT
    public const val DOWNLOAD_RATE_LIMIT: Int = IntSetting.DOWNLOAD_RATE_LIMIT
    public const val PEER_TIMEOUT: Int = IntSetting.PEER_TIMEOUT
    public const val CHOKING_ALGORITHM: Int = IntSetting.CHOKING_ALGORITHM
    public const val SEED_CHOKING_ALGORITHM: Int = IntSetting.SEED_CHOKING_ALGORITHM
    public const val DISK_IO_WRITE_MODE: Int = IntSetting.DISK_IO_WRITE_MODE
    public const val DISK_IO_READ_MODE: Int = IntSetting.DISK_IO_READ_MODE
    public const val DISK_WRITE_MODE: Int = IntSetting.DISK_WRITE_MODE
    public const val MIXED_MODE_ALGORITHM: Int = IntSetting.MIXED_MODE_ALGORITHM
    public const val OUT_ENC_POLICY: Int = IntSetting.OUT_ENC_POLICY
    public const val IN_ENC_POLICY: Int = IntSetting.IN_ENC_POLICY
    public const val ALLOWED_ENC_LEVEL: Int = IntSetting.ALLOWED_ENC_LEVEL
    public const val PROXY_TYPE: Int = IntSetting.PROXY_TYPE
    public const val PROXY_PORT: Int = IntSetting.PROXY_PORT
    public const val I2P_PORT: Int = IntSetting.I2P_PORT
    public const val ALERT_MASK: Int = IntSetting.ALERT_MASK

    // bools
    public const val ENABLE_DHT: Int = BoolSetting.ENABLE_DHT
    public const val ENABLE_LSD: Int = BoolSetting.ENABLE_LSD
    public const val ENABLE_UPNP: Int = BoolSetting.ENABLE_UPNP
    public const val ENABLE_NATPMP: Int = BoolSetting.ENABLE_NATPMP
    public const val ANONYMOUS_MODE: Int = BoolSetting.ANONYMOUS_MODE
}
