package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.session.blockingCalls
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.EncPolicy
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** A v1 torrent over [data] with everything that says where to find it. */
fun testTorrent(
    data: ByteArray,
    trackers: List<List<String>> = emptyList(),
    webSeeds: List<String> = emptyList(),
    private: Boolean = false,
    files: List<Entry>? = null,
    pieceLength: Int = 32 * 1024,
    name: String = "t.bin",
): TorrentInfo {
    val hashes = (data.indices step pieceLength).map { Hasher.hash(data, it, minOf(pieceLength, data.size - it)).toByteArray() }
    val info = Entry.dict().apply {
        if (files == null) this["length"] = Entry.of(data.size.toLong())
        else this["files"] = Entry.list().apply { items.addAll(files) }
        this["name"] = Entry.of(name)
        this["piece length"] = Entry.of(pieceLength.toLong())
        this["pieces"] = Entry.of(hashes.fold(ByteArray(0)) { all, one -> all + one })
        if (private) this["private"] = Entry.of(1L)
    }
    return TorrentInfo.parse(Bencode.encode(Entry.dict().apply {
        if (trackers.isNotEmpty()) {
            this["announce"] = Entry.of(trackers[0][0])
            this["announce-list"] = Entry.list().apply {
                for (tier in trackers) items.add(Entry.list().apply { for (url in tier) items.add(Entry.of(url)) })
            }
        }
        this["info"] = info
        if (webSeeds.isNotEmpty()) this["url-list"] = Entry.list().apply { for (url in webSeeds) items.add(Entry.of(url)) }
    }))
}

/** Settings for a test whose whole network is on loopback. */
fun localSettings(change: SettingsPack.() -> Unit = {}): SettingsPack = SettingsPack().apply {
    setBool(BoolSetting.SSRF_MITIGATION, false)
    setInt(IntSetting.OUT_ENC_POLICY, EncPolicy.PE_DISABLED)
    setBool(BoolSetting.ENABLE_UPNP, false) // it would ask the network that this runs in
    setBool(BoolSetting.ENABLE_LSD, false) // this one too
    change()
}

/** Run [block] with a scope that is empty again afterwards. */
fun engineTest(block: suspend (CoroutineScope) -> Unit) = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + blockingCalls)
    try {
        withTimeout(60_000) { block(scope) }
    } finally {
        scope.coroutineContext.job.cancelAndJoin()
    }
}

suspend fun until(what: String, timeoutMs: Long = 15_000, done: suspend () -> Boolean) {
    val start = TimeSource.Monotonic.markNow()
    while (!done()) {
        check(start.elapsedNow() < timeoutMs.milliseconds) { "still waiting for: $what" }
        delay(10)
    }
}

/** Wait until an alert of type [T] that [matches] is among those of this engine. */
suspend inline fun <reified T : Alert> KiteTorrentEngine.awaitAlert(crossinline matches: (T) -> Boolean = { true }): T {
    var found: T? = null
    until("a ${T::class.simpleName}") {
        found = popAlerts().filterIsInstance<T>().firstOrNull { matches(it) }
        found != null
    }
    return found!!
}

/** Whether all of 127.x.x.x is this machine, as on Linux. macOS has only 127.0.0.1, so a test that needs more does nothing there. */
fun hasManyLoopbacks(): Boolean = runCatching { ServerSocket(0, 1, InetAddress.getByName("127.2.0.1")).close() }.isSuccess
    .also { if (!it) println("skipped: this system has no other loopback address than 127.0.0.1") }
