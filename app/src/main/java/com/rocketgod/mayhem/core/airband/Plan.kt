package com.rocketgod.mayhem.core.airband

import com.rocketgod.mayhem.core.atlas.AtlasAir
import kotlin.math.abs
import kotlin.math.roundToLong

/*
 * Airband's channels and span: the VHF aviation voice band (118.000 to 136.975 MHz) on its 25 kHz grid, with the 8.33 kHz
 * channels between where the region uses them (Europe), and the span a radio's sample rate gives. An airport's voice
 * channels are fitted into the smallest span that holds them all (or as many as one span can), with the receiver's
 * own DC kept off every channel. Twin of web dsp/airband/plan.ts.
 */

const val AIR_LO = 118_000_000L
const val AIR_HI = 136_975_000L
const val AIR_STEP = 25_000L
/** The 8.33 kHz grid: three channels in every 25 kHz. */
const val AIR_STEP_833 = 25_000.0 / 3
/** A channel this near the receiver's center would sit on its DC: the center moves off it (Hz). */
const val AIR_DC_HZ = 8_000L
/** The default center for SCAN BAND on a narrow radio: 119.46 to 121.56 MHz at 2.4 MS/s, tower channels and 121.5. */
const val AIR_SCAN_NARROW = 120_512_500L
/** HackRF sample rates Airband picks from (Hz), smallest first; an RTL-SDR runs at 2.4 MS/s. */
val HACKRF_AIR_RATES: List<Int> = (2..20).map { it * 1_000_000 }
val RTL_AIR_RATES: List<Int> = listOf(2_400_000)
/** How far either side of a channel its bins reach: 25 kHz channels, and 8.33 kHz ones (Hz). */
const val AIR_HALF_HZ = 4_000.0
const val AIR_HALF_833_HZ = 3_000.0
/** A channel this much weaker than an open neighbor this near is its splatter (the next 25 kHz channel). */
const val AIR_SPLATTER_HZ = 25_000L
/** In MIX, the talkers who keyed up before the newest are this loud against it. */
const val AIR_OLDER_GAIN = 0.7

/** Half the span heard at a sample rate (Hz): the same share of the rate every channel watcher uses. */
fun airSpanHalf(rate: Int): Double = rate * 0.44 - 6_250

/** Whether the region uses the 8.33 kHz channels: Europe, by the device's time zone (the band plans go by it too). */
fun uses833(tz: String): Boolean = tz.startsWith("Europe/")

/** Every channel of the band: the 25 kHz grid, and with [eu] the two 8.33 kHz channels inside each 25 kHz step. */
fun airScanList(eu: Boolean): List<Long> {
    val out = ArrayList<Long>()
    var hz = AIR_LO
    while (hz <= AIR_HI) {
        out.add(hz)
        if (eu && hz < AIR_HI) { out.add(Math.round(hz + AIR_STEP_833)); out.add(Math.round(hz + 2 * AIR_STEP_833)) }
        hz += AIR_STEP
    }
    return out
}
/** Whether a channel is off the 25 kHz grid (an 8.33 kHz one). */
fun is833(hz: Long): Boolean = hz % AIR_STEP != 0L

/** The span for a set of channels: [rate], [centerHz], the channels it holds and the ones it leaves out. */
data class AirFit(val rate: Int, val centerHz: Long, val covered: List<Long>, val missing: List<Long>)

/**
 * The span for a set of channels: the smallest rate whose span holds them all; when none does, the largest, placed to
 * hold the most. The center sits between them, moved off any channel's DC by a half or a quarter step.
 */
fun airFit(chans: List<Long>, rates: List<Int>): AirFit {
    val list = chans.distinct().sorted(); val rs = rates.sorted()
    if (list.isEmpty() || rs.isEmpty()) return AirFit(rs.firstOrNull() ?: 0, AIR_SCAN_NARROW, emptyList(), list)
    // a channel needs its own half-channel either side inside the span, and the center may move up to 18.75 kHz
    val pad = 12_500 + 18_750
    var best: IntArray? = null; var bestRate = 0
    for (rate in rs) {
        val w = 2 * (airSpanHalf(rate) - pad)
        if (w < 0) continue
        // the window holding the most channels
        var lo = 0; var tLo = 0; var tHi = 0; var tN = 0
        for (hi in list.indices) { while (list[hi] - list[lo] > w) lo++; if (hi - lo + 1 > tN) { tLo = lo; tHi = hi; tN = hi - lo + 1 } }
        if (best == null || tN > best[2]) { best = intArrayOf(tLo, tHi, tN); bestRate = rate }
        if (tN == list.size) break
    }
    if (best == null) return AirFit(rs.last(), list[0], emptyList(), list)
    val covered = list.subList(best[0], best[1] + 1).toList()
    val mid = (covered.first() + covered.last()) / 2.0; val half = airSpanHalf(bestRate) - 12_500
    var centerHz = Math.round(mid)
    for (d in longArrayOf(0, 12_500, -12_500, 6_250, -6_250, 18_750, -18_750, 4_166, -4_166)) {
        val c = Math.round(mid + d)
        if (covered.all { abs(it - c) >= AIR_DC_HZ && abs(it - c) <= half }) { centerHz = c; break }
    }
    return AirFit(bestRate, centerHz, covered, list.filter { it !in covered })
}

/** The channels of [list] a span at [rate] around [centerHz] hears. */
fun airInSpan(list: List<Long>, centerHz: Long, rate: Int): List<Long> = list.filter { abs(it - centerHz) <= airSpanHalf(rate) - 4_000 }

/** 133.900 or, for an 8.33 kHz channel, its published name (118.00833 shows as 118.010). */
fun airMhz(hz: Long): String {
    val off = ((hz % AIR_STEP) + AIR_STEP) % AIR_STEP
    val v = when {
        abs(off - AIR_STEP_833) < 2 -> (hz - off + 10_000) / 1e6
        abs(off - 2 * AIR_STEP_833) < 2 -> (hz - off + 15_000) / 1e6
        else -> hz / 1e6
    }
    return String.format(java.util.Locale.US, "%.3f", v)
}

/** Whether a radio's widest span covers most (three quarters) of the band: it opens on SCAN BAND, not one airport. */
fun airWide(rates: List<Int>): Boolean = rates.isNotEmpty() && 2 * airSpanHalf(rates.max()) >= 0.75 * (AIR_HI - AIR_LO + AIR_STEP)

/** An airport channel type as a row names it: A/D (approach and departure) is APP/DEP, else its first word. */
fun airTypeName(type: String): String = if (type == "A/D") "APP/DEP" else type.split(' ')[0]

/** The name a channel goes by at its airport: "KLAX TWR", or "" (then the frequency alone). */
fun airName(a: AtlasAir?): String = if (a == null) "" else "${a.icao} ${airTypeName(a.type)}"

/**
 * SCAN BAND's labels: each frequency named for the nearest airport that uses it ("KBUR TWR"), from the airports
 * within reach nearest first. A frequency no airport uses has no label (the row shows the frequency alone).
 */
fun airScanLabels(aps: List<com.rocketgod.mayhem.core.atlas.AtlasAirport>): Map<Long, String> {
    val out = LinkedHashMap<Long, String>()
    for (a in aps) for (c in a.freqs) if (c.hz !in out) out[c.hz] = "${a.icao} ${airTypeName(c.type)}"
    return out
}
/** The label a channel goes by: "KLAX TWR 133.900", or the frequency. */
fun airLabel(hz: Long, name: String): String = if (name.isNotEmpty()) "$name ${airMhz(hz)}" else airMhz(hz)

/** SCAN BAND's center at [rate]: the band's middle when the span holds nearly all of it, else where the listener left it ([kept], 0 none), else the tower channels and 121.5. */
fun airScanCenter(rate: Int, kept: Long = 0): Long =
    if (airSpanHalf(rate) * 2 >= AIR_HI - AIR_LO - 1_000_000) ((AIR_LO + AIR_HI) / 2.0).roundToLong() else if (kept > 0) kept else AIR_SCAN_NARROW
