package com.rocketgod.mayhem.core.hfdl

import com.rocketgod.mayhem.core.apps.LatLon
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Which HFDL frequencies to watch from where you are, now, and the span that holds them.
 *
 * Each frequency is scored by how likely it is to be heard here: every station using it counts by its distance (out
 * to about 16 000 km, the far side of the world, weaker the further) and by how well the frequency suits the path at
 * this hour (HF goes up in the day and down at night, and further paths want higher frequencies). It is a rough
 * propagation rule, not a forecast: once the stations' squitters are heard, what they say is in use wins (a frequency a
 * station lists counts double, one of a heard station's frequencies it does not list drops away).
 *
 * The span then holds the best window of frequencies a sample rate gives, the smallest HackRF rate that holds nearly
 * all a wider one would, or what an RTL-SDR's 2.4 MS/s holds, with the radio's own DC kept off every channel.
 *
 * Twin of web/src/dsp/hfdl/plan.ts (same names, same numbers).
 */

/** Sample rates the plan picks from: a HackRF, and an RTL-SDR (clean edge to edge at 2.4 MS/s). */
val HFDL_HACKRF_RATES: List<Int> = (2..20).map { it * 1_000_000 }
val HFDL_RTL_RATES: List<Int> = listOf(2_400_000)
/** At most this many channels are decoded at once. */
const val HFDL_MAX_CHANNELS = 32
/** Half the span a rate gives that a channel may use (Hz). */
fun hfdlSpanHalf(rate: Int): Double = rate * 0.44 - 6_250
/** A channel's signal sits from its assigned frequency to 3 kHz above it; the radio's center stays this far clear. */
const val HFDL_CHAN_HI_HZ = 3_000
const val HFDL_DC_GUARD_HZ = 2_000
/** A rate is taken when it holds this share of what the widest one would. */
private const val RATE_SHARE = 0.85

fun distKm(a: LatLon, b: LatLon): Double = distKm(a.lat, a.lon, b.lat, b.lon)
fun distKm(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
    val r = PI / 180; val dLat = (bLat - aLat) * r; val dLon = (bLon - aLon) * r
    val s1 = sin(dLat / 2); val s2 = sin(dLon / 2)
    val h = s1 * s1 + cos(aLat * r) * cos(bLat * r) * s2 * s2
    return 2 * 6371 * asin(min(1.0, sqrt(h)))
}

/** The middle of the great circle between two places. */
fun midpoint(a: LatLon, b: LatLon): LatLon {
    val r = PI / 180; val la1 = a.lat * r; val la2 = b.lat * r; val dl = (b.lon - a.lon) * r
    val bx = cos(la2) * cos(dl); val by = cos(la2) * sin(dl)
    val cx = cos(la1) + bx
    val lat = atan2(sin(la1) + sin(la2), sqrt(cx * cx + by * by))
    val lon = a.lon * r + atan2(by, cx)
    return LatLon(lat / r, ((lon / r + 540) % 360) - 180)
}

/** How much of the day it is at a longitude (1 at local early afternoon, 0 after midnight). */
fun dayFactor(utcMs: Long, lon: Double): Double {
    val h = ((utcMs / 3_600_000.0 + lon / 15) % 24 + 24) % 24
    return 0.5 + 0.5 * cos(2 * PI * (h - 13) / 24)
}

/** The frequency (MHz) a path of this length suits best at this much daylight. */
fun bestMhz(km: Double, day: Double): Double = (4.5 + 6.5 * day) * (1 + 0.6 * min(1.0, km / 5000))

/** How much a station this far away counts. */
fun reach(km: Double): Double {
    if (km <= 6000) return 1.0
    if (km <= 12000) return 1 - 0.8 * (km - 6000) / 6000
    return max(0.0, 0.2 * (16000 - km) / 4000)
}

/** What the squitters say: per station ID, the frequencies (kHz) it lists in use. */
typealias HfdlActive = MutableMap<Int, List<Int>>

/**
 * Every HFDL frequency's score for here and now (kHz to score). With no location every station counts the same, as if
 * 4000 km away at the user's own time of day (the device's clock, by UTC and its time zone's longitude estimate).
 */
fun hfdlScores(home: LatLon?, utcMs: Long, active: Map<Int, List<Int>>? = null, tzLon: Double = 0.0): Map<Int, Double> {
    val out = LinkedHashMap<Int, Double>()
    for (s in HFDL_STATIONS) {
        val sl = LatLon(s.lat, s.lon)
        val km = if (home != null) distKm(home, sl) else 4000.0
        val w = reach(km)
        if (w <= 0) continue
        val day = dayFactor(utcMs, if (home != null) midpoint(home, sl).lon else tzLon)
        val want = bestMhz(km, day)
        val listed = active?.get(s.id)
        for (khz in s.khz) {
            val x = ln((khz / 1000.0) / want)
            var v = w * exp(-(x * x) / (2 * 0.4 * 0.4))
            if (listed != null) v *= if (khz in listed) 2.0 else 0.1
            out[khz] = (out[khz] ?: 0.0) + v
        }
    }
    return out
}

/** The squitter mask as the frequencies it names (see Stations.kt), into the active map. */
fun noteSquitter(active: HfdlActive, id: Int, mask: Int) { active[id] = maskKhz(id, mask) }

data class HfdlFit(
    val rate: Int, val centerHz: Long,
    /** The frequencies (kHz) decoded, best first: every known one in the span, up to HFDL_MAX_CHANNELS. */
    val khz: List<Int>,
    val score: Double,
)

/** Whether a span at [rate] around [centerHz] holds a channel (its whole 3 kHz), clear of the DC. */
fun inSpan(khz: Int, centerHz: Long, rate: Int): Boolean {
    val lo = khz * 1000.0 - centerHz; val hi = lo + HFDL_CHAN_HI_HZ; val half = hfdlSpanHalf(rate)
    return lo >= -half && hi <= half && !nearDc(khz, centerHz)
}

/** Whether the radio's center would sit on a channel (its 3 kHz and the guard either side). */
private fun nearDc(khz: Int, centerHz: Long): Boolean {
    val lo = khz * 1000.0 - centerHz
    return lo - HFDL_DC_GUARD_HZ < 0 && lo + HFDL_CHAN_HI_HZ + HFDL_DC_GUARD_HZ > 0
}

/**
 * The span for these scores: for each rate the window holding the most score, then the smallest rate holding
 * RATE_SHARE of the best. [minHz, maxHz]: what the radio tunes (channels outside are left out).
 */
fun hfdlFit(scores: Map<Int, Double>, rates: List<Int>, minHz: Double = 0.0, maxHz: Double = Double.POSITIVE_INFINITY): HfdlFit {
    val list = HFDL_ALL_KHZ.filter { it * 1000.0 >= minHz && it * 1000.0 + HFDL_CHAN_HI_HZ <= maxHz }
    val rs = rates.sorted()
    fun sc(k: Int) = scores[k] ?: 0.0
    val per = ArrayList<HfdlFit>()
    for (rate in rs) {
        val half = hfdlSpanHalf(rate); val w = 2 * half - HFDL_CHAN_HI_HZ - 2 * HFDL_DC_GUARD_HZ - 10_000
        if (w <= 0 || list.isEmpty()) continue
        // the window holding the most score
        var lo = 0; var sum = 0.0
        var topLo = 0; var topHi = -1; var topScore = -1.0
        for (hi in list.indices) {
            sum += sc(list[hi])
            while ((list[hi] - list[lo]) * 1000.0 > w) { sum -= sc(list[lo]); lo++ }
            if (sum > topScore + 1e-9) { topLo = lo; topHi = hi; topScore = sum }
        }
        val win = list.subList(topLo, topHi + 1)
        // the center between them, kept above 0 Hz with the whole span, then moved off every channel's DC
        val mid = max(((win[0] + win[win.size - 1]) * 1000.0 + HFDL_CHAN_HI_HZ) / 2, half + 1_000)
        var centerHz = Math.round(mid)
        var d = 0
        while (d <= 40_000) {
            val c = listOf(mid + d, mid - d).map { Math.round(it) }.firstOrNull { c -> c - half > 0 && list.all { k -> !nearDc(k, c) } }
            if (c != null) { centerHz = c; break }
            d += 500
        }
        val khz = list.filter { inSpan(it, centerHz, rate) }
            .sortedWith(compareByDescending<Int> { sc(it) }.thenBy { it }).take(HFDL_MAX_CHANNELS)
        per.add(HfdlFit(rate, centerHz, khz, khz.sumOf { sc(it) }))
    }
    if (per.isEmpty()) return HfdlFit(rs.firstOrNull() ?: 0, 0, emptyList(), 0.0)
    val best = per.maxOf { it.score }
    return per.firstOrNull { it.score >= RATE_SHARE * best - 1e-9 } ?: per[per.size - 1]
}

/** The plan for here and now on a radio: scores, then the fit. */
fun hfdlPlan(
    home: LatLon?, utcMs: Long, rates: List<Int>, active: Map<Int, List<Int>>? = null,
    minHz: Double = 0.0, maxHz: Double = Double.POSITIVE_INFINITY, tzLon: Double = 0.0,
): HfdlFit = hfdlFit(hfdlScores(home, utcMs, active, tzLon), rates, minHz, maxHz)

/**
 * Whether a new plan is worth a retune: it holds clearly more (a quarter more score), or the current one holds
 * nothing the squitters list.
 */
fun worthRetune(cur: HfdlFit, next: HfdlFit, scores: Map<Int, Double>, active: Map<Int, List<Int>>): Boolean {
    if (next.centerHz == cur.centerHz && next.rate == cur.rate) return false
    val listed = active.values.flatten().toSet()
    if (listed.isNotEmpty() && cur.khz.none { it in listed } && next.khz.any { it in listed }) return true
    val now = cur.khz.sumOf { scores[it] ?: 0.0 }
    return next.score > now * 1.25 + 0.05
}
