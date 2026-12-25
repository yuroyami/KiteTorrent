package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.alert.AlertCategory
import io.github.yuroyami.kitetorrent.alert.DhtAnnounceAlert
import io.github.yuroyami.kitetorrent.alert.DhtBootstrapAlert
import io.github.yuroyami.kitetorrent.alert.DhtGetPeersAlert
import io.github.yuroyami.kitetorrent.alert.IncomingConnectionAlert
import io.github.yuroyami.kitetorrent.alert.PeerBlockReason
import io.github.yuroyami.kitetorrent.alert.PeerBlockedAlert
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.runBlocking

class AlertLimitTest {
    @Test
    fun itLetsSoManyThroughInAMinute() {
        val time = TestTimeSource()
        val limit = AlertLimit(3, time)
        fun allowed() = (1..10).count { limit.allow() }
        assertEquals(3, allowed())
        time += 59.seconds
        assertEquals(0, allowed())
        time += 1.seconds
        assertEquals(3, allowed())
        time += 600.seconds
        assertEquals(3, allowed(), "what was not used is not kept")
    }

    @Test
    fun strangersDoNotDrownOutTheRest() = runBlocking {
        val engine = KiteTorrentEngine(this, settings = SettingsPack().apply { setInt(IntSetting.ALERT_MASK, AlertCategory.all) })
        val hash = Sha1Hash.of(ByteArray(20))
        engine.postAlert(DhtBootstrapAlert())
        repeat(5_000) {
            engine.postAlert(IncomingConnectionAlert("127.0.0.1:1", "TCP"))
            engine.postAlert(PeerBlockedAlert(null, null, "127.0.0.1:1", PeerBlockReason.IP_FILTER))
            engine.postAlert(DhtGetPeersAlert(hash))
            engine.postAlert(DhtAnnounceAlert("127.0.0.1", 1, hash))
        }
        val alerts = engine.popAlerts()
        assertEquals(4_001, alerts.size)
        assertEquals(DhtBootstrapAlert(), alerts.first())
        assertEquals(16_000, engine.droppedAlerts)
        engine.close()
    }
}
