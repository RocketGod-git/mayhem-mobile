package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.core.analyzer.Frame
import com.rocketgod.mayhem.core.analyzer.IqFormat
import com.rocketgod.mayhem.core.analyzer.OpenOpts
import com.rocketgod.mayhem.core.analyzer.Run
import com.rocketgod.mayhem.core.analyzer.bestFrame
import com.rocketgod.mayhem.core.analyzer.bestShift
import com.rocketgod.mayhem.core.analyzer.bytesReader
import com.rocketgod.mayhem.core.analyzer.decodeValues
import com.rocketgod.mayhem.core.analyzer.encodeF
import com.rocketgod.mayhem.core.analyzer.framesOf
import com.rocketgod.mayhem.core.analyzer.hexDiff
import com.rocketgod.mayhem.core.analyzer.informative
import com.rocketgod.mayhem.core.analyzer.openRaw
import com.rocketgod.mayhem.core.analyzer.parseWav
import com.rocketgod.mayhem.core.analyzer.sliceRuns
import com.rocketgod.mayhem.core.analyzer.wavHeader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the analyzer helpers that moved into the shared core: the frame choice, the file formats, the window reads,
 * the line slicing and the hex comparison. Every case is built from hand-made bytes, so the numbers come from the
 * code and not from a capture.
 */
class AnalyzerCoreTest {
    /** A data frame: it changes often and does not repeat with a period of 8 bits or less. */
    private val data = "1101001110010110"

    /** The same frame three bits longer. */
    private val dataLong = "110100111001011010101101"

    @Test
    fun frameBitsTellDataFromWakeUpPatterns() {
        assertFalse(informative("0000000000")) // one level held all the time
        assertFalse(informative("1010101010")) // a short pattern over and over
        assertTrue(informative(data))
        assertTrue(informative(dataLong))

        val wake = Frame(0, 16, "1010101010101010")
        val info = Frame(0, 16, data)
        // the wake-up frame carries no data, so it is dropped and the data frame is taken
        assertEquals(data, bestFrame(listOf(wake, info, info)))
        // nothing informative at all: the most repeated frame wins
        assertEquals(wake.bits, bestFrame(listOf(wake, wake)))
        // a tie is broken by the longer frame
        assertEquals(dataLong, bestFrame(listOf(info, Frame(0, 24, dataLong))))
    }

    @Test
    fun formatsRoundTripThroughBytes() {
        val values = floatArrayOf(0f, 0.5f, -0.25f, 0.125f)
        for (fmt in listOf(IqFormat.CS8, IqFormat.CU8, IqFormat.CS16, IqFormat.CF32)) {
            val back = decodeValues(encodeF(values, fmt), fmt)
            assertEquals("$fmt count", values.size, back.size)
            for (i in values.indices) assertEquals("$fmt $i", values[i], back[i], 0f)
        }
    }

    @Test
    fun wavHeaderParsesBackWhatItWrote() {
        val dataBytes = 4096L
        val head = wavHeader(2_000_000.0, 2, 16, false, dataBytes, 433_000_000.0)
        val w = parseWav(head, head.size.toLong() + dataBytes)
        assertNotNull(w)
        assertEquals(2, w!!.channels)
        assertEquals(2_000_000.0, w.rate, 0.0)
        assertEquals(16, w.bits)
        assertFalse(w.float)
        assertEquals(IqFormat.CS16, w.fmt)
        assertEquals(head.size.toLong(), w.dataOffset)
        assertEquals(dataBytes, w.dataBytes)
        assertEquals(433_000_000.0, w.centerHz!!, 0.0)
    }

    @Test
    fun byteReaderAndRawSourceReadWindows() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        val reader = bytesReader(bytes)
        assertArrayEquals(byteArrayOf(1, 2), reader.read(0, 2))
        assertArrayEquals(byteArrayOf(2, 3, 4), reader.read(1, 4))
        assertArrayEquals(byteArrayOf(4, 5), reader.read(3, 99)) // clamped at the end
        assertEquals(0, reader.read(10, 20).size) // past the end

        // two complex CS16 samples: I 0.5, Q -0.5, I 0.25, Q 0
        val pcm = byteArrayOf(0x00, 0x40, 0x00, 0xC0.toByte(), 0x00, 0x20, 0x00, 0x00)
        val src = openRaw("rec.cs16", pcm.size.toLong(), bytesReader(pcm), OpenOpts(fmt = IqFormat.CS16))
        assertEquals(2L, src.info.nSamples)
        val f = src.readF(0, 2)
        assertEquals(4, f.size)
        assertEquals(0.5f, f[0], 0f)
        assertEquals(-0.5f, f[1], 0f)
        assertEquals(0.25f, f[2], 0f)
        assertEquals(0f, f[3], 0f)
    }

    @Test
    fun sliceRunsAndFramesOfSplitTheLine() {
        val sig = shortArrayOf(10, 10, 0, 0)
        val runs = sliceRuns(sig, 0, sig.size, 5.0, 0.0, null)
        assertEquals(2, runs.size)
        assertTrue(runs[0].hi)
        assertEquals(2, runs[0].n)
        assertFalse(runs[1].hi)
        assertEquals(2, runs[1].n)

        // a gated sample holds the line down whatever the signal says
        val gated = sliceRuns(shortArrayOf(10, 10, 10, 10), 0, 4, 5.0, 0.0, booleanArrayOf(false, false, true, true))
        assertEquals(2, gated.size)
        assertFalse(gated[0].hi)
        assertEquals(2, gated[0].n)
        assertTrue(gated[1].hi)
        assertEquals(2, gated[1].n)

        // a run of at least `gap` samples ends the frame; each frame starts on a mark
        val frames = framesOf(listOf(Run(true, 3), Run(false, 2), Run(true, 3), Run(false, 10), Run(true, 4)), 5.0)
        assertEquals(2, frames.size)
        assertEquals(0, frames[0].start)
        assertEquals(3, frames[0].runs.size)
        assertEquals(18, frames[1].start)
        assertEquals(1, frames[1].runs.size)

        // a short low after the last mark is the carrier dying away, not a symbol
        val one = framesOf(listOf(Run(true, 3), Run(false, 2)), 5.0)
        assertEquals(1, one.size)
        assertEquals(1, one[0].runs.size)
        assertTrue(one[0].runs[0].hi)
    }

    @Test
    fun hexDiffMarksTheDigitsThatDifferAndBestShiftLinesUp() {
        val same = hexDiff("ABCDEF", "ABCDEF")
        assertEquals(emptyList<Int>(), same.a)
        assertEquals(emptyList<Int>(), same.b)

        val oneDigit = hexDiff("ABCDEF", "ABXDEF")
        assertEquals(listOf(0), oneDigit.a)
        assertEquals(listOf(0), oneDigit.b)

        // the extra digit of the longer frame is marked on that side only
        val longer = hexDiff("ABCDEFG", "ABCDEF")
        assertEquals(listOf(1), longer.a)
        assertEquals(emptyList<Int>(), longer.b)

        // the second frame is the first from its fourth bit on: that is the shift that lines it up
        assertEquals(3, bestShift(dataLong, dataLong.substring(3) + "101", 16))
    }
}
