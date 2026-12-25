package com.rocketgod.mayhem.core.crow

import com.rocketgod.mayhem.core.r433.ProtoPirate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A byte pipe to the board. The transport (USB serial) delivers raw bytes through [onBytes]; CrowLink does the line
 * framing. Kept small so the serial chip (CH340 now, BLE later) can change without touching the protocol.
 */
interface CrowTransport {
    fun write(bytes: ByteArray)
    fun close()
    var onBytes: ((ByteArray) -> Unit)?
}

/**
 * CrowLink client: talks our firmware on an Evil Crow RF V2 over a [CrowTransport] (see the firmware's PROTOCOL.md).
 * Receive bursts come back as signed-microsecond OOK timings (Flipper RAW_Data), which go straight into ProtoPirate
 * through [ProtoPirate.openSub], so a captured fob shows up as a decoded key with no conversion.
 *
 * Replies are matched by scanning the line log from a mark taken just before the command is sent, so a reply is never
 * missed to a race (the same trick the web client uses).
 */
class CrowLink(private val transport: CrowTransport) {
    private val _connected = MutableStateFlow(true)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private val _fw = MutableStateFlow("")
    val fw: StateFlow<String> = _fw.asStateFlow()
    /** Whether radio 0 (A) and radio 1 (B) reported present. */
    private val _radios = MutableStateFlow(false to false)
    val radios: StateFlow<Pair<Boolean, Boolean>> = _radios.asStateFlow()
    private val _rxCount = MutableStateFlow(0)
    val rxCount: StateFlow<Int> = _rxCount.asStateFlow()
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()
    /** The latest RSSI sweep row (per-channel dBm) for the scan waterfall, or null before the first row. */
    private val _scanRow = MutableStateFlow<IntArray?>(null)
    val scanRow: StateFlow<IntArray?> = _scanRow.asStateFlow()

    /** A sweep row is "SCAN <r> <dbm> <dbm>..."; the "OK SCAN 0 start=..." ack has no bare number after "SCAN r ". */
    private val scanRe = Regex("^SCAN (\\d+) (-?\\d[-0-9 ]*)")

    private val lines = ArrayList<String>()           // guarded by itself
    private val buf = StringBuilder()
    @Volatile private var listening = false
    @Volatile private var rxFreqHz = 433_920_000L

    /** A capture burst: "RX <r> <count> <signed us>...". The digit after the count is what tells it from the "OK RX 0
     *  f=..." acknowledgement, and it may carry ESP32 boot-ROM noise as a prefix, so it is matched anywhere in the line. */
    private val burstRe = Regex("RX (\\d+) (\\d+)\\s+(-?\\d[-0-9 ]*)")

    init {
        transport.onBytes = { bytes -> feed(bytes) }
    }

    private fun feed(bytes: ByteArray) {
        buf.append(String(bytes, Charsets.US_ASCII))
        var i = buf.indexOf("\n")
        while (i >= 0) {
            val line = buf.substring(0, i).trim()
            buf.delete(0, i + 1)
            if (line.isNotEmpty()) onLine(line)
            i = buf.indexOf("\n")
        }
    }

    private fun onLine(line: String) {
        synchronized(lines) { lines.add(line); if (lines.size > 400) lines.subList(0, 100).clear() }
        _log.value = (_log.value + line).takeLast(200)
        // Match anywhere, not just at the start: the first reply after a reset can carry boot-ROM noise in front.
        if (line.contains("PONG CROW") || line.contains("BOOT CROW")) {
            Regex("CROW\\s+(\\S+)").find(line)?.let { _fw.value = it.groupValues[1] }
        }
        Regex("present=(\\d),(\\d)").find(line)?.let {
            _radios.value = (it.groupValues[1] == "1") to (it.groupValues[2] == "1")
        }
        // Radio B's FSK config acknowledged: firmware that knows the carrier-sense squelch echoes "sq=", and only then
        // does B start listening. Older CrowLink would stream FSK noise nonstop and starve radio A's captures.
        if (fskPending && line.startsWith("OK CFG 1")) {
            fskPending = false
            if (listening && line.contains("sq=")) { fskOn = true; send("RX 1"); _status.value = "Listening on %.3f MHz, OOK on radio A and FSK on radio B".format(rxFreqHz / 1e6) }
            else if (listening) _status.value = "Listening on %.3f MHz, OOK only. Update CrowLink to also hear FSK fobs on radio B.".format(rxFreqHz / 1e6)
        }
        if (listening) burstRe.find(line)?.let { handleRx(it) }
        scanRe.find(line)?.let {
            _scanRow.value = it.groupValues[2].trim().split(Regex("\\s+")).mapNotNull { s -> s.toIntOrNull() }.toIntArray()
        }
    }

    /** A matched capture burst -> feed the signed-us timings into ProtoPirate as a RAW .sub. */
    private fun handleRx(m: MatchResult) {
        val pulses = m.groupValues[3].trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }.filter { it != 0 }
        if (pulses.size < 8) return
        // radio B listens FSK: its bursts open as an FSK .sub so the FM decoders run on them
        val fsk = m.groupValues[1] == "1"
        if (fsk && !fskOn) return
        _rxCount.value = _rxCount.value + 1
        runCatching {
            val sub = com.rocketgod.mayhem.core.analyzer.toSub(pulses, rxFreqHz.toDouble(), fsk, if (fsk) 46_000.0 else 0.0)
            val res = ProtoPirate.openSub(sub, "Evil Crow", live = true)
            _status.value = "Captured a burst (${pulses.size} edges). $res"
        }
    }

    private fun mark(): Int = synchronized(lines) { lines.size }

    /** Match a reply anywhere in the line, so boot-ROM noise in front of the first reply still counts. */
    private fun scan(needle: String, from: Int): String? =
        synchronized(lines) { for (i in from until lines.size) if (lines[i].contains(needle)) return lines[i]; null }

    private fun scanRe(re: Regex, from: Int): String? =
        synchronized(lines) { for (i in from until lines.size) if (re.containsMatchIn(lines[i])) return lines[i]; null }

    private suspend fun await(needle: String, ms: Long, from: Int): String? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            scan(needle, from)?.let { return it }
            delay(40)
        }
        return null
    }

    private suspend fun awaitRe(re: Regex, ms: Long, from: Int): String? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            scanRe(re, from)?.let { return it }
            delay(40)
        }
        return null
    }

    fun send(cmd: String) { runCatching { transport.write((cmd + "\n").toByteArray(Charsets.US_ASCII)) } }

    /** PING then INFO; true if the firmware answered. Fills [fw] and [radios]. */
    suspend fun ping(): Boolean {
        var m = mark(); send("PING")
        if (await("OK PONG", 2500, m) == null) return false
        m = mark(); send("INFO"); await("OK INFO", 2000, m)
        return true
    }

    private fun cfg(radio: Int, hz: Long) = send("CFG $radio f=$hz mod=ASK drate=5000 rxbw=203 pa=max")

    /**
     * Radio B's FSK receive profile. A CC1101 demodulates one way at a time, so the two radios split the work: A
     * listens OOK, B listens 2-FSK on the same frequency, and both feed ProtoPirate. ±23 kHz deviation in a 102 kHz
     * filter, measured on the bench to pass a 315 MHz FSK key fob frame for frame; async RX timing is quantized to
     * 1/(8 x data rate), so the data rate is set for timing resolution, not to match a protocol. sq=0 gates capture on
     * carrier sense: an FSK demodulator outputs noise nonstop with no signal, which would flood the serial link.
     */
    private fun cfgFsk(radio: Int, hz: Long) = send("CFG $radio f=$hz mod=2FSK drate=7812 rxbw=102 dev=23 sq=0")

    /** Radio B is listening FSK (the firmware acknowledged the squelch). */
    @Volatile private var fskOn = false
    /** Radio B's FSK config is sent and its acknowledgement not yet seen. */
    @Volatile private var fskPending = false

    fun startRx(hz: Long) {
        rxFreqHz = hz; listening = true
        cfg(0, hz); send("RX 0")
        fskOn = false; fskPending = true
        cfgFsk(1, hz)   // RX 1 follows only if the firmware acknowledges sq= (see onLine)
        _status.value = "Listening on %.3f MHz".format(hz / 1e6)
    }

    fun stopRx() {
        listening = false; fskPending = false
        send("RXSTOP 0"); if (fskOn) send("RXSTOP 1"); fskOn = false
        _status.value = "Receive stopped"
    }

    /** Replay a captured burst (signed-us) on radio 1 at max power. */
    fun txRaw(hz: Long, pulses: List<Int>, reps: Int = 5) {
        cfg(1, hz)
        send("TXRAW 1 reps=$reps " + pulses.joinToString(" "))
    }

    /** Signal generator (the "jammer" modes, for flair): start a waveform on a radio, max power. */
    fun jam(radio: Int, mode: String, hz: Long) { send("JAM $radio mode=$mode f=$hz") }
    fun jamStop(radio: Int) { send("JAMSTOP $radio") }

    /** RSSI scan sweep on a radio; rows arrive via [scanRow] for the waterfall. */
    fun scan(radio: Int, startHz: Long, stepHz: Long, n: Int) { _scanRow.value = null; send("SCAN $radio start=$startHz step=$stepHz n=$n") }
    fun scanStop(radio: Int) { send("SCANSTOP $radio") }

    /**
     * On-board self-test, no fob needed: confirm both radios, then transmit on radio 1 while receiving on radio 0 and
     * check radio 0 hears it, proving receive, transmit and full duplex. Captures are not fed to ProtoPirate.
     */
    suspend fun selfTest(): String {
        if (!ping()) return "No reply. Pick the Evil Crow port and make sure CrowLink is flashed."
        val (a, b) = _radios.value
        val wasListening = listening; listening = false
        if (fskOn) { send("RXSTOP 1"); fskOn = false }; fskPending = false
        var m = mark(); cfg(0, 433_920_000L); await("OK CFG 0", 1500, m)
        m = mark(); cfg(1, 433_920_000L); await("OK CFG 1", 1500, m)
        m = mark(); send("RX 0"); await("OK RX 0", 1500, m)
        val capFrom = mark()
        send("TXRAW 1 reps=6 +500 -500 +500 -500 +1000 -1000 +500 -1500 +500 -500")
        await("OK TX 1", 3000, capFrom)
        val burst = awaitRe(Regex("RX 0 \\d+ "), 2000, capFrom)
        send("RXSTOP 0")
        // the test borrowed both radios: put a running listen (OOK on A, FSK on B) back the way it was
        if (wasListening) startRx(rxFreqHz)
        val radios = "Radio A ${if (a) "OK" else "not found"}, Radio B ${if (b) "OK" else "not found"}"
        val loop = if (burst != null) "Loopback passed, radio 0 heard radio 1. Receive, transmit and full duplex all work."
                   else "Loopback: radio 0 did not hear radio 1. Firmware and radios are fine, check the antennas are on."
        return "CrowLink ${_fw.value.ifEmpty { "?" }} is running. $radios. $loop"
    }

    fun close() { listening = false; runCatching { transport.close() }; _connected.value = false }
}
