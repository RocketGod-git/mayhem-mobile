package com.rocketgod.mayhem.core.analyzer

import com.rocketgod.mayhem.core.Dsp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * The file view's pictures: a spectrogram of any stretch of a recording (time across, frequency up), and under it
 * the amplitude and the instantaneous frequency, column by column, drawn as each column's lowest and highest.
 *
 * The frequency of a column counts only its samples at half its loudest or more (so a quiet stretch shows the signal's
 * tones, not the noise's). A window of up to 4M samples is read whole and every column is exact. A longer one is drawn
 * in two passes, so a long file shows at once and then fills in: first one FFT at the middle of each column, then up
 * to 16 spread across each column, the loudest of them kept (a short burst inside a wide column still shows). The
 * waveform of such a column comes from the samples those FFTs read.
 *
 * The FFT length follows the zoom: the geometric mean of the length that gives one bin per row of the visible band
 * and four times the samples per column, as a power of two from 64 to 16384. A band picked by the person (`band`)
 * is turned down to zero and averaged over rate / bandwidth samples before the waveform is measured, so the
 * amplitude and frequency are that signal's alone.
 *
 * Twin of web/src/dsp/analyzer/fileview.ts and FileView.swift.
 */

/** Samples [t0, t1) of the file, the visible band [f0, f1) Hz from its center, the picture's size, and the band whose waveform is drawn. */
data class ViewReq(val t0: Long, val t1: Long, val f0: Double, val f1: Double, val cols: Int, val rows: Int, val band: Pair<Double, Double>? = null)

class ViewTile(
    val pass: Int,
    val c0: Int, val c1: Int,
    /** Power, dB, (c1 - c0) columns of `rows` values each, top row (f1) first. */
    val db: FloatArray,
    /** Per column: lowest and highest amplitude (full scale 1.0), and lowest and highest frequency (Hz). */
    val amp: FloatArray,
    val fq: FloatArray,
    val fftN: Int,
)

/** Over the noise by this much (amplitude, about 3.5 dB) a column's frequency is drawn. */
const val TRACE_OVER_NOISE = 1.5

/**
 * The amplitude a column's loudest sample must reach for its frequency to be drawn: 1.5 times the noise (the 20th
 * percentile of the columns' loudest samples, columns not yet drawn left out), and never more than a quarter of the
 * loudest column, so a window that is all signal still shows it. [amp] holds each column's lowest and highest.
 * Twin of fileview.ts traceLevel.
 */
fun traceLevel(amp: FloatArray, cols: Int): Double {
    val tops = ArrayList<Float>()
    var top = 0f
    for (c in 0 until cols) { val v = amp[2 * c + 1]; if (v > 0) { tops.add(v); if (v > top) top = v } }
    if (tops.isEmpty()) return 0.0
    tops.sort()
    val floor = tops[kotlin.math.floor(0.2 * (tops.size - 1)).toInt()]
    return kotlin.math.min(0.25 * top, TRACE_OVER_NOISE * floor)
}

/** The FFT length for a view (see the top). */
fun fftLength(q: ViewReq, rate: Double): Int {
    val w = max(1.0, q.f1 - q.f0); val colSpan = max(1.0, (q.t1 - q.t0).toDouble() / q.cols)
    val nf = q.rows * rate / w; val nt = 4 * colSpan
    var n = 64
    val want = sqrt(nf * nt)
    while (n < want && n < 16384) n *= 2
    return n
}

private fun hannOf(n: Int): FloatArray = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / (n - 1))).toFloat() }

/** A column's power spectrum (dB per row) from `buf` (interleaved floats) at sample `at`, max-held into `out`. */
private fun spectrum(buf: FloatArray, at: Int, nF: Int, win: FloatArray, re: FloatArray, im: FloatArray, rate: Double, q: ViewReq, out: FloatArray, o: Int) {
    val n = buf.size shr 1
    for (k in 0 until nF) { val i = at - nF / 2 + k; val ok = i in 0 until n; re[k] = if (ok) buf[2 * i] * win[k] else 0f; im[k] = if (ok) buf[2 * i + 1] * win[k] else 0f }
    Dsp.fft(re, im)
    val w = (q.f1 - q.f0) / q.rows; val norm = 1 / (nF.toDouble() * nF * 0.25)
    for (r in 0 until q.rows) {
        val hi = q.f1 - r * w; val lo = hi - w
        val b0 = Math.round(lo / rate * nF).toInt(); var b1 = Math.round(hi / rate * nF).toInt()
        if (b1 <= b0) b1 = b0 + 1
        var p = 0.0
        for (b in b0 until b1) { val k = ((b % nF) + nF) % nF; val v = re[k].toDouble() * re[k] + im[k].toDouble() * im[k]; if (v > p) p = v }
        val db = (10 * log10(p * norm + 1e-20)).toFloat()
        if (db > out[o + r]) out[o + r] = db
    }
}

/** The amplitude and frequency extremes of samples [a, b) of `buf` (turned down by `mix` Hz and averaged over `avg`). */
private fun wave(buf: FloatArray, a: Int, b: Int, rate: Double, mix: Double, avg: Int, amp: FloatArray, fq: FloatArray, c: Int) {
    val n = buf.size shr 1
    var lo = Double.POSITIVE_INFINITY; var hi = Double.NEGATIVE_INFINITY; var flo = Double.POSITIVE_INFINITY; var fhi = Double.NEGATIVE_INFINITY
    var sr = 0.0; var si = 0.0; var pr = 0.0; var pi = 0.0; var cnt = 0
    val step = -2 * PI * mix / rate
    val ring = DoubleArray(2 * avg)
    val mags = DoubleBuf(max(1, b - a)); val freqs = DoubleBuf(max(1, b - a))
    var filled = 0; var at = 0
    for (i in max(0, a - avg - 1) until min(n, b)) {
        val ph = step * i; val cs = cos(ph); val sn = sin(ph)
        val x = buf[2 * i] * cs - buf[2 * i + 1] * sn; val y = buf[2 * i] * sn + buf[2 * i + 1] * cs
        if (filled == avg) { sr -= ring[2 * at]; si -= ring[2 * at + 1] } else filled++
        ring[2 * at] = x; ring[2 * at + 1] = y; at = (at + 1) % avg
        sr += x; si += y
        val zr = sr / filled; val zi = si / filled
        // the samples before the column count only toward the average and the phase step into its first sample
        if (i < a) { pr = zr; pi = zi; cnt++; continue }
        val m = hypot(zr, zi)
        if (m < lo) lo = m; if (m > hi) hi = m
        mags.add(m)
        if (cnt++ != 0) freqs.add(atan2(zi * pr - zr * pi, zr * pr + zi * pi) * rate / (2 * PI) + mix) else freqs.add(Double.NaN)
        pr = zr; pi = zi
    }
    // the frequency only where the signal stands: samples at half the column's loudest or more
    for (k in 0 until mags.size) { val f = freqs.a[k]; if (!f.isNaN() && mags.a[k] >= 0.5 * hi && mags.a[k] > 1e-6) { if (f < flo) flo = f; if (f > fhi) fhi = f } }
    amp[2 * c] = if (lo == Double.POSITIVE_INFINITY) 0f else lo.toFloat(); amp[2 * c + 1] = if (hi == Double.NEGATIVE_INFINITY) 0f else hi.toFloat()
    fq[2 * c] = if (flo == Double.POSITIVE_INFINITY) Float.NaN else flo.toFloat(); fq[2 * c + 1] = if (fhi == Double.NEGATIVE_INFINITY) Float.NaN else fhi.toFloat()
}

/**
 * Draw a view of a recording read through `read` (interleaved floats for samples [start, start + count)), one tile
 * of columns at a time; `stop` ends it (a newer view asked for).
 */
fun renderView(read: (Long, Int) -> FloatArray, rate: Double, q: ViewReq, emit: (ViewTile) -> Unit, stop: () -> Boolean) {
    val nF = fftLength(q, rate); val win = hannOf(nF); val re = FloatArray(nF); val im = FloatArray(nF)
    val span = q.t1 - q.t0; val colSpan = span.toDouble() / q.cols
    val mix = q.band?.let { (it.first + it.second) / 2 } ?: 0.0
    val avg = q.band?.let { max(1L, Math.round(rate / max(1.0, kotlin.math.abs(it.second - it.first)))).toInt() } ?: 1
    val tileW = 64
    fun tile(pass: Int, c0: Int, c1: Int) = ViewTile(pass, c0, c1, FloatArray((c1 - c0) * q.rows) { -200f }, FloatArray(2 * (c1 - c0)), FloatArray(2 * (c1 - c0)), nF)
    if (span + nF <= 4L shl 20) {
        val pad = nF; val buf = read(q.t0 - pad, (span + 2 * pad).toInt())
        var c0 = 0
        while (c0 < q.cols) {
            if (stop()) return
            val c1 = min(q.cols, c0 + tileW); val t = tile(1, c0, c1)
            for (c in c0 until c1) {
                val a = floor(c * colSpan).toInt(); val b = max(a + 1, floor((c + 1) * colSpan).toInt())
                val k = max(1, min(16, (b - a) / nF))
                for (j in 0 until k) spectrum(buf, pad + Math.round(a + (j + 0.5) * (b - a) / k).toInt(), nF, win, re, im, rate, q, t.db, (c - c0) * q.rows)
                wave(buf, pad + a, pad + b, rate, mix, avg, t.amp, t.fq, c - c0)
            }
            emit(t)
            c0 += tileW
        }
        return
    }
    for (pass in 1..2) {
        var c0 = 0
        while (c0 < q.cols) {
            if (stop()) return
            val c1 = min(q.cols, c0 + tileW); val t = tile(pass, c0, c1)
            for (c in c0 until c1) {
                val a = q.t0 + c * colSpan; val k = if (pass == 1) 1 else max(1, min(16, floor(colSpan / nF).toInt()))
                var lo = Float.POSITIVE_INFINITY; var hi = Float.NEGATIVE_INFINITY; var flo = Float.POSITIVE_INFINITY; var fhi = Float.NEGATIVE_INFINITY
                val amp = FloatArray(2); val fq = FloatArray(2)
                for (j in 0 until k) {
                    val at = Math.round(a + (j + 0.5) * colSpan / k)
                    val buf = read(at - nF / 2, nF)
                    spectrum(buf, nF / 2, nF, win, re, im, rate, q, t.db, (c - c0) * q.rows)
                    wave(buf, 0, nF, rate, mix, avg, amp, fq, 0)
                    lo = min(lo, amp[0]); hi = max(hi, amp[1])
                    if (!fq[0].isNaN()) { flo = min(flo, fq[0]); fhi = max(fhi, fq[1]) }
                }
                t.amp[2 * (c - c0)] = lo; t.amp[2 * (c - c0) + 1] = hi
                t.fq[2 * (c - c0)] = if (flo == Float.POSITIVE_INFINITY) Float.NaN else flo; t.fq[2 * (c - c0) + 1] = if (fhi == Float.NEGATIVE_INFINITY) Float.NaN else fhi
            }
            emit(t)
            c0 += tileW
        }
        if (colSpan <= nF) return
    }
}

/**
 * The file view's help line: touch wording on a touch screen (pinch, two fingers), the mouse's (wheel, Alt and Shift)
 * otherwise. Android and iPhone/iPad always take the touch one; the web and the Mac ask the pointer. Twin of fileview.ts.
 */
fun fileViewHelp(touch: Boolean): String {
    val head = "SELECT, drag a box over a signal, then ANALYZE reads it as a burst · MEASURE, tap for cursor A, again for B · GRID, drag across one symbol, then drag a line to fit · "
    return head + if (touch) "+ and − zoom time, F+ and F− frequency, or pinch with two fingers · PAN, drag, or move two fingers together"
    else "+ and − zoom time, F+ and F− frequency (or the wheel, Alt+wheel, Shift+wheel to pan) · PAN, drag"
}
