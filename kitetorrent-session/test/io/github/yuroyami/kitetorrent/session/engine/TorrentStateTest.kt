package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.AlertTorrentState
import io.github.yuroyami.kitetorrent.KiteTorrentException
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.session.tracker.TrackerFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TorrentStateTest {
    @Test
    fun everyStateHasOneOnTheOtherSide() {
        val there = mapOf(
            TorrentState.CHECKING to AlertTorrentState.CHECKING_FILES,
            TorrentState.DOWNLOADING to AlertTorrentState.DOWNLOADING,
            TorrentState.FINISHED to AlertTorrentState.FINISHED,
            TorrentState.SEEDING to AlertTorrentState.SEEDING,
            TorrentState.PAUSED to null,
            TorrentState.CLOSED to null,
        )
        assertEquals(there, TorrentState.entries.associateWith { it.toAlertState() })
        val back = mapOf(
            AlertTorrentState.CHECKING_QUEUED to TorrentState.CHECKING,
            AlertTorrentState.CHECKING_FILES to TorrentState.CHECKING,
            AlertTorrentState.DOWNLOADING_METADATA to TorrentState.DOWNLOADING,
            AlertTorrentState.DOWNLOADING to TorrentState.DOWNLOADING,
            AlertTorrentState.FINISHED to TorrentState.FINISHED,
            AlertTorrentState.SEEDING to TorrentState.SEEDING,
            AlertTorrentState.ALLOCATING to TorrentState.CHECKING,
            AlertTorrentState.CHECKING_RESUME_DATA to TorrentState.CHECKING,
        )
        assertEquals(back, AlertTorrentState.entries.associateWith { TorrentState.of(it) })
        for (state in TorrentState.entries) state.toAlertState()?.let { assertEquals(state, TorrentState.of(it)) }
    }

    @Test
    fun oneTypeForAllThatComesFromOutside() {
        assertFailsWith<KiteTorrentException> { Bdecode.decode("x".encodeToByteArray()) }
        assertFailsWith<KiteTorrentException> { throw TrackerFailure("no") }
        assertFailsWith<KiteTorrentException> { throw EngineException(EngineException.Reason.NO_PEERS) }
    }
}
