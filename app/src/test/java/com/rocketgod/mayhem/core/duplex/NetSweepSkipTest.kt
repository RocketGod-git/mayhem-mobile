package com.rocketgod.mayhem.core.duplex

import com.rocketgod.mayhem.core.TxBands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class NetSweepSkipTest {
    // A PlutoSDR for NetSweep: records every tuneBoth and streams blocks holding the tone from its own thread, as the
    // engine's IQ tap does.
    private class FakeRadio : SweepRadio {
        val tunes: MutableList<Long> = Collections.synchronizedList(ArrayList())
        @Volatile override var blocksOut = 0L
        override fun tuneBoth(hz: Long): Long { tunes += hz; return blocksOut }
    }

    private class Result(val pts: List<SweepPoint>, val tunes: List<Long>, val seen: List<Int>, val start: Long?, val skipped: List<Int>)

    private fun sweep(freqs: LongArray, allowProtected: Boolean): Result {
        val radio = FakeRadio()
        val s = NetSweep(radio, SWEEP_RATE)
        val n = 4096
        val block = ByteArray(2 * n)
        for (k in 0 until n) {
            val a = 2 * PI * TONE_OFFSET * k / SWEEP_RATE
            block[2 * k] = (128 + (60 * cos(a)).roundToInt()).toByte(); block[2 * k + 1] = (128 + (60 * sin(a)).roundToInt()).toByte()
        }
        val pumping = AtomicBoolean(true)
        val pump = Thread { while (pumping.get()) { radio.blocksOut++; s.feed(block, block.size); Thread.sleep(0, 200_000) } }.apply { isDaemon = true; start() }
        val skip = sweepSkip { allowProtected }
        val seen = ArrayList<Int>()
        try {
            val pts = s.run(freqs, skip) { _, i -> seen += i }
            return Result(pts, radio.tunes.toList(), seen, sweepStart(freqs, skip), s.skipped)
        } finally { pumping.set(false); pump.join() }
    }

    private fun inBand(hz: Long) = TxBands.blocked(hz + TONE_OFFSET) != null

    @Test fun protectedOffNeverTunesIntoGnssL1AndKeepsOnePointAStep() {
        val freqs = sweepFreqs(1_540_000_000L, 1_630_000_000L, 31)
        val r = sweep(freqs, allowProtected = false)
        val left = freqs.filter { inBand(it) }
        assertTrue(left.isNotEmpty() && left.size < freqs.size)
        assertEquals(emptyList<Long>(), r.tunes.filter { inBand(it) })
        assertEquals(freqs.filter { !inBand(it) }, r.tunes)
        assertEquals(freqs.size, r.pts.size)
        assertEquals(freqs.indices.toList(), r.seen)
        assertEquals(freqs.toList(), r.pts.map { it.hz })
        for ((i, p) in r.pts.withIndex()) assertEquals("point $i at ${freqs[i]}", inBand(freqs[i]), p.db.isNaN())
        assertEquals(freqs.indices.filter { inBand(freqs[it]) }, r.skipped)
        assertEquals(freqs[0], r.start)
        assertEquals("${left.size} steps in protected bands left out (GNSS L1/E1/G1). Allow protected bands in Settings to include them.", leftOutNote(left))
    }

    @Test fun protectedOnTunesAndMeasuresEveryStep() {
        val freqs = sweepFreqs(1_540_000_000L, 1_630_000_000L, 31)
        val r = sweep(freqs, allowProtected = true)
        assertEquals(freqs.toList(), r.tunes)
        assertEquals(freqs.size, r.pts.size)
        assertTrue(r.pts.all { it.db.isFinite() })
        assertEquals(emptyList<Int>(), r.skipped)
    }

    @Test fun aSweepWhollyInsideAProtectedBandDoesNotStart() {
        val freqs = sweepFreqs(1_565_000_000L, 1_600_000_000L, 21)
        val r = sweep(freqs, allowProtected = false)
        assertNull(r.start)
        assertEquals(emptyList<Long>(), r.tunes)
        assertEquals(freqs.size, r.pts.size)
        assertTrue(r.pts.all { it.db.isNaN() })
    }

    @Test fun theToneStartsAtTheFirstStepOutsideAProtectedBand() {
        val freqs = sweepFreqs(1_570_000_000L, 1_640_000_000L, 15)
        val r = sweep(freqs, allowProtected = false)
        assertEquals(freqs.first { !inBand(it) }, r.start)
        assertEquals(r.start, r.tunes.first())
        assertTrue(r.start!! + TONE_OFFSET >= 1_610_000_000L)
    }
}
