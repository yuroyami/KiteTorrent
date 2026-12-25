package io.github.yuroyami.kitetorrent.consumer

import io.github.yuroyami.kitetorrent.session.engine.EnginePhase
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** What an app does with the engine, with the public API alone. */
class EngineConsumerTest {
    @Test
    fun anEngineStartsAndCloses() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = SettingsPack().apply {
            setBool(BoolSetting.ENABLE_UPNP, false)
            setBool(BoolSetting.ENABLE_NATPMP, false)
        }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = settings)
        engine.start()
        assertEquals(EnginePhase.RUNNING, engine.status().phase)
        engine.close()
        assertEquals(EnginePhase.CLOSED, engine.status().phase)
        scope.cancel()
    }
}
