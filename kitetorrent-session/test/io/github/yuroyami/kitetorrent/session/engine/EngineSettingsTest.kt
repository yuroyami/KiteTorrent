package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.BoolSettingDefaults
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.IntSettingDefaults
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import io.github.yuroyami.kitetorrent.settings.StringSettingDefaults
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EngineSettingsTest {
    /** A warning for whatever a setting without an effect could ask for, except for what happens anyway. */
    @Test
    fun whateverHasNoEffectIsReported() {
        fun ignores(name: Int, value: Any): Boolean {
            val pack = SettingsPack()
            when (value) {
                is Boolean -> pack.setBool(name, value)
                is Int -> pack.setInt(name, value)
                else -> pack.setString(name, value.toString())
            }
            return EngineSettings.ignoredIn(pack).also { assertTrue(it.isEmpty() || it == listOf(name)) }.isNotEmpty()
        }
        val unset = SettingsPack()
        var ignored = 0
        val tables = listOf(SettingType.STRING_TYPE_BASE to StringSettingDefaults.NAMES, SettingType.INT_TYPE_BASE to IntSettingDefaults.NAMES, SettingType.BOOL_TYPE_BASE to BoolSettingDefaults.NAMES)
        for ((base, names) in tables) for ((index, text) in names.withIndex()) {
            val name = base + index
            val isKnown = EngineSettings.supportOf(name) != SettingSupport.NONE
            if (!isKnown) ignored++
            when {
                SettingType.isBool(name) -> assertEquals(if (isKnown) 0 else 1, listOf(true, false).count { ignores(name, it) }, text)
                SettingType.isInt(name) -> {
                    assertFalse(ignores(name, unset.getInt(name)), text)
                    assertEquals(!isKnown, ignores(name, unset.getInt(name) + 1), text)
                    if (name == IntSetting.ALERT_QUEUE_SIZE) assertFalse(ignores(name, KiteTorrentEngine.ALERT_QUEUE_SIZE), "that is what it is")
                }
                else -> {
                    assertFalse(ignores(name, unset.getString(name)), text)
                    assertEquals(!isKnown, ignores(name, "something"), text)
                }
            }
        }
        assertTrue(ignored > 100)
    }

    @Test
    fun theEngineSaysWhatItDoesNotDo(): Unit = runBlocking {
        val engine = KiteTorrentEngine(this, listenPort = 0, settings = SettingsPack().apply {
            setBool(BoolSetting.ENABLE_UPNP, false)
            setBool(BoolSetting.ENABLE_IP_NOTIFIER, true) // the default, but there is none
            setInt(IntSetting.PEER_TIMEOUT, 100)
        })
        assertEquals(listOf(BoolSetting.ENABLE_IP_NOTIFIER), engine.ignoredSettings)
        assertEquals(emptyMap(), engine.failures.value)
        engine.start()
        val failure = engine.failures.value.getValue(Area.SETTINGS)
        assertEquals(1, failure.count)
        assertEquals(FailureKind.UNSUPPORTED, failure.last.kind)
        assertTrue("enable_ip_notifier" in failure.last.message)

        val change = SettingsPack().apply {
            setBool(BoolSetting.ENABLE_IP_NOTIFIER, false)
            setString(StringSetting.I2P_HOSTNAME, "127.0.0.1")
            setString(StringSetting.USER_AGENT, "me")
            setInt(IntSetting.ACTIVE_LIMIT, 7)
        }
        assertEquals(listOf(StringSetting.I2P_HOSTNAME, IntSetting.ACTIVE_LIMIT), engine.applySettings(change))
        assertEquals(listOf(StringSetting.I2P_HOSTNAME, IntSetting.ACTIVE_LIMIT), engine.ignoredSettings)
        // This one is not just ignored, because it would leave the user without the protection of a proxy.
        val i2p = SettingsPack().apply { setInt(IntSetting.PROXY_TYPE, ProxyType.I2P_PROXY); setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1") }
        assertFailsWith<IllegalArgumentException> { engine.applySettings(i2p) }
        engine.close()
    }
}
