package com.rocketgod.mayhem.desktop.platform

import com.rocketgod.mayhem.core.platform.AudioOutput
import com.rocketgod.mayhem.core.platform.AudioOutputs
import com.rocketgod.mayhem.core.platform.CorePlatform
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
 * Java Sound has no output-route callback, so [watch] reports nothing: the desktop has no "which outputs are
 * attached" story to watch. The engine still calls it once, and its channel count stays 2.
 */
class DesktopAudioOutputs : AudioOutputs {
    private val logged = HashSet<String>()

    /** A desktop output is stereo or 5.1; the engine opens at most what this says. */
    override fun maxOutputChannels(): Int = 2

    /** No route changes on the desktop: there is no callback to report them. */
    override fun watch(onChange: () -> Unit) = Unit

    override fun stopWatching() = Unit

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
            // The half-open line must not leak; a close that also fails is recorded instead of swallowed.
            try { line.close() } catch (t: Exception) {
                logOnce("openClose:${t.javaClass.name}", "close after failed open threw: ${t.javaClass.simpleName}: ${t.message}")
            }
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
    /** Distinct causes of a refused volume write, so a per-gain-step retry is logged once instead of per step. */
    private val volumeFails = HashSet<String>()
    /** Distinct causes of a refused play/pause/flush/stop/write, so a per-buffer retry is logged once instead. */
    private val callFails = HashSet<String>()
    /** Set as soon as release is attempted: the line is closed or broken, so the output is unusable from then on. */
    private val dead = AtomicBoolean(false)
    /** Set when a write found the line closed or broken: later writes are refused instead of retried. */
    private val unusable = AtomicBoolean(false)
    /** Gaps counted on the DSP thread, read by the one-second diagnostics on the same thread; written once here. */
    private val gaps = AtomicInteger()
    private var wrote = false
    private var muted = false
    private var bytes = ByteArray(0)

    override fun play() {
        if (dead.get()) return
        once("start") { line.start() }
    }

    override fun pause() {
        once("stop") { line.stop() }
    }

    override fun flush() {
        once("flush") { line.flush() }
    }

    override fun stop() {
        once("stop") { line.stop() }
        once("flush") { line.flush() }
    }

    override fun release() {
        if (!dead.compareAndSet(false, true)) return
        // Each step runs even when an earlier one throws: a short-circuit here would skip close() and leak the line.
        releaseStep("stop") { line.stop() }
        releaseStep("flush") { line.flush() }
        releaseStep("close") { line.close() }
    }

    /** One teardown step; a failure is recorded instead of being swallowed. */
    private fun releaseStep(name: String, step: () -> Unit) {
        try { step() } catch (t: Exception) {
            CorePlatform.installed?.log?.log("Audio", "release: $name() failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** One line call; a failure is recorded once per distinct cause instead of being swallowed. */
    private fun once(name: String, step: () -> Unit) {
        try { step() } catch (t: Exception) {
            logOnce("$name:${t.javaClass.name}:${t.message}", "$name() failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun logOnce(key: String, message: String) {
        val first = synchronized(callFails) { callFails.add(key) }
        if (first) CorePlatform.installed?.log?.log("Audio", message)
    }

    /** Silence new PCM even on lines without controls. Hardware MUTE also covers already queued audio. */
    @Synchronized
    override fun setVolume(volume: Float) {
        val v = volume.coerceIn(0f, 1f)
        muted = v <= 0f
        try {
            setMute(muted)
            if (line.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
                val gain = line.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
                val db = if (v <= 0f) gain.minimum else (20.0 * log10(v.toDouble())).toFloat()
                gain.value = db.coerceIn(gain.minimum, gain.maximum)
            } else if (line.isControlSupported(FloatControl.Type.VOLUME)) {
                val vol = line.getControl(FloatControl.Type.VOLUME) as FloatControl
                vol.value = v.coerceIn(vol.minimum, vol.maximum)
            } else if (noGainLogged.compareAndSet(false, true)) {
                CorePlatform.installed?.log?.log("Audio", "no MASTER_GAIN or VOLUME control; only mute is available")
            }
        } catch (t: Exception) {
            // A refused control is left where it was and the engine cannot read a result back (AudioOutput has no error
            // channel), so the log is the only record. Once per distinct cause: setVolume runs on every gain step.
            val cause = "$v:${t.javaClass.name}:${t.message}"
            val first = synchronized(volumeFails) { volumeFails.add(cause) }
            if (first) CorePlatform.installed?.log?.log("Audio", "volume $v ignored: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun setMute(mute: Boolean) {
        if (!line.isControlSupported(BooleanControl.Type.MUTE)) return
        (line.getControl(BooleanControl.Type.MUTE) as BooleanControl).value = mute
    }

    override fun isPlaying(): Boolean = runCatching { line.isRunning }.getOrDefault(false)

    /** Interleaved PCM16 shorts taken (not bytes), or a negative code; size is in shorts as AudioTrack counts them. */
    @Synchronized
    override fun write(samples: ShortArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        if (dead.get() || unusable.get()) return AudioOutput.ERROR_DEAD_OBJECT
        return try {
            val room = line.available() / frameSize
            if (room <= 0) return 0
            // Java Sound keeps no underrun counter, so a gap is observed instead: the whole buffer being free at
            // write time means playback ran dry since the last write (silence the radio never queued).
            // shortcut: counted per draining write, not per hardware event; upgrade if the line exposes a counter.
            val drained = wrote && line.isRunning && room >= line.bufferSize / frameSize
            val shortsPerFrame = frameSize / 2
            val n = min(size, room * shortsPerFrame).coerceAtMost(samples.size - offset).coerceAtLeast(0)
            if (n <= 0) return 0
            val length = n * 2
            if (bytes.size < length) bytes = ByteArray(length)
            if (muted) {
                bytes.fill(0, 0, length)
            } else {
                var b = 0
                for (i in offset until offset + n) {
                    val v = samples[i].toInt()
                    bytes[b++] = v.toByte()
                    bytes[b++] = (v shr 8).toByte()
                }
            }
            val accepted = line.write(bytes, 0, length) / 2
            if (accepted > 0) {
                if (drained) gaps.incrementAndGet()
                wrote = true
            }
            accepted
        } catch (e: Exception) {
            // A closed or broken line reports itself as these; it will not become usable again, so stop writing to it.
            if (e is IllegalStateException || e is IllegalArgumentException) unusable.set(true)
            logOnce("write:${e.javaClass.name}:${e.message}", "write failed: ${e.javaClass.simpleName}: ${e.message}")
            AudioOutput.ERROR_DEAD_OBJECT
        }
    }

    /** Frames the line has played since it opened, the unit the engine's queue accounting expects. */
    override fun playbackHeadPosition(): Long = runCatching { line.longFramePosition }.getOrDefault(0L)

    override fun bufferSizeInFrames(): Int = runCatching { line.bufferSize / frameSize }.getOrDefault(AUDIO_RATE / 2)

    override fun underrunCount(): Int = gaps.get()
}
