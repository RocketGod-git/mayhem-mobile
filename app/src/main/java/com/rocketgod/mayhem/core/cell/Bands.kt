package com.rocketgod.mayhem.core.cell

import kotlin.math.abs
import kotlin.math.roundToLong

/*
 * LTE downlink presets, low to high, for two regions (36.101 Table 5.5-1 operating bands, Table 5.7.3-1 EARFCN), and
 * carrier finding from a stitched power profile: a downlink carrier is a flat block of 1.08, 2.7, 4.5, 9, 13.5 or
 * 18 MHz occupied (N_RB x 180 kHz) whose center sits on the 100 kHz raster.
 * AMERICAS: the US bands (B29 is downlink only, B48 is the CBRS TDD band). n77 and n78 are 5G only (no LTE there):
 * the sweep visits them for the 5G search. INTL: Europe, Africa, the Middle East and
 * most of Asia and Oceania (B28 as Europe uses it, 758 to 788 MHz; B32 is downlink only; B38 and B40 are TDD).
 * (web: dsp/cell/bands.ts)
 */
data class BandPreset(val id: String, val label: String, val bands: List<Int>, val lo: Long, val hi: Long, val tdd: Boolean)

private val AMERICAS = listOf(
    BandPreset("B71", "B71", listOf(71), 617_000_000, 652_000_000, false),
    BandPreset("B29", "B29", listOf(29), 717_000_000, 728_000_000, false),
    BandPreset("B12", "B12/17", listOf(12, 17), 729_000_000, 746_000_000, false),
    BandPreset("B13", "B13", listOf(13), 746_000_000, 756_000_000, false),
    BandPreset("B14", "B14", listOf(14), 758_000_000, 768_000_000, false),
    BandPreset("B5", "B5/26", listOf(5, 26), 859_000_000, 894_000_000, false),
    BandPreset("B2", "B2/25", listOf(2, 25), 1_930_000_000, 1_995_000_000, false),
    BandPreset("B4", "B4/66", listOf(4, 66), 2_110_000_000, 2_200_000_000, false),
    BandPreset("B30", "B30", listOf(30), 2_350_000_000, 2_360_000_000, false),
    BandPreset("B41", "B41 TDD", listOf(41), 2_496_000_000, 2_690_000_000, true),
    BandPreset("B48", "B48 CBRS", listOf(48), 3_550_000_000, 3_700_000_000, true),
    BandPreset("N77", "n77 5G", emptyList(), 3_450_000_000, 3_980_000_000, true),
)
private val INTL = listOf(
    BandPreset("B28", "B28", listOf(28), 758_000_000, 788_000_000, false),
    BandPreset("B20", "B20", listOf(20), 791_000_000, 821_000_000, false),
    BandPreset("B5", "B5", listOf(5), 869_000_000, 894_000_000, false),
    BandPreset("B8", "B8", listOf(8), 925_000_000, 960_000_000, false),
    BandPreset("B32", "B32", listOf(32), 1_452_000_000, 1_496_000_000, false),
    BandPreset("B3", "B3", listOf(3), 1_805_000_000, 1_880_000_000, false),
    BandPreset("B1", "B1", listOf(1), 2_110_000_000, 2_170_000_000, false),
    BandPreset("B40", "B40 TDD", listOf(40), 2_300_000_000, 2_400_000_000, true),
    BandPreset("B38", "B38 TDD", listOf(38), 2_570_000_000, 2_620_000_000, true),
    BandPreset("B7", "B7", listOf(7), 2_620_000_000, 2_690_000_000, false),
    BandPreset("N78", "n78 5G", emptyList(), 3_300_000_000, 3_800_000_000, true),
)
/** The band plan AUTO sweeps: "AMERICAS" or "INTL". */
@Volatile var cellRegion = "AMERICAS"
/** The bands of the region in use. */
val CELL_BANDS: List<BandPreset> get() = if (cellRegion == "INTL") INTL else AMERICAS
/** The region at a position: west of 25 degrees W (Alaska and Hawaii to Brazil) is AMERICAS, the rest INTL. */
fun cellRegionAt(lat: Double, lon: Double): String = if (lat.isFinite() && lon < -25 && lon >= -180) "AMERICAS" else "INTL"
/** Without a position: the clock's time zone (an America/ zone or Hawaii is AMERICAS, any other INTL). */
fun guessCellRegion(): String = java.util.TimeZone.getDefault().id.let { if (it.startsWith("America/") || it == "Pacific/Honolulu") "AMERICAS" else "INTL" }
val OCCUPIED_MHZ = listOf(6 to 1.08, 15 to 2.7, 25 to 4.5, 50 to 9.0, 75 to 13.5, 100 to 18.0)
/** Sample rate that holds a whole carrier of n RBs (a power-of-two FFT at 15 kHz). */
fun rateForRb(nrb: Int): Int = when { nrb <= 6 -> 1_920_000; nrb <= 15 -> 3_840_000; nrb <= 25 -> 7_680_000; nrb <= 75 -> 15_360_000; else -> 30_720_000 }
fun bandOf(hz: Long): BandPreset? = CELL_BANDS.firstOrNull { hz >= it.lo - 100_000 && hz <= it.hi + 100_000 }

/** A stitched profile: power in dB at fixed steps from lo. */
class Profile(val lo: Long, val step: Int, val db: FloatArray, val seen: BooleanArray)
fun newProfile(lo: Long, hi: Long, step: Int = 50_000): Profile {
    val n = ((hi - lo + step - 1) / step).toInt() + 1
    return Profile(lo, step, FloatArray(n) { -200f }, BooleanArray(n))
}
/** Writes one window's measurement (absolute Hz of its first point, step, dB values). */
fun stitch(p: Profile, lo: Double, step: Int, db: FloatArray) {
    for (i in db.indices) {
        val j = Math.round((lo + i * step.toDouble() - p.lo) / p.step).toInt()
        if (j < 0 || j >= p.db.size) continue
        p.db[j] = if (p.seen[j]) maxOf(p.db[j], db[i]) else db[i]; p.seen[j] = true
    }
}
data class CarrierGuess(val centerHz: Long, val occupiedMhz: Double, val nrb: Int, val levelDb: Double)
/**
 * Occupied blocks of the profile (above floor + 8 dB, at least 1 MHz) and the carrier centers they imply. A block
 * wider than one carrier is also offered as two or more 5 or 10 MHz carriers side by side.
 */
fun findCarriers(p: Profile, raster: Long = 100_000): List<CarrierGuess> {
    val vals = p.db.indices.filter { p.seen[it] }.map { p.db[it] }.sorted()
    if (vals.size < 10) return emptyList()
    val floor = vals[(vals.size * 0.15).toInt()]; val thr = floor + 8
    val out = ArrayList<CarrierGuess>()
    fun snap(hz: Double): Long = (hz / raster).roundToLong() * raster
    var i = 0
    while (i < p.db.size) {
        if (!p.seen[i] || p.db[i] < thr) { i++; continue }
        var j = i; var sum = 0.0
        while (j < p.db.size && p.seen[j] && p.db[j] >= thr) { sum += p.db[j]; j++ }
        val lo = p.lo + (i - 0.5) * p.step; val hi = p.lo + (j - 0.5) * p.step; val w = (hi - lo) / 1e6; val level = sum / (j - i) - floor
        if (w >= 1) {
            var best = OCCUPIED_MHZ[0]
            for (o in OCCUPIED_MHZ) if (abs(o.second - w) < abs(best.second - w)) best = o
            out.add(CarrierGuess(snap((lo + hi) / 2), best.second, best.first, level))
            if (w > 9.6) for ((nrb, occ) in listOf(50 to 9.0, 25 to 4.5)) {
                val n = Math.round(w / (occ + 0.5)).toInt()
                if (n < 2) continue
                val pitch = (w * 1e6) / n
                for (k in 0 until n) out.add(CarrierGuess(snap(lo + pitch * (k + 0.5)), occ, nrb, level))
            }
        }
        i = j
    }
    val seen = HashSet<Long>()
    return out.filter { seen.add(it.centerHz) }
}

/**
 * The carriers a scan visits in [lo, hi]: exact centers first (SIB5 inter-frequency EARFCNs and cells already heard),
 * then the power-profile guesses that are not within 300 kHz of one of them (a raster search covers that much).
 */
fun scanCandidates(lo: Long, hi: Long, guesses: List<CarrierGuess>, exact: List<Long>): List<CarrierGuess> {
    val out = ArrayList<CarrierGuess>()
    for (hz in exact) if (hz in lo..hi && out.none { abs(it.centerHz - hz) < 50_000 }) out.add(CarrierGuess(hz, 0.0, 0, 0.0))
    val n = out.size
    for (g in guesses) if (g.centerHz in lo..hi && out.subList(0, n).none { abs(it.centerHz - g.centerHz) <= 300_000 } && out.none { it.centerHz == g.centerHz }) out.add(g)
    return out
}
