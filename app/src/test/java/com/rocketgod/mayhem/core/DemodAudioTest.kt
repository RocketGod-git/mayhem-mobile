package com.rocketgod.mayhem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class DemodAudioTest {
    private class Run(val out: ShortArray, val peak: Int)

    private fun run(exact: Boolean, gain: Float, open: Boolean = true): Run {
        val rate = if (exact) 48_000.0 else 50_000.0
        val n = (rate * 0.5).toInt()
        val out = ArrayList<Short>()
        val d = DemodAudio { b, k -> for (i in 0 until k) out.add(b[i]) }
        d.plan(exact, rate)
        d.gain = gain; d.open = open
        for (i in 0 until n) d.push((8000.0 * sin(2 * PI * 1000.0 * i / rate)).toFloat())
        d.flush()
        return Run(out.toShortArray(), d.peak)
    }

    private fun rms(a: ShortArray): Double {
        // skip the converter's start-up transient
        val from = a.size / 10
        var s = 0.0
        for (i in from until a.size) s += a[i].toDouble() * a[i]
        return sqrt(s / (a.size - from))
    }

    private fun checkPath(exact: Boolean) {
        val unity = run(exact, 1f)
        assertTrue("the tone comes through at gain 1", rms(unity.out) > 5000.0)

        val muted = run(exact, 0f)
        assertEquals(unity.out.size, muted.out.size)
        assertTrue("gain 0 is silence", muted.out.all { it.toInt() == 0 })
        assertTrue("the level is read before the gain", muted.peak > 7900)

        val loud = run(exact, 1.5f)
        assertEquals(1.5, rms(loud.out) / rms(unity.out), 0.005)

        val gated = run(exact, 1.5f, open = false)
        assertTrue("a closed squelch is silence at any gain", gated.out.all { it.toInt() == 0 })
    }

    @Test fun gainAppliedOnceAtAnExactRate() = checkPath(exact = true)

    @Test fun gainAppliedOnceThroughTheRateConverter() = checkPath(exact = false)
}
