package com.rocketgod.mayhem.core.apps

import com.rocketgod.mayhem.core.ham.ChannelDecimator
import com.rocketgod.mayhem.core.r433.Baseband
import com.rocketgod.mayhem.core.r433.PulseData
import com.rocketgod.mayhem.core.r433.PulseDetect
import com.rocketgod.mayhem.core.r433.R433
import com.rocketgod.mayhem.core.r433.R433Data
import com.rocketgod.mayhem.core.r433.R433Registry
import com.rocketgod.mayhem.core.r433.R433Stats
import com.rocketgod.mayhem.core.r433.fmtValue
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One meter frame: the reading and, where the same bits read another way too, that reading (IDM as NetIDM, R900 as packed decimal). */
class MeterHit(val data: R433Data, var alt: R433Data?)

/**
 * The rtl_433 meter decoders, run on one burst at a time. The Utility Meters app's burst finder (MeshDecoder) already
 * finds every burst across the span, wherever it hops, and mixes it to DC; this narrows it to its own channel (about
 * 0.5 MHz, so a meter at a 19.2 MHz span is heard with a channel's noise, not the whole span's), turns it into the
 * envelope and discriminator streams rtl_433's pulse detector reads, and hands the pulses to the meter protocols only:
 * Itron ERT (SCM, SCM+, IDM, NetIDM), Neptune R900, Badger ORION, Master Meter Dialog3G, wireless M-Bus, Apator and
 * RADIAN. The detector needs a couple of milliseconds of quiet to learn the noise before a burst, so the burst is
 * padded with noise at the level measured just before it. Twin of web/src/dsp/meter-bursts.ts.
 */
class MeterBursts {
    private var radio = R433(R433Registry.all.filter { it.num in METER_PROTOCOLS })
    private val pd = PulseDetect(CHANNEL.toDouble())
    private val bb = Baseband()
    /** Bursts read, and frames found. */
    var bursts = 0; private set
    var frames = 0; private set
    /** How far the last burst's carrier sat from where it was mixed to, Hz. */
    var carrierHz = 0.0; private set

    /** The decoders' counts: bursts, frames, near misses by protocol. */
    val stats: R433Stats get() = radio.stats

    /** Only these protocols (tests); null for all of METER_PROTOCOLS. */
    fun setProtocols(nums: Collection<Int>?) { val want = nums ?: METER_PROTOCOLS; radio = R433(R433Registry.all.filter { it.num in want }) }

    /**
     * [x]: the burst mixed to DC at [rate] (interleaved I, Q floats on the int8 scale, at most about 182), [len]
     * samples, with some quiet either side of it. The frames found, each once.
     */
    fun burst(x: FloatArray, len: Int, rate: Double): List<MeterHit> {
        val chan = ChannelDecimator(max(1, floor(rate / CHANNEL).toInt()))
        val y = FloatArray(chan.outSize(len))
        val n = chan.process(x, len, y)
        return channel(y.copyOf(2 * n), n, rate / chan.total)
    }

    /**
     * The same, on a burst already in its own channel: [y] at [fs] (about 262 kHz), [n] samples. [y] is moved onto the
     * burst's carrier in place.
     */
    fun channel(y: FloatArray, n: Int, fs: Double): List<MeterHit> {
        bursts++
        if (n < 64) return emptyList()
        var peak = 0.0
        for (k in 0 until n) { val i = y[2 * k].toDouble(); val q = y[2 * k + 1].toDouble(); val m = sqrt(i * i + q * q); if (m > peak) peak = m }
        if (peak <= 0) return emptyList()
        // The finder centers a 2-FSK burst on whichever tone lit more bins, up to half the shift off: move it onto its
        // carrier (the mean frequency while it is on), so both tones sit evenly either side of the discriminator's zero.
        var fSum = 0.0; var fN = 0
        val on = 0.25 * peak * peak
        for (k in 1 until n) {
            val i1 = y[2 * k].toDouble(); val q1 = y[2 * k + 1].toDouble(); val i0 = y[2 * k - 2].toDouble(); val q0 = y[2 * k - 1].toDouble()
            if (i1 * i1 + q1 * q1 < on || i0 * i0 + q0 * q0 < on) continue
            fSum += atan2(q1 * i0 - i1 * q0, i1 * i0 + q1 * q0); fN++
        }
        carrierHz = 0.0
        if (fN > 64) {
            carrierHz = fSum / fN * fs / (2 * Math.PI)
            val w = -fSum / fN; val sr = cos(w); val si = sin(w)
            var cr = 1.0; var ci = 0.0
            for (k in 0 until n) {
                val iv = y[2 * k].toDouble(); val qv = y[2 * k + 1].toDouble()
                y[2 * k] = (iv * cr - qv * ci).toFloat(); y[2 * k + 1] = (iv * ci + qv * cr).toFloat()
                val t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t
                if ((k and 1023) == 0) { val gn = 1 / sqrt(cr * cr + ci * ci); cr *= gn; ci *= gn }
            }
        }
        val g = 90 / peak
        // the noise: the quietest run of 32 samples in the window (the finder can catch a burst a little late, so what
        // it calls the lead-in can already hold the start of the frame; the window has quiet at both ends regardless)
        var quiet = Double.POSITIVE_INFINITY
        var a = 0
        while (a + 32 <= n) {
            var e = 0.0
            for (k in a until a + 32) { val i = y[2 * k].toDouble(); val q = y[2 * k + 1].toDouble(); e += i * i + q * q }
            if (e < quiet) quiet = e
            a += 16
        }
        val noise = sqrt(quiet / 32 / 2)
        val sd = max(0.6, noise * g)
        val total = LEAD + UP * (n - 1) + 1 + TAIL
        // offset-128 bytes, as the radio hands them to Baseband
        val iq = ByteArray(2 * total)
        var p = 0
        val nz = NOISE
        for (k in 0 until 2 * LEAD) iq[p++] = q8(sd * nz[k])
        // up by four, straight lines between samples (the channel is band-limited to a third of its rate, so the images
        // this leaves are well down)
        for (k in 0 until n - 1) {
            val i0 = y[2 * k] * g; val q0 = y[2 * k + 1] * g
            val di = (y[2 * k + 2] * g - i0) / UP; val dq = (y[2 * k + 3] * g - q0) / UP
            for (j in 0 until UP) { iq[p++] = q8(i0 + j * di); iq[p++] = q8(q0 + j * dq) }
        }
        iq[p++] = q8(y[2 * n - 2] * g); iq[p++] = q8(y[2 * n - 1] * g)
        for (k in 0 until 2 * TAIL) iq[p++] = q8(sd * nz[2 * LEAD + k])
        bb.decim = 1; bb.reset()
        pd.setSampleRate(Math.round(fs * UP).toDouble()); pd.reset()
        val found = ArrayList<R433Data>()
        val sink: (Boolean, PulseData) -> Unit = { fsk, pulses -> for (r in radio.run(fsk, pulses)) found.add(r.data) }
        var s = 0
        while (s < total) {
            val e = min(total, s + CH)
            val m = bb.process(iq.copyOfRange(2 * s, 2 * e), 2 * (e - s))
            pd.process(bb.env, bb.fm, m, sink)
            s += CH
        }
        pd.flush(sink)
        // each frame once (a burst the detector splits can read twice), and the second reading of the same bits kept beside the first
        val hits = ArrayList<MeterHit>()
        val seen = HashSet<String>()
        fun idOf(x: R433Data) = fmtValue(x["id"])
        fun keyOf(x: R433Data) = "${x["model"]}/${idOf(x)}/${x["raw"] ?: ""}"
        for (d in found) {
            val k = keyOf(d)
            if (k in seen) continue
            seen.add(k)
            val primary = ALT[d["model"]]
            if (primary != null) {
                val h = hits.firstOrNull { it.data["model"] == primary && idOf(it.data) == idOf(d) }
                if (h != null) { h.alt = d; continue }
                val later = found.firstOrNull { it["model"] == primary && idOf(it) == idOf(d) }
                if (later != null) {
                    // the primary comes later in the list: hold this one for it
                    hits.add(MeterHit(later, d))
                    seen.add(keyOf(later))
                    continue
                }
            }
            hits.add(MeterHit(d, null))
        }
        frames += hits.size
        return hits
    }

    companion object {
        /**
         * Samples of noise the detector sees before the burst (it waits 1024 to learn the floor) and after it (2 ms, then
         * the detector is told the burst is over rather than made to wait out the longest gap limit, IDM's 20 ms).
         */
        private const val LEAD = 2048
        private const val TAIL = 2048
        /** The channel the burst arrives in: about 262 kHz, wide enough for every meter (±87 kHz pass). */
        private const val CHANNEL = 262_144
        /**
         * The detector runs at four times that, about 1 MHz, as rtl_433 does above 800 MHz: its envelope filter takes
         * some twenty samples to settle, which at 262 kHz would smear an ERT chip (30 µs) into its neighbors.
         */
        private const val UP = 4
        private const val CH = 16_384
        /** The models whose reading is the second one of the same bits, and the model they sit beside. */
        private val ALT = mapOf<Any?, String>("NETIDM" to "IDM", "Neptune-R900BCD" to "Neptune-R900")

        /** A value on the int8 scale, rounded as JavaScript's Math.round, as an offset-128 byte. */
        private fun q8(v: Double): Byte {
            val r = if (v > 127) 127 else if (v < -128) -128 else floor(v + 0.5).toInt()
            return (r + 128).toByte()
        }

        /** Unit Gaussian noise, made once (a burst's padding is this, scaled to the noise measured before it). */
        private val NOISE: FloatArray = FloatArray(2 * (LEAD + TAIL)).also { n ->
            var x = 0x2545F491
            fun u(): Double { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); return ((x.toLong() and 0xFFFF_FFFFL) + 0.5) / 4294967296.0 }
            var k = 0
            while (k < n.size) {
                val r = sqrt(-2 * ln(u())); val t = 2 * Math.PI * u()
                n[k] = (r * cos(t)).toFloat(); n[k + 1] = (r * sin(t)).toFloat()
                k += 2
            }
        }
    }
}
