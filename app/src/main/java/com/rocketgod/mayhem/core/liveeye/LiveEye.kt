package com.rocketgod.mayhem.core.liveeye

import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.analyzer.Mod
import com.rocketgod.mayhem.core.analyzer.Overrides
import com.rocketgod.mayhem.core.analyzer.analyze
import com.rocketgod.mayhem.core.analyzer.symbolFit
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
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
 * The Analyzer draws an eye from one captured burst after the fact. This one runs on the stream: the channel's
 * envelope and discriminator (the same two streams the Analyzer reads, from the same Baseband) go into a history
 * ring, and from there:
 *
 *  1. Acquire. Every quarter second the last 0.4 s are read by the Analyzer's own demodulator (`analyze`): which
 *     modulation it is (OOK and ASK read the envelope, FSK and 4FSK the discriminator), the two (or four) levels,
 *     where to slice, and the symbol length fitted over every run. A reading is taken only when its runs agree on
 *     one symbol length (`symbolFit`). A live stream has no quiet look-back before the signal, so the noise level is
 *     measured here (see `noiseOf`) and handed to the demodulator.
 *  2. Track. A clock runs at the fitted symbol length and every edge of the sliced line pulls it: the edge's time
 *     (interpolated between the two samples either side of the cut) against the nearest symbol boundary is the timing
 *     error, which moves the phase (proportional) and the period (integral, held within 3% of the fit). A
 *     zero-crossing clock suits these signals: OOK and FSK bursts have edges on the symbol grid and long rests where
 *     the clock simply runs on.
 *  3. Fold. At every boundary the two symbols around it (from half a symbol before to a symbol and a half after,
 *     resampled to the clock so a trace lines up to a fraction of a sample) are kept, newest last, for the screen to
 *     draw with the older ones fading. The I/Q samples on the carrier, and the one at each symbol's middle, are
 *     kept the same way.
 *
 * LOCKED is a clock whose edges land on it (on average within 15% of a symbol); HOLDING is a lock whose signal has
 * paused (between bursts), kept for 5 s; SEARCHING is everything else, with the measured reason. While locked the
 * acquisition keeps reading: a different modulation or symbol length heard twice in a row re-locks onto it.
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
/** A lock whose signal has paused is kept this long, seconds. */
private const val HOLD_S = 5.0
/** The symbol must span this many samples or more (a clock needs a few samples a symbol), and fit a trace in the ring. */
private const val MIN_U = 3.0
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
/** Edges before a lock can be called. */
private const val LOCK_EDGES = 8
/** A different reading heard this many checks in a row re-locks. */
private const val CHANGE_CHECKS = 2
/** Same symbol within this share. */
private const val SAME_U = 0.06
/** Carrier threshold over the noise (10 dB), as the Analyzer's carrier detector rises. */
private const val ON_K = 3.2
/** Noise from the channel's spectrum: averaged FFT frames, and the envelope level of noise of unit power per sample. */
private const val NOISE_FFT = 256
private const val NOISE_FRAMES = 16
/**
 * The Baseband envelope of complex noise with E|z|^2 = 1 (int8 units) sits at about this level: the envelope is 128
 * times the magnitude, smoothed toward its mean, and the mean magnitude of complex Gaussian noise is sqrt(pi)/2 of
 * its RMS. Checked in the live-eye test against the envelope of real generated noise.
 */
private val NOISE_K = 128 * sqrt(PI) / 2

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
    val coding: String, val baud: Double, val shiftHz: Double, val why: String,
    /** Envelope level the carrier is up at (FSK edges count only there). */
    val onLevel: Double,
    val snrDb: Double,
) {
    fun withU(u: Double) = Lock(mod, fm, u, levels, cuts, lo, hi, coding, baud, shiftHz, why, onLevel, snrDb)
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
    /** Whether the settings were picked by hand. */
    val manual: Boolean,
) {
    /** The same frame with nothing drawn (CLEAR, before the next frame arrives). */
    fun cleared() = EyeSnap(state, why, mod, coding, symRate, baud, shiftHz, jitterPct, snrDb, levels, cuts, points, 0, traces, 0, iq, 0, sym, rate, manual)
}

private class Acq(val lock: Lock?, val why: String)

class LiveEye(val rate: Double) {
    private val env = ShortArray(HIST)
    private val fm = ShortArray(HIST)
    private val iq = ByteArray(2 * HIST)
    /** Samples pushed so far: the next sample's absolute index. */
    private var t = 0L
    /** The first sample an acquisition may read (the last restart). */
    private var from = 0L
    private var settings = EyeSettings()
    private var lock: Lock? = null
    private var why = "listening"
    /** The noise level the last acquisition measured, envelope units (0 before the first). */
    private var noise = 0.0
    private var nextAcq = 0L
    private var change = 0
    private var holdFrom = -1L
    // the clock
    private var T = 0.0; private var tb = 0.0; private var lastB = Double.NEGATIVE_INFINITY
    private var edges = 0; private var errAvg = 0.5; private var lastEdge = Double.NEGATIVE_INFINITY
    private var region = 0
    private val jit = FloatArray(64); private var jitN = 0
    /** Boundaries waiting for the samples after them. */
    private val pend = ArrayDeque<Double>(); private val pendT = ArrayDeque<Double>()
    // persistence
    private val traces = FloatArray(EYE_TRACES * EYE_POINTS); private var tN = 0; private var tHead = 0
    private val iqRing = FloatArray(2 * EYE_IQ); private var iqN = 0; private var iqHead = 0; private var iqSkip = 0
    private val symRing = FloatArray(2 * EYE_SYMS); private var symN = 0; private var symHead = 0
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

    /** Drop the lock and everything drawn: the signal changed under it (a retune). */
    fun restart(why: String = "listening") {
        // what came before belongs to the last signal (or the last settings): the next reading starts from here
        from = t
        lock = null; this.why = why; change = 0; holdFrom = -1
        nextAcq = t + Math.round(0.1 * rate)
        clear()
    }

    /** Forget the traces and points drawn so far. */
    fun clear() { tN = 0; tHead = 0; iqN = 0; iqHead = 0; symN = 0; symHead = 0; pend.clear(); pendT.clear() }

    /** New samples: the envelope, the discriminator and the I/Q (pairs), [n] of each. */
    fun push(env: ShortArray, fm: ShortArray, iq: ByteArray, n: Int) {
        for (k in 0 until n) {
            val i = t; val p = (i and MASK).toInt()
            this.env[p] = env[k]; this.fm[p] = fm[k]; this.iq[2 * p] = iq[2 * k]; this.iq[2 * p + 1] = iq[2 * k + 1]
            t++
            if (lock != null) step(i)
            else scatter(i)
            if (i >= nextAcq) check(i)
        }
    }

    // ---- acquisition ---------------------------------------------------------------------------------------------

    /** The noise level in envelope units over the last [n] samples (see [NOISE_K] and the two estimates below). */
    internal fun noiseOf(n: Int): Double {
        // 1. the channel's spectrum: averaged frames, the median bin is noise as long as the signal fills under half the
        //    channel (a continuous signal, which never lets the envelope fall back to the noise)
        val re = FloatArray(NOISE_FFT); val im = FloatArray(NOISE_FFT); val acc = DoubleArray(NOISE_FFT)
        val w = FloatArray(NOISE_FFT) { (0.5 - 0.5 * cos(2 * PI * it / (NOISE_FFT - 1))).toFloat() }
        var ww = 0.0; for (k in 0 until NOISE_FFT) ww += (w[k] * w[k]).toDouble()
        val frames = min(NOISE_FRAMES, n / NOISE_FFT)
        var fromFft = Double.POSITIVE_INFINITY
        if (frames >= 2) {
            val step = n / frames; val s0 = t - n
            for (f in 0 until frames) {
                for (k in 0 until NOISE_FFT) { val p = ((s0 + f * step + k) and MASK).toInt(); re[k] = iq[2 * p] * w[k]; im[k] = iq[2 * p + 1] * w[k] }
                Dsp.fft(re, im)
                for (k in 0 until NOISE_FFT) acc[k] += (re[k] * re[k] + im[k] * im[k]).toDouble()
            }
            // the bin at the center holds any DC left by the radio: left out
            val bins = DoubleArray(NOISE_FFT - 1) { acc[it + 1] }; bins.sort()
            val pw = bins[bins.size shr 1] / frames / ww
            fromFft = NOISE_K * sqrt(max(pw, 1e-6))
        }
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

    /** Read the last window with the Analyzer's demodulator: a lock, or why not. */
    private fun acquire(): Acq {
        val n = min(t - from, aEnv.size.toLong()).toInt()
        val s0 = t - n
        for (k in 0 until n) { val p = ((s0 + k) and MASK).toInt(); aEnv[k] = env[p]; aFm[k] = fm[p] }
        val noise = noiseOf(n)
        this.noise = noise
        val mod = when (settings.demod) { EyeDemod.AUTO -> null; EyeDemod.OOK -> Mod.OOK; EyeDemod.ASK -> Mod.ASK; EyeDemod.FSK -> Mod.FSK }
        val o = Overrides(mod = mod, symUs = if (settings.symRate > 0) 1e6 / settings.symRate else null, noise = noise)
        val a = analyze(aEnv, aFm, n, rate, o)
        // the Analyzer's account, in the app's words (commas, not colons)
        val why = a.why.replace(": ", ", ")
        val ml = a.mod.label
        if (a.runs.isEmpty() || a.symUs == 0.0 || a.symUs.isNaN() || a.frames.isEmpty()) return Acq(null, why)
        if (o.mod == null && why.startsWith("a plain carrier")) return Acq(null, why)
        val fit = symbolFit(a, rate)
        val u = a.symUs * rate / 1e6
        if (fit.runs < FIT_MIN_RUNS) return Acq(null, "$ml, $why, only ${fit.runs} whole symbols heard so far")
        if (fit.errPct > FIT_MAX_PCT) return Acq(null, "$ml, $why, but its runs do not share one symbol length (${fmt("%.0f", fit.errPct)}% spread)")
        if (u < MIN_U) return Acq(null, "$ml at ${fmt("%.1f", 1e6 / a.symUs / 1e3)}k symbols a second, too fast for a clock at ${fmt("%.0f", rate / 1e3)} kHz")
        if (u > MAX_U) return Acq(null, "$ml with ${fmt("%.1f", a.symUs / 1e3)} ms symbols, longer than Live Eye holds")
        val fm = a.mod == Mod.FSK || a.mod == Mod.FSK4
        val l4 = a.levels4
        val levels = if (a.mod == Mod.FSK4 && l4 != null) l4.copyOf().also { it.sort() } else doubleArrayOf(a.lo, a.hi)
        val cuts = if (levels.size == 2) doubleArrayOf(a.cut) else DoubleArray(levels.size - 1) { (levels[it + 1] + levels[it]) / 2 }
        // how strong: the carrier's mean envelope over the noise
        var sum = 0.0; var cnt = 0; var peak = 0.0
        for (k in a.from until a.to) if (aEnv[k] > peak) peak = aEnv[k].toDouble()
        val onLevel = max(noise * ON_K, peak * 0.08)
        for (k in a.from until a.to) if (aEnv[k] > onLevel) { sum += aEnv[k]; cnt++ }
        val snrDb = if (cnt > 0) 20 * log10(sum / cnt / noise) else 0.0
        return Acq(Lock(ml, fm, u, levels, cuts, levels[0], levels[levels.size - 1], a.coding.name, a.baud, a.shiftHz, why, onLevel, snrDb), why)
    }

    /** Acquire while searching; while locked, check the lock still reads the same and follow a change. */
    private fun check(i: Long) {
        val searching = lock == null
        nextAcq = i + Math.round((if (searching) ACQ_EVERY_S else CHECK_EVERY_S) * rate)
        if (t - from < 0.1 * rate) return
        val r = acquire()
        val L = lock
        if (L == null) {
            if (r.lock != null) start(r.lock, i) else why = r.why
            return
        }
        val c = r.lock
        if (c == null) { change = 0; return }
        val same = c.fm == L.fm && c.mod == L.mod && abs(c.u / L.u - 1) < SAME_U
        if (same) {
            // the same signal: its levels follow it (a fading or nearer transmitter), the clock keeps running
            lock = c.withU(L.u)
            change = 0
        } else if (++change >= CHANGE_CHECKS) start(c, i)
    }

    /** Lock onto a reading: a fresh clock at its symbol, everything drawn for the last one let go. */
    private fun start(L: Lock, i: Long) {
        lock = L; why = L.why; change = 0; holdFrom = -1
        T = L.u; tb = i + L.u; lastB = Double.NEGATIVE_INFINITY
        edges = 0; errAvg = 0.5; lastEdge = Double.NEGATIVE_INFINITY; jitN = 0
        region = regionOf(sig(i))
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
                // FSK: the discriminator off the carrier is noise, its edges mean nothing
                if (!L.fm || on) edge(i, (L.levels[region] + L.levels[raw]) / 2, raw > region)
                region = raw
            }
        }
        // boundaries passed: each queues the trace around it (a boundary pulled back onto one just passed is not a second)
        while (i >= tb) {
            if (tb - lastB >= 0.5 * T) { pend.addLast(tb); pendT.addLast(T); lastB = tb }
            tb += T
        }
        while (pend.isNotEmpty() && i >= pend.first() + 1.5 * pendT.first() + 1) fold(pend.removeFirst(), pendT.removeFirst())
        // state
        val gap = max(64 * T, 0.05 * rate)
        if (i - lastEdge > gap) {
            if (holdFrom < 0) holdFrom = i
            else if (i - holdFrom > HOLD_S * rate) { lock = null; why = "the signal stopped"; clear() }
        } else holdFrom = -1
        if (lock != null && edges >= 32 && errAvg > LOSE_ERR) {
            why = "the clock would not hold, edges ${(errAvg * 100).roundToInt()}% of a symbol off on average"
            lock = null; clear()
        }
    }

    /** An edge at sample [i] through the cut [c]: its time between the samples either side, and the clock pulled to it. */
    private fun edge(i: Long, c: Double, up: Boolean) {
        var tc = i.toDouble()
        val lim = max(2, ceil(T).toInt())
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
        val u = lock!!.u
        T = max(u * (1 - PULL), min(u * (1 + PULL), T0 + KI * e))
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
        if (L.fm && env[(Math.round(mid) and MASK).toInt()] <= L.onLevel) return
        val P = EYE_POINTS; val span = (L.hi - L.lo).let { if (it != 0.0) it else 1.0 }; val o = tHead * P
        for (k in 0 until P) traces[o + k] = ((sigAt(s + k * 2 * T / (P - 1)) - L.lo) / span).toFloat()
        tHead = (tHead + 1) % EYE_TRACES; tN = min(EYE_TRACES, tN + 1)
        // the symbol's middle, for the I/Q view
        val fmid = floor(mid); val mi = fmid.toLong(); val f = mid - fmid
        val p0 = (mi and MASK).toInt(); val p1 = ((mi + 1) and MASK).toInt()
        symRing[2 * symHead] = (iq[2 * p0] + (iq[2 * p1] - iq[2 * p0]) * f).toFloat()
        symRing[2 * symHead + 1] = (iq[2 * p0 + 1] + (iq[2 * p1 + 1] - iq[2 * p0 + 1]) * f).toFloat()
        symHead = (symHead + 1) % EYE_SYMS; symN = min(EYE_SYMS, symN + 1)
    }

    /** The I/Q scatter while searching: samples over the carrier threshold of the last noise measured. */
    private fun scatter(i: Long) {
        val p = (i and MASK).toInt()
        if (noise <= 0 || env[p] <= noise * ON_K || ++iqSkip < 4) return
        iqSkip = 0
        iqRing[2 * iqHead] = iq[2 * p].toFloat(); iqRing[2 * iqHead + 1] = iq[2 * p + 1].toFloat()
        iqHead = (iqHead + 1) % EYE_IQ; iqN = min(EYE_IQ, iqN + 1)
    }

    /** The I/Q scatter while locked: samples on the carrier, a few a symbol so it spans many symbols. */
    private fun scatterOn(i: Long, on: Boolean) {
        if (!on) return
        val every = max(1, floor(T / 8).toInt())
        if (++iqSkip < every) return
        iqSkip = 0
        val p = (i and MASK).toInt()
        iqRing[2 * iqHead] = iq[2 * p].toFloat(); iqRing[2 * iqHead + 1] = iq[2 * p + 1].toFloat()
        iqHead = (iqHead + 1) % EYE_IQ; iqN = min(EYE_IQ, iqN + 1)
    }

    // ---- what the screen reads -----------------------------------------------------------------------------------

    val state: EyeState get() {
        if (lock == null) return EyeState.SEARCHING
        if (holdFrom >= 0) return EyeState.HOLDING
        return if (edges >= LOCK_EDGES && errAvg < LOCK_ERR) EyeState.LOCKED else EyeState.SEARCHING
    }

    fun snapshot(): EyeSnap {
        val L = lock; val st = state; val P = EYE_POINTS
        val tr = FloatArray(tN * P)
        for (k in 0 until tN) {
            val src = ((tHead - tN + k + EYE_TRACES) % EYE_TRACES) * P
            System.arraycopy(traces, src, tr, k * P, P)
        }
        // both point sets on one scale (the largest of either), so the symbols' middles sit among the samples
        var m = 1f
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
        return EyeSnap(
            state = st,
            why = if (L != null && pulling) "${L.why}, pulling in the clock" else if (L != null && st == EyeState.HOLDING) "${L.why}, waiting for the signal" else L?.why ?: why,
            mod = L?.mod ?: "", coding = L?.coding ?: "",
            symRate = if (L != null && T != 0.0) rate / T else 0.0, baud = if (L != null) L.baud * L.u / T else 0.0, shiftHz = L?.shiftHz ?: 0.0,
            jitterPct = if (jn > 0) sqrt(jr / jn) * 100 else 0.0, snrDb = L?.snrDb ?: 0.0,
            levels = if (L != null) DoubleArray(L.levels.size) { (L.levels[it] - L.lo) / span } else DoubleArray(0),
            cuts = if (L != null) DoubleArray(L.cuts.size) { (L.cuts[it] - L.lo) / span } else DoubleArray(0),
            points = P, count = tN, traces = tr,
            iqCount = iqN, iq = ring(iqRing, iqN, iqHead, EYE_IQ),
            symCount = symN, sym = ring(symRing, symN, symHead, EYE_SYMS),
            rate = rate,
            manual = settings.demod != EyeDemod.AUTO || settings.symRate > 0,
        )
    }
}
