package com.rocketgod.mayhem.core.hfdl

import com.rocketgod.mayhem.core.IqProcessor
import com.rocketgod.mayhem.core.PacketLog
import com.rocketgod.mayhem.core.ham.ChannelDecimator
import com.rocketgod.mayhem.core.ham.ComplexFirDecimator
import com.rocketgod.mayhem.core.ham.lowpassTaps
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/*
 * HFDL receiver: every HFDL channel inside the span decoded at once.
 *
 * The channels are cut out in two steps: channels close together share a group (one oscillator and decimator at the
 * radio's rate for the group), then each channel is mixed down to its carrier (1440 Hz above the assigned frequency),
 * decimated, resampled to 7200 samples a second (4 a symbol) and matched filtered.
 *
 * Each channel watches for the preamble's A sequence sent twice, by the phase steps from symbol to symbol (blind to a
 * carrier off by a few hundred hertz, which a radio's crystal easily is at HF). A burst found is taken whole and worked
 * on as a block: the carrier offset from the steps, then from the two A's in parts and as wholes; the timing; then an
 * adaptive equalizer (half-symbol taps, trained on every known symbol: both A's, M1 once read, M2 and every probe;
 * following the data by its decisions in between, with a phase loop) that undoes the multipath HF brings. M1 says the
 * rate and the slot count; the data symbols become soft bits, then octets (Phy.kt), then frames (Pdu.kt). A frame
 * whose checks fail is counted and dropped.
 *
 * Twin of web/src/dsp/hfdl/decoder.ts (same names, same constants, same self-limiting budget).
 */

/** Samples a channel's burst watch holds between bursts (about 1.1 s; a power of two). */
private const val RX_ROOM = 8192

/** The channel rate the receiver works at: 4 samples a symbol. */
const val HFDL_FS = 7200
private const val SPS = 4
/** Carriers within this of each other share a group (Hz). */
private const val GROUP_SPAN_HZ = 150_000
/** Every group works at the radio's rate: at most this many group-samples a second (8 groups at 10 MS/s, 5 at 20). */
private const val GROUP_BUDGET = 100_000_000
private const val MAX_GROUPS = 8
/** The preamble watch: how alike the steps must be to the two A's (0 to 1). */
const val HFDL_DETECT = 0.3

/** Root raised cosine taps (roll-off [a], [span] symbols) at [sps], unit energy. */
private fun rrcTaps(sps: Int, span: Int, a: Double): FloatArray {
    val n = sps * span + 1; val h = DoubleArray(n); val m = (n - 1) / 2.0
    var e = 0.0
    for (i in 0 until n) {
        val t = (i - m) / sps
        val v = if (abs(t) < 1e-9) 1 - a + 4 * a / PI
        else if (abs(abs(t) - 1 / (4 * a)) < 1e-9) (a / sqrt(2.0)) * ((1 + 2 / PI) * sin(PI / (4 * a)) + (1 - 2 / PI) * cos(PI / (4 * a)))
        else { val q = 4 * a * t; (sin(PI * t * (1 - a)) + 4 * a * t * cos(PI * t * (1 + a))) / (PI * t * (1 - q * q)) }
        h[i] = v; e += v * v
    }
    val g = 1 / sqrt(e)
    // kept as 32-bit taps, as the web keeps them
    return FloatArray(n) { (h[it].toFloat().toDouble() * g).toFloat() }
}

/** Root raised cosine 0.35 over 8 symbols at 4 samples a symbol: the channel's matched filter. */
val HFDL_RRC: FloatArray = rrcTaps(SPS, 8, 0.35)

/** The A sequence's steps: A[k]·A[k-1], k = 1..126. */
private val A_STEP = FloatArray(A_LEN - 1) { (bpsk(A_BITS[it + 1]) * bpsk(A_BITS[it])).toFloat() }
private val A_SYM = DoubleArray(A_LEN) { bpsk(A_BITS[it]).toDouble() }

/** One burst taken apart. */
data class HfdlBurst(
    val mode: HfdlMode, val octets: IntArray, val snrDb: Int, val freqErrHz: Double,
    /** Probe symbols the equalizer got wrong (of all probes in the burst). */
    val probeErrors: Int, val probes: Int,
)

/**
 * A burst from its samples (7200 a second, interleaved re/im): [s0] the sample where A1 starts (to a sample or two),
 * [fHz] the carrier offset known so far. Null when M1 cannot be read or the burst is cut short.
 */
fun demodBurst(y: FloatArray, nSamp: Int, s0: Int, fHz: Double): HfdlBurst? = BurstDemod(y, nSamp).run(s0, fHz, false) as HfdlBurst?

/** As [demodBurst], only as far as M1: the burst's mode (how long it is), or null. */
fun demodBurstMode(y: FloatArray, nSamp: Int, s0: Int, fHz: Double): HfdlMode? = BurstDemod(y, nSamp).run(s0, fHz, true) as HfdlMode?

/** The work of one demodBurst call (its state kept in fields, so the inner loops allocate nothing). */
private class BurstDemod(private val y: FloatArray, private val nSamp: Int) {
    private var sRe = 0.0; private var sIm = 0.0
    private var cr = 0.0; private var cq = 0.0
    private var off = 0; private var f = 0.0

    /** The sample at [i] derotated by [fr] (into sRe, sIm). */
    private fun at(i: Int, fr: Double) {
        if (i < 0 || i >= nSamp) { sRe = 0.0; sIm = 0.0; return }
        val w = -2 * PI * fr * i / HFDL_FS; val c = cos(w); val s = sin(w)
        val a = y[2 * i].toDouble(); val b = y[2 * i + 1].toDouble()
        sRe = a * c - b * s; sIm = a * s + b * c
    }

    /** The A's correlation over symbols [from, to) from [start] (into cr, cq). */
    private fun corr(start: Int, fr: Double, from: Int, to: Int) {
        var r = 0.0; var q = 0.0
        for (k in from until to) { at(start + SPS * k, fr); val c = A_SYM[k % A_LEN]; r += sRe * c; q += sIm * c }
        cr = r; cq = q
    }

    private val w = DoubleArray(2 * TAPS)
    private val ur = DoubleArray(TAPS); private val ui = DoubleArray(TAPS)
    private var theta = 0.0; private var nu = 0.0; private var errSum = 0.0; private var errN = 0
    private var oR = 0.0; private var oI = 0.0; private var oP = 0.0

    private fun load(k: Int): Double {
        var p = 0.0
        for (i in 0 until TAPS) { at(off + 2 * (2 * k - NT + i), f); ur[i] = sRe; ui[i] = sIm; p += sRe * sRe + sIm * sIm }
        return p
    }

    /** The equalizer's output for symbol k, turned by the phase loop (into oR, oI, oP). */
    private fun out(k: Int) {
        val p = load(k)
        var zr = 0.0; var zi = 0.0
        for (i in 0 until TAPS) { val a = w[2 * i]; val b = w[2 * i + 1]; zr += a * ur[i] - b * ui[i]; zi += a * ui[i] + b * ur[i] }
        val c = cos(theta); val s = sin(theta)
        oR = zr * c + zi * s; oI = zi * c - zr * s; oP = p
    }

    /** Learn from symbol k against the reference (rr, ri): the taps (NLMS) and the phase loop. */
    private fun learn(zr: Double, zi: Double, p: Double, rr: Double, ri: Double, mu: Double, track: Boolean) {
        val er = rr - zr; val ei = ri - zi; val c = cos(theta); val s = sin(theta)
        val eR = er * c - ei * s; val eI = er * s + ei * c; val g = mu / (p + 1e-9)
        for (i in 0 until TAPS) { w[2 * i] += g * (eR * ur[i] + eI * ui[i]); w[2 * i + 1] += g * (eI * ur[i] - eR * ui[i]) }
        if (track) {
            val e = atan2(zi * rr - zr * ri, zr * rr + zi * ri)
            nu += 0.0005 * e; theta += 0.03 * e
        }
        theta += nu
    }

    private fun train(k: Int, b: Int, mu: Double, count: Boolean = true, track: Boolean = true): Boolean {
        out(k); val zr = oR; val zi = oI; val p = oP; val r = bpsk(b).toDouble()
        if (count) { errSum += (r - zr) * (r - zr) + zi * zi; errN++ }
        learn(zr, zi, p, r, 0.0, mu, track)
        return zr * r < 0
    }

    fun run(s0: Int, fHz: Double, modeOnly: Boolean): Any? {
        // the timing: the sample (of seven around s0) where both A's correlate best
        var best = -1.0; off = s0
        for (d in -3..3) {
            corr(s0 + d, fHz, 0, A_LEN); val r1 = cr; val q1 = cq
            corr(s0 + d, fHz, A_LEN, 2 * A_LEN)
            val v = sqrt(r1 * r1 + q1 * q1) + sqrt(cr * cr + cq * cq)
            if (v > best) { best = v; off = s0 + d }
        }
        // the carrier: from the A's in eight parts (the phase from part to part), then from A1 to A2
        f = fHz
        run {
            val parts = 8; val len = (2 * A_LEN) / parts
            val pr = DoubleArray(parts); val pq = DoubleArray(parts)
            for (p in 0 until parts) { corr(off, f, p * len, (p + 1) * len); pr[p] = cr; pq[p] = cq }
            var r = 0.0; var q = 0.0
            for (p in 1 until parts) { val a = pr[p]; val b = pq[p]; val c = pr[p - 1]; val d = pq[p - 1]; r += a * c + b * d; q += b * c - a * d }
            f += atan2(q, r) / (2 * PI * len / HFDL_SYMBOL_RATE)
            corr(off, f, 0, A_LEN); val r1 = cr; val q1 = cq
            corr(off, f, A_LEN, 2 * A_LEN); val r2 = cr; val q2 = cq
            f += atan2(q2 * r1 - r2 * q1, r2 * r1 + q2 * q1) / (2 * PI * A_LEN / HFDL_SYMBOL_RATE)
        }
        corr(off, f, 0, 2 * A_LEN)
        val c0r = cr; val c0i = cq
        val g2 = (c0r * c0r + c0i * c0i) / ((2.0 * A_LEN) * (2.0 * A_LEN))
        if (!(g2 > 0)) return null
        // the half-symbol samples from A1's start on
        val nHalfAvail = Math.floorDiv(nSamp - 1 - off, 2)
        w[2 * NT] = c0r / (2 * A_LEN) / g2; w[2 * NT + 1] = -c0i / (2 * A_LEN) / g2
        // A1 and A2, three times over (no phase loop yet): the equalizer settles on the channel. When it cannot follow the
        // A's even then, this was no burst.
        var aErr = 0.0
        for (pass in 0 until 3) for (k in 0 until 2 * A_LEN) {
            if (pass == 2) { out(k); val r = bpsk(A_BITS[k % A_LEN]).toDouble(); aErr += (r - oR) * (r - oR) + oI * oI }
            train(k, A_BITS[k % A_LEN], if (pass != 0) 0.02 else 0.05, false, false)
        }
        if (aErr / (2 * A_LEN) > 0.5) return null
        var k0 = 2 * A_LEN
        // M1: which of the eight shifts
        if ((k0 + M_LEN + M2_LEN) * 2 + NT >= nHalfAvail) return null
        val m1 = DoubleArray(M_LEN)
        run { val keep = w.copyOf(); for (k in 0 until M_LEN) { out(k0 + k); m1[k] = oR }; keep.copyInto(w) }
        var mi = -1; var mv = 0.0; var m2 = 0.0
        for (i in 0 until 8) {
            var v = 0.0; for (k in 0 until M_LEN) v += m1[k] * bpsk(M1_BITS[i][k])
            if (v > mv) { m2 = mv; mv = v; mi = i } else if (v > m2) m2 = v
        }
        // M1 must be clearly one of the eight
        if (mi < 0 || mv < 0.5 * M_LEN || m2 > 0.6 * mv) return null
        val mode = HFDL_MODES[mi]
        if (modeOnly) return mode
        if (burstSymbols(mode) * 2 + NT >= nHalfAvail) return null
        for (k in 0 until M_LEN) train(k0 + k, M1_BITS[mi][k], 0.02)
        k0 += M_LEN
        for (k in 0 until M2_LEN) train(k0 + k, M1_BITS[mi][k], 0.02)
        k0 += M2_LEN
        for (t in 0 until PRE_T_CNT) for (k in 0 until T_LEN) train(k0 + t * T_LEN + k, T_BITS[k], 0.02)
        k0 += PRE_T_CNT * T_LEN
        // the data, segment by segment, each followed by a probe
        val mm = 1 shl mode.arity; val pts = CONSTELLATION[mode.arity]
        val nData = mode.segs * DATA_LEN
        val zr = FloatArray(nData); val zi = FloatArray(nData)
        var probeErrors = 0; var probes = 0; var d = 0
        for (s in 0 until mode.segs) {
            for (k in 0 until DATA_LEN) {
                out(k0 + k); val a = oR; val b = oI; val p = oP
                val sg = if (SCRAMBLER[d % 120] != 0) -1.0 else 1.0
                val xr = a * sg; val xi = b * sg
                var bi = 0; var bd = Double.POSITIVE_INFINITY
                for (v in 0 until mm) { val dx = xr - pts[v][0]; val dy = xi - pts[v][1]; val e = dx * dx + dy * dy; if (e < bd) { bd = e; bi = v } }
                zr[d] = xr.toFloat(); zi[d] = xi.toFloat()
                learn(a, b, p, pts[bi][0] * sg, pts[bi][1] * sg, 0.03, true)
                d++
            }
            k0 += DATA_LEN
            for (k in 0 until T_LEN) { probes++; if (train(k0 + k, T_BITS[k], 0.06)) probeErrors++ }
            k0 += T_LEN
        }
        val sigma2 = max(1e-3, errSum / max(1, errN))
        // soft bits: max-log per bit, > 0 meaning 0
        val soft = FloatArray(nData * mode.arity)
        for (i in 0 until nData) {
            val x = zr[i].toDouble(); val yv = zi[i].toDouble()
            for (q in 0 until mode.arity) {
                var d0 = Double.POSITIVE_INFINITY; var d1 = Double.POSITIVE_INFINITY
                val bit = mode.arity - 1 - q
                for (v in 0 until mm) {
                    val dx = x - pts[v][0]; val dy = yv - pts[v][1]; val e = dx * dx + dy * dy
                    if ((v shr bit) and 1 != 0) { if (e < d1) d1 = e } else if (e < d0) d0 = e
                }
                soft[i * mode.arity + q] = ((d1 - d0) / sigma2).toFloat()
            }
        }
        return HfdlBurst(mode, hfdlDecodeSoft(soft, mode), Math.round(10 * log10(1 / sigma2)).toInt(), f, probeErrors, probes)
    }

    companion object {
        const val NT = 8
        const val TAPS = 2 * NT + 1
    }
}

/**
 * One channel's burst watch over 7200-a-second samples: finds each preamble, waits for the whole burst, hands it to
 * demodBurst. Used by HfdlChannel; tests feed it directly. [onBurst] gets the burst (null when M1 could not be read
 * or it was cut short) and the absolute sample where its A1 starts.
 */
class HfdlReceiver(private val onBurst: (HfdlBurst?, Long) -> Unit) {
    // Room for RX_ROOM samples (about a second), grown while a burst is taken (a double-slot burst is 32 304 samples)
    // and back to RX_ROOM after it. 65536 a channel from the start held 2.5 MB a channel, 80 MB for 32 channels.
    private var y = FloatArray(2 * RX_ROOM)
    private var amp = FloatArray(RX_ROOM)
    private var dRe = FloatArray(RX_ROOM); private var dIm = FloatArray(RX_ROOM)
    private var mRe = FloatArray(RX_ROOM); private var mIm = FloatArray(RX_ROOM); private var mAbs = FloatArray(RX_ROOM)
    private var psum = DoubleArray(RX_ROOM)
    private var n = 0
    /** Samples dropped off the front (absolute index of y[0]). */
    private var base = 0L
    private var peakAt = -1; private var peakV = 0.0; private var peakRe = 0.0; private var peakIm = 0.0; private var peakFirst = -1
    private class Pending(var s0: Int, val f: Double, var need: Int, var mode: HfdlMode?)
    private var pending: Pending? = null
    /** Bursts found (preambles), and those M1 could be read in. */
    var found = 0; private set
    var read = 0; private set

    private fun clearPeak() { peakAt = -1; peakV = 0.0; peakRe = 0.0; peakIm = 0.0; peakFirst = -1 }

    private fun grow() {
        val c = amp.size * 2
        y = y.copyOf(2 * c); amp = amp.copyOf(c); dRe = dRe.copyOf(c); dIm = dIm.copyOf(c)
        mRe = mRe.copyOf(c); mIm = mIm.copyOf(c); mAbs = mAbs.copyOf(c); psum = psum.copyOf(c)
    }

    /**
     * Keeps the last [keep] samples (more while a preamble peak is being waited on: from its A1 on), dropping the rest,
     * in arrays of [RX_ROOM] again once a burst has grown them. An even number is dropped, so the preamble watch stays
     * on the same samples (it runs on every other one). False when nothing could be dropped.
     */
    private fun compact(keep0: Int): Boolean {
        var keep = keep0
        if (peakFirst >= 0) keep = max(keep, n - peakFirst + SPS * 2 * A_LEN + 32)
        var drop = n - keep
        if (drop and 1 != 0) { drop--; keep++ }
        if (drop <= 0) return false
        if (amp.size > RX_ROOM && keep <= RX_ROOM / 2) {
            fun f(a: FloatArray): FloatArray { val b = FloatArray(RX_ROOM); System.arraycopy(a, drop, b, 0, keep); return b }
            val y2 = FloatArray(2 * RX_ROOM); System.arraycopy(y, 2 * drop, y2, 0, 2 * keep); y = y2
            amp = f(amp); dRe = f(dRe); dIm = f(dIm); mRe = f(mRe); mIm = f(mIm); mAbs = f(mAbs)
            val p2 = DoubleArray(RX_ROOM); System.arraycopy(psum, drop, p2, 0, keep); psum = p2
        } else {
            for (a in arrayOf(amp, dRe, dIm, mRe, mIm, mAbs)) System.arraycopy(a, drop, a, 0, keep)
            System.arraycopy(psum, drop, psum, 0, keep)
            System.arraycopy(y, 2 * drop, y, 0, 2 * keep)
        }
        n = keep; base += drop
        if (peakAt >= 0) { peakAt -= drop; peakFirst -= drop }
        pending?.let { it.s0 -= drop }
        return true
    }

    /** Matched-filter samples in (interleaved re/im, [count] of them). */
    fun push(x: FloatArray, count: Int) {
        val step = SPS; val l = A_LEN - 1; val span = SPS * l; val gap = SPS * A_LEN; val hold = SPS * (PREKEY_LEN + 2 * A_LEN)
        for (j in 0 until count) {
            // full, or grown for a burst that is over: drop all but the watch's own history
            if (n >= amp.size || (amp.size > RX_ROOM && pending == null && n > 4 * span + 2 * gap)) {
                if (!(pending == null && n > 4 * span + 2 * gap && compact(span + 2 * gap + 16)) && n >= amp.size) grow()
            }
            val n = this.n; val re = x[2 * j]; val im = x[2 * j + 1]
            y[2 * n] = re; y[2 * n + 1] = im; amp[n] = sqrt(re.toDouble() * re + im.toDouble() * im).toFloat()
            if (n >= step) {
                val pr = y[2 * (n - step)].toDouble(); val pi = y[2 * (n - step) + 1].toDouble()
                dRe[n] = (re * pr + im * pi).toFloat(); dIm[n] = (im * pr - re * pi).toFloat()
                psum[n] = (if (n >= 2 * step) psum[n - step] else 0.0) + amp[n].toDouble() * amp[n - step]
            }
            this.n++
            if (n < span + step) continue
            if (pending != null) check()
            // inside a burst nothing else is watched for; while only its M1 is awaited the watch goes on (it may be no burst)
            if (pending?.mode != null) { mRe[n] = 0f; mIm[n] = 0f; mAbs[n] = 0f; continue }
            // the watch runs on every other sample (half a symbol apart is close enough: the burst's own timing search
            // covers the sample between)
            if (n and 1 != 0) continue
            // the steps of one A ending here
            var r = 0.0; var q = 0.0
            for (k in 0 until l) { val i = n - SPS * (l - 1 - k); val c = A_STEP[k].toDouble(); r += c * dRe[i]; q += c * dIm[i] }
            mRe[n] = r.toFloat(); mIm[n] = q.toFloat(); mAbs[n] = (psum[n] - psum[n - span]).toFloat()
            if (n < span + gap + step) continue
            // both A's: this one and the one a whole A earlier
            val bigR = r + mRe[n - gap]; val bigQ = q + mIm[n - gap]; val bigS = mAbs[n].toDouble() + mAbs[n - gap]
            val v = if (bigS > 0) sqrt(bigR * bigR + bigQ * bigQ) / bigS else 0.0
            // each A on its own must look like one too (else the end of A1 alone, half the sum, would do)
            val a2 = mAbs[n].toDouble(); val a1 = mAbs[n - gap].toDouble()
            val v2 = if (a2 > 0) sqrt(r * r + q * q) / a2 else 0.0
            val v1 = if (a1 > 0) { val e = mRe[n - gap].toDouble(); val g = mIm[n - gap].toDouble(); sqrt(e * e + g * g) / a1 } else 0.0
            // and A1 and A2 come in at the same power (a burst's first symbols alone can look like anything)
            val pw = a2 / (a1 + 1e-20)
            if (v > HFDL_DETECT && v1 > 0.7 * HFDL_DETECT && v2 > 0.7 * HFDL_DETECT && pw > 1.0 / 3 && pw < 3 && v > peakV) {
                peakFirst = if (peakFirst >= 0) peakFirst else n
                peakAt = n; peakV = v; peakRe = bigR; peakIm = bigQ
            }
            // a clear peak goes at once; a faint one waits out a prekey and both A's in case the real one is still coming
            // (a prekey's own pattern can look a little like the A's)
            else if (pending == null && peakAt >= 0 && n - peakAt > 4 * SPS && (peakV > 0.75 || n - peakFirst > hold)) {
                // the peak is the last sample of A2's last symbol: A1 starts 253 symbols before it
                val f = atan2(peakIm, peakRe) * HFDL_SYMBOL_RATE / (2 * PI)
                found++
                val s0 = peakAt - SPS * (2 * A_LEN - 1)
                pending = Pending(s0, f, s0 + SPS * (2 * A_LEN + M_LEN + M2_LEN + 12), null)
                clearPeak()
            }
        }
    }

    private fun check() {
        val p = pending!!
        if (n < p.need) return
        val m = p.mode
        if (m == null) {
            // enough for M1: read it to know how long the burst is
            val md = demodBurstMode(y, n, p.s0, p.f)
            if (md == null) { pending = null; onBurst(null, base + p.s0); return }
            p.mode = md; p.need = p.s0 + SPS * burstSymbols(md) + 64
            clearPeak()
            return
        }
        val b = demodBurst(y, n, p.s0, p.f)
        pending = null
        if (b != null) read++
        onBurst(b, base + p.s0)
    }
}

/**
 * Mixer and decimator in one pass (the group and channel rates): an oscillator, a third-order CIC in 32-bit integers
 * (the samples scaled and truncated in, wrapping exactly) and a FIR for the last factor of 3 to 6, split as the shared
 * ChannelDecimator splits it. Kept here so the receivers other apps use stay exactly as they are.
 */
private class MixDecimator(want: Int, offsetHz: Double, fsIn: Double, peak: Double) {
    val total: Int
    private val cicD: Int
    private val fir: ComplexFirDecimator?
    private var cr = 1.0; private var ci = 0.0
    private val dr: Double; private val di: Double
    private var i1r = 0; private var i1i = 0; private var i2r = 0; private var i2i = 0; private var i3r = 0; private var i3i = 0
    private var c1r = 0; private var c1i = 0; private var c2r = 0; private var c2i = 0; private var c3r = 0; private var c3i = 0; private var ph = 0
    private val scale: Double; private val gain: Double
    /** The decimated samples of the last [process] call (valid until the next). */
    var out = FloatArray(0); private set

    init {
        val (c, fd) = ChannelDecimator.split(want)
        cicD = c; total = c * fd
        fir = if (fd > 1) ComplexFirDecimator(lowpassTaps(0.5 / fd, 24 * fd + 1), fd) else null
        val w = -2 * PI * offsetHz / fsIn; dr = cos(w); di = sin(w)
        val d3 = cicD.toDouble() * cicD * cicD
        scale = max(1e-6, Math.pow(2.0, 30.0) / (peak * 1.5 * d3))
        gain = 1 / (scale * d3)
    }

    /** Interleaved I/Q in, [n] samples; the count of decimated samples out (in [out]). */
    fun process(inp: FloatArray, n: Int): Int {
        val nMid = n / cicD + 2
        if (out.size < 2 * nMid) out = FloatArray(2 * nMid)
        val mid = out; val dd = cicD; val sc = scale; val g = gain; val dr = dr; val di = di
        var r = cr; var q = ci
        var i1r = i1r; var i1i = i1i; var i2r = i2r; var i2i = i2i; var i3r = i3r; var i3i = i3i; var ph = ph; var o = 0
        for (k in 0 until n) {
            val xi = inp[2 * k].toDouble(); val xq = inp[2 * k + 1].toDouble()
            i1r += ((xi * r - xq * q) * sc).toInt(); i1i += ((xi * q + xq * r) * sc).toInt()
            val t = r * dr - q * di; q = r * di + q * dr; r = t
            i2r += i1r; i2i += i1i
            i3r += i2r; i3i += i2i
            if (++ph >= dd) {
                ph = 0
                val y1r = i3r - c1r; val y1i = i3i - c1i; c1r = i3r; c1i = i3i
                val y2r = y1r - c2r; val y2i = y1i - c2i; c2r = y1r; c2i = y1i
                val y3r = y2r - c3r; val y3i = y2i - c3i; c3r = y2r; c3i = y2i
                mid[2 * o] = (y3r * g).toFloat(); mid[2 * o + 1] = (y3i * g).toFloat(); o++
                // the oscillator kept on the unit circle
                val m = 1.5 - 0.5 * (r * r + q * q); r *= m; q *= m
            }
        }
        cr = r; ci = q
        this.i1r = i1r; this.i1i = i1i; this.i2r = i2r; this.i2i = i2i; this.i3r = i3r; this.i3i = i3i; this.ph = ph
        val f = fir ?: return o
        // the FIR writes in place behind its reads
        return f.process(mid, o, mid)
    }
}

/** One channel: down to its carrier, decimated, resampled to 7200, matched filtered, watched. */
private class HfdlChannel(val khz: Int, offsetHz: Double, fsIn: Double, onBurst: (HfdlChannel, HfdlBurst?) -> Unit) {
    private val dec = MixDecimator(max(1, Math.floor(fsIn / 9600).toInt()), offsetHz, fsIn, 182.0)
    private val step = (fsIn / dec.total) / HFDL_FS
    private var t = 0.0
    private val hist = FloatArray(8); private var hn = 0
    private val mf = HFDL_RRC; private val mfBuf = FloatArray(2 * HFDL_RRC.size); private var mfPos = 0
    private var rs = FloatArray(0); private var mfo = FloatArray(0)
    val rx = HfdlReceiver { b, _ -> onBurst(this, b) }
    var bursts = 0; var frames = 0; var bad = 0; var squitters = 0; var lastMs = 0L; var snr: Int? = null; var gs = -1

    fun push(x: FloatArray, n: Int) {
        val dn = dec.process(x, n); val d = dec.out
        // to 7200 a second: cubic interpolation between the decimated samples
        val cap = Math.ceil(dn / step).toInt() + 4
        if (rs.size < 2 * cap) { rs = FloatArray(2 * cap); mfo = FloatArray(2 * cap) }
        var o = 0
        val h = hist
        for (k in 0 until dn) {
            // the last four input samples, oldest first
            System.arraycopy(h, 2, h, 0, 6); h[6] = d[2 * k]; h[7] = d[2 * k + 1]; hn++
            if (hn < 4) continue
            // interpolate at t in [1, 2) between h1 and h2 (one sample behind the newest)
            while (t < 1) {
                val u = t
                val c0 = -u * (u - 1) * (u - 2) / 6; val c1 = (u + 1) * (u - 1) * (u - 2) / 2; val c2 = -(u + 1) * u * (u - 2) / 2; val c3 = (u + 1) * u * (u - 1) / 6
                rs[2 * o] = (c0 * h[0] + c1 * h[2] + c2 * h[4] + c3 * h[6]).toFloat()
                rs[2 * o + 1] = (c0 * h[1] + c1 * h[3] + c2 * h[5] + c3 * h[7]).toFloat()
                o++; t += step
            }
            t -= 1
        }
        // matched filter
        val l = mf.size; val buf = mfBuf
        for (k in 0 until o) {
            buf[2 * mfPos] = rs[2 * k]; buf[2 * mfPos + 1] = rs[2 * k + 1]
            var a = 0.0; var b = 0.0; var p = mfPos
            for (i in 0 until l) { a += mf[i].toDouble() * buf[2 * p]; b += mf[i].toDouble() * buf[2 * p + 1]; if (--p < 0) p = l - 1 }
            if (++mfPos >= l) mfPos = 0
            mfo[2 * k] = a.toFloat(); mfo[2 * k + 1] = b.toFloat()
        }
        rx.push(mfo, o)
    }
}

/** The group oscillator's table: a group sits on a multiple of rate / OSC_LEN (the channels take up the rest). */
private const val OSC_LEN = 1024
private const val OSC_SCALE = 1 shl 13
private val OSC_COS = IntArray(OSC_LEN) { Math.round(cos(2 * PI * it / OSC_LEN) * OSC_SCALE).toInt() }
private val OSC_SIN = IntArray(OSC_LEN) { Math.round(sin(2 * PI * it / OSC_LEN) * OSC_SCALE).toInt() }
/** The first decimation, in integers at the radio's rate: a third-order CIC by 8. */
private const val CIC1 = 8

/**
 * Channels near each other: one oscillator and decimator at the radio's rate, then each channel at the group's rate.
 * The radio's rate is the costly part (every group sees every sample), so it is all integer work: the oscillator a
 * table, the first decimation by 8 a CIC in 32-bit integers (exact, wrapping), the rest in floating point.
 */
private class HfdlGroup(offsetHz: Double, rate: Int, halfHz: Double, build: (fs1: Double, groupOffHz: Double) -> List<HfdlChannel>) {
    /** Where the group really sits (Hz from the radio's center): the nearest table step to where it was asked. */
    val offsetHz: Double
    private val step: Int
    private var ph = 0
    private val pre: Boolean
    private var i1r = 0; private var i1i = 0; private var i2r = 0; private var i2i = 0; private var i3r = 0; private var i3i = 0
    private var c1r = 0; private var c1i = 0; private var c2r = 0; private var c2i = 0; private var c3r = 0; private var c3i = 0; private var cnt = 0
    private val dec: MixDecimator
    private var mixed = FloatArray(0)
    val chans: List<HfdlChannel>

    init {
        val k = Math.round(offsetHz / rate * OSC_LEN).toInt()
        step = ((k % OSC_LEN) + OSC_LEN) % OSC_LEN; this.offsetHz = k.toDouble() * rate / OSC_LEN
        val fs1min = max(24_000.0, 3 * (halfHz + abs(offsetHz - this.offsetHz) + 2_000))
        pre = rate / fs1min >= 4 * CIC1
        val r1 = if (pre) rate.toDouble() / CIC1 else rate.toDouble()
        dec = MixDecimator(max(1, Math.floor(r1 / fs1min).toInt()), 0.0, r1, 182.0)
        chans = build(r1 / dec.total, this.offsetHz)
    }

    /** Offset-128 interleaved I/Q bytes, [len] valid. */
    fun process(iq: ByteArray, len: Int) {
        val n = len shr 1
        // with the first decimation by 8 only an eighth of the buffer comes out of it (a whole buffer's worth was 1 MB a group)
        val need = if (pre) 2 * (n / CIC1 + 1) else 2 * n
        if (mixed.size < need) mixed = FloatArray(need)
        val m = mixed; val st = step; val mask = OSC_LEN - 1
        var ph = ph; var o: Int
        if (!pre) {
            val g = 1.0 / OSC_SCALE
            for (k in 0 until n) {
                val xi = (iq[2 * k].toInt() and 0xFF) - 128; val xq = (iq[2 * k + 1].toInt() and 0xFF) - 128
                val c = OSC_COS[ph]; val s = OSC_SIN[ph]
                m[2 * k] = ((xi * c + xq * s) * g).toFloat(); m[2 * k + 1] = ((xq * c - xi * s) * g).toFloat()
                ph = (ph + st) and mask
            }
            o = n
        } else {
            var i1r = i1r; var i1i = i1i; var i2r = i2r; var i2i = i2i; var i3r = i3r; var i3i = i3i; var cnt = cnt
            var c1r = c1r; var c1i = c1i; var c2r = c2r; var c2i = c2i; var c3r = c3r; var c3i = c3i
            val g = 1.0 / (OSC_SCALE.toDouble() * CIC1 * CIC1 * CIC1)
            o = 0
            for (k in 0 until n) {
                val xi = (iq[2 * k].toInt() and 0xFF) - 128; val xq = (iq[2 * k + 1].toInt() and 0xFF) - 128
                val c = OSC_COS[ph]; val s = OSC_SIN[ph]
                // times e^(-j phase): the group comes down to 0 Hz
                i1r += xi * c + xq * s; i1i += xq * c - xi * s
                i2r += i1r; i2i += i1i
                i3r += i2r; i3i += i2i
                ph = (ph + st) and mask
                if (++cnt == CIC1) {
                    cnt = 0
                    val y1r = i3r - c1r; val y1i = i3i - c1i; c1r = i3r; c1i = i3i
                    val y2r = y1r - c2r; val y2i = y1i - c2i; c2r = y1r; c2i = y1i
                    val y3r = y2r - c3r; val y3i = y2i - c3i; c3r = y2r; c3i = y2i
                    m[2 * o] = (y3r * g).toFloat(); m[2 * o + 1] = (y3i * g).toFloat(); o++
                }
            }
            this.i1r = i1r; this.i1i = i1i; this.i2r = i2r; this.i2i = i2i; this.i3r = i3r; this.i3i = i3i; this.cnt = cnt
            this.c1r = c1r; this.c1i = c1i; this.c2r = c2r; this.c2i = c2i; this.c3r = c3r; this.c3i = c3i
        }
        this.ph = ph
        val dn = dec.process(m, o)
        for (c in chans) c.push(dec.out, dn)
    }
}

/** A channel's state for the screen. */
data class HfdlChanStat(val khz: Int, val bursts: Int, val frames: Int, val bad: Int, val squitters: Int, val lastMs: Long, val snr: Int?, val gs: Int)

/** The channel stats, about once a second of IQ (the web's 'hfdlstat'). */
data class HfdlStatMsg(val chans: List<HfdlChanStat>, val centerHz: Long, val rate: Int)

/** A station a squitter reports on, with the frequencies its mask names (empty for another system table). */
data class HfdlSqHeard(val id: Int, val mask: Int, val khz: List<Int>)

/** A squitter heard (the web's 'hfdlsq'): the sender, the channel it came in on, and the stations it reports. */
data class HfdlSquitterMsg(val gs: Int, val khz: Int, val tableVersion: Int, val stations: List<HfdlSqHeard>, val ms: Long)

/** A flight's position or identity from performance or frequency data (the web's 'hfdlpos'). */
data class HfdlPosMsg(val khz: Int, val flight: String, val icao: String, val lat: Double?, val lon: Double?, val ms: Long, val gs: Int)

/**
 * Every HFDL channel in the span at once. ACARS messages go to [log] as the ACARS app's lines (HFDL in front); the rest
 * comes out through the callbacks (on the DSP thread) and the StateFlows (safe to read from the UI): [statsFlow] for
 * the channel stats, [book] for the stations heard by their squitters and the flights' positions.
 */
class HfdlDecoder(private val log: PacketLog) : IqProcessor {
    /** The radio's center (Hz); set from any thread, read on the DSP thread. */
    @Volatile var centerHz: Long = 0
    @Volatile var now: () -> Long = { System.currentTimeMillis() }
    /** Every burst read and its frame (tests and tools). */
    @Volatile var onPdu: ((khz: Int, b: HfdlBurst, pdu: HfdlPdu?) -> Unit)? = null
    /** Each line for the app's log (what the web posts as 'log'). */
    @Volatile var onNote: ((String) -> Unit)? = null
    @Volatile var onSquitter: ((HfdlSquitterMsg) -> Unit)? = null
    @Volatile var onPos: ((HfdlPosMsg) -> Unit)? = null
    @Volatile var onStat: ((HfdlStatMsg) -> Unit)? = null

    private val _stats = MutableStateFlow(HfdlStatMsg(emptyList(), 0, 0))
    /** The channel stats, published once a second of IQ. */
    val statsFlow: StateFlow<HfdlStatMsg> = _stats.asStateFlow()
    /** The stations heard by their squitters, what they report of others, and the flights' positions. */
    val book = HfdlBook()

    @Volatile private var want: List<Int> = emptyList()
    @Volatile private var key = ""
    private var groups: List<HfdlGroup> = emptyList()
    @Volatile private var chans: List<HfdlChannel> = emptyList()
    /** Aircraft IDs to ICAO addresses, per channel (from logon confirms). */
    private val icao = HashMap<String, String>()
    private var statAt = 0L; private var samples = 0L

    /** The frequencies (kHz) to decode, best first (the plan's list); those inside the span are decoded. */
    fun setChannels(khz: List<Int>) { want = khz.distinct(); key = "" }
    override fun reset(rate: Int) { key = ""; groups = emptyList(); chans = emptyList(); icao.clear() }
    /** The app was left: the channels go (about 12 MB for 32 at 11 MS/s); they are built again on the next buffer. */
    override fun release() { key = ""; groups = emptyList(); chans = emptyList() }
    /** The frequencies (kHz) being decoded, lowest first. */
    fun channels(): List<Int> = chans.map { it.khz }
    /** Each decoded channel's state now (the DSP thread's view; the UI reads [statsFlow]). */
    fun stats(): List<HfdlChanStat> = chans.map { HfdlChanStat(it.khz, it.bursts, it.frames, it.bad, it.squitters, it.lastMs, it.snr, it.gs) }

    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        val center = centerHz; val w = want
        val k = "$center|$rate|${w.joinToString(",")}"
        if (k != key) layout(k, rate, center, w)
        for (g in groups) g.process(iq, len)
        samples += (len shr 1).toLong()
        if (samples - statAt >= rate) {
            statAt = samples
            val st = HfdlStatMsg(stats(), center, rate)
            _stats.value = st
            onStat?.invoke(st)
        }
    }

    private fun layout(k: String, rate: Int, center: Long, want: List<Int>) {
        val half = rate * 0.45
        // carrier offsets of the channels inside the span, clear of the DC
        class C(val khz: Int, val off: Double)
        val list = want.map { C(it, it * 1000.0 + HFDL_CARRIER_HZ - center) }
            .filter { abs(it.off) + 1_500 < half && abs(it.off) > 1_500 + 500 }.sortedBy { it.off }
        class G(val off: MutableList<Double>, val khz: MutableList<Int>)
        val gl = ArrayList<G>()
        for (c in list) {
            val g = gl.lastOrNull()
            if (g != null && c.off - g.off[0] <= GROUP_SPAN_HZ) { g.off.add(c.off); g.khz.add(c.khz) } else gl.add(G(mutableListOf(c.off), mutableListOf(c.khz)))
        }
        // the groups holding the best channels first (the plan's list is best first), as many as the budget allows
        fun rank(g: G) = g.khz.minOf { want.indexOf(it) }
        val kept = gl.sortedBy { rank(it) }.take(max(2, min(MAX_GROUPS, GROUP_BUDGET / rate)))
        val gs = kept.map { g ->
            val mid = (g.off[0] + g.off[g.off.size - 1]) / 2; val hw = (g.off[g.off.size - 1] - g.off[0]) / 2 + 1_500
            HfdlGroup(mid, rate, hw) { fs1, at -> g.khz.mapIndexed { i, kz -> HfdlChannel(kz, g.off[i] - at, fs1) { c, b -> burst(c, b) } } }
        }
        groups = gs
        chans = gs.flatMap { it.chans }.sortedBy { it.khz }
        // only once the channels are built: a build that throws is tried again on the next buffer
        key = k
        onNote?.invoke(if (chans.isNotEmpty()) "HFDL: decoding ${chans.joinToString(", ") { mhzOf(it.khz) }} MHz" else "HFDL: no HFDL channel inside this span")
    }

    private fun burst(c: HfdlChannel, b: HfdlBurst?) {
        val mhz = mhzOf(c.khz)
        c.bursts++
        if (b == null) return
        val pdu = parseHfdlPdu(b.octets)
        onPdu?.invoke(c.khz, b, pdu)
        if (pdu == null) {
            c.bad++
            onNote?.invoke("HFDL $mhz: a ${b.mode.bps} bps burst failed its frame check (${b.probeErrors}/${b.probes} probe symbols wrong, ${b.snrDb} dB)")
            return
        }
        c.frames++; c.lastMs = now(); c.snr = b.snrDb
        val snr = "${if (b.snrDb >= 0) "+" else ""}${b.snrDb} dB"
        when (pdu) {
            is HfdlSquitter -> {
                c.squitters++; c.gs = pdu.gs
                val st = pdu.stations.map { HfdlSqHeard(it.id, it.mask, if (pdu.tableVersion == HFDL_TABLE_VERSION) maskKhz(it.id, it.mask) else emptyList()) }
                val msg = HfdlSquitterMsg(pdu.gs, c.khz, pdu.tableVersion, st, c.lastMs)
                book.noteSquitter(msg)
                onSquitter?.invoke(msg)
                val own = st.firstOrNull()?.khz ?: emptyList()
                onNote?.invoke("HFDL $mhz: squitter from ${hfdlStationName(pdu.gs)}${if (own.isNotEmpty()) ", in use ${own.joinToString(" ") { mhzOf(it) }}" else ""} · $snr")
            }
            is HfdlMpdu -> {
                if (!pdu.down) c.gs = pdu.gs
                for (l in pdu.lpdus) {
                    val key = "${c.khz}|${l.ac}"
                    if (l.acId != null && !l.icao.isNullOrEmpty()) icao["${c.khz}|${l.acId}"] = l.icao
                    val ic = l.icao ?: icao[key] ?: ""
                    val tag = if (ic.isNotEmpty()) " ($ic)" else ""
                    val who = if (pdu.down) "aircraft ${l.ac}$tag → ${hfdlStationName(pdu.gs)}" else "${hfdlStationName(pdu.gs)} → aircraft ${l.ac}$tag"
                    val n = l.net
                    if (n?.acars != null) {
                        val line = hfdlAcarsLine(mhz, pdu.down, n.acars)
                        if (line != null) { log.add(line); onNote?.invoke("HFDL $mhz: $who · ACARS · ${b.mode.bps} bps · $snr"); continue }
                    }
                    if (n != null && (n.pos != null || !n.flight.isNullOrEmpty())) {
                        val msg = HfdlPosMsg(c.khz, n.flight ?: "", ic, n.pos?.lat, n.pos?.lon, c.lastMs, pdu.gs)
                        book.notePos(msg)
                        onPos?.invoke(msg)
                    }
                    val what = if (n != null) "${n.name}${if (!n.flight.isNullOrEmpty()) " ${n.flight}" else ""}${if (n.pos != null) " at %.2f, %.2f".format(Locale.US, n.pos.lat, n.pos.lon) else ""}"
                    else "${l.name}${if (!l.icao.isNullOrEmpty()) " ${l.icao}" else ""}"
                    onNote?.invoke("HFDL $mhz ${if (pdu.down) "↓" else "↑"} $who · $what · ${b.mode.bps} bps · $snr")
                }
                if (pdu.badLpdus > 0) onNote?.invoke("HFDL $mhz: ${pdu.badLpdus} LPDU${if (pdu.badLpdus == 1) "" else "s"} failed the frame check")
            }
        }
    }

    private companion object {
        fun mhzOf(khz: Int): String = "%.3f".format(Locale.US, khz / 1000.0)
    }
}
