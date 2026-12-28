package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.core.audio.DriftResampler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/** Guards the DSP pieces that moved into the shared core with deterministic vectors. */
class DspCoreTest {
    @Test
    fun fftFindsTheToneBin() {
        val n = 64
        val bin = 3
        val re = FloatArray(n) { cos(2 * PI * bin * it / n).toFloat() }
        val im = FloatArray(n)
        Dsp.fft(re, im)

        val mags = FloatArray(n) { sqrt(re[it] * re[it] + im[it] * im[it]) }
        val peak = mags.indices.maxBy { mags[it] }
        assertEquals(bin, peak)
        assertTrue(mags[peak] > 0.4f * n)
        val offBin = (0 until n).filter { it != bin && it != n - bin }.maxOf { mags[it] }
        assertTrue("off-bin magnitude $offBin", offBin < 1e-2f)
    }

    @Test
    fun driftResamplerIsIdentityAtRatioOne() {
        val resampler = DriftResampler()
        val input = ShortArray(480) { (it * 7 - 1600).toShort() }
        val output = ShortArray(resampler.maxOut(input.size))
        val written = resampler.process(input, input.size, output)

        assertEquals(input.size, written)
        assertEquals(0, output[0].toInt()) // one-sample history is empty on the first block
        for (i in 1 until written) assertEquals(input[i - 1], output[i])
    }

    @Test
    fun packetLogKeepsTheNewestLinesAndItsTotal() {
        val log = PacketLog(cap = 3)
        log.add("a")
        log.add("b")
        log.add("c")
        log.add("d")

        assertEquals(listOf("d", "c", "b"), log.lines.value)
        assertEquals(4, log.count.value)
        assertEquals(4, log.snapshot.value.total)

        log.restore(listOf("old"), 10)
        assertEquals(listOf("old"), log.lines.value)
        assertEquals(10, log.count.value)
    }

    @Test
    fun discFilterRemovesDc() {
        val filter = DiscFilter(cutoffHz = 3_000.0, rate = 48_000.0)
        var y = 0.0
        repeat(20_000) { y = filter.push(1.0) }
        assertTrue("DC left $y", abs(y) < 1e-3)
    }
}
