package io.github.yuroyami.kitetorrent.device

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.sample.Downloads
import io.github.yuroyami.kitetorrent.session.disk.DocumentDiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.testTorrent
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Runs in the process of the sample, so it has the permissions and the storage that docs/mobile.md tells apps
 * to use. `device.py` packs it, and starts it once for each part: a process that ends between two of them
 * is what an app has to survive.
 */
class OnDevice : Instrumentation() {
    private lateinit var arguments: Bundle
    private val data = ByteArray(3_000_000) { (it * 31 / 7).toByte() }

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun onStart() {
        super.onStart()
        var failed = 0
        say("Android ${Build.VERSION.RELEASE}, API level ${Build.VERSION.SDK_INT}, ${Build.SUPPORTED_ABIS.first()}")
        when (val part = arguments.getString("part")) {
            "tests" -> failed = tests()
            "begin" -> failed = one("aDownloadBegins", ::begin)
            "goOn" -> failed = one("itGoesOnAfterTheProcessHasEnded", ::goOn) + one("documentsAreWrittenAndFoundAgain", ::documents)
            else -> error("no part $part")
        }
        finish(if (failed == 0) Activity.RESULT_OK else 1, Bundle())
    }

    private fun say(line: String) = sendStatus(0, Bundle().apply { putString("said", line) })

    private fun one(name: String, test: () -> Unit): Int {
        say("Started $SAMPLE")
        return try {
            test()
            say("Passed $name")
            0
        } catch (e: Throwable) {
            say("Failed $name")
            say(e.stackTraceToString())
            1
        } finally {
            say("Completed $SAMPLE")
        }
    }

    // --- the sample -----------------------------------------------------------------------

    private val torrent = testTorrent(data)
    private val file = lazy { File(targetContext.filesDir, "downloads/${torrent.name}") }

    /** Somebody who has all of it. */
    private suspend fun seeder(scope: CoroutineScope, uploadLimit: Int): KiteTorrentEngine {
        val settings = SettingsPack().apply { setInt(IntSetting.UPLOAD_RATE_LIMIT, uploadLimit) }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = settings)
        engine.start()
        val disk = InMemoryDiskIo(torrent.storage)
        for (p in 0 until torrent.numPieces) disk.write(p, 0, data.copyOfRange(p * torrent.pieceLength, p * torrent.pieceLength + torrent.storage.pieceSize(p)))
        engine.addTorrent(torrent, disk)
        return engine
    }

    /** One of this device in its network. The engine takes no address of its own machine from a link. */
    private fun address() = NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp }.flatMap { it.inetAddresses.asSequence() }
        .first { it is Inet4Address && !it.isLoopbackAddress }.hostAddress

    private fun begin(): Unit = runBlocking {
        withTimeout(180_000) {
            val seeder = seeder(CoroutineScope(Dispatchers.Default), uploadLimit = 200_000)
            val downloads = Downloads.of(targetContext)
            val session = downloads.add("magnet:?xt=urn:btih:${torrent.infoHashHex()}&x.pe=${address()}:${seeder.boundListenPort}", null)
            while (session.numHave() < 5) delay(20)
            seeder.setUploadRateLimit(1_000) // however slow the device is, it is not done before it is stopped
            downloads.saveAll()
            check(session.numHave() < torrent.numPieces) { "it was done before it could be stopped" }
            check(file.value.exists()) { "there is no ${file.value}" }
        }
    }

    private fun goOn(): Unit = runBlocking {
        withTimeout(180_000) {
            val downloads = Downloads.of(targetContext)
            var session = downloads.torrents().singleOrNull()
            while (session == null) {
                delay(20)
                session = downloads.torrents().singleOrNull()
            }
            while (session.numHave() < 5) delay(20) // nobody can have sent them
            val seeder = seeder(CoroutineScope(Dispatchers.Default), uploadLimit = 0)
            session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
            while (session.numHave() < torrent.numPieces) delay(20)
            downloads.saveAll()
            check(file.value.readBytes().contentEquals(data)) { "the file is not what was sent" }
        }
    }

    /** With the descriptors of the system, for which the tests on the build machine have a substitute. */
    private fun documents(): Unit = runBlocking {
        val folder = File(targetContext.cacheDir, "documents").apply { deleteRecursively(); mkdirs() }
        fun disk() = DocumentDiskIo(torrent.storage) { file, forWriting ->
            val document = File(folder, "$file")
            if (forWriting || document.exists()) {
                ParcelFileDescriptor.open(document, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE)
            } else {
                null
            }
        }
        fun piece(p: Int) = data.copyOfRange(p * torrent.pieceLength, p * torrent.pieceLength + torrent.storage.pieceSize(p))
        val first = disk()
        for (p in 0 until torrent.numPieces) first.write(p, 0, piece(p))
        first.flush()
        val before = first.fingerprints()
        first.close()
        check(File(folder, "0").readBytes().contentEquals(data)) { "the document is not what was written" }
        val again = disk()
        check(again.fingerprints() == before) { "it looks changed: $before and ${again.fingerprints()}" }
        for (p in 0 until torrent.numPieces) check(again.hashPiece(p).v1 == Hasher.hash(piece(p))) { "piece $p" }
        again.close()
        folder.deleteRecursively()
    }

    // --- the tests of the library ----------------------------------------------------------

    /** Each class that `device.py` names, the way JUnit would run it. */
    private fun tests(): Int {
        val only = arguments.getString("only")?.split(',')
        var failed = 0
        val names = context.assets.open("tests.txt").bufferedReader().readLines()
        for (name in only.orEmpty()) if (names.none { it.endsWith(".$name") }) error("there is no test class $name")
        for (name in names.filter { only == null || it.substringAfterLast('.') in only }) {
            val type = Class.forName(name, false, javaClass.classLoader)
            val methods = generateSequence<Class<*>>(type) { it.superclass }.takeWhile { it != Any::class.java }.flatMap { it.declaredMethods.asSequence() }.toList()
            fun marked(mark: String) = methods.filter { m -> m.annotations.any { it.annotationClass.java.simpleName == mark } }
            val tests = marked("Test")
            if (tests.isEmpty()) continue
            say("Started $name")
            for (test in tests.sortedBy { it.name }) failed += run(type, test, marked("BeforeEach"), marked("AfterEach"))
            say("Completed $name")
        }
        return failed
    }

    private fun run(type: Class<*>, test: Method, before: List<Method>, after: List<Method>): Int {
        val name = "${test.name}()"
        say("Started $name")
        val began = System.nanoTime()
        fun call(it: Method, on: Any) = it.apply { isAccessible = true }.invoke(on)
        val error = try {
            val one = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            try {
                before.forEach { call(it, one) }
                call(test, one)
            } finally {
                after.forEach { call(it, one) }
            }
            null
        } catch (e: InvocationTargetException) {
            e.targetException
        } catch (e: Throwable) {
            e
        }
        val missing = generateSequence(error) { it.cause }.firstOrNull { (it is NoClassDefFoundError || it is NoSuchMethodError) && MISSING_IN_JAVA.containsMatchIn(it.message.orEmpty()) }
        return when {
            error == null -> 0.also { say("Passed $name") }
            // Tests may use what an old Android does not have. The library may not.
            missing != null && Build.VERSION.SDK_INT < 26 && isTest(missing) -> 0.also { say("Skipped $name, $missing") }
            else -> 1.also {
                say("Failed $name after ${(System.nanoTime() - began) / 1_000_000} ms")
                say(error.stackTraceToString())
            }
        }
    }

    /** Whether a test asked for what is missing, and not the library. */
    private fun isTest(missing: Throwable): Boolean {
        val own = missing.stackTrace.firstOrNull { it.className.startsWith("io.github.yuroyami.") } ?: return false
        return own.className.substringBefore('$') in testClasses
    }

    private val testClasses by lazy { context.assets.open("test-classes.txt").bufferedReader().readLines().toSet() }

    private companion object {
        /** Android names the class that it has not found, or the one that has no such method, in this way. */
        val MISSING_IN_JAVA = Regex("(resolution of: |in class )Ljava/")
        const val SAMPLE = "io.github.yuroyami.kitetorrent.device.SampleOnDevice"
    }
}
