package com.rocketgod.mayhem.core.liveeye

import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.analyzer.Mod
import com.rocketgod.mayhem.core.analyzer.Overrides
import com.rocketgod.mayhem.core.analyzer.analyze
import com.rocketgod.mayhem.core.analyzer.Analysis
import com.rocketgod.mayhem.core.analyzer.FM_SCALE
import com.rocketgod.mayhem.core.analyzer.Coding
import com.rocketgod.mayhem.core.analyzer.HALF_BIT_CODINGS
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.pow
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Live Eye: a continuous eye diagram of the tuned signal, with its I/Q beside it.
 *
 * The Analyzer draws an eye from one captured burst after the fact. This one runs on the stream: the channel's I/Q
 * (about 250 kHz, unrounded) goes into a history ring, is narrowed to the signal (see 1), and its envelope and
 * discriminator (the same two streams the Analyzer reads, made the way the Baseband makes them) go into rings
 * beside it. From there:
 *
 *  1. Narrow. A busy band (pagers 25 kHz apart) puts the neighbors inside 250 kHz, and the demodulator then reads
 *     them too. So each search first measures the channel's spectrum over the window it reads: the strongest signal
 *     near the tuned frequency, how far it spreads above the noise (gaps of a few kHz inside it bridged, an FSK's two
 *     tones either side of the dial joined), and a second filter (a mix to its middle and an 8th order Butterworth
 *     low-pass a little wider than it) narrows the channel to it. The window is filtered again at once, so the
 *     reading that follows is of the narrowed signal. While a lock holds the channel stays as it is.
 *  2. Acquire. Every quarter second the last 0.4 s are read by the Analyzer's own demodulator ([analyze]): which
 *     modulation it is (OOK and ASK read the envelope, FSK and 4FSK the discriminator), the two (or four) levels,
 *     where to slice, and the symbol length fitted over every run. A reading is taken only when its runs agree on
 *     one symbol length ([frameFit]), a symbol spans a few samples, the rate fits through the narrowed channel, and
 *     a very fast one reads the same twice. A live stream has no quiet look-back before the signal, so the noise
 *     level is measured here (see [LiveEye.noiseOf]) and handed to the demodulator.
 *  3. Track. A clock runs at the fitted symbol length and every edge of the sliced line pulls it: the edge's time
 *     (interpolated between the two samples either side of the cut) against the nearest symbol boundary is the timing
 *     error, which moves the phase (proportional) and the period (integral, held within 3% of the fit; a rate set by
 *     hand holds its period and only the phase moves). The clock starts at the front of the window just read and
 *     runs over it at once, so a burst that ended before the reading landed is still drawn.
 *  4. Fold. At every boundary the two symbols around it (from half a symbol before to a symbol and a half after,
 *     resampled to the clock so a trace lines up to a fraction of a sample) are kept, newest last, for the screen to
 *     draw with the older ones fading. The I/Q samples on the carrier, and the one at each symbol's middle, are
 *     kept the same way, as floats.
 *
 * LOCKED is a clock whose edges land on it (on average within 15% of a symbol, kept until 20%); HOLDING is a lock
 * whose signal has paused (between bursts), kept for 5 s, and only after it was LOCKED; SEARCHING is everything else,
 * with the measured reason. While locked the acquisition keeps reading: the same signal at the same rate or twice or half it
 * (a pager's 2FSK sync, then its 4FSK data) is taken at once and the clock keeps its phase. A lock is let go for a
 * different signal only when its edges stop landing: what came since is then read straight away rather than at the
 * next check (a clock that never settled also gives way to a different reading heard twice in a row). A 2-level FSK
 * lock whose symbol middles land on four evenly spaced tones (a pager's 4-level data read as two) takes the four.
 *
 * Twin of web/src/dsp/liveeye/engine.ts and the Apple Sources/MayhemCore/LiveEye/LiveEye.swift.
 */

enum class EyeDemod { AUTO, OOK, ASK, FSK }
val EYE_DEMODS: List<EyeDemod> = EyeDemod.entries
enum class EyeState { SEARCHING, LOCKED, HOLDING }

/** The channel rate the eye is read at: the Analyzer's channel rate, wide enough for the ISM band's data signals. */
const val EYE_RATE = 250_000
/** Points across one trace (two symbols). */
const val EYE_POINTS = 96
/** Traces kept for the persistence display. */
const val EYE_TRACES = 256
/** I/Q samples kept for the scatter, and symbol-center samples. */
const val EYE_IQ = 2048
const val EYE_SYMS = 512

/** History, samples (about half a second at 250 kHz): an acquisition window and the longest trace fit in it. */
private const val HIST = 1 shl 17
private const val MASK = HIST - 1L
/** The window each acquisition reads, seconds. */
private const val ACQ_S = 0.4
/** How often to acquire while searching, and to check the lock while locked, seconds. */
private const val ACQ_EVERY_S = 0.25
private const val CHECK_EVERY_S = 0.5
/** Edges off the clock this long (seconds) are read again at once, from where they went off. */
private const val RELOOK_S = 0.1
/** A lock whose signal has paused is kept this long, seconds. */
private const val HOLD_S = 5.0
/**
 * The symbol must span this many samples or more (fewer leaves the clock and the fit guessing), and fit a trace in
 * the ring. Under [TWICE_U] samples a reading must come out the same twice in a row before it is taken.
 */
private const val MIN_U = 5.0
private const val TWICE_U = 10.0
private const val MAX_U = 8000.0
/** A reading is taken when this many whole-symbol runs agree on one length within this spread (percent). */
private const val FIT_MIN_RUNS = 12
private const val FIT_MAX_PCT = 15.0
/** The clock's period may move this far from the fitted symbol. */
private const val PULL = 0.03
/** Loop gains: phase (pull-in for the first edges, then tracking) and period. */
private const val KP_ACQ = 0.5
private const val KP = 0.15
private const val KI = 0.01
private const val PULL_IN_EDGES = 16
/** Average edge error (share of a symbol) to call it locked, and to let a lock go. */
private const val LOCK_ERR = 0.15
private const val LOSE_ERR = 0.28
/** Once LOCKED, it reads LOCKED until the average edge error passes this. */
private const val KEEP_ERR = 0.2
/** A level held this share of a symbol has settled (the edge into it is then timed). */
private const val SETTLE = 0.4
/** Edges before a lock can be called. */
private const val LOCK_EDGES = 8
/** A different reading heard this many checks in a row re-locks. */
private const val CHANGE_CHECKS = 2
/** Same symbol within this share. */
private const val SAME_U = 0.06
/** Carrier threshold over the noise (10 dB), as the Analyzer's carrier detector rises. */
private const val ON_K = 3.2
/** The channel's spectrum: FFT size (about 1 kHz a bin at 250 kHz). */
private const val SPEC_FFT = 256
/**
 * The Baseband envelope of complex noise with E|z|^2 = 1 (int8 units) sits at about this level: the envelope is 128
 * times the magnitude, smoothed toward its mean, and the mean magnitude of complex Gaussian noise is sqrt(pi)/2 of
 * its RMS. Checked in the live-eye test against the envelope of real generated noise.
 */
private val NOISE_K = 128 * sqrt(PI) / 2
/**
 * Narrowing: a signal is looked for this far either side of the dial (Hz), must stand this far over the noise in
 * the spectrum (power ratio, 10 dB) at its peak, and spreads while it stays this far over (6 dB), across gaps up to
 * [NARROW_GAP] Hz. The filter's edge sits this share of its width (at least [NARROW_PAD] Hz) outside it, never
 * closer than [NARROW_MIN] Hz to its middle; a signal reaching past [NARROW_MAX] of the channel rate is left wide.
 */
private const val NARROW_SEARCH = 15_000.0
private const val NARROW_PEAK = 10.0
private const val NARROW_OVER = 4.0
private const val NARROW_GAP = 3_000.0
private const val NARROW_PAD_K = 0.15
private const val NARROW_PAD = 2_000.0
private const val NARROW_MIN = 4_000.0
private const val NARROW_MAX = 0.3
/** Narrowed, a shift between tones this large (Hz) reads as FSK (the Analyzer's own least is about 4.6 kHz). */
private const val NARROW_FSK_HZ = 1500.0
/** When nothing is read, the strongest signal alone is tried: this far (dB) under its peak counts as no carrier. */
private const val DOMINANT_DB = 8.0
/** Butterworth sections (two poles each). */
private const val BW_SECTIONS = 4
/** A symbol rate more than this many times the narrowed channel's width does not fit through it. */
private const val RATE_PER_BW = 1.5
/** One-pole smoothing of the envelope and the discriminator, as the Baseband's (see r433/Front.kt). */
private const val ENV_A1 = 0.85408
private const val ENV_B0 = 0.07296
private const val FM_A1 = 0.50953
private const val FM_B0 = 0.24524
/** Symbol middles kept to count an FSK lock's levels, and how many before they are counted (see [fourAtMiddles]). */
private const val MIDS = 256
private const val MIDS_MIN = 96
/** The levels are counted again every this many middles. */
private const val MIDS_EVERY = 32

/** The demodulation and symbol rate, by hand or fitted. */
data class EyeSettings(
    val demod: EyeDemod = EyeDemod.AUTO,
    /** Symbols a second, 0 to fit it. */
    val symRate: Double = 0.0,
)

/** What a lock reads: the stream, its levels and cuts, and the clock it started from. */
private class Lock(
    val mod: String, val fm: Boolean, val u: Double,
    val levels: DoubleArray, val cuts: DoubleArray, val lo: Double, val hi: Double,
    val coding: String, val shiftHz: Double, val why: String,
    /** Envelope level the carrier is up at (FSK edges count only there). */
    val onLevel: Double,
    val snrDb: Double,
    /** Where the signal starts in the window read (absolute sample): the clock starts there. */
    val from: Long,
    /**
     * Bits each symbol carries after the coding: 1 for 2-level NRZ, 2 for four levels, a half for Manchester and its
     * kin, a pulse code's measured share. Bits a second are this times the clock's symbols a second, nothing else.
     */
    val bits: Double,
) {
    fun withU(u: Double) = Lock(mod, fm, u, levels, cuts, lo, hi, coding, shiftHz, why, onLevel, snrDb, from, bits)
}

/** One frame for the screen. */
class EyeSnap(
    val state: EyeState,
    /** Why it reads this way, or why there is no lock. */
    val why: String,
    val mod: String, val coding: String,
    /** Symbols a second (the clock now), bits a second after the coding, the FSK shift. */
    val symRate: Double, val baud: Double, val shiftHz: Double,
    /** RMS of the edges' distance from the clock, percent of a symbol. */
    val jitterPct: Double,
    val snrDb: Double,
    /** The levels and cuts, on the traces' scale (the lowest level 0, the highest 1). */
    val levels: DoubleArray, val cuts: DoubleArray,
    /** Traces, oldest first: [count] of them, [points] values each. */
    val points: Int, val count: Int, val traces: FloatArray,
    /** I/Q on the carrier, oldest first, as pairs scaled to the largest (-1..1); and each symbol's middle the same way. */
    val iqCount: Int, val iq: FloatArray,
    val symCount: Int, val sym: FloatArray,
    val rate: Double,
    /** Whether the settings were picked by hand, and whether the rate was (its period then held, only the phase tracked). */
    val manual: Boolean, val manualRate: Boolean = false,
    /** How wide the channel read is, Hz, once narrowed to the signal (0: the whole channel). */
    val chanHz: Double = 0.0,
) {
    /** The same frame with nothing drawn (CLEAR, before the next frame arrives). */
    fun cleared() = EyeSnap(state, why, mod, coding, symRate, baud, shiftHz, jitterPct, snrDb, levels, cuts, points, 0, traces, 0, iq, 0, sym, rate, manual, manualRate, chanHz)
}

private class Acq(val lock: Lock?, val why: String)

/** The channel narrowed to: its middle from the dial and its filter's edge from the middle, Hz (half 0: not narrowed). */
private class Chan(val fo: Double, val half: Double)

/**
 * The Analyzer's account of a reading, in the terms of the demodulation in use: with one held by hand that AUTO would
 * not have picked, the account AUTO gives for that one (an FSK held reads as two tones, never as a carrier keyed on
 * and off).
 */
fun whyOf(a: Analysis, held: Boolean): String {
    if (!held || a.mod == a.modAuto || a.runs.isEmpty()) return a.why
    if (a.mod == Mod.FSK) return String.format(Locale.US, "two tones %.1f kHz apart", a.shiftHz / 1e3)
    if (a.mod == Mod.ASK) return "two levels, the lower ${Math.round(a.lo / (if (a.hi != 0.0) a.hi else 1.0) * 100)}% of the upper"
    var off = 0L; var all = 0L
    for (r in a.runs) { all += r.n; if (!r.hi) off += r.n }
    return "carrier keyed on and off (${Math.round(off.toDouble() / max(1L, all) * 100)}% off)"
}

/** "1 whole symbol", "12 whole symbols". */
fun symbolsWord(n: Int): String = "$n whole symbol${if (n == 1) "" else "s"}"

/**
 * Four levels in the symbol middles of a 2-level lock: four-means from the 12.5/37.5/62.5/87.5 percentiles, each
 * holding 8% of the middles or more, evenly spaced (each gap 0.8 to 1.25 times the mean gap: a pager's sync read at
 * its data's middles lands unevenly) and every gap 3 times the widest cluster's spread or more. Two levels split in
 * four fail the spacing (two close pairs), as do a Gaussian 2-level signal's short peaks. The four levels, low to
 * high, or null.
 */
fun fourAtMiddles(v: DoubleArray): DoubleArray? {
    val n = v.size
    if (n < MIDS_MIN) return null
    val s = v.copyOf().also { it.sort() }
    var c = doubleArrayOf(0.125, 0.375, 0.625, 0.875).map { s[floor(n * it).toInt()] }.toDoubleArray()
    fun near(x: Double): Int { var k = 0; for (j in 1 until 4) if (abs(x - c[j]) < abs(x - c[k])) k = j; return k }
    for (iter in 0 until 16) {
        val sum = DoubleArray(4); val cnt = IntArray(4)
        for (x in s) { val k = near(x); sum[k] += x; cnt[k]++ }
        val c2 = DoubleArray(4) { k -> if (cnt[k] > 0) sum[k] / cnt[k] else c[k] }
        if (c2.contentEquals(c)) break
        c = c2
    }
    c.sort()
    val cnt = IntArray(4); val ss = DoubleArray(4)
    for (x in s) { val k = near(x); cnt[k]++; ss[k] += (x - c[k]) * (x - c[k]) }
    if (cnt.any { it < n * 0.08 }) return null
    var sd = 0.0
    for (k in 0 until 4) sd = max(sd, sqrt(ss[k] / cnt[k]))
    val mg = (c[3] - c[0]) / 3
    for (g in doubleArrayOf(c[1] - c[0], c[2] - c[1], c[3] - c[2])) if (g < 0.8 * mg || g > 1.25 * mg || g < 3 * sd) return null
    return c
}

/** A frame fit: the symbol the runs inside the frames imply (us), how much they disagree (percent), and how many. */
class FrameFit(val symUs: Double, val errPct: Double, val runs: Int)

/**
 * How well the symbol length fits the frames the demodulator read: the symbol each run inside a frame implies (its
 * length over its whole number of symbols, the frame's first and last runs and rests over 16 symbols left out) and
 * how much those disagree, as a share of the symbol; their mean is the symbol the clock runs at (a preamble's long
 * runs can steer the demodulator's own estimate a few percent off). The runs between frames are left out: noise, or
 * another transmitter's image, slices there into pieces that fit nothing.
 */
fun frameFit(a: Analysis, rate: Double): FrameFit {
    val usPer = 1e6 / rate; val u = a.symUs
    if (u == 0.0 || u.isNaN()) return FrameFit(0.0, 0.0, 0)
    val est = ArrayList<Double>()
    for (f in a.frames) {
        // the frame's runs, in order: the first and the last (cut by the frame's edges) are not counted
        val inside = ArrayList<Int>()
        var p = a.from
        for (r in a.runs) { if (p >= f.start && p + r.n <= f.end) inside.add(r.n); p += r.n }
        for (k in 1 until inside.size - 1) { val n = inside[k]; val m = Math.round(n * usPer / u).toInt(); if (m in 1..16) est.add(n * usPer / m) }
    }
    if (est.isEmpty()) return FrameFit(u, 0.0, 0)
    val m = est.sum() / est.size
    var ss = 0.0; for (x in est) ss += (x - m) * (x - m)
    return FrameFit(m, sqrt(ss / est.size) / m * 100, est.size)
}

class LiveEye(val rate: Double) {
    /** The channel as it came, I/Q pairs. */
    private val wide = FloatArray(2 * HIST)
    /** The channel narrowed: envelope, discriminator and I/Q. */
    private val env = ShortArray(HIST)
    private val fm = ShortArray(HIST)
    private val iq = FloatArray(2 * HIST)
    /** Samples pushed so far: the next sample's absolute index. */
    private var t = 0L
    /** The first sample an acquisition may read (the last restart, or where the last lock's edges went off). */
    private var from = 0L
    private var settings = EyeSettings()
    private var lock: Lock? = null
    private var why = "listening"
    /** The noise level the last acquisition measured, envelope units (0 before the first). */
    private var noise = 0.0
    private var nextAcq = 0L
    private var change = 0
    /** A very fast reading waiting to be heard again. */
    private var twice: Lock? = null
    private var holdFrom = -1L
    /** Whether this lock has been LOCKED (HOLDING needs it), where its edges went off, and whether that was read again. */
    private var wasLocked = false
    private var badFrom = -1L
    private var relooked = false
    /** The clock running over the window just read (no reading inside it). */
    private var replaying = false
    // the clock
    private var T = 0.0; private var tb = 0.0; private var lastB = Double.NEGATIVE_INFINITY
    private var edges = 0; private var errAvg = 0.5; private var lastEdge = Double.NEGATIVE_INFINITY
    /** The sliced line: the region now, the last settled one, and the one it moved to (when, and with the carrier up). */
    private var region = 0; private var settled = 0; private var cand = 0; private var candAt = 0L; private var candOn = false
    private val jit = FloatArray(64); private var jitN = 0
    /** Boundaries waiting for the samples after them. */
    private val pend = ArrayDeque<Double>(); private val pendT = ArrayDeque<Double>()
    // persistence (each trace's start kept, so the ones past a burst's last edge can go when it pauses)
    private val traces = FloatArray(EYE_TRACES * EYE_POINTS); private var tN = 0; private var tHead = 0
    private val traceAt = DoubleArray(EYE_TRACES)
    private val iqRing = FloatArray(2 * EYE_IQ); private var iqN = 0; private var iqHead = 0; private var iqSkip = 0
    private val symRing = FloatArray(2 * EYE_SYMS); private var symN = 0; private var symHead = 0
    /** An FSK lock's symbol middles on the discriminator, for counting its levels. */
    private val mids = DoubleArray(MIDS); private var midN = 0; private var midHead = 0
    /** Middles kept since they were last counted, and whether a count is due (made between samples, not inside a fold). */
    private var midSince = 0; private var midDue = false
    // the narrowing filter: the mix to the signal's middle, the sections' coefficients and memory (I and Q), and the
    // envelope's and discriminator's smoothing as the Baseband carries them
    private var chan = Chan(0.0, 0.0)
    private var mr = 1.0; private var mi = 0.0; private var dr = 1.0; private var di = 0.0
    private val coef = DoubleArray(5 * BW_SECTIONS)
    private val zi = DoubleArray(2 * BW_SECTIONS); private val zq = DoubleArray(2 * BW_SECTIONS)
    private var envX = 0.0; private var envY = 0.0; private var xr = 0.0; private var xi = 0.0; private var xf = 0.0; private var yf = 0.0
    // acquisition scratch
    private val aEnv: ShortArray
    private val aFm: ShortArray

    init {
        val n = min(HIST, Math.round(ACQ_S * rate).toInt())
        aEnv = ShortArray(n); aFm = ShortArray(n)
    }

    /** Demodulation and symbol rate, by hand or fitted: either change starts the search again. */
    fun set(s: EyeSettings) {
        if (s == settings) return
        settings = s
        restart("listening")
    }

    val current: EyeSettings get() = settings

    /** Drop the lock and everything drawn: the signal changed under it (a retune). The channel opens up again. */
    fun restart(why: String = "listening") {
        // what came before belongs to the last signal (or the last settings): the next reading starts from here
        from = t
        lock = null; this.why = why; change = 0; twice = null; holdFrom = -1
        nextAcq = t + Math.round(0.1 * rate)
        setChan(Chan(0.0, 0.0))
        clear()
    }

    /** Forget the traces and points drawn so far. */
    fun clear() { tN = 0; tHead = 0; iqN = 0; iqHead = 0; symN = 0; symHead = 0; midN = 0; midHead = 0; midSince = 0; midDue = false; pend.clear(); pendT.clear() }

    /** New samples: the channel's I/Q as pairs, unrounded (int8 units), [n] of them. */
    fun push(iq: FloatArray, n: Int) {
        for (k in 0 until n) {
            val i = t; val p = (i and MASK).toInt()
            wide[2 * p] = iq[2 * k]; wide[2 * p + 1] = iq[2 * k + 1]
            narrow(i)
            t++
            if (lock != null) step(i)
            else scatter(i)
            if (i >= nextAcq) check(i)
        }
    }

    // ---- the narrowing filter --------------------------------------------------------------------------------------

    /** Set the channel: the mix, and the Butterworth sections (low-pass biquads at the Butterworth Qs). */
    private fun setChan(c: Chan) {
        chan = c
        val w = -2 * PI * c.fo / rate
        dr = cos(w); di = sin(w); mr = 1.0; mi = 0.0
        if (c.half > 0) {
            val w0 = 2 * PI * c.half / rate; val cw = cos(w0); val sw = sin(w0)
            for (s in 0 until BW_SECTIONS) {
                val q = 1 / (2 * sin(PI * (2 * s + 1) / (4 * BW_SECTIONS)))
                val al = sw / (2 * q); val a0 = 1 + al
                coef[5 * s] = (1 - cw) / 2 / a0; coef[5 * s + 1] = (1 - cw) / a0; coef[5 * s + 2] = (1 - cw) / 2 / a0
                coef[5 * s + 3] = -2 * cw / a0; coef[5 * s + 4] = (1 - al) / a0
            }
        }
        zi.fill(0.0); zq.fill(0.0)
    }

    /** Sample [i] of the wide ring through the channel filter, into the narrowed rings. */
    private fun narrow(i: Long) {
        val p = (i and MASK).toInt()
        var x = wide[2 * p].toDouble(); var y = wide[2 * p + 1].toDouble()
        val c = chan
        if (c.fo != 0.0) {
            val r = x * mr - y * mi; val q = x * mi + y * mr
            x = r; y = q
            val nr = mr * dr - mi * di; mi = mr * di + mi * dr; mr = nr
            // held to unit length, so rounding never lets the phasor grow or shrink over a long run
            if ((i and 1023L) == 0L) { val m = hypot(mr, mi).let { if (it != 0.0) it else 1.0 }; mr /= m; mi /= m }
        }
        if (c.half > 0) {
            for (s in 0 until BW_SECTIONS) {
                val b0 = coef[5 * s]; val b1 = coef[5 * s + 1]; val b2 = coef[5 * s + 2]; val a1 = coef[5 * s + 3]; val a2 = coef[5 * s + 4]
                val oi = b0 * x + zi[2 * s]; zi[2 * s] = b1 * x - a1 * oi + zi[2 * s + 1]; zi[2 * s + 1] = b2 * x - a2 * oi; x = oi
                val oq = b0 * y + zq[2 * s]; zq[2 * s] = b1 * y - a1 * oq + zq[2 * s + 1]; zq[2 * s + 1] = b2 * y - a2 * oq; y = oq
            }
        }
        iq[2 * p] = x.toFloat(); iq[2 * p + 1] = y.toFloat()
        // the envelope and the discriminator, made as the Baseband makes them
        val ax = abs(x); val ay = abs(y)
        val mag = if (ax > ay) 122 * ax + 51 * ay else 122 * ay + 51 * ax
        envY = ENV_A1 * envY + ENV_B0 * (mag + envX); envX = mag
        env[p] = (if (envY > 32767) 32767.0 else envY).toInt().toShort()
        val pr = x * xr + y * xi; val pi = y * xr - x * xi
        val x0f = atan2(pi, pr) * FM_SCALE
        yf = FM_A1 * yf + FM_B0 * (x0f + xf); xf = x0f
        xr = x; xi = y
        fm[p] = (if (yf > 32767) 32767.0 else if (yf < -32768) -32768.0 else yf).toInt().toShort()
    }

    // ---- acquisition ---------------------------------------------------------------------------------------------

    private class Spectrum(val pw: Double, val chan: Chan?)

    /**
     * The channel's spectrum over the last [n] samples of the wide ring: the noise floor (noise power a sample) and the
     * signal near the dial, when one stands out (see NARROW_*; half 0 when it is too wide to narrow).
     */
    private fun spectrum(n: Int): Spectrum {
        val N = SPEC_FFT
        val w = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / (N - 1))).toFloat() }
        val re = FloatArray(N); val im = FloatArray(N)
        var ww = 0.0; for (k in 0 until N) ww += (w[k] * w[k]).toDouble()
        val frames = n / N
        if (frames < 2) return Spectrum(Double.POSITIVE_INFINITY, null)
        val pf = FloatArray(frames * N); val tot = DoubleArray(frames); val s0 = t - n
        for (f in 0 until frames) {
            for (k in 0 until N) { val p = ((s0 + f * N + k) and MASK).toInt(); re[k] = wide[2 * p] * w[k]; im[k] = wide[2 * p + 1] * w[k] }
            Dsp.fft(re, im)
            var s = 0.0
            for (k in 0 until N) { val v = re[k] * re[k] + im[k] * im[k]; pf[f * N + k] = v; s += v }
            tot[f] = s
        }
        // every frame for the floor; the louder half for the signal (a burst fills only part of the window)
        val med = tot.copyOf().also { it.sort() }[frames shr 1]
        val all = DoubleArray(N); val on = DoubleArray(N)
        var nOn = 0
        for (f in 0 until frames) {
            val loud = tot[f] >= med
            if (loud) nOn++
            for (k in 0 until N) { all[k] += pf[f * N + k].toDouble(); if (loud) on[k] += pf[f * N + k].toDouble() }
        }
        // the bin at the center holds any DC left by the radio: its neighbors stand in for it
        all[0] = (all[1] + all[N - 1]) / 2; on[0] = (on[1] + on[N - 1]) / 2
        val floorP = all.copyOf().also { it.sort() }[N shr 1] / frames
        val pw = floorP / ww
        // in frequency order (the dial at N/2), smoothed over three bins, over the floor
        val mid = N / 2
        fun at(j: Int) = on[(j + mid + 2 * N) % N] / max(1, nOn)
        val sp = DoubleArray(N) { j -> (at(j - 1) + at(j) + at(j + 1)) / 3 / max(floorP, 1e-12) }
        val hz = rate / N
        val gap = max(1, Math.round(NARROW_GAP / hz).toInt())
        /** The strongest bin from [lo] to [hi] if it stands out, spread over the bins near it over the noise: [a, b, peak]. */
        fun region(lo: Int, hi: Int): DoubleArray? {
            var best = -1
            for (j in max(1, lo)..min(N - 2, hi)) if (best < 0 || sp[j] > sp[best]) best = j
            if (best < 0 || sp[best] < NARROW_PEAK) return null
            var a = best; var b = best
            run { var j = best - 1; var g = 0; while (j >= 1 && g <= gap) { if (sp[j] >= NARROW_OVER) { a = j; g = 0 } else g++; j-- } }
            run { var j = best + 1; var g = 0; while (j <= N - 2 && g <= gap) { if (sp[j] >= NARROW_OVER) { b = j; g = 0 } else g++; j++ } }
            return doubleArrayOf(a.toDouble(), b.toDouble(), sp[best])
        }
        val reach = Math.round(NARROW_SEARCH / hz).toInt()
        var r = region(mid - reach, mid + reach) ?: return Spectrum(pw, null)
        // an FSK's two tones either side of the dial: the other one, if it is within 10 dB, joins it
        if (r[0] > mid || r[1] < mid) {
            val o = region(2 * mid - r[1].toInt(), 2 * mid - r[0].toInt())
            if (o != null && o[2] * 10 >= r[2]) r = doubleArrayOf(min(r[0], o[0]), max(r[1], o[1]), r[2])
        }
        val width = (r[1] - r[0] + 1) * hz
        val fo = ((r[0] + r[1]) / 2 - mid) * hz
        val half = max(NARROW_MIN, width / 2 + max(NARROW_PAD, NARROW_PAD_K * width))
        if (half + abs(fo) > NARROW_MAX * rate) return Spectrum(pw, Chan(0.0, 0.0))
        return Spectrum(pw, Chan(fo, half))
    }

    /**
     * The noise level in envelope units over the last [n] samples: the lower of the spectrum's floor ([pw], as much of
     * it as the narrowed channel lets through) and the quietest 2 ms of the envelope.
     */
    internal fun noiseOf(n: Int, pw: Double = spectrum(n).pw): Double {
        // 1. the channel's spectrum: the median bin is noise as long as the signals fill under half the channel (a
        //    continuous signal, which never lets the envelope fall back to the noise)
        val share = if (chan.half > 0) min(1.0, 2 * chan.half / rate) else 1.0
        val fromFft = if (pw.isFinite()) NOISE_K * sqrt(max(pw * share, 1e-6)) else Double.POSITIVE_INFINITY
        // 2. the quietest 2 ms of the envelope: a bursty signal's gaps are the noise itself
        val blk = max(64, Math.round(0.002 * rate).toInt())
        var fromEnv = Double.POSITIVE_INFINITY
        val v = ShortArray(blk)
        var s = t - n
        while (s + blk <= t) {
            for (k in 0 until blk) v[k] = env[((s + k) and MASK).toInt()]
            v.sort()
            fromEnv = min(fromEnv, v[blk shr 1].toDouble())
            s += blk
        }
        // each is high only where the other is right (a wide continuous signal, a continuous one): the lower is the noise
        return max(1.0, min(fromFft, fromEnv))
    }

    private fun fmt(f: String, vararg a: Any?) = String.format(Locale.US, f, *a)

    /**
     * Read the samples from [start] (absolute) to now with the Analyzer's demodulator: a lock, or why not. While
     * searching ([narrowing]) the channel is measured and narrowed first, and the window filtered again through it.
     */
    private fun acquire(start: Long, narrowing: Boolean): Acq {
        val n = min(t - start, aEnv.size.toLong()).toInt()
        val s0 = t - n
        val sp = spectrum(n)
        val c = sp.chan
        if (narrowing && c != null) {
            val o = chan
            val moved = (c.half == 0.0) != (o.half == 0.0) || abs(c.fo - o.fo) > 0.25 * max(o.half, c.half) ||
                c.half > 1.33 * o.half || c.half < 0.75 * o.half
            if (moved) {
                setChan(c)
                // the window again through the new filter, from a little before it so the filter has settled
                val warm = max(0, min(2000, HIST - n - 1))
                var i = s0 - warm
                while (i < t) { narrow(i); i++ }
            }
        }
        for (k in 0 until n) { val p = ((s0 + k) and MASK).toInt(); aEnv[k] = env[p]; aFm[k] = fm[p] }
        val noise = noiseOf(n, sp.pw)
        this.noise = noise
        val top = topOf(n); val strong = top * 10.0.pow(-DOMINANT_DB / 20)
        val first = read(n, s0, noise, max(noise * ON_K, top * 0.08), strong)
        if (first.lock != null) return first
        // nothing read: the strongest signal alone, anything more than DOMINANT_DB under it (another transmitter, a hop's
        // image from the far side of the radio's center) taken as no carrier rather than more of the signal
        if (strong < 1.5 * noise * ON_K) return first
        val second = read(n, s0, strong / ON_K, strong, strong, noise)
        return if (second.lock != null) second else first
    }

    /** The envelope's peak over the window read (its 99.5th percentile, so a spike does not set it). */
    private fun topOf(n: Int): Double {
        val srt = aEnv.copyOf(n); srt.sort()
        return srt[min(n - 1, floor(n * 0.995).toInt())].toDouble()
    }

    /**
     * One reading of the window in [aEnv] and [aFm] ([n] samples from absolute [s0]): the demodulator told the carrier
     * stands over [floor] (the noise, or more), the lock's carrier taken as up over [onLevel] (an FSK lock's over
     * [fskOn] too: a steady carrier sits near its peak, and the discriminator of anything weaker is not its), its SNR
     * against [noise].
     */
    private fun read(n: Int, s0: Long, floor: Double, onLevel: Double, fskOn: Double, noise: Double = floor): Acq {
        val mod = when (settings.demod) { EyeDemod.AUTO -> null; EyeDemod.OOK -> Mod.OOK; EyeDemod.ASK -> Mod.ASK; EyeDemod.FSK -> Mod.FSK }
        // narrowed to the signal, the discriminator is quiet enough to read a smaller shift as FSK
        val o = Overrides(mod = mod, symUs = if (settings.symRate > 0) 1e6 / settings.symRate else null, noise = floor,
            fskMin = if (chan.half > 0) NARROW_FSK_HZ * 2 * PI * FM_SCALE / rate else null)
        val a = analyze(aEnv, aFm, n, rate, o)
        // the Analyzer's account of the demodulation in use, in the app's words (commas, not colons)
        val why = whyOf(a, o.mod != null).replace(": ", ", ")
        val ml = a.mod.label
        if (a.runs.isEmpty() || a.symUs == 0.0 || a.symUs.isNaN() || a.frames.isEmpty()) return Acq(null, why)
        if (o.mod == null && why.startsWith("a plain carrier")) return Acq(null, why)
        // FSK held by hand still needs what AUTO reads FSK on: two tones, apart and each held (noise sliced on the
        // discriminator fits a clock now and then, and draws a messy eye)
        if (o.mod == Mod.FSK && !a.fskLike) return Acq(null, "FSK, but the frequency does not settle on two tones")
        val fit = frameFit(a, rate)
        val symUs = if (settings.symRate > 0) a.symUs else fit.symUs
        val u = symUs * rate / 1e6
        val rateK = fmt("%.1f", 1e6 / symUs / 1e3)
        if (fit.runs < FIT_MIN_RUNS) return Acq(null, "$ml, $why, only ${symbolsWord(fit.runs)} heard so far")
        if (fit.errPct > FIT_MAX_PCT) return Acq(null, "$ml, $why, but its runs do not share one symbol length (${fmt("%.0f", fit.errPct)}% spread)")
        if (u < MIN_U) return Acq(null, "$ml at ${rateK}k symbols a second, too fast for a clock at ${fmt("%.0f", rate / 1e3)} kHz")
        if (u > MAX_U) return Acq(null, "$ml with ${fmt("%.1f", symUs / 1e3)} ms symbols, longer than Live Eye holds")
        if (chan.half > 0 && 1e6 / symUs > RATE_PER_BW * 2 * chan.half) {
            return Acq(null, "$ml at ${rateK}k symbols a second, faster than the ${fmt("%.0f", 2 * chan.half / 1e3)} kHz signal carries")
        }
        val fm = a.mod == Mod.FSK || a.mod == Mod.FSK4
        val l4 = a.levels4
        val levels = if (a.mod == Mod.FSK4 && l4 != null) l4.copyOf().also { it.sort() } else doubleArrayOf(a.lo, a.hi)
        val cuts = if (levels.size == 2) doubleArrayOf(a.cut) else DoubleArray(levels.size - 1) { (levels[it + 1] + levels[it]) / 2 }
        val bits = if (levels.size == 4) 2.0 else if (a.coding == Coding.NRZ) 1.0 else if (a.coding in HALF_BIT_CODINGS) 0.5 else a.baud * a.symUs / 1e6
        // how strong: the carrier's mean envelope over the noise
        var sum = 0.0; var cnt = 0
        for (k in a.from until a.to) if (aEnv[k] > onLevel) { sum += aEnv[k]; cnt++ }
        val snrDb = if (cnt > 0) 20 * log10(sum / cnt / noise) else 0.0
        return Acq(Lock(ml, fm, u, levels, cuts, levels[0], levels[levels.size - 1], a.coding.name, a.shiftHz, why,
            if (fm) max(onLevel, fskOn) else onLevel, snrDb, s0 + a.from, bits), why)
    }

    /** Two readings of one signal: the same stream, modulation and symbol. */
    private fun same(a: Lock, b: Lock) = a.fm == b.fm && a.mod == b.mod && abs(a.u / b.u - 1) < SAME_U

    /** How a new reading's symbol stands to the lock's: 1, 2 or 1/2 when it is that within [SAME_U], else 0. */
    private fun ratio(c: Lock, L: Lock): Double {
        for (r in doubleArrayOf(1.0, 2.0, 0.5)) if (abs(c.u / (L.u * r) - 1) < SAME_U) return r
        return 0.0
    }

    /** Acquire while searching; while locked, check the lock still reads the same and follow a change. */
    private fun check(i: Long) {
        val searching = lock == null
        nextAcq = i + Math.round((if (searching) ACQ_EVERY_S else CHECK_EVERY_S) * rate)
        if (t - from < 0.1 * rate) return
        val r = acquire(from, searching)
        if (lock == null) {
            val c = r.lock
            if (c == null) { why = r.why; twice = null; return }
            // a very fast reading is taken only when it reads the same twice in a row
            val tw = twice
            if (c.u < TWICE_U && !(tw != null && same(tw, c))) {
                twice = c
                why = "${c.mod} at ${fmt("%.1f", rate / c.u / 1e3)}k symbols a second, reading it again to be sure"
                return
            }
            twice = null
            start(c, i)
            return
        }
        val c = r.lock
        if (c == null) { change = 0; return }
        follow(c, i, badFrom >= 0)
    }

    /**
     * A 2-level FSK lock whose symbol middles sit on four evenly spaced tones is 4-level data read as two (the
     * Analyzer's look at the window as a whole can miss the middle tones that the clock's middles show plainly): it takes
     * the four, at the same rate, the clock keeping its phase.
     */
    private fun levelsFollow(i: Long): Boolean {
        val L = lock ?: return false
        if (!L.fm || L.levels.size != 2 || state != EyeState.LOCKED || midN < MIDS_MIN) return false
        val v = DoubleArray(midN) { k -> mids[(midHead - midN + k + MIDS) % MIDS] }
        val lv = fourAtMiddles(v) ?: return false
        fun hz(x: Double) = x / FM_SCALE * rate / (2 * PI)
        val why = "four tones ${lv.joinToString(" / ") { String.format(Locale.US, "%.1f", hz(it) / 1e3) }} kHz at the symbol middles"
        adopt(Lock("4FSK", true, L.u, lv, DoubleArray(3) { (lv[it + 1] + lv[it]) / 2 }, lv[0], lv[3], "NRZ", hz(lv[3] - lv[0]), why, L.onLevel, L.snrDb, L.from, 2.0), 1.0, i)
        return true
    }

    /**
     * A reading while locked. The same signal keeps the clock (its levels follow); one at the same rate with more
     * levels, or at twice or half the rate, is taken at once and the clock keeps its phase. Any other reading replaces
     * a lock only when the clock is [struggling] (its edges went off) or never settled (then once heard twice): a lock
     * that holds, or holds between bursts, is not torn up for a window that read a preamble or a pause differently.
     * Whether the reading was taken.
     */
    private fun follow(c: Lock, i: Long, struggling: Boolean): Boolean {
        val L = lock!!
        if (same(c, L) && c.levels.size == L.levels.size) {
            // the same signal: its levels follow it (a fading or nearer transmitter), the clock keeps running
            lock = c.withU(L.u)
            change = 0
            return true
        }
        // paused between bursts, nothing but the same signal is taken: the clock's own edges tell when it is back
        if (holdFrom >= 0) { change = 0; return false }
        val r = if (c.fm == L.fm) ratio(c, L) else 0.0
        if (r == 1.0 && c.levels.size <= L.levels.size && !struggling) { change = 0; return true }
        if (r != 0.0) { adopt(c, r, i); return true }
        if (struggling) { start(c, i); return true }
        if (wasLocked) { change = 0; return false }
        if (++change >= CHANGE_CHECKS) { start(c, i); return true }
        return false
    }

    /** Lock onto a reading: a fresh clock at its symbol, run over the window just read, the last one's drawing let go. */
    private fun start(L: Lock, i: Long) {
        lock = L; why = L.why; change = 0; holdFrom = -1
        wasLocked = false; badFrom = -1; relooked = false
        T = L.u; lastB = Double.NEGATIVE_INFINITY
        edges = 0; errAvg = 0.5; jitN = 0
        clear()
        // the clock starts a symbol before the signal did, and runs over everything heard since (a pause is timed from
        // there until the first edge)
        val s = maxOf(L.from - ceil(L.u).toLong(), t - HIST + ceil(4 * L.u).toLong() + 4, from)
        tb = s + L.u; lastEdge = s.toDouble()
        region = regionOf(sig(s)); settled = region; cand = region
        replaying = true
        var j = s
        while (j <= i && lock === L) { step(j); j++ }
        replaying = false
    }

    /**
     * The same signal with other levels at the same rate, or at twice or half it (a pager's sync, then its data): the
     * clock keeps its phase and its period follows, the levels are the new reading's.
     */
    private fun adopt(c: Lock, r: Double, i: Long) {
        val L = lock!!
        val n = c.withU(L.u * r)
        lock = n
        T = max(n.u * (1 - PULL), min(n.u * (1 + PULL), T * r))
        why = c.why; change = 0; badFrom = -1; relooked = false; holdFrom = -1
        edges = 0; errAvg = 0.5; jitN = 0
        region = regionOf(sig(i)); settled = region; cand = region
        clear()
    }

    // ---- the clock -----------------------------------------------------------------------------------------------

    private fun sig(i: Long): Double { val p = (i and MASK).toInt(); return (if (lock!!.fm) fm[p] else env[p]).toDouble() }
    /** The value of the locked stream at a fractional sample. */
    private fun sigAt(x: Double): Double { val fi = floor(x); val i = fi.toLong(); val f = x - fi; val a = sig(i); val b = sig(i + 1); return a + (b - a) * f }

    private fun regionOf(x: Double): Int { val c = lock!!.cuts; var r = 0; while (r < c.size && x > c[r]) r++; return r }

    /** One new sample while locked: an edge pulls the clock, a boundary passed queues a trace, a queued one is folded. */
    private fun step(i: Long) {
        val L = lock!!; val x = sig(i)
        val p = (i and MASK).toInt()
        val on = env[p] > L.onLevel
        scatterOn(i, on)
        // the sliced line, with a little hysteresis (a tenth of the step between levels)
        val raw = regionOf(x)
        if (raw != region) {
            val h = (L.hi - L.lo) / (L.levels.size - 1) * 0.1
            val past = if (raw > region) x > L.cuts[raw - 1] + h else x < L.cuts[raw] - h
            if (past) {
                region = raw
                // FSK: the discriminator off the carrier is noise, and as a burst fades out it wanders, so its edges count
                // with the carrier up now and a symbol back
                if (raw != cand) { cand = raw; candAt = i; candOn = !L.fm || (on && env[((i - ceil(T).toLong()) and MASK).toInt()] > L.onLevel) }
            }
        }
        // a level held for 40% of a symbol has settled: the edge is where the line crossed halfway from the last settled
        // level to it (a jump across several levels of 4FSK passes every cut between, and only that crossing is on the
        // symbol boundary)
        if (cand != settled && i - candAt >= max(1.0, SETTLE * T)) {
            if (candOn) edge(i, (L.levels[settled] + L.levels[cand]) / 2, cand > settled, (i - candAt + ceil(1.5 * T).toLong()).toInt())
            settled = cand
        }
        // boundaries passed: each queues the trace around it (a boundary pulled back onto one just passed is not a second)
        while (i >= tb) {
            if (tb - lastB >= 0.5 * T) { pend.addLast(tb); pendT.addLast(T); lastB = tb }
            tb += T
        }
        while (pend.isNotEmpty() && i >= pend.first() + 1.5 * pendT.first() + 1) fold(pend.removeFirst(), pendT.removeFirst())
        // the levels counted on the middles folded (not while the clock replays the window just read: it runs to its end)
        if (midDue && !replaying) { midDue = false; if (levelsFollow(i)) return }
        if (edges >= LOCK_EDGES && errAvg < LOCK_ERR) wasLocked = true
        // a pause: HOLDING for a lock that was LOCKED (the traces past its last edge let go), otherwise the search goes on
        val gap = max(64 * T, 0.05 * rate)
        if (i - lastEdge > gap) {
            if (!wasLocked) {
                why = if (edges > 0) "${L.mod} stopped before the clock settled, its edges ${(errAvg * 100).roundToInt()}% of a symbol off on average" else "${L.mod} stopped before an edge was heard"
                lock = null; clear()
                return
            }
            // the burst's ragged last edges are not the clock going off
            if (holdFrom < 0) { holdFrom = i; dropAfter(lastEdge); badFrom = -1; relooked = false }
            else if (i - holdFrom > HOLD_S * rate) { lock = null; why = "the signal stopped"; clear(); return }
        } else holdFrom = -1
        // edges going off the clock: what came since is read straight away (a change of mode), and the lock goes when
        // that finds nothing it can follow
        if (holdFrom >= 0) { /* paused: no edges to judge by */ }
        else if (edges >= LOCK_EDGES && errAvg > LOCK_ERR) { if (badFrom < 0) badFrom = i }
        else { badFrom = -1; relooked = false }
        if (badFrom >= 0 && !relooked && !replaying && i - badFrom >= RELOOK_S * rate) {
            relooked = true
            val r = acquire(badFrom, false)
            // a related reading is followed now; another replaces the lock only once its edges are truly lost (a
            // preamble's few long runs push the error up for a moment, then the data pulls it back)
            val c = r.lock
            if (c != null && follow(c, i, errAvg > LOSE_ERR)) return
        }
        if (edges >= 32 && errAvg > LOSE_ERR && (relooked || replaying || badFrom < 0)) {
            why = "the clock would not hold, edges ${(errAvg * 100).roundToInt()}% of a symbol off on average"
            // the next reading starts where the edges went off: what came before was the signal the clock held
            if (badFrom >= 0) from = max(from, badFrom)
            nextAcq = min(nextAcq, max(i + 1, from + Math.round(0.1 * rate)))
            lock = null; clear()
        }
    }

    /**
     * An edge through the level [c], found within [back] samples before sample [i]: its time between the samples either
     * side, and the clock pulled to it.
     */
    private fun edge(i: Long, c: Double, up: Boolean, back: Int = ceil(T).toInt()) {
        var tc = i.toDouble()
        val lim = max(2, back)
        var j = i - 1
        while (j >= i - lim && j >= t - HIST + 1) {
            val a = sig(j); val b = sig(j + 1)
            if (if (up) a <= c && b > c else a >= c && b < c) { tc = j + (c - a) / (if (b - a != 0.0) b - a else 1.0); break }
            j--
        }
        val T0 = T
        var e = tc - tb
        e -= Math.round(e / T0) * T0
        val kp = if (edges < PULL_IN_EDGES) KP_ACQ else KP
        tb += kp * e
        // a rate set by hand holds its period: only the phase follows the edges
        val u = lock!!.u
        if (settings.symRate <= 0) T = max(u * (1 - PULL), min(u * (1 + PULL), T0 + KI * e))
        val r = abs(e) / T0
        errAvg += (r - errAvg) * (if (edges < PULL_IN_EDGES) 0.25 else 0.08)
        jit[jitN++ % jit.size] = (e / T0).toFloat()
        edges++; lastEdge = i.toDouble()
    }

    /** Keep the two symbols around boundary [b] as a trace, when an edge is near enough that it is the signal's. */
    private fun fold(b: Double, T: Double) {
        val L = lock ?: return
        val s = b - T / 2
        if (lastEdge < s - 6 * T || s < t - HIST + 2) return
        val mid = b + T / 2
        // FSK off the carrier is noise: the carrier is up across the whole trace (its two ends and the middle)
        if (L.fm && doubleArrayOf(s, mid, s + 2 * T).any { env[(Math.round(it) and MASK).toInt()] <= L.onLevel }) return
        val P = EYE_POINTS; val span = (L.hi - L.lo).let { if (it != 0.0) it else 1.0 }; val o = tHead * P
        for (k in 0 until P) traces[o + k] = ((sigAt(s + k * 2 * T / (P - 1)) - L.lo) / span).toFloat()
        traceAt[tHead] = s
        tHead = (tHead + 1) % EYE_TRACES; tN = min(EYE_TRACES, tN + 1)
        // the symbol's middle, for the I/Q view
        val fmid = floor(mid); val mi = fmid.toLong(); val f = (mid - fmid).toFloat()
        val p0 = (mi and MASK).toInt(); val p1 = ((mi + 1) and MASK).toInt()
        symRing[2 * symHead] = iq[2 * p0] + (iq[2 * p1] - iq[2 * p0]) * f
        symRing[2 * symHead + 1] = iq[2 * p0 + 1] + (iq[2 * p1 + 1] - iq[2 * p0 + 1]) * f
        symHead = (symHead + 1) % EYE_SYMS; symN = min(EYE_SYMS, symN + 1)
        if (L.fm) {
            mids[midHead] = sigAt(mid); midHead = (midHead + 1) % MIDS; midN = min(MIDS, midN + 1)
            if (++midSince >= MIDS_EVERY && midN >= MIDS_MIN) { midSince = 0; midDue = true }
        }
    }

    /** Let go of the newest traces that start after sample [s] (the ones folded past a burst's last edge). */
    private fun dropAfter(s: Double) {
        while (tN > 0) {
            val h = (tHead - 1 + EYE_TRACES) % EYE_TRACES
            if (traceAt[h] <= s) break
            tHead = h; tN--
        }
    }

    /** The I/Q scatter while searching: samples over the carrier threshold of the last noise measured. */
    private fun scatter(i: Long) {
        val p = (i and MASK).toInt()
        if (noise <= 0 || env[p] <= noise * ON_K || ++iqSkip < 4) return
        iqSkip = 0
        iqRing[2 * iqHead] = iq[2 * p]; iqRing[2 * iqHead + 1] = iq[2 * p + 1]
        iqHead = (iqHead + 1) % EYE_IQ; iqN = min(EYE_IQ, iqN + 1)
    }

    /** The I/Q scatter while locked: samples on the carrier, a few a symbol so it spans many symbols. */
    private fun scatterOn(i: Long, on: Boolean) {
        if (!on) return
        val every = max(1, floor(T / 8).toInt())
        if (++iqSkip < every) return
        iqSkip = 0
        val p = (i and MASK).toInt()
        iqRing[2 * iqHead] = iq[2 * p]; iqRing[2 * iqHead + 1] = iq[2 * p + 1]
        iqHead = (iqHead + 1) % EYE_IQ; iqN = min(EYE_IQ, iqN + 1)
    }

    // ---- what the screen reads -----------------------------------------------------------------------------------

    val state: EyeState get() {
        if (lock == null) return EyeState.SEARCHING
        if (holdFrom >= 0) return if (wasLocked) EyeState.HOLDING else EyeState.SEARCHING
        // LOCKED from under LOCK_ERR, and kept until KEEP_ERR: a few rough edges do not flicker it
        return if (edges >= LOCK_EDGES && errAvg < (if (wasLocked) KEEP_ERR else LOCK_ERR)) EyeState.LOCKED else EyeState.SEARCHING
    }

    fun snapshot(): EyeSnap {
        val L = lock; val st = state; val P = EYE_POINTS
        val tr = FloatArray(tN * P)
        for (k in 0 until tN) {
            val src = ((tHead - tN + k + EYE_TRACES) % EYE_TRACES) * P
            System.arraycopy(traces, src, tr, k * P, P)
        }
        // both point sets on one scale (the largest of either), so the symbols' middles sit among the samples
        var m = 1e-9f
        for (k in 0 until 2 * iqN) m = max(m, abs(iqRing[k]))
        for (k in 0 until 2 * symN) m = max(m, abs(symRing[k]))
        fun ring(r: FloatArray, n: Int, head: Int, size: Int): FloatArray {
            val out = FloatArray(2 * n)
            for (k in 0 until n) { val s = (head - n + k + size) % size; out[2 * k] = r[2 * s] / m; out[2 * k + 1] = r[2 * s + 1] / m }
            return out
        }
        var jr = 0.0
        val jn = min(jitN, jit.size)
        for (k in 0 until jn) jr += (jit[k] * jit[k]).toDouble()
        val span = if (L != null) (L.hi - L.lo).let { if (it != 0.0) it else 1.0 } else 1.0
        val pulling = L != null && st == EyeState.SEARCHING
        val symRate = if (L != null && T != 0.0) rate / T else 0.0
        return EyeSnap(
            state = st,
            why = if (L != null && pulling) "${L.why}, pulling in the clock" else if (L != null && st == EyeState.HOLDING) "${L.why}, locked on the last burst, waiting for the signal" else L?.why ?: why,
            mod = L?.mod ?: "", coding = L?.coding ?: "",
            symRate = symRate, baud = if (L != null) L.bits * symRate else 0.0, shiftHz = L?.shiftHz ?: 0.0,
            jitterPct = if (jn > 0) sqrt(jr / jn) * 100 else 0.0, snrDb = L?.snrDb ?: 0.0,
            levels = if (L != null) DoubleArray(L.levels.size) { (L.levels[it] - L.lo) / span } else DoubleArray(0),
            cuts = if (L != null) DoubleArray(L.cuts.size) { (L.cuts[it] - L.lo) / span } else DoubleArray(0),
            points = P, count = tN, traces = tr,
            iqCount = iqN, iq = ring(iqRing, iqN, iqHead, EYE_IQ),
            symCount = symN, sym = ring(symRing, symN, symHead, EYE_SYMS),
            rate = rate,
            manual = settings.demod != EyeDemod.AUTO || settings.symRate > 0, manualRate = settings.symRate > 0,
            chanHz = if (chan.half > 0) 2 * chan.half else 0.0,
        )
    }
}
