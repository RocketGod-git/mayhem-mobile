package com.rocketgod.mayhem.core.wlan

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * IEEE 802.15.4 2.4 GHz O-QPSK receiver (Zigbee, Thread, Matter) for every 802.15.4 channel inside a 20 Msps capture,
 * port of web/src/dsp/wlan/zigbee.ts.
 *
 * Each channel is mixed down and decimated by 5 to 4 Msps (2 samples a chip) in one step: a 9-tap triangular filter
 * (two cascaded 5-sample boxcars, nulls right on the frequencies that fold onto the channel) whose taps already carry
 * the mixer, so a channel costs 9 complex multiplies per 5 input samples. The preamble (symbol 0 eight times) is
 * found by correlating with symbol 0 on every other sample while the channel holds a signal, in 8-sample segments
 * summed noncoherently (a carrier offset turns the phase across a symbol); the offset is then measured on the
 * preamble and taken out, symbols are decided noncoherently against the 16 chip sequences (at whole and half sample
 * offsets, with early/late timing tracking), the SFD found, the frame read and its FCS (CRC-16/KERMIT) checked.
 */

private const val C0 = "11011001110000110101001000101110"
/** Chip sequences of symbols 0..15. */
val CHIPS: Array<IntArray> = run {
    val c = IntArray(32) { C0[it] - '0' }
    val out = ArrayList<IntArray>()
    for (s in 0 until 8) out.add(if (s == 0) c.copyOf() else c.copyOfRange(32 - 4 * s, 32) + c.copyOfRange(0, 32 - 4 * s))
    for (s in 0 until 8) out.add(IntArray(32) { out[s][it] xor (it and 1) })
    out.toTypedArray()
}

const val ZB_RATE = 4_000_000
/** Tuning: the power gate over the floor, the trigger threshold, the half-symbol prefilter, symbols skipped after a failure. */
object ZbOpt { @JvmField var gate = 2.5; @JvmField var thr = 0.36; @JvmField var pre = 0.2; @JvmField var fail = 2 }
private const val SPC = 2 // samples per chip at 4 Msps
private const val SYM = 32 * SPC // 64 samples per symbol

/** The baseband of a chip sequence: half-sine pulses two chips long, even chips on I and odd chips on Q (delayed one chip). */
fun zbWave(chips: IntArray, spc: Int, frac: Double): Pair<FloatArray, FloatArray> {
    val n = chips.size * spc; val I = FloatArray(n); val Q = FloatArray(n)
    for (m in 0 until n) {
        val t = (m + frac) / spc // in chips
        val ft = floor(t).toInt()
        for (k in max(0, ft - 1)..min(chips.size - 1, ft)) {
            val tau = t - k
            if (tau < 0 || tau >= 2) continue
            val v = (if (chips[k] != 0) 1.0 else -1.0) * sin(PI * tau / 2)
            if (k and 1 != 0) Q[m] += v.toFloat() else I[m] += v.toFloat()
        }
    }
    return I to Q
}

// templates at whole-sample (0) and half-sample (1) timing, normalized
private val T_RE = Array(2) { arrayOfNulls<FloatArray>(16) }
private val T_IM = Array(2) { arrayOfNulls<FloatArray>(16) }.also { tIm ->
    for (ph in 0 until 2) for (s in 0 until 16) {
        val (I, Q) = zbWave(CHIPS[s], SPC, ph / 2.0)
        var e = 0.0; for (k in 0 until SYM) e += I[k] * I[k] + Q[k] * Q[k]
        val g = (1 / sqrt(e)).toFloat()
        T_RE[ph][s] = FloatArray(SYM) { I[it] * g }; tIm[ph][s] = FloatArray(SYM) { Q[it] * g }
    }
}
private fun tr(ph: Int, s: Int) = T_RE[ph][s]!!
private fun ti(ph: Int, s: Int) = T_IM[ph][s]!!

fun crc16Kermit(b: ByteArray, end: Int = b.size): Int {
    var crc = 0
    for (i in 0 until end) { crc = crc xor (b[i].toInt() and 0xFF); repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1 } }
    return crc
}

class ZbFrame(
    /** 802.15.4 channel 11..26 */
    val ch: Int,
    val psdu: ByteArray,
    val fcsOk: Boolean,
    /** channel power over the noise, dB */
    val snrDb: Double,
    /** 4 Msps sample index of the preamble (channel-local) */
    val at: Long,
)

/** |correlation|² of symbol s at half-sample position p (p >> 1 whole samples, p & 1 a half) in re/im. */
private fun corr(re: FloatArray, im: FloatArray, p: Int, s: Int): Double {
    val b = p shr 1; val tr = tr(p and 1, s); val ti = ti(p and 1, s)
    var a = 0.0; var c = 0.0
    for (k in 0 until SYM) { val xr = re[b + k]; val xi = im[b + k]; val yr = tr[k]; val yi = ti[k]; a += xr * yr + xi * yi; c += xi * yr - xr * yi }
    return a * a + c * c
}
private var decideV = 0.0
private fun decide(re: FloatArray, im: FloatArray, p: Int): Int {
    var best = 0; var bv = -1.0
    for (s in 0 until 16) { val v = corr(re, im, p, s); if (v > bv) { bv = v; best = s } }
    decideV = bv
    return best
}

/**
 * Symbol 0 against the samples at half-sample position p, in 8 segments of 8 samples summed noncoherently: a
 * carrier offset turns the phase across a 16 µs symbol (100 kHz is 10 radians) but barely within 2 µs. Squared, so
 * it compares with corr().
 */
private fun corrSeg(re: FloatArray, im: FloatArray, p: Int): Double {
    val b = p shr 1; val tr = tr(p and 1, 0); val ti = ti(p and 1, 0)
    var tot = 0.0
    var g = 0
    while (g < SYM) {
        var a = 0.0; var c = 0.0
        for (k in g until g + 8) { val xr = re[b + k]; val xi = im[b + k]; val yr = tr[k]; val yi = ti[k]; a += xr * yr + xi * yi; c += xi * yr - xr * yi }
        tot += sqrt(a * a + c * c)
        g += 8
    }
    return tot * tot
}

/**
 * The carrier offset (radians a sample) from three preamble symbols at half-sample position p: the samples times the
 * conjugate of symbol 0 leave a phasor turning at the offset, measured over 8 samples (unambiguous to ±250 kHz).
 */
private fun cfoAt(re: FloatArray, im: FloatArray, p: Int): Double {
    val b = p shr 1; val tr = tr(p and 1, 0); val ti = ti(p and 1, 0)
    var ar = 0.0; var ai = 0.0
    for (s in 0 until 3) {
        val o = b + s * SYM
        var k = 0
        while (k + 8 < SYM) {
            // z[k] = x[k] conj(t[k])
            val zr = re[o + k] * tr[k] + im[o + k] * ti[k]; val zi = im[o + k] * tr[k] - re[o + k] * ti[k]
            val wr = re[o + k + 8] * tr[k + 8] + im[o + k + 8] * ti[k + 8]; val wi = im[o + k + 8] * tr[k + 8] - re[o + k + 8] * ti[k + 8]
            ar += (wr * zr + wi * zi).toDouble(); ai += (wi * zr - wr * zi).toDouble()
            k++
        }
    }
    return atan2(ai, ar) / 8
}

/** What [zbDecodeAt] found: a frame, or how many samples the segment must hold for the whole of it. */
class ZbDecoded(val psdu: ByteArray?, val end: Int, val need: Int = 0)

/**
 * Decodes the frame whose preamble starts near sample [from] of a linear 4 Msps segment (re/im are changed: the
 * carrier offset is taken out in place): finds the symbol timing on the preamble, reads symbols to the SFD, then the
 * length and the PSDU. Returns the PSDU and the sample after it, or how many samples the segment must hold for the
 * whole frame once the length is known (psdu null, need > 0); null when there is no frame.
 */
fun zbDecodeAt(re: FloatArray, im: FloatArray, from: Int): ZbDecoded? {
    val lim = 2 * (re.size - SYM - 2)
    // timing: the half-sample position over one symbol with the most symbol-0 correlation on three preamble symbols
    var pos = -1; var pv = -1.0
    for (p in 2 * from until 2 * from + 2 * SYM) {
        if (p + 2 * 4 * SYM >= lim) return null
        if (p < 0) continue
        val v = corrSeg(re, im, p + 2 * SYM) + corrSeg(re, im, p + 4 * SYM) + corrSeg(re, im, p + 6 * SYM)
        if (v > pv) { pv = v; pos = p }
    }
    if (pos < 0) return null
    // take the carrier offset out (in place: the segment is the caller's copy), then the timing again, coherently
    val w = cfoAt(re, im, pos + 2 * SYM)
    if (abs(w) > 1e-4) {
        val b0 = pos shr 1; val sr = cos(-w); val si = sin(-w)
        var cr = cos(w * b0); var ci = sin(w * b0)
        for (n in re.indices) {
            val a = re[n].toDouble(); val c = im[n].toDouble()
            re[n] = (a * cr - c * ci).toFloat(); im[n] = (a * ci + c * cr).toFloat()
            val t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t
        }
        val c0 = pos
        pv = -1.0
        for (p in c0 - 3..c0 + 3) {
            if (p < 0) continue
            val v = corr(re, im, p + 2 * SYM, 0) + corr(re, im, p + 4 * SYM, 0) + corr(re, im, p + 6 * SYM, 0)
            if (v > pv) { pv = v; pos = p }
        }
    }
    // symbols up to the SFD (0xA7: symbol 7 then 10)
    var prev = -1; var found = false
    var n = 0
    while (n < 16 && pos < lim) {
        val s = decide(re, im, pos)
        if (prev == 7 && s == 10) { found = true; pos += 2 * SYM; break }
        prev = s
        n++; pos += 2 * SYM
    }
    if (!found) return null
    var eE = 0.0; var eL = 0.0; var eP = 0.0; var k = 0
    fun sym(): Int {
        if (pos + 2 >= lim || pos < 2) return -1
        val s = decide(re, im, pos); val v = decideV
        eP += v; eE += corr(re, im, pos - 1, s); eL += corr(re, im, pos + 1, s)
        if ((++k and 3) == 0) { if (eE > eP && eE > eL) pos-- else if (eL > eP && eL > eE) pos++; eE = 0.0; eL = 0.0; eP = 0.0 }
        pos += 2 * SYM
        return s
    }
    fun byte(): Int { val lo = sym(); val hi = sym(); return if (lo < 0 || hi < 0) -1 else lo or (hi shl 4) }
    val phr = byte()
    if (phr < 0) return null
    val len = phr and 0x7F
    if (len < 5) return null
    val need = (pos shr 1) + 2 * len * SYM + SYM + 8
    if (need > re.size) return ZbDecoded(null, 0, need)
    val psdu = ByteArray(len)
    for (i in 0 until len) { val b = byte(); if (b < 0) return null; psdu[i] = b.toByte() }
    return ZbDecoded(psdu, pos shr 1)
}

/** An 802.15.4 channel and its offset from the tuned center. */
class ZbChan(val ch: Int, val offHz: Double)

/** 802.15.4 channels (11..26) whose center lies within maxOff of the tuned center. */
fun zbChannelsIn(centerHz: Double, maxOff: Double = 7.5e6): List<ZbChan> {
    val out = ArrayList<ZbChan>()
    for (ch in 11..26) { val off = (2405 + 5 * (ch - 11)) * 1e6 - centerHz; if (abs(off) <= maxOff) out.add(ZbChan(ch, off)) }
    return out
}

private val TRI = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 4.0, 3.0, 2.0, 1.0).map { it / 25 }
private const val RING = 1 shl 16
private const val MASK = RING - 1
/** samples after a preamble start before a first try: the timing search, up to 16 symbols to the SFD and the PHR */
private const val FIRST = 1_400

/** One 802.15.4 channel inside the 20 Msps stream. */
class ZbChannel(val ch: Int, val offHz: Double, private val onFrame: (ZbFrame) -> Unit, val fs: Double = 20e6) {
    /** taps with the mixer folded in (the offset must be whole MHz, so the mixer repeats every 20 samples), by output phase (m mod 4): [phase][9] */
    private val w = FloatArray(4 * 18)
    private val ringRe = FloatArray(RING)
    private val ringIm = FloatArray(RING)
    private val pwr = FloatArray(RING)
    /** decimated samples produced */
    var m = 0L; private set
    /** power over the last 64 samples */
    private var rb = 0.0
    private var pending = -1L
    private var pendingNeed = 0L
    private var skipTo = 0L
    var floor = 0.0; private set
    var frames = 0; private set
    var triggers = 0; private set
    var looks = 0; private set
    private val hist = FloatArray(16)
    private var g = 0L

    init {
        val f = offHz / fs
        for (p in 0 until 4) for (j in 0 until 9) {
            val n = 5 * p - 8 + j; val a = -2 * PI * f * n
            w[p * 18 + 2 * j] = (TRI[j] * cos(a)).toFloat(); w[p * 18 + 2 * j + 1] = (TRI[j] * sin(a)).toFloat()
        }
    }

    fun reset() { m = 0; g = 0; hist.fill(0f); rb = 0.0; pending = -1; skipTo = 0; floor = 0.0; ringRe.fill(0f); ringIm.fill(0f); pwr.fill(0f) }

    /** Feeds signed int8 I,Q at 20 Msps (tests and single-channel use: keeps its own history). */
    fun push(iq: ByteArray, len: Int = iq.size) {
        val n = len shr 1; val xf = FloatArray(2 * (8 + n))
        System.arraycopy(hist, 0, xf, 0, 16)
        for (j in 0 until 2 * n) xf[16 + j] = iq[j].toFloat()
        feed(xf, g, n)
        System.arraycopy(xf, 2 * n, hist, 0, 16)
        g += n
    }

    /**
     * Feeds float I,Q at 20 Msps: xf holds 8 samples of history and then n new ones, the first new one being sample g0
     * of the stream (several channels share one buffer). Output m is the filter's value at input 5m.
     */
    fun feed(xf: FloatArray, g0: Long, n: Int) {
        val W = w
        val m0 = m; val end = g0 + n
        var mm = m0
        // the filter, in a loop of its own (no branches: it is most of the cost)
        while (5 * mm < end) {
            // taps: inputs 5m-8 .. 5m, at local index 2 * (5m - 8 - g0 + 8)
            var q = (2 * (5 * mm - g0)).toInt()
            if (q < 0) q = 0 // (only before the stream's first 8 samples)
            var o = (mm and 3).toInt() * 18
            var a = 0f; var b = 0f
            for (j in 0 until 9) { val x = xf[q]; val y = xf[q + 1]; val u = W[o]; val v = W[o + 1]; a += x * u - y * v; b += x * v + y * u; q += 2; o += 2 }
            val k = (mm and MASK.toLong()).toInt()
            ringRe[k] = a; ringIm[k] = b; pwr[k] = a * a + b * b
            mm++
        }
        // then the power, the floor and the trigger over the new samples
        var rb = this.rb; var floor = this.floor
        val gate = ZbOpt.gate * 64
        var t = m0
        while (t < mm) {
            rb += pwr[(t and MASK.toLong()).toInt()] - pwr[((t - 64) and MASK.toLong()).toInt()]
            if ((t and 15L) == 0L) {
                if ((t and 4095L) == 0L) { rb = 0.0; for (j in t - 63..t) rb += pwr[(j and MASK.toLong()).toInt()] }
                // the noise floor: down fast, up only slowly (frames come and go, the floor stays)
                val wp = rb / 64
                floor = if (floor <= 0) max(wp, 1e-3) else if (wp < floor) max(1e-3, floor + 0.3 * (wp - floor)) else floor + 3e-4 * (wp - floor)
            }
            if (pending >= 0) {
                if (t + 1 >= pendingNeed) { m = t + 1; this.rb = rb; this.floor = floor; decode() }
            } else if ((t and 1L) == 0L && t >= 128 && t >= skipTo && rb > gate * floor) {
                m = t + 1; this.rb = rb; this.floor = floor
                look(t)
            }
            t++
        }
        m = mm; this.rb = rb; this.floor = floor
    }

    /**
     * The preamble trigger at sample m: the correlation of the last 64 samples with symbol 0 (the preamble symbol), in
     * 8-sample segments summed noncoherently. Random signals (noise, Wi-Fi) almost never correlate that well with a
     * 32-chip sequence.
     */
    private fun look(m: Long) {
        looks++
        val re = ringRe; val im = ringIm; val tr = tr(0, 0); val ti = ti(0, 0)
        val s0 = m - 63; val w = (s0 and MASK.toLong()).toInt()
        if (w + 64 > RING) return // (once every 16 ms: the window wraps the ring)
        // the first half first, then (rarely) the whole: half the work on the Wi-Fi that fills the channel
        var tot = 0.0; var e = 0.0
        var g = 0
        while (g < 64) {
            var a = 0.0; var c = 0.0
            var q = w + g
            for (j in g until g + 8) { val ur = re[q]; val ui = im[q]; a += ur * tr[j] + ui * ti[j]; c += ui * tr[j] - ur * ti[j]; if (g < 32) e += ur * ur + ui * ui; q++ }
            tot += sqrt(a * a + c * c)
            if (g == 24 && tot * tot < ZbOpt.pre * 0.5 * e) return
            g += 8
        }
        if (tot * tot > ZbOpt.thr * rb && notTone(m)) {
            pending = s0 - 2; pendingNeed = s0 + FIRST; triggers++
        }
    }

    /** A preamble is periodic at 64 samples but not at 32; a carrier is periodic at both. */
    private fun notTone(m: Long): Boolean {
        var ar = 0.0; var ai = 0.0; var e = 0.0
        for (j in m - 95..m) {
            val a = (j and MASK.toLong()).toInt(); val b = ((j - 32) and MASK.toLong()).toInt()
            ar += ringRe[a] * ringRe[b] + ringIm[a] * ringIm[b]
            ai += ringIm[a] * ringRe[b] - ringRe[a] * ringIm[b]
            e += ringRe[a] * ringRe[a] + ringIm[a] * ringIm[a]
        }
        return hypot(ar, ai) < 0.6 * e
    }

    private fun decode() {
        val t0 = pending
        val from = max(t0 - 64, m - RING + 1)
        val n = (m - from).toInt()
        val re = FloatArray(n); val im = FloatArray(n)
        for (j in 0 until n) { val k = ((from + j) and MASK.toLong()).toInt(); re[j] = ringRe[k]; im[j] = ringIm[k] }
        val r = zbDecodeAt(re, im, (t0 - from).toInt())
        if (r != null && r.psdu == null) { pendingNeed = from + r.need; return }
        pending = -1
        if (r == null) { skipTo = t0 + ZbOpt.fail * SYM; return }
        val psdu = r.psdu!!
        val ok = crc16Kermit(psdu, psdu.size - 2) == ((psdu[psdu.size - 2].toInt() and 0xFF) or ((psdu[psdu.size - 1].toInt() and 0xFF) shl 8))
        var p = 0.0
        val endAbs = from + r.end
        var j = t0 + 2 * SYM
        while (j < endAbs) { p += pwr[(j and MASK.toLong()).toInt()]; j++ }
        p /= max(1L, endAbs - t0 - 2 * SYM).toDouble()
        val snrDb = round(10 * log10(max(1e-9, p / max(1e-9, floor) - 1)) * 10) / 10
        skipTo = if (ok) endAbs else t0 + ZbOpt.fail * SYM
        if (ok) frames++
        onFrame(ZbFrame(ch, psdu, ok, snrDb, t0))
    }
}

// ---- the MAC header

class ZbMac(
    /** beacon, data, ack, command, multipurpose, fragment, extended, proprietary */
    val type: String,
    val ft: Int,
    val security: Boolean,
    val ackReq: Boolean,
    val pending: Boolean,
    val version: Int,
) {
    var seq: Int? = null
    var dstPan: Int? = null
    var srcPan: Int? = null
    /** short (4 hex digits) or extended (16 hex digits, most significant first) */
    var dst: String? = null
    var src: String? = null
    var payload: ByteArray = ByteArray(0)
    /** the MAC command id (command frames) */
    var cmd: Int? = null
}

private val FT_NAMES = arrayOf("beacon", "data", "ack", "command", "reserved", "multipurpose", "fragment", "extended")
private fun addrHex(b: ByteArray, i: Int, n: Int): String { val sb = StringBuilder(); for (k in n - 1 downTo 0) sb.append("%02x".format(b[i + k].toInt() and 0xFF)); return sb.toString() }
private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

/** Reads the MAC header of a frame with a good FCS (the FCS still on the end). */
fun zbParseMac(p: ByteArray): ZbMac? {
    if (p.size < 5) return null
    val end = p.size - 2
    val ft = u8(p, 0) and 7
    if (ft == 5) return parseMultipurpose(p, end)
    // frame type 4 is reserved: some products put their own MAC on the 802.15.4 radio
    if (ft == 4) return ZbMac("proprietary", ft, false, false, false, -1).also { it.payload = p.copyOfRange(0, end) }
    val fc = u8(p, 0) or (u8(p, 1) shl 8)
    val security = fc and 8 != 0; val pending = fc and 16 != 0; val ackReq = fc and 32 != 0; val panComp = fc and 64 != 0; val seqSup = fc and 0x100 != 0
    val dam = (fc shr 10) and 3; val version = (fc shr 12) and 3; val sam = (fc shr 14) and 3
    val r = ZbMac(FT_NAMES[ft], ft, security, ackReq, pending, version)
    var i = 2
    if (!(version == 2 && seqSup)) r.seq = u8(p, i++)
    // PAN ID presence: 2003/2006 frames (version 0, 1) carry the source PAN unless PAN ID compression is set
    var dstPan = dam != 0; var srcPan = sam != 0 && !panComp
    if (version == 2) {
        // 802.15.4-2015 table 7-2
        if (dam != 0 && sam != 0) { dstPan = !panComp; srcPan = false }
        else if (dam != 0) { dstPan = !panComp; srcPan = false }
        else if (sam != 0) { dstPan = false; srcPan = !panComp }
        else { dstPan = panComp; srcPan = false }
    }
    fun need(n: Int) = i + n <= end
    if (dstPan) { if (!need(2)) return r; r.dstPan = u8(p, i) or (u8(p, i + 1) shl 8); i += 2 }
    if (dam == 2 || dam == 3) { val n = if (dam == 2) 2 else 8; if (!need(n)) return r; r.dst = addrHex(p, i, n); i += n }
    if (srcPan) { if (!need(2)) return r; r.srcPan = u8(p, i) or (u8(p, i + 1) shl 8); i += 2 }
    else if (sam != 0 && r.dstPan != null && version < 2) r.srcPan = r.dstPan
    if (sam == 2 || sam == 3) { val n = if (sam == 2) 2 else 8; if (!need(n)) return r; r.src = addrHex(p, i, n); i += n }
    if (security) {
        // auxiliary security header: control, frame counter, key identifier
        if (!need(5)) return r
        val sc = u8(p, i); val kim = (sc shr 3) and 3; val counterSup = version == 2 && sc and 0x20 != 0
        i += 1 + (if (counterSup) 0 else 4) + intArrayOf(0, 1, 5, 9)[kim]
    }
    if (ft == 3 && !security && i < end) r.cmd = u8(p, i)
    r.payload = p.copyOfRange(min(i, end), end)
    return r
}

/** 802.15.4-2015 multipurpose frames (frame type 5): a one-byte frame control unless the long-FC bit is set. */
private fun parseMultipurpose(p: ByteArray, end: Int): ZbMac {
    val longFc = u8(p, 0) and 8 != 0
    val fc = if (longFc) u8(p, 0) or (u8(p, 1) shl 8) else u8(p, 0)
    val dam = (fc shr 4) and 3; val sam = (fc shr 6) and 3
    val panPresent = longFc && fc and 0x100 != 0; val security = longFc && fc and 0x200 != 0; val seqSup = longFc && fc and 0x400 != 0
    val r = ZbMac("multipurpose", 5, security, longFc && fc and 0x4000 != 0, longFc && fc and 0x800 != 0, if (longFc) (fc shr 12) and 3 else 2)
    var i = if (longFc) 2 else 1
    if (!seqSup) r.seq = u8(p, i++)
    if (panPresent && i + 2 <= end) { r.dstPan = u8(p, i) or (u8(p, i + 1) shl 8); i += 2 }
    if (dam >= 2) { val n = if (dam == 2) 2 else 8; if (i + n <= end) { r.dst = addrHex(p, i, n); i += n } }
    if (sam >= 2) { val n = if (sam == 2) 2 else 8; if (i + n <= end) { r.src = addrHex(p, i, n); i += n } }
    r.payload = p.copyOfRange(min(i, end), end)
    return r
}

/** What the payload says above the MAC: Zigbee NWK (frame control, addresses, security), 6LoWPAN (Thread/Matter). */
fun zbUpper(m: ZbMac): String {
    val p = m.payload
    if (m.security) return "MAC-encrypted"
    if (m.ft == 0) {
        // beacon payload: superframe spec(2) GTS(1) pending(1) then the Zigbee beacon payload (protocol id 0)
        if (p.size >= 4 + 15 && u8(p, 4) == 0) return "Zigbee beacon"
        if (p.size >= 4 + 4 && u8(p, 4) == 3) return "Thread beacon"
        return "beacon"
    }
    if (m.ft != 1 || p.isEmpty()) return ""
    val d = u8(p, 0)
    if ((d and 0xE0) == 0x60 || d == 0x41 || (d and 0xC0) == 0x80 || (d and 0xF8) == 0xC0 || (d and 0xF8) == 0xE0) return "6LoWPAN (Thread/Matter)"
    if (p.size >= 8) {
        val nfc = u8(p, 0) or (u8(p, 1) shl 8); val ntype = nfc and 3; val proto = (nfc shr 2) and 15
        if ((proto == 2 || proto == 3) && ntype <= 1) return (if (nfc and 0x200 != 0) "Zigbee NWK, encrypted" else "Zigbee NWK") + (if (ntype == 1) " command" else "")
    }
    return ""
}
