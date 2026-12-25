// Derived from libtorrent 2.0.12: src/part_file.cpp
// Copyright (c) 2014-2020, Arvid Norberg
// Copyright (c) 2016-2018, Alden Torres
// Copyright (c) 2016-2017, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * What belongs to files that the user does not want, and had to be downloaded because it shares
 * a piece with one that they do want. libtorrent keeps it the same way (part_file.cpp).
 *
 * The file is a row of slots of one piece each. Which piece is in which slot, and which bytes of
 * it, is in an index next to it. The index is replaced as a whole and carries a checksum, and it
 * is written after the data that it speaks of. After a crash it is therefore either right or
 * a little behind, and what it does not know of is downloaded again.
 *
 * Not thread safe. [FileDiskIo] guards it.
 */
internal class PartFile(
    private val storage: FileStorage,
    private val open: (path: String, readOnly: Boolean) -> FileAccess,
) {
    private class Slot(val number: Int, val ranges: ByteRanges)

    /** Two torrents of the same name can live in one directory, so the name alone would not do. */
    private val identity = identityOf(storage)
    val name = ".${identity.toHex()}.parts"
    val indexName = "$name.index"

    private var slots = HashMap<Int, Slot>()
    private val free = ArrayList<Int>()
    private var access: FileAccess? = null
    private var changed = false

    val pieces: List<Int> get() = slots.keys.sorted()

    /** See [ByteRanges.runAt]. */
    fun runAt(piece: Int, offset: Int, limit: Int): Int = slots[piece]?.ranges?.runAt(offset, limit) ?: -limit

    fun read(root: StorageRoot, piece: Int, offset: Int, into: ByteArray, intoOffset: Int, length: Int) {
        val slot = slots.getValue(piece)
        file(root).readFully(slot.at(offset), into, intoOffset, length) { "the part file" }
    }

    fun write(root: StorageRoot, piece: Int, offset: Int, from: ByteArray, fromOffset: Int, length: Int) {
        val slot = slots[piece] ?: Slot(free.minOrNull() ?: slots.size, ByteRanges())
        file(root).writeAt(slot.at(offset), from, fromOffset, length)
        free.remove(slot.number)
        slots[piece] = slot
        slot.ranges.add(offset, offset + length)
        changed = true
    }

    private fun Slot.at(offset: Int): Long = number.toLong() * storage.pieceLength + offset

    private fun file(root: StorageRoot): FileAccess = access ?: run {
        val path = root.locate(name)
        createParent(path)
        open(path, false).also { access = it }
    }

    /** Forget [ranges] of the pieces. They are safe elsewhere now. */
    fun remove(root: StorageRoot, ranges: Map<Int, List<IntRange>>) {
        if (ranges.isEmpty()) return
        val rest = slots.mapValues { (piece, slot) ->
            val left = slot.ranges.copy()
            for (range in ranges[piece].orEmpty()) left.remove(range.first, range.last + 1)
            Slot(slot.number, left)
        }
        val kept = rest.filterValues { !it.ranges.isEmpty }
        // A slot may only be used for something else once the index does not name it any more.
        save(root, kept)
        slots = HashMap(kept)
        free += rest.values.filter { it.ranges.isEmpty }.map { it.number }
        if (slots.isEmpty()) free.clear()
    }

    /** Return once data and index are on the device. */
    fun flush(root: StorageRoot) {
        if (changed) save(root, slots)
    }

    private fun save(root: StorageRoot, slots: Map<Int, Slot>) {
        if (slots.isEmpty()) {
            deleteFile(root.locate(indexName))
            close()
            deleteFile(root.locate(name))
        } else {
            access?.flush()
            val body = encode(slots)
            val target = root.locate(indexName)
            val fresh = root.locate("$indexName.new")
            deleteFile(fresh)
            val file = open(fresh, false)
            try {
                file.writeAt(0, body, 0, body.size)
                file.flush()
            } finally {
                file.close()
            }
            replaceFile(fresh, target)
        }
        changed = false
    }

    fun close() {
        val open = access
        access = null // also if this fails, because it is of no use after that
        open?.close()
    }

    /** Read the index of an earlier run. One that is damaged, or not about this torrent, counts as none. */
    fun load(root: StorageRoot) {
        val path = root.locate(indexName)
        val data = root.locate(name)
        if (!existsFile(path) || !existsFile(data)) return
        val found = decode(readAll(path)) ?: return
        val length = SystemFileSystem.metadataOrNull(Path(data))?.size ?: 0L
        slots = HashMap(found.filterValues { it.at(it.ranges.end) <= length })
        val taken = found.values.mapTo(HashSet()) { it.number }
        // slots.size is the next new number, so all below the highest one have to be known
        free += (0..(taken.maxOrNull() ?: -1)).filter { number -> slots.values.none { it.number == number } }
    }

    private fun readAll(path: String): ByteArray {
        val file = open(path, true)
        try {
            val size = file.length()
            if (size > MAX_INDEX_SIZE) return ByteArray(0)
            return ByteArray(size.toInt()).also { file.readFully(0, it, 0, it.size) { "the index" } }
        } finally {
            file.close()
        }
    }

    private fun encode(slots: Map<Int, Slot>): ByteArray {
        val root = Entry.dict()
        root["version"] = Entry.of(VERSION)
        root["torrent"] = Entry.of(identity.toByteArray())
        root["slots"] = Entry.list().apply {
            for ((piece, slot) in slots) items.add(
                Entry.list().apply {
                    for (n in listOf(piece, slot.number) + slot.ranges.toList()) items.add(Entry.of(n.toLong()))
                },
            )
        }
        val body = Bencode.encode(root)
        return body + Hasher.hash(body).toByteArray()
    }

    private fun decode(bytes: ByteArray): Map<Int, Slot>? {
        val size = bytes.size - Sha1Hash.SIZE
        if (size <= 0) return null
        if (!Hasher.hash(bytes, 0, size).toByteArray().contentEquals(bytes.copyOfRange(size, bytes.size))) return null
        val root = Bdecode.decodePrefixOrNull(bytes.copyOf(size), BdecodeLimits.METAINFO)?.node ?: return null
        if (root.type != BdecodeNode.Kind.DICT || root.dictFindIntValue("version", 0) != VERSION) return null
        val torrent = root.dictFindString("torrent")
        if (!torrent.isValid || !torrent.stringBytes().contentEquals(identity.toByteArray())) return null
        val list = root.dictFindList("slots")
        if (!list.isValid) return null
        val out = HashMap<Int, Slot>()
        val numbers = HashSet<Int>()
        for (i in 0 until list.listSize()) {
            val item = list.listAt(i)
            if (item.type != BdecodeNode.Kind.LIST || item.listSize() < 4 || item.listSize() % 2 != 0) return null
            val n = (0 until item.listSize()).map { at ->
                val value = item.listAt(at)
                if (value.type != BdecodeNode.Kind.INT || value.intValue() !in 0..Int.MAX_VALUE) return null
                value.intValue().toInt()
            }
            val piece = n[0]
            if (piece >= storage.numPieces || n[1] >= storage.numPieces || !numbers.add(n[1])) return null
            val ranges = ByteRanges()
            for (at in 2 until n.size step 2) {
                if (n[at] >= n[at + 1] || n[at + 1] > storage.pieceSize(piece)) return null
                ranges.add(n[at], n[at + 1])
            }
            if (out.put(piece, Slot(n[1], ranges)) != null) return null
        }
        return out
    }

    companion object {
        private const val VERSION = 1L
        private const val MAX_INDEX_SIZE = 64L * 1024 * 1024

        /** Different for every layout of files. Whose bytes they are is up to the hash check. */
        private fun identityOf(storage: FileStorage) = Hasher().apply {
            fun add(text: String) {
                val bytes = text.encodeToByteArray()
                update("${bytes.size}:".encodeToByteArray())
                update(bytes)
            }
            add(storage.name)
            add(storage.pieceLength.toString())
            for (file in storage.files) {
                add(file.path)
                add("${file.size} ${file.isPadFile} ${file.piecesRoot?.toHex()}")
            }
        }.final()
    }
}
