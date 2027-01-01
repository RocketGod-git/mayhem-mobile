package com.rocketgod.mayhem.core

import android.content.Context
import android.content.SharedPreferences
import com.rocketgod.mayhem.Diag
import com.rocketgod.mayhem.usb.HackRfOne
import com.rocketgod.mayhem.usb.PlutoSdr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Transmit side (Mayhem siggen / morse / replay / OOK TX): a gate the user must switch on in Settings, TX gain
 * and amp state, one job at a time on the radio that sends: the HackRF's bulk-OUT pipe (half duplex, receive pauses)
 * or a Pluto's transmit pipe (full duplex, receive carries on). Generators produce signed-int8 IQ at [RATE] on a
 * digital offset so the wanted signal never sits on the LO's DC leakage.
 */
object Tx {
    const val RATE = 2_000_000
    /** Baseband offset of every generated signal; the LO is tuned this far below the wanted frequency. */
    const val OFFSET_HZ = 100_000
    private const val AMP = 100.0   // of 127

    /** TX is off until the user switches it on in Settings; a one-shot safety prompt then runs before the first transmission of the session. */
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    /** Settings, TRANSMIT "Allow protected bands": off, [start] refuses every frequency in [TxBands.BLOCKED]. */
    private val _allowProtected = MutableStateFlow(false)
    val allowProtected: StateFlow<Boolean> = _allowProtected.asStateFlow()
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()
    private val _gain = MutableStateFlow(20)
    val gain: StateFlow<Int> = _gain.asStateFlow()
    private val _amp = MutableStateFlow(false)
    val amp: StateFlow<Boolean> = _amp.asStateFlow()
    /** Per-session safety acknowledgement: fires the antenna/dummy-load prompt on the first transmission. */
    private val _needsPrompt = MutableStateFlow(true)
    val needsPrompt: StateFlow<Boolean> = _needsPrompt.asStateFlow()
    fun acknowledgeSafety() { _needsPrompt.value = false }
    /** The safety prompt is due again, as at the start of a session. */
    internal fun armSafety() { _needsPrompt.value = true }

    /**
     * Where a transmission goes: the radio that is running, a Pluto's transmit pipe or the HackRF's bulk-OUT pipe. A
     * job is in HackRF terms (TX VGA and amp), which a Pluto maps onto its own attenuation. The tests put a stand-in
     * radio here.
     */
    interface Pipe { val running: Boolean; fun transmit(job: HackRfOne.TxJob): Boolean; fun abort(); fun retune(hz: Long) {} }
    @Volatile internal var pipe: Pipe = object : Pipe {
        private fun pluto() = Radio.kind.value == Radio.Kind.PLUTO || (PlutoSdr.running && !HackRfOne.running)
        override val running get() = if (pluto()) PlutoSdr.running else HackRfOne.running
        override fun transmit(job: HackRfOne.TxJob) = if (pluto()) PlutoSdr.transmit(job) else HackRfOne.transmit(job)
        // both are told: a stop is never lost to a radio switch in between
        override fun abort() { HackRfOne.abortTx(); PlutoSdr.abortTx() }
        override fun retune(hz: Long) = if (pluto()) PlutoSdr.retuneTx(hz) else HackRfOne.retuneTx(hz)
    }

    /**
     * A Flipper .sub handed over by another app (the Analyzer's SEND TO TX) for the SubGHz tab to load: the file, the
     * frequency to replay it on (0 = the dial's), and a line saying where it came from. Nothing is sent until REPLAY
     * is pressed there, behind the same safety prompt as everything else.
     */
    class SubHandoff(val text: String, val freqHz: Long, val note: String)
    private val _handoff = MutableStateFlow<SubHandoff?>(null)
    val handoff: StateFlow<SubHandoff?> = _handoff.asStateFlow()
    fun handOff(h: SubHandoff?) { _handoff.value = h }

    fun load(ctx: Context) = load(ctx.getSharedPreferences("mayhem", Context.MODE_PRIVATE))
    internal fun load(prefs: SharedPreferences) {
        _enabled.value = prefs.getBoolean("tx_enabled", false)
        _allowProtected.value = prefs.getBoolean("tx_protected_bands", false)
    }
    fun setEnabled(ctx: Context?, on: Boolean) {
        _enabled.value = on
        ctx?.getSharedPreferences("mayhem", Context.MODE_PRIVATE)?.edit()?.putBoolean("tx_enabled", on)?.apply()
        if (!on) stop()
    }
    fun setAllowProtected(ctx: Context?, on: Boolean) {
        _allowProtected.value = on
        ctx?.getSharedPreferences("mayhem", Context.MODE_PRIVATE)?.edit()?.putBoolean("tx_protected_bands", on)?.apply()
    }
    fun setGain(db: Int) { _gain.value = db.coerceIn(0, 47) }
    fun toggleAmp() { _amp.value = !_amp.value }

    /**
     * Run a generator as one transmission; returns false if TX is disabled, the frequency is protected, the radio is
     * down, or busy. [hops]: every frequency the job retunes to. [halfSpanHz]: how far the signal reaches either side.
     */
    fun refusal(freqs: LongArray, halfSpanHz: Long = 0): String {
        if (!_enabled.value) return "transmit is switched off in Settings"
        if (!_allowProtected.value) for (f in freqs) { val b = TxBands.blocked(f - halfSpanHz, f + halfSpanHz) ?: continue; return TxBands.message(b) }
        return ""
    }

    fun start(label: String, freqHz: Long, rateHz: Int, offsetHz: Int, txVgaDb: Int = _gain.value, amp: Boolean = _amp.value, hops: LongArray? = null, halfSpanHz: Long = 0, fill: (ByteArray) -> Int): Boolean {
        val why = refusal(hops ?: longArrayOf(freqHz), halfSpanHz)
        if (why.isNotEmpty()) { _status.value = why; return false }
        if (_needsPrompt.value) { _status.value = "confirm the safety prompt first"; return false }
        if (!Radio.canTransmit) { _status.value = "${Radio.name} receives only, transmitting needs a HackRF"; return false }
        if (!pipe.running) { _status.value = "no radio that can transmit"; return false }
        if (_active.value) { _status.value = "already transmitting"; return false }
        val job = HackRfOne.TxJob(label, freqHz - offsetHz, rateHz, txVgaDb, amp, fill) { err ->
            _active.value = false
            _status.value = if (err == null) "done · $label" else "TX failed: $err"
            if (err != null) Diag.log("TX: $err")
        }
        if (!pipe.transmit(job)) { _status.value = "radio busy"; return false }
        _active.value = true; _status.value = "TX · $label"
        return true
    }
    fun stop() { pipe.abort() }

    /**
     * The Signal Generator: [gen] (core/SigGen.kt, built at [RATE]) writes unit baseband, moved here onto the digital
     * offset. It runs until [stop], and the app may change the generator's settings while it plays.
     * Twin of the web's Tx.waveform (web/src/tx.ts).
     */
    fun waveform(label: String, freqHz: Long, gen: SigGen): Boolean {
        var re = FloatArray(0); var im = FloatArray(0)
        // a turning phasor rather than a cos and a sin a sample, set back on the circle each buffer
        var cr = 1.0; var ci = 0.0
        val sr = cos(2 * PI * OFFSET_HZ / RATE); val si = sin(2 * PI * OFFSET_HZ / RATE)
        return start(label, freqHz, RATE, OFFSET_HZ) { buf ->
            val n = buf.size / 2
            if (re.size < n) { re = FloatArray(n); im = FloatArray(n) }
            gen.fill(re, im, n)
            for (i in 0 until n) {
                val t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t
                val x = re[i].toDouble(); val y = im[i].toDouble()
                buf[2 * i] = Math.round(AMP * (x * cr - y * ci)).toInt().toByte(); buf[2 * i + 1] = Math.round(AMP * (x * ci + y * cr)).toInt().toByte()
            }
            val m = kotlin.math.hypot(cr, ci); cr /= m; ci /= m
            n * 2
        }
    }

    /** Move a running [waveform] to [freqHz] (the dial moved while keyed): the LO goes [OFFSET_HZ] below it. */
    fun retuneWaveform(freqHz: Long) { if (_active.value) pipe.retune(freqHz - OFFSET_HZ) }

    /**
     * The network analyzer's tone (Duplex and Radar): a steady carrier [offsetHz] above the LO, at [rateHz] (the
     * receive rate, so the two share the chip's clock sample for sample), at [txVgaDb], until [stop]. The LO is then
     * moved by the sweep.
     */
    fun tone(freqHz: Long, offsetHz: Int, rateHz: Int, txVgaDb: Int): Boolean {
        // a turning phasor rather than a cos and a sin a sample (2.5 million a second), set back on the circle each buffer
        var cr = 1.0; var ci = 0.0
        val sr = cos(2 * PI * offsetHz / rateHz); val si = sin(2 * PI * offsetHz / rateHz)
        return start("sweep tone %.3f MHz".format(java.util.Locale.US, freqHz / 1e6), freqHz + offsetHz, rateHz, offsetHz, txVgaDb, false) { buf ->
            val n = buf.size / 2
            for (i in 0 until n) {
                val t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t
                buf[2 * i] = Math.round(AMP * cr).toInt().toByte(); buf[2 * i + 1] = Math.round(AMP * ci).toInt().toByte()
            }
            val m = kotlin.math.hypot(cr, ci); cr /= m; ci /= m
            n * 2
        }
    }

    /**
     * Push-to-talk FM voice from the microphone: pre-emphasis and a limiter on the voice, an optional CTCSS tone
     * underneath, until [stop]. [read] hands over one 48 kHz microphone sample at a time.
     */
    fun fmVoice(freqHz: Long, devHz: Double, ctcssHz: Double, read: () -> Float): Boolean {
        var ph = 0.0; var tph = 0.0; var hold = 0.0; var sub = 0.0; var pre = 0.0
        val inc = 2 * PI * OFFSET_HZ / RATE; val tInc = 2 * PI * ctcssHz / RATE; val step = Mic.RATE.toDouble() / RATE
        return start("FM voice %.4f MHz".format(freqHz / 1e6), freqHz, RATE, OFFSET_HZ) { buf ->
            val n = buf.size / 2
            for (i in 0 until n) {
                sub += step
                if (sub >= 1) { sub -= 1; val a = read().toDouble(); pre = 0.7 * pre + (a - 0.7 * pre); hold = (pre * 2.5).coerceIn(-1.0, 1.0) }
                val tone = if (ctcssHz > 0) 0.12 * sin(tph) else 0.0
                tph += tInc; if (tph > 2 * PI) tph -= 2 * PI
                ph += inc + 2 * PI * devHz * (hold * 0.85 + tone) / RATE
                if (ph > 2 * PI) ph -= 2 * PI else if (ph < 0) ph += 2 * PI
                buf[2 * i] = (AMP * cos(ph)).toInt().toByte(); buf[2 * i + 1] = (AMP * sin(ph)).toInt().toByte()
            }
            n * 2
        }
    }

    enum class SigMode(val label: String) { CW("CW carrier"), FM_TONE("FM tone"), AM_TONE("AM tone"), SWEEP("sweep ±50 kHz") }

    /** Signal generator: a carrier, an FM- or AM-modulated 1 kHz tone, or a slow sweep. [seconds] 0 = until stopped. */
    fun sigGen(freqHz: Long, mode: SigMode, toneHz: Double = 1000.0, seconds: Int = 0): Boolean {
        var ph = 0.0; var mph = 0.0; var sph = 0.0; var remaining = if (seconds > 0) seconds.toLong() * RATE else Long.MAX_VALUE
        val inc = 2 * PI * OFFSET_HZ / RATE; val mInc = 2 * PI * toneHz / RATE; val sInc = 2 * PI * 0.5 / RATE
        return start("${mode.label} %.4f MHz".format(freqHz / 1e6), freqHz, RATE, OFFSET_HZ) { buf ->
            if (remaining <= 0) return@start 0
            val n = minOf(buf.size / 2L, remaining).toInt()
            for (i in 0 until n) {
                var a = AMP; var f = inc
                when (mode) {
                    SigMode.FM_TONE -> { mph += mInc; f = inc + 2 * PI * 5000.0 * sin(mph) / RATE }
                    SigMode.AM_TONE -> { mph += mInc; a = AMP * (0.5 + 0.5 * sin(mph)) }
                    SigMode.SWEEP -> { sph += sInc; f = inc + 2 * PI * 50_000.0 * sin(sph) / RATE }
                    SigMode.CW -> {}
                }
                ph += f; if (ph > 2 * PI) ph -= 2 * PI
                buf[2 * i] = (a * cos(ph)).toInt().toByte(); buf[2 * i + 1] = (a * sin(ph)).toInt().toByte()
            }
            remaining -= n
            n * 2
        }
    }

    /** Morse keyer: CW (keyed carrier) or an FM tone anyone with a scanner can hear. */
    fun morse(text: String, wpm: Int, freqHz: Long, fmTone: Boolean): Boolean {
        val dit = (1.2 / wpm.coerceIn(5, 60) * RATE).toLong()   // samples per dit (PARIS timing)
        val keying = ArrayList<Pair<Boolean, Long>>()
        for (word in text.uppercase().trim().split(Regex("\\s+"))) {
            for ((ci, ch) in word.withIndex()) {
                val code = MORSE[ch] ?: continue
                for ((k, sym) in code.withIndex()) { keying.add(true to (if (sym == '.') dit else dit * 3)); if (k < code.length - 1) keying.add(false to dit) }
                if (ci < word.length - 1) keying.add(false to dit * 3)
            }
            keying.add(false to dit * 7)
        }
        if (keying.isEmpty()) { _status.value = "nothing to send"; return false }
        var idx = 0; var left = keying[0].second; val ramp = RATE / 250   // 4 ms edges
        var ph = 0.0; var mph = 0.0; val inc = 2 * PI * OFFSET_HZ / RATE; val mInc = 2 * PI * 800.0 / RATE
        var env = 0.0
        return start("Morse \"${text.take(24)}\"", freqHz, RATE, OFFSET_HZ) { buf ->
            if (idx >= keying.size) return@start 0
            val n = buf.size / 2
            for (i in 0 until n) {
                if (left <= 0) { idx++; if (idx >= keying.size) { for (k in i until n) { buf[2 * k] = 0; buf[2 * k + 1] = 0 }; return@start n * 2 }; left = keying[idx].second }
                val on = keying[idx].first
                env += if (on) 1.0 / ramp else -1.0 / ramp; env = env.coerceIn(0.0, 1.0)
                left--
                val a: Double; var f = inc
                if (fmTone) { a = AMP; mph += mInc; f = inc + (if (env > 0) 2 * PI * 3000.0 * env * sin(mph) / RATE else 0.0) }
                else a = AMP * env
                ph += f; if (ph > 2 * PI) ph -= 2 * PI
                buf[2 * i] = (a * cos(ph)).toInt().toByte(); buf[2 * i + 1] = (a * sin(ph)).toInt().toByte()
            }
            n * 2
        }
    }

    /**
     * One JS8 frame on USB: the carrier at [rfHz] (dial + audio offset of tone 0) moved by the frame's tone track,
     * [track] being the offset in Hz at [trackRate] samples per second, with the frame's end ramps.
     */
    fun js8(label: String, rfHz: Long, track: FloatArray, trackRate: Int, symSamples: Int): Boolean {
        val n = Math.round(track.size.toDouble() * RATE / trackRate).toInt(); val sps = Math.round(symSamples.toDouble() * RATE / trackRate).toInt()
        var i = 0; var ph = 0.0
        return start(label, rfHz, RATE, OFFSET_HZ) { buf ->
            if (i >= n) return@start 0
            val m = minOf(buf.size / 2, n - i)
            for (k in 0 until m) {
                val f = track[minOf(track.size - 1, (i.toLong() * trackRate / RATE).toInt())]
                ph += 2 * PI * (OFFSET_HZ + f) / RATE; if (ph > 2 * PI) ph -= 2 * PI
                val a = AMP * com.rocketgod.mayhem.core.js8.Js8Synth.rampAt(i, n, sps)
                buf[2 * k] = Math.round(a * cos(ph)).toInt().toByte(); buf[2 * k + 1] = Math.round(a * sin(ph)).toInt().toByte()
                i++
            }
            m * 2
        }
    }

    /**
     * One LoRa frame (LoraTx.modulate: interleaved I/Q, unit amplitude, at [rate]) on [freqHz], sent once on the usual
     * digital offset off the LO.
     */
    fun loraBurst(freqHz: Long, iq: FloatArray, rate: Int, label: String): Boolean {
        val n = iq.size / 2; val inc = 2 * PI * OFFSET_HZ / rate
        var i = 0
        return start(label, freqHz, rate, OFFSET_HZ) { buf ->
            if (i >= n) return@start 0
            val m = minOf(buf.size / 2, n - i)
            for (k in 0 until m) {
                val w = inc * i; val c = cos(w); val s = sin(w); val x = iq[2 * i]; val y = iq[2 * i + 1]
                buf[2 * k] = Math.round(AMP * (x * c - y * s)).toInt().toByte(); buf[2 * k + 1] = Math.round(AMP * (x * s + y * c)).toInt().toByte()
                i++
            }
            m * 2
        }
    }

    /** Replay a capture (.c8 signed int8 I/Q) at the rate and frequency in its sidecar. */
    fun replay(c8: File): Boolean {
        val side = File(c8.path.removeSuffix(".c8") + ".txt")
        var rate = RATE; var freq = 0L
        if (side.exists()) for (line in side.readLines()) {
            if (line.startsWith("sample_rate=")) rate = line.substringAfter("=").trim().toIntOrNull() ?: rate
            if (line.startsWith("center_frequency=")) freq = line.substringAfter("=").trim().toLongOrNull() ?: 0L
        }
        if (freq == 0L) { _status.value = "capture has no sidecar with its frequency"; return false }
        val input = try { FileInputStream(c8) } catch (e: Exception) { _status.value = "cannot open ${c8.name}"; return false }
        return start("replay ${c8.name}", freq, rate, 0, halfSpanHz = rate / 2L) { buf ->
            val n = try { input.read(buf) } catch (e: Exception) { -1 }
            if (n <= 0) { runCatching { input.close() }; 0 } else n
        }.also { if (!it) runCatching { input.close() } }
    }

    /** Fixed-code OOK remote (Princeton / PT2262 family): sync = te high + 31·te low; 0 = te high + 3te low; 1 = 3te high + te low. */
    fun ookPrinceton(freqHz: Long, code: Long, bits: Int, teUs: Int, repeats: Int): Boolean {
        val te = (teUs.toLong() * RATE / 1_000_000L)
        val frame = ArrayList<Pair<Boolean, Long>>()
        repeat(repeats.coerceIn(1, 50)) {
            for (b in bits - 1 downTo 0) { if ((code ushr b) and 1L == 1L) { frame.add(true to te * 3); frame.add(false to te) } else { frame.add(true to te); frame.add(false to te * 3) } }
            frame.add(true to te); frame.add(false to te * 31)
        }
        var idx = 0; var left = frame[0].second; var ph = 0.0; val inc = 2 * PI * OFFSET_HZ / RATE
        return start("OOK %X (%d bits)".format(code, bits), freqHz, RATE, OFFSET_HZ) { buf ->
            if (idx >= frame.size) return@start 0
            val n = buf.size / 2
            for (i in 0 until n) {
                if (left <= 0) { idx++; if (idx >= frame.size) { for (k in i until n) { buf[2 * k] = 0; buf[2 * k + 1] = 0 }; return@start n * 2 }; left = frame[idx].second }
                left--
                ph += inc; if (ph > 2 * PI) ph -= 2 * PI
                val a = if (frame[idx].first) AMP else 0.0
                buf[2 * i] = (a * cos(ph)).toInt().toByte(); buf[2 * i + 1] = (a * sin(ph)).toInt().toByte()
            }
            n * 2
        }
    }

    // ---- FSK / AFSK / OOK generators from TxEncoders (POCSAG, RTTY, APRS, tones, DTMF) ------------------------

    /** Stream a bit list as 2-level FSK: bit true = +[devHz], false = −[devHz], at [baud] on the offset carrier. */
    private fun fskBits(label: String, freqHz: Long, bits: BooleanArray, baud: Int, devHz: Double): Boolean {
        val spb = RATE.toDouble() / baud
        var i = 0L; val total = (bits.size * spb).toLong()
        var ph = 0.0; val inc = 2 * PI * OFFSET_HZ / RATE
        return start(label, freqHz, RATE, OFFSET_HZ) { buf ->
            if (i >= total) return@start 0
            val n = buf.size / 2
            for (k in 0 until n) {
                val bi = (i / spb).toInt().let { if (it < bits.size) it else bits.size - 1 }
                val dev = if (bits[bi]) devHz else -devHz
                ph += inc + 2 * PI * dev / RATE; if (ph > 2 * PI) ph -= 2 * PI; if (ph < 0) ph += 2 * PI
                buf[2 * k] = (AMP * cos(ph)).toInt().toByte(); buf[2 * k + 1] = (AMP * sin(ph)).toInt().toByte()
                i++
                if (i >= total) { for (j in k + 1 until n) { buf[2 * j] = 0; buf[2 * j + 1] = 0 }; return@start n * 2 }
            }
            n * 2
        }
    }

    /** Stream a list of per-symbol audio tones (Hz; 0 = silence) as narrowband FM — used by AFSK, RTTY audio, DTMF, tones. */
    private fun fmTones(label: String, freqHz: Long, tones: DoubleArray, samplesPerTone: Int, devHz: Double, sumPairs: DoubleArray? = null): Boolean {
        var idx = 0; var left = samplesPerTone
        var ph = 0.0; var aph = 0.0; var aph2 = 0.0
        val inc = 2 * PI * OFFSET_HZ / RATE
        return start(label, freqHz, RATE, OFFSET_HZ) { buf ->
            if (idx >= tones.size) return@start 0
            val n = buf.size / 2
            for (k in 0 until n) {
                if (left <= 0) { idx++; if (idx >= tones.size) { for (j in k until n) { buf[2 * j] = 0; buf[2 * j + 1] = 0 }; return@start n * 2 }; left = samplesPerTone }
                left--
                val t = tones[idx]
                var audio = 0.0
                if (t > 0) { aph += 2 * PI * t / RATE; audio = sin(aph) }
                if (sumPairs != null && idx < sumPairs.size && sumPairs[idx] > 0) { aph2 += 2 * PI * sumPairs[idx] / RATE; audio = (audio + sin(aph2)) * 0.5 }
                ph += inc + 2 * PI * devHz * audio / RATE; if (ph > 2 * PI) ph -= 2 * PI; if (ph < 0) ph += 2 * PI
                buf[2 * k] = (AMP * cos(ph)).toInt().toByte(); buf[2 * k + 1] = (AMP * sin(ph)).toInt().toByte()
            }
            n * 2
        }
    }

    /** POCSAG pager transmit: address + optional message, 512/1200/2400 baud, ±4.5 kHz FSK (Mayhem pocsag_encode). */
    fun pocsag(address: Int, function: Int, message: String, type: TxEncoders.PocsagType, baud: Int, freqHz: Long): Boolean {
        val bits = TxEncoders.pocsagBits(TxEncoders.pocsag(address, function, message, type))
        return fskBits("POCSAG $address $baud", freqHz, bits, baud, 4500.0)
    }

    /** RTTY: ITA2 Baudot, 5 bits between a start (space) and 1.5 stop (mark) bits, [shiftHz] FSK (mark = high). */
    fun rtty(text: String, baud: Int, shiftHz: Double, freqHz: Long): Boolean {
        val syms = TxEncoders.baudot(text)
        val bits = ArrayList<Boolean>()
        for (s in syms) {
            bits.add(false)                                   // start bit (space)
            for (b in 0 until 5) bits.add((s ushr b) and 1 == 1)
            repeat(3) { bits.add(true) }                      // ~1.5 stop bits at double sampling below; here 3 half-bits
        }
        // double the baud resolution so 1.5 stop bits land cleanly
        return fskBits("RTTY $baud/$shiftHz", freqHz, BooleanArray(bits.size) { bits[it] }, baud, shiftHz / 2)
    }

    /** APRS position/status: Bell 202 AFSK (1200/2200 Hz, 1200 baud) NFM, an AX.25 UI frame. */
    fun aprs(source: String, info: String, freqHz: Long): Boolean {
        val bits = TxEncoders.ax25Bits(TxEncoders.ax25Aprs(source, info), 48)
        val spb = RATE / 1200
        val tones = DoubleArray(bits.size) { if (bits[it]) 1200.0 else 2200.0 }
        return fmTones("APRS $source", freqHz, tones, spb, 3500.0)
    }

    enum class ToneMode(val label: String) { SINGLE("1 kHz"), TWO_TONE("two-tone"), DTMF("DTMF") }

    /** Tone generator: a single 1 kHz tone, a 1000/1600 Hz two-tone test, or a DTMF string. */
    fun tones(mode: ToneMode, dtmf: String, freqHz: Long): Boolean {
        val sr = RATE
        return when (mode) {
            ToneMode.SINGLE -> fmTones("tone 1 kHz", freqHz, DoubleArray(1) { 1000.0 }, sr * 3, 3000.0)
            ToneMode.TWO_TONE -> fmTones("two-tone", freqHz, DoubleArray(1) { 1000.0 }, sr * 3, 3000.0, DoubleArray(1) { 1600.0 })
            ToneMode.DTMF -> {
                val row = ArrayList<Double>(); val col = ArrayList<Double>()
                for (ch in dtmf) { val p = TxEncoders.dtmf(ch) ?: continue; row.add(p.first.toDouble()); col.add(p.second.toDouble()); row.add(0.0); col.add(0.0) }
                if (row.isEmpty()) { _status.value = "no DTMF digits"; return false }
                fmTones("DTMF $dtmf", freqHz, row.toDoubleArray(), sr / 8, 3000.0, col.toDoubleArray())
            }
        }
    }

    // ---- The rest of the Mayhem TX apps (TxApps encoders + wrappers) ------------------------------------------

    /** Pulse trains are built in memory up front; past this a typed-in range or duration would exhaust the heap. */
    private const val MAX_PULSES = 1_000_000L
    private fun tooLong(pulses: Long): Boolean {
        if (pulses <= MAX_PULSES) return false
        _status.value = "too long · %,d pulses, the limit is %,d — narrow it down".format(pulses, MAX_PULSES)
        return true
    }

    /** Timed OOK pulse train (level, duration in samples) — used by SubGHz replay and OOK-based emitters. */
    private fun ookPulses(label: String, freqHz: Long, pulses: List<Pair<Boolean, Long>>): Boolean {
        if (pulses.isEmpty()) { _status.value = "empty pulse list"; return false }
        var idx = 0; var left = pulses[0].second; var ph = 0.0; val inc = 2 * PI * OFFSET_HZ / RATE
        return start(label, freqHz, RATE, OFFSET_HZ) { buf ->
            if (idx >= pulses.size) return@start 0
            val n = buf.size / 2
            for (i in 0 until n) {
                if (left <= 0) { idx++; if (idx >= pulses.size) { for (k in i until n) { buf[2 * k] = 0; buf[2 * k + 1] = 0 }; return@start n * 2 }; left = pulses[idx].second }
                left--
                ph += inc; if (ph > 2 * PI) ph -= 2 * PI
                val a = if (pulses[idx].first) AMP else 0.0
                buf[2 * i] = (a * cos(ph)).toInt().toByte(); buf[2 * i + 1] = (a * sin(ph)).toInt().toByte()
            }
            n * 2
        }
    }

    /** MDC-1200 (Motorola PTT-ID): 1200 bps AFSK, ±2.5 kHz FM, 1200/1800 Hz mark/space. */
    fun mdc1200(op: Int, arg: Int, unitId: Int, freqHz: Long): Boolean {
        val bytes = TxApps.mdcPacket(op, arg, unitId)
        val bits = BooleanArray(bytes.size * 8) { (bytes[it / 8].toInt() ushr (7 - (it % 8))) and 1 == 1 }
        val spb = RATE / 1200
        val tones = DoubleArray(bits.size) { if (bits[it]) 1200.0 else 1800.0 }
        return fmTones("MDC-1200 %04X op=%02X".format(unitId, op), freqHz, tones, spb, 2500.0)
    }

    /** Motorola Quick-Call II two-tone paging: 1 s of tone A, then 3 s of tone B, then a 30 s carrier hold. */
    fun quickCall2(freqA: Double, freqB: Double, freqHz: Long): Boolean {
        val tones = doubleArrayOf(freqA, freqB, 0.0)
        val samplesPerTone = RATE * 30 / 30       // fmTones uses one fixed dwell; approximate with the median 3 s
        // Custom: emit A for 1 s, B for 3 s, silence for 26 s → build a piecewise tone list at 1 s granularity.
        val list = ArrayList<Double>()
        repeat(1) { list.add(freqA) }
        repeat(3) { list.add(freqB) }
        repeat(26) { list.add(0.0) }
        return fmTones("QC-II %.0f/%.0f".format(freqA, freqB), freqHz, list.toDoubleArray(), RATE, 3000.0)
    }

    /** Frequency hopper: dwell [dwellMs] on each of [freqs] in order, sending a CW carrier the whole time. */
    fun frequencyHopper(freqs: LongArray, dwellMs: Int): Boolean {
        if (freqs.isEmpty()) { _status.value = "empty hop list"; return false }
        var hi = 0; var samplesLeft = (dwellMs * RATE / 1000L)
        var ph = 0.0
        return start("hop ×${freqs.size} · ${dwellMs}ms", freqs[0], RATE, 0, hops = freqs) { buf ->
            if (hi >= freqs.size) return@start 0
            val n = buf.size / 2
            for (i in 0 until n) {
                if (samplesLeft <= 0) { hi++; if (hi >= freqs.size) { for (k in i until n) { buf[2 * k] = 0; buf[2 * k + 1] = 0 }; return@start n * 2 }; samplesLeft = (dwellMs * RATE / 1000L); pipe.retune(freqs[hi]) }
                samplesLeft--
                ph += 2 * PI * 0 / RATE
                buf[2 * i] = (AMP * cos(ph)).toInt().toByte(); buf[2 * i + 1] = (AMP * sin(ph)).toInt().toByte()
            }
            n * 2
        }
    }

    /** OOK noise / jammer: random on/off keying at [chipUs] per chip, over the tuned frequency. Authorised RF-lab work only. */
    fun ookNoise(seed: Long, chipUs: Int, seconds: Int, freqHz: Long): Boolean {
        val chipSamples = (chipUs.toLong() * RATE / 1_000_000L).coerceAtLeast(1)
        val chipCount = seconds.toLong() * RATE / chipSamples
        if (tooLong(chipCount)) return false
        val bits = TxApps.noiseBits(if (seed == 0L) System.nanoTime() else seed, chipCount.toInt())
        val pulses = bits.map { (it to chipSamples) }
        return ookPulses("noise %ds %dµs".format(seconds, chipUs), freqHz, pulses)
    }

    /** OOK brute-force: iterate a Princeton/PT2262 codespace sending each code once. */
    fun ookBrute(freqHz: Long, bits: Int, start: Long, end: Long, teUs: Int): Boolean {
        val range = TxApps.bruteRange(bits, start, end)
        if (!range.isEmpty() && tooLong((range.last - range.first + 1) * (2 * bits + 2))) return false
        val te = (teUs.toLong() * RATE / 1_000_000L).coerceAtLeast(1)
        val frame = ArrayList<Pair<Boolean, Long>>()
        for (code in range) {
            for (b in bits - 1 downTo 0) { if ((code ushr b) and 1L == 1L) { frame.add(true to te * 3); frame.add(false to te) } else { frame.add(true to te); frame.add(false to te * 3) } }
            frame.add(true to te); frame.add(false to te * 31)
        }
        return ookPulses("OOK brute %d..%d".format(range.first, range.last), freqHz, frame)
    }

    /** ADS-B Mode-S DF17 transmit: 500 kbps PPM at 1090 MHz. Use a 6+ MHz rate on the HackRF. Rebroadcasts are illegal in most places. */
    fun adsb(icaoHex: String, me: Long): Boolean {
        val icao = icaoHex.trim().takeIf { Regex("[0-9A-Fa-f]{6}").matches(it) }?.toInt(16) ?: 0
        if (icao == 0) { _status.value = "ICAO address: enter 6 hex digits, 000001 to FFFFFF"; return false }
        val frame = TxApps.adsbFrame(icao, me)
        val slots = TxApps.adsbSymbols(frame)
        val rate = 8_000_000
        val samplesPerHalfUs = rate / 2_000_000
        val total = slots.size.toLong() * samplesPerHalfUs
        var idx = 0L
        return start("ADS-B ${"%06X".format(icao)}", 1_090_000_000L, rate, 0) { buf ->
            if (idx >= total) return@start 0
            val n = buf.size / 2
            for (i in 0 until n) {
                val s = (idx / samplesPerHalfUs).toInt().let { if (it < slots.size) it else slots.size - 1 }
                val a = if (slots[s]) AMP else 0.0
                buf[2 * i] = a.toInt().toByte(); buf[2 * i + 1] = 0
                idx++
                if (idx >= total) { for (k in i + 1 until n) { buf[2 * k] = 0; buf[2 * k + 1] = 0 }; return@start n * 2 }
            }
            n * 2
        }
    }

    /** SubGHz replay: play a Flipper .sub RAW file as an OOK pulse train on [freqHz]. */
    fun subghzReplay(subFileText: String, freqHz: Long, repeats: Int): Boolean {
        val basic = TxApps.parseSubFile(subFileText)
        if (basic.isEmpty()) { _status.value = "no RAW_Data pulses found"; return false }
        val pulses = ArrayList<Pair<Boolean, Long>>()
        repeat(repeats.coerceIn(1, 20)) { for ((level, us) in basic) pulses.add(level to (us.toLong() * RATE / 1_000_000L).coerceAtLeast(1)) }
        return ookPulses("SubGHz replay ${basic.size} pulses × $repeats", freqHz, pulses)
    }

    /** KeeLoq (HCS301) OOK transmission: [key] is the manufacturer key, [counter] the current counter value. */
    fun keeloqTx(key: Long, serial: Int, button: Int, counter: Int, freqHz: Long, repeats: Int): Boolean {
        val plain = ((button and 0xF) shl 28) or (counter and 0x0FFFFFFF)
        val encrypted = TxApps.keeloqEncrypt(plain, key)
        val bits = TxApps.keeloqFrame(encrypted, serial, button, false, false)
        // HCS301 PWM: 0 = 1te high + 2te low; 1 = 2te high + 1te low; te ≈ 400 µs. Frame is repeated with a header burst.
        val te = 400L * RATE / 1_000_000L
        val pulses = ArrayList<Pair<Boolean, Long>>()
        repeat(repeats.coerceIn(1, 8)) {
            repeat(12) { pulses.add(true to te); pulses.add(false to te) }   // 12-cycle wake-up burst
            pulses.add(true to te); pulses.add(false to te * 10)              // header gap
            for (b in bits) { if (b) { pulses.add(true to te * 2); pulses.add(false to te) } else { pulses.add(true to te); pulses.add(false to te * 2) } }
            pulses.add(false to te * 40)                                       // inter-frame gap
        }
        return ookPulses("KeeLoq #${counter}", freqHz, pulses)
    }

    // ---- Troll app transmitters (in every build; BuildConfig.INCLUDE_TROLL) ------------------------

    /** Tesla charge-port opener — a fixed OOK burst, same on 315 (US/JP) and 433.92 MHz (EU). See TxApps.teslaPulses. */
    fun teslaChargePort(freqHz: Long): Boolean =
        ookPulses("Tesla charge port ${"%.2f".format(freqHz / 1e6)} MHz", freqHz, TxApps.teslaPulses(RATE))

    /** Gate/garage opener brute: stream a de Bruijn sequence as Princeton symbols, opening every n-bit fixed code in one pass. */
    fun gateOpener(bits: Int, teUs: Int, freqHz: Long): Boolean {
        val seq = TxApps.deBruijn(bits)
        val te = maxOf(1L, (teUs.toLong() * RATE / 1_000_000L))
        val pulses = ArrayList<Pair<Boolean, Long>>(seq.size * 2)
        // Each code bit as a Princeton symbol: 1 = long-high/short-low, 0 = short-high/long-low.
        for (b in seq) { if (b == 1) { pulses.add(true to te * 3); pulses.add(false to te) } else { pulses.add(true to te); pulses.add(false to te * 3) } }
        return ookPulses("gate opener ${bits}-bit · ${seq.size} sym", freqHz, pulses)
    }

    /** Spoof an Acurite 592TXR weather sensor so a nearby display shows a phantom temperature/humidity. See TxWeather. */
    fun weatherSpoof(tempC: Double, humidity: Int?, freqHz: Long): Boolean {
        val pulses = TxWeather.weatherPulses(tempC, humidity, RATE)
        return ookPulses("weather ${tempC}°C ${humidity ?: "--"}%", freqHz, pulses)
    }

    /** FM jingle: sing a named tune (TxApps.melody) as FM tones, wide enough to land on a broadcast FM receiver. */
    fun jingle(name: String, freqHz: Long): Boolean {
        val tones = TxApps.melody(name)
        if (tones.isEmpty()) { _status.value = "empty tune"; return false }
        val slot = (RATE * 0.11).toInt()   // ~110 ms a slot; a tune spells duration by repeating a note
        return fmTones("jingle $name", freqHz, tones, slot, 75_000.0)
    }

    /** Foxhunt beacon: Morse ID once, then long carrier for direction-finding, repeated. */
    fun foxhunt(ident: String, wpm: Int, tailSeconds: Int, freqHz: Long): Boolean {
        // Compose Morse then a plain carrier hold. Simplification: single transmission.
        return morse("$ident ".repeat(1) + "T".repeat(tailSeconds), wpm, freqHz, false)
    }

    private val MORSE = mapOf(
        'A' to ".-", 'B' to "-...", 'C' to "-.-.", 'D' to "-..", 'E' to ".", 'F' to "..-.", 'G' to "--.", 'H' to "....", 'I' to "..", 'J' to ".---",
        'K' to "-.-", 'L' to ".-..", 'M' to "--", 'N' to "-.", 'O' to "---", 'P' to ".--.", 'Q' to "--.-", 'R' to ".-.", 'S' to "...", 'T' to "-",
        'U' to "..-", 'V' to "...-", 'W' to ".--", 'X' to "-..-", 'Y' to "-.--", 'Z' to "--..", '0' to "-----", '1' to ".----", '2' to "..---",
        '3' to "...--", '4' to "....-", '5' to ".....", '6' to "-....", '7' to "--...", '8' to "---..", '9' to "----.", '.' to ".-.-.-", ',' to "--..--",
        '?' to "..--..", '/' to "-..-.", '=' to "-...-", '-' to "-....-", '@' to ".--.-.", '(' to "-.--.", ')' to "-.--.-", '\'' to ".----.", ':' to "---...", '+' to ".-.-.",
    )
}
