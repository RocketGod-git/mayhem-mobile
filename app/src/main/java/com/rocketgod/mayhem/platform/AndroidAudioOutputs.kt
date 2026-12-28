package com.rocketgod.mayhem.platform

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import com.rocketgod.mayhem.core.platform.AudioOutput
import com.rocketgod.mayhem.core.platform.AudioOutputs
import kotlin.math.max

/** The rate every demodulated output runs at. */
internal const val AUDIO_RATE = 48_000

/** The speaker side of the shared core's platform seam: what the device can play, and the outputs themselves. */
class AndroidAudioOutputs(private val context: Context) : AudioOutputs {
    private val audioManager: AudioManager? = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var callback: AudioDeviceCallback? = null

    /** The most channels an output of this device reports (built-in ones aside), 2 when none says. */
    override fun maxOutputChannels(): Int {
        val am = audioManager ?: return 2
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.type !in BUILT_IN_TYPES }
                .maxOfOrNull { it.channelCounts.maxOrNull() ?: 2 } ?: 2
        }.getOrDefault(2).coerceAtLeast(2)
    }

    /** Watches the routes on the main looper, as the engine always did; watching again replaces the old callback. */
    override fun watch(onChange: () -> Unit) {
        val am = audioManager ?: return
        stopWatching()
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) { onChange() }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) { onChange() }
        }
        callback = cb
        if (runCatching { am.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper())) }.isFailure) callback = null
    }

    override fun stopWatching() {
        val cb = callback ?: return
        callback = null
        val am = audioManager ?: return
        runCatching { am.unregisterAudioDeviceCallback(cb) }
    }

    /** Opens the output the engine used to build itself; null when the device refuses it. */
    override fun open(channels: Int): AudioOutput? {
        val ch = if (channels == 6) 6 else 2
        return runCatching {
            val mask = if (ch == 6) AudioFormat.CHANNEL_OUT_5POINT1 else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(AUDIO_RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(AUDIO_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(mask)
                        .build(),
                )
                .setBufferSizeInBytes(max(minBuf, AUDIO_RATE / 2 * 2 * ch))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            // writes never wait (the radio thread must not), so the output keeps its own cushion instead: it starts,
            // and resumes after running dry, only with 0.2 s queued.
            runCatching { track.setStartThresholdInFrames(AUDIO_RATE / 5) }
            runCatching { track.play() }
            AndroidAudioOutput(track)
        }.getOrNull()
    }

    private companion object {
        /** The phone's own outputs do not say how many channels the route really takes. */
        val BUILT_IN_TYPES = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_TELEPHONY,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        )
    }
}
