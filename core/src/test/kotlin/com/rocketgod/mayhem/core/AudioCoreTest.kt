package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.core.audio.AudioPlan
import com.rocketgod.mayhem.core.audio.AudioRateConverter
import com.rocketgod.mayhem.core.ham.ChannelDecimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the audio rate plan and the decimator split that moved into the shared core. */
class AudioCoreTest {
    @Test
    fun plansAtTheKnownRatesLandOnFortyEightKilohertz() {
        for (rate in intArrayOf(1_920_000, 2_400_000)) {
            assertTrue("$rate WFM", AudioPlan.of(rate, wfm = true).exact)
            assertTrue("$rate narrow", AudioPlan.of(rate, wfm = false).exact)
        }
        assertFalse(AudioPlan.of(1_800_000, wfm = true).exact)
        assertFalse(AudioPlan.of(1_800_000, wfm = false).exact)
    }

    @Test
    fun decimatorSplitRoundsDownToAFactorableRatio() {
        for (want in intArrayOf(1, 7, 8, 40, 96)) {
            val (cic, fir) = ChannelDecimator.split(want)
            val product = cic * fir
            assertTrue("$want -> $product", product <= want)
            assertTrue("$want -> $product", want / product < 2)
        }
    }

    @Test
    fun converterAtTheSameRateIsABitForBitCopy() {
        val converter = AudioRateConverter(48_000.0, 48_000.0)
        assertTrue(converter.exact)
        val input = FloatArray(128) { it * 0.5f }
        val output = FloatArray(converter.maxOut(input.size))
        val written = converter.process(input, input.size, output)
        assertEquals(input.size, written)
        for (i in input.indices) assertEquals(input[i], output[i])
    }

    @Test
    fun sincResamplerProducesTheResampledCount() {
        val resampler = com.rocketgod.mayhem.core.ham.SincResampler(48_000.0, 24_000.0, ch = 1)
        val input = FloatArray(1_024) { 1.0f }
        val output = FloatArray(1_024)
        val written = resampler.process(input, input.size, output)
        assertTrue("wrote $written", written > 400)
        assertTrue("wrote $written", written < 520)
    }
}
