package com.rocketgod.mayhem.core.cell

import com.rocketgod.mayhem.core.Dsp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/*
 * 5G NR cell search, receive only: SS/PBCH blocks on the synchronization raster, PSS and SSS (the PCI), the PBCH DMRS
 * (the SSB index), and the MIB through the polar decoder. Same as web nr.ts.
 * 38.104 5.4.3 (GSCN), 38.211 7.4.2 (PSS, SSS), 7.4.1.4 (PBCH DMRS), 7.3.3 (PBCH), 7.4.3.1 (SSB grid),
 * 38.212 7.1 (BCH), 38.213 4.1 (SSB cases), 38.331 MIB.
 * One FFT of the whole block, then for every raster point in the span its bins are cut out and the PSS correlations
 * done in that small spectrum. A hit is demodulated from a wider cut of the same spectrum.
 */

val CRC24C = intArrayOf(24, 23, 21, 20, 17, 15, 13, 12, 8, 4, 2, 1, 0)

class NrBand(val band: Int, val lo: Double, val hi: Double, val scs: Int, val gscnStep: Int, val gscnFirst: Int? = null)
/** NR downlink bands a HackRF reaches, with the SSB subcarrier spacing searched (38.104 Table 5.4.3.3-1). */
val NR_BANDS_AMERICAS = listOf(
    NrBand(71, 617e6, 652e6, 15_000, 1), NrBand(5, 869e6, 894e6, 15_000, 1), NrBand(25, 1930e6, 1995e6, 15_000, 1),
    NrBand(70, 1995e6, 2020e6, 15_000, 1), NrBand(66, 2110e6, 2200e6, 15_000, 1), NrBand(41, 2496e6, 2690e6, 30_000, 3, 6246),
    NrBand(48, 3550e6, 3700e6, 30_000, 1), NrBand(77, 3300e6, 4200e6, 30_000, 1),
)
val NR_BANDS_INTL = listOf(
    NrBand(28, 758e6, 803e6, 15_000, 1), NrBand(20, 791e6, 821e6, 15_000, 1), NrBand(8, 925e6, 960e6, 15_000, 1),
    NrBand(3, 1805e6, 1880e6, 15_000, 1), NrBand(1, 2110e6, 2170e6, 15_000, 1), NrBand(40, 2300e6, 2400e6, 30_000, 1),
    NrBand(38, 2570e6, 2620e6, 30_000, 1), NrBand(7, 2620e6, 2690e6, 15_000, 1), NrBand(78, 3300e6, 3800e6, 30_000, 1),
    NrBand(77, 3800e6, 4200e6, 30_000, 1),
)
private fun jsRoundD(x: Double): Long = floor(x + 0.5).toLong()
/** SS_REF of a GSCN: N x 1.2 MHz + M x 50 kHz below 3 GHz (M = 1, 3, 5), 3 GHz + N x 1.44 MHz above. */
fun gscnHz(g: Int): Double {
    if (g >= 7499) return 3000e6 + (g - 7499) * 1.44e6
    val n = jsRoundD(g / 3.0).toInt(); val m = 2 * (g - 3 * n) + 3
    return n * 1.2e6 + m * 50e3
}
fun hzGscn(hz: Double): Int {
    if (hz >= 3000e6) return 7499 + jsRoundD((hz - 3000e6) / 1.44e6).toInt()
    val n = jsRoundD((hz - 150e3) / 1.2e6).toInt(); val m = max(-1, min(1, jsRoundD((hz - 150e3 - n * 1.2e6) / 100e3).toInt()))
    return 3 * n + m
}
class NrCandidate(val gscn: Int, val hz: Double, val scs: Int, val band: Int)
/** Raster points whose whole SSB (240 subcarriers) sits inside the band and inside the middle 94% of the span. */
fun nrCandidates(centerHz: Double, fs: Double, bands: List<NrBand>): List<NrCandidate> {
    val out = ArrayList<NrCandidate>()
    for (b in bands) {
        val half = 120.0 * b.scs; val lo = max(b.lo + half, centerHz - 0.47 * fs + half); val hi = min(b.hi - half, centerHz + 0.47 * fs - half)
        if (lo > hi) continue
        for (g in hzGscn(lo) - 1..hzGscn(hi) + 1) {
            if (b.gscnFirst != null && Math.floorMod(g - b.gscnFirst, b.gscnStep) != 0) continue
            val hz = gscnHz(g)
            if (hz < lo || hz > hi || out.any { it.gscn == g }) continue
            out.add(NrCandidate(g, hz, b.scs, b.band))
        }
    }
    return out
}

// ---- sequences ----------------------------------------------------------------------------------------------
private fun mseq(init: IntArray, tap: Int): IntArray {
    val x = IntArray(127); init.copyInto(x)
    for (i in 0 until 120) x[i + 7] = (x[i + tap] + x[i]) and 1
    return x
}
private val XP = mseq(intArrayOf(0, 1, 1, 0, 1, 1, 1), 4)
private val X0 = mseq(intArrayOf(1, 0, 0, 0, 0, 0, 0), 4)
private val X1 = mseq(intArrayOf(1, 0, 0, 0, 0, 0, 0), 1)
/** PSS d(n), n = 0..126, on SSB subcarriers 56..182. */
fun nrPss(nid2: Int): IntArray = IntArray(127) { 1 - 2 * XP[(it + 43 * nid2) % 127] }
/** SSS d(n), n = 0..126, on SSB subcarriers 56..182 of symbol 2. */
fun nrSss(nid1: Int, nid2: Int): IntArray {
    val m0 = 15 * (nid1 / 112) + 5 * nid2; val m1 = nid1 % 112
    return IntArray(127) { (1 - 2 * X0[(it + m0) % 127]) * (1 - 2 * X1[(it + m1) % 127]) }
}
/** PBCH DMRS r(m), m = 0..143, as +-1 pairs (the 1/sqrt 2 left out) for i_SSB-bar (0..7). */
fun nrDmrs(pci: Int, ibar: Int): IntArray {
    val c = gold(2048L * (ibar + 1) * (pci / 4 + 1) + 64L * (ibar + 1) + (pci % 4), 288)
    return IntArray(288) { 1 - 2 * c[it] }
}
class PbchRes(val dmrs: IntArray, val data: IntArray)
/** SSB grid positions of the PBCH: DMRS and data REs, each as symbol * 240 + k, in mapping order. */
fun nrPbchRes(pci: Int): PbchRes {
    val v = pci % 4; val dm = ArrayList<Int>(); val da = ArrayList<Int>()
    for (l in 1..3) for (k in 0 until 240) {
        if (l == 2 && k >= 48 && k < 192) continue
        if (k % 4 == v) dm.add(l * 240 + k) else da.add(l * 240 + k)
    }
    return PbchRes(dm.toIntArray(), da.toIntArray())
}

// ---- BCH payload (38.212 7.1.1, 7.1.2) ----------------------------------------------------------------------
private val PG = intArrayOf(16, 23, 18, 17, 8, 30, 10, 6, 24, 7, 0, 5, 3, 2, 1, 4, 9, 11, 12, 13, 14, 15, 19, 20, 21, 22, 25, 26, 27, 28, 29, 31)
private val PAYLOAD_MAP: IntArray = run {
    val m = IntArray(32); var jS = 0; var jO = 14
    for (i in 0 until 32) m[i] = when {
        i in 1..6 || i in 24..27 -> PG[jS++]
        i == 28 -> PG[10]
        i >= 29 -> PG[11 + i - 29]
        else -> PG[jO++]
    }
    m
}
private val UNSCRAMBLED = setOf(PAYLOAD_MAP[25], PAYLOAD_MAP[26], PAYLOAD_MAP[28])
private fun scrambleSeq(pci: Int, v: Int): ByteArray {
    val mm = 29; val c = gold(pci, 32 + 3 * mm); val s = ByteArray(32); var j = 0
    for (i in 0 until 32) s[i] = if (i in UNSCRAMBLED) 0.toByte() else c[j++ + v * mm]
    return s
}
/** The 32-bit payload to the 56 bits the polar code carries. */
fun bchEncodeBits(abar: ByteArray, pci: Int): ByteArray {
    val a = ByteArray(32)
    for (i in 0 until 32) a[PAYLOAD_MAP[i]] = (abar[i].toInt() and 1).toByte()
    val s = scrambleSeq(pci, 2 * (abar[25].toInt() and 1) + (abar[26].toInt() and 1))
    for (i in 0 until 32) a[i] = (a[i].toInt() xor s[i].toInt()).toByte()
    val c = ByteArray(56); a.copyInto(c); crcBits(a, CRC24C).copyInto(c, 32)
    return c
}
fun bchDecodeBits(c: ByteArray, pci: Int): ByteArray {
    val a = c.copyOf(32); val s = scrambleSeq(pci, 2 * a[PAYLOAD_MAP[25]] + a[PAYLOAD_MAP[26]])
    for (i in 0 until 32) a[i] = (a[i].toInt() xor s[i].toInt()).toByte()
    return ByteArray(32) { a[PAYLOAD_MAP[it]] }
}
private val PBCH_INFO = polarInfoSet(512, 56)
/** The 864 PBCH bits (before the PBCH scrambling) for a payload. */
fun pbchEncode(abar: ByteArray, pci: Int): ByteArray = polarEncode(bchEncodeBits(abar, pci), 512, 864, true)
/** PBCH scrambling sequence for SSB index bits v (38.211 7.3.3.1). */
fun pbchScramble(pci: Int, v: Int): ByteArray = gold(pci, 864 * (v + 1)).copyOfRange(v * 864, v * 864 + 864)
/** Decodes 864 descrambled LLRs: the 32-bit payload, or null when no list path passes the CRC. */
fun pbchDecodeLlr(llr: FloatArray, pci: Int, listSize: Int = 8): ByteArray? {
    val d = polarDematch(llr, 512, 56)
    for (u in polarScl(d, PBCH_INFO, listSize)) {
        val c = polarBits(u, PBCH_INFO, 56, true); val p = crcBits(c, CRC24C, 32)
        if ((0 until 24).all { p[it] == c[32 + it] }) return bchDecodeBits(c, pci)
    }
    return null
}

data class NrMib(
    val sfn: Int, val halfFrame: Int, val scsCommon: Int, val kSsb: Int, val dmrsTypeAPos: Int,
    val coreset0: Int, val searchSpace0: Int, val barred: Boolean, val intraFreqReselection: Boolean, val sib1: Boolean,
)
private fun bitsAt(b: ByteArray, from: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = 2 * v + b[from + i]; return v }
/** The MIB fields from the payload (FR1). */
fun parseNrMib(a: ByteArray, scs: Int): NrMib? {
    if (a[0].toInt() != 0) return null
    val kSsb = 16 * a[29] + bitsAt(a, 8, 4)
    return NrMib(bitsAt(a, 1, 6) * 16 + bitsAt(a, 24, 4), a[28].toInt(), if (a[7].toInt() != 0) 30 else 15, kSsb, if (a[12].toInt() != 0) 3 else 2,
        bitsAt(a, 13, 4), bitsAt(a, 17, 4), a[21].toInt() == 0, a[22].toInt() == 0, kSsb <= 23)
}
/** The payload bits for a MIB (tests). */
fun nrMibBits(m: NrMib, lmax: Int, ssbIndex: Int): ByteArray {
    val a = ByteArray(32)
    fun put(from: Int, n: Int, v: Int) { for (i in 0 until n) a[from + i] = ((v shr (n - 1 - i)) and 1).toByte() }
    put(1, 6, m.sfn shr 4); a[7] = if (m.scsCommon == 15 || m.scsCommon == 60) 0 else 1; put(8, 4, m.kSsb and 15); a[12] = if (m.dmrsTypeAPos == 3) 1 else 0
    put(13, 4, m.coreset0); put(17, 4, m.searchSpace0); a[21] = if (m.barred) 0 else 1; a[22] = if (m.intraFreqReselection) 0 else 1
    put(24, 4, m.sfn and 15); a[28] = m.halfFrame.toByte(); a[29] = ((m.kSsb shr 4) and 1).toByte()
    if (lmax == 64) put(29, 3, ssbIndex shr 3)
    return a
}

// ---- search ---------------------------------------------------------------------------------------------------
class NrHit(
    val gscn: Int, val hz: Double, val band: Int, val scs: Int, val pci: Int, val ssbIndex: Int, val lmax: Int,
    val metric: Double, val sssRatio: Double, val snrDb: Double, val cfoHz: Double, val at: Double, val mib: NrMib?,
)
private fun nextPow2(n: Double): Int = 1 shl max(1, ceil(ln(max(2.0, n)) / ln(2.0) - 1e-9).toInt())
private fun ifft(re: FloatArray, im: FloatArray) {
    for (i in im.indices) im[i] = -im[i]
    Dsp.fft(re, im)
    val s = 1f / re.size
    for (i in re.indices) { re[i] *= s; im[i] = -im[i] * s }
}
private fun cut(sr: FloatArray, si: FloatArray, b0: Double, m: Int, keepBins: Int, outR: FloatArray, outI: FloatArray) {
    val p = sr.size; val c = jsRoundD(b0).toInt(); val lim = min(keepBins, m / 2 - 1)
    outR.fill(0f); outI.fill(0f)
    for (r in -lim..lim) { val src = Math.floorMod(c + r, p); val dst = Math.floorMod(r, m); outR[dst] = sr[src]; outI[dst] = si[src] }
}
private class Replicas(val r: Array<FloatArray>, val i: Array<FloatArray>, val len: Int, val energy: Double)
private val replicaCache = LinkedHashMap<String, Replicas>()
private fun replicas(fs: Double, scs: Int, m: Int): Replicas = synchronized(replicaCache) {
    val key = "$fs|$scs|$m"
    replicaCache[key]?.let { return it }
    val len = jsRoundD(fs / scs).toInt(); var energy = 0.0
    val rr = Array(3) { FloatArray(m) }; val ri = Array(3) { FloatArray(m) }
    for (nid2 in 0 until 3) {
        val d = nrPss(nid2)
        for (n in 0 until len) {
            var a = 0.0; var b = 0.0
            for (i in 0 until 127) { val ph = 2 * PI * (i - 64) * scs * n / fs; a += d[i] * cos(ph); b += d[i] * sin(ph) }
            rr[nid2][n] = a.toFloat(); ri[nid2][n] = b.toFloat()
            if (nid2 == 0) energy += a * a + b * b
        }
        Dsp.fft(rr[nid2], ri[nid2])
    }
    val out = Replicas(rr, ri, len, energy)
    replicaCache[key] = out
    if (replicaCache.size > 8) replicaCache.remove(replicaCache.keys.first())
    out
}

/**
 * Searches a block (at least 20 ms for one SSB period) for SS/PBCH blocks at every raster point in the span.
 * One hit per cell (raster point and PCI), strongest SSB, with its MIB when the PBCH decodes.
 */
fun nrSearch(xr: FloatArray, xi: FloatArray, fs: Double, centerHz: Double, cands: List<NrCandidate>, ppm: Double = 0.0, threshold: Double = 0.25): List<NrHit> {
    if (cands.isEmpty()) return emptyList()
    val p = min(nextPow2(min(xr.size.toDouble(), ceil(fs * 0.0215))), 1 shl 21); val used = min(xr.size, p)
    val sr = FloatArray(p); val si = FloatArray(p)
    xr.copyInto(sr, 0, 0, used); xi.copyInto(si, 0, 0, used)
    Dsp.fft(sr, si)
    val binHz = fs / p; val hits = ArrayList<NrHit>()
    for (c in cands) {
        val off = c.hz * (1 + ppm * 1e-6) - centerHz
        val m = nextPow2(p * 128.0 * c.scs / fs - 1)
        if (m >= p) continue
        val fo = fs * m / p; val rep = replicas(fo, c.scs, m); val valid = floor(used.toDouble() * m / p).toInt() - rep.len
        if (valid <= 0) continue
        val yR = FloatArray(m); val yI = FloatArray(m)
        cut(sr, si, off / binHz, m, jsRoundD(64.0 * c.scs / binHz).toInt(), yR, yI)
        val yr = yR.copyOf(); val yi = yI.copyOf(); ifft(yr, yi)
        val cum = DoubleArray(m + 1)
        for (n in 0 until m) cum[n + 1] = cum[n] + yr[n] * yr[n] + yi[n] * yi[n]
        for (nid2 in 0 until 3) {
            val cr = FloatArray(m); val ci = FloatArray(m); val rR = rep.r[nid2]; val rI = rep.i[nid2]
            for (k in 0 until m) { cr[k] = yR[k] * rR[k] + yI[k] * rI[k]; ci[k] = yI[k] * rR[k] - yR[k] * rI[k] }
            ifft(cr, ci)
            var best = -1; var bestM = 0.0
            for (t in 0 until valid) {
                val e = cum[t + rep.len] - cum[t]
                if (e <= 0) continue
                val mm = (cr[t].toDouble() * cr[t] + ci[t].toDouble() * ci[t]) / (e * rep.energy)
                if (mm > bestM) { bestM = mm; best = t }
            }
            if (best < 0 || bestM < threshold) continue
            val hit = demodSsb(sr, si, binHz, off, c, best / fo, nid2, bestM)
            if (hit != null && hits.none { it.gscn == hit.gscn && it.pci == hit.pci }) hits.add(hit)
        }
    }
    return hits
}

private fun symbol(yr: FloatArray, yi: FloatArray, fs: Double, scs: Int, t: Double, cpBack: Int, outR: FloatArray, outI: FloatArray, at: Int) {
    val n = floor(fs / scs).toInt(); val n0 = jsRoundD(t - cpBack).toInt()
    for (k in 0 until 240) {
        val w = -2 * PI * (k - 120) * scs / fs; val cw = cos(w); val sw = sin(w)
        var pr = 1.0; var pi = 0.0; var ar = 0.0; var ai = 0.0
        for (q in 0 until n) {
            val j = n0 + q
            if (j >= 0 && j < yr.size) { ar += yr[j] * pr - yi[j] * pi; ai += yr[j] * pi + yi[j] * pr }
            val z = pr * cw - pi * sw; pi = pr * sw + pi * cw; pr = z
        }
        val ph = 2 * PI * (k - 120) * scs * (t - n0) / fs; val c = cos(ph); val s = sin(ph)
        outR[at + k] = ((ar * c - ai * s) / n).toFloat(); outI[at + k] = ((ar * s + ai * c) / n).toFloat()
    }
}

private fun demodSsb(sr: FloatArray, si: FloatArray, binHz: Double, off: Double, c: NrCandidate, pssAt: Double, nid2: Int, metric: Double): NrHit? {
    val p = sr.size; val fs0 = binHz * p; val m = nextPow2(p * 300.0 * c.scs / fs0)
    if (m >= p) return null
    val fs = fs0 * m / p; val yR = FloatArray(m); val yI = FloatArray(m)
    cut(sr, si, off / binHz, m, jsRoundD(122.0 * c.scs / binHz).toInt(), yR, yI)
    ifft(yR, yI)
    val pss = nrPss(nid2); val t0 = pssAt * fs; val half = floor(fs / c.scs / 2).toInt()
    var a1r = 0.0; var a1i = 0.0; var a2r = 0.0; var a2i = 0.0
    for (n in 0 until 2 * half) {
        var rr = 0.0; var ri = 0.0
        for (i in 0 until 127) { val ph = 2 * PI * (i - 64) * c.scs * n / fs; rr += pss[i] * cos(ph); ri += pss[i] * sin(ph) }
        val j = jsRoundD(t0).toInt() + n
        if (j < 0 || j >= m) continue
        val pr = yR[j] * rr + yI[j] * ri; val pi = yI[j] * rr - yR[j] * ri
        if (n < half) { a1r += pr; a1i += pi } else { a2r += pr; a2i += pi }
    }
    val cfo = atan2(a2i * a1r - a2r * a1i, a2r * a1r + a2i * a1i) / (2 * PI * half / fs)
    if (abs(cfo) > 0.6 * c.scs) return null
    for (n in 0 until m) { val ph = -2 * PI * cfo * n / fs; val cs = cos(ph); val sn = sin(ph); val r = yR[n] * cs - yI[n] * sn; yI[n] = (yR[n] * sn + yI[n] * cs).toFloat(); yR[n] = r.toFloat() }
    val sym = fs / c.scs * 2192 / 2048; val cpBack = floor(fs / c.scs * 144 / 2048 / 2).toInt()
    val gr = FloatArray(960); val gi = FloatArray(960)
    for (l in 0 until 4) symbol(yR, yI, fs, c.scs, t0 + l * sym, cpBack, gr, gi, l * 240)
    val hr = FloatArray(127) { gr[56 + it] * pss[it] }; val hi = FloatArray(127) { gi[56 + it] * pss[it] }
    var best = -1; var bestV = 0.0; var second = 0.0
    for (nid1 in 0 until 336) {
        val s = nrSss(nid1, nid2); var ar = 0.0; var ai = 0.0
        for (i in 0 until 127) { val yr = gr[480 + 56 + i]; val yi = gi[480 + 56 + i]; ar += s[i] * (yr * hr[i] + yi * hi[i]); ai += s[i] * (yi * hr[i] - yr * hi[i]) }
        val v = hypot(ar, ai)
        if (v > bestV) { second = bestV; bestV = v; best = nid1 } else if (v > second) second = v
    }
    if (best < 0 || bestV < 2 * second) return null
    val pci = 3 * best + nid2; val res = nrPbchRes(pci)
    var ibar = 0; var ibarV = -1.0
    val dm = Array(8) { nrDmrs(pci, it) }
    for (b in 0 until 8) {
        val r = dm[b]; var v = 0.0
        for (g in 0 until 144 step 12) {
            var ar = 0.0; var ai = 0.0
            for (q in g until g + 12) { val pp = res.dmrs[q]; val cr = r[2 * q]; val ci = r[2 * q + 1]; ar += gr[pp] * cr + gi[pp] * ci; ai += gi[pp] * cr - gr[pp] * ci }
            v += hypot(ar, ai)
        }
        if (v > ibarV) { ibarV = v; ibar = b }
    }
    val r = dm[ibar]
    val rawR = DoubleArray(144); val rawI = DoubleArray(144)
    for (q in 0 until 144) { val pp = res.dmrs[q]; val cr = r[2 * q]; val ci = r[2 * q + 1]; rawR[q] = (gr[pp] * cr + gi[pp] * ci) / 2.0; rawI[q] = (gi[pp] * cr - gr[pp] * ci) / 2.0 }
    val hR = HashMap<Int, Double>(); val hI = HashMap<Int, Double>()
    var sig = 0.0; var err = 0.0
    for (q in 0 until 144) {
        val pp = res.dmrs[q]
        fun seg(x: Int) = x in 0 until 144 && res.dmrs[x] / 240 == pp / 240 && abs(res.dmrs[x] - pp) == 4
        var sR = rawR[q] * 2; var sI = rawI[q] * 2; var w = 2
        for (x in intArrayOf(q - 1, q + 1)) if (seg(x)) { sR += rawR[x]; sI += rawI[x]; w++ }
        hR[pp] = sR / w; hI[pp] = sI / w
        sig += (sR / w) * (sR / w) + (sI / w) * (sI / w); err += (rawR[q] - sR / w).pow(2) + (rawI[q] - sI / w).pow(2)
    }
    var tr = 0.0; var ti = 0.0
    var k0 = pci % 4
    while (k0 < 240) { val h1r = hR[240 + k0]; val h3r = hR[720 + k0]; if (h1r != null && h3r != null) { val h1i = hI[240 + k0]!!; val h3i = hI[720 + k0]!!; tr += h3r * h1r + h3i * h1i; ti += h3i * h1r - h3r * h1i }; k0 += 4 }
    val cfoAll = cfo + atan2(ti, tr) / (2 * PI * 2 * sym / fs)
    val snrDb = 10 * log10(max(1e-9, sig / max(1e-12, err * 1.5)))
    fun chan(pp: Int): Pair<Double, Double> {
        val l = pp / 240; val k = pp % 240; val v = pci % 4
        val below = k - Math.floorMod(k - v, 4); val above = below + 4
        val br = hR[l * 240 + below]; val ar = hR[l * 240 + above]
        if (br != null && ar != null) { val w = (k - below) / 4.0; return Pair(br * (1 - w) + ar * w, hI[l * 240 + below]!! * (1 - w) + hI[l * 240 + above]!! * w) }
        if (br != null) return Pair(br, hI[l * 240 + below]!!)
        if (ar != null) return Pair(ar, hI[l * 240 + above]!!)
        return Pair(0.0, 0.0)
    }
    val llr = FloatArray(864)
    for (j in 0 until 432) {
        val pp = res.data[j]; val (cr, ci) = chan(pp)
        llr[2 * j] = (gr[pp] * cr + gi[pp] * ci).toFloat(); llr[2 * j + 1] = (gi[pp] * cr - gr[pp] * ci).toFloat()
    }
    val guess = if (c.scs == 15_000 || c.hz < 2.4e9) 4 else 8
    var mib: NrMib? = null; var lmax = guess
    for (lm in intArrayOf(guess, if (guess == 4) 8 else 4)) {
        val v = if (lm == 4) ibar and 3 else ibar
        if (lm != guess && v == (if (guess == 4) ibar and 3 else ibar)) continue
        val cs = pbchScramble(pci, v); val l2 = llr.copyOf()
        for (i in 0 until 864) if (cs[i].toInt() != 0) l2[i] = -l2[i]
        val a = pbchDecodeLlr(l2, pci)
        if (a != null) { mib = parseNrMib(a, c.scs); lmax = lm; break }
    }
    return NrHit(c.gscn, c.hz, c.band, c.scs, pci, if (lmax == 4) ibar and 3 else ibar, lmax, metric, bestV / max(1e-9, second), snrDb, cfoAll, pssAt, mib)
}
