@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kitetorrent.session.disk

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.io.IOException
import platform.posix.RLIMIT_FSIZE
import platform.posix.SIGXFSZ
import platform.posix.SIG_IGN
import platform.posix.getrlimit
import platform.posix.rlimit
import platform.posix.setrlimit
import platform.posix.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A limit for the size of files stops a write in the middle, as a full disk does. */
class FullDiskTest {
    @Test
    fun aWriteThatStopsInTheMiddleIsAnError(): Unit = TempDirectory().use { directory ->
        memScoped {
            signal(SIGXFSZ, SIG_IGN)
            val limit = alloc<rlimit>()
            getrlimit(RLIMIT_FSIZE, limit.ptr)
            val before = limit.rlim_cur
            val file = openFile(directory / "f", readOnly = false)
            try {
                limit.rlim_cur = 15_000.convert()
                assertEquals(0, setrlimit(RLIMIT_FSIZE, limit.ptr))
                file.writeAt(0, ByteArray(10_000), 0, 10_000)
                assertFailsWith<IOException> { file.writeAt(10_000, ByteArray(10_000), 0, 10_000) }
            } finally {
                limit.rlim_cur = before
                setrlimit(RLIMIT_FSIZE, limit.ptr)
                file.close()
            }
        }
    }
}
