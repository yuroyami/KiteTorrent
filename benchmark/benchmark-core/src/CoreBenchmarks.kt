package io.github.yuroyami.kitetorrent.benchmark

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.DhKeyExchange
import io.github.yuroyami.kitetorrent.crypto.Ed25519
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.crypto.Rc4
import io.github.yuroyami.kitetorrent.crypto.Sha512
import io.github.yuroyami.kitetorrent.dht.DhtStorage
import io.github.yuroyami.kitetorrent.dht.RoutingTable
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.Merkle
import io.github.yuroyami.kitetorrent.torrent.MerkleTree
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import kotlin.random.Random

/**
 * All benchmarks of the core.
 *
 * @param pieces the sizes of the torrents for the piece picker.
 */
fun coreBenchmarks(pieces: List<Int> = listOf(10_000, 100_000, 1_000_000)): List<Benchmark> =
    crypto() + bencode() + protocol() + merkle() + dht() + pickerBenchmarks(pieces)

private const val PIECE = 256 * 1024

/** A torrent of [files] files with [pieces] pieces in all. */
fun manyFiles(files: Int, pieces: Int): FileStorage {
    val total = pieces.toLong() * PIECE
    val each = total / files
    return FileStorage.of("t", PIECE, List(files) { n ->
        FileEntry(path = "t/directory${n / 100}/file$n.bin", size = if (n == files - 1) total - each * n else each, offset = each * n)
    })
}

private fun torrent(files: Int, pieces: Int): ByteArray {
    val storage = manyFiles(files, pieces)
    val create = CreateTorrent(storage, TorrentFormat.V1)
    val random = Random(1)
    for (piece in 0 until storage.numPieces) create.setHash(piece, Sha1Hash.of(random.nextBytes(20)))
    return create.generateBuffer()
}

private fun crypto() = listOf(
    Benchmark("crypto/sha1/16KiB") { val data = Random(1).nextBytes(16384); op { Hasher.hash(data) } },
    Benchmark("crypto/sha256/16KiB") { val data = Random(1).nextBytes(16384); op { Hasher256.hash(data) } },
    Benchmark("crypto/sha512/16KiB") { val data = Random(1).nextBytes(16384); op { Sha512.hash(data) } },
    Benchmark("crypto/rc4/16KiB") {
        val data = Random(1).nextBytes(16384)
        val rc4 = Rc4(Random(2).nextBytes(20))
        op { rc4.process(data) }
    },
    Benchmark("crypto/dh-exchange") {
        val remote = DhKeyExchange.fromSecret(Random(1).nextBytes(20)).publicKey
        val secret = Random(2).nextBytes(20)
        op { DhKeyExchange.fromSecret(secret).computeSecret(remote) }
    },
    Benchmark("crypto/ed25519-sign") {
        val (public, private) = Ed25519.createKeypair(Random(1).nextBytes(32))
        val message = Random(2).nextBytes(100)
        op { Ed25519.sign(message, public, private) }
    },
    Benchmark("crypto/ed25519-verify") {
        val (public, private) = Ed25519.createKeypair(Random(1).nextBytes(32))
        val message = Random(2).nextBytes(100)
        val signature = Ed25519.sign(message, public, private)
        op { check(Ed25519.verify(signature, message, public)) }
    },
)

private fun bencode() = listOf(1 to 10_000, 10_000 to 10_000).flatMap { (files, pieces) ->
    listOf(
        Benchmark("bencode/decode/files=$files/pieces=$pieces") { val bytes = torrent(files, pieces); op { Bdecode.decodeExact(bytes) } },
        Benchmark("torrent/parse/files=$files/pieces=$pieces") { val bytes = torrent(files, pieces); op { TorrentInfo.parse(bytes) } },
    )
} + listOf(10, 100, 10_000, 100_000).map { keys ->
    Benchmark("bencode/encode/keys=$keys") {
        // half of the keys are longer in UTF-8 than they look
        val entry = Entry.dict().apply { for (n in 0 until keys) this[if (n % 2 == 0) "key${n * 7919L % keys}" else "ключ$n"] = Entry.of(n.toLong()) }
        op { Bencode.encode(entry) }
    }
} + listOf(1_000, 100_000, 1_000_000).map { tokens ->
    // the shortest values there are, so this is the most memory for the size of the input
    Benchmark("bencode/decode/tokens=$tokens") {
        val bytes = "l".encodeToByteArray() + ByteArray((tokens - 1) * 2) { if (it % 2 == 0) '0'.code.toByte() else ':'.code.toByte() } + "e".encodeToByteArray()
        op { Bdecode.decodeExact(bytes, BdecodeLimits.METAINFO) }
    }
} + listOf(
    Benchmark("resume/write/files=10000/pieces=100000") { val state = resumeData(); op { ResumeData.write(state) } },
    Benchmark("resume/read/files=10000/pieces=100000") { val bytes = ResumeData.write(resumeData()); op { ResumeData.read(bytes) } },
)

private fun resumeData() = ResumeSnapshot(
    infoHashV1 = Sha1Hash.of(ByteArray(20) { 1 }),
    havePieces = Bitfield(100_000).also { for (i in 0 until 100_000 step 2) it.setBit(i) },
    filePriorities = List(10_000) { it % 8 },
    piecePriorities = List(100_000) { it % 8 },
    unfinishedPieces = (1 until 200 step 2).associateWith { Bitfield(16).also { b -> b.setBit(3) } },
)

/** A frame without its length, as the reader hands it over. */
private fun ByteArray.drop4() = copyOfRange(4, size)

private fun protocol() = listOf(
    Benchmark("wire/encode/piece") { val block = ByteArray(16384); op { PeerMessage.Piece(1, 0, block).encode() } },
    Benchmark("wire/decode/piece") { val bytes = PeerMessage.Piece(1, 0, ByteArray(16384)).encode().drop4(); op { PeerMessage.decode(bytes) } },
    Benchmark("wire/encode/have") { op { PeerMessage.Have(77).encode() } },
    Benchmark("wire/decode/request") { val bytes = PeerMessage.Request(1, 0, 16384).encode().drop4(); op { PeerMessage.decode(bytes) } },
)

private fun merkle(): List<Benchmark> {
    val blocks = 16 * 4096 // 1 GiB in pieces of 256 KiB
    fun leaves() = Random(1).let { random -> List(blocks) { Sha256Hash.of(random.nextBytes(32)) } }
    fun tree(leaves: List<Sha256Hash>) =
        MerkleTree(blocks, 16, Merkle.fileRoot(leaves)).also { it.fillFromLeaves(leaves) }
    return listOf(
        Benchmark("merkle/verify-piece/blocks=$blocks") {
            val leaves = leaves()
            val tree = tree(leaves)
            val piece = leaves.subList(160, 176)
            op { check(tree.verifyPieceLeaves(10, piece)) }
        },
        Benchmark("merkle/serve-hashes/blocks=$blocks") {
            val tree = tree(leaves())
            op { checkNotNull(tree.getHashes(tree.blocksPerPieceLog, 512, 512, 11)) }
        },
        Benchmark("merkle/check-hashes/blocks=$blocks") {
            // 512 hashes of pieces, and the proof for them, as a peer sends them
            val tree = tree(leaves())
            val hashes = checkNotNull(tree.getHashes(tree.blocksPerPieceLog, 512, 512, 11))
            op { check(Merkle.verifyProof(tree.root(), hashes.take(512), 512, hashes.drop(512))) }
        },
    )
}

private fun dht(): List<Benchmark> {
    fun id(random: Random): Sha1Hash = Sha1Hash.of(random.nextBytes(20))
    fun host(n: Int) = "${1 + n % 220}.${n / 220 % 250}.${n / 55_000 % 250}.7"
    fun table(random: Random) = RoutingTable(id(random), 8).also { for (n in 0 until 20_000) it.nodeSeen(id(random), host(n), 6881, 50) }
    return listOf(
        Benchmark("dht/node-seen/flood") {
            val random = Random(1)
            val table = table(random)
            val ids = List(4096) { id(random) }
            var n = 0
            op { n++; table.nodeSeen(ids[n and 4095], host(n and 0xffff), 6881, 50) }
        },
        Benchmark("dht/find-node") {
            val random = Random(1)
            val table = table(random)
            val targets = List(64) { id(random) }
            var n = 0
            op { table.findNode(targets[n++ and 63], 8) }
        },
        Benchmark("dht/announce/flood") {
            val random = Random(1)
            val storage = DhtStorage()
            val hashes = List(1024) { id(random) }
            var n = 0
            op { n++; storage.announcePeer(hashes[n and 1023], Endpoint(PeerAddress.of(random.nextBytes(4)), 6881), 100) }
        },
    )
}
