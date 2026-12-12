package com.rocketgod.mayhem.core.hfdl

/*
 * The HFDL ground stations: our own table of the public facts every station broadcasts in the HFDL system table
 * (version 52): its ID, where it is and its frequencies (kHz, assigned USB frequency), in the system table's order.
 * The order matters: a squitter says which of a station's frequencies are in use as a bit mask over that order.
 *
 * Kolkata is not in the system table the stations broadcast now, so it is not listed (a frame from an unknown ID
 * shows as GS and its number).
 *
 * Twin of web/src/dsp/hfdl/stations.ts (same names, same numbers).
 */

const val HFDL_TABLE_VERSION = 52

data class HfdlStation(val id: Int, val name: String, val short: String, val lat: Double, val lon: Double, val khz: List<Int>)

val HFDL_STATIONS: List<HfdlStation> = listOf(
    HfdlStation(1, "San Francisco, California", "San Francisco", 38.385, -121.760, listOf(21934, 17919, 13276, 11327, 10081, 8927, 6559, 5508)),
    HfdlStation(2, "Molokai, Hawaii", "Molokai", 21.184, -157.187, listOf(21937, 17919, 13324, 13312, 13276, 11348, 11312, 10027, 8936, 8912, 6565, 5514)),
    HfdlStation(3, "Reykjavik, Iceland", "Reykjavik", 63.847, -22.456, listOf(17985, 15025, 11184, 8977, 6712, 5720, 3900)),
    HfdlStation(4, "Riverhead, New York", "Riverhead", 40.882, -72.638, listOf(21931, 17919, 13276, 11387, 8912, 6661, 5652)),
    HfdlStation(5, "Auckland, New Zealand", "Auckland", -37.016, 174.810, listOf(17916, 13351, 10084, 8921, 6535, 5583)),
    HfdlStation(6, "Hat Yai, Thailand", "Hat Yai", 6.938, 100.388, listOf(21949, 17928, 13270, 10066, 8825, 6535, 5655)),
    HfdlStation(7, "Shannon, Ireland", "Shannon", 52.744, -8.927, listOf(11384, 10081, 8942, 8843, 6532, 5547, 3455, 2998)),
    HfdlStation(8, "Johannesburg, South Africa", "Johannesburg", -26.130, 28.206, listOf(21949, 17922, 13321, 11321, 8834, 5529, 4681, 3016)),
    HfdlStation(9, "Barrow, Alaska", "Barrow", 71.258, -156.577, listOf(21937, 21928, 17934, 17919, 11354, 10093, 10027, 8936, 8927, 6646, 5544, 5538, 5529, 4687, 4654, 3497, 3007, 2992, 2944)),
    HfdlStation(10, "Muan, South Korea", "Muan", 35.032, 126.239, listOf(21931, 17958, 13342, 10060, 8939, 6619, 5502, 2941)),
    HfdlStation(11, "Albrook, Panama", "Albrook", 9.085, -79.374, listOf(17901, 13264, 10063, 8894, 6589, 5589)),
    HfdlStation(13, "Santa Cruz, Bolivia", "Santa Cruz", -17.671, -63.157, listOf(21997, 17916, 13315, 11318, 8957, 6628, 4660)),
    HfdlStation(14, "Krasnoyarsk, Russia", "Krasnoyarsk", 56.153, 92.583, listOf(21990, 17912, 13321, 10087, 8886, 6596, 5622)),
    HfdlStation(15, "Al Muharraq, Bahrain", "Al Muharraq", 26.309, 50.472, listOf(21982, 17967, 13312, 10030, 8885, 6646, 5544, 2986)),
    HfdlStation(16, "Agana, Guam", "Agana", 13.489, 144.828, listOf(21928, 17919, 13312, 11306, 8927, 6652, 5451)),
    HfdlStation(17, "Canarias, Spain", "Canarias", 27.961, -15.406, listOf(21955, 17928, 13303, 11348, 8948, 6529)),
)

private val BY_ID: Map<Int, HfdlStation> = HFDL_STATIONS.associateBy { it.id }

fun hfdlStation(id: Int): HfdlStation? = BY_ID[id]

/** A station's short name, or GS and its number when it is not in the table. */
fun hfdlStationName(id: Int): String = BY_ID[id]?.short ?: "GS $id"

/** Every HFDL frequency (kHz), each once, lowest first. */
val HFDL_ALL_KHZ: List<Int> = HFDL_STATIONS.flatMap { it.khz }.toSortedSet().toList()

/** The stations that use a frequency (several share some, far apart). */
fun stationsOn(khz: Int): List<HfdlStation> = HFDL_STATIONS.filter { khz in it.khz }

/** The frequencies (kHz) a squitter's 20-bit mask names for a station; empty when the station is unknown. */
fun maskKhz(id: Int, mask: Int): List<Int> {
    val s = BY_ID[id] ?: return emptyList()
    return s.khz.filterIndexed { i, _ -> i < 31 && (mask shr i) and 1 != 0 }
}

/** The mask over a station's table order for a set of its frequencies (tests and tools). */
fun khzMask(id: Int, khz: List<Int>): Int {
    val s = BY_ID[id] ?: return 0
    var m = 0
    s.khz.forEachIndexed { i, f -> if (f in khz) m = m or (1 shl i) }
    return m
}
