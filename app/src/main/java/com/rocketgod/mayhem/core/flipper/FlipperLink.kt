package com.rocketgod.mayhem.core.flipper

import com.rocketgod.mayhem.core.crow.CrowTransport
import com.rocketgod.mayhem.core.r433.ProtoPirate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What `device_info` reports, only the fields the portal shows; empty strings where the Flipper said nothing. */
data class FlipperInfo(val name: String, val firmware: String, val hardware: String, val region: String)

/** One received frame, kept for SAVE and Analyze: signed microseconds, a mark first. */
class FlipperCapture(val pulses: IntArray, val hz: Long, val at: Long)

/**
 * The Flipper Zero's CLI as a sub-GHz receiver (the web's FlipperLink). The Flipper's own decoders are never used:
 * `subghz rx_raw` streams the CC1101's demodulated level timings and every interval goes into ProtoPirate's own
 * decoders ([ProtoPirate.liveStream]), so a fob the Flipper's firmware cannot name still decodes here. A CC1101 is
 * not an SDR: one frequency at a time, no IQ and no spectrum.
 *
 * CLI facts (measured on a Momentum Flipper, 2026-12-26): line based, CRLF, prompt ">: ", ANSI colors in output;
 * Ctrl-C (0x03) ends rx_raw and returns the prompt.
 */
class FlipperLink(private val transport: CrowTransport) {
    private val _connected = MutableStateFlow(true)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private val _info = MutableStateFlow<FlipperInfo?>(null)
    val info: StateFlow<FlipperInfo?> = _info.asStateFlow()
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()
    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()
    private val _rxHz = MutableStateFlow(0L)
    val rxHz: StateFlow<Long> = _rxHz.asStateFlow()
    private val _captures = MutableStateFlow<List<FlipperCapture>>(emptyList())
    /** The most recent frames, newest first (a few dozen), for SAVE and Analyze. */
    val captures: StateFlow<List<FlipperCapture>> = _captures.asStateFlow()

    private val text = StringBuilder()       // everything since the last clear, for prompt and reply matching
    @Volatile private var rx: FlipperRaw? = null

    init { transport.onBytes = { b -> feed(b) } }

    private fun feed(bytes: ByteArray) {
        val s = String(bytes, Charsets.ISO_8859_1)
        rx?.feed(s)
        synchronized(text) { text.append(s); if (text.length > 200_000) text.delete(0, text.length - 50_000) }
    }

    private fun clear() = synchronized(text) { text.setLength(0) }
    private fun has(needle: String) = synchronized(text) { text.indexOf(needle) >= 0 }
    private fun snapshot() = synchronized(text) { text.toString() }
    private fun write(s: String) { runCatching { transport.write(s.toByteArray(Charsets.ISO_8859_1)) } }

    private suspend fun await(needle: String, ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (has(needle)) return true; delay(40) }
        return false
    }

    /** Bring up the prompt and read `device_info`. False when the Flipper never answers. */
    suspend fun handshake(): Boolean {
        clear(); write("\r\n")
        if (!await(">:", 3000)) { _status.value = "No prompt from the Flipper. Close qFlipper or any app using it, then replug."; return false }
        clear(); write("device_info\r\n")
        await(">:", 3000)
        _info.value = parseDeviceInfo(snapshot())
        _status.value = ""
        return true
    }

    /** Listen on one frequency (a running listen is stopped first: one CC1101, one frequency). */
    suspend fun startRx(hz: Long): Boolean {
        if (rx != null) stopRx()
        _rxHz.value = hz
        val stream = ProtoPirate.liveStream("Flipper Zero", { _rxHz.value }, FlipperRaw.GAP_US)
        rx = FlipperRaw({ f -> keep(f) }, stream)
        clear(); write("subghz rx_raw $hz\r\n")
        if (!await("Listening at", 2500)) {
            rx = null; _listening.value = false
            val last = snapshot().replace(ANSI, "").trim().lines().lastOrNull { it.isNotBlank() && !it.startsWith("subghz") }.orEmpty()
            _status.value = if (Regex("error|region|not allowed|unknown", RegexOption.IGNORE_CASE).containsMatchIn(last))
                "The Flipper refused %.3f MHz: %s".format(hz / 1e6, last.take(120))
            else "The Flipper did not start listening. Replug it and try again."
            return false
        }
        _listening.value = true
        _status.value = "Listening on %.3f MHz".format(hz / 1e6)
        return true
    }

    suspend fun stopRx() {
        val r = rx ?: return
        clear(); write("\u0003")
        await(">:", 2000)
        r.flush()
        rx = null
        _listening.value = false
        _status.value = "Receive stopped"
    }

    private fun keep(f: IntArray) {
        _captures.value = (listOf(FlipperCapture(f, _rxHz.value, System.currentTimeMillis())) + _captures.value).take(40)
    }

    fun close() {
        rx = null; _listening.value = false
        runCatching { transport.write(byteArrayOf(3)) }
        runCatching { transport.close() }
        _connected.value = false
    }

    companion object {
        private val ANSI = Regex("\u001B\\[[0-9;?]*[A-Za-z]")

        /** Pick the portal's fields out of `device_info` ("key : value" lines); only what the device reports. */
        fun parseDeviceInfo(text: String): FlipperInfo {
            val kv = HashMap<String, String>()
            for (raw in text.replace(ANSI, "").split(Regex("\\r?\\n"))) {
                val m = Regex("^\\s*([A-Za-z0-9_]+)\\s*:\\s*(.*?)\\s*$").find(raw) ?: continue
                kv[m.groupValues[1].lowercase()] = m.groupValues[2]
            }
            val fw = listOfNotNull(kv["firmware_origin_fork"], kv["firmware_version"], kv["firmware_branch"]).filter { it.isNotBlank() }
            return FlipperInfo(
                name = kv["hardware_name"].orEmpty(),
                firmware = fw.joinToString(" "),
                hardware = kv["hardware_ver"]?.let { "hardware $it" }.orEmpty(),
                region = kv["hardware_region_provisioned"] ?: kv["hardware_region"].orEmpty(),
            )
        }
    }
}
