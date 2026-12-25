package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.alert.AlertCategory
import io.github.yuroyami.kitetorrent.alert.DhtAnnounceAlert
import io.github.yuroyami.kitetorrent.alert.DhtBootstrapAlert
import io.github.yuroyami.kitetorrent.alert.DhtGetPeersAlert
import io.github.yuroyami.kitetorrent.alert.IncomingConnectionAlert
import io.github.yuroyami.kitetorrent.alert.PeerBlockReason
import io.github.yuroyami.kitetorrent.alert.PeerBlockedAlert
import io.github.yuroyami.kitetorrent.alert.PeerConnectAlert
import io.github.yuroyami.kitetorrent.alert.PeerConnectDirection
import io.github.yuroyami.kitetorrent.alert.PeerDisconnectedAlert
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class AlertLimitTest {
    @Test
    fun itLetsSoManyThroughAtOnceAndThenOneAfterTheOther() {
        val time = TestTimeSource()
        val limit = AlertLimit(3, time)
        fun allowed() = (1..10).count { limit.allow() }
        assertEquals(3, allowed())
        time += 19.seconds
        assertEquals(0, allowed())
        time += 2.seconds
        assertEquals(1, allowed())
        time += 41.seconds
        assertEquals(2, allowed())
        time += 600.seconds
        assertEquals(3, allowed(), "what was not used is not kept")
    }

    @Test
    fun strangersDoNotDrownOutTheRest(): Unit = runBlocking {
        val engine = KiteTorrentEngine(this, settings = SettingsPack().apply { setInt(IntSetting.ALERT_MASK, AlertCategory.all) })
        val hash = Sha1Hash.of(ByteArray(20))
        engine.postAlert(DhtBootstrapAlert())
        repeat(5_000) {
            engine.postAlert(IncomingConnectionAlert("127.0.0.1:1", "TCP"))
            engine.postAlert(PeerBlockedAlert(null, null, "127.0.0.1:1", PeerBlockReason.IP_FILTER))
            engine.postAlert(PeerConnectAlert("t", null, "127.0.0.1:1", direction = PeerConnectDirection.IN, socketType = "TCP"))
            engine.postAlert(PeerDisconnectedAlert("t", null, "127.0.0.1:1", socketType = "TCP", errorMessage = "gone"))
            engine.postAlert(DhtGetPeersAlert(hash))
            engine.postAlert(DhtAnnounceAlert("127.0.0.1", 1, hash))
        }
        val alerts = engine.popAlerts()
        assertTrue(alerts.size in 1_801..2_400, "${alerts.size}") // it goes on a little while this runs
        assertEquals(DhtBootstrapAlert(), alerts.first())
        assertEquals(30_001L, engine.droppedAlerts + alerts.size)
        engine.close()
    }

    /** Whoever collects may be cancelled right after an alert was taken from the queue, and must still get it. */
    @Test
    fun noAlertIsLostWithoutBeingCounted(): Unit = runBlocking {
        val engine = KiteTorrentEngine(this, settings = SettingsPack().apply { setInt(IntSetting.ALERT_MASK, AlertCategory.all) })
        val sending = launch(Dispatchers.Default) {
            repeat(30_000) { engine.postAlert(DhtBootstrapAlert()); if (it % 20 == 0) delay(1) }
        }
        var taken = 0
        while (sending.isActive) {
            val collecting = launch(Dispatchers.Default) { engine.alertFlow.collect { taken++ } }
            delay(1)
            collecting.cancelAndJoin()
        }
        taken += engine.popAlerts().size
        assertEquals(30_000L, taken + engine.droppedAlerts)
        engine.close()
    }
}
