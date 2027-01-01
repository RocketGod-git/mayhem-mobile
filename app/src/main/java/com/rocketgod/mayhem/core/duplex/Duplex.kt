package com.rocketgod.mayhem.core.duplex

import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.TxBands
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin

/*
 * The network analyzer a full-duplex radio makes possible: the transmitter puts out one tone, both LOs step across a
 * band together, and the receiver measures that same tone at every step. What sits between TX and RX is what gets
 * measured:
 * - THRU: a cable, filter, attenuator or amplifier from TX to RX. The trace is its gain (S21), after a CAL with a
 *   plain cable in its place.
 * - REFLECT: a return-loss bridge (or a directional coupler) between the ports and an antenna. The trace is the
 *   return loss, and from it the SWR, after a CAL with the bridge's test port open.
 * - LOOP: the chip's own digital loopback, nothing on the air: proves the path end to end, flat by construction.
 *
 * The tone is a CW carrier [TONE_OFFSET] above both LOs, so it stays clear of the DC leak, and the transmitter and
 * receiver share one sample clock, so it lands exactly in one Goertzel bin.
 *
 * Samples arrive as the engine takes them: unsigned eight-bit I/Q, offset by 128.
 * Twin of web/src/duplex.ts.
 */

enum class DuplexMode { THRU, REFLECT, LOOP, MOTION }

/** Where the tone sits above the LOs (the transmit generators' digital offset). */
const val TONE_OFFSET = 100_000
/** The receive rate a sweep runs at: above the AD936x's 2.083 Msps floor, so no decimation, and light enough on USB 2.0
 *  that transmit and receive both flow whole. */
const val SWEEP_RATE = 2_500_000

class SweepPoint(val hz: Long, val db: Double)

/** What the radio offers a sweep (a PlutoSdr). */
interface SweepRadio {
    val blocksOut: Long
    /** Both LOs to [hz], blocking until they have landed; returns the block count then. */
    fun tuneBoth(hz: Long): Long
}

/**
 * Tone power in dB full scale over [n] complex samples of an eight-bit I/Q block, at [hz] off center: a Goertzel on I
 * and Q together (one complex bin), so a tone above center and its image below read apart.
 */
fun tonePowerDb(b: ByteArray, len: Int, rate: Double, hz: Double, n: Int = len shr 1): Double {
    val w = -2 * PI * hz / rate
    var re = 0.0; var im = 0.0; var cr = 1.0; var ci = 0.0
    val sr = cos(w); val si = sin(w)
    val nn = min(n, len shr 1)
    for (k in 0 until nn) {
        val x = (b[2 * k].toInt() and 0xff) - 128; val y = (b[2 * k + 1].toInt() and 0xff) - 128
        re += x * cr - y * ci; im += x * ci + y * cr
        val t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t
        if ((k and 1023) == 1023) { val m = hypot(cr, ci); cr /= m; ci /= m }   // keep the rotor on the unit circle
    }
    val a = hypot(re, im) / (max(1, nn) * 127.0)
    return 20 * log10(max(a, 1e-9))
}

/** Points [start] to [stop] Hz inclusive. */
fun sweepFreqs(start: Long, stop: Long, points: Int): LongArray {
    val n = max(2, points)
    return LongArray(n) { i -> (start + (stop - start).toDouble() * i / (n - 1)).roundToLong() }
}

/** A test for the steps a sweep leaves out: those whose tone lands in a protected band, unless they are allowed. */
fun sweepSkip(allowProtected: () -> Boolean): (Long) -> Boolean = { hz -> !allowProtected() && TxBands.blocked(hz + TONE_OFFSET) != null }

/** Where a sweep starts its tone: the first step it does not leave out, or null when it leaves out every step. */
fun sweepStart(freqs: LongArray, skip: (Long) -> Boolean): Long? = freqs.firstOrNull { !skip(it) }

/** The line that says which steps a sweep leaves out, by the protected bands their tones land in ("" for none). */
fun leftOutNote(left: List<Long>): String {
    if (left.isEmpty()) return ""
    val names = left.mapNotNull { TxBands.blocked(it + TONE_OFFSET)?.name }.distinct()
    val named = if (names.size > 3) "${names.take(3).joinToString(", ")} and ${names.size - 3} more" else names.joinToString(", ")
    return "${if (left.size == 1) "1 step in a protected band" else "${left.size} steps in protected bands"} left out ($named). Allow protected bands in Settings to include them."
}

/** Return loss (positive dB) to SWR. */
fun swrFromRl(rlDb: Double): Double {
    val g = 10.0.pow(-abs(rlDb) / 20)
    return if (g >= 0.999) Double.POSITIVE_INFINITY else (1 + g) / (1 - g)
}

/** A point of a sweep as the plot reads it (dB, or dB against the reference). */
class SweepValue(val hz: Long, val v: Double)

/** Where a level crosses [lvl] between two points, by straight-line interpolation. */
private fun cross(a: SweepValue, b: SweepValue, lvl: Double): Double {
    if (a.v == b.v) return (a.hz + b.hz) / 2.0
    return a.hz + (lvl - a.v) / (b.v - a.v) * (b.hz - a.hz)
}

class Passband(val peakHz: Long, val peakDb: Double, val loHz: Double?, val hiHz: Double?)

/**
 * THRU: the passband around the strongest point, to where it falls [drop] dB (3 by default). An edge the band runs out
 * before is null: the passband is wider than what was swept on that side.
 */
fun passband(pts: List<SweepValue>, drop: Double = 3.0): Passband? {
    val v = pts.filter { it.v.isFinite() }
    if (v.size < 3) return null
    var k = 0
    for (i in 1 until v.size) if (v[i].v > v[k].v) k = i
    val lvl = v[k].v - drop
    var loHz: Double? = null; var hiHz: Double? = null
    for (i in k downTo 1) if (v[i - 1].v < lvl) { loHz = cross(v[i - 1], v[i], lvl); break }
    for (i in k until v.size - 1) if (v[i + 1].v < lvl) { hiHz = cross(v[i], v[i + 1], lvl); break }
    return Passband(v[k].hz, v[k].v, loHz, hiHz)
}

class AntennaMatch(val bestHz: Long, val bestSwr: Double, val loHz: Double?, val hiHz: Double?, val inBand: Boolean)

/**
 * REFLECT (against an open-port reference): the antenna's best match and the span around it where SWR stays at or
 * under [limit] (2 by default). Return loss is the reflection's level below the reference, so lower is a better match.
 */
fun antennaMatch(pts: List<SweepValue>, limit: Double = 2.0): AntennaMatch? {
    val v = pts.filter { it.v.isFinite() }
    if (v.size < 3) return null
    var k = 0
    for (i in 1 until v.size) if (v[i].v < v[k].v) k = i
    val bestSwr = swrFromRl(-v[k].v)
    // SWR [limit] as return loss, then as the plot's level (a negative dB against the reference)
    val g = (limit - 1) / (limit + 1); val lvl = 20 * log10(g)
    if (v[k].v > lvl) return AntennaMatch(v[k].hz, bestSwr, null, null, false)
    var loHz: Double? = null; var hiHz: Double? = null
    for (i in k downTo 1) if (v[i - 1].v > lvl) { loHz = cross(v[i - 1], v[i], lvl); break }
    for (i in k until v.size - 1) if (v[i + 1].v > lvl) { hiHz = cross(v[i], v[i + 1], lvl); break }
    return AntennaMatch(v[k].hz, bestSwr, loHz, hiHz, true)
}

/**
 * Runs one sweep: for each frequency, both LOs there, then the tone measured over a block sampled wholly after the
 * move. [feed] is called with every receive block (on the radio's thread); [run] blocks its own thread.
 */
class NetSweep(private val radio: SweepRadio, private val rate: Int, private val settleBlocks: Int = 3, private val average: Int = 2) {
    @Volatile var running = false; private set
    /** The indexes the last run left out. */
    var skipped: List<Int> = emptyList(); private set
    @Volatile private var stopFlag = false
    private val lock = Any()
    private var waitFor = 0L
    private var got: CompletableFuture<Double>? = null
    private val acc = ArrayList<Double>()

    /** Every receive block, from the engine's IQ tap. */
    fun feed(b: ByteArray, len: Int) {
        synchronized(lock) {
            val g = got ?: return
            if (radio.blocksOut <= waitFor) return
            acc.add(tonePowerDb(b, len, rate.toDouble(), TONE_OFFSET.toDouble(), min(len shr 1, 16_384)))
            if (acc.size >= average) {
                val lin = acc.sumOf { 10.0.pow(it / 10) } / acc.size
                got = null; acc.clear()
                g.complete(10 * log10(lin))
            }
        }
    }

    fun stop() {
        stopFlag = true
        synchronized(lock) { val g = got; got = null; g?.complete(Double.NaN) }
    }

    /** [skip]: steps not to tune or measure. Each still gets a point with no value, so a whole sweep has one per step. */
    fun run(freqs: LongArray, skip: (Long) -> Boolean = { false }, onPoint: (SweepPoint, Int) -> Unit): List<SweepPoint> {
        running = true
        val points = ArrayList<SweepPoint>()
        val left = ArrayList<Int>()
        skipped = left
        var tuned = 0
        try {
            var i = 0
            while (i < freqs.size && !stopFlag) {
                if (skip(freqs[i])) {
                    val p = SweepPoint(freqs[i], Double.NaN)
                    points.add(p); left.add(i)
                    onPoint(p, i)
                    i++
                    continue
                }
                val mark = radio.tuneBoth(freqs[i])
                val f = CompletableFuture<Double>()
                synchronized(lock) {
                    // the first step also waits out the transmitter starting (its buffers on their way, about 0.2 s)
                    waitFor = mark + settleBlocks + (if (tuned++ == 0) 10 else 0)
                    acc.clear()
                    got = if (stopFlag) null else f
                }
                if (stopFlag) break
                val db = try { f.get(3000, TimeUnit.MILLISECONDS) } catch (e: Exception) {
                    synchronized(lock) { if (got === f) got = null }
                    Double.NaN
                }
                if (stopFlag) break
                val p = SweepPoint(freqs[i], db)
                points.add(p)
                onPoint(p, i)
                i++
            }
        } finally { running = false }
        return points
    }
}

/**
 * MOTION: a CW Doppler radar. The transmitter holds one tone; the receiver hears it straight across the board (the
 * leak) plus every echo off what is in front of the antennas. Both LOs lock to one reference, so the leak and the
 * echoes off still things sit still in phase; anything moving turns its echo's phase, at its Doppler frequency
 * (2 v / wavelength). The tone is mixed to zero and averaged down to [OUT_RATE] complex samples a second; the still
 * part (a slow average) is taken out, and what is left is motion: its trail is the orb, its spectrum the micro-Doppler.
 * Everything here runs on the radio's thread (feed, gap and the frames they make).
 */
class DopplerRadar(rate: Int, toneHz: Int, private val onFrame: (FloatArray) -> Unit, private val hop: Int = 50) {
    companion object {
        const val OUT_RATE = 1000
        /** The Doppler window: 512 samples at 1 kHz, about 2 Hz apart resolved (0.27 mph at 2450 MHz). */
        const val WIN = 512
        /** The spectrum's length: the window zero-padded to 2048, so the lines are drawn smooth at about 0.5 Hz a bin. */
        const val N = 2048
        /** The motion samples kept for the orb's trail (1.5 s). */
        const val TRAIL = 1500
    }

    private val m = max(1, Math.round(rate.toDouble() / OUT_RATE).toInt())
    private var cr = 1.0; private var ci = 0.0
    private val sr: Double; private val si: Double
    private var rn = 0
    private var ar = 0.0; private var ai = 0.0; private var n = 0
    private var mr = 0.0; private var mi = 0.0; private var primed = 0
    private val ringR = FloatArray(WIN)
    private val ringI = FloatArray(WIN)
    private var w = 0
    private var since = 0
    private val win = FloatArray(WIN) { i -> (0.5 - 0.5 * cos(2 * PI * i / (WIN - 1))).toFloat() }
    private val fr = FloatArray(N)
    private val fi = FloatArray(N)
    /** The orb: motion samples (I, Q interleaved), oldest first from [trailAt]. */
    val trail = FloatArray(TRAIL * 2)
    @Volatile var trailAt = 0; private set
    /** The level of what is still (the leak plus still echoes), dB full scale. */
    @Volatile var stillDb = -120.0; private set

    init {
        val wv = -2 * PI * toneHz / rate
        sr = cos(wv); si = sin(wv)
    }

    fun feed(b: ByteArray, len: Int) {
        val nn = len shr 1
        var cr = this.cr; var ci = this.ci; var ar = this.ar; var ai = this.ai; var k = this.n
        for (j in 0 until nn) {
            val x = (b[2 * j].toInt() and 0xff) - 128; val y = (b[2 * j + 1].toInt() and 0xff) - 128
            ar += x * cr - y * ci; ai += x * ci + y * cr
            val t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t
            if (++k == m) {
                this.cr = cr; this.ci = ci
                emit(ar / (m * 127.0), ai / (m * 127.0))
                ar = 0.0; ai = 0.0; k = 0
                if (++rn >= 64) { rn = 0; val mm = hypot(cr, ci); cr /= mm; ci /= mm }
            }
        }
        this.cr = cr; this.ci = ci; this.ar = ar; this.ai = ai; this.n = k
    }

    /*
     * The transmitter's and the receiver's LOs are two synthesizers: locked to one reference, but landing a few hertz
     * apart, so even the still echo turns slowly and would read as a steady speed. The strongest thing heard is still
     * (the leak across the board), so its turn is measured and taken off everything: what is left turning is motion.
     */
    private var pr = 0.0; private var pi = 0.0; private var wr = 0.0; private var wi = 0.0; private var rr = 1.0; private var ri = 0.0
    /** The TX to RX LO offset taken out, Hz. */
    val offsetHz: Double get() = atan2(wi, wr) * OUT_RATE / (2 * PI)

    /** Samples still to come before the Doppler window is whole again after a gap (0: whole). */
    private var holdoff = 0
    private var skipTurn = false

    /**
     * The radio dropped samples. A gap breaks the echo's phase, which would splash across every Doppler bin and read as
     * something fast: the window is let refill with whole samples before another spectrum is taken.
     */
    fun gap() {
        holdoff = WIN; skipTurn = true
        // a frame may already span the gap: forget its reading
        recent.clear(); excess = FloatArray(N)
        onBreak?.invoke()
    }

    private var sr2 = 0.0; private var si2 = 0.0
    private var lastOut: FloatArray? = null
    /** Told on every break, so a frame already drawn across it can be covered on the screen. */
    var onBreak: (() -> Unit)? = null
    /** Breaks seen in the echo itself (the tone dipped: a transmit buffer late, say), each handled as a gap. */
    @Volatile var breaks = 0; private set

    private fun emit(re0: Double, im0: Double) {
        // A late transmit buffer drops the tone to almost nothing, and the chop would splash across every Doppler bin.
        // A hand at the antennas can dim or cancel the still echo too, but not to near zero: only that is a break.
        if (primed > 300 && hypot(re0, im0) < 0.15 * hypot(mr, mi)) {
            if (holdoff == 0) breaks++
            gap()
            return
        }
        // the turn from the last sample, averaged over a few seconds (the leak dominates it); not across a gap
        val dr = re0 * pr + im0 * pi; val di = im0 * pr - re0 * pi
        pr = re0; pi = im0
        val b = if (skipTurn) 0.0 else if (primed < 200) 0.05 else if (primed < 1000) 0.003 else 0.0003
        skipTurn = false
        wr += b * (dr - wr); wi += b * (di - wi)
        // turn back by the running total of that offset
        val mg = hypot(wr, wi)
        if (mg > 0) {
            val ur = wr / mg; val ui = wi / mg
            val t = rr * ur + ri * ui; ri = ri * ur - rr * ui; rr = t
            val nr = hypot(rr, ri); rr /= nr; ri /= nr
        }
        val re = re0 * rr - im0 * ri; val im = re0 * ri + im0 * rr
        // the still part: a half-second average, primed fast so the first second is not all "motion"
        val a = if (primed < 200) 0.05 else 0.002
        primed++
        mr += a * (re - mr); mi += a * (im - mi)
        stillDb = 20 * log10(max(1e-9, hypot(mr, mi)))
        val zr = re - mr; val zi = im - mi
        ringR[w] = zr.toFloat(); ringI[w] = zi.toFloat(); w = (w + 1) % WIN
        val t = trailAt
        // the orb's trail is smoothed to what bodies do (under about 50 Hz); the spectrum keeps every sample
        sr2 += 0.15 * (zr - sr2); si2 += 0.15 * (zi - si2)
        trail[2 * t] = sr2.toFloat(); trail[2 * t + 1] = si2.toFloat(); trailAt = (t + 1) % TRAIL
        if (holdoff > 0) {
            // the window refills after a gap: the last clean frame is shown again meanwhile, so the waterfall keeps moving
            holdoff--
            if (++since >= hop) { since = 0; lastOut?.let { onFrame(it) } }
            return
        }
        if (++since >= hop && primed > WIN) { since = 0; spectrum() }
    }

    /** The Doppler spectrum of the last N motion samples, dB, zero Doppler in the middle (receding left, toward right). */
    private fun spectrum() {
        for (i in 0 until WIN) { val j = (w + i) % WIN; fr[i] = ringR[j] * win[i]; fi[i] = ringI[j] * win[i] }
        java.util.Arrays.fill(fr, WIN, N, 0f); java.util.Arrays.fill(fi, WIN, N, 0f)
        Dsp.fft(fr, fi)
        val out = FloatArray(N)
        val ll = (WIN * WIN).toDouble()
        for (i in 0 until N) {
            val j = (i + N / 2) % N
            out[i] = (10 * log10(max(1e-20, (fr[j] * fr[j] + fi[j] * fi[j]) / ll))).toFloat()
        }
        // what is usual in each Doppler bin (the still echo's skirt of phase noise, any steady hum), learned over a few
        // seconds; motion is what rises over it
        val lin = FloatArray(N) { i -> 10.0.pow(out[i] / 10.0).toFloat() }
        recent.add(lin); if (recent.size > 3) recent.removeAt(0)
        val bgv = bg ?: lin.copyOf().also { bg = it }
        // learned fast for the first two seconds, then slowly (about five seconds)
        val settling = frames < 40
        frames++
        val ex = FloatArray(N)
        for (i in 0 until N) {
            var mm = 0.0
            for (r in recent) mm += r[i]
            mm /= recent.size
            ex[i] = (10 * log10(mm / max(1e-30, bgv[i].toDouble()))).toFloat()
            // the usual is the average, learned slowly; a bin holding something over it (motion) does not learn it
            val a = if (settling) 0.1f else if (ex[i] > 6) 0f else 0.01f
            bgv[i] += a * (lin[i] - bgv[i])
        }
        excess = ex
        lastOut = out
        onFrame(out)
    }

    private var bg: FloatArray? = null
    private val recent = ArrayList<FloatArray>()
    @Volatile private var frames = 0
    /** The last frames' Doppler over the learned background, dB per bin (zero Doppler in the middle). */
    var excess = FloatArray(N); private set
    /** Whether the background has been learned (about two seconds), before which nothing reads as motion. */
    val settled: Boolean get() = frames > 40

    class Motion(val hz: Double, val overDb: Double)

    /** The strongest motion: the Doppler bin furthest over its background, Hz signed (positive: toward), and by how much. */
    fun motion(over: Double = 11.0): Motion {
        val mid = N / 2; val ex = excess; val p = recent.lastOrNull()
        val lobe = 2 * N / WIN
        // the furthest over its usual says whether anything moves; the strongest of the bins over [over] says how fast
        // (a line's shoulder can stand further over its usual than the line itself)
        var top = mid; var tv = Float.NEGATIVE_INFINITY; var best = -1; var bp = Float.NEGATIVE_INFINITY
        for (i in 0 until N) {
            if (abs(i - mid) <= lobe) continue   // the still echo's own line (its window's main lobe, about 2 Hz)
            if (ex[i] > tv) { tv = ex[i]; top = i }
            if (p != null && ex[i] >= over && p[i] > bp) { bp = p[i]; best = i }
        }
        if (best < 0) best = top
        return Motion((best - mid).toDouble() * OUT_RATE / N, if (settled) ex[best].toDouble() else 0.0)
    }
}
