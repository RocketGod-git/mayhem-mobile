package com.rocketgod.mayhem.core.analyzer

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * The Analyzer's demodulator: one captured burst in, bits out, the way a person does it in Universal Radio Hacker.
 *
 * A burst arrives as the same two streams every Devices decoder reads (the envelope and the FM discriminator at the
 * channel rate, see `r433/Front.kt`). From those this works out, in order:
 *
 *  1. where the burst is: the samples the carrier stands clear of the noise heard before it began;
 *  2. how it is modulated: on-off (OOK), two amplitude levels (ASK) or two frequencies (FSK);
 *  3. where to slice it: the middle between its two levels, as a fraction of the range between them;
 *  4. the length of one symbol: the shortest element, refined over every run that is a whole number of them;
 *  5. the line coding: NRZ (a level per bit), Manchester (a transition per bit), PWM (the width of each mark) or
 *     PPM (the width of each gap);
 *  6. the bits of each frame, frames being split wherever the line rests far longer than any symbol.
 *
 * Every step can be overridden, and the later ones are worked out again from the override. Nothing here keeps
 * state, so the same burst always reads the same way. Twin of web/src/dsp/analyzer/demod.ts and Demod.swift.
 */

/**
 * OOK, ASK and FSK are worked out as before; 4FSK (four tones, two bits a symbol) only where an FSK burst's tones
 * fall in four even clusters; BPSK only where nothing else is keyed and the burst's square shows a carrier line
 * (see Psk.kt); DBPSK is never worked out (it looks just like BPSK) but can be picked. [label] is the name the web
 * and Apple apps and every saved file use ("4FSK"); it is also what the enum prints as.
 */
enum class Mod(val label: String) {
    OOK("OOK"), ASK("ASK"), FSK("FSK"), FSK4("4FSK"), BPSK("BPSK"), DBPSK("DBPSK");
    override fun toString(): String = label
    companion object { fun of(s: String?): Mod? = entries.firstOrNull { it.label == s } }
}
/**
 * NRZ, Manchester, PWM and PPM are worked out as before. Differential Manchester, Miller and the two biphase codes
 * are picked by hand: on the air they make the same one- and two-half-bit runs as Manchester, so the waveform
 * alone cannot tell them apart.
 */
enum class Coding { NRZ, Manchester, PWM, PPM, DiffManchester, Miller, BiphaseMark, BiphaseSpace;
    companion object { fun of(s: String?): Coding? = entries.firstOrNull { it.name == s } }
}
val MODS: List<Mod> = Mod.entries
val CODINGS: List<Coding> = Coding.entries
/** Codings read from half-bit symbols in pairs. */
val HALF_BIT_CODINGS: List<Coding> = listOf(Coding.Manchester, Coding.DiffManchester, Coding.Miller, Coding.BiphaseMark, Coding.BiphaseSpace)
/** Whether a modulation is read from the discriminator. */
fun isFm(m: Mod): Boolean = m == Mod.FSK || m == Mod.FSK4
/** Whether a modulation is phase keyed. */
private fun isPsk(m: Mod): Boolean = m == Mod.BPSK || m == Mod.DBPSK

/** One run of the sliced line: high or low, for `n` samples. */
class Run(val hi: Boolean, var n: Int)

/**
 * One frame: where it lies in the burst (samples) and its bits as a string of 0 and 1. [spans] says where each bit
 * lies in the burst: samples [spans[2i], spans[2i+1]) carry bit i. For the trace and its link to the text.
 */
class Frame(val start: Int, val end: Int, val bits: String, val spans: IntArray = IntArray(0))

/** What the person has set by hand. Anything left out (null) is worked out. */
data class Overrides(
    val mod: Mod? = null,
    /** The symbol length, in microseconds (for Manchester, the half bit). */
    val symUs: Double? = null,
    /** Where to slice, as a fraction of the way from the low level to the high one. */
    val thr: Double? = null,
    val coding: Coding? = null,
    /** Read every bit the other way up. */
    val invert: Boolean = false,
    /** Only this part of the burst, in samples. */
    val from: Double? = null,
    val to: Double? = null,
    /** Dewhiten each frame from bit [whitenFrom] (or, unset, from after its training run and a 16-bit sync word). */
    val whiten: Whitening? = null,
    val whitenFrom: Int? = null,
    /**
     * The noise level in envelope units, when the caller measured it: a live stream (Live Eye) has no quiet look-back
     * before the signal to take it from.
     */
    val noise: Double? = null,
    /**
     * The least shift between two tones that reads as FSK, discriminator units (default [MIN_FSK_SPREAD]). A caller
     * that has already narrowed the channel to the signal (Live Eye) has a quieter discriminator and can go lower.
     */
    val fskMin: Double? = null,
)

class Analysis(
    val mod: Mod, val modAuto: Mod,
    /** The symbol length in microseconds, and what was measured. */
    val symUs: Double, val symAuto: Double,
    val thr: Double, val thrAuto: Double,
    val coding: Coding, val codingAuto: Coding,
    val invert: Boolean,
    /** The two levels sliced between, in the units of the stream sliced (envelope or discriminator). */
    val lo: Double, val hi: Double,
    /** The level the line is cut at, in the same units. */
    val cut: Double,
    /** The part of the burst read, in samples. */
    val from: Int, val to: Int,
    /** The sliced line from `from`, run by run. */
    val runs: List<Run>,
    val frames: List<Frame>,
    /** Bits a second, after the coding. */
    val baud: Double,
    /** The frequency shift between the two tones in hertz (FSK), or 0. */
    val shiftHz: Double,
    /** A short account of why it was read this way, for the panel. */
    val why: String,
    /** FSK whose tone changes are Gaussian-shaped (GFSK): the shift takes a good part of a symbol. A label only. */
    val gauss: Boolean = false,
    /** 4FSK: the four tones, discriminator units, low to high. */
    val levels4: DoubleArray? = null,
    /** BPSK / DBPSK: the line sliced (the Costas loop's I arm), and the carrier offset it locked from (Hz). */
    val line: ShortArray? = null,
    val carrierHz: Double? = null,
    /**
     * Whether the discriminator showed two tones the way AUTO needs to call it FSK (far enough apart, each well clear of
     * the other's spread, each held a tenth of the time or more), whatever was picked.
     */
    val fskLike: Boolean = false,
)

/** Two-means result: the two centers, the share in the upper one, and the spread within them. */
data class TwoMeans(val a: Double, val b: Double, val share: Double, val sd: Double)

/** Discriminator units are radians times this (see Baseband). */
const val FM_SCALE = 10430.378
/** Above the noise by this much is a carrier (10 dB), and it lets go below 7 dB, as the key slicer does. */
private const val ON_K = 3.2
private const val OFF_K = 2.2
/** Less shift than this between the tones (about 4.6 kHz at 250 kHz) is not FSK. */
private const val MIN_FSK_SPREAD = 1200
/** A rest this many symbols long ends a frame. */
internal const val GAP_SYMBOLS = 20
/** Samples either side a carrier must hold for the discriminator there to count (32 µs at 250 kHz): clear of the keying spikes. */
const val INNER = 8
/** Frames shorter than this are fragments, not frames. */
private const val MIN_FRAME_BITS = 8
/**
 * How far a run may be from a whole number k of symbols and still fit: 0.25 + 0.03 k of a symbol, never more than
 * this. Uncapped it passed half a symbol from k = 9 on, so every long run fit any tiny symbol.
 */
const val FIT_TOL_MAX = 0.45
/** The fit tolerance for a run of about k symbols (see FIT_TOL_MAX). */
fun fitTol(k: Long): Double = min(0.25 + 0.03 * k, FIT_TOL_MAX)
/** The tolerance before fix round 2, uncapped: kept for [regularity] only (see symbolOf). */
private fun legacyTol(k: Long): Double = 0.25 + 0.03 * k

/** A growable list of doubles without boxing. */
internal class DoubleBuf(cap: Int = 64) {
    var a = DoubleArray(max(1, cap)); private set
    var size = 0; private set
    fun add(x: Double) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = x }
    fun toArray(): DoubleArray = a.copyOf(size)
}

/** The level of the noise in the look-back before the burst: the median of its first 6 ms, past the filter's start. */
fun noiseOf(env: ShortArray, n: Int, rate: Double): Double {
    val a = min(20, n); val b = min(n, a + max(16, Math.round(rate * 0.006).toInt()))
    if (b <= a) return 1.0
    val v = IntArray(b - a) { env[a + it].toInt() }; v.sort()
    return max(1, v[v.size shr 1]).toDouble()
}

/**
 * Where the carrier is up, sample by sample, with the key slicer's hysteresis: 10 dB over the noise to rise and
 * 7 dB to fall. Never less than 22 dB under the burst's own peak, so a strong neighbor leaking into the channel
 * through the decimator's skirts does not read as this burst carrying on.
 */
fun carrierOf(env: ShortArray, n: Int, noise: Double): BooleanArray {
    var peak = 0
    for (i in 0 until n) if (env[i] > peak) peak = env[i].toInt()
    val rise = max(noise * ON_K, peak * 0.08); val fall = max(noise * OFF_K, peak * 0.055)
    val on = BooleanArray(n)
    var up = false
    for (i in 0 until n) {
        val e = env[i].toDouble()
        if (!up && e > rise) up = true else if (up && e < fall) up = false
        on[i] = up
    }
    return on
}

/**
 * The level of an on-off burst's marks: the mean of the carrier's samples in the upper half between the noise and
 * that mean, refined twice, so the edges' rise and fall do not pull it down.
 */
fun markLevel(envOn: DoubleArray, count: Int, noise: Double): Double {
    if (count == 0) return noise * ON_K
    var hi = 0.0
    for (i in 0 until count) hi += envOn[i]
    hi /= count
    for (it in 0 until 2) {
        val t = (noise + hi) / 2
        var s = 0.0; var c = 0
        for (i in 0 until count) if (envOn[i] >= t) { s += envOn[i]; c++ }
        if (c > 0) hi = s / c
    }
    return hi
}

/** Two-means on a set of values: the two centers, the share in the upper one, and the spread within them. */
fun twoMeans(v: DoubleArray, count: Int = v.size): TwoMeans {
    if (count == 0) return TwoMeans(0.0, 0.0, 0.0, 0.0)
    // started from the 5th and 95th percentiles: from the extremes, one stray spike can claim a center to itself
    val sorted = v.copyOf(count); sorted.sort()
    var a = sorted[Math.floor(count * 0.05).toInt()]; var b = sorted[min(count - 1, Math.floor(count * 0.95).toInt())]
    for (it in 0 until 12) {
        val t = (a + b) / 2
        var sa = 0.0; var na = 0; var sb = 0.0; var nb = 0
        for (i in 0 until count) { val x = v[i]; if (x > t) { sb += x; nb++ } else { sa += x; na++ } }
        val a2 = if (na != 0) sa / na else a; val b2 = if (nb != 0) sb / nb else b
        if (a2 == a && b2 == b) break
        a = a2; b = b2
    }
    val t = (a + b) / 2
    var ss = 0.0; var nb = 0
    for (i in 0 until count) { val x = v[i]; val c = if (x > t) b else a; if (x > t) nb++; ss += (x - c) * (x - c) }
    return TwoMeans(a, b, nb.toDouble() / count, sqrt(ss / count))
}

/** Less than this share of a burst over the carrier threshold, with its gaps held up, is a steady carrier (see below). */
const val STEADY_ON_SHARE = 0.5
/** Gaps whose median stands this far over the look-back's noise (amplitude, 3.5 dB) never fell back to it. */
const val STEADY_GAP_OVER = 1.5

/**
 * A steady, unkeyed carrier a little over the noise (7 dB, under the 10 dB carrier threshold): its envelope only
 * flickers over the threshold, so sliced as on-off keying its noise reads as a fast NRZ code. Told by all three of:
 * less than half of [from, to) over the threshold; the rest (the "gaps") never falling back to the noise, their
 * median 1.5 times the look-back's or more (an on-off burst's gaps are the noise); and one level, not two (the
 * envelope's two-means centers less than 3 spreads apart, the test ASK uses for two levels). Twin of demod.ts steadyCarrier.
 */
fun steadyCarrier(env: ShortArray, on: BooleanArray, from: Int, to: Int, noise: Double): Boolean {
    val span = to - from
    if (span < 8) return false
    val all = DoubleArray(span); val gaps = DoubleBuf()
    for (i in from until to) { all[i - from] = env[i].toDouble(); if (!on[i]) gaps.add(env[i].toDouble()) }
    if ((span - gaps.size).toDouble() / span >= STEADY_ON_SHARE || gaps.size == 0) return false
    val g = gaps.a.copyOf(gaps.size); g.sort()
    if (g[g.size shr 1] < STEADY_GAP_OVER * noise) return false
    val t = twoMeans(all)
    return t.b - t.a < 3 * t.sd
}

/** Runs of one level shorter than `min` samples are glitches: they are folded into the runs around them. */
fun deglitch(runs: List<Run>, min: Int): List<Run> {
    val out = ArrayList<Run>()
    for (r in runs) {
        if (r.n < min && out.isNotEmpty()) { out[out.size - 1].n += r.n; continue }
        if (out.isNotEmpty() && out[out.size - 1].hi == r.hi) out[out.size - 1].n += r.n
        else out.add(Run(r.hi, r.n))
    }
    return out
}

/** The line cut at `cut` with a little hysteresis, as runs. Where the carrier is down (FSK), the line is low. */
fun sliceRuns(sig: ShortArray, from: Int, to: Int, cut: Double, hyst: Double, gate: BooleanArray?): List<Run> {
    val runs = ArrayList<Run>()
    var lvl = false; var n = 0
    for (i in from until to) {
        val x = sig[i].toDouble()
        var l = lvl
        if (gate != null && !gate[i]) l = false
        else if (x > cut + hyst) l = true
        else if (x < cut - hyst) l = false
        if (l == lvl) n++
        else { if (n != 0) runs.add(Run(lvl, n)); lvl = l; n = 1 }
    }
    if (n != 0) runs.add(Run(lvl, n))
    return runs
}

/**
 * The symbol length in samples: the mean of the shortest runs, then refined over every run that is a whole number
 * of symbols (up to 16), so a hundred runs vote rather than the one shortest. [legacy] measures as before fix round 2
 * (rests skipped inside a stretch, the fit tolerance uncapped): [regularity] uses it, so which modulation a burst
 * reads as is unchanged.
 */
fun symbolOf(runs: List<Run>, legacy: Boolean = false): Double {
    val tol: (Long) -> Double = if (legacy) ::legacyTol else ::fitTol
    val inner = if (runs.size > 2) runs.subList(1, runs.size - 1).map { it.n }.filter { it > 0 }.toIntArray() else IntArray(0)
    if (inner.isEmpty()) return if (runs.isNotEmpty()) runs[0].n.toDouble() else 1.0
    val s = inner.copyOf(); s.sort()
    // the lengths that recur: runs within 20% of each other, each group at least 5% of all of them; the symbol is one
    // of these or a half or third of one
    val cands = ArrayList<Double>(); val centers = ArrayList<Double>()
    var i = 0
    while (i < s.size) {
        var j = i; var sum = 0.0
        while (j < s.size && s[j] <= s[i] * 1.2) { sum += s[j]; j++ }
        if (j - i >= max(2.0, s.size * 0.05)) { val c = sum / (j - i); centers.add(c); cands.add(c); cands.add(c / 2); cands.add(c / 3) }
        i = j
    }
    // a transmitter that holds its marks a little long and its gaps a little short splits one length into two
    // (100 and 140 µs for a 120 µs symbol): the middle of each neighboring pair is a candidate too
    for (k in 0 until centers.size - 1) if (centers[k + 1] < centers[k] * 1.6) { val c = (centers[k] + centers[k + 1]) / 2; cands.add(c); cands.add(c / 2) }
    if (cands.isEmpty()) cands.add(s[s.size shr 1].toDouble())
    // The longest symbol that the frame is a whole number of (any shorter one would fit it too). Measured as the
    // longest unbroken stretch of runs that fit, so noise before the preamble, which fits nothing for long, has no say.
    val fits = cands.map { c -> if (c >= 1) stretchOf(inner, c, legacy) else 0 }
    val most = fits.max()
    var u = 0.0
    for (k in cands.indices) if (fits[k] >= most * 0.8 && cands[k] > u) u = cands[k]
    return refineSymbol(inner, u, tol)
}

/** A symbol [u] refined three times over every run that is a whole number (1..16) of it, within [tol]. */
internal fun refineSymbol(inner: IntArray, u0: Double, tol: (Long) -> Double = ::fitTol): Double {
    var u = u0
    for (it in 0 until 3) {
        var sr = 0.0; var sk = 0L
        for (n in inner) { val x = n / u; val k = Math.round(x); if (k >= 1 && k <= 16 && abs(x - k) < tol(k)) { sr += n; sk += k } }
        if (sk != 0L) u = sr / sk
    }
    return u
}

/**
 * How regular a sliced line is: the share of its runs (rests and the two ends left out) that are close to a whole
 * number of its own symbol, divided by how many symbols those runs average. A shorter symbol always "fits" more runs
 * (a third of any symbol fits whatever the symbol fits), so on its own the share would reward slicing noise finely;
 * dividing by the run length in symbols makes a code that runs one or two symbols at a time beat that. Nothing for
 * fewer than 8 runs.
 */
@Suppress("UNUSED_PARAMETER")
fun regularity(runs: List<Run>, usPer: Double): Double {
    if (runs.size < 10) return 0.0
    val inner = runs.subList(1, runs.size - 1)
    // measured as before fix round 2, so the modulation picked does not change (see symbolOf)
    val u = symbolOf(runs, true)
    var ok = 0; var all = 0; var ks = 0L
    for (r in inner) { val x = r.n / u; val k = Math.round(x); if (k > GAP_SYMBOLS) continue; all++; if (k >= 1 && abs(x - k) < legacyTol(k)) { ok++; ks += k } }
    return if (all != 0 && ok != 0) (ok.toDouble() / all) / (ks.toDouble() / ok) else 0.0
}

/**
 * The longest unbroken stretch of runs that are close to a whole number (1..16) of symbols [u]. A rest (a run of
 * more than 16 symbols) ends the stretch: skipped, it let a short symbol chain the frames on either side of it
 * while one odd run (a frame's long lead mark) broke the true symbol's stretch inside one frame.
 */
private fun stretchOf(runs: IntArray, u: Double, legacy: Boolean = false): Int {
    var best = 0; var cur = 0
    for (n in runs) {
        val x = n / u; val k = Math.round(x)
        if (k > 16) { if (!legacy) cur = 0; continue }
        if (k >= 1 && abs(x - k) < (if (legacy) legacyTol(k) else fitTol(k))) { cur++; if (cur > best) best = cur } else cur = 0
    }
    return best
}

/** A frame's runs and where it starts (samples from the start of the runs). */
class FrameRuns(val start: Int, val runs: MutableList<Run>)

/** Split the runs into frames wherever the line rests `gap` samples or more. Each frame starts on a high run. */
fun framesOf(runs: List<Run>, gap: Double): List<FrameRuns> {
    val out = ArrayList<FrameRuns>()
    var cur = ArrayList<Run>(); var at = 0; var start = 0
    for (r in runs) {
        if (r.n >= gap) { if (cur.isNotEmpty()) out.add(FrameRuns(start, cur)); cur = ArrayList(); at += r.n; continue }
        if (cur.isEmpty()) { if (!r.hi) { at += r.n; continue }; start = at }
        cur.add(r); at += r.n
    }
    if (cur.isNotEmpty()) out.add(FrameRuns(start, cur))
    // a frame ends on its last mark: a short low after it is the carrier dying away, not a symbol
    for (f in out) while (f.runs.isNotEmpty() && !f.runs[f.runs.size - 1].hi) f.runs.removeAt(f.runs.size - 1)
    return out
}

/** A frame whose runs are this share or more whole numbers of the symbol reads in whole symbols (see fitFrames). */
const val FIT_FRAME = 0.8

/**
 * The frames that read in whole symbols [u]: FIT_FRAME of their runs (rests of more than 16 symbols aside) within
 * fitTol of a whole number. A fragment of fewer than 8 runs is too short to judge and stays. All of them when none
 * fits. Twin of demod.ts fitFrames.
 */
fun fitFrames(frames: List<FrameRuns>, u: Double): List<FrameRuns> {
    val fit = frames.filter { f ->
        if (f.runs.size < MIN_FRAME_BITS) return@filter true
        var ok = 0; var all = 0
        for (r in f.runs) { val x = r.n / u; val k = Math.round(x); if (k > 16) continue; all++; if (k >= 1 && abs(x - k) < fitTol(k)) ok++ }
        all > 0 && ok >= FIT_FRAME * all
    }
    return fit.ifEmpty { frames }
}

/** A pulse code's repeats part on a rest this many times its long gap or more. */
const val REST_GAPS = 2

/**
 * A pulse code's long gap: the longest length that recurs among its gaps (gaps within 20% of each other, a group
 * holding at least 10% of them). The few rests between repeats recur too seldom to count. 0 when none does.
 */
fun longGap(spaces: DoubleArray): Double {
    if (spaces.size < 4) return 0.0
    val s = spaces.copyOf(); s.sort()
    var best = 0.0
    var i = 0
    while (i < s.size) {
        var j = i; var sum = 0.0
        while (j < s.size && s[j] <= s[i] * 1.2) { sum += s[j]; j++ }
        if (j - i >= s.size * 0.1) best = sum / (j - i)
        i = j
    }
    return best
}

/** How each mark and the gap after it measure, for telling the pulse codings apart. */
private class PairStats(val marks: DoubleArray, val spaces: DoubleArray, val periods: DoubleArray)

private fun pairStats(frames: List<FrameRuns>): PairStats {
    val marks = DoubleBuf(); val spaces = DoubleBuf(); val periods = DoubleBuf()
    for (f in frames) {
        val r = f.runs
        for (i in r.indices) {
            if (!r[i].hi) continue
            marks.add(r[i].n.toDouble())
            if (i + 1 < r.size) { spaces.add(r[i + 1].n.toDouble()); periods.add((r[i].n + r[i + 1].n).toDouble()) }
        }
    }
    return PairStats(marks.toArray(), spaces.toArray(), periods.toArray())
}

private fun cv(v: DoubleArray): Double {
    if (v.size < 2) return 1.0
    val m = v.sum() / v.size
    var s = 0.0; for (x in v) s += (x - m) * (x - m)
    return sqrt(s / v.size) / m
}
/**
 * Whether most of a set of periods are one length: 85% of them within 15% of the median. Robust to the few long gaps
 * (a frame's sync) that a plain spread measure would let swamp a steady pulse-width code.
 */
private fun steady(v: DoubleArray): Boolean {
    if (v.size < 4) return false
    val m = v.sorted()[v.size / 2]
    return v.count { abs(it - m) <= 0.15 * m } >= 0.85 * v.size
}
/** Two widths, each at least 15% of the whole, the longer at least 1.5 times the shorter. */
private fun twoWidths(v: DoubleArray): Boolean {
    if (v.size < 4) return false
    val t = twoMeans(v)
    return t.b >= t.a * 1.5 && t.share >= 0.15 && t.share <= 0.85
}

/** Which line coding fits the runs, measured against symbol `u` (samples). */
fun codingOf(frames: List<FrameRuns>, u: Double): Coding {
    val ps = pairStats(frames)
    if (twoWidths(ps.marks) && steady(ps.periods)) return Coding.PWM
    var one = 0; var two = 0; var all = 0
    for (f in frames) for (r in f.runs) { val k = Math.round(r.n / u); all++; if (k <= 1) one++ else if (k == 2L) two++ }
    // (a frame that is mostly preamble is nearly all double runs: a couple of single ones are enough)
    if (all >= 8 && (one + two).toDouble() / all >= 0.95 && two.toDouble() / all >= 0.08 && one >= 2) return Coding.Manchester
    if (ps.marks.size >= 4 && cv(ps.marks) < 0.2 && twoWidths(ps.spaces)) return Coding.PPM
    return Coding.NRZ
}

/** The bits of one frame. */
fun decodeFrame(runs: List<Run>, coding: Coding, u: Double, marks: TwoMeans, spaces: TwoMeans): String =
    decodeSpans(runs, 0, coding, u, marks, spaces).bits

/** A frame's bits and where each one lies (two samples per bit: [start, end)). */
class Spans(val bits: String, val spans: IntArray)

/** A growable list of ints without boxing. */
internal class IntBuf(cap: Int = 64) {
    var a = IntArray(max(1, cap)); private set
    var size = 0; private set
    fun add(x: Int) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = x }
    operator fun get(i: Int) = a[i]
    fun toArray(): IntArray = a.copyOf(size)
    fun clear() { size = 0 }
}

/**
 * The bits of one frame and where each one lies: the frame's first run starts at sample `at`. NRZ splits each run
 * into its whole symbols; a Manchester bit is its two halves; a pulse-width or pulse-position bit runs from its
 * mark to the start of the next.
 */
fun decodeSpans(runs: List<Run>, at: Int, coding: Coding, u: Double, marks: TwoMeans, spaces: TwoMeans): Spans {
    val bits = StringBuilder()
    val spans = IntBuf()
    if (coding == Coding.NRZ || coding in HALF_BIT_CODINGS) {
        val half = StringBuilder()
        val hs = IntBuf()
        var pos = at.toDouble()
        for (r in runs) {
            val k = max(1L, Math.round(r.n / u)).toInt()
            for (j in 0 until k) { half.append(if (r.hi) '1' else '0'); hs.add(jsRound(pos + j * r.n.toDouble() / k)); hs.add(jsRound(pos + (j + 1) * r.n.toDouble() / k)) }
            pos += r.n
        }
        if (coding == Coding.NRZ) return Spans(half.toString(), hs.toArray())
        if (coding != Coding.Manchester) return pairDecode(half.toString(), hs.toArray(), coding)
        // Pairs of half bits: high then low is 1, low then high is 0. Which half bit a pair starts on (the phase) is the
        // one that makes more of the frame's pairs valid: a run of equal bits reads validly on both phases, and read on
        // the wrong one it comes out inverted, so picking it from the start (as a greedy reader does) can get a whole
        // copy wrong. A pair that is neither is skipped; the phase only moves when the other phase reads cleanly for
        // the next four pairs and this one does not, a real half-bit slip.
        fun ok(i: Int) = i + 1 < half.length && half[i] != half[i + 1]
        var v0 = 0; var v1 = 0
        var j = 0
        while (j + 1 < half.length) { if (ok(j)) v0++; if (ok(j + 1)) v1++; j += 2 }
        fun clean(i: Int): Int { var n = 0; for (k in 0 until 4) if (ok(i + 2 * k)) n++; return n }
        var i = if (v1 > v0) 1 else 0
        while (i + 1 < half.length) {
            if (ok(i)) { bits.append(if (half[i] == '1') '1' else '0'); spans.add(hs[2 * i]); spans.add(hs[2 * i + 3]); i += 2; continue }
            if (clean(i + 1) == 4 && clean(i) < 3) i += 1 else i += 2
        }
        return Spans(bits.toString(), spans.toArray())
    }
    val starts = IntArray(runs.size)
    var pos = at
    for (k in runs.indices) { starts[k] = pos; pos += runs[k].n }
    if (coding == Coding.PWM) {
        val mid = (marks.a + marks.b) / 2
        for (i in runs.indices) {
            if (!runs[i].hi) continue
            bits.append(if (runs[i].n > mid) '1' else '0')
            spans.add(starts[i]); spans.add(if (i + 1 < runs.size) starts[i + 1] + runs[i + 1].n else starts[i] + runs[i].n)
        }
        return Spans(bits.toString(), spans.toArray())
    }
    // PPM: the gap after each mark, the last mark ending the frame
    val mid = (spaces.a + spaces.b) / 2
    for (i in 0 until runs.size - 1) {
        if (!runs[i].hi) continue
        bits.append(if (runs[i + 1].n > mid) '1' else '0')
        spans.add(starts[i]); spans.add(starts[i + 1] + runs[i + 1].n)
    }
    return Spans(bits.toString(), spans.toArray())
}

/**
 * The codings read from half bits in pairs, other than Manchester (which keeps its own reader, above). The phase
 * (which half bit a pair starts on) is the one that breaks the code's rule least often:
 *  - differential Manchester: every bit changes level in its middle; a 0 also changes at its start, a 1 does not;
 *  - biphase mark (FM1): every bit changes level at its start; a 1 also changes in its middle;
 *  - biphase space (FM0): every bit changes level at its start; a 0 also changes in its middle;
 *  - Miller (delay modulation): a 1 changes level in its middle; a 0 does not, but two 0s in a row change between
 *    them. Read on the wrong phase it is still valid Miller, so its phase is not guessed: the frame's first mark
 *    starts a bit.
 * Before the first bit the line is taken to have been low (a frame starts on a mark).
 */
private fun pairDecode(half: String, hs: IntArray, coding: Coding): Spans {
    val n = half.length
    fun at(i: Int) = if (i < 0) '0' else half[i]
    fun mid(i: Int) = i + 1 < n && half[i] != half[i + 1]
    fun edge(i: Int) = at(i - 1) != half[i]
    fun bad(p: Int): Int {
        var v = 0
        var i = p
        while (i + 1 < n) {
            if (coding == Coding.DiffManchester && !mid(i)) v++
            else if ((coding == Coding.BiphaseMark || coding == Coding.BiphaseSpace) && i > 0 && !edge(i)) v++
            else if (coding == Coding.Miller && i > 0 && edge(i) && (mid(i) || (i >= 2 && mid(i - 2)))) v++
            i += 2
        }
        return v
    }
    // Miller reads as well on either phase: the frame's first mark starts a bit
    val p = if (coding != Coding.Miller && bad(1) < bad(0)) 1 else 0
    val bits = StringBuilder()
    val spans = IntBuf()
    var i = p
    while (i + 1 < n) {
        val m = mid(i)
        bits.append(when (coding) { Coding.DiffManchester -> if (edge(i)) '0' else '1'; Coding.BiphaseSpace -> if (m) '0' else '1'; else -> if (m) '1' else '0' })
        spans.add(hs[2 * i]); spans.add(hs[2 * i + 3])
        i += 2
    }
    return Spans(bits.toString(), spans.toArray())
}

/** Math.round as JavaScript does it (halves up), so spans land on the same samples as the web's. */
private fun jsRound(x: Double): Int = Math.floor(x + 0.5).toInt()

/**
 * How many leading bits to drop so a frame's sync word starts on a byte boundary: when the frame opens with a
 * training run (1010…, at least 16 bits, starting in its first 8), the sync is taken to start at the bit that breaks
 * the run (…10101 1101…: the Land Rover's D3 starts at the repeated 1, as align() reads it), and the bits before it
 * are trimmed to a whole number of bytes. Frames without one are left alone.
 */
fun syncTrim(bits: String): Int {
    var s = 0
    while (s < 8 && s < bits.length) {
        var e = s + 1
        while (e < bits.length && bits[e] != bits[e - 1]) e++
        if (e - s < 16 || e >= bits.length) { s++; continue }
        return e % 8
    }
    return 0
}

/** Bits as hex, four to a digit, the last digit padded with zeros on the right. */
fun bitsToHex(bits: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < bits.length) { out.append(Integer.toHexString(bits.substring(i, min(bits.length, i + 4)).padEnd(4, '0').toInt(2)).uppercase(Locale.US)); i += 4 }
    return out.toString()
}
/** Bits as text, eight to a character; anything unprintable shows as a dot. */
fun bitsToAscii(bits: String): String {
    val out = StringBuilder()
    var i = 0
    while (i + 8 <= bits.length) { val c = bits.substring(i, i + 8).toInt(2); out.append(if (c in 0x20 until 0x7f) c.toChar() else '.'); i += 8 }
    return out.toString()
}

/** The burst's signal to read for a modulation: the envelope, the discriminator, or (phase keying) the Costas line. */
fun signalOf(mod: Mod, env: ShortArray, fm: ShortArray, line: ShortArray? = null): ShortArray =
    if (isFm(mod)) fm else if (isPsk(mod) && line != null) line else env

private fun f1(x: Double) = String.format(Locale.US, "%.1f", x)

/**
 * Read one burst. `rate` is the stream's sample rate; `n` how many samples it holds. `iq`, the burst's own samples,
 * is only needed to tell and read phase keying (BPSK, DBPSK); without it those are never worked out.
 */
fun analyze(env: ShortArray, fm: ShortArray, n: Int, rate: Double, o: Overrides = Overrides(), iq: ByteArray? = null): Analysis {
    val usPer = 1e6 / rate
    val noise = o.noise ?: noiseOf(env, n, rate)
    val on = carrierOf(env, n, noise)
    var from = 0; var to = n
    while (from < n && !on[from]) from++
    while (to > from && !on[to - 1]) to--
    if (o.from != null) from = max(0, min(n, Math.round(o.from).toInt()))
    if (o.to != null) to = max(from, min(n, Math.round(o.to).toInt()))
    fun empty(why: String) = Analysis(
        o.mod ?: Mod.OOK, Mod.OOK, o.symUs ?: 0.0, 0.0, o.thr ?: 0.5, 0.5,
        o.coding ?: Coding.NRZ, Coding.NRZ, o.invert, 0.0, 0.0, 0.0, from, to, emptyList(), emptyList(), 0.0, 0.0,
        why)
    if (to - from < 8) return empty("no carrier above the noise")
    // a steady carrier that only flickers over the carrier threshold reads as nothing keyed (see steadyCarrier)
    if (o.mod == null && steadyCarrier(env, on, from, to, noise)) return empty("a steady carrier, nothing keyed")

    // the envelope and the discriminator, measured where the carrier is up; the discriminator away from the edges of
    // each mark, where it swings in from the noise
    val envOn = DoubleBuf(to - from); val fmOn = DoubleBuf(to - from)
    val innerAt = BooleanArray(n)
    var offN = 0; var edges = 0
    for (i in from until to) {
        if (!on[i]) { offN++; continue }
        envOn.add(env[i].toDouble())
        if (i > 0 && !on[i - 1]) edges++
        var inner = true
        var dd = -INNER
        while (dd <= INNER && inner) { val j = i + dd; if (j < from || j >= to || !on[j]) inner = false; dd++ }
        if (inner) { innerAt[i] = true; fmOn.add(fm[i].toDouble()) }
    }
    val span = to - from
    val offFrac = offN.toDouble() / span
    val envT = twoMeans(envOn.a, envOn.size); val fmT = twoMeans(fmOn.a, fmOn.size)
    val fmSpread = fmT.b - fmT.a
    val fskLike = fmOn.size >= 32 && fmSpread > (o.fskMin ?: MIN_FSK_SPREAD.toDouble()) && fmSpread > 2 * fmT.sd && fmT.share > 0.1 && fmT.share < 0.9
    val askLike = envOn.size >= 32 && envT.a > 0 && envT.a / envT.b > 0.15 && envT.a / envT.b < 0.75 && (envT.b - envT.a) > 3 * envT.sd && envT.share > 0.1 && envT.share < 0.9
    val ookLike = offFrac >= 0.1 && edges >= 3
    // FSK switches tones far more often than the carrier stops; an OOK burst does the opposite
    // Tone changes counted only well inside the carrier, with the slicer's hysteresis: an on-off keyed transmitter
    // pulls its frequency as each mark keys up, and those spikes at the edges are not a second tone. FSK changes tone
    // many times inside each stretch of carrier; OOK hardly ever does.
    var fmEdges = 0
    if (fskLike) {
        val t = (fmT.a + fmT.b) / 2; val h = fmSpread * 0.15
        var l = 0
        for (i in from until to) {
            if (!innerAt[i]) continue
            val x = if (fm[i] > t + h) 1 else if (fm[i] < t - h) -1 else 0
            if (x != 0 && x != l) { if (l != 0) fmEdges++; l = x }
        }
    }
    // BPSK: only looked for when nothing else is keyed, so every on-off and two-tone burst reads as it always has
    var pskFreq: Double? = null
    fun pskOf(): Double { pskFreq?.let { return it }; val f = pskDetect(iq!!, from, to).freq; pskFreq = f; return f }
    var line: ShortArray? = null
    fun lineOf(): ShortArray { line?.let { return it }; val l = costas(iq!!, n, from, to, pskOf()); line = l; return l }
    // the line sliced as a given modulation: the two levels, where to cut, and the runs
    val minRun = max(2, Math.round(12 / usPer).toInt())
    class Sliced(val lo: Double, val hi: Double, val thrAuto: Double, val thr: Double, val cut: Double, val runs: List<Run>)
    fun sliceAs(m: Mod, thrO: Double?): Sliced {
        var lo: Double; var hi: Double
        var sig = signalOf(m, env, fm)
        if (m == Mod.FSK || m == Mod.FSK4) { lo = fmT.a; hi = fmT.b }
        else if (m == Mod.ASK) { lo = envT.a; hi = envT.b }
        else if (isPsk(m) && iq != null) {
            sig = lineOf()
            val v = DoubleBuf(to - from)
            for (i in from until to) if (innerAt[i]) v.add(sig[i].toDouble())
            val t2 = twoMeans(v.a, v.size); lo = t2.a; hi = t2.b
        }
        else {
            lo = noise
            hi = markLevel(envOn.a, envOn.size, noise)
            if (envT.share < 0.9 && askLike) hi = envT.b
        }
        if (hi <= lo) hi = lo + 1
        // halfway between the levels: the smoothed envelope rises and falls through it at the same delay, so widths
        // come out true however strong the burst
        val thrAuto = 0.5
        val thr = thrO ?: thrAuto
        val cut = lo + thr * (hi - lo)
        // FSK noise rides around the middle of the two tones, so it gets the key slicer's wider band; an OOK cut sits
        // near the noise, and a band that wide would reach below it
        val fmLike = m == Mod.FSK || m == Mod.FSK4 || isPsk(m)
        val hyst = (hi - lo) * (if (fmLike) 0.12 else 0.08)
        val runs = deglitch(sliceRuns(sig, from, to, cut, hyst, if (fmLike) on else null), minRun)
        return Sliced(lo, hi, thrAuto, thr, cut, runs)
    }
    // When more than one reading is plausible, each is sliced and the one whose pulses come out regular (whole numbers
    // of one symbol) wins: noise sliced as a second "tone" gives a scatter of tiny runs, a real code does not. This is
    // what keeps a weak on-off sensor, whose discriminator wanders a few kHz, from reading as FSK at a 6 µs symbol.
    val cands = ArrayList<Mod>()
    if (fskLike && fmEdges >= max(8, 2 * edges)) cands.add(Mod.FSK)
    if (ookLike) cands.add(Mod.OOK)
    if (askLike) cands.add(Mod.ASK)
    if (cands.isEmpty() && fskLike) cands.add(Mod.FSK)
    var modAuto = cands.firstOrNull() ?: Mod.OOK
    if (cands.size > 1) {
        var best = -1.0
        for (m in cands) { val sc = regularity(sliceAs(m, null).runs, usPer); if (sc > best + 0.02) { best = sc; modAuto = m } }
    }
    // four tones where two were expected: 4FSK
    val four = if (modAuto == Mod.FSK) fourLevels(fmOn.toArray()) else null
    if (four != null) modAuto = Mod.FSK4
    if (cands.isEmpty() && iq != null && pskDetect(iq, from, to).psk) modAuto = Mod.BPSK
    fun hz(v: Double) = (v / FM_SCALE) * rate / (2 * PI)
    val why = if (modAuto == Mod.BPSK) "a steady carrier whose square shows a line, phase keyed, carrier ${f1(hz(FM_SCALE * 2 * PI * pskOf()) / 1e3)} kHz"
        else if (cands.isEmpty()) "a plain carrier: nothing keyed"
        else if (modAuto == Mod.FSK4) "four tones ${four!!.joinToString(" / ") { f1(hz(it) / 1e3) }} kHz"
        else if (modAuto == Mod.FSK) "two tones ${f1(hz(fmSpread) / 1e3)} kHz apart"
        else if (modAuto == Mod.OOK) "carrier keyed on and off (${Math.round(offFrac * 100)}% off)"
        else "two levels, the lower ${Math.round(envT.a / envT.b * 100)}% of the upper"
    var mod = o.mod ?: modAuto
    if (isPsk(mod) && iq == null) mod = Mod.OOK

    if (mod == Mod.FSK4) return read4(o, env, fm, n, rate, from, to, on, fmOn.toArray(), modAuto, why, fskLike)

    val sl = sliceAs(mod, o.thr)
    val lo = sl.lo; val hi = sl.hi; val thrAuto = sl.thrAuto; val thr = sl.thr; val cut = sl.cut; val runs = sl.runs

    // symbol, frames and coding
    fun gapOf(x: Double) = max(x * GAP_SYMBOLS, 12.0)
    val symSet = o.symUs != null && o.symUs != 0.0
    var uAuto = symbolOf(runs)
    var frames0 = framesOf(runs, gapOf(if (symSet) o.symUs!! / usPer else uAuto))
    // refined on the frames that read in whole symbols: a receiver's weak image of another hop caught in the same
    // burst (16 dB down) slices to noise, which pulls the refinement off; a weak copy of the data still counts
    val fit0 = fitFrames(frames0, uAuto)
    if (fit0.size < frames0.size) {
        uAuto = refineSymbol(fit0.flatMap { f -> f.runs.drop(1).map { it.n } }.toIntArray(), uAuto)
        if (!symSet) frames0 = framesOf(runs, gapOf(uAuto))
    }
    val symAuto = uAuto * usPer
    val u = if (symSet) o.symUs!! / usPer else uAuto
    // the coding from the frames that read in whole symbols (a weak copy of the data counts, the image's noise does not)
    val codingAuto = if (isPsk(mod)) Coding.NRZ else if (frames0.isNotEmpty()) codingOf(fitFrames(frames0, u), u) else Coding.NRZ
    val coding = o.coding ?: codingAuto
    // a pulse code's repeats part on a rest over twice its long gap, even one under 20 symbols (an Acurite's 9 ms
    // rest between copies of its word is 19 of its 488 us marks)
    if (coding == Coding.PPM || coding == Coding.PWM) {
        val lg = longGap(pairStats(frames0).spaces)
        if (lg > 0 && REST_GAPS * lg < gapOf(u)) frames0 = framesOf(runs, max(REST_GAPS * lg, 12.0))
    }
    val ps = pairStats(frames0)
    val mk = twoMeans(ps.marks); val sp = twoMeans(ps.spaces)
    val frames = ArrayList<Frame>()
    for (f in frames0) {
        val dd = decodeSpans(f.runs, from + f.start, coding, u, mk, sp)
        var bits = dd.bits
        var spansAll = dd.spans
        // DBPSK: the bits are the phase changes between symbols
        if (mod == Mod.DBPSK) { bits = differential(bits); spansAll = if (spansAll.size >= 2) spansAll.copyOfRange(2, spansAll.size) else IntArray(0) }
        if (o.invert) bits = invertBits(bits)
        // copies of one frame often carry a few more or fewer training bits; trimmed so the sync starts on a byte,
        // every copy reads as the same hex
        val cut = syncTrim(bits)
        bits = bits.substring(cut)
        if (bits.length < MIN_FRAME_BITS) continue
        if (o.whiten != null) bits = dewhiten(bits, o.whiten, o.whitenFrom ?: whitenStart(bits))
        val len = f.runs.sumOf { it.n }
        val spans = if (2 * cut <= spansAll.size) spansAll.copyOfRange(2 * cut, spansAll.size) else IntArray(0)
        frames.add(Frame(if (spans.isNotEmpty()) spans[0] else from + f.start, from + f.start + len, bits, spans))
    }
    val period = if (ps.periods.isNotEmpty()) ps.periods.copyOf().also { it.sort() }[ps.periods.size shr 1] else 2 * u
    val baud = if (coding in HALF_BIT_CODINGS) rate / (2 * u) else if (coding == Coding.NRZ) rate / u else rate / period
    val shiftHz = if (mod == Mod.FSK) abs(hi - lo) / FM_SCALE * rate / (2 * PI) else 0.0
    val gauss = mod == Mod.FSK && gaussian(fm, innerAt, from, to, lo, hi, u)
    val psk = isPsk(mod) && line != null
    return Analysis(mod, modAuto, u * usPer, symAuto, thr, thrAuto, coding, codingAuto, o.invert, lo, hi, cut, from, to, runs, frames, baud, shiftHz, why,
        gauss, null, if (psk) line else null, if (psk) hz(FM_SCALE * 2 * PI * pskOf()) else null, fskLike)
}

/** Every bit the other way up. */
private fun invertBits(bits: String): String = buildString(bits.length) { for (c in bits) append(if (c == '0') '1' else if (c == '1') '0' else c) }

/**
 * Four tones: the discriminator's values in four clusters (four-means from the 12.5/37.5/62.5/87.5 percentiles),
 * each holding at least 8% of the values, evenly spaced (each gap within 0.6 to 1.6 times the mean gap), every gap
 * at least 3 times the widest cluster's spread, and two clusters plainly not enough (the two-means spread over a
 * quarter of the range), and the middle two dwelt on: the median run (of 3 samples or more) at each middle tone at
 * least 0.4 of the longer of the outer two tones' median run.
 * Null when not.
 */
fun fourLevels(v: DoubleArray): DoubleArray? {
    val n = v.size
    if (n < 64) return null
    val s = v.copyOf(); s.sort()
    var c = doubleArrayOf(0.125, 0.375, 0.625, 0.875).map { q -> s[Math.floor(n * q).toInt()] }.toDoubleArray()
    fun assign(x: Double): Int { var k = 0; for (j in 1 until 4) if (abs(x - c[j]) < abs(x - c[k])) k = j; return k }
    for (it in 0 until 16) {
        val sum = DoubleArray(4); val cnt = IntArray(4)
        for (i in 0 until n) { val k = assign(s[i]); sum[k] += s[i]; cnt[k]++ }
        val c2 = DoubleArray(4) { k -> if (cnt[k] != 0) sum[k] / cnt[k] else c[k] }
        if ((0 until 4).all { c2[it] == c[it] }) break
        c = c2
    }
    c.sort()
    val cnt = IntArray(4); val ss = DoubleArray(4)
    for (i in 0 until n) { val k = assign(s[i]); cnt[k]++; ss[k] += (s[i] - c[k]) * (s[i] - c[k]) }
    if (cnt.any { it < n * 0.08 }) return null
    var sd = 0.0
    for (k in 0 until 4) sd = max(sd, sqrt(ss[k] / cnt[k]))
    val gaps = doubleArrayOf(c[1] - c[0], c[2] - c[1], c[3] - c[2]); val mg = (c[3] - c[0]) / 3
    if (gaps.any { g -> g < 0.6 * mg || g > 1.6 * mg || g < 3 * sd }) return null
    val t2 = twoMeans(v)
    if (t2.sd < 0.25 * (c[3] - c[0]) / 2) return null
    // the middle tones must be dwelt on, as the outer ones are: a Gaussian-filtered two-tone signal passes through the
    // middle on every change but never rests there
    val dwell = Array(4) { ArrayList<Int>() }
    var k0 = -1; var run = 0
    for (i in 0 until n) {
        val k = assign(v[i])
        if (k == k0) run++ else { if (k0 >= 0) dwell[k0].add(run); k0 = k; run = 1 }
    }
    if (k0 >= 0) dwell[k0].add(run)
    // the median run at each middle tone at least 0.4 of the outer tones' (runs under 3 samples left out: passing
    // through on the way between the outer tones leaves only those). A Gaussian-filtered two-tone signal rests in the
    // middle only briefly, at the top of an isolated bit.
    fun med(a: List<Int>): Int { val b = a.filter { it >= 3 }.sorted(); return if (b.isNotEmpty()) b[b.size shr 1] else 0 }
    if (min(med(dwell[1]), med(dwell[2])) < 0.4 * max(med(dwell[0]), med(dwell[3]))) return null
    return c
}

/**
 * GFSK: the samples inside the carrier caught between the tones (25% to 75% of the way across), per tone change,
 * number at least 0.15 of a symbol and 4 samples. Hard-keyed FSK crosses in a few samples (the channel filter's
 * own settling); a Gaussian filter spreads each change over a good part of a symbol.
 */
private fun gaussian(fm: ShortArray, inner: BooleanArray, from: Int, to: Int, lo: Double, hi: Double, u: Double): Boolean {
    val a = lo + 0.25 * (hi - lo); val b = lo + 0.75 * (hi - lo); val t = (lo + hi) / 2; val h = (hi - lo) * 0.15
    var mid = 0; var changes = 0; var l = 0
    for (i in from until to) {
        if (!inner[i]) continue
        val x = fm[i].toDouble()
        if (x > a && x < b) mid++
        val s = if (x > t + h) 1 else if (x < t - h) -1 else 0
        if (s != 0 && s != l) { if (l != 0) changes++; l = s }
    }
    if (changes < 8) return false
    val per = mid.toDouble() / changes
    return per >= max(4.0, 0.15 * u)
}

/**
 * 4FSK, read as NRZ symbols of two bits each: every inner sample goes to its nearest tone, runs of one tone are
 * whole numbers of symbols (the symbol as for two tones, see symbolOf), and the tones low to high are 00 01 10 11.
 * Frames split where the carrier rests 20 symbols or more.
 */
private fun read4(o: Overrides, env: ShortArray, fm: ShortArray, n: Int, rate: Double, from: Int, to: Int, on: BooleanArray, fmOn: DoubleArray, modAuto: Mod, why: String, fskLike: Boolean = false): Analysis {
    val usPer = 1e6 / rate
    val lv = fourLevels(fmOn) ?: run { val t = twoMeans(fmOn); val d = (t.b - t.a) / 3; doubleArrayOf(t.a, t.a + d, t.a + 2 * d, t.b) }
    fun near(x: Double): Int { var k = 0; for (j in 1 until 4) if (abs(x - lv[j]) < abs(x - lv[k])) k = j; return k }
    // runs of one tone (or of no carrier, -1), glitches under 12 µs folded into the run before
    val minRun = max(2, Math.round(12 / usPer).toInt())
    val rawK = IntBuf(); val rawN = IntBuf()
    for (i in from until to) {
        val k = if (on[i]) near(fm[i].toDouble()) else -1
        if (rawK.size > 0 && rawK[rawK.size - 1] == k) rawN.a[rawN.size - 1]++ else { rawK.add(k); rawN.add(1) }
    }
    val rk = ArrayList<Int>(); val rn = ArrayList<Int>()
    for (j in 0 until rawK.size) {
        val k = rawK[j]; val m = rawN[j]
        if (m < minRun && rk.isNotEmpty()) { rn[rn.size - 1] += m; continue }
        if (rk.isNotEmpty() && rk[rk.size - 1] == k) rn[rn.size - 1] += m else { rk.add(k); rn.add(m) }
    }
    val runs = rk.indices.map { Run(rk[it] >= 2, rn[it]) }
    val uAuto = symbolOf(rk.indices.map { Run(it % 2 == 0, rn[it]) })
    val u = if (o.symUs != null && o.symUs != 0.0) o.symUs / usPer else uAuto
    val frames = ArrayList<Frame>()
    val bits = StringBuilder(); val spans = IntBuf(); var pos = from; var start = -1; var end = from
    fun close() {
        if (bits.length >= MIN_FRAME_BITS) {
            var b = if (o.invert) invertBits(bits.toString()) else bits.toString()
            if (o.whiten != null) b = dewhiten(b, o.whiten, o.whitenFrom ?: whitenStart(b))
            frames.add(Frame(start, end, b, spans.toArray()))
        }
        bits.setLength(0); spans.clear(); start = -1
    }
    val dibits = arrayOf("00", "01", "10", "11")
    for (j in rk.indices) {
        val k = rk[j]; val m = rn[j]
        if (k < 0) { if (m >= u * GAP_SYMBOLS) close(); pos += m; continue }
        val ks = max(1L, Math.round(m / u)).toInt()
        if (start < 0) start = pos
        for (q in 0 until ks) {
            val a = jsRound(pos + q * m.toDouble() / ks); val b = jsRound(pos + (q + 1) * m.toDouble() / ks); val mid = jsRound((a + b) / 2.0)
            bits.append(dibits[k])
            spans.add(a); spans.add(mid); spans.add(mid); spans.add(b)
        }
        pos += m; end = pos
    }
    close()
    val symUs = u * usPer
    return Analysis(Mod.FSK4, modAuto, symUs, uAuto * usPer, 0.5, 0.5, Coding.NRZ, Coding.NRZ, o.invert, lv[0], lv[3], (lv[1] + lv[2]) / 2, from, to, runs, frames,
        rate / u * 2, abs(lv[3] - lv[0]) / FM_SCALE * rate / (2 * PI), why, false, lv, fskLike = fskLike)
}

/**
 * The burst as levels and durations in microseconds, signed the way a Flipper RAW file is (positive high), from
 * the first mark to the last.
 */
fun pulsesUs(a: Analysis, rate: Double): List<Int> {
    val usPer = 1e6 / rate; val out = ArrayList<Int>()
    var started = false
    for (r in a.runs) {
        if (!started && !r.hi) continue
        started = true
        val us = max(1L, Math.round(r.n * usPer)).toInt()
        out.add(if (r.hi) us else -us)
    }
    while (out.isNotEmpty() && out[out.size - 1] < 0) out.removeAt(out.size - 1)
    return out
}

/** The pulse-length histogram: bins [binUs] wide, the marks' and the gaps' counts in each. */
class Histogram(val binUs: Double, val marks: IntArray, val spaces: IntArray)

/**
 * How long the marks and the gaps last, as URH draws it: run lengths in microseconds, binned. Bins are `binUs`
 * wide up to `maxUs`; anything longer goes in the last. The frame-ending rests are left out.
 */
fun histogram(a: Analysis, rate: Double, bins: Int = 48): Histogram {
    val usPer = 1e6 / rate
    val inner = (if (a.runs.size > 2) a.runs.subList(1, a.runs.size - 1) else emptyList()).filter { it.n * usPer < a.symUs * GAP_SYMBOLS }
    var maxUs = a.symUs * 6
    for (r in inner) maxUs = max(maxUs, r.n * usPer)
    maxUs *= 1.02
    val binUs = maxUs / bins
    val marks = IntArray(bins); val spaces = IntArray(bins)
    for (r in inner) { val i = min(bins - 1, Math.floor(r.n * usPer / binUs).toInt()); if (r.hi) marks[i]++ else spaces[i]++ }
    return Histogram(binUs, marks, spaces)
}
