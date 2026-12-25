package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The types of the core that say that they can be read from several threads. */
class SharedReadTest {
    @Test
    fun settingsCanBeReadWhileTheyAreWritten() = runBlocking {
        val pack = SettingsPack().apply { setInt(IntSetting.CONNECTIONS_LIMIT, 1) }
        withContext(Dispatchers.Default) {
            launch {
                for (n in 1..20_000) {
                    pack.setInt(IntSetting.CONNECTIONS_LIMIT, n)
                    if (n % 2 == 0) pack.setInt(IntSetting.CONNECTION_SPEED, n) else pack.clear(IntSetting.CONNECTION_SPEED)
                }
            }
            repeat(3) {
                launch {
                    var last = 0
                    while (last < 20_000) {
                        val now = pack.getInt(IntSetting.CONNECTIONS_LIMIT)
                        assertTrue(now >= last, "$now after $last")
                        last = now
                        assertTrue(pack.size in 1..2)
                    }
                }
            }
        }
    }

    @Test
    fun aDecodedDocumentCanBeReadByMany() = runBlocking {
        val root = Entry.dict()
        for (n in 0 until 200) root.map["key$n"] = Entry.Int(n.toLong())
        val bytes = Bencode.encode(root)
        withContext(Dispatchers.Default) {
            repeat(200) {
                val document = Bdecode.decodeExact(bytes).node
                repeat(4) { launch { for (n in 0 until 200) assertEquals(n.toLong(), document.dictFindIntValue("key$n")) } }
            }
        }
    }
}
