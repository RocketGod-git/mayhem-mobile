package com.rocketgod.mayhem.core.flipper

import com.rocketgod.mayhem.core.crow.CrowTransport
import com.rocketgod.mayhem.core.r433.ProtoPirate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What `device_info` reports, only the fields the portal uses; empty strings (or 0) where the Flipper said nothing. */
data class FlipperInfo(
    val name: String, val firmware: String, val hardware: String, val region: String,
    val fork: String = "", val apiMajor: Int = 0, val apiMinor: Int = 0,
)

/**
 * A CC1101 register preset the Mayhem TPP companion receives with: [wire] is what the `tpp` command takes (a stock
 * name, a preset the firmware defines, or "regs:" and the raw registers), [shiftHz] the FSK tone spacing (twice the
 * deviation) a saved capture records. These are the stock presets ProtoPirate's Flipper app uses for every car but
 * Honda (AM 650 and FM 47.6), plus FM FAST for FSK keys too fast for the stock data rate; the companion takes any
 * other by name or registers, but no key needs its own.
 */
enum class FlipperPreset(val wire: String, val label: String, val fsk: Boolean, val shiftHz: Double, val slope: Boolean = false) {
    OOK270("ook270", "AM 270", false, 0.0), OOK650("ook650", "AM 650", false, 0.0),
    FSK238("fsk238", "FM 2.38", true, 4_760.0), FSK476("fsk476", "FM 47.6", true, 95_200.0),
    // FM 47.6 with its data filter moved from 4.8 to 15.6 kBaud (MDMCFG4 0x67 to 0x69, MDMCFG3 0x83 to 0x3B) and
    // the stock 270 kHz receive filter kept: the stock data filter smooths the discriminator over about 208 us, so
    // FSK chips of 64 us never reach the stream. A general fast FSK receive mode for any such key, sent as
    // registers so every firmware runs it.
    FSKFAST("regs:020D0B0608320704140013021204113B10691547181819161D911C001B0720FB22102156000000C0000000000000", "FM FAST", true, 95_200.0),
    // AM 650 with its data rate raised from 3.8 to 15.6 kBaud (MDMCFG4 0x17 to 0x19, MDMCFG3 0x32 to 0x3B): the CC1101's
    // async output is resampled in steps of about 1/8 of the data rate, so the stock rate quantizes to about 33 us and
    // smears 64 us chips. Fast OOK for any such key; [slope] also runs the FM decoders, on both polarities, since the
    // wide AM filter hears an FSK key's tones on its slopes (how the Flipper reads a Land Rover FSK key).
    AMFAST("regs:020D030708320B06140013001230113B1019181819181D911C001B0720FB221121B6000000C0000000000000", "AM FAST", false, 0.0, slope = true);
    companion object { fun of(w: String?) = entries.firstOrNull { it.wire == w } ?: OOK650 }
}

/** One received frame, kept for SAVE and Analyze: signed microseconds, a mark first. */
/** [fsk] and [shiftHz] are the preset it was heard on, so Analyze and a saved .sub read it as FM when it was. */
class FlipperCapture(val pulses: IntArray, val hz: Long, val at: Long, val fsk: Boolean = false, val shiftHz: Double = 0.0)

/**
 * The Flipper Zero's CLI as a sub-GHz receiver (the web's FlipperLink). The Flipper's own decoders are never used:
 * `subghz rx_raw` streams the CC1101's demodulated level timings and every interval goes into ProtoPirate's own
 * decoders ([ProtoPirate.liveStream]), so a fob the Flipper's firmware cannot name still decodes here. A CC1101 is
 * not an SDR: one frequency at a time, no IQ and no spectrum.
 *
 * CLI facts (measured on a Momentum Flipper, 2026-12-26): line based, CRLF, prompt ">: ", ANSI colors in output;
 * Ctrl-C (0x03) ends rx_raw and returns the prompt.
 *
 * With the Mayhem TPP companion app (flipper/mayhem_tpp in this repo) the same session gains a `tpp` command: 2-FSK
 * presets, RSSI and a screen that shows what Mayhem decodes. [prepareCompanion] installs it when this Flipper's firmware
 * has a matching build ([loadFap] reads the bundled binaries), the same way Flipper's own tools do: `storage
 * write_chunk`, then `loader open <path>`. No match, or any step failing, leaves the stock `subghz rx_raw` path (AM only).
 */
class FlipperLink(private val transport: CrowTransport, private val loadFap: (String) -> ByteArray? = { null }) {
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
    private val _companion = MutableStateFlow(false)
    /** The Mayhem TPP app is running on the Flipper: FSK presets, RSSI and decodes on its screen. */
    val companion: StateFlow<Boolean> = _companion.asStateFlow()
    private val _companionNote = MutableStateFlow("")
    /** Why the companion is not running, or what it is doing (installing, starting), for the portal. */
    val companionNote: StateFlow<String> = _companionNote.asStateFlow()
    private val _rssi = MutableStateFlow<Int?>(null)
    /** The CC1101's RSSI in dBm, every 100 ms while the companion receives; null on the stock path. */
    val rssi: StateFlow<Int?> = _rssi.asStateFlow()
    private val _screen = MutableStateFlow<ByteArray?>(null)
    /** The Flipper's own screen, 128x64 in u8g2 pages (byte x + 128*(y/8), bit y%8), 4 frames a second from the companion. */
    val screen: StateFlow<ByteArray?> = _screen.asStateFlow()
    private val _lastDecode = MutableStateFlow(0L)
    /** When ProtoPirate last read a remote off this Flipper (ms), so AUTO can stay on the modulation that worked. */
    val lastDecode: StateFlow<Long> = _lastDecode.asStateFlow()
    private val _preset = MutableStateFlow(FlipperPreset.OOK650)
    val preset: StateFlow<FlipperPreset> = _preset.asStateFlow()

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
    private fun clean(t: String) = t.replace(ANSI, "")

    /** Run one CLI command and return what it printed before the prompt came back (empty on a timeout). */
    private suspend fun run(cmd: String, ms: Long = 3000): String {
        clear(); write("$cmd\r")
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val t = snapshot()
            val p = t.lastIndexOf(">:")
            if (p > cmd.length) return clean(t.substring(0, p))
            delay(30)
        }
        return ""
    }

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

    /** The bundled companion build for this Flipper's firmware, or null with the reason in [companionNote]. */
    private fun pickBuild(i: FlipperInfo): String? {
        val official = !KNOWN_FORK.containsMatchIn(i.fork)
        val b = BUILDS.firstOrNull { it.major == i.apiMajor && if (it.fork == null) official else i.fork.contains(it.fork, ignoreCase = true) }
        if (b == null) {
            _companionNote.value = "No Mayhem TPP build for ${i.fork.ifBlank { "this firmware" }} API ${i.apiMajor}.${i.apiMinor}. " +
                "Update the Flipper to the latest Momentum, Unleashed or official firmware for FM (2-FSK) keys. Listening AM only."
            return null
        }
        if (i.apiMinor < b.minor) {
            _companionNote.value = "Update the Flipper's firmware for FM (2-FSK) keys, Mayhem TPP needs API ${b.major}.${b.minor} " +
                "and this Flipper has ${i.apiMajor}.${i.apiMinor}. Listening AM only."
            return null
        }
        return b.asset
    }

    /**
     * Make sure Mayhem TPP is running: already open is fine, else install the matching build (skipped when the copy on
     * the SD card already has the same md5) and open it. False leaves the stock rx_raw path; [companionNote] says why.
     */
    suspend fun prepareCompanion(): Boolean {
        if (tppInfo()) { _companion.value = true; _companionNote.value = ""; return true }
        val i = _info.value ?: return false
        val asset = pickBuild(i) ?: return false
        val bytes = loadFap(asset) ?: run { _companionNote.value = "Mayhem TPP is missing from this app build. Listening AM only."; return false }
        val md5 = java.security.MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
        // an open Flipper app can block storage and always blocks ours from opening: close it first (as Flipper's runfap does)
        run("loader close", 2000)
        val onCard = run("storage md5 \"$FAP_PATH\"").lines().map { it.trim() }.firstOrNull { HEX32.matches(it) }
        if (onCard != md5) {
            _companionNote.value = "Installing Mayhem TPP on the Flipper"
            run("storage mkdir \"$FAP_DIR\"")
            run("storage remove \"$FAP_PATH\"")
            var off = 0
            while (off < bytes.size) {
                val n = minOf(CHUNK, bytes.size - off)
                clear(); write("storage write_chunk \"$FAP_PATH\" $n\r")
                if (!await("Ready", 3000) || has("Storage error")) {
                    _companionNote.value = "Could not write Mayhem TPP to the Flipper's SD card: ${clean(snapshot()).lines().lastOrNull { it.isNotBlank() && !it.contains(">:") }?.trim().orEmpty().take(100)}. Listening AM only."
                    write("\u0003"); return false
                }
                runCatching { transport.write(bytes.copyOfRange(off, off + n)) }
                if (!await(">:", 8000)) { _companionNote.value = "The Flipper stopped answering while installing Mayhem TPP. Listening AM only."; return false }
                off += n
            }
            val check = run("storage md5 \"$FAP_PATH\"").lines().map { it.trim() }.firstOrNull { HEX32.matches(it) }
            if (check != md5) { _companionNote.value = "Mayhem TPP did not copy cleanly to the Flipper (md5 mismatch). Listening AM only."; return false }
            com.rocketgod.mayhem.Diag.log("flipper: installed $asset (${bytes.size} bytes)")
        }
        _companionNote.value = "Starting Mayhem TPP on the Flipper"
        val opened = run("loader open \"$FAP_PATH\"", 4000)
        // the app registers `tpp` as it opens; give the loader a moment
        for (t in 0 until 10) { if (tppInfo()) { _companion.value = true; _companionNote.value = ""; com.rocketgod.mayhem.Diag.log("flipper: Mayhem TPP running"); return true }; delay(300) }
        val why = opened.lines().map { it.trim() }.lastOrNull { it.isNotBlank() && !it.startsWith("loader") }.orEmpty()
        com.rocketgod.mayhem.Diag.log("flipper: Mayhem TPP did not start: ${why.ifBlank { "(no reply)" }}")
        _companionNote.value = if (why.isNotBlank()) "Mayhem TPP did not start on the Flipper, it said: ${why.take(100)}. Close any open Flipper app and replug. Listening AM only."
            else "Mayhem TPP did not start on the Flipper. Close any open Flipper app and replug. Listening AM only."
        return false
    }

    private suspend fun tppInfo(): Boolean = run("tpp info", 1500).contains("TPP mayhem_tpp $TPP_VERSION")

    /** Pick the receive preset; FM presets need the companion. A running listen retunes in place. */
    suspend fun setPreset(p: FlipperPreset, quiet: Boolean = false) {
        if (p.fsk && !_companion.value) return
        if (_preset.value != p && !quiet) log("modulation ${p.label} (${p.wire})")
        _preset.value = p
        if (rx != null && _companion.value) write("p ${p.wire}\r")
    }

    private fun log(s: String) = com.rocketgod.mayhem.Diag.log("flipper: $s")
    private var burstLogs = 0
    private var burstLogSecond = 0L

    /**
     * Put a decode on the Flipper's screen as a card: the make's badge (rasterized here from the brand mark, 24x24
     * XBM), the make, and two detail lines. [logo] is the brand's 24-unit SVG path, or null for no badge.
     */
    fun showCard(logo: String?, title: String, line2: String, line3: String) {
        if (!_companion.value || rx == null || !_listening.value) return
        fun clean(t: String, n: Int) = t.replace(Regex("[\\r\\n|\u0003]"), " ").take(n)
        val badge = logo?.let { runCatching { logoXbm(it) }.getOrNull() }.orEmpty()
        write("d $badge|${clean(title, 20)}|${clean(line2, 30)}|${clean(line3, 30)}\r")
    }

    /** Listen on one frequency (a running listen is stopped first: one CC1101, one frequency). */
    suspend fun startRx(hz: Long): Boolean {
        if (rx != null && _companion.value && _listening.value) {
            // the companion retunes in place, no stop and restart
            _rxHz.value = hz; write("f $hz\r"); _status.value = "Listening on %.3f MHz".format(hz / 1e6)
            log("retuned to %.3f MHz".format(hz / 1e6)); return true
        }
        if (rx != null) stopRx()
        _rxHz.value = hz
        val comp = _companion.value
        val stream = ProtoPirate.liveStream("Flipper Zero", { _rxHz.value }, FlipperRaw.GAP_US, { comp && _preset.value.fsk }, { comp && _preset.value.slope }) { r -> decoded(r) }
        rx = FlipperRaw({ f -> keep(f) }, stream, { dbm -> _rssi.value = dbm }) { fb -> _screen.value = fb }
        val cmd = if (comp) "tpp rx $hz ${_preset.value.wire}" else "subghz rx_raw $hz"
        clear(); write("$cmd\r\n")
        // Started = the "Listening" line, in any wording or case, or the first signed interval (a fork that prints no
        // banner). Anything else within 2.5 s is a refusal or a CLI that does not know rx_raw.
        val end = System.currentTimeMillis() + 2500
        var started = false
        while (System.currentTimeMillis() < end) {
            val t = snapshot()
            if (LISTENING.containsMatchIn(t) || SIGNED_TOKEN.containsMatchIn(t)) { started = true; break }
            if (t.contains(">:") && t.indexOf(">:") > cmd.length + 2) break   // back at the prompt: refused
            delay(40)
        }
        if (!started) {
            rx = null; _listening.value = false
            val reply = snapshot().replace(ANSI, "").lines().map { it.trim() }
                .filter { it.isNotBlank() && !it.startsWith(cmd) && it != ">:" }
            val fw = _info.value?.firmware.orEmpty().ifBlank { "unknown firmware" }
            com.rocketgod.mayhem.Diag.log("flipper: $cmd did not start on $fw, reply: ${reply.joinToString(" | ").take(400).ifBlank { "(nothing)" }}")
            write("\u0003")   // leave the CLI clean for the next try
            val why = reply.lastOrNull().orEmpty()
            _status.value = when {
                why.isNotBlank() -> "The Flipper did not start listening on %.3f MHz, it said: %s".format(hz / 1e6, why.take(120))
                else -> "The Flipper did not start listening on %.3f MHz and said nothing. Tap a band to try again.".format(hz / 1e6)
            }
            return false
        }
        // No squelch, like the Flipper's own Sub-GHz app: the decoders see every edge, and a frame is never cut short
        // when the RSSI dips mid-press. (The companion's FM default was -88 dBm.)
        if (comp) write("g -127\r")
        com.rocketgod.mayhem.Diag.log("flipper: listening on $hz via ${if (comp) "Mayhem TPP ${_preset.value.wire}" else "rx_raw"}")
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
        _rssi.value = null
        _status.value = "Receive stopped"
    }

    private fun keep(f: IntArray) {
        _captures.value = (listOf(FlipperCapture(f, _rxHz.value, System.currentTimeMillis(), _preset.value.fsk, _preset.value.shiftHz)) + _captures.value).take(40)
        _heard.value = _heard.value + 1
        // every burst into the log, at most 3 a second so a noisy band cannot bury the rest
        val sec = System.currentTimeMillis() / 1000
        if (sec != burstLogSecond) { burstLogSecond = sec; burstLogs = 0 }
        if (++burstLogs <= 3) log("burst ${f.size} pulses at %.3f MHz ${_preset.value.wire}${_rssi.value?.let { ", $it dBm" }.orEmpty()}".format(_rxHz.value / 1e6))
    }

    /** ProtoPirate read a remote off the Flipper: log it and put it on the Flipper's screen. */
    private fun decoded(r: com.rocketgod.mayhem.core.r433.KeyReading) {
        _lastDecode.value = System.currentTimeMillis()
        val f = r.fields.associate { it.first.lowercase() to it.second }
        val button = f["button"] ?: f["btn"]
        val counter = f["counter"] ?: f["cnt"]
        val make = if (r.family == "key") ProtoPirate.makeOf(r.model) else r.model
        val logo = if (r.family == "key") ProtoPirate.brandLogo(make)?.path else null
        val l2 = listOf(if (make != r.model) r.model else "", r.id.takeIf { it.isNotBlank() }?.let { "ID $it" }.orEmpty()).filter { it.isNotBlank() }.joinToString("  ")   // plain ASCII: the Flipper's fonts have no middle dot
        val l3 = listOf(button.orEmpty(), counter?.let { "CNT $it" }.orEmpty()).filter { it.isNotBlank() }.joinToString("  ")
        log("decoded on ${_preset.value.label}: ${r.model}${if (r.id.isNotBlank()) " id ${r.id}" else ""}${button?.let { " button $it" }.orEmpty()}${counter?.let { " counter $it" }.orEmpty()} at %.3f MHz".format(_rxHz.value / 1e6))
        showCard(logo, make, l2, l3)
    }

    fun close() {
        rx = null; _listening.value = false
        runCatching { transport.write(byteArrayOf(3)) }
        // close the companion too, so the next connect starts it fresh instead of finding it mid-state
        if (_companion.value) { runCatching { Thread.sleep(150); transport.write("tpp quit\r\n".toByteArray(Charsets.ISO_8859_1)); Thread.sleep(150) } }
        runCatching { transport.close() }
        _connected.value = false
    }

    companion object {
        private val ANSI = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
        private val LISTENING = Regex("listening", RegexOption.IGNORE_CASE)
        private val SIGNED_TOKEN = Regex("(^|\\s)[+-]\\d{2,}(\\s|$)")
        private val HEX32 = Regex("[0-9a-f]{32}")

        /** The companion app's version; `tpp info` must report exactly this or it is reinstalled. */
        const val TPP_VERSION = "1.5"
        private const val FAP_DIR = "/ext/apps/Sub-GHz"
        private const val FAP_PATH = "$FAP_DIR/mayhem_tpp.fap"
        /** storage write_chunk size, the one Flipper's own storage.py uses. */
        private const val CHUNK = 8192
        private val KNOWN_FORK = Regex("momentum|unleashed|roguemaster|xtreme", RegexOption.IGNORE_CASE)

        /** One bundled companion build: a FAP loads on the same fork and API major with an equal or newer minor. */
        private class Build(val fork: String?, val major: Int, val minor: Int, val asset: String)
        /** Always built against the latest release of each firmware (re-pin per build, flipper/mayhem_tpp/build.sh). */
        private val BUILDS = listOf(
            Build("momentum", 87, 1, "flipper/mayhem_tpp-mntm.fap"),
            Build("unleashed", 88, 39, "flipper/mayhem_tpp-unlsh.fap"),
            Build(null, 88, 2, "flipper/mayhem_tpp-ofw.fap"),   // official firmware: any fork not named above
        )

        /** A brand's 24-unit SVG path as a 24x24 1-bit XBM (rows of 3 bytes, low bit leftmost), base64. */
        fun logoXbm(path: String): String {
            val p = androidx.core.graphics.PathParser.createPathFromPathData(path)
            val bmp = android.graphics.Bitmap.createBitmap(24, 24, android.graphics.Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(bmp).drawPath(p, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK })
            val out = ByteArray(72)
            for (y in 0 until 24) for (x in 0 until 24) if (android.graphics.Color.alpha(bmp.getPixel(x, y)) > 110) {
                val i = y * 3 + x / 8; out[i] = (out[i].toInt() or (1 shl (x % 8))).toByte()
            }
            bmp.recycle()
            return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
        }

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
                fork = kv["firmware_origin_fork"].orEmpty(),
                apiMajor = kv["firmware_api_major"]?.toIntOrNull() ?: 0,
                apiMinor = kv["firmware_api_minor"]?.toIntOrNull() ?: 0,
            )
        }
    }
}
