package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.readByteArray
import kotlinx.io.write
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

class FileDiskIoRulesTest {
    private val piece = 32 * 1024
    private val base = Path(SystemTemporaryDirectory, "kitetorrent-${Random.nextLong().toULong()}")
    private val here = Path(base, "here").toString()
    private val there = Path(base, "there").toString()

    @AfterTest
    fun cleanUp() = delete(base)

    private fun delete(path: Path) {
        val info = SystemFileSystem.metadataOrNull(path) ?: return
        if (info.isDirectory) SystemFileSystem.list(path).forEach(::delete)
        SystemFileSystem.delete(path)
    }

    private fun content(root: String, name: String): ByteArray? =
        Path(root, name).takeIf(SystemFileSystem::exists)?.let { p -> SystemFileSystem.source(p).buffered().use { it.readByteArray() } }

    private fun put(root: String, name: String, bytes: ByteArray) {
        createParent(Path(root, name).toString())
        SystemFileSystem.sink(Path(root, name)).buffered().use { it.write(bytes) }
    }

    /** All files below [root], without the hidden ones. */
    private fun names(root: String, hidden: Boolean = false): List<String> {
        val out = ArrayList<String>()
        fun walk(path: Path, name: String) {
            if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
                SystemFileSystem.list(path).forEach { walk(it, if (name.isEmpty()) it.name else "$name/${it.name}") }
            } else {
                out += name
            }
        }
        if (SystemFileSystem.exists(Path(root))) walk(Path(root), "")
        return out.filter { it.startsWith(".") == hidden }.sorted()
    }

    /** Files of [sizes] bytes, one behind the other, named t/0, t/1 and so on. */
    private fun files(vararg sizes: Int, pads: Set<Int> = emptySet()): FileStorage {
        var at = 0L
        return FileStorage.of("t", piece, sizes.mapIndexed { i, size ->
            FileEntry("t/$i", size.toLong(), at, isPadFile = i in pads).also { at += size }
        })
    }

    private val three = files(50_000, 50_000, 50_000)
    private val data = Random(1).nextBytes(three.totalSize.toInt())
    private fun part(file: Int) = data.copyOfRange(file * 50_000, (file + 1) * 50_000)

    private fun disk(
        storage: FileStorage = three,
        root: String = here,
        maxOpen: Int = 40,
        mode: StorageMode = StorageMode.SPARSE,
        open: (String, Boolean) -> FileAccess = ::openFile,
    ) = FileDiskIo(storage, root, Dispatchers.Default, mode, maxOpen, open = open)

    private suspend fun DiskIo.fill(storage: FileStorage = three, bytes: ByteArray = data, pieces: IntRange = 0 until storage.numPieces) {
        for (p in pieces) for (at in 0 until storage.pieceSize(p) step 16384) {
            val start = p * piece + at
            write(p, at, bytes.copyOfRange(start, start + minOf(16384, storage.pieceSize(p) - at)))
        }
    }

    private suspend fun DiskIo.assertHas(pieces: Iterable<Int>, storage: FileStorage = three, bytes: ByteArray = data) {
        for (p in pieces) {
            val expected = bytes.copyOfRange(p * piece, p * piece + storage.pieceSize(p))
            assertContentEquals(expected, read(p, 0, expected.size), "piece $p")
            assertEquals(Hasher.hash(expected), hashPiece(p).v1)
        }
    }

    // ---- open files (#98, #99) ----------------------------------------------------------------

    @Test
    fun manyFilesNeedFewHandles() = runBlocking {
        val storage = files(*IntArray(500) { 1000 + it })
        val bytes = Random(2).nextBytes(storage.totalSize.toInt())
        var open = 0
        var most = 0
        val lock = kotlinx.coroutines.sync.Mutex()
        fun count(by: Int) {
            while (!lock.tryLock()) { /* only for a moment */ }
            open += by
            most = maxOf(most, open)
            lock.unlock()
        }
        val disk = disk(storage, maxOpen = 5, open = { path, readOnly ->
            val file = openFile(path, readOnly)
            count(1)
            object : FileAccess by file {
                override fun close() {
                    count(-1)
                    file.close()
                }
            }
        })
        val pieces = (0 until storage.numPieces).toList()
        pieces.map { p -> async { disk.fill(storage, bytes, p..p) } }.awaitAll()
        disk.flush()
        pieces.map { p -> async { disk.assertHas(listOf(p), storage, bytes) } }.awaitAll()
        assertTrue(most <= 6, "$most") // and the part file or an index
        assertTrue(disk.openFiles() <= 5)
        disk.close()
        assertEquals(0, open)
        assertEquals(500, names(here).size)
    }

    @Test
    fun aSeekAndItsTransferAreOneStep() = runBlocking {
        disk().let {
            it.fill()
            it.close()
        }
        // A file whose position is shared, as it is with a real one, and which is slow to use it.
        val open = { path: String, readOnly: Boolean ->
            val file = openFile(path, readOnly)
            var position = 0L
            object : FileAccess by file {
                override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
                    position = offset
                    var busy = 0
                    repeat(20_000) { busy += it }
                    if (busy == 0 || position != offset) throw IOException("somebody else moved it")
                    return file.readAt(position, into, intoOffset, length)
                }
            }
        }
        repeat(30) {
            val fresh = disk(open = open)
            // first uses of the same files, all at the same time
            List(16) { n -> async(Dispatchers.Default) { fresh.assertHas(listOf(n % three.numPieces)) } }.awaitAll()
            fresh.close()
        }
    }

    @Test
    fun nothingWorksAfterClose() = runBlocking {
        val disk = disk()
        disk.fill()
        val late = List(50) { n -> async { runCatching { disk.read(n % three.numPieces, 0, 100) } } }
        disk.close()
        disk.close()
        for (result in late.awaitAll()) result.onFailure { assertTrue(it is IllegalStateException, "$it") }
        assertFailsWith<IllegalStateException> { disk.read(0, 0, 1) }
        assertFailsWith<IllegalStateException> { disk.write(0, 0, ByteArray(1)) }
        assertFailsWith<IllegalStateException> { disk.hashPiece(0) }
        assertFailsWith<IllegalStateException> { disk.flush() }
        assertFailsWith<IllegalStateException> { disk.move(there) }
        assertFailsWith<IllegalStateException> { disk.rename(0, "x") }
        assertFailsWith<IllegalStateException> { disk.setFilePriorities(IntArray(3)) }
        assertEquals(0, disk.openFiles())
    }

    @Test
    fun aFileThatIsClosedForAnotherIsSyncedWithTheNextFlush() = runBlocking {
        val log = ArrayList<String>()
        val disk = disk(maxOpen = 1, open = { path, readOnly ->
            val file = openFile(path, readOnly)
            val name = Path(path).name
            object : FileAccess by file {
                override fun flush() {
                    log += "flush $name"
                    file.flush()
                }
                override fun close() {
                    log += "close $name"
                    file.close()
                }
            }
        })
        disk.fill()
        assertEquals(listOf("close 0", "close 1"), log)
        disk.flush()
        assertEquals(listOf("flush 0", "flush 1", "flush 2"), log.filter { "flush" in it }.sorted())
        val before = log.count { "flush" in it }
        disk.flush() // nothing is left to do
        assertEquals(before, log.count { "flush" in it })
        disk.close()
        disk().let {
            it.assertHas(0 until three.numPieces)
            it.close()
        }
    }

    @Test
    fun aFailedSyncIsTriedAgain() = runBlocking {
        var isBroken = true
        var synced = 0
        val disk = disk(files(50_000), open = { path, readOnly ->
            val file = openFile(path, readOnly)
            object : FileAccess by file {
                override fun flush() = if (isBroken) throw IOException("not now") else synced++.let {}
            }
        })
        disk.write(0, 0, ByteArray(100))
        assertFailsWith<IOException> { disk.flush() }
        isBroken = false
        disk.flush()
        assertEquals(1, synced)
        disk.close()
    }

    @Test
    fun filesThatNobodyUsesAreClosed() = runBlocking {
        val disk = disk()
        disk.fill()
        assertEquals(3, disk.openFiles())
        disk.closeUnusedFiles(1.hours)
        assertEquals(3, disk.openFiles())
        disk.closeUnusedFiles(Duration.ZERO)
        assertEquals(0, disk.openFiles())
        disk.assertHas(0 until three.numPieces) // they are opened again
        disk.close()
    }

    // ---- finding the files (#45) --------------------------------------------------------------

    // ---- what was written since a save (#165) ---------------------------------------------------

    /** The first piece is saved, the others are written after that, and the storage is left as a kill leaves it. */
    private suspend fun killedAfterASave(now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() }): List<String> {
        val disk = FileDiskIo(three, here, Dispatchers.Default, StorageMode.SPARSE, 40, now, ::openFile)
        disk.fill(pieces = 0..0)
        val saved = disk.fingerprints()
        disk.fill(pieces = 1..2)
        return saved
    }

    @Test
    fun aNewRunKnowsWhatTheKilledOneHasWritten() = runBlocking {
        val saved = killedAfterASave()
        val again = disk()
        assertTrue(again.fingerprints()[0] != saved[0])
        val own = again.writtenSince(saved)!!
        assertTrue(0 in own.files)
        assertEquals(setOf(1, 2), own.pieces)
        again.close()
        assertEquals(emptyList(), names(here, hidden = true).filter { "journal" in it })
    }

    @Test
    fun aChangeBySomebodyElseIsNotOurs() = runBlocking {
        // our last window ends long before the change that the file has
        val saved = killedAfterASave { 1_000_000L }
        val again = disk()
        assertEquals(emptySet(), again.writtenSince(saved)!!.files)
        again.close()
    }

    @Test
    fun aChangeBeforeOurNextWriteIsNotOurs() = runBlocking {
        val disk = disk()
        disk.fill(pieces = 0..0)
        val saved = disk.fingerprints()
        openFile("$here/t/0", false).let { it.writeAt(5, ByteArray(7), 0, 7); it.truncate(40_000); it.close() }
        disk.fill(pieces = 1..1)
        assertTrue(0 !in disk().writtenSince(saved)!!.files)
    }

    @Test
    fun aDamagedJournalOnlyCostsTime() = runBlocking {
        val saved = killedAfterASave()
        val journal = names(here, hidden = true).single { "journal" in it }
        openFile("$here/$journal", false).let { it.truncate(it.length() / 2); it.close() }
        val again = disk()
        assertTrue(again.writtenSince(saved) != null)
        again.fill(pieces = 0..2)
        again.assertHas(0..2)
        again.close()
    }

    @Test
    fun theTimeOfAFingerprintIsUnderstoodOnEveryPlatform() {
        for (time in listOf("1700000000.5000000", "1700000000005000000", "1700000000005")) {
            assertEquals(1_700_000_000_005L, WriteJournal.millisOf(time), time)
        }
        assertEquals(1_700_000_000_000L, WriteJournal.millisOf("1700000000"))
        assertEquals(null, WriteJournal.millisOf("x"))
    }

    @Test
    fun everyLayoutKeepsItsBytes() = runBlocking {
        val random = Random(3)
        repeat(30) { round ->
            val sizes = IntArray(random.nextInt(1, 40)) { if (random.nextInt(4) == 0) 0 else random.nextInt(1, 20_000) }
            sizes[random.nextInt(sizes.size)] = 40_000
            val pads = sizes.indices.filter { random.nextInt(5) == 0 }.toSet()
            val storage = files(*sizes, pads = pads)
            val bytes = random.nextBytes(storage.totalSize.toInt())
            for (i in pads) {
                val start = storage.files[i].offset.toInt()
                bytes.fill(0, start, start + sizes[i])
            }
            for (position in 0 until storage.totalSize step 977) {
                val slow = storage.files.indexOfFirst { it.size > 0 && position < it.offset + it.size }
                assertEquals(slow, storage.fileAt(position))
            }
            val root = "$here-$round"
            val disk = disk(storage, root)
            disk.setFilePriorities(IntArray(sizes.size) { if (random.nextInt(3) == 0) 0 else 4 })
            disk.fill(storage, bytes)
            disk.assertHas(0 until storage.numPieces, storage, bytes)
            disk.setFilePriorities(IntArray(sizes.size) { 4 })
            disk.assertHas(0 until storage.numPieces, storage, bytes)
            disk.close()
            for (i in sizes.indices) {
                val start = storage.files[i].offset.toInt()
                val expected = if (i in pads) null else bytes.copyOfRange(start, start + sizes[i])
                assertContentEquals(expected, content(root, "t/$i"), "file $i of ${sizes[i]} bytes")
            }
            assertEquals(emptyList(), names(root, hidden = true))
        }
    }

    // ---- what is there already (#105) ----------------------------------------------------------

    @Test
    fun onlyPiecesThatCanBeThereAreWorthHashing() = runBlocking {
        assertTrue(disk().checkExistingFiles().none { it })
        assertFalse(SystemFileSystem.exists(Path(here)), "a look creates nothing")
        assertFailsWith<MissingDataException> { disk().read(0, 0, 10) }
        assertFalse(SystemFileSystem.exists(Path(here)))
        put(here, "t/0", part(0))
        put(here, "t/1", part(1).copyOf(20_000))
        val disk = disk()
        // the first two pieces end at 65536, and there is something up to 70000
        assertEquals(listOf(true, true, false, false, false), disk.checkExistingFiles().toList())
        disk.assertHas(0..1)
        disk.close()
    }

    // ---- files that are not wanted (#106, #107) -------------------------------------------------

    @Test
    fun partsAreThereAfterARestart() = runBlocking {
        val first = disk()
        first.setFilePriorities(intArrayOf(4, 0, 4))
        // the second file is in pieces 1, 2 and 3, and the ones at its ends are shared
        first.fill(pieces = 3..3)
        first.fill(pieces = 1..1)
        first.close()
        assertEquals(listOf("t/0", "t/2"), names(here))
        assertEquals(2, names(here, hidden = true).size)

        val second = disk()
        second.setFilePriorities(intArrayOf(4, 0, 4))
        second.assertHas(listOf(1, 3))
        // the first one could be there, going by the size of its file
        assertEquals(listOf(true, true, false, true, false), second.checkExistingFiles().toList())
        second.fill(pieces = 2..2) // must not take the place of another one
        second.assertHas(1..3)
        second.close()
        disk().let {
            it.setFilePriorities(intArrayOf(4, 0, 4))
            it.assertHas(1..3)
            it.close()
        }
    }

    @Test
    fun aDamagedIndexIsWorthNothing() = runBlocking {
        val priorities = intArrayOf(4, 0, 4)
        val first = disk()
        first.setFilePriorities(priorities)
        first.fill(pieces = 1..1)
        first.close()
        val index = names(here, hidden = true).single { it.endsWith(".index") }
        val good = content(here, index)!!
        val damaged = List(20) { n -> good.copyOf().also { it[n * (good.size - 1) / 19] = (it[n * (good.size - 1) / 19] + 1).toByte() } }
        for (bad in damaged + good.copyOf(good.size / 2) + ByteArray(0)) {
            put(here, index, bad)
            val disk = disk()
            disk.setFilePriorities(priorities)
            assertFailsWith<MissingDataException> { disk.read(1, 0, piece) }
            assertFalse(disk.checkExistingFiles()[1])
            disk.close()
            put(here, index, good)
        }
        val disk = disk()
        disk.setFilePriorities(priorities)
        disk.assertHas(1..1)
        disk.close()
        // an index that speaks of more than there is
        val parts = names(here, hidden = true).single { it.endsWith(".parts") }
        put(here, parts, content(here, parts)!!.copyOf(20_000))
        val short = disk()
        short.setFilePriorities(priorities)
        assertFailsWith<MissingDataException> { short.read(1, 0, piece) }
        short.close()
    }

    @Test
    fun anotherTorrentOfTheSameNameHasItsOwnParts() = runBlocking {
        val other = files(50_000, 50_000, 40_000)
        val otherData = Random(9).nextBytes(other.totalSize.toInt())
        val a = disk()
        a.setFilePriorities(intArrayOf(0, 0, 0))
        val b = disk(other)
        b.setFilePriorities(intArrayOf(0, 0, 0))
        a.fill()
        b.fill(other, otherData)
        a.assertHas(0..4)
        b.assertHas(0..4, other, otherData)
        a.close()
        b.close()
    }

    @Test
    fun aFileMovesOutOfThePartsWhenItIsWanted() = runBlocking {
        val disk = disk()
        disk.setFilePriorities(intArrayOf(4, 0, 0))
        disk.fill()
        assertEquals(listOf("t/0"), names(here))
        disk.setFilePriorities(intArrayOf(4, 4, 0))
        disk.assertHas(0..4)
        assertContentEquals(part(1), content(here, "t/1"))
        assertEquals(2, names(here, hidden = true).size)
        disk.setFilePriorities(intArrayOf(4, 4, 1))
        disk.assertHas(0..4)
        assertContentEquals(part(2), content(here, "t/2"))
        assertEquals(emptyList(), names(here, hidden = true), "the space is given back")
        disk.close()
    }

    @Test
    fun aFileThatIsNotWantedAnyMoreIsLeftAlone() = runBlocking {
        val disk = disk()
        disk.fill(pieces = 0..1)
        disk.flush()
        val before = content(here, "t/1")!!
        assertEquals(15_536, before.size)
        disk.setFilePriorities(intArrayOf(4, 0, 4))
        disk.assertHas(0..1) // what it has can still be read
        val changed = data.copyOf().also { for (i in 60_000 until 100_000) it[i] = (it[i] + 1).toByte() }
        disk.fill(bytes = changed, pieces = 1..4)
        disk.assertHas(0..4, bytes = changed)
        disk.flush()
        assertContentEquals(before, content(here, "t/1"))
        disk.close()

        val again = disk()
        again.setFilePriorities(intArrayOf(4, 0, 4))
        again.assertHas(0..4, bytes = changed)
        again.setFilePriorities(intArrayOf(4, 4, 4))
        again.assertHas(0..4, bytes = changed)
        again.close()
        assertContentEquals(changed.copyOfRange(50_000, 100_000), content(here, "t/1"))
    }

    @Test
    fun aChangeWithoutTheAppIsCaughtUpWith() = runBlocking {
        val first = disk()
        first.setFilePriorities(intArrayOf(4, 0, 4))
        first.fill()
        first.close()
        val second = disk() // now all of them are wanted
        second.assertHas(0..4)
        second.close()
        assertEquals(listOf("t/0", "t/1", "t/2"), names(here))
        assertEquals(emptyList(), names(here, hidden = true))
    }

    @Test
    fun aChangeThatFailsChangesNothing() = runBlocking {
        var full = false
        val disk = disk(open = { path, readOnly ->
            val file = openFile(path, readOnly)
            object : FileAccess by file {
                override fun writeAt(offset: Long, from: ByteArray, fromOffset: Int, length: Int) {
                    if (full && Path(path).name == "2") throw IOException("the disk is full")
                    file.writeAt(offset, from, fromOffset, length)
                }
            }
        })
        disk.setFilePriorities(intArrayOf(4, 0, 0))
        disk.fill()
        full = true
        assertFailsWith<IOException> { disk.setFilePriorities(intArrayOf(4, 4, 4)) }
        disk.assertHas(0..4)
        full = false
        disk.setFilePriorities(intArrayOf(4, 4, 4))
        disk.assertHas(0..4)
        disk.close()
        for (i in 0..2) assertContentEquals(part(i), content(here, "t/$i"))
    }

    @Test
    fun prioritiesMayChangeWhileOthersReadAndWrite() = runBlocking {
        val disk = disk(maxOpen = 3)
        disk.fill()
        val random = Random(4)
        val changes = launch(Dispatchers.Default) {
            repeat(60) { disk.setFilePriorities(IntArray(3) { random.nextInt(2) * 4 }) }
        }
        CoroutineScope(coroutineContext + Dispatchers.Default).run {
            List(4) { n ->
                async {
                    while (changes.isActive) {
                        disk.fill(pieces = n..n)
                        disk.assertHas(listOf(n, 4))
                    }
                }
            }
        }.awaitAll()
        disk.setFilePriorities(intArrayOf(4, 4, 4))
        disk.assertHas(0..4)
        disk.close()
        for (i in 0..2) assertContentEquals(part(i), content(here, "t/$i"))
    }

    // ---- moving and renaming (#138) -------------------------------------------------------------

    @Test
    fun everythingMovesAndGoesOnThere() = runBlocking {
        val disk = disk()
        disk.setFilePriorities(intArrayOf(4, 0, 4))
        disk.fill()
        disk.move(there)
        disk.move(there)
        disk.assertHas(0..4)
        assertEquals(emptyList(), names(here) + names(here, hidden = true))
        assertFalse(SystemFileSystem.exists(Path(here, "t")))
        disk.rename(0, "other/name")
        disk.assertHas(0..4)
        disk.fill()
        disk.close()
        assertEquals(listOf("other/name", "t/2"), names(there))
        assertContentEquals(part(0), content(there, "other/name"))
    }

    @Test
    fun nothingAtTheDestinationIsReplaced() = runBlocking {
        val disk = disk()
        disk.fill()
        put(there, "t/1", byteArrayOf(1, 2, 3))
        assertEquals(Path(there, "t/1"), Path(assertFailsWith<StorageCollisionException> { disk.move(there) }.path))
        assertEquals(listOf("t/1"), names(there))
        assertContentEquals(byteArrayOf(1, 2, 3), content(there, "t/1"))
        disk.assertHas(0..4)
        delete(Path(there))
        put(there, "t", byteArrayOf(1)) // a file where a directory should be
        assertFailsWith<StorageCollisionException> { disk.move(there) }
        put(here, "mine", byteArrayOf(9))
        for (name in listOf("mine", "t/1", "mine/x")) assertFailsWith<StorageCollisionException> { disk.rename(0, name) }
        for (name in listOf("../x", "/x", "", "t/../../x", "a//b", ".", "a\\b", "a\u0000")) {
            assertFailsWith<IOException>(name) { disk.rename(0, name) }
        }
        disk.assertHas(0..4)
        assertContentEquals(byteArrayOf(9), content(here, "mine"))
        disk.close()
    }

    @Test
    fun aFileIsNeverADirectoryOfAnotherOne() = runBlocking {
        val disk = disk() // nothing is on the disk yet, so only the names can tell
        for (name in listOf("t/1/x", "t")) assertFailsWith<StorageCollisionException>(name) { disk.rename(0, name) }
        assertEquals(emptyMap(), disk.renamedFiles())
        disk.fill()
        disk.assertHas(0..4)
        disk.close()
    }

    @Test
    fun aRenameBeforeTheFirstUseLeavesTheFileOfSomebodyElse() = runBlocking {
        put(here, "t/0", byteArrayOf(7))
        val disk = disk()
        disk.rename(0, "t/new")
        assertContentEquals(byteArrayOf(7), content(here, "t/0"))
        assertEquals(mapOf(0 to "t/new"), disk.renamedFiles())
        disk.fill()
        disk.assertHas(0..4)
        disk.close()
        assertContentEquals(byteArrayOf(7), content(here, "t/0"))
        // with data of an earlier run it is ours
        val again = disk()
        again.restoreNames(mapOf(0 to "t/new"))
        again.adoptFile(1)
        again.rename(0, "t/newer")
        again.rename(1, "t/one")
        again.close()
        assertEquals(listOf("t/0", "t/2", "t/newer", "t/one"), names(here))
    }

    @Test
    fun filesWhoseNamesDifferOnlyInCaseAreTwoFiles() = runBlocking {
        val storage = FileStorage.of("t", piece, listOf(FileEntry("t/A.txt", 50_000, 0), FileEntry("t/a.txt", 50_000, 50_000), FileEntry("t/b", 50_000, 100_000)))
        val disk = disk(storage)
        disk.fill()
        disk.assertHas(0..4)
        assertEquals(mapOf(1 to "t/a.1.txt"), disk.renamedFiles())
        assertFailsWith<StorageCollisionException> { disk.rename(2, "T/a.TXT") }
        disk.close()
        assertContentEquals(part(0), content(here, "t/A.txt"))
        assertContentEquals(part(1), content(here, "t/a.1.txt"))
    }

    @Test
    fun aMoveThatACrashCutShortIsUndone() = runBlocking {
        disk().let {
            it.fill()
            it.close()
        }
        val names = (0..2).map { "t/$it" }
        val journal = StorageMove(Path(here, "journal").toString(), ::openFile)
        val pairs = names.map { Path(here, it).toString() to Path(there, it).toString() }
        // One had moved, one was being copied, and one had not begun.
        val text = pairs.joinToString("") { (a, b) -> "$a\u0000$b\u0000" } + "\u0000"
        put(here, "journal", text.encodeToByteArray())
        put(there, "t/0", content(here, "t/0")!!)
        SystemFileSystem.delete(Path(here, "t/0"))
        put(there, "t/1", ByteArray(100))
        journal.recover()
        assertEquals(listOf("journal") + names, (names(here) + "journal").sorted())
        assertEquals(emptyList(), names(there))
        for (i in 0..2) assertContentEquals(part(i), content(here, "t/$i"))
        // cut off while the plan was being written
        put(here, "journal", text.encodeToByteArray().copyOf(20))
        journal.recover()
        for (i in 0..2) assertContentEquals(part(i), content(here, "t/$i"))
        journal.recover()
    }

    @Test
    fun aMoveThatFailsInTheMiddlePutsEverythingBack() = runBlocking {
        val disk = disk()
        disk.fill()
        disk.flush()
        val names = (0..2).map { "t/$it" }
        val pairs = names.map { Path(here, it).toString() to Path(there, it).toString() }
        val move = StorageMove(Path(here, "journal").toString(), ::openFile)
        // the third one is gone, which shows only when it is its turn
        SystemFileSystem.delete(Path(here, "t/2"))
        assertFailsWith<Exception> { move.run(pairs) }
        assertContentEquals(part(0), content(here, "t/0"))
        assertContentEquals(part(1), content(here, "t/1"))
        assertEquals(emptyList(), names(there))
        assertFalse(SystemFileSystem.exists(Path(here, "journal")))
        disk.close()
    }

    // ---- space (#46) ------------------------------------------------------------------------------

    @Test
    fun allocatingReservesAllOfTheFileOrFails() = runBlocking {
        val space = HashMap<String, Long>()
        var left = 120_000L
        val open = { path: String, readOnly: Boolean ->
            val file = openFile(path, readOnly)
            object : FileAccess by file {
                override fun reserve(size: Long) {
                    if (size > left) throw IOException("no space left")
                    left -= size
                    space[Path(path).name] = size
                    file.reserve(size)
                }
            }
        }
        val disk = disk(mode = StorageMode.ALLOCATE, open = open)
        assertTrue(disk.checkExistingFiles().none { it })
        assertEquals(emptyMap(), space)
        disk.write(0, 0, data.copyOf(100))
        assertEquals(50_000, content(here, "t/0")!!.size)
        disk.fill(pieces = 0..1)
        assertEquals(mapOf("0" to 50_000L, "1" to 50_000L), space.toMap())
        assertFailsWith<IOException> { disk.fill(pieces = 4..4) }
        disk.assertHas(0..1)
        disk.close()
    }

    @Test
    fun emptyFilesAreMadeAndPadFilesAreNot() = runBlocking {
        val storage = files(0, 40_000, 25_536, 0, 10, pads = setOf(2))
        val disk = disk(storage)
        disk.setFilePriorities(intArrayOf(4, 4, 4, 0, 4))
        disk.fill(storage, ByteArray(storage.totalSize.toInt()))
        assertEquals(listOf("t/0", "t/1", "t/4"), names(here))
        disk.setFilePriorities(intArrayOf(4, 4, 4, 4, 4))
        assertEquals(listOf("t/0", "t/1", "t/3", "t/4"), names(here))
        disk.close()
    }

    @Test
    fun namesThatLeadOutAreRefused() = runBlocking {
        // a torrent cannot have such a name at all, so it can only come from a rename
        for (name in listOf("../out", "t/../../out", "/out", "t//x", "a\\..\\b", "\\\\server\\out", "t/.. ", "t/a\u0000b", "")) {
            assertFailsWith<IllegalArgumentException>(name) { FileEntry(name, 10, 0) }
            val disk = disk(FileStorage.of("t", piece, listOf(FileEntry("t", 10, 0))))
            assertFailsWith<IOException>(name) { disk.rename(0, name) }
            disk.close()
        }
        assertEquals(emptyList(), names(base.toString()))
        assertFailsWith<IllegalArgumentException> { disk(root = "") }
        Unit
    }

    @Test
    fun aRenameThatIsToldAgainAfterARestartTouchesNothing() = runBlocking {
        val priorities = intArrayOf(4, 0, 4)
        disk().let {
            it.rename(1, "t/new")
            it.fill(pieces = 1..2)
            it.setFilePriorities(priorities) // begun, and then not wanted any more
            it.fill(pieces = 3..3)
            it.close()
        }
        val before = names(here)
        val again = disk()
        again.rename(1, "t/new")
        again.setFilePriorities(priorities)
        again.assertHas(1..3)
        assertEquals(before, names(here))
        again.close()
    }

    @Test
    fun aFileOfSomebodyElseIsNeverWrittenInto() = runBlocking {
        val precious = "precious".encodeToByteArray()
        val disk = disk()
        disk.fill(pieces = 0..0) // nothing of the last file is here yet
        put(there, "t/2", precious)
        assertFailsWith<StorageCollisionException> { disk.move(there) }
        put(here, "mine", precious)
        assertFailsWith<StorageCollisionException> { disk.rename(2, "mine") }
        disk.fill(pieces = 1..4)
        disk.assertHas(0..4)
        disk.close()
        assertContentEquals(precious, content(there, "t/2"))
        assertContentEquals(precious, content(here, "mine"))
    }

    @Test
    fun theSameDirectoryCanHaveAnotherSpelling() = runBlocking {
        val disk = disk()
        disk.fill(pieces = 0..4)
        for (same in listOf("$here/", "$base/./here")) disk.move(same)
        disk.assertHas(0..4)
        disk.close()
    }

    @Test
    fun noTwoPiecesShareASlotAfterAFailedStart() = runBlocking {
        disk().let {
            it.setFilePriorities(intArrayOf(0, 0, 0))
            it.fill(pieces = 0..2)
            it.close()
        }
        disk().let {
            it.setFilePriorities(intArrayOf(4, 0, 0)) // this frees a slot
            it.read(1, 0, 10)
            it.close()
        }
        val disk = FileDiskIo(three, here, Dispatchers.Default, StorageMode.SPARSE, 40) { path, readOnly ->
            if (path.endsWith("t/1")) throw IOException("full")
            openFile(path, readOnly)
        }
        disk.setFilePriorities(intArrayOf(4, 4, 0))
        repeat(3) { assertFailsWith<IOException> { disk.read(1, 0, 100) } }
        disk.setFilePriorities(intArrayOf(0, 0, 0))
        disk.fill(pieces = 0..4)
        disk.assertHas(0..4)
        disk.close()
    }

    @Test
    fun aDiskThatIsTooSmallIsNotLeftFull() = runBlocking {
        val disk = FileDiskIo(three, here, Dispatchers.Default, StorageMode.ALLOCATE, 40) { path, readOnly ->
            val file = openFile(path, readOnly)
            object : FileAccess by file {
                override fun reserve(size: Long) {
                    file.writeAt(0, ByteArray(20_000), 0, 20_000)
                    throw IOException("there is no space")
                }
            }
        }
        assertFailsWith<IOException> { disk.write(0, 0, ByteArray(100)) }
        disk.close()
        assertEquals(0, content(here, "t/0")?.size)
    }

    @Test
    fun flushingNeedsNoMoreFilesThanAllowed() = runBlocking(Dispatchers.Default) {
        val storage = files(*IntArray(400) { 1000 + it })
        val lock = Mutex()
        var open = 0
        var most = 0
        val disk = FileDiskIo(storage, here, Dispatchers.Default, StorageMode.SPARSE, 5) { path, readOnly ->
            val file = openFile(path, readOnly)
            runBlocking { lock.withLock { most = maxOf(most, ++open) } }
            object : FileAccess by file {
                override fun close() {
                    file.close()
                    runBlocking { lock.withLock { open-- } }
                }
            }
        }
        coroutineScope {
            for (p in 0 until storage.numPieces) launch {
                disk.write(p, 0, ByteArray(storage.pieceSize(p)))
                disk.flush()
            }
        }
        disk.close()
        assertTrue(most <= 5, "$most files were open")
        assertEquals(0, open)
    }

    @Test
    fun anEmptyFileIsMadeWhenItIsWanted() = runBlocking {
        val disk = disk(files(0, 50_000))
        disk.setFilePriorities(intArrayOf(0, 4))
        disk.setFilePriorities(intArrayOf(4, 4))
        assertEquals(listOf("t/0"), names(here))
        disk.close()
    }

    @Test
    fun theDirectoryAboveIsFoundByName() {
        val expected = mapOf("/a/b/c" to "/a/b", "/a/b/" to "/a", "/a" to "/", "/" to null, "a" to null, "a/b" to "a", "/a//b" to "/a")
        for ((path, parent) in expected) assertEquals(parent, parentOf(path), path)
    }

    /** An iOS app has another directory after an update. The interrupted move is undone there. */
    @Test
    fun aMoveIsUndoneWhereTheDirectoryIsNow() = runBlocking {
        val old = Path(base, "old").toString()
        put(old, "here/t/0", part(0))
        put(old, "here/t/1", part(1))
        val move = StorageMove("$old/here/.journal") { path, readOnly ->
            val file = openFile(path, readOnly)
            object : FileAccess by file {
                override fun close() {
                    file.close()
                    throw Error("killed")
                }
            }
        }
        createDirectories("$old/there/t")
        assertFailsWith<Error> { move.run(listOf(0, 1).map { "$old/here/t/$it" to "$old/there/t/$it" }) }
        replaceFile("$old/here/t/0", "$old/there/t/0") // so much was done before it died
        replaceFile(old, Path(base, "new").toString())
        val now = Path(base, "new").toString()
        StorageMove("$now/here/.journal", ::openFile).recover()
        assertContentEquals(part(0), content(now, "here/t/0"))
        assertContentEquals(part(1), content(now, "here/t/1"))
        assertEquals(null, content(now, "there/t/0"))
    }
}
