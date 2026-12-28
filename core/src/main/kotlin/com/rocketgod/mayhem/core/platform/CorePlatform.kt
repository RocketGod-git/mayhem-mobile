package com.rocketgod.mayhem.core.platform

import java.io.File

/** Where the shared core writes diagnostics; Android uses Logcat, the desktop app uses a file and the console. */
fun interface LogSink {
    fun log(tag: String, message: String)
}

/** Build identity for log headers and diagnostics; supplied by the platform, never read from Android classes in :core. */
data class BuildInfo(val versionName: String, val versionCode: Int, val gitSha: String, val includeTroll: Boolean = false) {
    companion object {
        val UNKNOWN = BuildInfo("unknown", 0, "unknown")
    }
}

/** Human-readable platform identity for log headers (OS, device/model, ABI). */
data class DeviceInfo(val os: String, val model: String, val abi: String) {
    companion object {
        val UNKNOWN = DeviceInfo("unknown", "unknown", "?")
    }
}

/** A named preferences store: SharedPreferences on Android, a properties file on the desktop. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getLong(key: String, default: Long): Long
    fun putLong(key: String, value: Long)
    fun getInt(key: String, default: Int): Int
    fun putInt(key: String, value: Int)
    fun contains(key: String): Boolean
    fun remove(key: String)

    /** Writes a group of keys in one transaction, so coupled values never land half-applied. */
    fun edit(block: (Editor) -> Unit)

    interface Editor {
        fun putString(key: String, value: String?)
        fun putBoolean(key: String, value: Boolean)
        fun putLong(key: String, value: Long)
        fun putInt(key: String, value: Int)
        fun remove(key: String)
    }
}

/** The app's private directories, resolved by the platform (Context dirs on Android, user dirs on desktop). */
data class AppPaths(val filesDir: File, val cacheDir: File, val externalFilesDir: File?)

/** One PCM16 output for the demodulated audio (AudioTrack on Android, SourceDataLine on desktop). */
interface AudioOutput {
    fun play()
    fun pause()
    fun flush()
    fun stop()
    fun release()
    fun setVolume(volume: Float)
    fun isPlaying(): Boolean

    /** Frames of interleaved PCM written without waiting; negative values are errors ([ERROR_DEAD_OBJECT]). */
    fun write(samples: ShortArray, offset: Int, size: Int): Int

    /** Frames the hardware has played since it opened. */
    fun playbackHeadPosition(): Long
    fun bufferSizeInFrames(): Int
    fun underrunCount(): Int

    companion object {
        /** Same value as AudioTrack.ERROR_DEAD_OBJECT, so the engine's reopen path stays identical. */
        const val ERROR_DEAD_OBJECT = -3
    }
}

/** Output routing: what the speaker can take, and when it changes (a headset, a dock). */
interface AudioOutputs {
    fun maxOutputChannels(): Int

    /** Registers a callback for output-device changes (can be called again to replace it). */
    fun watch(onChange: () -> Unit)
    fun stopWatching()

    /** An output for [channels] (2 stereo or 6 for 5.1); null when the platform refuses it. */
    fun open(channels: Int): AudioOutput?
}

/** Process/thread priorities the DSP thread asks for. */
interface Threads {
    fun audioThread()
    fun urgentAudioThread()
    fun maxPriorityThread()

    /** Linux-style nice value for scanner threads (Android maps it to a thread priority). */
    fun nice(n: Int)
}

/** The app layer the engine still asks a couple of questions (which app is open, what a sweep last measured). */
interface AppState {
    fun playing(): com.rocketgod.mayhem.core.MayhemApp?

    /** Completed pass of the open sweep, -1 when none. */
    fun sweepPass(): Int

    /** That pass's peak RMS, 0.0 when none. */
    fun sweepPeakRms(): Double

    /** Whether the frequency search is sweeping now. */
    fun scannerActive(): Boolean
}

/** Everything :core needs from the app that hosts it. */
interface CorePlatformServices {
    val log: LogSink
    val build: BuildInfo
    val device: DeviceInfo

    /** The radio currently attached, for the diagnostic header ("none attached" when there is none). */
    fun radioLabel(): String

    /** Preferences for one named store, same names Android used ("mayhem", "flipper", ...). */
    fun keyValue(name: String): KeyValueStore

    val paths: AppPaths
    val audio: AudioOutputs
    val threads: Threads
    val radio: RadioControl
    val radioFacts: RadioFacts
    val apps: AppState
}

/**
 * Single installation point for the platform services, called once from each app's entry point
 * (MainActivity on Android, main() on desktop). Optional reads fall back to UNKNOWN values;
 * work that cannot run without a platform service should call [require].
 */
object CorePlatform {
    @Volatile
    private var services: CorePlatformServices? = null

    val installed: CorePlatformServices?
        get() = services

    fun install(services: CorePlatformServices) {
        this.services = services
    }

    fun require(): CorePlatformServices =
        services ?: error("CorePlatform is not installed: install the platform services in the app entry point")
}
