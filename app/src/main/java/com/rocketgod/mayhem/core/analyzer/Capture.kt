package com.rocketgod.mayhem.core.analyzer

import com.rocketgod.mayhem.core.IqProcessor
import com.rocketgod.mayhem.core.r433.Baseband
import com.rocketgod.mayhem.core.r433.BurstChannel
import com.rocketgod.mayhem.core.r433.BurstChannels
import com.rocketgod.mayhem.core.r433.BurstFn
import com.rocketgod.mayhem.core.r433.KeyDecoders
import com.rocketgod.mayhem.core.r433.KeyReading
import com.rocketgod.mayhem.core.r433.MAX_CHANNELS
import com.rocketgod.mayhem.core.r433.PulseData
import com.rocketgod.mayhem.core.r433.PulseDetect
import com.rocketgod.mayhem.core.r433.R433
import com.rocketgod.mayhem.core.r433.R433Registry
import com.rocketgod.mayhem.core.r433.R433Result
import com.rocketgod.mayhem.core.r433.RDevice
import com.rocketgod.mayhem.core.r433.exactBursts
import com.rocketgod.mayhem.core.r433.fmtValue
import com.rocketgod.mayhem.core.r433.groupOf
import com.rocketgod.mayhem.core.r433.zwDescribe
import com.rocketgod.mayhem.core.r433.zwMatches
import com.rocketgod.mayhem.core.r433.ssnDemod
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * The Analyzer's capture: every burst in the span, kept whole.
 *
 * This is the Devices front end (`r433/BurstChannels.kt`) with a recorder on each channel. When something lights up
 * anywhere in the span, a narrow receiver is tuned to it from 12 ms before it began, and everything that receiver
 * hears (its envelope, its discriminator and its own I/Q samples, all at about 250 kHz) is kept until it lets go.
 * Each becomes one captured signal: when, where, how long and how strong.
 *
 * The same burst is also offered to every Devices decoder (rtl_433, ProtoPirate's car keys, Mayhem's remotes and
 * sensors, Z-Wave), so a capture that is a known device says so. Twin of web/src/dsp/analyzer/capture.ts and Capture.swift.
 */

class Burst(
    val id: Int,
    /** Seconds since capture started (or into the file, for an import) at the burst's first kept sample. */
    val t: Double,
    /** Wall-clock time it ended, ms. */
    val wall: Long,
    /** Offset from the radio's center, Hz. */
    val hz: Double,
    /** The channel's sample rate. */
    val rate: Double,
    val n: Int,
    val env: ShortArray,
    val fm: ShortArray,
    /** Interleaved I, Q signed bytes at `rate`. */
    val iq: ByteArray,
    /** How long the carrier was up, ms (first rise to last fall). */
    val ms: Double,
    /** Peak level, dB below full scale, and over the noise before the burst. */
    val dbfs: Double,
    val snr: Double,
    /** What the Devices decoders made of it. */
    val matches: List<String>,
    /** The file it came from, for an import. */
    val src: String? = null,
)

/** A burst is kept for at most this long; past it, the rest is not stored (the decoders still hear it). */
const val MAX_BURST_S = 1.0
/** Carriers shorter than this are clicks, not signals. */
private const val MIN_BURST_MS = 0.5
/** Silver Spring frames read from a burst's samples carry the label its decoder in the device list gives them. */
private const val SSN_LABEL = "sensor: SilverSpring-Mesh"
/** Full scale of the envelope (see Baseband). */
private const val ENV_FULL = 16384.0
/**
 * A peak envelope level in dB below full scale, never above 0: the envelope is |I + jQ|, which reaches 3 dB over
 * full scale when I and Q are both at the top (a sound file turned into I/Q does that, as does a radio clipping).
 * Twin of capture.ts dbfsOf.
 */
fun dbfsOf(peak: Int): Double = min(0.0, 20 * log10(max(1, peak) / ENV_FULL))

/**
 * Two bursts at the same time within 150 kHz are one signal followed twice: an FSK packet's tones and sidebands can
 * light the spectrum wide enough for the finder to open a second channel beside the first. The stronger is kept,
 * or, within 3 dB, the one that hears two tones the further apart (the one centered on the packet).
 */
private const val SHADOW_HZ = 150_000
private const val SHADOW_DB = 3
/** An overload image: starting within this long of a burst at least this much stronger. */
private const val IMAGE_ONSET_S = 0.005
private const val IMAGE_DB = 10.0
/**
 * The receiver's mirror image: a burst at the radio's center mirrored (offset -hz, within MIRROR_HZ) of a burst at
 * least MIRROR_DB stronger that overlaps it in time. A Ford key hopping to 433.593 MHz with the radio at 433.92 shows
 * again at 434.247 MHz, about 16 dB down.
 */
private const val MIRROR_HZ = 20_000
private const val MIRROR_DB = 15.0
/** Bursts are held this long after they end (seconds), so a stronger one overlapping them can still claim them. */
private const val HOLD_S = 0.15

private val nextId = AtomicInteger(1)

/** A fresh burst id (for one read back from a session file). */
fun newBurstId(): Int = nextId.getAndIncrement()
/** Keep new ids above [id]: bursts restored from the last session already hold ids up to it. */
fun reserveBurstIds(id: Int) { nextId.updateAndGet { max(it, id + 1) } }

/** What a decoder said, in a few words. */
fun matchLabel(r: KeyReading): String {
    val what = if (r.family == "key") "car key" else if (r.family == "remote") "remote" else "weather"
    return "$what: ${r.model}${if (r.id.isNotEmpty()) " ${r.id}" else ""}"
}

/** The word an rtl_433 reading is labeled with, by its protocol's group (see groupOf), as the key decoders label theirs. */
private val FAMILY_WORD = mapOf("tire" to "tire", "key" to "car key", "remote" to "remote", "weather" to "weather", "other" to "sensor")
fun familyOf(dev: RDevice): String = FAMILY_WORD[groupOf(dev.name, dev.what ?: "")] ?: "sensor"

/**
 * What an rtl_433 decoder said, labeled by its family like the others ("tire: Schrader 08E4452"). Its protocol number
 * is internal numbering and stays off the card (the Devices app's DECODER row shows it). With no model in the
 * reading, the protocol's name stands in.
 */
fun deviceLabel(r: R433Result): String =
    "${familyOf(r.dev)}: ${r.data["model"]?.let { fmtValue(it) } ?: r.dev.name}${r.data["id"]?.let { " ${fmtValue(it)}" } ?: ""}"

private val OLD_LABEL = Regex("""^protocol (\d+): (.*)$""")

/** A label from an older session ("protocol 60: Schrader 08E4452") as it reads now ("tire: Schrader 08E4452"); others as they are. */
fun normalizeLabel(label: String): String {
    val m = OLD_LABEL.find(label) ?: return label
    val num = m.groupValues[1].toIntOrNull()
    val dev = R433Registry.all.firstOrNull { it.num == num }
    return "${if (dev != null) familyOf(dev) else "sensor"}: ${m.groupValues[2]}"
}

private val LABEL_FAMILY = Regex("""^[^:]*: """)
private val NOT_ALNUM = Regex("[^a-z0-9]")
/** A label's device, for telling two decoders' names for one device apart from two devices: no family word, case, spaces or punctuation. */
fun labelKey(label: String): String = label.replaceFirst(LABEL_FAMILY, "").lowercase().replace(NOT_ALNUM, "")

/**
 * Labels with each device once: two decoders that name the same device ("weather: Acurite 606TX 28" and rtl_433's
 * "weather: Acurite-606TX 28") read the same once case, spaces and punctuation are set aside. Each device keeps the
 * place of its first label and, of its labels, the one first in plain character order (a space before a hyphen), so
 * the same device reads the same name whichever decoder heard it first (a sound file and its I/Q did not). Twin of
 * capture.ts.
 */
fun uniqueLabels(labels: Collection<String>): List<String> {
    val at = LinkedHashMap<String, String>()
    for (l in labels) { val k = labelKey(l); val had = at[k]; if (had == null || l < had) at[k] = l }
    return at.values.toList()
}

/**
 * The capture as a baseband processor: offset-128 samples in from the radio, [onBurst] with each burst kept.
 *
 * With no [worker] everything runs on the thread that feeds it (an import's own thread, a test), exactly as always.
 * With one (live, on the radio's DSP thread), the DSP thread keeps only the channels: finding, tuning, the decoders
 * that read pulses as they come, and the channel's bookkeeping. When a channel lets go, its arrays are handed to
 * [worker] as they are (the slot starts fresh ones), and everything else runs there in order: Z-Wave over the whole
 * burst, the measurements, the copies to size, holding and releasing (the splatter, image and mirror checks) and
 * [onBurst]. Each release is handed over with the sample time it was asked at, so the bursts and their order are the
 * same either way (test). A burst up to a second long cost the DSP thread tens of milliseconds at its end on a phone,
 * past the eight buffers SdrEngine queues, so the radio's buffers were dropped right after every key press.
 */
class AnalyzerCapture(private val worker: java.util.concurrent.Executor? = null, private val onBurst: (Burst) -> Unit) : IqProcessor {
    private class Slot {
        var env = ShortArray(0); var fm = ShortArray(0); var iq = ByteArray(0); var n = 0; var t = 0.0; var hz = 0.0; var rate = 0.0
        val pd = PulseDetect(250_000.0)
        lateinit var keys: KeyDecoders
        var found = Found()
    }
    /**
     * What the decoders said of one burst, each label with when it was said (a count kept on the feeding thread), so
     * labels the worker adds later still read in the order they were heard. [keys] is written on the feeding thread
     * (the key decoders, a file's exact pulses), [rtl] by whoever runs rtl_433 (the worker, when there is one).
     */
    private class Found { val keys = ArrayList<Pair<Int, String>>(); val rtl = ArrayList<Pair<Int, String>>() }
    private var said = 0
    private class Held(val b: Burst, val end: Double, val spread: Double)
    private class Recent(val t0: Double, val t1: Double, val hz: Double, val snr: Double, val spread: Double)

    private val channels: BurstChannels
    private val slots = ArrayList<Slot>()
    private val radio = R433()
    private var rate = 0
    private var cur = 0
    /** Samples before the first one seen, for an import that starts part way in. */
    var offsetS = 0.0
    /** Stop keeping new bursts (the decoders and the finder carry on). */
    @Volatile var paused = false
    var src: String? = null
    /**
     * For a file of known pulse widths (a `.sub`): what the decoders made of the pulses heard between two times, in
     * seconds. Set, it stands in for reading the channels, so an import does not depend on the slicer.
     */
    var exact: ((Double, Double) -> List<String>)? = null
    /** Ended bursts not yet passed on, and the last few passed on, for the splatter check. */
    private val held = ArrayList<Held>()
    private val recent = ArrayList<Recent>()
    /** When the last bursts started and how strong they were, kept or not, for telling an overload image. */
    private val onsets = ArrayList<Pair<Double, Double>>()

    init {
        channels = BurstChannels({ ch, env, fm, n, iq -> onChannel(ch, env, fm, n, iq) }, { ch -> onEnd(ch) })
        channels.keepIq = true
        for (i in 0 until MAX_CHANNELS) {
            val slot = Slot()
            slot.keys = KeyDecoders { r -> slot.found.keys.add(said++ to matchLabel(r)) }
            slots.add(slot)
        }
    }

    /** Bursts being followed right now, and how many have been since the start, for the status line. */
    fun active(): Int = channels.active()
    fun followed(): Int = channels.opened

    override fun reset(rate: Int) { this.rate = rate; channels.reset(rate) }

    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        if (rate != this.rate) reset(rate)
        channels.process(iq, len)
        val w = worker
        if (w == null) release(false, now())
        else if (waiting.get() > 0) { val t = now(); w.execute { release(false, t) } }
    }

    /** Let every open channel go and pass on everything held: the end of an imported file. */
    fun finish() {
        channels.reset(rate)
        val w = worker
        if (w == null) release(true, now()) else { val t = now(); w.execute { release(true, t) } }
    }

    /** The sample clock, seconds: where the capture is in the recording (or since the radio started). */
    private fun now(): Double = offsetS + channels.samples.toDouble() / rate

    /** Ended channels handed to the worker and not yet released, so a quiet band hands it nothing. */
    private val waiting = AtomicInteger(0)

    /** The seconds a burst spans, for telling which overlap. */
    private fun span(b: Burst): Pair<Double, Double> = b.t to b.t + b.n / b.rate

    /**
     * Pass on the held bursts that have ended long enough ago, unless another burst at the same time and nearly the
     * same frequency was far stronger: then this one is that one's splatter (an FSK packet's sidebands open a
     * channel of their own beside it), not a signal.
     */
    private fun release(all: Boolean, now: Double) {
        fun beats(snr: Double, spread: Double, b: Burst, bSpread: Double) = snr > b.snr + SHADOW_DB || (snr > b.snr - SHADOW_DB && spread > bSpread)
        fun shadowed(b: Burst, bSpread: Double): Boolean {
            val (a0, a1) = span(b)
            fun over(t0: Double, t1: Double, hz: Double) = t0 < a1 && t1 > a0 && abs(hz - b.hz) < SHADOW_HZ
            return held.any { h -> h.b !== b && span(h.b).let { (t0, t1) -> over(t0, t1, h.b.hz) } && beats(h.b.snr, h.spread, b, bSpread) } ||
                recent.any { r -> over(r.t0, r.t1, r.hz) && beats(r.snr, r.spread, b, bSpread) }
        }
        // A strong signal close to an overloaded radio (a key held at the antenna, gain up) shows up again a few
        // hundred kHz away as weaker copies that start at the same instant. A burst starting within a few ms of one at
        // least 10 dB stronger is such a copy, unless a decoder found something in it. So is the receiver's mirror
        // image of a burst (see MIRROR_HZ).
        fun image(b: Burst): Boolean {
            if (b.matches.isNotEmpty()) return false
            fun near(t: Double, snr: Double) = abs(t - b.t) < IMAGE_ONSET_S && snr >= b.snr + IMAGE_DB
            val (a0, a1) = span(b)
            fun mirror(t0: Double, t1: Double, hz: Double, snr: Double) = t0 < a1 && t1 > a0 && abs(hz + b.hz) < MIRROR_HZ && snr >= b.snr + MIRROR_DB
            return held.any { h -> h.b !== b && (near(h.b.t, h.b.snr) || span(h.b).let { (t0, t1) -> mirror(t0, t1, h.b.hz, h.b.snr) }) } ||
                onsets.any { near(it.first, it.second) } || recent.any { r -> mirror(r.t0, r.t1, r.hz, r.snr) }
        }
        var i = 0
        while (i < held.size) {
            val h = held[i]
            if (!all && now - h.end < HOLD_S) { i++; continue }
            val copy = image(h.b)
            onsets.add(h.b.t to h.b.snr)
            if (onsets.size > 32) onsets.removeAt(0)
            if (!copy && !shadowed(h.b, h.spread)) {
                val (t0, t1) = span(h.b)
                recent.add(Recent(t0, t1, h.b.hz, h.b.snr, h.spread))
                if (recent.size > 16) recent.removeAt(0)
                onBurst(h.b)
            }
            held.removeAt(i)
            if (worker != null) waiting.decrementAndGet()
        }
    }

    /**
     * A completed rtl_433 burst of the channel being read. Without a worker it is decoded right here, so the burst's
     * matches are complete when the channel closes. With one, the pulses are copied and every rtl_433 decoder runs on
     * the worker, ahead of the burst's end there (it runs in order), so the matches are just as complete.
     */
    private val sink: BurstFn = { fsk, pulses ->
        val f = slots[cur].found; val at = said++
        val w = worker
        if (w == null) decodeInto(f, at, fsk, pulses)
        else {
            val p = PulseData(pulses.pulse.size, pulses.sampleRate, pulses.fsk)
            System.arraycopy(pulses.pulse, 0, p.pulse, 0, pulses.pulse.size); System.arraycopy(pulses.gap, 0, p.gap, 0, pulses.gap.size)
            p.numPulses = pulses.numPulses
            w.execute { decodeInto(f, at, fsk, p) }
        }
    }

    private fun decodeInto(f: Found, at: Int, fsk: Boolean, pulses: PulseData) {
        for (r in radio.run(fsk, pulses)) if (!r.dev.disabled) f.rtl.add(at to deviceLabel(r))
    }

    private fun onChannel(ch: BurstChannel, env: ShortArray, fm: ShortArray, n: Int, iq: ByteArray?) {
        val s = slots[ch.slot]
        cur = ch.slot
        if (ch.fresh) {
            s.n = 0; s.hz = ch.hz; s.rate = ch.rate; s.found = Found()
            s.t = offsetS + channels.startOf(ch.slot).toDouble() / rate
            s.pd.setSampleRate(ch.rate); s.pd.reset(); s.keys.slicer.reset(ch.rate); s.keys.slicer.flush(); s.keys.reset()
        }
        if (exact == null) {
            s.pd.process(env, fm, n, sink)
            s.keys.slicer.process(env, fm, n)
        }
        val cap = Math.round(ch.rate * MAX_BURST_S).toInt()
        val take = min(n, cap - s.n)
        if (take <= 0 || paused) return
        if (s.env.size < s.n + take) {
            var size = max(4096, s.env.size); while (size < s.n + take) size *= 2
            s.env = s.env.copyOf(size)
            s.fm = s.fm.copyOf(size)
            s.iq = s.iq.copyOf(size * 2)
        }
        System.arraycopy(env, 0, s.env, s.n, take)
        System.arraycopy(fm, 0, s.fm, s.n, take)
        if (iq != null) System.arraycopy(iq, 0, s.iq, s.n * 2, take * 2)
        s.n += take
    }

    private fun onEnd(ch: BurstChannel) {
        val s = slots[ch.slot]
        cur = ch.slot
        s.pd.flush(sink)
        s.keys.slicer.flush()
        exact?.let { for (m in it(s.t, now())) s.found.keys.add(said++ to m) }
        if (paused || s.n < 16) return
        val end = EndOf(s.env, s.fm, s.iq, s.n, s.t, s.hz, s.rate, s.found, ArrayList(s.found.keys), now(), System.currentTimeMillis())
        val w = worker
        if (w == null) { measure(end, copy = true); return }
        // the arrays go to the worker as they are; the slot starts fresh ones for its next burst
        s.env = ShortArray(0); s.fm = ShortArray(0); s.iq = ByteArray(0)
        waiting.incrementAndGet()
        w.execute { if (!measure(end, copy = false)) waiting.decrementAndGet() }
    }

    /** One ended channel: its samples (the first [n] count), where and when it was, and what the decoders said of it so far. */
    private class EndOf(val env: ShortArray, val fm: ShortArray, val iq: ByteArray, val n: Int, val t: Double, val hz: Double, val rate: Double,
                        val found: Found, val keys: List<Pair<Int, String>>, val end: Double, val wall: Long)

    /**
     * Z-Wave over the whole burst, then how long, how strong and how far apart its tones are; a burst long enough is
     * held (see release). Inline the slot's arrays are copied to size (the slot keeps them); handed over, they are
     * this burst's own and are trimmed to size here. Returns whether it was held.
     */
    private fun measure(e: EndOf, copy: Boolean): Boolean {
        val n = e.n
        // the labels in the order they were heard (rtl_433's, run on the worker, are all in by now: it runs in order)
        val matches = LinkedHashSet<String>()
        for (l in (e.keys + e.found.rtl).sortedBy { it.first }) matches.add(l.second)
        for (f in zwMatches(e.iq, n, e.rate)) matches.add("Z-Wave: ${f.home} ${f.src}→${f.dst} ${zwDescribe(f).text}")
        if (ssnDemod(e.iq, n, e.rate).isNotEmpty()) matches.add(SSN_LABEL)
        val noise = noiseOf(e.env, n, e.rate)
        val on = carrierOf(e.env, n, noise)
        var a = 0; var b = n; var peak = 0
        while (a < n && !on[a]) a++
        while (b > a && !on[b - 1]) b--
        val fmOn = DoubleBuf(b - a)
        for (i in a until b) { if (e.env[i] > peak) peak = e.env[i].toInt(); if (on[i]) fmOn.add(e.fm[i].toDouble()) }
        val tones = twoMeans(fmOn.a, fmOn.size)
        val ms = (b - a) / e.rate * 1000
        if (ms < MIN_BURST_MS) return false
        fun <T> sized(x: T, size: Int, len: Int, cp: (T, Int) -> T): T = if (copy || size != len) cp(x, len) else x
        held.add(Held(Burst(
            nextId.getAndIncrement(), e.t, e.wall, e.hz, e.rate, n,
            sized(e.env, e.env.size, n) { x, l -> x.copyOf(l) }, sized(e.fm, e.fm.size, n) { x, l -> x.copyOf(l) },
            sized(e.iq, e.iq.size, n * 2) { x, l -> x.copyOf(l) }, ms,
            dbfsOf(peak), 20 * log10(max(1, peak) / noise),
            uniqueLabels(matches), src,
        ), e.end, tones.b - tones.a))
        return true
    }
}

/** A quiet this long (us) parts two bursts of a file, as the finder would part them (it lets go after 60 ms). */
private const val EXACT_SPLIT_US = 50_000

/** One burst of a file of known pulse widths: when it sits in the samples made of the file, and what was read. */
class ExactSeg(val t0: Double, val t1: Double, val matches: List<String>)

/**
 * Every Devices decoder (car keys, remotes and sensors, rtl_433) run on a `.sub` file's own pulse widths, burst by
 * burst, with when each burst sits in the samples `synthesize` makes of the file (its 0.1 s lead, each pulse capped
 * at 0.2 s, as there).
 */
fun exactMatches(pulses: List<Int>, fsk: Boolean): List<ExactSeg> {
    val out = ArrayList<ExactSeg>()
    var cur = LinkedHashSet<String>()
    val keys = KeyDecoders { r -> cur.add(matchLabel(r)) }
    val radio = R433()
    var t = 0.1; var start = -1.0
    val seg = ArrayList<Int>()
    fun end(t1: Double) {
        if (seg.isEmpty()) return
        cur = LinkedHashSet()
        keys.reset(); keys.feedPulses(seg, fsk)
        exactBursts(seg, fsk) { k, p -> for (r in radio.run(k, p)) if (!r.dev.disabled) cur.add(deviceLabel(r)) }
        out.add(ExactSeg(start, t1, uniqueLabels(cur)))
        seg.clear(); start = -1.0
    }
    for (p in pulses) {
        val d = min(abs(p), 200_000)
        if (p < 0 && d >= EXACT_SPLIT_US) { end(t); t += d / 1e6; continue }
        if (start < 0) start = t
        seg.add(p)
        t += d / 1e6
    }
    end(t)
    return out
}

/** The once-a-second status line: bursts followed now and since the start, bursts captured, and the span watched. */
data class AnalyzerStats(val channels: Int = 0, val followed: Int = 0, val captured: Int = 0, val span: Int = 0)

/**
 * The capture as the radio's processor: each burst goes to [onBurst], and once a second a status line to [onStats].
 * With a [worker], the work a burst's end takes runs there and [onBurst] is called there (see AnalyzerCapture);
 * without one, on the DSP thread.
 */
class AnalyzerProcessor(onBurst: (Burst) -> Unit, private val onStats: (AnalyzerStats) -> Unit, worker: java.util.concurrent.Executor? = null) : IqProcessor {
    private var lastStats = 0L
    @Volatile private var captured = 0
    val capture = AnalyzerCapture(worker) { b -> captured++; onBurst(b) }
    override fun reset(rate: Int) { capture.reset(rate) }
    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        capture.onIq(iq, len, rate)
        val now = System.currentTimeMillis()
        if (now - lastStats >= 1000) {
            lastStats = now
            onStats(AnalyzerStats(capture.active(), capture.followed(), captured, rate))
        }
    }
}

/**
 * Run a whole recording through a fresh capture: an imported .cu8 / .cs8 (or a Flipper .sub turned back into
 * samples), as signed bytes. The file is read in the same blocks a radio delivers, then a moment of silence lets the
 * last burst go. Its start is read first on its own behind quiet, for a burst the finder's warm-up would miss (see
 * StartPass). The capture takes the radio's offset-128 bytes, so each block is shifted on the way in.
 */
fun captureFile(iq: ByteArray, rate: Int, src: String, exact: SubFile? = null, onBurst: (Burst) -> Unit): Int {
    var count = 0
    var exactFn: ((Double, Double) -> List<String>)? = null
    if (exact != null) {
        val segs = exactMatches(exact.pulses, exact.fsk)
        exactFn = { t0, t1 -> segs.filter { it.t0 < t1 && it.t1 > t0 }.flatMap { it.matches } }
    }
    val block = 262144
    // the start first, behind quiet, for a burst in the finder's warm-up (see StartPass)
    val headLen = 2 * min(iq.size shr 1, startSpan(rate.toDouble()))
    val sp = StartPass(rate, src, exactFn, 0.0, iq, headLen)
    var h = 0
    while (h < headLen) { sp.feed(iq, h, min(headLen, h + block)); h += block }
    sp.end()
    val cap = AnalyzerCapture { b -> if (sp.pass(b)) { count++; onBurst(b) } }
    cap.src = src
    cap.exact = exactFn
    cap.reset(rate)
    val fd = Feeder(cap, rate)
    var p = 0
    while (p < iq.size) { fd.feed(iq, p, min(iq.size, p + block)); p += block }
    // a fifth of a second of quiet so every channel closes on its own (the finder lets go after 60 ms)
    val quiet = quietIq(Math.round(rate * 0.2).toInt())
    fd.feed(quiet, 0, quiet.size)
    cap.finish()
    for (b in sp.rest()) { count++; onBurst(b) }
    return count
}

/** Signed bytes into a capture that takes the radio's offset-128 bytes, a block at a time. */
private class Feeder(private val cap: AnalyzerCapture, private val rate: Int) {
    private var buf = ByteArray(0)
    fun feed(from: ByteArray, start: Int, end: Int) {
        val len = end - start
        if (buf.size < len) buf = ByteArray(len)
        for (i in 0 until len) buf[i] = (from[start + i] + 128).toByte()
        cap.onIq(buf, len, rate)
    }
}

/** `samples` of the seeded quiet an import ends with (values -2..2, the same every time), times [gain], as signed bytes. */
fun quietIq(samples: Int, gain: Double = 1.0): ByteArray {
    val quiet = ByteArray(samples * 2)
    var seed = 1L
    for (i in quiet.indices) {
        seed = lcg(seed)
        val v = Math.round((((seed ushr 16) % 5).toInt() - 2) * gain)
        quiet[i] = (if (v > 127) 127 else if (v < -128) -128 else v.toInt()).toByte()
    }
    return quiet
}

/** How much of an import's start the start pass reads: the finder's warm-up, then room for the longest burst kept. */
private fun startSpan(rate: Double): Int = BurstChannels.warmupSamples(Math.round(rate).toInt()) + Math.round(rate * (MAX_BURST_S + 0.1)).toInt()

/**
 * The start of an imported recording read first on its own, behind quiet. The burst finder spends its first 33
 * decisions learning the noise floor and opens nothing meanwhile (34 ms at 250 kHz, 0.21 s at 20 Msps), so a burst in
 * that stretch was missed or cut: an exported burst starts only 12 ms in. Here a fresh capture first reads the seeded
 * quiet, scaled to the noise in the recording's first 5 ms, for the warm-up and about 50 ms more (a whole number of
 * the finder's decisions, so it decides on the same samples as the ordinary read), then the recording's start. Its
 * bursts that begin within the warm-up are candidates. The ordinary read then runs as before, and each burst it
 * passes on that overlaps a candidate (in time, and within SHADOW_HZ):
 *  - starts within one decision of it: the same burst, found by both. The ordinary read's is kept and the
 *    candidate dropped, so a recording whose bursts the ordinary read found whole reads exactly as before;
 *  - starts later: the ordinary read caught only its end. It is dropped and the candidate kept.
 * Candidates left over (the ordinary read missed them) are passed on at the end. [head] holds the recording's signed
 * bytes from its start; its first [headLen] bytes are measured. Twin of capture.ts StartPass.
 */
private class StartPass(private val rate: Int, src: String, exact: ((Double, Double) -> List<String>)?, private val startS: Double, head: ByteArray, headLen: Int = head.size) {
    private val got = ArrayList<Burst>()
    private val cap = AnalyzerCapture { b -> got.add(b) }
    private val fd = Feeder(cap, rate)
    private val warmS: Double
    private val stepS: Double
    private var cands = ArrayList<Burst>()

    init {
        cap.src = src; cap.exact = exact
        cap.reset(rate)
        val warm = BurstChannels.warmupSamples(rate).toDouble(); val step = warm / 33
        val lead = warm + ceil(rate * 0.05 / step) * step
        warmS = warm / rate; stepS = step / rate
        // the recording's noise: the 20th percentile of |I + jQ| over its first 5 ms (so a burst keyed up to 80% of
        // that time does not count), as a standard deviation per component (that percentile is 0.668 of it for
        // noise); the seeded quiet's is the square root of 2
        val m = min(headLen shr 1, max(16, Math.round(rate * 0.005).toInt()))
        val mag = DoubleArray(m) { hypot(head[2 * it].toDouble(), head[2 * it + 1].toDouble()) }; mag.sort()
        val gain = if (m > 0) max(1.0, mag[Math.floor(m * 0.2).toInt()] / 0.668 / sqrt(2.0)) else 1.0
        cap.offsetS = startS - lead / rate
        val q = quietIq(Math.round(lead).toInt(), gain)
        fd.feed(q, 0, q.size)
    }

    fun feed(iq: ByteArray, start: Int, end: Int) {
        var q = start
        while (q < end) { fd.feed(iq, q, min(end, q + 2 * 131072)); q += 2 * 131072 }
    }

    /** The start read: the candidates are its bursts that begin within the warm-up. */
    fun end() {
        val q = quietIq(Math.round(rate * 0.2).toInt())
        fd.feed(q, 0, q.size)
        cap.finish()
        cands = ArrayList(got.filter { it.t < startS + warmS })
    }

    /** Whether a burst of the ordinary read is passed on (see above). */
    fun pass(b: Burst): Boolean {
        val a0 = b.t; val a1 = b.t + b.n / b.rate
        val c = cands.firstOrNull { x -> x.t < a1 && x.t + x.n / x.rate > a0 && abs(x.hz - b.hz) < SHADOW_HZ } ?: return true
        if (b.t - c.t <= stepS + 1e-9) { cands.remove(c); return true }
        return false
    }

    /** The candidates the ordinary read did not find whole. */
    fun rest(): List<Burst> = cands
}

/** What the person keeps: bursts outside these are dropped as they arrive (counted, not shown). */
data class CaptureFilter(
    /** Absolute frequency range, Hz (0 = no limit). */
    val loHz: Double = 0.0, val hiHz: Double = 0.0,
    val minSnr: Double = 0.0,
    val minMs: Double = 0.0, val maxMs: Double = 0.0,
    /** Skip bursts a Devices decoder already claims. */
    val unknownOnly: Boolean = false,
    /** Keep only bursts that carry data (see [hasData]): on by default, so spurs and blips don't flood the list. */
    val dataOnly: Boolean = false,
    /** Channels the person hid (HIDE on a card), absolute Hz: bursts within [HIDE_HZ] of one are dropped as they arrive. */
    val hidden: List<Double> = emptyList(),
)
val NO_FILTER = CaptureFilter()
val DEFAULT_FILTER = CaptureFilter(dataOnly = true)

/**
 * Whether a burst looks like a transmission rather than a spur, a blip, or the ripple on a steady signal. A Devices
 * decoder claiming it settles it. Otherwise it must:
 *  - start from quiet: its level while keyed at least 6 dB over its look-back (a carrier that was already on, with
 *    a ripple or sidebands riding on it, is not keyed up from nothing; every decoded burst on record clears 8 dB);
 *  - end: not run to the capture's length limit (a carrier that never stops);
 *  - last 2 ms or more and read as 16 or more bits at 100 kbit/s or less, those bits spanning a quarter of it;
 *  - carry data: at least one frame that is not one short pattern over and over (a ripple sliced into bits reads as
 *    1010… or all ones);
 *  - be keyed in whole symbols: 70% of its pulses within a quarter of a whole number of symbols (every decoded burst
 *    on record does; flicker on a steady signal does not).
 * The samples (env, n, rate) are optional: without them only the reading itself is judged. Twin of the web app's
 * hasData().
 */
fun hasData(frames: List<Frame>, baud: Double, ms: Double, matches: List<String>,
            runs: List<Run>? = null, symUs: Double = 0.0, from: Int = 0, to: Int = 0,
            env: ShortArray? = null, n: Int = 0, rate: Double = 0.0): Boolean {
    if (matches.isNotEmpty()) return true
    val bits = frames.sumOf { it.bits.length }
    if (!(ms >= 2 && bits >= 16 && baud > 0 && baud <= 100_000)) return false
    // the bits must fill a fair share of the burst: noise reads as a few stray bits spread over 50 ms, while real
    // frames (repeats and the gaps between them included) cover 40% of it or more
    if (bits / baud * 1000 < 0.25 * ms) return false
    if (frames.none { it.bits.length >= 16 && informative(it.bits) }) return false
    if (env != null && n > 0 && rate > 0) {
        if (n / rate >= MAX_BURST_S * 0.95) return false
        if (runs != null && symUs > 0 && fitShare(runs, symUs * rate / 1e6) < 0.7) return false
        if (!fromQuiet(env, n, rate, from, if (to > from) to else n)) return false
    }
    return true
}

/** [hasData] for a burst and its reading. */
fun hasData(a: Analysis, b: Burst): Boolean = hasData(a.frames, a.baud, b.ms, b.matches, a.runs, a.symUs, a.from, a.to, b.env, b.n, b.rate)

/** The share of a burst's pulses (gaps of more than 8 symbols aside) within a quarter of a whole number of symbols [u]. */
fun fitShare(runs: List<Run>, u: Double): Double {
    if (!(u > 0)) return 0.0
    var ok = 0; var all = 0
    for (r in runs) {
        val k = r.n / u
        if (k > 8.5) continue
        all++
        val w = max(1.0, Math.round(k).toDouble())
        if (abs(k - w) <= 0.25 * w) ok++
    }
    return if (all > 0) ok.toDouble() / all else 0.0
}

/**
 * Whether the burst's keyed level is 6 dB over its look-back: the median of its samples where the carrier is up (see
 * carrierOf) in [from, to). (The 75th percentile of all of them, as before, is the noise for a burst keyed less than
 * a quarter of the time, such as an Acurite's 15%.)
 */
fun fromQuiet(env: ShortArray, n: Int, rate: Double, from: Int, to: Int): Boolean {
    val quiet = noiseOf(env, n, rate)
    val on = carrierOf(env, n, quiet)
    val a = max(0, from); val b = min(n, max(from + 1, to))
    val v = DoubleBuf(max(1, b - a))
    for (i in a until b) if (on[i]) v.add(env[i].toDouble())
    if (v.size == 0) return false
    val s = v.toArray(); s.sort()
    return s[s.size shr 1] >= quiet * 2 // 6 dB, in amplitude
}

/** Whether a burst heard with the radio at `center` gets through. A file with no known center skips the frequency test. */
fun passes(f: CaptureFilter, hz: Double, snr: Double, ms: Double, matches: List<String>, center: Long): Boolean {
    val abs = center + hz
    if (center != 0L && f.loHz != 0.0 && abs < f.loHz) return false
    if (center != 0L && f.hiHz != 0.0 && abs > f.hiHz) return false
    if (f.minSnr != 0.0 && snr < f.minSnr) return false
    if (f.minMs != 0.0 && ms < f.minMs) return false
    if (f.maxMs != 0.0 && ms > f.maxMs) return false
    if (f.unknownOnly && matches.isNotEmpty()) return false
    if (center != 0L && hiddenAt(f, abs)) return false
    return true
}
fun passes(f: CaptureFilter, b: Burst, center: Long): Boolean = passes(f, b.hz, b.snr, b.ms, b.matches, center)

/** How close to a hidden channel a burst is hidden with it: 10 kHz either side. */
const val HIDE_HZ = 10_000.0

/** Whether the absolute frequency [hz] is on a channel the person hid. Twin of capture.ts hiddenAt. */
fun hiddenAt(f: CaptureFilter, hz: Double): Boolean = f.hidden.any { kotlin.math.abs(it - hz) <= HIDE_HZ }

/**
 * The filter with the channel at [hz] hidden: rounded to the kHz, kept in order, and unchanged when that channel is
 * already hidden. Twin of capture.ts hideChannel.
 */
fun hideChannel(f: CaptureFilter, hz: Double): CaptureFilter {
    if (hz <= 0 || hiddenAt(f, hz)) return f
    return f.copy(hidden = (f.hidden + Math.round(hz / 1000.0) * 1000.0).sorted())
}

/** The filter with the hidden channel [hz] shown again. Twin of capture.ts showChannel. */
fun showChannel(f: CaptureFilter, hz: Double): CaptureFilter = f.copy(hidden = f.hidden.filter { it != hz })

/** A channel as HIDE and the FILTER chips name it: "434.400". */
fun channelText(hz: Double): String = String.format(java.util.Locale.US, "%.3f", hz / 1e6)

/**
 * A recording too big to hold, run through a fresh capture a window at a time: the same blocks a radio delivers
 * (131072 samples, counted from `from`), so a file reads exactly as [captureFile] would read it whole, then the same
 * fifth of a second of quiet, with the same start pass first (see StartPass). `read` hands out signed bytes for
 * samples [start, start + count). Burst times count from the start of the file. `progress` is called with the
 * samples done; `stop` ends it early.
 */
fun captureSource(read: (Long, Int) -> ByteArray, nSamples: Long, rate: Double, src: String, onBurst: (Burst) -> Unit,
                  from: Long = 0, to: Long = nSamples, progress: ((Long) -> Unit)? = null, stop: (() -> Boolean)? = null): Int {
    var count = 0
    val a = max(0L, from); val e = min(nSamples, to)
    val r = Math.round(rate).toInt()
    // the start first, behind quiet, for a burst in the finder's warm-up (see StartPass)
    val head = read(a, max(0L, min(e, a + startSpan(rate)) - a).toInt())
    val sp = StartPass(r, src, null, a / rate, head)
    sp.feed(head, 0, head.size)
    sp.end()
    val cap = AnalyzerCapture { b -> if (sp.pass(b)) { count++; onBurst(b) } }
    cap.src = src
    cap.offsetS = a / rate
    cap.reset(r)
    val block = 131072; val big = block * 16
    val fd = Feeder(cap, r)
    var p = a
    while (p < e) {
        if (stop?.invoke() == true) break
        val iq = read(p, min(big.toLong(), e - p).toInt())
        var q = 0
        while (q < iq.size) { fd.feed(iq, q, min(iq.size, q + 2 * block)); q += 2 * block }
        progress?.invoke(min(e, p + big) - a)
        p += big
    }
    val quiet = quietIq(Math.round(r * 0.2).toInt())
    fd.feed(quiet, 0, quiet.size)
    cap.finish()
    for (b in sp.rest()) { count++; onBurst(b) }
    return count
}

/** The look-back put before a region analyzed by hand, so the reader has noise to measure the floor on (seconds). */
const val REGION_LEAD_S = 0.015

/**
 * A region of a recording made into one burst, as if a channel had been tuned to it: `iq` (signed bytes at the file's
 * `rate`, starting [REGION_LEAD_S] or less before the region) is turned down by `hz` and narrowed to about 250 kHz
 * exactly as the capture's channels are (see Baseband), measured as the capture measures a burst, and offered to every
 * Devices decoder as a capture channel offers it (rtl_433, car keys, remotes and sensors, Z-Wave). `t` is when
 * `iq` starts in the file, seconds.
 */
fun burstOf(iq: ByteArray, rate: Double, hz: Double, t: Double, src: String): Burst {
    val n0 = iq.size shr 1
    val mixed = ByteArray(n0 * 2)
    val step = -2 * PI * hz / rate
    for (k in 0 until n0) {
        val c = cos(step * k); val s = sin(step * k); val i = iq[2 * k].toDouble(); val q = iq[2 * k + 1].toDouble()
        val yi = Math.round(i * c - q * s); val yq = Math.round(i * s + q * c)
        // offset-128, the form Baseband reads
        mixed[2 * k] = ((if (yi > 127) 127 else if (yi < -128) -128 else yi.toInt()) + 128).toByte()
        mixed[2 * k + 1] = ((if (yq > 127) 127 else if (yq < -128) -128 else yq.toInt()) + 128).toByte()
    }
    val bb = Baseband()
    bb.keepIq = true
    bb.decim = max(1L, Math.round(rate / 250_000)).toInt()
    val n = bb.process(mixed, mixed.size)
    val crate = rate / bb.decim
    val env = bb.env.copyOf(n); val fm = bb.fm.copyOf(n); val ciq = bb.iq.copyOf(2 * n)
    val noise = noiseOf(env, n, crate); val on = carrierOf(env, n, noise)
    var a = 0; var b = n; var peak = 0
    while (a < n && !on[a]) a++
    while (b > a && !on[b - 1]) b--
    for (i in 0 until n) if (env[i] > peak) peak = env[i].toInt()
    // every Devices decoder, as a capture channel runs them: the pulse detector into rtl_433's decoders, the key
    // slicer into the car key, remote and sensor decoders, then Z-Wave on the samples
    val found = LinkedHashSet<String>()
    val pd = PulseDetect(crate); val keys = KeyDecoders { r -> found.add(matchLabel(r)) }; val radio = R433()
    val sink: BurstFn = { kind, pulses -> for (r in radio.run(kind, pulses)) if (!r.dev.disabled) found.add(deviceLabel(r)) }
    pd.setSampleRate(crate); pd.reset(); keys.slicer.reset(crate); keys.slicer.flush(); keys.reset()
    pd.process(env, fm, n, sink); keys.slicer.process(env, fm, n)
    pd.flush(sink); keys.slicer.flush()
    for (f in zwMatches(ciq, n, crate)) found.add("Z-Wave: ${f.home} ${f.src}→${f.dst} ${zwDescribe(f).text}")
    if (ssnDemod(ciq, n, crate).isNotEmpty()) found.add(SSN_LABEL)
    return Burst(nextId.getAndIncrement(), t, System.currentTimeMillis(), hz, crate, n, env, fm, ciq, (b - a) / crate * 1000,
        dbfsOf(peak), 20 * log10(max(1, peak) / noise), uniqueLabels(found), src)
}

/** The same burst moved by `dh` Hz: a sound's or a narrow file's bursts are moved back to its own frequencies. */
fun Burst.movedBy(dh: Double): Burst = if (dh == 0.0) this else Burst(id, t, wall, hz + dh, rate, n, env, fm, iq, ms, dbfs, snr, matches, src)
