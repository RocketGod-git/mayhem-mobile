package com.rocketgod.mayhem.core.apps

import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.IqProcessor
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.usb.HackRfOne
import com.rocketgod.mayhem.usb.RtlSdr
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The retune bookkeeping every sweep shares (Looking Glass, Search, Spectrum): ask for a frequency, then throw reads
 * away until the radio has got there - counted down on a fixed timer, or cut short once the driver reports the
 * frequency applied ([applied], polled on every read) or the owner calls [tuned].
 *
 * [tune] moves the radio (the radio only: a sweep's slices are not the dial, so they are never saved as the station
 * to come back to); tests hand in their own [tune] and [applied].
 */
class Retuner(
    private val tune: (Long) -> Unit = { SdrEngine.tuneLo(it) },
    private val applied: (Long) -> Boolean = { HackRfOne.appliedFreq == it || RtlSdr.appliedFreq == it || com.rocketgod.mayhem.usb.PlutoSdr.appliedFreq == it || com.rocketgod.mayhem.net.RtlTcp.appliedFreq == it },
) {
    private var settle = 0
    /** The frequency asked for and not yet confirmed by the driver; 0 once it has been. */
    private var awaiting = 0L

    /** Ask for the first frequency of a sweep (a short fixed settle). */
    fun start(hz: Long) { settle = 8; awaiting = hz; tune(hz) }

    /** Ask for the next step's frequency after a read of [nSamp] samples at [rate]. */
    fun next(hz: Long, nSamp: Int, rate: Int) {
        awaiting = hz
        tune(hz)
        // Retune settle: the driver sleeps ~50 ms after a tune and the USB pipeline holds ~12 buffers of stale IQ.
        val bufMs = nSamp * 1000.0 / rate
        settle = ceil(SETTLE_MS / bufMs).toInt().coerceIn(2, 500)
    }

    /** The radio has confirmed the frequency asked for: only the reads already in flight are stale now. */
    fun tuned() { if (awaiting == 0L) return; awaiting = 0L; settle = minOf(settle, INFLIGHT_STALE) }

    /** Whether this read is still on the old frequency (and so must be dropped). */
    fun stale(): Boolean {
        // once the driver confirms the retune, only the reads already in flight are stale, not the whole settle time
        if (awaiting != 0L && applied(awaiting)) tuned()
        if (settle > 0) { settle--; return true }
        return false
    }

    companion object {
        private const val SETTLE_MS = 130.0
        /** Twelve bulk reads in flight in the driver, up to eight queued for the DSP thread, and the one being filled. */
        private const val INFLIGHT_STALE = 21
    }
}

/**
 * Wideband sweep (Mayhem Looking Glass / Search): steps the radio across [startHz]..[endHz] one IQ-bandwidth slice
 * at a time. After each retune settles, every 1024-point frame of a buffer is power-averaged into [BINS] bins and
 * the inner [KEEP] of them are kept: the baseband filter rolls the outer bins off, so slices step by the kept width
 * and overlap with no seam. Each slice is published as it is measured ([live]) and the stitched row once a pass
 * completes ([row]). Search runs on the rows.
 */
class SweepProcessor(val startHz: Long, val endHz: Long, val sliceHz: Int) : IqProcessor {
    /** Distance between slice centers: the kept part of a slice. */
    val stepHz: Double = sliceHz.toDouble() * KEEP / BINS
    val binHz: Double = sliceHz.toDouble() / BINS
    val steps: Int = ceil((endHz - startHz) / stepHz).toInt().coerceAtLeast(1)
    /** Bins of a row that fall inside the range asked for: the last slice usually runs past [endHz]. */
    val bins: Int = minOf(steps * KEEP, ceil((endHz - startHz) / binHz).toInt())
    /** How far a row reaches from [startHz]: the range asked for, to the bin. */
    val coverHz: Long = (bins * binHz).toLong()
    /** Running noise floor across slices: every slice is shifted onto it, so a pass reads as one picture rather than
     *  a patchwork of slices each at its own level (gain, filter ripple and the AGC all move a slice's floor). */
    private var refFloor = Float.NaN
    private val sortBuf = FloatArray(KEEP)
    private val re = FloatArray(FFT); private val im = FloatArray(FFT)
    private val acc = DoubleArray(FFT)
    private val win = FloatArray(FFT) { (0.5 - 0.5 * cos(2.0 * Math.PI * it / (FFT - 1))).toFloat() }
    private val slice = FloatArray(BINS)
    // NaN until a slice has been measured, so the first pass's live trace does not drag the floor down
    private val work = FloatArray(steps * KEEP) { Float.NaN }
    private var step = 0
    private val retune = Retuner()
    private var lastLive = 0L
    private var peakSq = 0.0
    /** RMS (counts) of the loudest slice in the last complete pass: what the AGC steers a sweep by. */
    @Volatile var passPeakRms = 0.0; private set

    private val _row = MutableStateFlow(FloatArray(0))
    /** Latest complete sweep: steps × KEEP dB values, low → high frequency. */
    val row: StateFlow<FloatArray> = _row.asStateFlow()
    private val _live = MutableStateFlow(FloatArray(0))
    /** The pass in progress, as [row] but refreshed slice by slice (NaN where nothing has been measured yet). */
    val live: StateFlow<FloatArray> = _live.asStateFlow()
    private val _progress = MutableStateFlow(0)
    val progress: StateFlow<Int> = _progress.asStateFlow()
    private val _sweeps = MutableStateFlow(0)
    val sweeps: StateFlow<Int> = _sweeps.asStateFlow()

    /** Tune so the kept part of slice [i] covers [startHz] + i·step .. + (i+1)·step. */
    fun centerOf(i: Int): Long = startHz + (stepHz / 2 + i * stepHz).toLong()
    /** Frequency of a bin index into a [row]. */
    fun freqOfBin(idx: Int): Long = startHz + (idx * binHz).toLong()

    override fun reset(rate: Int) {
        step = 0
        retune.start(centerOf(0))
    }

    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        if (retune.stale()) return
        val nSamp = len / 2
        acc.fill(0.0)
        var frames = 0
        var off = 0
        var sq = 0.0
        while (off + FFT <= nSamp) {
            for (k in 0 until FFT) {
                val j = 2 * (off + k)
                val i0 = (iq[j].toInt() and 0xff) - 127.4f; val q0 = (iq[j + 1].toInt() and 0xff) - 127.4f
                sq += i0 * i0 + q0 * q0
                re[k] = i0 * win[k]
                im[k] = q0 * win[k]
            }
            Dsp.fft(re, im)
            for (k in 0 until FFT) { val s = (k + FFT / 2) % FFT; acc[k] += (re[s] * re[s] + im[s] * im[s]).toDouble() }
            frames++
            off += FFT
        }
        if (frames == 0) return
        peakSq = maxOf(peakSq, sq / (frames * FFT))
        // fftshifted, averaged, peak-downsampled to BINS
        val g = FFT / BINS
        for (b in 0 until BINS) {
            var pk = 0.0
            for (j in 0 until g) { val v = acc[b * g + j]; if (v > pk) pk = v }
            slice[b] = (10.0 * log10(pk / frames + 1e-9)).toFloat()
        }
        // The DC spike sits in the center bins: replace with the neighbors.
        val c = BINS / 2
        slice[c] = (slice[c - 2] + slice[c + 2]) * 0.5f
        slice[c - 1] = slice[c - 2]
        slice[c + 1] = slice[c + 2]
        // level this slice's floor (its 30th percentile) onto the running floor
        System.arraycopy(slice, KEEP0, sortBuf, 0, KEEP); sortBuf.sort()
        val fl = sortBuf[(KEEP * 3) / 10]
        refFloor = if (refFloor.isNaN()) fl else refFloor + 0.05f * (fl - refFloor)
        val shift = refFloor - fl
        for (k in KEEP0 until KEEP1) slice[k] += shift
        System.arraycopy(slice, KEEP0, work, step * KEEP, KEEP)
        val now = System.currentTimeMillis()
        if (now - lastLive >= LIVE_MS) { lastLive = now; _live.value = work.copyOf(bins) }
        step++
        if (step >= steps) {
            step = 0
            _row.value = work.copyOf(bins)
            passPeakRms = kotlin.math.sqrt(peakSq); peakSq = 0.0
            _sweeps.value = _sweeps.value + 1
        }
        _progress.value = step
        retune.next(centerOf(step), nSamp, rate)
    }

    companion object {
        const val BINS = 512
        private const val KEEP0 = 52
        private const val KEEP1 = 460
        const val KEEP = KEEP1 - KEEP0
        private const val FFT = 1024
        /** The live trace is republished at most this often; the completed pass corrects everything. */
        private const val LIVE_MS = 110L
    }
}
