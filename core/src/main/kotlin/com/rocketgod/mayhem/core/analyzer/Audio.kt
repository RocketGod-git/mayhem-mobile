package com.rocketgod.mayhem.core.analyzer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * Sound and I/Q, both ways.
 *
 * In: a sound recording (a sound card on a receiver's speaker or line output, a phone's recorder) is a real signal.
 * Its analytic signal, the real samples as I and their Hilbert transform as Q, is a complex signal with the same
 * tones at the same (positive) frequencies, so its magnitude is the keyed tone's envelope and its phase steps give
 * the tone's frequency: an OOK tone keyed on and off, or the two tones of AFSK, then read exactly as an I/Q burst
 * does. The Hilbert transform is a 255-tap FIR (2 / (pi k) at odd offsets k from the middle, 0 at even ones,
 * Hamming windowed); I is the input delayed by the filter's 127 samples so the two line up.
 *
 * Out: a burst (or a whole recording) made audible: the AM envelope (for on-off and amplitude keying) or the FM
 * discriminator (for frequency keying), with its average taken out, peak-normalized, and brought to 48 kHz.
 *
 * Twin of web/src/dsp/analyzer/audio.ts and Audio.swift.
 */

/** The Hilbert filter's length (odd), and its delay. */
const val HILBERT_TAPS = 255
const val HILBERT_DELAY = (HILBERT_TAPS - 1) / 2

private val TAPS: FloatArray by lazy {
    val n = HILBERT_TAPS; val m = HILBERT_DELAY
    FloatArray(n) { i ->
        val k = i - m
        val w = 0.54 - 0.46 * cos(2 * PI * i / (n - 1))
        if (k % 2 != 0) (2 / (PI * k) * w).toFloat() else 0f
    }
}
/** The Hilbert FIR: h[k] = 2 / (pi k) for odd k, 0 for even k, k = -127..127, times a Hamming window. */
fun hilbertTaps(): FloatArray = TAPS

/**
 * The analytic signal of `real[from .. from + count)`: interleaved I, Q floats, `count` samples. Samples outside the
 * array count as zero, so a caller reading a window out of a longer recording passes the whole array (or a slice
 * with [HILBERT_DELAY] samples of margin either side) and gets the same values wherever it cuts.
 */
fun analytic(real: FloatArray, from: Int = 0, count: Int = real.size - from): FloatArray {
    val h = TAPS; val m = HILBERT_DELAY; val n = real.size; val out = FloatArray(2 * count)
    for (j in 0 until count) {
        val c = from + j
        out[2 * j] = if (c in 0 until n) real[c] else 0f
        var q = 0.0
        // h is odd-symmetric and zero at even offsets: Q = sum over odd k of h[m + k] (x[c - k] - x[c + k])
        var k = 1
        while (k <= m) {
            val a = c - k; val b = c + k
            q += h[m + k] * ((if (a in 0 until n) real[a] else 0f) - (if (b in 0 until n) real[b] else 0f))
            k += 2
        }
        out[2 * j + 1] = q.toFloat()
    }
    return out
}

/** Stereo to mono for analysis: the left channel. (A receiver's two channels are the same audio; left is what it plays.) */
fun leftOf(interleaved: FloatArray, channels: Int): FloatArray {
    if (channels <= 1) return interleaved
    val n = interleaved.size / channels
    return FloatArray(n) { interleaved[it * channels] }
}

/** The rate audio is written at. */
const val AUDIO_RATE = 48_000.0

/** Sound out of a burst: 'am' the envelope, 'fm' the discriminator. */
enum class AudioMode { AM, FM }

/**
 * Demodulate interleaved I/Q floats at `rate` to sound: AM the magnitude, FM the phase step between samples
 * (radians). The mean is removed and the result scaled so its peak is 0.9, then brought to `outRate` (see
 * [resample]).
 */
fun demodToAudio(iq: FloatArray, rate: Double, mode: AudioMode, outRate: Double = AUDIO_RATE): FloatArray {
    val n = iq.size shr 1; val x = FloatArray(n)
    var pr = 0.0; var pi = 0.0
    for (i in 0 until n) {
        val r = iq[2 * i].toDouble(); val q = iq[2 * i + 1].toDouble()
        if (mode == AudioMode.AM) x[i] = hypot(r, q).toFloat()
        else { x[i] = if (i != 0) atan2(q * pr - r * pi, r * pr + q * pi).toFloat() else 0f; pr = r; pi = q }
    }
    var mean = 0.0
    for (i in 0 until n) mean += x[i]
    mean /= max(1, n)
    var peak = 1e-9
    for (i in 0 until n) { x[i] = (x[i] - mean).toFloat(); val a = abs(x[i].toDouble()); if (a > peak) peak = a }
    for (i in 0 until n) x[i] = (x[i] * (0.9 / peak)).toFloat()
    return resample(x, rate, outRate)
}

/**
 * Change a real signal's rate: averaged over the input samples each output sample stands for (a boxcar, which
 * keeps the loudest aliasing out when slowing down), then read off by linear interpolation.
 */
fun resample(x: FloatArray, rate: Double, outRate: Double): FloatArray {
    if (abs(rate - outRate) < 1e-6) return x
    val ratio = rate / outRate; val w = max(1L, Math.round(ratio)).toInt()
    var y = x
    if (w > 1) {
        y = FloatArray(x.size)
        var s = 0.0
        for (i in x.indices) { s += x[i]; if (i >= w) s -= x[i - w]; y[i] = (s / min(i + 1, w)).toFloat() }
    }
    val m = max(1, floor(x.size / ratio).toInt()); val out = FloatArray(m)
    val lag = (w - 1) / 2.0
    for (j in 0 until m) {
        val t = min((x.size - 1).toDouble(), j * ratio + lag); val i = floor(t).toInt(); val f = t - i
        out[j] = (y[i] * (1 - f) + (if (i + 1 < y.size) y[i + 1] else y[i]) * f).toFloat()
    }
    return out
}

/** The rate sound is brought up to for the capture, whose finder needs about 250 kHz to see a burst (see BurstChannels). */
const val CAPTURE_RATE = 250_000.0
/** How many times a sound recording at `rate` is upsampled for the capture: the whole number nearest 250 kHz / rate. */
fun upFactor(rate: Double): Int = max(1L, Math.round(CAPTURE_RATE / rate)).toInt()
/** The interpolator's reach either side, input samples. */
const val INTERP_HALF = 8

/**
 * Interleaved I/Q floats `x` (input sample `x0` first) upsampled `k` times: output samples [start, start + count),
 * each the sum over the 16 nearest inputs of x[m] sinc(t/k - m) times a Hann window over ±8 inputs. Inputs outside
 * `x` count as zero, so the caller reads [INTERP_HALF] samples of margin either side.
 */
fun upsample(x: FloatArray, x0: Long, k: Int, start: Long, count: Int): FloatArray {
    val out = FloatArray(2 * count); val n = x.size shr 1; val h = INTERP_HALF
    if (k == 1) { for (j in 0 until count) { val m = start + j - x0; if (m in 0 until n) { out[2 * j] = x[(2 * m).toInt()]; out[2 * j + 1] = x[(2 * m + 1).toInt()] } }; return out }
    for (j in 0 until count) {
        val u = (start + j).toDouble() / k; val m0 = floor(u).toLong()
        var re = 0.0; var im = 0.0
        for (m in m0 - h + 1..m0 + h) {
            val i = (m - x0).toInt()
            if (i < 0 || i >= n) continue
            val d = u - m
            val s = if (d == 0.0) 1.0 else sin(PI * d) / (PI * d)
            val w = 0.5 + 0.5 * cos(PI * d / h)
            re += x[2 * i] * s * w; im += x[2 * i + 1] * s * w
        }
        out[2 * j] = re.toFloat(); out[2 * j + 1] = im.toFloat()
    }
    return out
}

/**
 * Demodulation to sound for a whole recording, a block at a time, so any length streams: AM the magnitude times
 * `gain`, FM the phase step over pi; then a DC blocker (a one-pole high-pass at about 20 Hz) and the same boxcar
 * and linear interpolation as [resample], carried across blocks.
 */
class AudioDemod(rate: Double, private val mode: AudioMode, private val gain: Double = 1.0, outRate: Double = AUDIO_RATE) {
    private var pr = 0.0; private var pi = 0.0; private var first = true
    private var dcX = 0.0; private var dcY = 0.0
    private val ratio = rate / outRate
    private val w = max(1L, Math.round(ratio)).toInt()
    private val box = DoubleArray(w); private var boxAt = 0; private var boxSum = 0.0; private var boxN = 0
    private var t = 0.0; private var n = 0L; private var last = 0.0
    private val r = exp(-2 * PI * 20 / rate)

    fun push(iq: FloatArray): FloatArray {
        val out = FloatBuf(iq.size / 2 / max(1, w) + 4)
        var i = 0
        while (i + 1 < iq.size) {
            val re = iq[i].toDouble(); val im = iq[i + 1].toDouble()
            val x: Double
            if (mode == AudioMode.AM) x = hypot(re, im) * gain
            else { x = if (first) 0.0 else atan2(im * pr - re * pi, re * pr + im * pi) / PI; pr = re; pi = im; first = false }
            // DC blocker
            val y = x - dcX + r * dcY; dcX = x; dcY = y
            // boxcar
            if (boxN == w) boxSum -= box[boxAt] else boxN++
            box[boxAt] = y; boxSum += y; boxAt = (boxAt + 1) % w
            val v = boxSum / boxN
            // linear interpolation between input samples n-1 and n
            while (t <= n) { val f = t - (n - 1); out.add(if (n != 0L) last * (1 - f) + v * f else v); t += ratio }
            last = v; n++
            i += 2
        }
        return FloatArray(out.size) { val v = out.a[it]; (if (v > 1) 1.0 else if (v < -1) -1.0 else v).toFloat() }
    }
}

/** A growable list of doubles kept for a float output. */
private class FloatBuf(cap: Int) {
    var a = DoubleArray(max(1, cap)); var size = 0
    fun add(x: Double) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = x }
}
