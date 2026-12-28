package com.rocketgod.mayhem.core.platform

/** Where the shared core writes diagnostics; Android uses Logcat, the desktop app uses a file and the console. */
fun interface LogSink {
    fun log(tag: String, message: String)
}

/** Build identity for log headers and diagnostics; supplied by the platform, never read from Android classes in :core. */
data class BuildInfo(val versionName: String, val versionCode: Int, val gitSha: String) {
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

/** Everything :core needs from the app that hosts it. */
interface CorePlatformServices {
    val log: LogSink
    val build: BuildInfo
    val device: DeviceInfo

    /** The radio currently attached, for the diagnostic header ("none attached" when there is none). */
    fun radioLabel(): String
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
