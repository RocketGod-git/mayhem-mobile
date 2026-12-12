package com.rocketgod.mayhem.core.airband

import com.rocketgod.mayhem.core.cb.CbBand
import com.rocketgod.mayhem.core.cb.CbChan
import com.rocketgod.mayhem.core.cb.CbEngine
import com.rocketgod.mayhem.core.cb.CbMode
import com.rocketgod.mayhem.core.cb.CbSnap
import com.rocketgod.mayhem.core.hamplus.PlanInfo
import com.rocketgod.mayhem.core.hamplus.chanKey
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/** At most this many idle grid points measure the noise of a short list (an airport's few channels). */
private const val NOISE_REFS = 240

/**
 * Airband receiver: every aviation voice channel inside the span at once, each opened on its own voice against its
 * own noise floor and demodulated as AM. It is CB's receiver ([CbEngine]) on a different channel list: an airport's
 * voice channels, or every channel of the band's grid for SCAN BAND, where a channel only shows once it is heard.
 * In MIX every open channel is heard together with the newest talker a little louder; SOLO is the follow of the shared
 * watcher (one channel alone). Mutes are the watcher's too. Twin of web dsp/airband/engine.ts.
 */
class AirbandEngine(
    clock: () -> Double = { System.currentTimeMillis().toDouble() },
    perf: () -> Double = { System.nanoTime() / 1e6 },
    private val names: MutableMap<Long, String> = java.util.concurrent.ConcurrentHashMap(),
    /** The receiver's name: "Airband", or "Military air" for the Military app's own UHF receiver. */
    name: String = "Airband",
) : CbEngine(clock, perf, CbBand(name, emptyList(), AIR_STEP, AIR_HALF_HZ, maxHalf = 10_000_000.0, mode = CbMode.AM,
    infoOf = { PlanInfo(names[it] ?: "", "", emptyList()) }, rowOf = { chanKey(it) }, splatterHz = AIR_SPLATTER_HZ)) {
    /** SCAN BAND: the whole grid is watched and only channels heard are reported. */
    @Volatile var scan = false; private set

    /** The band the channels are in: civil VHF, or military UHF (225 to 400 MHz). */
    @Volatile var uhf = false; private set

    init { olderGain = AIR_OLDER_GAIN; centerHz = AIR_SCAN_NARROW }

    /** The channels to watch, with their names ("" for a plain frequency), and whether this is SCAN BAND. */
    fun setChannels(chans: List<Pair<Long, String>>, scan: Boolean, uhf: Boolean = false) {
        val list = chans.map { it.first }.distinct().sorted()
        names.clear(); for ((hz, n) in chans) if (n.isNotEmpty()) names[hz] = n
        this.uhf = uhf
        if (uhf) {
            // UHF: the 25 kHz grid, or 5 kHz when a field publishes a channel between
            val r = if (list.all { it % AIR_STEP == 0L }) AIR_STEP else MIL_TUNE_STEP
            band.raster = r; band.rasterHz = r.toDouble(); band.halfHz = AIR_HALF_HZ
        } else {
            val fine = list.any { is833(it) }
            // 8.33 kHz channels: the raster is the 8.33 kHz grid itself (25 000 / 3 Hz), so each lands on its own frequency
            band.raster = AIR_STEP; band.rasterHz = if (fine) AIR_STEP_833 else AIR_STEP.toDouble()
            band.halfHz = if (fine) AIR_HALF_833_HZ else AIR_HALF_HZ
        }
        this.scan = scan
        setChannels(list)
    }

    /** New names for the channels watched (SCAN BAND when the atlas arrives): nothing is retuned or reset. */
    fun setLabels(labels: Map<Long, String>) { names.clear(); names.putAll(labels.filterValues { it.isNotEmpty() }) }

    /** A short list measures its noise on idle grid points of the span too. */
    override fun layout() {
        super.layout()
        if (scan) { noiseRefs = emptyList(); return }
        val center = centerHz; val half = band.plan.spanHalf(rate) - AIR_STEP
        val list = band.channels
        val lo = ceil((center - half) / AIR_STEP).toLong() * AIR_STEP
        val refs = ArrayList<Long>()
        var hz = lo
        while (hz <= center + half) { if (list.none { abs(it - hz) < AIR_STEP / 2 } && abs(hz - center) > 10_000) refs.add(hz); hz += AIR_STEP }
        val step = max(1, ceil(refs.size / NOISE_REFS.toDouble()).toInt())
        noiseRefs = refs.filterIndexed { i, _ -> i % step == 0 }
    }

    /** The name a channel goes by at its airport ("" none). */
    fun nameOf(hz: Long): String = names[hz] ?: ""
    /** The label a channel goes by: "KLAX TWR 133.900", or the frequency. */
    fun label(hz: Long): String = airLabel(hz, nameOf(hz))

    /** The rows to show: every channel of an airport, and in SCAN BAND only those heard (open, on the air before, or holding a carrier). */
    fun rows(s: CbSnap): List<CbChan> {
        if (!scan) return s.chans
        val heard = s.tiles.map { it.key }.toSet()
        return s.chans.filter { it.inSpan && (it.open || it.steady || it.key in heard) }
    }
}
