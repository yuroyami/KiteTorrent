package io.github.yuroyami.kitetorrent.sample

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.TorrentSession
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** The engine of the app. It lives as long as the process, not as long as a screen. */
class Downloads private constructor(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Nobody but the app gets at it, it needs no permission, and it goes with the app. */
    private val files = File(context.filesDir, "downloads").path
    private val saved = File(context.filesDir, "resume").apply { mkdirs() }

    private val dhtState = File(context.filesDir, "dht")

    private val saving = Mutex()
    private var starting: Deferred<KiteTorrentEngine>? = null

    /** The engine with everything that an earlier run has saved. A screen that goes does not stop it from starting. */
    private suspend fun engine(): KiteTorrentEngine =
        synchronized(this) { starting?.takeUnless { it.isCancelled } ?: scope.async { start() }.also { starting = it } }.await()

    private suspend fun start(): KiteTorrentEngine {
        val engine = KiteTorrentEngine(scope, https = HttpsClient.default(), enableDht = true, enableUtp = true)
        try {
            engine.start()
        } catch (e: Exception) { // another app may have the port
            engine.close()
            throw e
        }
        // The nodes of the last time, and somebody to begin with if there was none.
        if (dhtState.exists()) engine.restoreDhtState(dhtState.readBytes())
        scope.launch { engine.bootstrapDht(ROUTERS) }
        // Each on its own: addTorrent returns after the first announce, which takes a minute if the tracker is gone.
        for (file in saved.listFiles { f -> f.extension == "" }.orEmpty()) scope.launch { restore(engine, file) }
        return engine
    }

    private suspend fun restore(engine: KiteTorrentEngine, file: File) {
        try {
            val resume = ResumeData.read(file.readBytes())
            val torrent = resume.torrent ?: return
            val folder = File(saved, "${file.name}.folder").takeIf(File::exists)?.let { f -> Uri.parse(f.readText()) }
            engine.addTorrent(torrent, diskFor(torrent, folder), resume)
        } catch (e: Exception) {
            Log.w("Downloads", "cannot go on with ${file.name}", e)
        }
    }

    suspend fun torrents(): List<TorrentSession> = engine().torrents()

    private fun diskFor(torrent: TorrentInfo, folder: Uri?) =
        if (folder == null) FileDiskIo(torrent.storage, files) else Folder(context.contentResolver, folder).diskFor(torrent)

    /** @param folder one that the user has picked, or null for the storage of the app. */
    suspend fun add(link: String, folder: Uri?): TorrentSession {
        val session = engine().addMagnet(MagnetUri.parseMagnetUri(link), diskFactory = {
            // Before it begins, because saveAll may save it before addMagnet returns.
            val picked = File(saved, "${it.infoHashHex()}.folder")
            if (folder != null) picked.writeText("$folder") else picked.delete() // one from before may not be there any more
            diskFor(it, folder)
        })
        save(session)
        return session
    }

    /** Android ends the process without a word, so this is for every time that the app goes out of sight. */
    suspend fun saveAll() {
        val started = synchronized(this) { starting }?.takeIf { it.isCompleted && !it.isCancelled } ?: return
        started.await().torrents().forEach { save(it) }
        started.await().saveDhtState()?.let { state -> saving.withLock { write(dhtState, state) } }
    }

    /** One at a time, because each is written next to the old one first. */
    private suspend fun save(session: TorrentSession) = saving.withLock {
        write(File(saved, name(session)), ResumeData.write(session.saveResumeData(files)))
    }

    private fun write(file: File, data: ByteArray) {
        val new = File("$file.new")
        new.writeBytes(data)
        if (!new.renameTo(file)) Log.w("Downloads", "cannot save ${file.name}")
    }

    private fun name(session: TorrentSession) = session.torrent.infoHashHex()

    companion object {
        private val ROUTERS = listOf(HostPort("router.bittorrent.com", 6881), HostPort("dht.libtorrent.org", 25401))

        @SuppressLint("StaticFieldLeak") // it has the context of the app, which lives as long as this
        @Volatile
        private var one: Downloads? = null
        fun of(context: Context): Downloads = one ?: synchronized(this) { one ?: Downloads(context.applicationContext).also { one = it } }
    }
}
