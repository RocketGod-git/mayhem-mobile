package com.rocketgod.mayhem.core.hamplus

import com.rocketgod.mayhem.Diag
import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.HfComb
import com.rocketgod.mayhem.core.IqProcessor
import com.rocketgod.mayhem.core.fleet.CwReader
import com.rocketgod.mayhem.core.ham.RealFir
import com.rocketgod.mayhem.core.ham.Resampler
import com.rocketgod.mayhem.core.ham.SubAudioDecoder
import com.rocketgod.mayhem.core.ham.lowpassTaps
import com.rocketgod.mayhem.core.trains.Ddc
import com.rocketgod.mayhem.core.hamid.HamIdChannel
import com.rocketgod.mayhem.core.hamid.HamIdSnap
import com.rocketgod.mayhem.core.hamid.HamIdent
import com.rocketgod.mayhem.core.hamid.identOf
import com.rocketgod.mayhem.core.hamid.iqClippingU8
import com.rocketgod.mayhem.core.hamid.isDigital
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/*
 * HAM+ receiver: every FM channel in the span at once, every open one demodulated.
 *
 * A windowed FFT every buffer measures the power on a 2.5 kHz raster; a per-channel floor (fast down, slow up) gives
 * an SNR, and a carrier opens on the raster point that is the strongest within 7.5 kHz once it passes the threshold
 * (closing 3 dB lower, after 0.4 s below, so a mobile's flutter does not split a transmission). Each open carrier gets
 * a down-converter to about 24 kS/s and a probe: the FM discriminator, whose mean over the transmission is the
 * transmitter's carrier frequency error, a CTCSS / DCS decoder, a Morse reader for CW IDs, the audio envelope, and its
 * audio, kept as 8 kHz mu-law in the time machine and played when the channel is listened to.
 *
 * Each probe also runs the identity layer (core/hamid/Channel.kt) on its discriminator: DMR, D-STAR, Fusion, P25,
 * NXDN, dPMR and M17 named by their checks, who is talking and to which talkgroup, and analog signaling. A channel
 * whose digital mode is named is a transmission without an FM voice, and its digital voice, decoded by the app's
 * vocoders, is what it records and plays. While the receiver clips no digital mode is named. The same as the web's.
 *
 * Probes are capped by what the processor sustains: the time they take is measured and the cap set to fill
 * [BUDGET_MS] a second. A transmission without a probe is marked not recorded; none is dropped silently.
 */

const val PROBE_RATE = 24_000.0
/** Processor time a second the probes may take, and the cap's bounds. */
const val BUDGET_MS = 450.0
const val CAP_MIN = 2
const val CAP_MAX = 32
const val CAP_START = 8
/** A channel stays open this long below its closing level. */
const val CLOSE_HOLD_MS = 400.0
/** Envelope a pair of open channels needs before they are compared for the same audio (1.5 s), the most compared (the last 5 s), and how far either way the lag is searched (300 ms). */
const val LINK_LIVE_FRAMES = 30
const val LINK_LIVE_MAX = 100
const val LINK_LIVE_LAG = 6
/** A wideband event: this many channels or more keyed within this long of each other on one tone or one audio. */
const val FLOOD_MIN = 6
const val FLOOD_WIN_MS = 1_000.0
/** How long after its keyup one of many keyed together waits for that check (its tone and 1.5 s of audio are read by then). */
const val FLOOD_HOLD_MS = 3_000.0
/** Shorter than this is a noise blip, not a transmission. */
const val TX_MIN_MS = 250.0
/** A talking open shorter than this with no tone, CW/ident or digital frame is keyup splatter or a transient, not a tile. */
const val TILE_MIN_MS = 1_000.0
/** A tone must be heard through this share of a transmission to be its tone. */
const val TONE_SHARE = 0.5
/** A carrier open this long without a voice shows as a steady carrier. */
const val STEADY_SHOW_MS = 3_000.0
/** A carrier must hold above threshold for this many consecutive measurements before it opens, so a one-measurement
 *  burst of receiver energy (skirts, IMD, a spur) when a strong carrier keys up does not open a crowd across the span. */
const val OPEN_PERSIST = 3
/** A voice first heard this long after its carrier came up starts the transmission, less this much before it. */
const val TALK_LATE_MS = 2_000.0
/** Speech must span this long before an open channel is a talker; a stronger channel this near, this many dB over it and
 *  keyed within this long makes it that one's splatter. */
const val TALK_SPAN_MS = 400.0
const val GHOST_HZ = 25_000L
const val GHOST_DB = 15.0
const val GHOST_MS = 1_000.0
const val TALK_PRE_MS = 300.0
/** A weaker open within [GHOST_HZ] of a stronger one, keyed within [GHOST_MS] and this many dB down on the SAME tone, is
 *  that carrier's splatter (a looser cut than [GHOST_DB], safe because the matching tone confirms it is the one signal). */
const val SPLATTER_DB = 6.0
/** A receiver intermod product sits at 2*f1-f2 of two stronger carriers; a candidate within [INTERMOD_HZ] of one, both
 *  parents [INTERMOD_DB] dB or more stronger, is made in our own front end and is not opened. */
const val INTERMOD_HZ = 3_000L
const val INTERMOD_DB = 6.0
/** The span's noise holding this much off its median of the last [GAIN_REF] measurements for two measurements is a gain
 *  step (AGC, LNA, amp); for [SETTLE_MS] after one every channel's floor is held (not reseeded) so the uniform shift
 *  cancels against the common and a carrier keying up during it still opens. Judged only on a span of [GAIN_MIN_CH] or more. */
const val GAIN_STEP_DB = 4.0
const val SETTLE_MS = 2_000.0
const val GAIN_REF = 5
const val GAIN_MIN_CH = 64
/** About the length of a speech block (the start of a block is this long before its end). */
private const val SPEECH_BLOCK_MS = 85.0
private const val MEASURE_MS = 100.0
private const val SNAP_MS = 500.0
private const val OFF_WIN_MS = 100.0
private const val AUDIO_RATE = 48_000.0
/** Digital voice levels (the vocoders' outputs differ; these bring each near an FM voice) and the jitter buffer (200 ms at 8 kHz). */
private const val VOICE_GAIN = 1.5f
private const val VOICE_GAIN_P25 = 4.5f
private const val VOICE_GAIN_M17 = 1.2f
private const val VOICE_PRIME = 1_600
/** After the receiver clips, no digital mode is named from what it hears for this long (AGC and spurs settle). */
const val CLIP_HOLD_MS = 250.0
/** The identity layer's CW ID reader (bench: 15 of 16) is taken over the probe's own once it is this sure of a callsign. */
private const val CW_SURE = 0.85

data class HpParams(val thresholdDb: Double = 8.0, val mode: Mode = Mode.NEWEST, val volume: Double = 1.0) {
    enum class Mode { MIX, NEWEST }
}

/** A carrier offset (Hz) and its spread; NaN when not measured. */
class ProbeOffset(val hz: Double, val sd: Double)

/** What the watcher needs of a channel's demodulator: HAM+ has the FM one below, CB its AM / FM / SSB one. */
interface WatchProbe {
    val clip: ClipWriter; val means: MutableList<Double>; val env: List<Float>
    val a48: FloatArray; val out48: Int; val levelDb: Double; val cw0: String
    fun push(fi: FloatArray, fq: FloatArray, n: Int, listen: Boolean)
    fun retune(offsetHz: Double)
    fun offset(skip: Int = 0): ProbeOffset
    fun tone(): Double
    fun dcs(): Int
    /** The transmission ended: flush what is still buffered (a Morse letter). */
    fun end()
    /** Whether the audio carries a voice, block by block (Speech.kt). */
    val speech: SpeechCount
    /** Set by the watcher before each push: the receiver is clipping. */
    var clipped: Boolean get() = false; set(_) {}
    /** The identity read so far (HAM+), null when it names nothing. */
    fun ident(): HamIdent? = null
    /** A digital mode is named: the channel is a transmission, its voice is the vocoder's. */
    fun digital(): Boolean = false
    /** When the digital decoders last passed a check (ms from the probe's start), -1 never. */
    val lastDigitalMs: Double get() = -1.0
    /** A CW ID callsign the identity layer's own Morse reader is sure of, "" none. */
    fun cwId(): String = ""
}

/**
 * Where a watcher's channels are and how one opens. HAM+ watches every point of a 2.5 kHz raster inside its ham and business
 * bands and lets a carrier move to its own channel; CB watches the 40 channels of its plan and nothing else.
 */
interface WatchPlan {
    /** The name in log lines. */
    val name: String
    val raster: Long
    /** The raster as an exact step (Hz): Airband's 8.33 kHz raster (25 000 / 3) is not a whole number. */
    val rasterHz: Double get() = raster.toDouble()
    /** Whether a raster point may open a channel. */
    fun inPlan(hz: Long): Boolean
    /** The FFT size for a sample rate. */
    fun nfft(rate: Int): Int
    /** Half the span heard, at a sample rate. */
    fun spanHalf(rate: Int): Double
    /** A new carrier must be the strongest within this many raster steps, and this many from an open one. */
    val peakSteps: Int
    val clearSteps: Int
    /** An open carrier off its raster point by more than half a step moves to the right one. */
    val snap: Boolean
    /** The channel grid a carrier at [hz] snaps to: 6.25 kHz business channels fall between raster points. */
    fun grid(hz: Long): Long = raster
}

val HAM_PLAN: WatchPlan = object : WatchPlan {
    override val name = "Repeaters"
    override val raster = HP_RASTER
    override fun inPlan(hz: Long) = hpBandOf(hz) != null
    override fun nfft(rate: Int) = 1 shl max(10, min(14, ceil(ln(rate / 1000.0) / ln(2.0)).toInt()))
    override fun spanHalf(rate: Int) = rate * 0.44 - 6_250
    override val peakSteps = 3
    override val clearSteps = 4
    override val snap = true
    override fun grid(hz: Long) = hpGridOf(hz)
}

/** HAM+'s FM demodulator, which GMRS and MURS take as it is. [cutHz] and [taps]: the channel filter (GMRS, its
 *  neighbors 12.5 kHz away, a narrower and steeper one). */
class Probe(rate: Double, offsetHz: Double, comb: ((Double) -> HfComb)? = null, private val loHz: Double = 0.0, cutHz: Double = 7_500.0, taps: Int = 63) : WatchProbe {
    private val ddc = Ddc(cutHz, PROBE_RATE, taps)
    val fs: Double
    var oi = FloatArray(0); var oq = FloatArray(0); var au = FloatArray(0); var au2 = FloatArray(0); var a8 = FloatArray(0); override var a48 = FloatArray(0)
    val sub: SubAudioDecoder; val cw: CwReader; val lp: RealFir
    val to8: Resampler; val to48: Resampler; override val clip = ClipWriter()
    private var pi = 1f; private var pq = 0f; private var deemph = 0.0; private var hp = 0.0; private val de: Double
    /** Discriminator sum over the current 100 ms, the 100 ms means so far, power and the envelope. */
    private var offAcc = 0.0; private var offN = 0; override val means = ArrayList<Double>()
    private var envAcc = 0.0; private var envN = 0; override val env = ArrayList<Float>()
    private var pow = 0.0; private var powN = 0
    override var levelDb = -90.0; override var cw0 = ""
    val tones = LinkedHashMap<Double, Int>(); val dcsCodes = LinkedHashMap<Int, Int>(); var subN = 0L
    override var out48 = 0
    override val speech: FmSpeech
    override var clipped = false
    /** The identity layer on this channel, its last snapshot, and when its checks last moved. */
    val idc: HamIdChannel
    var snap: HamIdSnap? = null; private set
    private var snapAt = 0.0; private var checks = 0
    override var lastDigitalMs = -1.0; private set
    /** Decoded digital voice at 8 kHz waiting to be recorded and played (a ring), the stream playing, when it last had a frame. */
    private val vq = FloatArray(1 shl 15); private var vr = 0L; private var vw = 0L; private var primed = false
    private var stream = ""; private var streamAt = -1e9
    private val v48 = Resampler(AUDIO_RATE / CLIP_RATE); private var v8 = FloatArray(0)
    /** 10 m: the HF comb's lines that are really there, taken out of the channel before the discriminator (HfComb). */
    private val comb: HfComb?

    init {
        ddc.reset(rate); ddc.offsetHz = offsetHz; fs = ddc.outRate
        sub = SubAudioDecoder(fs); cw = CwReader(fs); cw.onText = { t -> cw0 = if (cw0.isNotEmpty()) "$cw0 $t" else t }
        lp = RealFir(lowpassTaps(3_000 / fs, 47))
        to8 = Resampler(CLIP_RATE / fs); to48 = Resampler(AUDIO_RATE / fs)
        de = 1 - exp(-1 / (fs * 530e-6))
        speech = FmSpeech(fs) { hz -> ddc.powerGain(hz) }
        idc = HamIdChannel(fs, true)
        // the vocoders' frames: DMR, D-STAR and Fusion per stream, P25, NXDN and dPMR per slot, M17's Codec 2
        idc.onPcm = { f -> f.pcm?.let { voice(f.stream, it, VOICE_GAIN) } }
        idc.onAudio = { m, slot, pcm -> voice("$m$slot", pcm, VOICE_GAIN_P25) }
        idc.onM17Pcm = { p -> voice("m17", FloatArray(p.size) { p[it] / 32768f }, VOICE_GAIN_M17) }
        this.comb = comb?.invoke(fs); this.comb?.tune(loHz, offsetHz)
    }

    /** The stream a mode's voice comes in on: only the named mode's frames play (a stray sync of another mode is no voice). */
    private fun streamOf(mode: String, st: String): Boolean = when (mode) {
        "DMR" -> st.startsWith("dmr"); "D-STAR" -> st == "dstar"; "YSF" -> st == "ysf"; "M17" -> st == "m17"
        "P25", "P25P2", "NXDN", "dPMR" -> st.startsWith(mode)
        else -> false
    }
    private fun voice(st: String, pcm: FloatArray, gain: Float) {
        val sn = snap; val mode = if (sn != null && sn.verified) sn.mode else ""
        if (!streamOf(mode, st)) return
        // one talker at a time: the stream playing keeps going until it has been quiet half a second
        val t = subN / fs * 1000
        if (st != stream && t - streamAt < 500) return
        stream = st; streamAt = t
        val q = vq.size - 1
        for (v in pcm) { vq[(vw and q.toLong()).toInt()] = v * gain; vw++ }
        if (vw - vr > q) vr = vw - q
    }
    /** [k] samples of decoded voice at 8 kHz into [out]: silence until 200 ms are waiting, and again after running dry. */
    private fun pull(out: FloatArray, k: Int) {
        val q = vq.size - 1
        if (!primed && vw - vr >= VOICE_PRIME) primed = true
        for (i in 0 until k) {
            if (primed && vr < vw) { out[i] = vq[(vr and q.toLong()).toInt()]; vr++ } else { out[i] = 0f; primed = false }
        }
    }
    override fun digital(): Boolean { val sn = snap; return sn != null && sn.verified && isDigital(sn.mode) }
    override fun ident(): HamIdent? = snap?.let { identOf(it) }
    override fun cwId(): String { val c = snap?.analog?.cwId; return if (c != null && c.confidence >= CW_SURE) c.callsign else "" }
    /** The identity snapshot four times a second, and when the decoders' checks last moved. */
    private fun look(force: Boolean = false) {
        val t = subN / fs
        if (!force && t - snapAt < 0.25) return
        snapAt = t
        val c = idc
        val n = c.dmr.checked + c.dmr.clean + c.dstar.id.frames + c.dstar.id.headers + c.ysf.id.frames + c.m17.id.lsfs + c.m17.id.frames + c.p25.p25.checked + c.p25.nxdn.checked + c.p25.dpmr.checked + c.p25.p25p2.checked
        if (n != checks) { checks = n; lastDigitalMs = t * 1000 }
        snap = c.snapshot()
    }

    override fun retune(offsetHz: Double) { ddc.offsetHz = offsetHz; comb?.tune(loHz, offsetHz) }

    override fun push(fi: FloatArray, fq: FloatArray, n: Int, listen: Boolean) {
        val max = ddc.maxOut(n)
        if (oi.size < max) { oi = FloatArray(max); oq = FloatArray(max); au = FloatArray(max); au2 = FloatArray(max); a8 = FloatArray(max); a48 = FloatArray(2 * max + 16) }
        val m = ddc.push(fi, fq, n, oi, oq)
        comb?.processSplit(oi, oq, m)
        cw.push(oi, oq, m)
        val win = (fs * OFF_WIN_MS / 1000).roundToInt(); val envWin = (fs * ENV_MS / 1000).roundToInt(); val au = au
        for (i in 0 until m) {
            val a = oi[i]; val b = oq[i]
            val f = atan2((b * pi - a * pq).toDouble(), (a * pi + b * pq).toDouble())
            pi = a; pq = b
            au[i] = f.toFloat()
            offAcc += f
            if (++offN >= win) { means.add(offAcc / offN * fs / (2 * PI)); offAcc = 0.0; offN = 0 }
            pow += (a * a + b * b).toDouble(); powN++
        }
        sub.push(au, m)
        speech.push(au, m)
        idc.push(au, m, clipped)
        subN += m
        look()
        if (sub.tone != 0.0) tones[sub.tone] = (tones[sub.tone] ?: 0) + m
        else if (sub.dcs != 0) dcsCodes[sub.dcs] = (dcsCodes[sub.dcs] ?: 0) + m
        for (i in 0 until m) { deemph += de * (au[i] - deemph); au[i] = (deemph * 0.6).toFloat() }
        lp.process(au, m, au2)
        val a2 = au2; val hpa = 1 - exp(-2 * PI * 300 / fs)
        for (i in 0 until m) {
            // the envelope of the voice band (a one-pole high-pass at 300 Hz keeps the sub-audible tone out of it)
            hp += hpa * (a2[i] - hp); val v = a2[i] - hp
            envAcc += v * v
            if (++envN >= envWin) { env.add(sqrt(envAcc / envN).toFloat()); envAcc = 0.0; envN = 0 }
        }
        val k8 = to8.process(a2, m, a8)
        if (digital()) {
            // a digital channel records and plays its decoded voice, as many 8 kHz samples as the FM audio would have been
            if (v8.size < k8) v8 = FloatArray(2 * k8 + 16)
            pull(v8, k8); clip.push(v8, k8)
            if (a48.size < 6 * k8 + 16) a48 = FloatArray(12 * k8 + 32)
            out48 = if (listen) v48.process(v8, k8, a48) else 0
        } else {
            clip.push(a8, k8)
            out48 = if (listen) to48.process(a2, m, a48) else 0
        }
        if (powN > fs / 10) { levelDb = 10 * log10(pow / powN + 1e-9); pow = 0.0; powN = 0 }
    }

    /** Carrier offset: the median of the 100 ms means (a burst of clicks moves one mean, not the median), and their spread. */
    override fun offset(skip: Int): ProbeOffset {
        if (means.size - skip < 3) return ProbeOffset(Double.NaN, 0.0)
        val s = means.subList(skip, means.size).sorted()
        val med = s[s.size / 2]; val q1 = s[s.size / 4]; val q3 = s[s.size * 3 / 4]
        return ProbeOffset(med, (q3 - q1) / 1.35 / sqrt(s.size.toDouble()))
    }

    /** The tone (or code) heard through most of the transmission: half of it at least, so a moment of voice read as a tone does not count. */
    override fun tone(): Double = top(tones, 0.0, subN)
    /** The share of the transmission a DCS code must be read through (GMRS asks less: see its DCS_SHARE). */
    var dcsShare = TONE_SHARE
    override fun dcs(): Int = if (tone() != 0.0) 0 else top(dcsCodes, 0, subN, dcsShare)
    override fun end() { cw.end(); idc.analog.flush(); look(true) }
    companion object {
        fun <K> top(m: Map<K, Int>, none: K, total: Long, share: Double = TONE_SHARE): K { var b = none; var v = 0; for ((k, n) in m) if (n > v) { v = n; b = k }; return if (v >= share * total) b else none }
    }
}

class WatchOpen<P : WatchProbe>(val id: Int, var k: Int, var hz: Long, var startMs: Double, var quietMs: Double, var peak: Double, var snr: Double,
                                var probe: P?, var cut: Boolean, var shifted: Boolean, var tileKey: String) {
    /** Its demodulator heard a voice ([SPEECH_MIN] speech blocks): a transmission. Until then a steady carrier, which no
     *  count, log, recording, listening or scan takes. One no demodulator measures (all were busy) counts as before. */
    var talk = true
    /** When its demodulator started (engine ms): the speech meter's time is from here. */
    var probeAt = 0.0
    /** When its carrier came up (startMs as it opened, before a late voice moves startMs). */
    var keyMs = startMs
    /** Part of one wideband event (one tone or one audio opening many channels at once): shown once, never counted. */
    var flood = false
    /** Keyed in the same second as [FLOOD_MIN] or more others: not counted until this (engine ms), while the event check
     *  reads their tones and audio. */
    var holdUntil = 0.0
    /** A weaker open beside a stronger one, keyed with it and on the same tone: that carrier's splatter, not its own
     *  repeater, so it is never counted, tiled or shown as steady. */
    var splat = false
}

/** A wideband event on the air: how many channels, their span, the tone they share (0 when the audio was the match), since when. */
data class HpFlood(val channels: Int, val loHz: Long, val hiHz: Long, val tone: Double, val sinceMs: Double)

/** An open channel holding a carrier with no voice: its frequency, tile, since when and its level; [own]: on one of the
 *  attached radio's own spurs (an RTL-SDR's 28.8 MHz reference harmonics), never a transmission. */
data class HpSteady(val hz: Long, val key: String, val sinceMs: Double, val levelDb: Double, val own: Boolean = false)

data class HpReplayState(val active: Boolean, val label: String, val kind: String, val clip: Int, val pos: Double, val total: Double)

data class HpStats(
    val onAir: Int, val steady: Int, val stations: Int, val probes: Int, val cap: Int, val costMs: Double, val clipS: Long, val clipMB: Double,
    val capMB: Double, val oldestMs: Double, val channels: Int,
    /** The open carriers on the radio's own spurs (Hz), shown as such and never counted. */
    val own: List<Long> = emptyList(),
)

/** How close (Hz) a carrier must sit to one of the radio's own spurs to be taken as it: the reference's error is ppm. */
const val OWN_SPUR_HZ = 4_000L

/** The span's noise: the power the quietest quarter of its channels sit at (a carrier or a hundred barely move it). */
fun quietQuarter(power: FloatArray, count: Int): Float {
    if (count <= 0) return 0f
    val v = power.copyOf(count); v.sort()
    return v[(count - 1) / 4]
}
fun quietQuarter(v0: DoubleArray, count: Int): Double {
    if (count <= 0) return 0.0
    val v = v0.copyOf(count); v.sort()
    return v[(count - 1) / 4]
}

/** The whole picture, twice a second. CB's snapshot adds its channels ([com.rocketgod.mayhem.core.cb.CbSnap]). */
open class HpSnap(
    val now: Double, val centerHz: Long, val rate: Int, val spanLo: Double, val spanHi: Double, val tiles: List<HpTile>,
    val rows: List<HpTxRow>, val convs: List<HpConv>, val heat: HpHeat, val playing: List<String>, val replay: HpReplayState, val stats: HpStats,
    val steady: List<HpSteady> = emptyList(),
    val flood: HpFlood? = null,
)

private class Replay(val mixer: ReplayMixer, val label: String, val kind: String, val to48: Resampler, val buf8: FloatArray, val buf48: FloatArray, var acc: Double)

/**
 * Every channel of a plan in the span at once: the measurement, the opening and closing, the demodulators and their
 * cap, the listening, the time machine and the snapshot. What is HAM+'s own (its plan, its FM probe) or CB's comes in
 * through [WatchPlan], [makeProbe] and [gate].
 *
 * Every call runs under the engine's lock: [onIq] on the DSP thread, the commands ([replayTx], [setPrefs], ...) from
 * the screen. [clock] is the wall clock (ms) and [perf] a monotonic clock (ms) the demod cost is timed with.
 */
abstract class ChannelWatch<P : WatchProbe>(
    val plan: WatchPlan,
    private val clock: () -> Double,
    private val perf: () -> Double,
    trackerOf: ((() -> Double) -> HamTracker)? = null,
) : IqProcessor {
    override val wantsFm = false
    override val producesAudio = true

    @Volatile var centerHz = 146_001_250L
    var params = HpParams(); private set
    val tracker: HamTracker
    val clips = ClipStore()
    /** Wall-clock anchoring: the engine's time is the samples it has had; it follows the wall clock when [followClock]. */
    @Volatile var followClock = true
    /** A cap set from outside (tests, a device setting); 0 lets the measurement set it. */
    @Volatile var fixedCap = 0
    /** The receiver clipped until then (engine ms): probes are told, so nothing digital is named from it. */
    protected var clipUntil = 0.0
    /** Clipping is checked on this watcher's buffers (CB leaves it off). */
    protected open val checkClip = false

    private val _snap = MutableStateFlow<HpSnap?>(null)
    val snap: StateFlow<HpSnap?> = _snap.asStateFlow()

    protected val lock = Any()
    protected var rate = 0; private set
    private var samples = 0L; private var baseMs = 0.0
    protected var nfft = 4096; private set
    private var re = FloatArray(0); private var im = FloatArray(0); private var win = FloatArray(0); private var acc = DoubleArray(0); private var frames = 0
    private var pdb = DoubleArray(0)
    private var fi = FloatArray(0); private var fq = FloatArray(0)
    protected var first = 0L; private set
    protected var count = 0; private set
    protected var hamBand = BooleanArray(0); private set
    protected var power = FloatArray(0); private set
    private var floorDb = FloatArray(0)
    protected var snr = FloatArray(0); private set
    private var over = IntArray(0)
    /** A candidate's demodulator, started on its first measurement over the threshold (by raster index), so the open it
     *  becomes once it holds [OPEN_PERSIST] measurements has heard it from its keyup: a CW ID sent at once is read whole. */
    private class Early<P>(val probe: P, val at: Double)
    private val early = LinkedHashMap<Int, Early<P>>()
    protected val opens = LinkedHashMap<Int, WatchOpen<P>>()
    /** The span's noise at the last measurement, and until when the gain is settling (engine ms). */
    private val commons = ArrayList<Float>(); private var settleUntil = 0.0; private var gainOver = 0
    private var nextId = 1
    private var lastMeasure = 0.0; private var lastSnap = 0.0; private var lastCap = 0.0; private var lastLog = 0.0; private var lastCenter = 0L
    /** Probe processing time measured: ms a probe takes per second of signal (smoothed), and the cap it sets. */
    var costMs = 0.0; private set
    var cap = CAP_START; private set
    private var costT = 0.0; private var costSig = 0.0; private var costProbeS = 0.0
    private var outBuf = FloatArray(96_000); private var outLen = 0; private var mix = FloatArray(0)
    private var replay: Replay? = null
    var playing: List<String> = emptyList(); private set
    /** How loud one of the channels heard is in the mix: [rank] in keyup order (the newest last) of [of]. Even here. */
    protected open fun mixGain(rank: Int, of: Int): Double = 1.0

    init { tracker = trackerOf?.invoke { nowMs() } ?: HamTracker { nowMs() } }

    /** A demodulator for a carrier at [hz] (tile [key]). */
    protected abstract fun makeProbe(hz: Long, key: String): P

    fun nowMs(): Double = baseMs + samples * 1000.0 / max(1, rate)

    fun setParams(p: HpParams) { synchronized(lock) { params = p } }
    fun setPrefs(p: HpPrefs, labels: Map<String, String>? = null) { synchronized(lock) { tracker.prefs = p; if (labels != null) tracker.labels = labels } }
    fun restore(s: HpSaved?) { synchronized(lock) { tracker.restore(s) } }
    fun save(): HpSaved = synchronized(lock) { tracker.save() }

    override fun reset(rate: Int) { synchronized(lock) { resetLocked(rate) } }

    private fun resetLocked(rate: Int) {
        this.rate = rate; samples = 0; baseMs = clock()
        nfft = plan.nfft(rate)
        re = FloatArray(nfft); im = FloatArray(nfft); acc = DoubleArray(nfft); pdb = DoubleArray(nfft); frames = 0
        win = FloatArray(nfft) { (0.5 - 0.5 * cos(2 * PI * it / (nfft - 1))).toFloat() }
        closeAll(); layout()
        Diag.log("%s: %.2f Msps · %d channels on a %s kHz raster · probe cap %d".format(Locale.US, plan.name, rate / 1e6, count, (plan.raster / 1e3).toString(), cap))
    }

    protected open fun layout() {
        val half = plan.spanHalf(rate); val R = plan.rasterHz
        val f = ceil((centerHz - half) / R).toLong(); val l = floor((centerHz + half) / R).toLong()
        first = f; count = max(0, (l - f + 1).toInt())
        // only the plan's bands open channels: a span reaching past a band's edge leaves the rest alone
        hamBand = BooleanArray(count) { plan.inPlan(hzOf(it)) }
        power = FloatArray(count) { -120f }; floorDb = FloatArray(count) { Float.NaN }; snr = FloatArray(count); over = IntArray(count)
        lastCenter = centerHz; commons.clear(); settleUntil = 0.0; gainOver = 0; early.clear()
        tracker.setSpan(centerHz - half, centerHz + half)
    }

    /** Raster points land on the hertz (an 8.33 kHz raster is not a whole number). */
    protected fun hzOf(k: Int): Long = Math.round((first + k) * plan.rasterHz)

    /** Debug builds: every buffer in, as it came (the hpiq hook records the air for a fixture). */
    @Volatile var iqTap: ((ByteArray, Int, Int, Long) -> Unit)? = null
    override fun onIq(iq: ByteArray, len: Int, rate: Int) { iqTap?.invoke(iq, len, rate, centerHz); synchronized(lock) { onIqLocked(iq, len, rate) } }

    private fun onIqLocked(iq: ByteArray, len: Int, rate: Int) {
        if (rate != this.rate) resetLocked(rate)
        if (centerHz != lastCenter) { closeAll(); acc.fill(0.0); frames = 0; layout() }
        val n = len / 2
        if (fi.size < n) { fi = FloatArray(n); fq = FloatArray(n) }
        for (k in 0 until n) { fi[k] = (iq[2 * k].toInt() and 0xff) - 127.5f; fq[k] = (iq[2 * k + 1].toInt() and 0xff) - 127.5f }
        val nn = nfft; val step = max(nn, n / 4)
        var off = 0
        while (off + nn <= n && frames < 16) {
            for (k in 0 until nn) { re[k] = fi[off + k] * win[k]; im[k] = fq[off + k] * win[k] }
            Dsp.fft(re, im)
            for (k in 0 until nn) acc[k] += (re[k] * re[k] + im[k] * im[k]).toDouble()
            frames++; off += step
        }
        samples += n
        if (checkClip && iqClippingU8(iq, len, 16)) clipUntil = nowMs() + CLIP_HOLD_MS
        if (followClock && abs(nowMs() - clock()) > 3_000) baseMs = clock() - samples * 1000.0 / this.rate
        val now = nowMs()
        if (now - lastMeasure >= MEASURE_MS && frames > 0) { lastMeasure = now; measure(now) }
        runProbes(n, now)
        speechStep(now)
        if (now - lastSnap >= SNAP_MS) { lastSnap = now; _snap.value = snapshotLocked(now) }
    }

    /** Channel powers, floors, SNRs; carriers open and close. */
    private fun measure(now: Double) {
        val nn = nfft; val binHz = rate.toDouble() / nn; val half = max(1, (4_000 / binHz).roundToInt())
        for (k in 0 until nn) pdb[(k + nn / 2) % nn] = acc[k] / frames
        acc.fill(0.0); frames = 0
        for (k in 0 until count) {
            val c = ((hzOf(k) - centerHz) / binHz).roundToInt() + nn / 2
            var s = 0.0; var cnt = 0
            for (b in max(1, c - half)..min(nn - 2, c + half)) { s += pdb[b]; cnt++ }
            val db = (10 * log10(s / max(1, cnt) + 1e-12)).toFloat()
            power[k] = db
        }
        // each channel's floor is kept against the span's own noise (its quietest quarter), so a gain change (AGC, LNA, amp)
        // that lifts the whole span moves no channel: only a carrier rises above its neighbors
        val common = quietQuarter(power, count)
        // a gain step: until it has settled, every channel not open takes its level as its floor, so none opens on it
        if (count >= GAIN_MIN_CH && commons.size >= GAIN_REF) {
            val ref = commons.sorted()[GAIN_REF shr 1]
            // a real gain step holds for two measurements before we settle, so one carrier keying up (which lifts the
            // common for a single measurement) is not mistaken for an AGC/LNA/amp step
            gainOver = if (abs(common - ref) >= GAIN_STEP_DB) gainOver + 1 else 0
            if (gainOver >= 2) settleUntil = now + SETTLE_MS
        }
        commons.add(common); if (commons.size > GAIN_REF) commons.removeAt(0)
        val settling = now < settleUntil
        val held = HashSet<Int>()
        // every open channel (and its neighbors) is held: its floor is frozen so a steady carrier is not self-absorbed
        for (o in opens.values) for (d in -1..1) held.add(o.k + d)
        for (k in 0 until count) {
            val rel = power[k] - common
            val f = floorDb[k]
            // the floor starts at the span's shared quiet level (0 over common), not the channel's own level, so a carrier
            // already up when we tune to the band still opens; it is held while the channel is open (and during a gain step)
            // so a steady carrier is not absorbed and a uniform shift cancels against the common; a closed channel tracks
            // its noise (fast down, slow up)
            floorDb[k] = if (f.isNaN()) 0f else if (k in held || settling) f else if (rel < f) f + 0.3f * (rel - f) else f + 0.004f * (rel - f)
            snr[k] = rel - floorDb[k]
        }
        gate(now, pdb, binHz)
    }

    /** Which channels open and close, on the measurement just made ([pdb]: the span's power a bin, DC in the middle). */
    protected open fun gate(now: Double, pdb: DoubleArray, binHz: Double) {
        val p = params; val pl = plan
        fun nearDc(k: Int) = abs(hzOf(k) - centerHz) < 6_000
        // open channels: still above the closing level near their raster point?
        for (o in opens.values.toList()) {
            var best = -99.0
            for (d in -1..1) { val j = o.k + d; if (j in 0 until count) best = max(best, snr[j].toDouble()) }
            o.snr = best; o.peak = max(o.peak, best)
            if (best > p.thresholdDb - 3) o.quietMs = 0.0
            else if (o.quietMs == 0.0) o.quietMs = now
            else if (now - o.quietMs >= CLOSE_HOLD_MS) close(o, o.quietMs)
        }
        // a carrier must hold above threshold for OPEN_PERSIST consecutive measurements before it opens, so a one-measurement
        // burst of receiver energy (skirts, IMD, a spur) when a strong carrier keys up does not open a crowd across the span
        for (k in 0 until count) over[k] = if (snr[k] > p.thresholdDb) over[k] + 1 else 0
        // new carriers: held over the threshold long enough, the strongest raster point within 7.5 kHz, clear of the open ones;
        // one that would open but has not held long enough yet gets its demodulator now (see [early]), nothing else
        val seen = HashSet<Int>()
        for (k in 0 until count) {
            if (snr[k] <= p.thresholdDb || over[k] < 1 || nearDc(k) || !hamBand[k]) continue
            var peak = true
            for (d in -pl.peakSteps..pl.peakSteps) { val j = k + d; if (d != 0 && j in 0 until count && power[j] > power[k]) { peak = false; break } }
            if (!peak) continue
            if (opens.values.any { abs(it.k - k) <= pl.clearSteps }) continue
            if (intermod(k)) continue
            if (over[k] >= OPEN_PERSIST) openAt(k, now) else prestart(k, now, seen)
        }
        early.keys.retainAll(seen)
    }
    /** A candidate not yet held long enough: its demodulator starts now, within the probe cap, never on our own spur. */
    private fun prestart(k: Int, now: Double, seen: HashSet<Int>) {
        seen.add(k)
        if (early.containsKey(k) || ownSpur(hzOf(k)) || probes() + early.size >= cap) return
        val hz = hzOf(k)
        early[k] = Early(makeProbe(hz, tileKey(hz)), now)
    }

    protected fun tileKey(hz: Long): String = chanKey(tracker.tileHz(hz))
    private fun wanted(key: String): Boolean { val pr = tracker.prefs; return pr.hold == key || key in pr.prio }
    protected fun probes(): Int = opens.values.count { it.probe != null }

    protected fun openAt(k: Int, now: Double): WatchOpen<P> {
        val hz = hzOf(k); val key = tileKey(hz)
        val o = WatchOpen<P>(nextId++, k, hz, now - MEASURE_MS, 0.0, snr[k].toDouble(), snr[k].toDouble(), null, false, false, key)
        o.probeAt = now
        // the radio's own spur: shown as a steady carrier, never demodulated, counted or logged
        if (ownSpur(hz)) { o.talk = false; opens[o.id] = o; return o }
        if (fixedCap != 0) cap = fixedCap
        if (probes() >= cap && wanted(key)) {
            // a followed or priority channel takes the probe of the newest other one, which is then marked cut
            val victim = opens.values.filter { it.probe != null && !wanted(it.tileKey) }.maxByOrNull { it.startMs }
            if (victim != null) { if (victim.probe?.speech?.heard == true) victim.talk = true; victim.probe = null; victim.cut = true }
        }
        if (probes() < cap) attach(o, now)
        opens[o.id] = o
        // many keyed in the same second wait for the wideband-event check before any of them counts
        val near = opens.values.filter { abs(it.keyMs - o.keyMs) <= FLOOD_WIN_MS }
        if (near.size >= FLOOD_MIN) for (x in near) if (x.holdUntil == 0.0) x.holdUntil = x.keyMs + FLOOD_HOLD_MS
        return o
    }
    /**
     * A short burst is no talker: its speech must span [TALK_SPAN_MS] (a courtesy beep or a kerchunk is
     * shorter), and a channel keyed with a much stronger one beside it ([GHOST_HZ], [GHOST_DB], within [GHOST_MS]) is that
     * one's splatter (a DMR repeater's FSK reads as a data burst 20 kHz off), not a talker of its own.
     */
    protected fun ghost(o: WatchOpen<P>): Boolean =
        opens.values.any { x -> x !== o && abs(x.hz - o.hz) <= GHOST_HZ && x.peak - o.peak >= GHOST_DB && abs(x.keyMs - o.keyMs) <= GHOST_MS }
    /** Gives an open channel a demodulator: from now it is a transmission only once that hears a voice. */
    protected fun attach(o: WatchOpen<P>, now: Double) {
        // a demodulator started early on this raster point carries on, with the time it started
        val e = early.remove(o.k)
        if (e != null) { o.probe = e.probe; o.probeAt = e.at } else { o.probe = makeProbe(o.hz, o.tileKey); o.probeAt = now }
        o.talk = false
    }
    /** When the open channel's voice was last heard (engine ms), or -1. */
    protected fun lastSpeech(o: WatchOpen<P>): Double { val s = o.probe?.speech; return if (s != null && s.lastMs >= 0) o.probeAt + s.lastMs else -1.0 }
    /** Open channels holding a carrier with no voice: each one's frequency, since when and its level. */
    fun steadyOpens(now: Double): List<HpSteady> = opens.values.filter { !it.talk && !it.splat && now - it.startMs >= STEADY_SHOW_MS }
        .map { o -> HpSteady(o.hz, o.tileKey, o.startMs, o.probe?.levelDb?.roundToInt()?.toDouble() ?: -90.0, ownSpur(o.hz)) }
    /**
     * The attached radio's own spurs are every [ownSpurStep] Hz (0: none known). An RTL-SDR's R820T or R828D makes one
     * at each harmonic of its 28.8 MHz reference (432.000 is the 15th): a steady carrier with a drone on it that no one
     * sends, so a carrier within [OWN_SPUR_HZ] of one gets no demodulator and is never a transmission.
     */
    @Volatile var ownSpurStep = 0L
    fun ownSpur(hz: Long): Boolean { val st = ownSpurStep; if (st <= 0) return false; val r = hz % st; return min(r, st - r) <= OWN_SPUR_HZ }
    /** A receiver intermodulation product (2*f1-f2 of two stronger open carriers), made in our own front end, not on the
     *  air: a candidate within [INTERMOD_HZ] of one, both parents [INTERMOD_DB] dB or more stronger, is not opened. */
    protected fun intermod(k: Int): Boolean {
        val hz = hzOf(k); val p = power[k].toDouble()
        val strong = opens.values.filter { power[it.k].toDouble() >= p + INTERMOD_DB }
        for (a in strong) for (b in strong) if (a !== b && abs(hz - (2 * a.hz - b.hz)) <= INTERMOD_HZ) return true
        return false
    }
    /** A weaker open beside a stronger one, its voice starting with that carrier's and keyed up after it, on the same
     *  sub-audible tone, is that carrier's splatter (FM deviation reaching a raster point ~20 kHz off), not its own. */
    protected fun sameToneSplatter(o: WatchOpen<P>): Boolean {
        val t = o.probe?.tone() ?: 0.0; if (t == 0.0) return false
        for (x in opens.values) {
            if (x === o || x.peak - o.peak < SPLATTER_DB || abs(x.hz - o.hz) > GHOST_HZ || abs(x.startMs - o.startMs) > GHOST_MS || o.keyMs < x.keyMs) continue
            val xt = x.probe?.tone() ?: 0.0; if (xt != 0.0 && abs(xt - t) < 0.6) return true
        }
        return false
    }
    /** A voice first heard this long after its carrier came up starts the transmission (CB's AM measure takes longer). */
    protected var talkLateMs = TALK_LATE_MS
    /** Speech: an open channel becomes a transmission once its voice is heard, and one whose voice has stopped for
     *  [SPEECH_LAPSE_MS] while its carrier stays ends at its last word (the carrier left on is steady from there). */
    private fun speechStep(now: Double) {
        for (o in opens.values.toList()) {
            val p = o.probe ?: continue
            // a weaker neighbor on the same tone, keyed with a stronger carrier, is that carrier's splatter: demote it
            if (!o.splat && o.talk && sameToneSplatter(o)) { o.splat = true; o.talk = false }
            if (o.splat) continue
            if (!o.talk) {
                // a named digital mode is a transmission (its voice is not FM speech)
                if (p.digital()) { o.talk = true; continue }
                if (!p.speech.heard || p.speech.lastMs - p.speech.firstMs < TALK_SPAN_MS || ghost(o)) continue
                o.talk = true
                // a carrier that was up a while before its voice (a carrier left on, then a talker) starts at the voice
                val first = o.probeAt + p.speech.firstMs - SPEECH_BLOCK_MS
                if (first - o.startMs > talkLateMs) o.startMs = first - TALK_PRE_MS
                continue
            }
            val last = if (p.digital()) (if (p.lastDigitalMs >= 0) o.probeAt + p.lastDigitalMs else -1.0) else lastSpeech(o)
            if (last >= 0 && now - last > SPEECH_LAPSE_MS) close(o, last + CLOSE_HOLD_MS)
        }
    }

    protected open fun close(o: WatchOpen<P>, endMs: Double) {
        opens.remove(o.id)
        // a carrier that never carried a voice, or one channel of a wideband event, is no transmission: nothing counted,
        // logged or kept
        if (!o.talk || o.flood) { steadyClosed(o, endMs); return }
        if (endMs - o.startMs < TX_MIN_MS) return
        val p = o.probe
        val off = p?.offset(2) ?: ProbeOffset(Double.NaN, 0.0)
        p?.end()
        val recorded = p != null && !o.cut
        val digital = p?.digital() == true
        val cwStr = (p?.cwId()?.ifEmpty { null } ?: p?.cw0).orEmpty()
        // a sub-second talking open with nothing to corroborate it (no tone, CW/ident or digital frame) is keyup splatter
        // or a transient that briefly read as voice, not a transmission: no tile
        if (endMs - o.startMs < TILE_MIN_MS && !digital && !(p != null && (p.tone() != 0.0 || p.dcs() != 0 || cwStr.isNotEmpty() || p.ident() != null))) return
        val tone = if (p != null && !digital) p.tone() else 0.0
        val envN = ceil((endMs - o.startMs) / ENV_MS).toInt()
        val e0 = max(0, ((o.startMs - o.probeAt) / ENV_MS).roundToInt())
        val env = p?.env?.let { e -> FloatArray(max(0, min(e.size, e0 + envN) - e0)) { e[e0 + it] } } ?: FloatArray(0)
        val t = TxRec(o.id, o.hz, o.startMs, endMs, (o.peak * 10).roundToInt() / 10.0, off.hz, off.sd,
            tone, if (p != null && !digital) p.dcs() else 0, p?.cwId()?.ifEmpty { null } ?: p?.cw0 ?: "", env, recorded, p?.ident())
        if (recorded) {
            // (the audio from the transmission's start: later than its demodulator's when the voice came after the carrier)
            val data = p!!.clip.done()
            val at = min(data.size, max(0, ((o.startMs - o.probeAt) * CLIP_RATE / 1000).roundToInt()))
            clips.add(Clip(o.id, o.hz, o.startMs, data.copyOfRange(at, min(data.size, at + ((endMs - o.startMs) * CLIP_RATE / 1000).roundToInt()))))
        }
        closed(o, t)
        tracker.addTx(t)
    }

    /** A steady carrier went (or the span moved): HAM+ keeps nothing of it. */
    protected open fun steadyClosed(o: WatchOpen<P>, endMs: Double) { /* nothing */ }
    /** A finished transmission, just before the tracker has it. */
    protected open fun closed(o: WatchOpen<P>, t: TxRec) { /* HAM+ keeps nothing more */ }

    private fun closeAll() { val now = nowMs(); for (o in opens.values.toList()) close(o, now) }
    /** Ends every channel still open now, as transmissions that ended here (the end of a recording, a test). */
    fun endAll() = synchronized(lock) { closeAll() }

    /** A channel that counts: a voice heard on it, and not one channel of a wideband event. */
    protected fun counted(o: WatchOpen<P>): Boolean = o.talk && !o.flood && nowMs() >= o.holdUntil
    /**
     * Whether two open channels carry the same audio right now: their voice envelopes over the last [LINK_LIVE_MAX]
     * frames (5 s) both have, lined up in time (each demodulator's frames start when it did), correlating at the best
     * lag within [LINK_LIVE_LAG] frames either way. The last five seconds, not the first: a carrier up before its talker
     * (a tail, a courtesy tone) is judged on the speech. The link check and the wideband-event check both ask this, so
     * they never disagree.
     */
    fun sameAudio(x: WatchOpen<P>, y: WatchOpen<P>): Double {
        val a = x.probe?.env ?: return -1.0; val b = y.probe?.env ?: return -1.0
        val end = min(x.probeAt + a.size * ENV_MS, y.probeAt + b.size * ENV_MS)
        val start = maxOf(x.probeAt, y.probeAt, end - LINK_LIVE_MAX * ENV_MS); val n = floor((end - start) / ENV_MS).toInt()
        if (n < LINK_LIVE_FRAMES) return -1.0
        val ia = ((start - x.probeAt) / ENV_MS).roundToInt(); val ib = ((start - y.probeAt) / ENV_MS).roundToInt()
        fun cut(e: List<Float>, i: Int): FloatArray { val lo = max(0, min(e.size, i)); val hi = max(lo, min(e.size, i + n)); return FloatArray(hi - lo) { e[lo + it] } }
        return envCorr(cut(a, ia), cut(b, ib), 0, LINK_LIVE_LAG)
    }
    /** Pairs of open channels (by id) heard carrying the same audio right now: linked repeaters. */
    private val liveLinked = HashSet<String>()
    private var linkAt = 0.0
    /** The wideband event on the air now, if any. */
    var flood: HpFlood? = null; private set
    /** Four times a second: open channels that keyed up together are compared for the same audio (linked repeaters), and
     *  many keyed up together on one tone or one audio are one wideband event. */
    private fun checkLinks(now: Double) {
        if (now - linkAt < 250) return
        linkAt = now
        checkFlood()
        val os = opens.values.filter { counted(it) && it.probe != null && it.probe!!.env.size >= LINK_LIVE_FRAMES }
        val ids = os.map { it.id }.toSet()
        liveLinked.removeAll { k -> k.split('|').map { it.toInt() }.any { it !in ids } }
        for (i in os.indices) for (j in i + 1 until os.size) {
            val (x, y) = if (os[i].keyMs <= os[j].keyMs) os[i] to os[j] else os[j] to os[i]
            if (abs(x.hz - y.hz) < 50_000 || y.keyMs - x.keyMs > LINK_EDGE_MS || x.tileKey == y.tileKey) continue
            val key = "${x.id}|${y.id}"; if (key in liveLinked) continue
            if (sameAudio(x, y) >= LINK_CORR) liveLinked.add(key)
        }
        tracker.liveLinks = liveLinked.mapNotNull { k -> val (a, b) = k.split('|').map { it.toInt() }; val oa = opens[a]; val ob = opens[b]; if (oa != null && ob != null) listOf(oa.tileKey, ob.tileKey).sorted().joinToString("|") else null }.toSet()
    }
    /**
     * One signal smeared across the span (overload, intermod, a strong signal leaking in) opens many unrelated channels in
     * the same second, all on one sub-audible tone or all carrying one audio. [FLOOD_MIN] or more channels keyed within
     * [FLOOD_WIN_MS] of each other that share a tone, or the same audio by [sameAudio], are one wideband event: shown
     * once, none of them counted as talking, logged, kept or holding the scan. A linked pair or trio stays under it.
     */
    private fun checkFlood() {
        val os = opens.values.filter { it.talk && it.probe != null }
        var best: List<WatchOpen<P>> = emptyList(); var tone = 0.0
        for (a in os) {
            val near = os.filter { abs(it.keyMs - a.keyMs) <= FLOOD_WIN_MS }
            if (near.size < FLOOD_MIN) continue
            val t = a.probe!!.tone(); val byTone = if (t != 0.0) near.filter { abs(it.probe!!.tone() - t) < 0.6 } else emptyList()
            val byAudio = near.filter { it === a || sameAudio(a, it) >= LINK_CORR }
            val toneWins = byTone.size >= byAudio.size; val g = if (toneWins) byTone else byAudio
            if (g.size >= FLOOD_MIN && g.size > best.size) { best = g; tone = if (toneWins) t else 0.0 }
        }
        for (o in best) o.flood = true
        // (and the ones keyed with them that no demodulator measures: the event took the demodulators)
        if (best.isNotEmpty()) { val k = best.map { it.keyMs }.sorted()[best.size shr 1]; for (o in opens.values) if (o.probe == null && abs(o.keyMs - k) <= FLOOD_WIN_MS) o.flood = true }
        val on = opens.values.filter { it.flood }
        flood = if (on.isNotEmpty()) HpFlood(on.size, on.minOf { it.hz }, on.maxOf { it.hz }, if (tone != 0.0) tone else flood?.tone ?: 0.0, on.minOf { it.keyMs }) else null
    }
    /** Two open channels carry the same audio: heard linked right now, or a link learned before. */
    private fun linkedNow(a: WatchOpen<P>, b: WatchOpen<P>): Boolean = "${a.id}|${b.id}" in liveLinked || "${b.id}|${a.id}" in liveLinked || tracker.linked(a.tileKey, b.tileKey)

    /**
     * Which open channels are heard: the followed one alone; else priority ones when open; else all (mix) or the newest.
     * Linked repeaters carry the same voice a little apart, an echo when mixed: only one copy is heard, the stronger.
     */
    private fun listenSet(): List<WatchOpen<P>> {
        val pr = tracker.prefs
        var c = opens.values.filter { counted(it) && it.probe != null && it.tileKey !in pr.mute }
        // a repeater input is the same voice as its output: the output is heard
        val c0 = c
        c = c0.filter { o -> !(tracker.outputOf(o.hz) != 0L && c0.any { x -> x.tileKey == o.tileKey && x !== o }) }
        if (pr.hold.isNotEmpty()) return c.filter { it.tileKey == pr.hold }
        val pri = c.filter { it.tileKey in pr.prio }
        if (pri.isNotEmpty()) c = pri
        val one = ArrayList<WatchOpen<P>>()
        for (o in c.sortedByDescending { it.snr }) if (one.none { linkedNow(it, o) }) one.add(o)
        c = one.sortedBy { it.startMs }
        return if (params.mode == HpParams.Mode.NEWEST) c.takeLast(1) else c.takeLast(4)
    }

    private fun runProbes(n: Int, now: Double) {
        checkLinks(now)
        val listen = if (replay != null) emptyList() else listenSet()
        playing = listen.map { it.tileKey }
        val t0 = perf()
        var voices = 0; var m = 0; var probes = 0
        for (o in opens.values) {
            val p = o.probe ?: continue
            probes++
            val hear = listen.any { it === o }
            p.clipped = now < clipUntil
            p.push(fi, fq, n, hear)
            // a carrier that is off its channel by more than half a step moves to the right one, once (on a 6.25 kHz
            // grid that can be a channel between two raster points, kept at its own frequency)
            if (plan.snap && !o.shifted && now - o.startMs > 500) {
                o.shifted = true
                val off = p.offset(1); val g = plan.grid(o.hz); val shift = ((o.hz + off.hz) / g).roundToLong() * g - o.hz
                if (shift != 0L && abs(off.hz - shift) < abs(off.hz)) {
                    o.k += (shift.toDouble() / plan.raster).roundToInt(); o.hz += shift; o.tileKey = tileKey(o.hz); p.retune((o.hz - centerHz).toDouble())
                    for (i in p.means.indices) p.means[i] -= shift.toDouble()
                }
            }
            if (hear && p.out48 > 0) {
                if (mix.size < p.out48) mix = mix.copyOf(2 * p.out48)
                val gv = mixGain(listen.indexOf(o), listen.size).toFloat()
                if (voices == 0) { for (i in 0 until p.out48) mix[i] = p.a48[i] * gv; m = p.out48 } else for (i in 0 until min(m, p.out48)) mix[i] += p.a48[i] * gv
                voices++
            }
        }
        for (e in early.values) { probes++; e.probe.clipped = now < clipUntil; e.probe.push(fi, fq, n, false) }
        val dt = perf() - t0
        if (probes > 0) { costT += dt; costSig += n.toDouble() / rate; costProbeS += probes * n.toDouble() / rate }
        if (now - lastCap > 2_000 && costProbeS > 0.5) {
            lastCap = now
            val per = costT / costProbeS
            costMs = if (costMs != 0.0) 0.7 * costMs + 0.3 * per else per
            cap = if (fixedCap != 0) fixedCap else max(CAP_MIN, min(CAP_MAX, floor(BUDGET_MS / max(0.1, costMs)).toInt()))
            costT = 0.0; costSig = 0.0; costProbeS = 0.0
            if (now - lastLog > 30_000) {
                lastLog = now
                Diag.log("%s: demod cost %.1f ms per channel per second at %.2f Msps, cap %d channels".format(Locale.US, plan.name, costMs, rate / 1e6, cap))
            }
        }
        if (replay != null) { replayStep(n); return }
        if (voices == 0) return
        val g = params.volume / sqrt(voices.toDouble())
        for (i in 0 until m) out(mix[i] * g)
    }

    private fun out(v: Double) {
        if (outLen >= outBuf.size) outLen = 0
        outBuf[outLen++] = (if (v > 1) 1.0 else if (v < -1) -1.0 else v).toFloat()
    }

    override fun drainAudio(dst: FloatArray, max: Int): Int = synchronized(lock) {
        val k = min(max, outLen)
        System.arraycopy(outBuf, 0, dst, 0, k)
        if (k < outLen) System.arraycopy(outBuf, k, outBuf, 0, outLen - k)
        outLen -= k
        k
    }

    /** Replays: one transmission, the transmissions of a conversation, or the whole band from a moment on. */
    fun replayTx(ids: List<Int>, label: String, kind: String): Boolean = synchronized(lock) {
        val cs = ids.mapNotNull { clips.get(it) }
        if (cs.isEmpty()) return@synchronized false
        val parts = planReplay(cs).map { MixPart(it.id, it.at, clips.get(it.id)!!.data) }
        replay = Replay(ReplayMixer(parts, params.volume), label, kind, Resampler(AUDIO_RATE / CLIP_RATE), FloatArray(4096), FloatArray(4096 * 6 + 16), 0.0)
        true
    }

    /** The band from a moment on; after the last transmission, from the last one heard. False only when nothing is kept. */
    fun replayFrom(ms: Double): Boolean {
        val (ids, from) = synchronized(lock) { replayFromPlan(clips.all().map { ClipSpan(it.id, it.startMs, it.startMs + it.data.size * 1000.0 / CLIP_RATE) }, ms) }
        return replayTx(ids, "the band from ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(from.toLong()))}", "band")
    }

    fun stopReplay() { synchronized(lock) { replay = null } }
    /** Forgets everything heard: the channels, stations, pairs, links, the activity map and the time machine. */
    open fun clear() { synchronized(lock) { replay = null; tracker.clear(); tracker.heat = HpHeat(); clips.clear() } }

    private fun replayStep(n: Int) {
        val r = replay ?: return
        r.acc += n.toDouble() * CLIP_RATE / rate
        while (r.acc >= 1) {
            val k = min(r.buf8.size, floor(r.acc).toInt()); r.acc -= k
            val got = r.mixer.next(r.buf8, k)
            val q = r.to48.process(r.buf8, got, r.buf48)
            for (i in 0 until q) out(r.buf48[i].toDouble())
            if (r.mixer.done) { replay = null; return }
        }
    }

    fun replayState(): HpReplayState = synchronized(lock) { replayStateLocked() }

    private fun replayStateLocked(): HpReplayState {
        val r = replay ?: return HpReplayState(false, "", "", -1, 0.0, 0.0)
        return HpReplayState(true, r.label, r.kind, r.mixer.current(), r.mixer.pos.toDouble() / CLIP_RATE, r.mixer.total.toDouble() / CLIP_RATE)
    }

    /** The channels open now, as the tracker takes them. */
    private fun liveRecs(): List<LiveRec> = opens.values.filter { counted(it) }.map { o ->
        val p = o.probe
        val off = p?.offset(2) ?: ProbeOffset(Double.NaN, 0.0)
        LiveRec(o.id, o.hz, o.startMs, (o.snr * 10).roundToInt() / 10.0, if (p != null) p.levelDb.roundToInt().toDouble() else -90.0, off.hz,
            if (p != null && !p.digital()) p.tone() else 0.0, if (p != null && !p.digital()) p.dcs() else 0, p != null && !o.cut, p?.ident())
    }

    /** The whole picture now; the engine also publishes it on [snap] twice a second. */
    fun snapshot(): HpSnap = synchronized(lock) { snapshotLocked(nowMs()) }

    protected open fun snapshotLocked(now: Double): HpSnap {
        val tr = tracker
        tr.setLive(liveRecs()); tr.judge(now)
        val rows = tr.rows(now, 400)
        for (r in rows) r.recorded = r.recorded && (r.live || clips.has(r.id))
        val convs = tr.convs(rows, now).take(80)
        val tiles = tr.tiles(now, rows)
        val steady = steadyOpens(now)
        return HpSnap(now, centerHz, rate, tr.spanLo, tr.spanHi, tiles, rows, convs, tr.heat.copy(), playing, replayStateLocked(),
            HpStats(opens.values.count { counted(it) }, steady.size, tr.stationCount, probes(), cap, (costMs * 10).roundToInt() / 10.0, clips.seconds.roundToInt().toLong(),
                (clips.bytes / 1e5).roundToInt() / 10.0, (clips.cap / 1e5).roundToInt() / 10.0, clips.oldestMs(), count, steady.filter { it.own }.map { it.hz }), steady, flood)
    }
}

/** HAM+: every FM channel on the ham bands at once. */
open class HamPlusEngine(
    clock: () -> Double = { System.currentTimeMillis().toDouble() },
    perf: () -> Double = { System.nanoTime() / 1e6 },
) : ChannelWatch<WatchProbe>(HAM_PLAN, clock, perf) {
    override val checkClip = true
    /** What this span's 10 m channels found of the HF comb, so a new transmission starts with its lines known. */
    private val combMem = HfComb.Memory()
    override fun makeProbe(hz: Long, key: String): WatchProbe {
        val comb: ((Double) -> HfComb)? = if (hz < HfComb.TOP_HZ) { fs -> HfComb(fs, 7_000.0, Diag::log, 30.0, combMem) } else null
        return Probe(rate.toDouble(), (hz - centerHz).toDouble(), comb, centerHz.toDouble())
    }
}
