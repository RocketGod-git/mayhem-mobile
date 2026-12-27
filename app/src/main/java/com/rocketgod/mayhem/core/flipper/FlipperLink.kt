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
    private val _heard = MutableStateFlow(0)
    /** Bursts heard since connecting, decoded or not, so a screen can show the radio is hearing something. */
    val heard: StateFlow<Int> = _heard.asStateFlow()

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
        // Started = the "Listening" line, in any wording or case, or the first signed interval (a fork that prints no
        // banner). Anything else within 2.5 s is a refusal or a CLI that does not know rx_raw.
        val end = System.currentTimeMillis() + 2500
        var started = false
        while (System.currentTimeMillis() < end) {
            val t = snapshot()
            if (LISTENING.containsMatchIn(t) || SIGNED_TOKEN.containsMatchIn(t)) { started = true; break }
            if (t.contains(">:") && t.indexOf(">:") > t.indexOf("rx_raw").coerceAtLeast(0) + 6) break   // back at the prompt: refused
            delay(40)
        }
        if (!started) {
            rx = null; _listening.value = false
            val reply = snapshot().replace(ANSI, "").lines().map { it.trim() }
                .filter { it.isNotBlank() && !it.startsWith("subghz rx_raw") && it != ">:" }
            val fw = _info.value?.firmware.orEmpty().ifBlank { "unknown firmware" }
            com.rocketgod.mayhem.Diag.log("flipper: rx_raw $hz did not start on $fw, reply: ${reply.joinToString(" | ").take(400).ifBlank { "(nothing)" }}")
            write("\u0003")   // leave the CLI clean for the next try
            val why = reply.lastOrNull().orEmpty()
            _status.value = when {
                why.isNotBlank() -> "The Flipper did not start listening on %.3f MHz, it said: %s".format(hz / 1e6, why.take(120))
                else -> "The Flipper did not start listening on %.3f MHz and said nothing. Tap a band to try again.".format(hz / 1e6)
            }
            return false
        }
        com.rocketgod.mayhem.Diag.log("flipper: listening on $hz")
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
        _heard.value = _heard.value + 1
    }

    fun close() {
        rx = null; _listening.value = false
        runCatching { transport.write(byteArrayOf(3)) }
        runCatching { transport.close() }
        _connected.value = false
    }

    companion object {
        private val ANSI = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
        private val LISTENING = Regex("listening", RegexOption.IGNORE_CASE)
        private val SIGNED_TOKEN = Regex("(^|\\s)[+-]\\d{2,}(\\s|$)")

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
