package com.rocketgod.mayhem.core.military

import com.rocketgod.mayhem.core.airband.airSpanHalf
import com.rocketgod.mayhem.core.cb.CbBand
import com.rocketgod.mayhem.core.cb.CbEngine
import com.rocketgod.mayhem.core.cb.CbMode
import com.rocketgod.mayhem.core.hamplus.PlanInfo
import com.rocketgod.mayhem.core.hamplus.chanKey
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/*
 * HFGCS voice: the US Air Force High Frequency Global Communications System, heard worldwide on upper sideband. Its
 * published voice frequencies (dial, kHz): 4724, 6739, 8992, 11175, 13200 and 15016, with 6712 listed by monitors as
 * well. 8992 and 11175 are on day and night; the lower ones carry more at night and the higher ones by day.
 *
 * The receiver is CB's ([CbEngine]): every picked frequency inside the span at once, each opening on a voice against
 * its own noise floor and closing when it goes, demodulated as USB, and every transmission kept in the time machine to
 * play back. A radio whose span cannot hold every picked frequency watches the set that fits best: the most of them,
 * and among equals the ones heard round the clock first. Twin of web dsp/military/hfgcs.ts.
 */

/** HFGCS USB voice frequencies (Hz, the dial), lowest first. */
val HFGCS_FREQS: List<Long> = listOf(4_724_000, 6_712_000, 6_739_000, 8_992_000, 11_175_000, 13_200_000, 15_016_000)
/** Which to watch first when a span cannot hold them all: the two on day and night, then the rest by use. */
val HFGCS_PREF: List<Long> = listOf(8_992_000, 11_175_000, 6_739_000, 13_200_000, 4_724_000, 15_016_000, 6_712_000)
/** The top of HF: the HF windows of the Military app stay below this (Hz). */
const val HF_TOP_HZ = 30_000_000L
/** The voice of a USB channel sits from 300 Hz to 3 kHz above its dial: the receiver's DC keeps this far off it (Hz). */
const val HF_DC_HZ = 8_000L

/** 8992, or 8312.4 off the kHz. */
fun khz(hz: Long): String = if (hz % 1_000 != 0L) String.format(java.util.Locale.US, "%.1f", hz / 1e3) else (hz / 1_000).toString()

data class HfFit(val rate: Int, val centerHz: Long, val covered: List<Long>, val missing: List<Long>)
/**
 * The span for the picked frequencies: the smallest rate whose span holds them all, else the largest placed on the set
 * that fits best (the most, then the most preferred). The center sits between them, off every channel's voice.
 */
fun hfgcsFit(picked: List<Long>, rates: List<Int>): HfFit {
    val list = picked.distinct().sorted(); val rs = rates.sorted()
    if (list.isEmpty() || rs.isEmpty()) return HfFit(rs.lastOrNull() ?: 0, 0, emptyList(), list)
    fun rank(hz: Long): Int { val i = HFGCS_PREF.indexOf(hz); return if (i < 0) 99 else i }
    // a channel needs its voice (up to 3 kHz above the dial) inside the span, and room for the center to move
    val pad = 4_000 + 20_000
    var bestRate = 0; var bestSet: List<Long>? = null
    for (rate in rs) {
        val w = 2 * (airSpanHalf(rate) - pad)
        if (w < 0) continue
        var top: List<Long> = emptyList()
        for (i in list.indices) {
            val set = list.filter { it >= list[i] && it - list[i] <= w }
            val better = set.size > top.size || (set.size == top.size && set.minOf { rank(it) } < (top.minOfOrNull { rank(it) } ?: Int.MAX_VALUE))
            if (better) top = set
        }
        if (bestSet == null || top.size > bestSet.size) { bestRate = rate; bestSet = top }
        if (top.size == list.size) break
    }
    val covered = bestSet ?: return HfFit(rs.last(), list[0], emptyList(), list)
    val mid = (covered.first() + covered.last() + 3_000) / 2.0; val half = airSpanHalf(bestRate) - 4_000
    var centerHz = Math.round(mid)
    for (d in doubleArrayOf(0.0, 10_000.0, -10_000.0, 20_000.0, -20_000.0)) {
        val c = Math.round(mid + d)
        if (covered.all { abs(it + 1_650 - c) >= HF_DC_HZ && it - c >= -half && it + 3_000 - c <= half }) { centerHz = c; break }
    }
    return HfFit(bestRate, centerHz, covered, list.filter { it !in covered })
}
/** The picked frequencies a span holds (their voice inside it, off its DC). */
fun hfInSpan(list: List<Long>, centerHz: Long, rate: Int): List<Long> {
    val half = airSpanHalf(rate) - 4_000
    return list.filter { it - centerHz >= -half && it + 3_000 - centerHz <= half && abs(it + 1_650 - centerHz) >= HF_DC_HZ }
}

/** HFGCS 8992 */
fun hfgcsLabel(hz: Long): String = "HFGCS ${khz(hz)}"

/** HFGCS voice: the watcher on the picked frequencies in the span, USB, each transmission kept. */
class HfgcsEngine(
    clock: () -> Double = { System.currentTimeMillis().toDouble() },
    perf: () -> Double = { System.nanoTime() / 1e6 },
) : CbEngine(clock, perf, CbBand("HFGCS", emptyList(), 1_000, 4_000.0, maxHalf = 10_000_000.0, mode = CbMode.USB,
    infoOf = { PlanInfo(hfgcsLabel(it), "", emptyList()) }, rowOf = { chanKey(it) }, splatterHz = 3_000)) {
    init { centerHz = 9_870_000; setParams(params.copy(mode = com.rocketgod.mayhem.core.hamplus.HpParams.Mode.MIX)) }
    /** The frequencies watched now. */
    val list: List<Long> get() = band.channels
    /** The frequencies to watch (those outside the span are listed, not heard). */
    override fun setChannels(list: List<Long>) { super.setChannels(list.distinct().sorted()) }
    /** A short list measures its noise on idle points of the span too (every 25 kHz, clear of the channels and the DC). */
    override fun layout() {
        super.layout()
        val half = plan.spanHalf(rate) - 25_000; val step = 25_000L; val refs = ArrayList<Long>()
        val list = band.channels
        var hz = ceil((centerHz - half) / step).toLong() * step
        while (hz <= centerHz + half) { if (list.none { abs(it - hz) < 15_000 } && abs(hz - centerHz) > 15_000) refs.add(hz); hz += step }
        val keep = max(1, ceil(refs.size / 240.0).toInt())
        noiseRefs = refs.filterIndexed { i, _ -> i % keep == 0 }
    }
    /** The span came back (or moved): what was open closes, the measurements start over. */
    fun restart() { synchronized(lock) { endAll(); if (rate != 0) layout() } }
    fun label(hz: Long): String = hfgcsLabel(hz)
}

/** One HFGCS frequency row on the Military screen: its channel key, the frequency, on the air now, and how long it
 *  has been (ms since its tile opened) and when it was last heard (epoch ms, 0 never). */
data class MilHfRow(val key: String, val hz: Long, val open: Boolean, val openMs: Double, val lastMs: Double)

/**
 * The HFGCS rows, as web airRows(snap, watching, false): the receiver's channels in the span once it runs, and before
 * that (no radio yet, or the span not tuned yet) one row per frequency watched, so the list always agrees with the
 * "Watching now" line above it. On the air first (the longest open first), then in the receiver's order.
 */
fun milHfRows(chans: List<com.rocketgod.mayhem.core.cb.CbChan>?, tiles: List<com.rocketgod.mayhem.core.hamplus.HpTile>?, watching: List<Long>): List<MilHfRow> {
    val byKey = tiles.orEmpty().associateBy { it.key }
    val from = chans.orEmpty().map { c -> val t = byKey[c.key]; Triple(MilHfRow(c.key, c.hz, c.open, if (t?.live == true) t.openMs else 0.0, t?.lastMs ?: 0.0), c.inSpan, 0) }
    val rows = if (from.isNotEmpty()) from else watching.map { hz -> Triple(MilHfRow(com.rocketgod.mayhem.core.hamplus.chanKey(hz), hz, false, 0.0, 0.0), true, 0) }
    val order = rows.mapIndexed { i, r -> r.first.key to i }.toMap()
    return rows.filter { it.second }.map { it.first }.sortedWith(compareBy<MilHfRow>({ !it.open }, { if (it.open) it.openMs else 0.0 }, { order[it.key] ?: 0 }))
}
