package com.rocketgod.mayhem.core.wlan

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 802.11a/g legacy OFDM receiver (20 MHz channel, 20 Msps), port of web/src/dsp/wlan/ofdm.ts: the preamble detector
 * (the short training field repeats every 16 samples), timing from the end of the long training field's 64-lag
 * coherence plateau, CFO from both training fields, the channel from the two long symbols, L-SIG, the K=7 Viterbi
 * with puncturing, the deinterleaver and the descrambler seeded from SERVICE. Data at 6 to 54 Mbps is read in full;
 * 802.11n frames are recognized by their QBPSK HT-SIG and only their MCS, width and length are read.
 *
 * Samples come as separate real and imaginary FloatArrays holding one burst.
 */

private val LTF_L = intArrayOf(1, 1, -1, -1, 1, 1, -1, 1, -1, 1, 1, 1, 1, 1, 1, -1, -1, 1, 1, -1, 1, -1, 1, 1, 1, 1, 0,
    1, -1, -1, 1, 1, -1, 1, -1, 1, -1, -1, -1, -1, -1, 1, 1, -1, -1, 1, -1, 1, -1, 1, 1, 1, 1)
/** The long training field in frequency (bin k at index (k + 64) % 64). */
val LTF_F = FloatArray(64).also { for (i in 0 until 53) it[(i - 26 + 64) % 64] = LTF_L[i].toFloat() }

val PILOT_K = intArrayOf(-21, -7, 7, 21)
val DATA_K: IntArray = (-26..26).filter { it != 0 && it !in PILOT_K }.toIntArray()
private val DATA_BIN = IntArray(48) { (DATA_K[it] + 64) % 64 }
private val PILOT_BIN = IntArray(4) { (PILOT_K[it] + 64) % 64 }

/** The 802.11 scrambler sequence x^7 + x^4 + 1 from a seed (bit 0 = x1). */
fun scramblerSeq(seed: Int, n: Int): ByteArray {
    var reg = seed and 0x7F
    val out = ByteArray(n)
    for (i in 0 until n) {
        val b = ((reg shr 3) xor (reg shr 6)) and 1
        out[i] = b.toByte()
        reg = ((reg shl 1) or b) and 0x7F
    }
    return out
}

/** Pilot polarity p0..p126. */
val POLARITY: IntArray = scramblerSeq(0x7F, 127).map { 1 - 2 * it }.toIntArray()

/** One L-SIG rate: Mbps, bits per subcarrier, puncture (0 = 1/2, 1 = 3/4, 2 = 2/3), data bits per symbol. */
class OfdmRate(val mbps: Int, val nbpsc: Int, val punct: Int, val ndbps: Int)

/** By the 4 rate bits of L-SIG. */
val RATES: Map<Int, OfdmRate> = mapOf(
    0b1101 to OfdmRate(6, 1, 0, 24), 0b1111 to OfdmRate(9, 1, 1, 36), 0b0101 to OfdmRate(12, 2, 0, 48), 0b0111 to OfdmRate(18, 2, 1, 72),
    0b1001 to OfdmRate(24, 4, 0, 96), 0b1011 to OfdmRate(36, 4, 1, 144), 0b0001 to OfdmRate(48, 6, 2, 192), 0b0011 to OfdmRate(54, 6, 1, 216),
)

// ---- convolutional code K=7, g0=133, g1=171 (octal)
private const val G0 = 0b1011011
private const val G1 = 0b1111001
private fun parity(v0: Int): Int { var v = v0; v = v xor (v shr 4); v = v xor (v shr 2); v = v xor (v shr 1); return v and 1 }
/** Encoder output for (state, bit) at index state * 2 + bit: bit 0 = g0, bit 1 = g1. */
val CONV_OUT = IntArray(128).also { t ->
    for (st in 0 until 64) for (b in 0 until 2) { val reg = (b shl 6) or st; t[(st shl 1) or b] = parity(reg and G0) or (parity(reg and G1) shl 1) }
}
fun convNext(st: Int, b: Int): Int = ((b shl 6) or st) shr 1

// predecessor tables: state s has predecessors p0 = (s & 31) << 1 and p0 | 1, both by input bit s >> 5
private val VA0 = FloatArray(64); private val VB0 = FloatArray(64); private val VA1 = FloatArray(64)
private val VB1 = FloatArray(64).also { vb1 ->
    for (s in 0 until 64) {
        val b = s shr 5; val p0 = (s and 31) shl 1; val p1 = p0 or 1
        val o0 = CONV_OUT[(p0 shl 1) or b]; val o1 = CONV_OUT[(p1 shl 1) or b]
        VA0[s] = (2 * (o0 and 1) - 1).toFloat(); VB0[s] = (2 * (o0 shr 1) - 1).toFloat(); VA1[s] = (2 * (o1 and 1) - 1).toFloat(); vb1[s] = (2 * (o1 shr 1) - 1).toFloat()
    }
}

/** Soft-decision Viterbi (positive soft value = 1), n decoded bits from n pairs. */
fun viterbi(la: FloatArray, lb: FloatArray, n: Int): ByteArray {
    val choice = ByteArray(n * 64)
    var m = DoubleArray(64) { -1e9 }; var nx = DoubleArray(64)
    m[0] = 0.0
    for (t in 0 until n) {
        val a = la[t].toDouble(); val b = lb[t].toDouble(); val base = t * 64
        for (s in 0 until 64) {
            val p0 = (s and 31) shl 1
            val m0 = m[p0] + VA0[s] * a + VB0[s] * b
            val m1 = m[p0 or 1] + VA1[s] * a + VB1[s] * b
            if (m1 > m0) { nx[s] = m1; choice[base + s] = 1 } else { nx[s] = m0; choice[base + s] = 0 }
        }
        val tmp = m; m = nx; nx = tmp
    }
    var s = 0; var best = Double.NEGATIVE_INFINITY
    for (k in 0 until 64) if (m[k] > best) { best = m[k]; s = k }
    val bits = ByteArray(n)
    for (t in n - 1 downTo 0) {
        bits[t] = (s shr 5).toByte()
        s = ((s and 31) shl 1) or choice[t * 64 + s].toInt()
    }
    return bits
}

private val permCache = HashMap<Int, IntArray>()
/** perm[k] = where coded bit k (before interleaving) sits in the received symbol. */
@Synchronized
fun interleavePerm(ncbps: Int, nbpsc: Int): IntArray {
    val key = ncbps * 8 + nbpsc
    permCache[key]?.let { return it }
    val p = IntArray(ncbps)
    val s = max(nbpsc shr 1, 1)
    for (k in 0 until ncbps) {
        val i = (ncbps / 16) * (k % 16) + k / 16
        p[k] = s * (i / s) + (i + ncbps - (16 * i) / ncbps) % s
    }
    permCache[key] = p
    return p
}

// ---- 64-point FFT
private val REV = IntArray(64).also { for (i in 0 until 64) { var r = 0; for (b in 0 until 6) r = r or (((i shr b) and 1) shl (5 - b)); it[i] = r } }
private val TW_RE = DoubleArray(32) { cos(-2 * PI * it / 64) }
private val TW_IM = DoubleArray(32) { sin(-2 * PI * it / 64) }
/** In-place forward FFT of 64 points. */
fun fft64(re: DoubleArray, im: DoubleArray) {
    for (i in 0 until 64) { val j = REV[i]; if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t } }
    var size = 2
    while (size <= 64) {
        val half = size shr 1; val step = 64 / size
        var st = 0
        while (st < 64) {
            for (k in 0 until half) {
                val wr = TW_RE[k * step]; val wi = TW_IM[k * step]; val a = st + k; val b = a + half
                val xr = re[b] * wr - im[b] * wi; val xi = re[b] * wi + im[b] * wr
                re[b] = re[a] - xr; im[b] = im[a] - xi; re[a] += xr; im[a] += xi
            }
            st += size
        }
        size = size shl 1
    }
}

class OfdmFrame(
    /** burst-relative start of the preamble */
    val start: Int,
    val lsigOk: Boolean,
    val snrDb: Double,
    /** CFO in Hz at 20 Msps */
    val cfoHz: Double,
    /** burst-relative sample just after the frame */
    var end: Int,
) {
    var rate: Int = 0
    var length: Int = 0
    var ht: Boolean = false
    var mcs: Int = 0
    var bw40: Boolean = false
    var htLength: Int = 0
    var psdu: ByteArray? = null
    var fcsOk: Boolean = false
}

/**
 * OFDM preambles in re/im between from and to: runs of the lag-16 autocorrelation over 48 samples above 0.75 for more
 * than 90 samples, at a power above minPower (mean |x|^2 over 64 samples).
 */
fun ofdmDetect(re: FloatArray, im: FloatArray, from: Int, to0: Int, minPower: Double): IntArray {
    val L = 48; val out = ArrayList<Int>()
    val to = minOf(to0, re.size - 16 - L)
    if (to <= from) return IntArray(0)
    var pr = 0.0; var pi = 0.0; var r = 0.0; var pw = 0.0
    for (k in 0 until L) {
        val n = from + k
        pr += re[n + 16] * re[n] + im[n + 16] * im[n]; pi += im[n + 16] * re[n] - re[n + 16] * im[n]; r += re[n + 16] * re[n + 16] + im[n + 16] * im[n + 16]
    }
    fun pwAt(n: Int): Double { val a = re[n]; val b = im[n]; return (a * a + b * b).toDouble() }
    for (n in max(0, from - 32) until minOf(re.size, from + 32)) pw += pwAt(n)
    var run = 0; var runStart = 0; var skipTo = -1
    val thr2 = 0.75 * 0.75; val minSum = minPower * 64
    for (n in from until to) {
        if (n >= skipTo) {
            val good = (pr * pr + pi * pi) > thr2 * r * r && pw > minSum
            if (good) { if (run == 0) runStart = n; run++ }
            else if (run != 0) {
                if (run > 90) out.add(runStart)
                skipTo = n + 400; run = 0
            }
        }
        // slide the windows by one
        val a = n; val b = n + L
        pr += re[b + 16] * re[b] + im[b + 16] * im[b] - (re[a + 16] * re[a] + im[a + 16] * im[a])
        pi += im[b + 16] * re[b] - re[b + 16] * im[b] - (im[a + 16] * re[a] - re[a + 16] * im[a])
        r += re[b + 16] * re[b + 16] + im[b + 16] * im[b + 16] - (re[a + 16] * re[a + 16] + im[a + 16] * im[a + 16])
        if (n + 32 < re.size) pw += pwAt(n + 32)
        if (n - 32 >= 0) pw -= pwAt(n - 32)
    }
    if (run > 90) out.add(runStart)
    return out.toIntArray()
}

/** One OFDM receiver pass over a burst. */
class OfdmRx(private val re: FloatArray, private val im: FloatArray) {
    private val hRe = DoubleArray(64)
    private val hIm = DoubleArray(64)
    private var cfo = 0.0
    private val symRe = DoubleArray(64)
    private val symIm = DoubleArray(64)
    /** data subcarriers of the last symbol, equalized and pilot-corrected */
    val dRe = FloatArray(48)
    val dIm = FloatArray(48)
    private var eqR = 0.0
    private var eqI = 0.0

    /** Demodulates the symbol whose guard interval starts at [start]; false when it runs off the burst. */
    private fun symbol(start: Int, pidx: Int): Boolean {
        if (start + 80 > re.size) return false
        val n0 = start + 16
        var cr = cos(-cfo * n0); var ci = sin(-cfo * n0)
        val sr = cos(-cfo); val si = sin(-cfo)
        for (k in 0 until 64) {
            val a = re[n0 + k].toDouble(); val b = im[n0 + k].toDouble()
            symRe[k] = a * cr - b * ci; symIm[k] = a * ci + b * cr
            val t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t
        }
        fft64(symRe, symIm)
        // equalize, then remove the common phase the pilots show
        val pol = POLARITY[pidx % 127]
        var accR = 0.0; var accI = 0.0
        for (p in 0 until 4) {
            val e = (if (p == 3) -1 else 1) * pol
            eq(PILOT_BIN[p])
            accR += eqR * e; accI += eqI * e
        }
        val mag = hypot(accR, accI).let { if (it == 0.0) 1.0 else it }
        val pr = accR / mag; val pi = -accI / mag
        for (d in 0 until 48) {
            eq(DATA_BIN[d])
            dRe[d] = (eqR * pr - eqI * pi).toFloat(); dIm[d] = (eqR * pi + eqI * pr).toFloat()
        }
        return true
    }
    private fun eq(bin: Int) {
        val hr = hRe[bin]; val hi = hIm[bin]; val d = (hr * hr + hi * hi).let { if (it == 0.0) 1e-12 else it }
        val yr = symRe[bin]; val yi = symIm[bin]
        eqR = (yr * hr + yi * hi) / d; eqI = (yi * hr - yr * hi) / d
    }

    fun frame(s: Int): OfdmFrame? {
        if (s + 700 > re.size) return null
        // coarse CFO from the short training field (lag 16)
        var ar = 0.0; var ai = 0.0
        for (n in s + 32 until s + 144) { ar += re[n] * re[n - 16] + im[n] * im[n - 16]; ai += im[n] * re[n - 16] - re[n] * im[n - 16] }
        var cfo = atan2(ai, ar) / 16
        // timing: coherence between x[i..i+64] and x[i+64..i+128]; the plateau's end is the first long symbol
        val cs = DoubleArray(360)
        var top = 0.0
        for (i in 0 until 360) {
            val o = s + 60 + i
            var vr = 0.0; var vi = 0.0; var ea = 0.0; var eb = 0.0
            for (k in 0 until 64) {
                val xr = re[o + k].toDouble(); val xi = im[o + k].toDouble(); val yr = re[o + 64 + k].toDouble(); val yi = im[o + 64 + k].toDouble()
                vr += xr * yr + xi * yi; vi += xr * yi - xi * yr; ea += xr * xr + xi * xi; eb += yr * yr + yi * yi
            }
            val c = hypot(vr, vi) / (sqrt(ea * eb) + 1e-9)
            cs[i] = c; if (c > top) top = c
        }
        var last = 0
        for (i in 0 until 360) if (cs[i] > 0.97 * top) last = i
        val l1 = s + 60 + last - 4
        if (l1 + 128 + 80 > re.size) return null
        // fine CFO from the two long symbols
        ar = 0.0; ai = 0.0
        for (k in 0 until 64) { val a = l1 + k; val b = a + 64; ar += re[b] * re[a] + im[b] * im[a]; ai += im[b] * re[a] - re[b] * im[a] }
        val c64 = cos(-cfo * 64); val s64 = sin(-cfo * 64)
        cfo += atan2(ar * s64 + ai * c64, ar * c64 - ai * s64) / 64
        this.cfo = cfo
        // channel estimate: the mean of both long symbols over the known LTF
        val tR = DoubleArray(64); val tI = DoubleArray(64); val uR = DoubleArray(64); val uI = DoubleArray(64)
        for (k in 0 until 64) {
            var n = l1 + k; var c = cos(-cfo * n); var sn = sin(-cfo * n)
            tR[k] = re[n] * c - im[n] * sn; tI[k] = re[n] * sn + im[n] * c
            n = l1 + 64 + k; c = cos(-cfo * n); sn = sin(-cfo * n)
            uR[k] = re[n] * c - im[n] * sn; uI[k] = re[n] * sn + im[n] * c
        }
        fft64(tR, tI); fft64(uR, uI)
        for (k in 0 until 64) {
            val l = LTF_F[k]
            if (l == 0f) { hRe[k] = 1.0; hIm[k] = 0.0; continue }
            hRe[k] = (tR[k] + uR[k]) / 2 / l; hIm[k] = (tI[k] + uI[k]) / 2 / l
        }
        val sig = l1 + 128
        if (!symbol(sig, 0)) return null
        // SNR from the BPSK SIGNAL symbol
        var ps = 0.0; var pe = 0.0
        for (d in 0 until 48) { val r = dRe[d].toDouble(); val q = dIm[d].toDouble(); ps += r * r + q * q; pe += (abs(r) - 1) * (abs(r) - 1) + q * q }
        val snrDb = round(10 * log10(ps / max(1e-9, pe)) * 10) / 10
        val perm48 = interleavePerm(48, 1)
        val la = FloatArray(24); val lb = FloatArray(24)
        for (k in 0 until 24) { la[k] = dRe[perm48[2 * k]]; lb[k] = dRe[perm48[2 * k + 1]] }
        val bits = viterbi(la, lb, 24)
        val rateBits = (bits[0].toInt() shl 3) or (bits[1].toInt() shl 2) or (bits[2].toInt() shl 1) or bits[3].toInt()
        var length = 0; var par = 0
        for (i in 0 until 12) length = length or (bits[5 + i].toInt() shl i)
        for (i in 0 until 18) par = par xor bits[i].toInt()
        val cfoHz = cfo * 20e6 / (2 * PI)
        val rate = RATES[rateBits]
        val info = OfdmFrame(s, par == 0 && rate != null, snrDb, cfoHz, sig + 80)
        if (!info.lsigOk || rate == null) return info
        info.rate = rate.mbps; info.length = length
        // the next symbol: QBPSK (energy on Q) means an HT-SIG follows
        if (symbol(sig + 80, 1)) {
            var sq = 0.0; var si = 0.0
            for (d in 0 until 48) { si += abs(dRe[d]); sq += abs(dIm[d]) }
            info.ht = sq > 1.5 * si
        }
        // legacy L-SIG length covers the whole HT frame: either way the frame ends here
        info.end = sig + 80 * (1 + ceil((16 + 8 * length + 6) / rate.ndbps.toDouble()).toInt())
        if (info.ht) {
            val ha = FloatArray(48); val hb = FloatArray(48)
            for (i in 0 until 2) {
                if (!symbol(sig + 80 * (1 + i), 1 + i)) return info
                for (k in 0 until 24) { ha[24 * i + k] = dIm[perm48[2 * k]]; hb[24 * i + k] = dIm[perm48[2 * k + 1]] }
            }
            val h = viterbi(ha, hb, 48)
            var mcs = 0; var htLen = 0
            for (i in 0 until 7) mcs = mcs or (h[i].toInt() shl i)
            for (i in 0 until 16) htLen = htLen or (h[8 + i].toInt() shl i)
            info.mcs = mcs; info.bw40 = h[7].toInt() != 0; info.htLength = htLen
            return info
        }
        if (length < 14 || length > 2400) return info
        val nbpsc = rate.nbpsc
        val ncbps = 48 * nbpsc
        val nsym = ceil((16 + 8 * length + 6) / rate.ndbps.toDouble()).toInt()
        val perm = interleavePerm(ncbps, nbpsc)
        val soft = FloatArray(nsym * ncbps)
        val sb = FloatArray(ncbps)
        for (k in 0 until nsym) {
            if (!symbol(sig + 80 * (k + 1), k + 1)) return info
            demap(dRe, dIm, nbpsc, sb)
            val o = k * ncbps
            for (j in 0 until ncbps) soft[o + j] = sb[perm[j]]
        }
        val nbits = nsym * rate.ndbps
        val (da, db) = depuncture(soft, rate.punct, nbits)
        val dec = viterbi(da, db, nbits)
        // descramble, seeded from the first 7 SERVICE bits (zeros before scrambling); reg bit 0 = the newest bit
        var reg = 0
        for (i in 0 until 7) reg = reg or (dec[i].toInt() shl (6 - i))
        val psdu = ByteArray(length)
        for (i in 7 until 16 + 8 * length) {
            val sbit = ((reg shr 3) xor (reg shr 6)) and 1
            val v = dec[i].toInt() xor sbit
            reg = ((reg shl 1) or sbit) and 0x7F
            if (i >= 16) { val j = i - 16; psdu[j shr 3] = (psdu[j shr 3].toInt() or (v shl (j and 7))).toByte() }
        }
        info.psdu = psdu
        info.fcsOk = fcsOk(psdu)
        return info
    }
}

/** Soft bits (positive = 1), b0..b(n-1) per subcarrier. */
private fun demap(I: FloatArray, Q: FloatArray, nbpsc: Int, out: FloatArray) {
    for (d in 0 until 48) {
        val i = I[d]; val q = Q[d]
        when (nbpsc) {
            1 -> out[d] = i
            2 -> { out[2 * d] = i * 1.4142135f; out[2 * d + 1] = q * 1.4142135f }
            4 -> {
                val a = i * 3.1622777f; val b = q * 3.1622777f; val o = 4 * d
                out[o] = a; out[o + 1] = 2 - abs(a); out[o + 2] = b; out[o + 3] = 2 - abs(b)
            }
            else -> {
                val a = i * 6.4807405f; val b = q * 6.4807405f; val o = 6 * d
                out[o] = a; out[o + 1] = 4 - abs(a); out[o + 2] = 2 - abs(abs(a) - 4)
                out[o + 3] = b; out[o + 4] = 4 - abs(b); out[o + 5] = 2 - abs(abs(b) - 4)
            }
        }
    }
}

private val KEEP = arrayOf(intArrayOf(1, 1), intArrayOf(1, 1, 1, 0, 0, 1), intArrayOf(1, 1, 1, 0))
/** The two soft streams of the mother code; the punctured positions get 0. */
private fun depuncture(soft: FloatArray, punct: Int, nbits: Int): Pair<FloatArray, FloatArray> {
    val keep = KEEP[punct]
    val a = FloatArray(nbits); val b = FloatArray(nbits)
    var j = 0
    for (i in 0 until 2 * nbits) {
        val v = if (keep[i % keep.size] != 0) (if (j < soft.size) soft[j++] else 0f) else 0f
        if (i and 1 != 0) b[i shr 1] = v else a[i shr 1] = v
    }
    return a to b
}
