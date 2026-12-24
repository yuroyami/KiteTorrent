package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.CallbackErrorAlert
import io.github.yuroyami.kitetorrent.alert.PieceFinishedAlert
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** What the application does in its callbacks is its own business, and does not disturb ours. */
class CallbackTest {
    private val data = ScriptedPeer.data(4 * ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(data)

    private suspend fun download(session: TorrentSession) = ScriptedPeer.seed(session, done = { session.isSeeding() }) {
        val at = it.piece * ScriptedPeer.PIECE + it.begin
        data.copyOfRange(at, at + it.length)
    }

    @Test
    fun aCallbackThatThrowsIsReportedAndTheDownloadGoesOn() = runBlocking {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            val alerts = ArrayList<Alert>()
            session.onAlert = { alerts += it }
            session.onPieceVerified = { error("the user interface is gone") }
            session.onStateChanged = { error("this one too") }
            session.onNeedSaveResume = { throw IllegalArgumentException() }
            download(session)
            assertTrue(session.isSeeding())
            assertEquals(TorrentState.SEEDING, session.state)
            val errors = alerts.filterIsInstance<CallbackErrorAlert>()
            assertEquals(4, errors.count { it.callback == "onPieceVerified" })
            assertEquals("the user interface is gone", errors.first { it.callback == "onPieceVerified" }.errorMessage)
            assertTrue(errors.any { it.callback == "onStateChanged" } && errors.any { it.callback == "onNeedSaveResume" })
        }
    }

    @Test
    fun aSinkThatThrowsLosesOnlyItsOwnAlerts() = runBlocking {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            session.onAlert = { error("no") }
            download(session)
            assertTrue(session.isSeeding())
        }
    }

    @Test
    fun aCallbackSeesWhatItIsToldAbout() = runBlocking {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage)) { session ->
            val order = ArrayList<String>()
            session.onAlert = { if (it is PieceFinishedAlert) order += "alert ${it.pieceIndex}" }
            session.onPieceVerified = {
                order += "callback $it"
                assertTrue(session.have[it])
            }
            download(session)
            // each piece in one go, and the alert before the callback
            assertEquals(order.filter { "alert" in it }.flatMap { listOf(it, it.replace("alert", "callback")) }, order)
            assertEquals(8, order.size)
        }
    }
}
