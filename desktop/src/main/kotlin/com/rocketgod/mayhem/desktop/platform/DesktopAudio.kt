package com.rocketgod.mayhem.desktop.platform

import com.rocketgod.mayhem.core.platform.AudioOutput
import com.rocketgod.mayhem.core.platform.AudioOutputs
import com.rocketgod.mayhem.core.platform.CorePlatform
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.BooleanControl
import javax.sound.sampled.DataLine
import javax.sound.sampled.FloatControl
import javax.sound.sampled.SourceDataLine
import kotlin.math.log10
import kotlin.math.min

/** The rate every demodulated output runs at, the same one the Android app's AudioTrack uses. */
internal const val AUDIO_RATE = 48_000

/**
 * The speaker side of the shared core's platform seam, backed by Java Sound.
 *
 * The desktop has no "which outputs are attached" story worth watching, so [watch] only keeps the callback; the
 * engine asks for it when a route change could matter, and nothing here changes behind its back.
 */
class DesktopAudioOutputs : AudioOutputs {
    private var callback: (() -> Unit)? = null
    private val logged = HashSet<String>()

    /** A desktop output is stereo or 5.1; the engine opens at most what this says. */
    override fun maxOutputChannels(): Int = 2

    override fun watch(onChange: () -> Unit) {
        callback = onChange
    }

    override fun stopWatching() {
        callback = null
    }

    /**
     * 48 kHz PCM16, the requested channel count or stereo.
     *
     * A refused 6 returns null rather than a stereo line: the engine reads that as "5.1 unsupported", opens stereo on
     * its next pass and keeps writing the channel count it opened, so a silent substitution here would desync it.
     */
    override fun open(channels: Int): AudioOutput? {
        val ch = if (channels >= 6) 6 else 2
        return try {
            openLine(ch)
        } catch (e: Exception) {
            logOnce("open:$ch:${e.javaClass.name}:${e.message}", "open $ch ch failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun openLine(channels: Int): AudioOutput? {
        val format = AudioFormat(AUDIO_RATE.toFloat(), 16, channels, true, false)
        val info = DataLine.Info(SourceDataLine::class.java, format)
        if (!AudioSystem.isLineSupported(info)) {
            logOnce("unsupported:$channels", "no $channels-channel 48 kHz PCM line supported")
            return null
        }
        val line = AudioSystem.getLine(info) as SourceDataLine
        try {
            // half a second of cushion, as on Android: writes never wait, and the queue must survive a slow decode
            line.open(format, AUDIO_RATE / 2 * format.frameSize)
            line.start()
        } catch (e: Exception) {
            runCatching { line.close() }
            throw e
        }
        return DesktopAudioOutput(line)
    }

    private fun logOnce(key: String, message: String) {
        val first = synchronized(logged) { logged.add(key) }
        if (first) CorePlatform.installed?.log?.log("Audio", message)
    }
}

/**
 * One [SourceDataLine] as the shared core's [AudioOutput].
 *
 * [write] never waits on the speaker: it only hands over what the line has room for right now and reports how much it
 * took, which is the same contract as AudioTrack's WRITE_NON_BLOCKING (a partial or zero write is normal, a negative
 * value means the output is gone).
 */
class DesktopAudioOutput(private val line: SourceDataLine) : AudioOutput {
    private val frameSize: Int = line.format.frameSize.coerceAtLeast(1)
    private val noGainLogged = AtomicBoolean(false)

    override fun play() {
        runCatching { line.start() }
    }

    override fun pause() {
        runCatching { line.stop() }
    }

    override fun flush() {
        runCatching { line.flush() }
    }

    override fun stop() {
        runCatching { line.stop(); line.flush() }
    }

    override fun release() {
        runCatching { line.stop(); line.flush(); line.close() }
    }

    /** Linear 0..1 on the engine's side, dB on MASTER_GAIN; mute through the MUTE control where there is one. */
    override fun setVolume(volume: Float) {
        runCatching {
            val v = volume.coerceIn(0f, 1f)
            if (line.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
                val gain = line.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
                setMute(v <= 0f)
                val db = if (v <= 0f) gain.minimum else (20.0 * log10(v.toDouble())).toFloat()
                gain.value = db.coerceIn(gain.minimum, gain.maximum)
            } else if (line.isControlSupported(FloatControl.Type.VOLUME)) {
                val vol = line.getControl(FloatControl.Type.VOLUME) as FloatControl
                setMute(v <= 0f)
                vol.value = v.coerceIn(vol.minimum, vol.maximum)
            } else if (noGainLogged.compareAndSet(false, true)) {
                CorePlatform.installed?.log?.log("Audio", "no MASTER_GAIN or VOLUME control; volume changes are ignored")
            }
        }
    }

    private fun setMute(mute: Boolean) {
        if (!line.isControlSupported(BooleanControl.Type.MUTE)) return
        (line.getControl(BooleanControl.Type.MUTE) as BooleanControl).value = mute
    }

    override fun isPlaying(): Boolean = runCatching { line.isRunning }.getOrDefault(false)

    /** Interleaved PCM16 shorts taken (not bytes), or a negative code; size is in shorts as AudioTrack counts them. */
    override fun write(samples: ShortArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        return try {
            val room = line.available() / frameSize
            if (room <= 0) return 0
            val shortsPerFrame = frameSize / 2
            val n = min(size, room * shortsPerFrame).coerceAtMost(samples.size - offset).coerceAtLeast(0)
            if (n <= 0) return 0
            val bytes = ByteArray(n * 2)
            var b = 0
            for (i in offset until offset + n) {
                val v = samples[i].toInt()
                bytes[b++] = (v and 0xFF).toByte()
                bytes[b++] = ((v shr 8) and 0xFF).toByte()
            }
            line.write(bytes, 0, bytes.size)
            n
        } catch (e: Exception) {
            AudioOutput.ERROR_DEAD_OBJECT
        }
    }

    /** Frames the line has played since it opened, the unit the engine's queue accounting expects. */
    override fun playbackHeadPosition(): Long = runCatching { line.longFramePosition }.getOrDefault(0L)

    override fun bufferSizeInFrames(): Int = runCatching { line.bufferSize / frameSize }.getOrDefault(AUDIO_RATE / 2)

    override fun underrunCount(): Int = 0
}
