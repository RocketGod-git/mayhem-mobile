package com.rocketgod.mayhem.desktop.platform

import com.rocketgod.mayhem.core.platform.AudioOutput
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.SourceDataLine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

private val FORMAT = AudioFormat(48_000f, 16, 2, true, false)

/**
 * A [SourceDataLine] that records what the output asked of it. Java Sound has no usable fake and a real line needs a
 * sound card, so the calls the output makes are answered here instead.
 */
private class FakeLine(var availableBytes: Int, private val throwOnWrite: Exception? = null) : InvocationHandler {
    private val capacity = availableBytes
    var written: ByteArray? = null
    var buffer: ByteArray? = null
    var writeLimit = availableBytes
    var writeCalls = 0

    val line: SourceDataLine = Proxy.newProxyInstance(
        SourceDataLine::class.java.classLoader, arrayOf(SourceDataLine::class.java), this,
    ) as SourceDataLine

    override fun invoke(proxy: Any, method: Method, args: Array<Any?>?): Any? = when (method.name) {
        "getFormat" -> FORMAT
        "available" -> availableBytes
        "getBufferSize" -> capacity
        "getLongFramePosition" -> 0L
        "isRunning" -> true
        "isControlSupported" -> false
        "write" -> {
            writeCalls++
            throwOnWrite?.let { throw it }
            val a = args!!
            val data = a[0] as ByteArray
            buffer = data
            written = data.copyOfRange(a[1] as Int, a[1] as Int + (a[2] as Int))
            minOf(writeLimit, a[2] as Int)
        }
        else -> null
    }
}

/** The write contract of [DesktopAudioOutput]: how much it takes, how it packs, and when it stops writing. */
class DesktopAudioOutputTest {

    @Test
    fun muteSilencesReusedPcmWithoutControlsAndUnmuteRestoresIt() {
        val line = FakeLine(availableBytes = 4096)
        val out = DesktopAudioOutput(line.line)
        val samples = shortArrayOf(1, 2, 3, 4)
        assertEquals(4, out.write(samples, 0, 4))
        val buffer = line.buffer

        out.setVolume(0f)
        assertEquals(4, out.write(samples, 0, 4))
        assertArrayEquals(ByteArray(8), line.written)

        out.setVolume(1f)
        assertEquals(2, out.write(samples, 2, 2))
        assertSame(buffer, line.buffer)
        assertArrayEquals(byteArrayOf(3, 0, 4, 0), line.written)
    }

    @Test
    fun onlyAcceptedShortsCountAsWritten() {
        val line = FakeLine(availableBytes = 4096)
        val out = DesktopAudioOutput(line.line)
        val samples = shortArrayOf(1, 2, 3, 4)
        line.writeLimit = 0
        assertEquals(0, out.write(samples, 0, 4))
        line.writeLimit = 4
        line.availableBytes = 2048
        assertEquals(2, out.write(samples, 0, 4))
        assertEquals(2, out.write(samples, 0, 4))
        assertEquals(0, out.underrunCount())
        line.availableBytes = 4096
        line.writeLimit = 0
        assertEquals(0, out.write(samples, 2, 2))
        assertEquals(0, out.underrunCount())
        line.writeLimit = 4
        assertEquals(2, out.write(samples, 2, 2))
        assertEquals(1, out.underrunCount())
    }

    @Test
    fun writePacksPcm16LittleEndian() {
        val line = FakeLine(availableBytes = 4096)
        val out = DesktopAudioOutput(line.line)

        assertEquals(4, out.write(shortArrayOf(0x1234, -1, Short.MIN_VALUE, 1), 0, 4))
        assertEquals(
            listOf(0x34, 0x12, 0xFF, 0xFF, 0x00, 0x80, 0x01, 0x00),
            line.written!!.map { it.toInt() and 0xFF },
        )
    }

    @Test
    fun writeTakesOnlyWhatTheLineHasRoomFor() {
        // Four bytes of room is one stereo frame, however many samples the caller offered.
        val line = FakeLine(availableBytes = 4)
        val out = DesktopAudioOutput(line.line)

        assertEquals(2, out.write(shortArrayOf(1, 2, 3, 4, 5, 6), 0, 6))
        assertEquals(2, out.write(shortArrayOf(1, 2, 3, 4, 5, 6), 4, 2))
        assertEquals(0, out.write(shortArrayOf(1, 2), 0, 0))
    }

    @Test
    fun aClosedLineBecomesDeadAndIsNotWrittenAgain() {
        val line = FakeLine(availableBytes = 4096, throwOnWrite = IllegalStateException("line closed"))
        val out = DesktopAudioOutput(line.line)

        assertEquals(AudioOutput.ERROR_DEAD_OBJECT, out.write(shortArrayOf(1, 2), 0, 2))
        assertEquals(AudioOutput.ERROR_DEAD_OBJECT, out.write(shortArrayOf(1, 2), 0, 2))
        // The second write never reached the line: it is refused, not retried, once the line says it is closed.
        assertEquals(1, line.writeCalls)
    }

    @Test
    fun anOrdinaryFailureIsRetriedOnTheNextBuffer() {
        val line = FakeLine(availableBytes = 4096, throwOnWrite = UnsupportedOperationException("device busy"))
        val out = DesktopAudioOutput(line.line)

        assertEquals(AudioOutput.ERROR_DEAD_OBJECT, out.write(shortArrayOf(1, 2), 0, 2))
        assertEquals(AudioOutput.ERROR_DEAD_OBJECT, out.write(shortArrayOf(1, 2), 0, 2))
        assertEquals(2, line.writeCalls)
    }
}
