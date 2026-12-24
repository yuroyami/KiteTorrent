package io.github.yuroyami.kitetorrent.benchmark

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HarnessTest {
    @Test
    fun aMeasurementTakesTheMiddleAndNotTheMean() {
        val result = Measurement.of("x", listOf(5.0, 1.0, 1000.0, 3.0, 4.0), 12.0)
        assertEquals(4.0, result.median)
        assertEquals(1000.0, result.max)
        assertTrue("\"median\":4.0" in result.json() && "\"allocated\":12.0" in result.json())
    }

    @Test
    fun moreWorkTakesLonger() {
        fun busy(rounds: Int) = Harness(30).run(Benchmark("busy") { op { var x = 1L; repeat(rounds) { x = x * 31 + it }; x } })
        assertTrue(busy(200_000).median > busy(2_000).median * 5)
    }

    /**
     * Each one runs briefly, so that none of them is out of date without anybody noticing. What this
     * prints is also the way to get numbers from an Apple simulator.
     */
    @Test
    fun everyBenchmarkRuns() {
        val all = coreBenchmarks(listOf(10_000))
        assertEquals(all.size, all.map { it.name }.toSet().size)
        for (benchmark in all) println(Harness(10).run(benchmark))
    }
}
