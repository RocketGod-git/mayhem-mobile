package com.rocketgod.mayhem.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Signal Generator waveforms: one engine feeds both the transmitter (at the radio's 2 Msps) and the live preview
 * (at a rate that fits the signal on screen), so what the screen draws is what goes out. Every wave writes unit
 * baseband I/Q around the tuned frequency; the transmitter moves it onto its digital offset.
 * Twin of web/src/dsp/siggen.ts.
 */

/** A knob a wave reads: RATE is a tone, a symbol rate or a repeat rate; DEV is a deviation, a span or a depth. */
data class SigKnob(val label: String, val unit: String, val min: Double, val max: Double, val def: Double)

/** One waveform: its id (the web's WaveId), name, group, blurb, and the knobs it reads. */
data class SigWave(val id: String, val name: String, val group: String, val blurb: String, val rate: SigKnob?, val dev: SigKnob?, val duty: Boolean)

private fun tone(def: Double) = SigKnob("TONE", "Hz", 10.0, 20_000.0, def)
private fun sym(def: Double) = SigKnob("RATE", "baud", 100.0, 100_000.0, def)
private fun dev(def: Double, max: Double = 400_000.0) = SigKnob("DEVIATION", "Hz", 500.0, max, def)

val SIG_WAVES: List<SigWave> = listOf(
    SigWave("cw", "Carrier", "TONES", "a pure unmodulated carrier", null, null, false),
    SigWave("am", "AM tone", "TONES", "amplitude moved by a tone", tone(1000.0), null, false),
    SigWave("fm", "FM tone", "TONES", "frequency moved by a tone", tone(1000.0), dev(5000.0, 100_000.0), false),
    SigWave("sine", "Sine", "SHAPES", "FM by a sine", tone(400.0), dev(25_000.0), false),
    SigWave("square", "Square", "SHAPES", "FM by a square, two tones", tone(400.0), dev(25_000.0), false),
    SigWave("triangle", "Triangle", "SHAPES", "FM by a triangle, a back and forth sweep", tone(400.0), dev(25_000.0), false),
    SigWave("sawtooth", "Sawtooth", "SHAPES", "FM by a ramp, a one way sweep", tone(400.0), dev(25_000.0), false),
    SigWave("ook", "OOK", "DATA", "random on-off keying, like a key fob", sym(3800.0), null, false),
    SigWave("fsk", "2-FSK", "DATA", "random two tone data, narrow", sym(4800.0), dev(2380.0, 100_000.0), false),
    SigWave("fskwide", "2-FSK wide", "DATA", "random two tone data, wide", sym(4800.0), dev(47_600.0, 200_000.0), false),
    SigWave("msk", "MSK", "DATA", "minimum shift keying, the tightest FSK", sym(9600.0), null, false),
    SigWave("gfsk", "GFSK", "DATA", "Gaussian shaped FSK, BT 0.5", sym(9600.0), dev(25_000.0, 200_000.0), false),
    SigWave("brute", "Code walk", "DATA", "12 bit fixed codes counted up, OOK", SigKnob("PULSE", "µs", 100.0, 2000.0, 350.0), null, false),
    SigWave("chirp", "Chirp", "SWEEP · NOISE", "a fast linear sweep across the span", SigKnob("SWEEPS", "/s", 1.0, 20_000.0, 200.0), SigKnob("SPAN", "Hz", 1000.0, 900_000.0, 200_000.0), false),
    SigWave("noise", "White noise", "SWEEP · NOISE", "flat noise across the span", null, SigKnob("SPAN", "Hz", 1000.0, 900_000.0, 100_000.0), false),
    SigWave("gauss", "Gaussian", "SWEEP · NOISE", "smooth bell shaped pulses", SigKnob("PULSES", "/s", 1.0, 50_000.0, 1000.0), null, true),
    SigWave("burst", "Burst", "SWEEP · NOISE", "carrier keyed on and off", SigKnob("BURSTS", "/s", 1.0, 50_000.0, 50.0), null, true),
)
fun sigWaveOf(id: String): SigWave = SIG_WAVES.firstOrNull { it.id == id } ?: SIG_WAVES[0]

data class SigParams(val wave: String, val rate: Double, val dev: Double, val duty: Double)
fun sigDefaultParams(id: String): SigParams {
    val w = sigWaveOf(id)
    return SigParams(id, w.rate?.def ?: 0.0, w.dev?.def ?: 0.0, 0.5)
}

/** The span the preview should show for these settings: wide enough for the whole signal, never wider than 2 MHz. */
fun sigPreviewSpan(p: SigParams): Double {
    val bw: Double = when (p.wave) {
        "cw" -> 2000.0
        "am" -> 2 * p.rate
        "fm", "sine", "square", "triangle", "sawtooth" -> 2 * (p.dev + p.rate)
        "ook" -> 4 * p.rate
        "brute" -> 4e6 / max(1.0, p.rate)   // a pulse of [rate] µs
        "fsk", "fskwide", "gfsk" -> 2 * p.dev + 2 * p.rate
        "msk" -> 1.5 * p.rate
        "chirp", "noise" -> p.dev
        else -> 6 * p.rate / max(0.05, min(1.0, p.duty))
    }
    return min(2_000_000.0, max(8000.0, bw * 2.2))
}

/** A small, fast, repeatable random source (xorshift32), the same on every platform. */
private class SigRand(seed: Int = 0x9e3779b9.toInt()) {
    private var s: Int = if (seed == 0) 1 else seed
    fun u32(): Long { var x = s; x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); s = x; return x.toLong() and 0xffffffffL }
    fun bit(): Boolean = (u32() and 1L) == 1L
    fun uni(): Double = u32() / 4294967296.0
    fun gauss(): Double { val u = max(1e-12, uni()); val v = uni(); return sqrt(-2 * ln(u)) * cos(2 * PI * v) }
}

private const val TAU = 2 * PI

/**
 * One running waveform. set() takes new settings without a click: the phase carries on. The transmitter's thread
 * fills while the screen sets, so the two take turns.
 */
class SigGen(p: SigParams, private val fs: Double) {
    @Volatile private var p: SigParams = p
    private var ph = 0.0          // carrier phase
    private var mph = 0.0         // modulation phase, 0..1
    private var symLeft = 0.0     // samples left in this symbol
    private var bit = 1           // the current data level, +1 or -1 (0 for OOK off)
    private var gfLast = 0.0      // the Gaussian filter's output
    private val nI = DoubleArray(4); private val nQ = DoubleArray(4); private var nPw = 1e-4
    private var code = 0; private var pulse = IntArray(0); private var pIdx = 0
    private val rnd = SigRand()
    private var ramp = 0.0

    val params: SigParams get() = p
    @Synchronized fun set(np: SigParams) { if (np.wave != p.wave) { pulse = IntArray(0); pIdx = 0; symLeft = 0.0 }; p = np }

    /** Write n unit-amplitude baseband samples. */
    @Synchronized fun fill(re: FloatArray, im: FloatArray, n: Int) {
        val p = this.p; val fs = this.fs
        for (i in 0 until n) {
            var a = 1.0; var f = 0.0
            when (p.wave) {
                "cw" -> {}
                "am" -> { mph = (mph + p.rate / fs) % 1; a = 0.5 + 0.5 * sin(TAU * mph) }
                "fm", "sine" -> { mph = (mph + p.rate / fs) % 1; f = p.dev * sin(TAU * mph) }
                "square" -> { mph = (mph + p.rate / fs) % 1; f = if (mph < 0.5) p.dev else -p.dev }
                "triangle" -> { mph = (mph + p.rate / fs) % 1; f = p.dev * (if (mph < 0.5) 4 * mph - 1 else 3 - 4 * mph) }
                "sawtooth" -> { mph = (mph + p.rate / fs) % 1; f = p.dev * (2 * mph - 1) }
                "chirp" -> { mph = (mph + p.rate / fs) % 1; f = (p.dev / 2) * (2 * mph - 1) }
                "ook" -> {
                    if (symLeft <= 0) { symLeft += fs / p.rate; bit = if (rnd.bit()) 1 else 0 }
                    symLeft--
                    val r = 1 / max(1.0, fs / p.rate * 0.08)   // a short edge ramp keeps the splatter down
                    ramp += if (bit != 0) r else -r; ramp = min(1.0, max(0.0, ramp)); a = ramp
                }
                "fsk", "fskwide", "msk" -> {
                    if (symLeft <= 0) { symLeft += fs / p.rate; bit = if (rnd.bit()) 1 else -1 }
                    symLeft--
                    f = bit * (if (p.wave == "msk") p.rate / 4 else p.dev)
                }
                "gfsk" -> {
                    if (symLeft <= 0) { symLeft += fs / p.rate; bit = if (rnd.bit()) 1 else -1 }
                    symLeft--
                    // a one-pole stand-in for the BT 0.5 Gaussian: about 0.3 of a symbol to settle
                    val k = 1 - exp(-1 / max(1.0, 0.3 * fs / p.rate))
                    gfLast += k * (bit - gfLast); f = p.dev * gfLast
                }
                "brute" -> {
                    if (pIdx >= pulse.size) nextCode()
                    val lvl = pulse[pIdx]
                    if (symLeft <= 0) symLeft = abs(lvl) * p.rate * 1e-6 * fs
                    a = if (lvl > 0) 1.0 else 0.0
                    if (--symLeft <= 0) pIdx++
                }
                "noise" -> {
                    // four one-pole stages per rail (-3 dB at half the span, a steep shoulder past it), held at a steady level
                    val k = 1 - exp(-TAU * (p.dev / 2) / 0.435 / fs)
                    var x = rnd.gauss(); var y = rnd.gauss()
                    for (s in 0 until 4) { nI[s] += k * (x - nI[s]); nQ[s] += k * (y - nQ[s]); x = nI[s]; y = nQ[s] }
                    nPw += 1e-3 * (x * x + y * y - nPw)
                    val g = 0.45 / sqrt(max(1e-12, nPw))
                    x *= g; y *= g
                    val m = hypot(x, y); if (m > 1) { x /= m; y /= m }
                    re[i] = x.toFloat(); im[i] = y.toFloat()
                    continue
                }
                "gauss" -> {
                    mph = (mph + p.rate / fs) % 1
                    val w = max(0.02, p.duty) / 4; val d = (mph - 0.5) / w
                    a = exp(-0.5 * d * d)
                }
                "burst" -> {
                    mph = (mph + p.rate / fs) % 1
                    val r = 1 / max(1.0, fs * 2e-5)
                    ramp += if (mph < p.duty) r else -r; ramp = min(1.0, max(0.0, ramp)); a = ramp
                }
            }
            ph += TAU * f / fs; if (ph > PI) ph -= TAU else if (ph < -PI) ph += TAU
            re[i] = (a * cos(ph)).toFloat(); im[i] = (a * sin(ph)).toFloat()
        }
    }

    /** The next 12 bit code as Princeton pulses (in units of the pulse width; negative = off), with its sync gap. */
    private fun nextCode() {
        val c = code; code = (code + 1) and 0xfff
        val out = ArrayList<Int>(26)
        for (b in 11 downTo 0) { if ((c shr b) and 1 != 0) { out.add(3); out.add(-1) } else { out.add(1); out.add(-3) } }
        out.add(1); out.add(-31)
        pulse = out.toIntArray(); pIdx = 0; symLeft = 0.0
    }
}

/** The transmit rate the generator is built at (Tx.RATE). */
const val SIG_TX_FS = 2_000_000.0

/**
 * The Signal Generator app's state, kept across the screen coming and going: the settings (saved, as the web keeps
 * them under mayhem.siggen), the generator on the air (its settings move while it plays), and when and where it was
 * keyed. The screen is ui/SigGenScreen.kt. Twin of the state half of web/src/siggen-ui.ts.
 */
object SigGenApp {
    private val _params = MutableStateFlow(sigDefaultParams("fm"))
    val params: StateFlow<SigParams> = _params.asStateFlow()
    private val _txGen = MutableStateFlow<SigGen?>(null)
    /** The generator the radio is playing, or null when nothing of ours is on the air. */
    val txGen: StateFlow<SigGen?> = _txGen.asStateFlow()
    /** When it was keyed (elapsed real time, ms) and the frequency it went out on. */
    @Volatile var keyedAt = 0L; private set
    @Volatile var keyedHz = 0L; private set
    private var prefs: SharedPreferences? = null

    fun load(ctx: Context) {
        if (prefs != null) return
        val sp = ctx.applicationContext.getSharedPreferences("mayhem", Context.MODE_PRIVATE)
        prefs = sp
        runCatching {
            val s = JSONObject(sp.getString(KEY, null) ?: return)
            val wave = s.optString("wave")
            if (SIG_WAVES.any { it.id == wave }) {
                val d = sigDefaultParams(wave)
                _params.value = SigParams(wave, s.optDouble("rate", d.rate), s.optDouble("dev", d.dev), s.optDouble("duty", d.duty))
            }
        }
    }

    private fun save() {
        val p = _params.value
        runCatching { prefs?.edit()?.putString(KEY, JSONObject().put("wave", p.wave).put("rate", p.rate).put("dev", p.dev).put("duty", p.duty).toString())?.apply() }
    }

    /** New settings: saved, and handed to the generator on the air without a click. */
    fun apply(p: SigParams) {
        _params.value = p
        save()
        _txGen.value?.set(p)
    }

    /** Another wave. A knob that means the same thing carries over (a tone stays a tone, a deviation a deviation). */
    fun pick(id: String) {
        val keep = _params.value
        var p = sigDefaultParams(id)
        val w = sigWaveOf(id); val was = sigWaveOf(keep.wave)
        if (w.rate != null && was.rate != null && w.rate.label == was.rate.label && w.rate.unit == was.rate.unit) p = p.copy(rate = keep.rate.coerceIn(w.rate.min, w.rate.max))
        if (w.dev != null && was.dev != null && w.dev.label == was.dev.label) p = p.copy(dev = keep.dev.coerceIn(w.dev.min, w.dev.max))
        if (w.duty) p = p.copy(duty = keep.duty)
        apply(p)
    }

    /** KEY: start the wave on [freqHz], or STOP whatever is on the air. */
    fun toggle(freqHz: Long) {
        if (Tx.active.value) { Tx.stop(); _txGen.value = null; return }
        val p = _params.value
        val gen = SigGen(p, SIG_TX_FS)
        val w = sigWaveOf(p.wave)
        if (Tx.waveform("${w.name} ${String.format(Locale.US, "%.4f", freqHz / 1e6)} MHz", freqHz, gen)) {
            _txGen.value = gen; keyedAt = android.os.SystemClock.elapsedRealtime(); keyedHz = freqHz
        }
    }

    /** The dial moved while keyed: the transmission follows it. */
    fun follow(freqHz: Long) {
        if (_txGen.value == null || !Tx.active.value || freqHz == keyedHz) return
        keyedHz = freqHz
        Tx.retuneWaveform(freqHz)
    }

    /** The radio stopped on its own (an error, the radio gone): nothing of ours is on the air now. */
    fun ended() { _txGen.value = null }

    /** Leaving the app never leaves a carrier on. */
    fun leave() { if (_txGen.value != null) Tx.stop(); _txGen.value = null }

    private const val KEY = "siggen"
}
