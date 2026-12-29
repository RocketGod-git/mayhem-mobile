package com.rocketgod.mayhem.desktop.platform

import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.platform.AppPaths
import com.rocketgod.mayhem.core.platform.BuildInfo
import com.rocketgod.mayhem.core.platform.CorePlatform
import com.rocketgod.mayhem.core.platform.CorePlatformServices
import com.rocketgod.mayhem.core.platform.DeviceInfo
import com.rocketgod.mayhem.core.platform.KeyValueStore
import com.rocketgod.mayhem.core.platform.LogSink
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The desktop side of the shared core's platform seams, installed once from [com.rocketgod.mayhem.desktop.main].
 *
 * Nothing here reads an Android class: the build identity comes from system properties (`mayhem.versionName`,
 * `mayhem.versionCode`, `mayhem.gitSha`, `mayhem.includeTroll`, `mayhem.model`, set by the launcher or the packaging
 * script), the device identity from the JVM's OS properties, and the private directories from the user's profile.
 */
class DesktopPlatform : CorePlatformServices {
    /** Everything the app writes lives under one root, so a portable copy is a single folder. */
    override val paths = DesktopPaths.resolve()

    override val log: LogSink = DesktopLogSink(File(paths.filesDir, "logs/$LOG_NAME"))

    override val build = BuildInfo(
        versionName = System.getProperty("mayhem.versionName")?.takeIf { it.isNotBlank() } ?: "desktop",
        versionCode = System.getProperty("mayhem.versionCode")?.toIntOrNull() ?: 0,
        gitSha = System.getProperty("mayhem.gitSha")?.takeIf { it.isNotBlank() } ?: "local",
        includeTroll = (System.getProperty("mayhem.includeTroll") ?: "false").toBoolean(),
    )

    override val device = DeviceInfo(
        os = listOfNotNull(System.getProperty("os.name"), System.getProperty("os.version"))
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" "),
        model = System.getProperty("mayhem.model")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("os.arch").orEmpty(),
        abi = System.getProperty("os.arch") ?: "?",
    )

    override val audio: DesktopAudioOutputs = DesktopAudioOutputs()
    override val threads: DesktopThreads = DesktopThreads()

    /** Receives the descriptors the first HackRF transport will write; until then every call is a no-op. */
    override val radio = DesktopRadioControl()
    override val radioFacts = DesktopRadioFacts()
    override val apps = DesktopAppState()

    override fun radioLabel(): String = Radio.label.ifEmpty { "none attached" }

    private val stores = ConcurrentHashMap<String, KeyValueStore>()

    /** One properties file per named store, as Android had one SharedPreferences file per name. */
    override fun keyValue(name: String): KeyValueStore =
        stores.computeIfAbsent(name) { DesktopKeyValueStore(File(settingsDir(), "${safeName(it)}.properties")) }

    private fun settingsDir(): File = File(paths.filesDir, "settings").also { DesktopPaths.ensureDir(it) }

    /** A store name is a file name: keep it to characters a filesystem takes everywhere. */
    private fun safeName(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "default" }

    companion object {
        private const val LOG_NAME = "mayhem-desktop.log"
    }
}

/** The app's private directories on a desktop: %APPDATA%\MayhemDesktop on Windows, ~/.mayhem elsewhere. */
internal object DesktopPaths {
    private val loggedFailures = ConcurrentHashMap.newKeySet<String>()

    fun resolve(): AppPaths {
        val files = root()
        val cache = File(files, "cache")
        ensureDir(files)
        ensureDir(cache)
        return AppPaths(files, cache, null)
    }

    fun ensureDir(dir: File) {
        if (dir.isDirectory) return
        val ok = try {
            dir.mkdirs()
        } catch (e: Exception) {
            logFailure(dir, "${e.javaClass.simpleName}: ${e.message}")
            return
        }
        if (!ok && !dir.isDirectory) logFailure(dir, "mkdirs returned false")
    }

    private fun logFailure(dir: File, reason: String) {
        if (!loggedFailures.add(dir.absolutePath)) return
        val message = "cannot create directory ${dir.absolutePath}: $reason"
        val log = CorePlatform.installed?.log
        if (log != null) log.log("Platform", message) else System.err.println("Platform: $message")
    }

    private fun root(): File {
        val os = System.getProperty("os.name").orEmpty()
        if (os.contains("win", ignoreCase = true)) {
            val appData = System.getenv("APPDATA")
            if (!appData.isNullOrBlank()) return File(appData, "MayhemDesktop")
        }
        val home = System.getProperty("user.home") ?: "."
        return File(home, ".mayhem")
    }
}
