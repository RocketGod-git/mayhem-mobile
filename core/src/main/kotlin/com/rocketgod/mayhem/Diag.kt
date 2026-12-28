package com.rocketgod.mayhem

import com.rocketgod.mayhem.core.platform.BuildInfo
import com.rocketgod.mayhem.core.platform.CorePlatform
import com.rocketgod.mayhem.core.platform.DeviceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory diagnostic log (plus the platform sink: Logcat on Android, file/console on desktop). Every USB control
 * transfer, the once-per-second RX health line (iqRMS / DC / peak bin — the diagnostic that proved the HackRF Pro
 * quarter-shift bug) and the ADS-B decode-health counters land here, and the UI can show the tail on screen so a
 * phone in the field needs no adb to tell "front-end delivering nothing" from "signal present, decoder unhappy".
 *
 * A log is only useful to whoever receives it if it says what produced it, so every dump and every shared
 * file starts with [header]: app version and build, platform version, device, and the radio that was attached.
 * Without that a pasted log is a wall of timestamps with no way to reproduce anything.
 */
object Diag {
    private const val MAX_LINES = 4000
    private val buf = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val _lines = MutableStateFlow<List<String>>(emptyList())

    /** Newest-last snapshot of the buffer; observed by the on-screen log panel. */
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun log(s: String) {
        CorePlatform.installed?.log?.log("Mayhem", s)
        synchronized(buf) {
            buf.addLast(fmt.format(Date()) + " " + s)
            while (buf.size > MAX_LINES) buf.removeFirst()
            _lines.value = buf.toList()
        }
    }

    fun clear() = synchronized(buf) { buf.clear(); _lines.value = emptyList() }

    /** Everything a reader needs to place this log, as plain lines. */
    fun header(): List<String> {
        val platform = CorePlatform.installed
        val build = platform?.build ?: BuildInfo.UNKNOWN
        val device = platform?.device ?: DeviceInfo.UNKNOWN
        val radio = platform?.radioLabel() ?: "none attached"
        return listOf(
            "Mayhem Mobile ${build.versionName} (${build.versionCode}) · build ${build.gitSha}",
            "${device.os} · ${device.model}",
            "ABI ${device.abi} · captured ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())}",
            "Radio $radio",
            "Lines ${synchronized(buf) { buf.size }} of $MAX_LINES" +
                if (synchronized(buf) { buf.size } >= MAX_LINES) " (oldest dropped)" else "",
        )
    }

    fun dump(): String = (header() + "" + synchronized(buf) { buf.toList() }).joinToString("\n")
}
