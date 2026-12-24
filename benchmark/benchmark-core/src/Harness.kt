package io.github.yuroyami.kitetorrent.benchmark

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Something to measure. [prepare] makes what it needs and gives the operation, which has to leave
 * everything as it found it, because it is repeated. Its result is only there so that the compiler
 * cannot leave out the work.
 */
class Benchmark(val name: String, val prepare: () -> () -> Any?)

/** Marks what [Benchmark.prepare] ends with. */
internal fun op(operation: () -> Any?): () -> Any? = operation

/**
 * What came out. Times are in nanoseconds for one operation, over all samples. The quartiles show how
 * much to trust the median, and [p99] and [max] matter for work that is done while holding a lock.
 */
class Measurement(
    val name: String,
    val median: Double,
    val low: Double,
    val high: Double,
    val p99: Double,
    val max: Double,
    val samples: Int,
    /** Bytes allocated by one operation, or null where that cannot be measured. */
    val allocated: Double?,
) {
    fun json(): String =
        "{\"name\":\"$name\",\"unit\":\"ns/op\",\"median\":${number(median)},\"low\":${number(low)},\"high\":${number(high)}," +
            "\"p99\":${number(p99)},\"max\":${number(max)},\"samples\":$samples,\"allocated\":${allocated?.let(::number)}}"

    private fun number(value: Double): String {
        val tenths = (value * 10).toLong()
        return "${tenths / 10}.${tenths % 10}"
    }

    override fun toString(): String =
        name.padEnd(58) + time(median).padStart(12) + time(p99).padStart(12) + (allocated?.let { "${it.toLong()} B" } ?: "").padStart(14)

    private fun time(ns: Double) = when {
        ns < 10_000 -> "${ns.toLong()} ns"
        ns < 10_000_000 -> "${(ns / 1000).toLong()} us"
        else -> "${(ns / 1_000_000).toLong()} ms"
    }

    companion object {
        /** From the time that each sample took for one operation. */
        fun of(name: String, samples: List<Double>, allocated: Double?): Measurement {
            val sorted = samples.sorted()
            fun at(share: Double) = sorted[((sorted.size - 1) * share).toInt()]
            return Measurement(name, at(0.5), at(0.25), at(0.75), at(0.99), sorted.last(), sorted.size, allocated)
        }
    }
}

/**
 * @param measureMs how long to measure each benchmark. A third of that goes before it, unmeasured, to
 *   let the runtime compile the code.
 * @param allocatedBytes the bytes that all threads have allocated so far, if the platform tells. Much of the work is not done by the one that asks for it.
 */
class Harness(private val measureMs: Int = 1000, private val allocatedBytes: (() -> Long)? = null) {

    fun run(benchmark: Benchmark): Measurement {
        val operation = benchmark.prepare()
        // Many short operations make one sample, because the clock is not that precise.
        val batch = warmUp(operation)
        val samples = ArrayList<Double>(1024)
        val begin = TimeSource.Monotonic.markNow()
        val limit = measureMs.milliseconds
        while (samples.size < MIN_SAMPLES || begin.elapsedNow() < limit) {
            val mark = TimeSource.Monotonic.markNow()
            repeat(batch) { sink = operation() }
            samples += mark.elapsedNow().inWholeNanoseconds.toDouble() / batch
        }
        return Measurement.of(benchmark.name, samples, allocatedBytes?.let { allocation(it, operation, batch) })
    }

    /** Not while the time is taken, because the list of samples allocates too. */
    private fun allocation(counter: () -> Long, operation: () -> Any?, batch: Int): Double {
        val before = counter()
        val nothing = counter() - before // what asking costs
        val start = counter()
        repeat(batch) { sink = operation() }
        return ((counter() - start - nothing).toDouble() / batch).coerceAtLeast(0.0)
    }

    /** The result is how many operations take about [SAMPLE_US]. */
    private fun warmUp(operation: () -> Any?): Int {
        val limit = (measureMs / 3).milliseconds
        val begin = TimeSource.Monotonic.markNow()
        var batch = 1
        while (true) {
            val mark = TimeSource.Monotonic.markNow()
            repeat(batch) { sink = operation() }
            val took = mark.elapsedNow().inWholeMicroseconds
            if (took < SAMPLE_US && batch < 1_000_000) batch *= 2 else if (took > 4 * SAMPLE_US && batch > 1) batch /= 2
            if (begin.elapsedNow() >= limit && (took >= SAMPLE_US || batch >= 1_000_000)) return batch
            if (begin.elapsedNow() >= limit * 10) return batch
        }
    }

    private companion object {
        const val MIN_SAMPLES = 5
        const val SAMPLE_US = 200L
        var sink: Any? = null
    }
}
