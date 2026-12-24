package io.github.yuroyami.kitetorrent.benchmark

import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking

private const val BLOCK = 16 * 1024

/** A directory that is gone when the program ends. */
internal fun temporaryDirectory(): String {
    val directory = Files.createTempDirectory("kite-benchmark").toFile()
    Runtime.getRuntime().addShutdownHook(Thread { directory.deleteRecursively() })
    return directory.absolutePath
}

/**
 * One block after the other, in the last files of torrents with ever more files. The same number of
 * bytes moves in all of them, so the difference is what the number of files costs.
 */
internal fun diskBenchmarks(): List<Benchmark> = listOf(1, 1_000, 10_000, 100_000).flatMap { files ->
    fun disk(storage: FileStorage) = FileDiskIo(storage, temporaryDirectory())
    val pieces = 400_000 // 100 GB, of which only a few pieces are ever written
    listOf(
        Benchmark("disk/write-block/files=$files") {
            val storage = manyFiles(files, pieces)
            val disk = disk(storage)
            val block = ByteArray(BLOCK) { it.toByte() }
            var n = 0
            step { n++; runBlocking { disk.write(pieces - 1 - n / 16 % 4, n % 16 * BLOCK, block) } }
        },
        Benchmark("disk/read-block/files=$files") {
            val storage = manyFiles(files, pieces)
            val disk = disk(storage)
            runBlocking { for (p in 1..4) for (b in 0 until 16) disk.write(pieces - p, b * BLOCK, ByteArray(BLOCK)) }
            var n = 0
            step { n++; runBlocking { disk.read(pieces - 1 - n / 16 % 4, n % 16 * BLOCK, BLOCK) } }
        },
    )
} + listOf(1, 16).map { mib ->
    Benchmark("disk/hash-piece/size=${mib}MiB") {
        val length = mib * 1024 * 1024
        val storage = FileStorage.of("one", length, listOf(io.github.yuroyami.kitetorrent.torrent.FileEntry("one", length.toLong(), 0)))
        val disk = FileDiskIo(storage, temporaryDirectory())
        runBlocking { for (at in 0 until length step BLOCK) disk.write(0, at, ByteArray(BLOCK)) }
        step { runBlocking { disk.hashPiece(0) } }
    }
}

internal fun step(operation: () -> Any?): () -> Any? = operation
