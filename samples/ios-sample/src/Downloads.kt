package io.github.yuroyami.kitetorrent.sample

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.TorrentSession
import io.github.yuroyami.kitetorrent.session.engine.TorrentState
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask

/** What the screen shows of a torrent. */
public class Download(public val name: String, public val percent: Int, public val state: TorrentState)

/**
 * All that Swift calls. iOS closes the sockets of an app that is not on the screen, so there is an engine only
 * between [start] and [stop].
 */
public class Downloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val changing = Mutex()
    private var engine: KiteTorrentEngine? = null

    // Asked for each time, because the container of an app has another path after an update.
    private val files = "${folder(NSDocumentDirectory)}/downloads"
    private val saved = Path("${folder(NSApplicationSupportDirectory)}/resume")
    private val dhtState = Path(saved, "dht")

    /** Go on with everything that was there before. */
    @Throws(Exception::class)
    public suspend fun start(): Unit = changing.withLock {
        if (engine != null) return@withLock
        withContext(Dispatchers.IO) { makeFolder() }
        // UPnP needs an entitlement from Apple that this app does not have.
        val settings = SettingsPack().apply { setBool(BoolSetting.ENABLE_UPNP, false) }
        val new = KiteTorrentEngine(scope, https = HttpsClient.default(), enableDht = true, enableUtp = true, settings = settings)
        try {
            new.start()
        } catch (e: Exception) { // another app may have the port
            new.close()
            throw e
        }
        engine = new
        // The nodes of the last time, and somebody to begin with if there was none.
        attempt("restore the DHT") { readFile(dhtState)?.let { new.restoreDhtState(it) } }
        scope.launch { attempt("join the DHT") { new.bootstrapDht(ROUTERS) } }
        // Each on its own: addTorrent returns after the first announce, which takes a minute if the tracker is gone.
        for (file in resumeFiles()) scope.launch { restore(new, file) }
    }

    /** Save what there is and close the engine. The app has about half a minute for this. */
    public suspend fun stop(): Unit = changing.withLock {
        val old = engine ?: return@withLock
        engine = null
        for (session in old.torrents()) attempt("save ${session.torrent.name}") { save(session) }
        val state = old.close()
        if (state != null) attempt("save the DHT") { writeFile(dhtState, state) }
    }

    @Throws(Exception::class)
    public suspend fun add(link: String) {
        val engine = checkNotNull(engine) { "the app is not on the screen" }
        val session = engine.addMagnet(MagnetUri.parseMagnetUri(link), diskFactory = { FileDiskIo(it.storage, files) })
        save(session)
    }

    public suspend fun list(): List<Download> =
        engine?.torrents().orEmpty().map { Download(it.torrent.name, (it.progress() * 100).toInt(), it.state) }

    private suspend fun restore(engine: KiteTorrentEngine, file: Path) = attempt("go on with ${file.name}") {
        val resume = readFile(file)?.let(ResumeData::read)
        resume?.torrent?.let { engine.addTorrent(it, FileDiskIo(it.storage, files), resume) }
    }

    private suspend fun save(session: TorrentSession) {
        writeFile(Path(saved, "${session.torrent.infoHashHex()}.resume"), ResumeData.write(session.saveResumeData()))
    }

    private suspend fun writeFile(file: Path, data: ByteArray) = withContext(Dispatchers.IO) {
        SystemFileSystem.createDirectories(saved)
        val new = Path("$file.new")
        SystemFileSystem.sink(new).buffered().use { it.write(data) }
        SystemFileSystem.atomicMove(new, file)
    }

    private suspend fun readFile(file: Path): ByteArray? = withContext(Dispatchers.IO) {
        if (SystemFileSystem.exists(file)) SystemFileSystem.source(file).buffered().use { it.readByteArray() } else null
    }

    private suspend fun resumeFiles(): List<Path> = withContext(Dispatchers.IO) {
        if (SystemFileSystem.exists(saved)) SystemFileSystem.list(saved).filter { it.name.endsWith(".resume") } else emptyList()
    }

    private suspend fun attempt(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            println("cannot $what: $e")
        }
    }

    private fun folder(which: NSSearchPathDirectory) = NSSearchPathForDirectoriesInDomains(which, NSUserDomainMask, true).first() as String

    /** Everybody can fetch the files again, so they do not have to fill the backup of the phone. */
    @OptIn(ExperimentalForeignApi::class)
    private fun makeFolder() {
        SystemFileSystem.createDirectories(Path(files))
        NSURL.fileURLWithPath(files).setResourceValue(true, NSURLIsExcludedFromBackupKey, null)
    }

    private companion object {
        val ROUTERS = listOf(HostPort("router.bittorrent.com", 6881), HostPort("dht.libtorrent.org", 25401))
    }
}
