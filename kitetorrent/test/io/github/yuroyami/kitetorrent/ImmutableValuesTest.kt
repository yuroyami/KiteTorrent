package io.github.yuroyami.kitetorrent

import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.DhKeyExchange
import io.github.yuroyami.kitetorrent.crypto.Ed25519
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.dht.DhtItem
import io.github.yuroyami.kitetorrent.dht.ImmutableItem
import io.github.yuroyami.kitetorrent.dht.MutableItem
import io.github.yuroyami.kitetorrent.extensions.UtPex
import io.github.yuroyami.kitetorrent.peer.IpFilter
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.settings.BoolSettingDefaults
import io.github.yuroyami.kitetorrent.settings.IntSettingDefaults
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import io.github.yuroyami.kitetorrent.settings.StringSettingDefaults
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.LoadTorrent
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Nobody can change a value from outside, neither through what it was made of nor through what it returns. */
class ImmutableValuesTest {
    private fun ByteArray.ruin() = indices.forEach { this[it] = (this[it] + 1).toByte() }

    /** Change [list], which its type does not allow, but which a cast or Java can try. */
    private fun ruin(list: Any?) {
        runCatching { @Suppress("UNCHECKED_CAST") (list as MutableList<Any?>).clear() }
        runCatching { @Suppress("UNCHECKED_CAST") val open = list as MutableList<Any?>; open[0] = null }
        runCatching { @Suppress("UNCHECKED_CAST") (list as MutableMap<Any?, Any?>).clear() }
        runCatching { @Suppress("UNCHECKED_CAST") (list as MutableSet<Any?>).clear() }
    }

    private fun ruin(item: DhtItem) {
        item.bencodedValue.ruin()
        (item.value as? Entry.Dict)?.map?.clear()
        if (item is MutableItem) {
            item.publicKey.ruin()
            item.salt.ruin()
            item.signature?.ruin()
            item.signingBuffer().ruin()
        }
    }

    @Test
    fun aDhtItemStaysWhatWasSigned() {
        val (publicKey, secretKey) = Ed25519.createKeypair(ByteArray(32) { it.toByte() })
        val salt = "salt".encodeToByteArray()
        val value = Entry.dict().apply { this["a"] = Entry.of(1L) }
        val made = MutableItem.of(value, publicKey, 1, salt)
        val signed = made.sign(secretKey)
        val signature = signed.signature!!
        val node = Bdecode.decodeExact(Bencode.encode(value)).node
        val others = listOf(MutableItem.received(node, publicKey, 1, signature, salt)!!, made.withSignature(signature))
        val target = signed.target
        val stored = hashMapOf<DhtItem, Int>(signed to 1)

        value["a"] = Entry.of(2L)
        for (bytes in listOf(publicKey, salt, signature)) bytes.ruin()
        assertEquals(false, made.isSigned)
        for (item in others + signed) {
            ruin(item)
            assertTrue(item.verify())
            assertEquals(target, item.target)
            assertEquals("d1:ai1ee", item.bencodedValue.decodeToString())
            assertEquals(1L, item.value["a"].integer())
        }
        assertEquals(1, stored[signed])
    }

    @Test
    fun anImmutableItemStaysAtItsTarget() {
        val value = Entry.dict().apply { this["a"] = Entry.of(1L) }
        val bytes = Bencode.encode(value)
        val target = Hasher.hash(bytes)
        val items = listOf(ImmutableItem.of(value), ImmutableItem.fromBencoded(bytes), ImmutableItem.of(Bdecode.decodeExact(bytes).node))
        value["a"] = Entry.of(2L)
        bytes.ruin()
        for (item in items) {
            ruin(item)
            assertEquals(target, item.target)
            assertEquals(target, Hasher.hash(item.bencodedValue))
            assertEquals(1L, item.value["a"].integer())
        }
    }

    private fun torrentFile() = Bencode.encode(Entry.dict().apply {
        this["announce-list"] = Entry.list().apply { items.add(Entry.list().apply { items.add(Entry.of("http://t/a")) }) }
        this["nodes"] = Entry.list().apply { items.add(Entry.list().apply { items.add(Entry.of("node")); items.add(Entry.of(1L)) }) }
        this["url-list"] = Entry.list().apply { items.add(Entry.of("http://w/")) }
        this["info"] = Entry.dict().apply {
            this["name"] = Entry.of("n")
            this["length"] = Entry.of(5L)
            this["piece length"] = Entry.of(16384L)
            this["pieces"] = Entry.of(ByteArray(20) { 7 })
        }
    })

    @Test
    fun aTorrentKeepsItsMetadata() {
        val file = torrentFile()
        val torrent = TorrentInfo.parse(file)
        file.ruin()
        torrent.infoBytes.ruin()
        torrent.infoBytes(0, 10).ruin()
        torrent.pieceHashV1(0)!!.toByteArray().ruin()
        for (list in listOf(torrent.trackers, torrent.trackers[0], torrent.webSeeds, torrent.dhtNodes, torrent.files)) ruin(list)
        assertEquals(torrent.infoHashV1, Hasher.hash(torrent.infoBytes))
        assertEquals(torrent.infoSize, torrent.infoBytes.size)
        assertContentEquals(torrent.infoBytes.copyOfRange(3, 13), torrent.infoBytes(3, 10))
        assertEquals(Sha1Hash.of(ByteArray(20) { 7 }), torrent.pieceHashV1(0))
        assertEquals(listOf(listOf("http://t/a")), torrent.trackers)
        assertEquals(listOf("http://w/"), torrent.webSeeds)
        assertEquals(listOf(HostPort("node", 1)), torrent.dhtNodes)
        assertEquals(1, torrent.numFiles)

        val files = arrayListOf(FileEntry("t/a", 3, 0))
        val storage = FileStorage.of("t", 16384, files)
        files.clear()
        assertEquals(1, storage.numFiles)
    }

    @Test
    fun aSnapshotStaysAsItWasTaken() {
        val pieces = Bitfield(4)
        val blocks = Bitfield(2)
        val tier = arrayListOf("http://t/a")
        val trackers = arrayListOf<List<String>>(tier)
        val seeds = arrayListOf("http://w/")
        val priorities = arrayListOf(1, 2)
        val names = hashMapOf(0 to "x")
        val unfinished = hashMapOf(1 to blocks)
        fun expected() = ResumeSnapshot(
            trackers = listOf(listOf("http://t/a")), webSeeds = listOf("http://w/"), filePriorities = listOf(1, 2), piecePriorities = listOf(1, 2),
            havePieces = Bitfield(4), unfinishedPieces = mapOf(1 to Bitfield(2)), renamedFiles = mapOf(0 to "x"),
        )
        val snapshot = ResumeSnapshot(
            trackers = trackers, webSeeds = seeds, filePriorities = priorities, piecePriorities = priorities,
            havePieces = pieces, unfinishedPieces = unfinished, renamedFiles = names,
        )
        val hash = snapshot.hashCode()
        pieces.setAll()
        blocks.setAll()
        tier += "http://t/b"
        for (list in listOf(trackers, seeds, priorities, names, unfinished)) ruin(list)
        with(snapshot) {
            for (list in listOf(this.trackers, this.trackers!![0], webSeeds, filePriorities, piecePriorities, renamedFiles, unfinishedPieces)) ruin(list)
            assertFailsWith<IllegalStateException> { havePieces.setBit(0) }
            assertFailsWith<IllegalStateException> { unfinishedPieces[1]!!.clear() }
        }
        assertEquals(expected(), snapshot)
        assertEquals(hash, snapshot.hashCode())
        assertEquals(expected().hashCode(), hash)
        assertEquals(snapshot, snapshot.copy())
        val paused = snapshot.copy(isPaused = true)
        assertNotEquals(snapshot, paused)
        assertEquals(snapshot, paused.copy(isPaused = false))
    }

    @Test
    fun aFrozenBitfieldCannotBeChangedAndItsCopyCan() {
        val original = Bitfield(10).also { it.setBit(3) }
        val frozen = original.frozen()
        original.setAll()
        val changes = listOf<Bitfield.() -> Unit>(
            { setBit(1) }, { clearBit(3) }, { setBit(1, true) }, { setBit(3, false) }, { setAll() }, { clearAll() }, { clear() }, { resize(20) }, { resize(0) },
            { assign(ByteArray(2), 10) },
        )
        for (change in changes) assertFailsWith<IllegalStateException> { frozen.change() }
        assertEquals("0001000000", frozen.toString())
        val copy = frozen.copy()
        for (change in changes) copy.change()
        assertEquals("0001000000", frozen.toString())
    }

    @Test
    fun addressesAndKeysStayAsTheyAre() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val address = PeerAddress.of(bytes)
        val peer = UtPex.PexPeer(bytes, 5)
        val known = hashSetOf<Any>(address, peer)
        val filter = IpFilter().apply { addRule("1.2.3.4", "1.2.3.9", IpFilter.BLOCKED) }
        val range = filter.exportFilterV4()[1]
        bytes.ruin()
        address.bytes.ruin()
        peer.ip.ruin()
        range.first.ruin()
        range.last.ruin()
        assertEquals("1.2.3.4", address.toString())
        assertEquals("1.2.3.4:5", peer.hostPort)
        assertTrue(address in known && peer in known)
        assertEquals(filter.exportFilterV4()[1], range)
        assertContentEquals(byteArrayOf(1, 2, 3, 9), range.last)

        val exchange = DhKeyExchange.random()
        val key = exchange.publicKey
        exchange.publicKey.ruin()
        assertContentEquals(key, exchange.publicKey)
    }

    @Test
    fun aMagnetLinkStaysAsItWasRead() {
        val link = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:${"ab".repeat(20)}&tr=http://t/a&ws=http://w/&x.pe=1.2.3.4:5&dht=node:1&so=1,3")
        val before = MagnetUri.makeMagnetUri(link.infoHashV1, trackers = link.trackers, webSeeds = link.webSeeds, dhtNodes = link.dhtNodes, peers = link.peers)
        for (list in listOf(link.trackers, link.trackerTiers, link.webSeeds, link.peers, link.dhtNodes, link.selectOnly)) ruin(list)
        assertEquals(before, MagnetUri.makeMagnetUri(link.infoHashV1, trackers = link.trackers, webSeeds = link.webSeeds, dhtNodes = link.dhtNodes, peers = link.peers))
        assertEquals(setOf(1, 3), link.selectOnly)
    }

    @Test
    fun nobodyChangesTheDefaultsOfOthers() {
        val before = SettingsPack.defaults().let { pack -> buildMap { pack.forEach { name, value -> put(name, value) } } }
        val names = SettingsPack.nameForSetting(StringSetting.USER_AGENT)
        for (list in listOf(StringSettingDefaults.DEFAULTS, StringSettingDefaults.NAMES, IntSettingDefaults.NAMES, BoolSettingDefaults.NAMES)) ruin(list)
        assertEquals(names, SettingsPack.nameForSetting(StringSetting.USER_AGENT))
        ruin(IntSettingDefaults.DEFAULTS)
        ruin(BoolSettingDefaults.DEFAULTS)
        val after = SettingsPack.defaults().let { pack -> buildMap { pack.forEach { name, value -> put(name, value) } } }
        assertEquals(before, after)
    }

    @Test
    fun aLoadedTorrentStaysAsItIs() {
        val file = Bencode.encode(Entry.dict().apply {
            this["announce"] = Entry.of("http://t/a")
            this["info"] = Entry.dict().apply {
                this["length"] = Entry.of(5L)
                this["name"] = Entry.of("n")
                this["piece length"] = Entry.of(16384L)
                this["pieces"] = Entry.of(ByteArray(20))
            }
        })
        val loaded = LoadTorrent.loadTorrentBuffer(file)
        ruin(loaded.trackers)
        ruin(loaded.trackerTiers)
        assertEquals(listOf("http://t/a") to listOf(0), loaded.trackers to loaded.trackerTiers)

        assertContentEquals(loaded.torrent.infoBytes.copyOfRange(2, 5), loaded.torrent.infoBytes(2, 3))
        for ((offset, length) in listOf(-1 to 1, 0 to -1, 10 to Int.MAX_VALUE, loaded.torrent.infoSize to 1)) {
            assertFailsWith<IndexOutOfBoundsException> { loaded.torrent.infoBytes(offset, length) }
        }
        assertEquals(ResumeSnapshot(loaded.torrent), ResumeSnapshot(LoadTorrent.loadTorrent(file)))
    }
}
