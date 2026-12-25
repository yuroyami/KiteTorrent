package io.github.yuroyami.kitetorrent.benchmark

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/** `benchmark.py` links a program with this and runs it in the simulator. `KITE_FILTER` and `KITE_MS` are as in Node. */
fun coreOnly(): Unit = runCore(variable("KITE_FILTER"), variable("KITE_MS"), ::println)

@OptIn(ExperimentalForeignApi::class)
private fun variable(name: String) = getenv(name)?.toKString()
