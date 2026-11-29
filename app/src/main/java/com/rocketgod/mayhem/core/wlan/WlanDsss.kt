package com.rocketgod.mayhem.core.wlan

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot

/**
 * 802.11b DSSS receiver at 1 and 2 Mbps (long and short preamble) straight from 20 Msps, port of
 * web/src/dsp/wlan/dsss.ts: one Barker symbol is exactly 20 samples, so the despreader is a 20-tap correlation taken
 * once per symbol, at the quarter-sample phase where the preamble correlates best, nudged early or late as the burst
 * goes on. DBPSK/DQPSK differential detection, the self-synchronizing descrambler, the long or short SFD, the PLCP
 * header CRC and the FCS. 5.5 and 11 Mbps (CCK) frames are recognized from their header and counted, not read.
 */

private val BARKER = intArrayOf(1, -1, 1, 1, -1, 1, 1, 1, -1, -1, -1)
/** Tuning: early/late tracking, and how far above the mean the Barker phase must peak. */
object DsssOpt { @JvmField var track = true; @JvmField var peak = 1.2 }
private const val L = 20
private const val FR = 4
private const val SFD_LONG = 0xF3A0
private const val SFD_SHORT = 0x05CF

/** Self-synchronizing descrambler x^7 + x^4 + 1 (out = in ^ in[-4] ^ in[-7]); state bit 0 = the newest input. */
private fun descramble(bits: ByteArray, from: Int, n: Int, state: Int): ByteArray {
    val out = ByteArray(n)
    var reg = state
    for (i in 0 until n) {
        val b = bits[from + i].toInt()
        out[i] = (b xor ((reg shr 3) and 1) xor ((reg shr 6) and 1)).toByte()
        reg = ((reg shl 1) or b) and 0x7F
    }
    return out
}
/** The descrambler state after the 7 raw bits ending just before [at]. */
private fun stateBefore(raw: ByteArray, at: Int): Int {
    var reg = 0
    for (i in at - 7 until at) reg = ((reg shl 1) or (if (i >= 0) raw[i].toInt() else 0)) and 0x7F
    return reg
}
private fun crc16Ccitt(bits: ByteArray, n: Int): Int {
    var reg = 0xFFFF
    for (i in 0 until n) {
        val fb = ((reg shr 15) and 1) xor bits[i].toInt()
        reg = (reg shl 1) and 0xFFFF
        if (fb != 0) reg = reg xor 0x1021
    }
    return reg xor 0xFFFF
}
private fun field(bits: ByteArray, at: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = v or (bits[at + i].toInt() shl i); return v }

class DsssFrame(
    /** "long" or "short" */
    val preamble: String,
    /** Mbps from the SIGNAL field (0 when unknown) */
    val rate: Double,
    val lengthUs: Int,
    val hdrOk: Boolean,
    /** burst-relative sample just after the frame */
    val end: Int,
) {
    var psdu: ByteArray? = null
    var fcsOk: Boolean = false
    /** the frame ran past the end of the burst */
    var cut: Boolean = false
}

/** Templates at quarter-sample timing: TPLQ[f][k] is tap k (0..20) for a symbol starting f/4 of a sample after its first tap. */
private val TPLQ = Array(FR) { f -> FloatArray(L + 1) { k -> val t = k - f.toDouble() / FR; if (t < 0 || t >= L) 0f else BARKER[floor(11 * t / L).toInt()].toFloat() / L } }

/** Correlates one symbol at quarter-sample position q into out[2k], out[2k+1]. */
private fun despread(re: FloatArray, im: FloatArray, q: Int, out: DoubleArray, k: Int) {
    val n = q shr 2; val t = TPLQ[q and 3]
    var a = 0.0; var b = 0.0
    for (j in 0..L) { val w = t[j]; a += re[n + j] * w; b += im[n + j] * w }
    out[2 * k] = a; out[2 * k + 1] = b
}

/**
 * Timing, coarse: the whole-sample phase with the most Barker correlation over 40 symbols of the SYNC field, or -1
 * when nothing peaks. A DSSS signal peaks sharply at one phase (the Barker sidelobes are 1/11); OFDM and noise
 * correlate about evenly, and are turned away here for the price of 40 symbols (needs 880 samples).
 */
fun dsssPhase(re: FloatArray, im: FloatArray): Int {
    if (re.size < 44 * L + 2) return -1
    val tmp = DoubleArray(2); val eP20 = DoubleArray(L)
    var best = 0; var sum = 0.0
    for (p in 0 until L) {
        var e = 0.0
        for (m in 2 until 42) { despread(re, im, FR * (p + L * m), tmp, 0); e += hypot(tmp[0], tmp[1]) }
        eP20[p] = e; sum += e
        if (e > eP20[best]) best = p
    }
    return if (eP20[best] < DsssOpt.peak * sum / L) -1 else best
}

/** Decodes the 802.11b frame at the start of a burst (re/im from [off]); null when no SFD is found. */
fun dsssDecode(re0: FloatArray, im0: FloatArray, off: Int = 0): DsssFrame? {
    val re = if (off == 0) re0 else re0.copyOfRange(off, re0.size)
    val im = if (off == 0) im0 else im0.copyOfRange(off, im0.size)
    val nsymMax = (re.size - L - 2) / L
    if (nsymMax < 200) return null
    val tmp = DoubleArray(2)
    val best = dsssPhase(re, im)
    if (best < 0) return null
    // fine: quarter samples around it over 120 symbols
    var bq = FR * best; var bestE = -1.0
    val probe = minOf(122, nsymMax - 1)
    for (q in FR * best - 3..FR * best + 3) {
        var e = 0.0
        for (m in 2 until probe) { despread(re, im, q + FR * L * m, tmp, 0); e += hypot(tmp[0], tmp[1]) }
        if (e > bestE) { bestE = e; bq = q }
    }
    if (bq < 1) bq += FR * L
    // despread symbol by symbol, nudging the timing a quarter sample early or late every 16 symbols; first only as far
    // as the SFD can be, then (when there is one) the rest
    val sym = DoubleArray(2 * nsymMax)
    var pos = bq; var n = 0; var eE = 0.0; var eL = 0.0; var eP = 0.0
    fun run(to: Int) {
        while (n < to) {
            val q = pos + n * FR * L
            if ((q shr 2) + L + 2 >= re.size || q < 1) break
            despread(re, im, q, sym, n)
            if (DsssOpt.track && (n and 3) == 0) {
                despread(re, im, q - 1, tmp, 0); eE += hypot(tmp[0], tmp[1])
                despread(re, im, q + 1, tmp, 0); eL += hypot(tmp[0], tmp[1])
                eP += hypot(sym[2 * n], sym[2 * n + 1])
                if ((n and 15) == 12) {
                    if (eE > eP && eE > eL) pos-- else if (eL > eP && eL > eE) pos++
                    eE = 0.0; eL = 0.0; eP = 0.0
                }
            }
            n++
        }
    }
    val dRe = DoubleArray(nsymMax); val dIm = DoubleArray(nsymMax); val raw = ByteArray(nsymMax)
    fun diff(a: Int, b: Int) {
        for (i in a until b) {
            val ar = sym[2 * i]; val ai = sym[2 * i + 1]; val br = sym[2 * i + 2]; val bi = sym[2 * i + 3]
            dRe[i] = br * ar + bi * ai; dIm[i] = bi * ar - br * ai
            raw[i] = if (dRe[i] < 0) 1 else 0
        }
    }
    run(minOf(nsymMax, 480))
    val ndHead = n - 1
    if (ndHead < 100) return null
    diff(0, ndHead)
    val db = descramble(raw, 0, ndHead, 0)
    for ((sfd, kind) in listOf(SFD_LONG to "long", SFD_SHORT to "short")) {
        val lim = minOf(ndHead - 64, 400)
        for (i in 0 until lim) {
            var okb = true
            for (k in 0 until 16) if (db[i + k].toInt() != ((sfd shr k) and 1)) { okb = false; break }
            if (!okb) continue
            // the header says how long the frame is: despread only that far
            val hdrEnd = i + 16 + (if (kind == "long") 48 else 24)
            val peek = finish(dRe, dIm, raw, i + 16, kind, bq shr 2, ndHead)
            if (peek == null || !peek.hdrOk || (peek.rate != 1.0 && peek.rate != 2.0)) return peek
            run(minOf(nsymMax, hdrEnd + peek.lengthUs + 2))
            val nd = n - 1
            diff(ndHead, nd)
            return finish(dRe, dIm, raw, i + 16, kind, bq shr 2, nd)
        }
    }
    return null
}

/** DQPSK dibits: phase change 0 -> 00, +pi/2 -> 01, pi -> 11, -pi/2 -> 10. */
private fun dqpsk(dRe: DoubleArray, dIm: DoubleArray, from: Int, n: Int): ByteArray {
    val out = ByteArray(2 * n)
    for (i in 0 until n) {
        val q = (((Math.round(atan2(dIm[from + i], dRe[from + i]) / (PI / 2)) % 4).toInt()) + 4) % 4
        out[2 * i] = if (q == 2 || q == 3) 1 else 0
        out[2 * i + 1] = if (q == 1 || q == 2) 1 else 0
    }
    return out
}

private fun finish(dRe: DoubleArray, dIm: DoubleArray, raw: ByteArray, hstart: Int, kind: String, phase: Int, nd: Int): DsssFrame? {
    val hdrRaw: ByteArray; val pstart: Int
    if (kind == "long") {
        if (hstart + 48 > nd) return null
        hdrRaw = raw.copyOfRange(hstart, hstart + 48); pstart = hstart + 48
    } else {
        if (hstart + 24 > nd) return null
        hdrRaw = dqpsk(dRe, dIm, hstart, 24); pstart = hstart + 24
    }
    val hdr = descramble(hdrRaw, 0, 48, stateBefore(raw, hstart))
    val hdrState = stateBefore(hdrRaw, 48)
    val signal = field(hdr, 0, 8); val lengthUs = field(hdr, 16, 16)
    var crcRx = 0
    for (i in 0 until 16) crcRx = (crcRx shl 1) or hdr[32 + i].toInt()
    val hdrOk = crcRx == crc16Ccitt(hdr, 32)
    val rate = when (signal) { 0x0A -> 1.0; 0x14 -> 2.0; 0x37 -> 5.5; 0x6E -> 11.0; else -> 0.0 }
    // symbol index -> burst sample: symbol i+1 of the differential stream
    val end = phase + (pstart + 1 + lengthUs) * L
    val f = DsssFrame(kind, rate, lengthUs, hdrOk, end)
    if (!hdrOk || (rate != 1.0 && rate != 2.0)) return f
    val nbytes = floor(lengthUs * rate / 8).toInt()
    val pr: ByteArray
    if (rate == 1.0) {
        if (pstart + nbytes * 8 > nd) { f.cut = true; return f }
        pr = raw.copyOfRange(pstart, pstart + nbytes * 8)
    } else {
        if (pstart + nbytes * 4 > nd) { f.cut = true; return f }
        pr = dqpsk(dRe, dIm, pstart, nbytes * 4)
    }
    val pb = descramble(pr, 0, nbytes * 8, hdrState)
    val psdu = ByteArray(nbytes)
    for (i in 0 until nbytes * 8) psdu[i shr 3] = (psdu[i shr 3].toInt() or (pb[i].toInt() shl (i and 7))).toByte()
    f.psdu = psdu; f.fcsOk = fcsOk(psdu)
    return f
}
