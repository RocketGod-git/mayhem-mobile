package com.rocketgod.mayhem.platform

import android.media.AudioTrack
import com.rocketgod.mayhem.core.platform.AudioOutput

/** An [AudioTrack] wrapped as the shared core's audio output. */
class AndroidAudioOutput(private val track: AudioTrack) : AudioOutput {
    override fun play() { runCatching { track.play() } }

    override fun pause() { runCatching { track.pause() } }

    override fun flush() { runCatching { track.flush() } }

    override fun stop() { runCatching { track.stop() } }

    override fun release() { runCatching { track.release() } }

    override fun setVolume(volume: Float) { runCatching { track.setVolume(volume) } }

    override fun isPlaying(): Boolean = track.playState == AudioTrack.PLAYSTATE_PLAYING

    /** The track's own answer: the interleaved samples it took, or a negative error code. */
    override fun write(samples: ShortArray, offset: Int, size: Int): Int =
        try { track.write(samples, offset, size, AudioTrack.WRITE_NON_BLOCKING) } catch (e: Exception) { AudioTrack.ERROR_DEAD_OBJECT }

    override fun playbackHeadPosition(): Long = runCatching { track.playbackHeadPosition }.getOrDefault(0).toLong()

    override fun bufferSizeInFrames(): Int = runCatching { track.bufferSizeInFrames }.getOrDefault(AUDIO_RATE / 2)

    override fun underrunCount(): Int = runCatching { track.underrunCount }.getOrDefault(0)
}
