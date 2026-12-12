package com.rocketgod.mayhem.core.atlas

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * The Agency Atlas: who holds the license on a frequency near the listener, from public license data (FCC ULS, ISED
 * TAFL, ACMA RRL) and the airport frequencies of OurAirports, served as 1 degree tiles. This file is the pure part
 * (the tile format, the lookups, the names), the same on every platform; AtlasNet.kt fetches and keeps the tiles.
 *
 *   index.json  { "v":1, "built":"YYYY-MM-DD", "tiles":["34_-119", ...], "credits":["...", ...] }
 *   {key}.json  { "v":1, "names":[...], "lic":[[freqHz, nameIdx, kind, mode, lat1e4, lon1e4, radiusKm, "CALL"], ...],
 *                 "air":[[freqHz, "KLAX", "LOS ANGELES INTL", "TWR", "TWR SOUTH", lat1e4, lon1e4], ...] }
 *
 * A tile's key is "{floor(lat)}_{floor(lon)}". A tile missing from the index is no data there, never an error.
 */

/** Where the tiles are served: the one place the address lives. */
const val ATLAS_BASE = "https://rocketgod.dev/mayhem-mobile/atlas/v1/"
/** A frequency matches a license within this much (Hz). */
const val ATLAS_TOL_HZ = 1_250L
/** Fixed sites count within this distance (km), or [ATLAS_FIXED_WIDE_KM] when nothing is that close. */
const val ATLAS_FIXED_KM = 40.0
const val ATLAS_FIXED_WIDE_KM = 80.0
/** A mobile license counts while the listener is within its operating radius plus this much (km). */
const val ATLAS_MOBILE_PAD_KM = 20.0

/** One license row: a frequency held by a licensee at a place (a fixed site, or a mobile area with [radiusKm] > 0). */
data class AtlasLic(val hz: Long, val name: String, val kind: String, val mode: String, val lat: Double, val lon: Double, val radiusKm: Double, val call: String, val source: String = "") {
    val key: String = agencyKey(name)
}
/** One airport frequency: OurAirports' type (TWR, GND, ATIS, ...) and its description. */
data class AtlasAir(val hz: Long, val icao: String, val airport: String, val type: String, val desc: String, val lat: Double, val lon: Double)
data class AtlasTile(val key: String, val lic: List<AtlasLic>, val air: List<AtlasAir>)
data class AtlasIndex(val built: String, val tiles: Set<String>, val credits: List<String>)

/**
 * A licensee found for a frequency (or a system's frequencies): [key] the agency key ([agencyKey]), [name] as it
 * displays ([agencyTitle]), [km] from the listener to the nearest matching site, [matched] how many of the system's
 * frequencies it holds and [score] the matches plus one when its license mode is the protocol decoded.
 */
data class AgencyHit(
    val key: String, val name: String, val kind: String, val mode: String, val call: String, val source: String,
    val km: Double, val fixed: Boolean, val hz: Long, val matched: Int = 1, val score: Int = 1,
)

/** An airport with frequencies, from the tiles' `air` rows. */
data class AtlasAirport(val icao: String, val name: String, val lat: Double, val lon: Double, val km: Double, val freqs: List<AtlasAir>)

private val KINDS = setOf("ps", "gov", "util", "trans", "biz", "air", "other")
private val MODES = setOf("P25", "DMR", "NXDN", "TETRA", "analog", "other")

object AtlasFormat {
    fun tileKey(lat: Double, lon: Double): String = "${floor(lat).toInt()}_${floor(lon).toInt()}"
    /** The 3x3 tiles around a position, the center first (longitude wraps at the date line, latitude stops at the poles). */
    fun around(lat: Double, lon: Double): List<String> {
        val la = floor(lat).toInt(); val lo = floor(lon).toInt(); val out = ArrayList<String>()
        for (dy in intArrayOf(0, -1, 1)) for (dx in intArrayOf(0, -1, 1)) {
            val y = la + dy; if (y < -90 || y > 89) continue
            var x = lo + dx; if (x < -180) x += 360; if (x > 179) x -= 360
            val k = "${y}_$x"; if (k !in out) out.add(k)
        }
        return out
    }

    fun parseIndex(text: String): AtlasIndex? = runCatching {
        val o = JSONObject(text)
        if (o.optInt("v") != 1) return null
        val t = o.optJSONArray("tiles") ?: JSONArray(); val c = o.optJSONArray("credits") ?: JSONArray()
        AtlasIndex(o.optString("built"), (0 until t.length()).map { t.optString(it) }.filter { it.isNotEmpty() }.toSet(), (0 until c.length()).map { c.optString(it) }.filter { it.isNotEmpty() })
    }.getOrNull()

    /** A tile's JSON, or null when it is not a v1 tile. Rows that do not parse are left out. */
    fun parseTile(key: String, text: String): AtlasTile? = runCatching {
        val o = JSONObject(text)
        if (o.optInt("v") != 1) return null
        val names = o.optJSONArray("names") ?: JSONArray()
        val lic = ArrayList<AtlasLic>(); val air = ArrayList<AtlasAir>()
        o.optJSONArray("lic")?.let { a ->
            for (i in 0 until a.length()) {
                val r = a.optJSONArray(i) ?: continue
                if (r.length() < 8) continue
                val hz = r.optLong(0); val name = names.optString(r.optInt(1, -1), "")
                if (hz <= 0 || name.isEmpty()) continue
                val lat = r.optDouble(4) / 1e4; val call = r.optString(7)
                val kind = r.optString(2).takeIf { it in KINDS } ?: "other"; val mode = r.optString(3).takeIf { it in MODES } ?: "other"
                lic.add(AtlasLic(hz, name, kind, mode, lat, r.optDouble(5) / 1e4, max(0.0, r.optDouble(6, 0.0).let { if (it.isFinite()) it else 0.0 }), call,
                    atlasSource(call, lat, if (r.length() > 8) r.optString(8) else "")))
            }
        }
        o.optJSONArray("air")?.let { a ->
            for (i in 0 until a.length()) {
                val r = a.optJSONArray(i) ?: continue
                if (r.length() < 7) continue
                val hz = r.optLong(0); if (hz <= 0) continue
                air.add(AtlasAir(hz, r.optString(1), r.optString(2), r.optString(3).uppercase(), r.optString(4), r.optDouble(5) / 1e4, r.optDouble(6) / 1e4))
            }
        }
        AtlasTile(key, lic, air)
    }.getOrNull()
}

/** Great-circle distance in km. */
fun atlasKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = Math.PI / 180; val dLat = (lat2 - lat1) * r; val dLon = (lon2 - lon1) * r
    val a = Math.sin(dLat / 2).let { it * it } + cos(lat1 * r) * cos(lat2 * r) * Math.sin(dLon / 2).let { it * it }
    return 2 * 6371.0 * asin(min(1.0, sqrt(a)))
}

/**
 * The agency key a licensee is grouped by: uppercase, the punctuation gone, spaces collapsed, and a name written
 * "LOS ANGELES, CITY OF" turned into "CITY OF LOS ANGELES".
 */
fun agencyKey(name: String): String {
    var s = name.uppercase().replace(Regex("\\s+"), " ").trim()
    val m = Regex("^(.+?)\\s*,\\s*([A-Z][A-Z ]*? OF)\\.?$").find(s)
    if (m != null) s = "${m.groupValues[2]} ${m.groupValues[1]}"
    return s.replace(Regex("[^\\p{L}\\p{N} ]+"), " ").replace(Regex("\\s+"), " ").trim()
}
private val SMALL = setOf("OF", "AND", "THE", "FOR", "AT", "IN", "ON", "BY", "TO", "DE", "DU", "DES", "LA", "LE", "ET")
private val ACRONYMS = setOf("USA", "US", "FBI", "DEA", "ATF", "NASA", "NOAA", "MTA", "BART", "DOT", "EMS", "LLC", "ISD", "USD", "TV", "FM", "AM", "II", "III", "IV",
    "RCMP", "OPP", "NSW", "QLD", "NYC", "BC", "QC", "PEI", "NWT", "UPS", "ATT", "RTD", "CTA", "SEPTA", "WMATA", "MBTA", "BNSF", "CSX", "NJ", "PA")
/** A normalized name for the screen: "City of Los Angeles". Short acronyms and words with no vowel stay capitals. */
fun agencyTitle(name: String): String = agencyKey(name).split(' ').mapIndexed { i, w ->
    when {
        w.isEmpty() -> w
        w in ACRONYMS -> w
        i > 0 && w in SMALL -> w.lowercase()
        w.any { it.isDigit() } || w.none { it in "AEIOUY" } -> w
        else -> w[0] + w.substring(1).lowercase()
    }
}.joinToString(" ")

/** The kind chip a system card shows ("" shows none). */
fun agencyKindChip(kind: String): String = when (kind) {
    "ps" -> "PUBLIC SAFETY"; "gov" -> "GOV"; "util" -> "UTILITY"; "trans" -> "TRANSPORT"; "biz" -> "BUSINESS"; "air" -> "AVIATION"; else -> ""
}
/** The kind as a detail card spells it out. */
fun agencyKindText(kind: String): String = when (kind) {
    "ps" -> "public safety"; "gov" -> "government"; "util" -> "utility"; "trans" -> "transport"; "biz" -> "business"; "air" -> "aviation"; else -> "other"
}
/**
 * Where a license row came from. The tile may name it (a ninth column); otherwise the southern hemisphere is ACMA in
 * v1, an FCC call sign (K, W or N and a digit) is the FCC, and the rest is ISED.
 */
fun atlasSource(call: String, lat: Double, given: String = ""): String = when {
    Regex("^[A-Z][A-Z0-9-]{1,11}$").matches(given) -> given
    lat < 0 -> "ACMA"
    Regex("^[KWN][A-Z]{0,3}\\d").containsMatchIn(call.uppercase()) -> "FCC"
    else -> "ISED"
}
/** The mode a Dispatch protocol is licensed as, for the match bonus ("" gets none). */
fun atlasModeOf(proto: String): String = when (proto) {
    "P25" -> "P25"; "DMR" -> "DMR"; "NXDN" -> "NXDN"; "TETRA" -> "TETRA"; "ANALOG", "FM" -> "analog"; else -> ""
}

/** The airport voice channels Airband opens on: tower, ground, approach, departure, ATIS, clearance, CTAF, UNICOM. */
private val VOICE = Regex("^(TWR|GND|APP|DEP|ATIS|CLD|CTAF|UNIC|A/D|ARR|DEL|AFIS|AWOS|ASOS)")
fun isVoiceType(type: String): Boolean = VOICE.containsMatchIn(type.uppercase().trim())
/** The VHF airband voice range (Hz). */
const val ATLAS_AIR_LO = 118_000_000L
const val ATLAS_AIR_HI = 136_975_000L
/** The military aviation UHF range (Hz). */
const val MIL_AIR_LO = 225_000_000L
const val MIL_AIR_HI = 400_000_000L
/**
 * The frequency a published channel name is tuned to. An 8.33 kHz channel is published by its name (132.005 is
 * 132.000 MHz on the 8.33 kHz grid, 132.010 is 132.00833): names ending 05, 10, 15 (and 30, 35, 40 and so on) in a
 * 25 kHz block are the three 8.33 kHz channels of that block. 25 kHz channels tune where they are named.
 */
fun airTuneHz(hz: Long): Long {
    val off = ((hz % 25_000) + 25_000) % 25_000
    if (off == 5_000L || off == 10_000L || off == 15_000L) return Math.round(hz - off + (off / 5_000.0 - 1) * 25_000 / 3)
    return hz
}

/** The tiles loaded around the listener, and the lookups on them. */
class AtlasData(val tiles: List<AtlasTile>) {
    private val lics: List<AtlasLic> = tiles.flatMap { it.lic }.sortedBy { it.hz }
    private val hzs = LongArray(lics.size) { lics[it].hz }
    val airs: List<AtlasAir> = tiles.flatMap { it.air }
    val empty: Boolean get() = lics.isEmpty() && airs.isEmpty()

    /** Every row within [ATLAS_TOL_HZ] of [hz]. */
    private fun near(hz: Long): List<AtlasLic> {
        var lo = 0; var hi = hzs.size
        val from = hz - ATLAS_TOL_HZ
        while (lo < hi) { val m = (lo + hi) ushr 1; if (hzs[m] < from) lo = m + 1 else hi = m }
        val out = ArrayList<AtlasLic>()
        var i = lo
        while (i < hzs.size && hzs[i] <= hz + ATLAS_TOL_HZ) { out.add(lics[i]); i++ }
        return out
    }

    /** Every row that counts for [hz] where the listener is, one per agency (its best row), ranked fixed first, then nearer. */
    fun candidates(hz: Long, lat: Double, lon: Double): List<AgencyHit> {
        val rows = near(hz).map { it to atlasKm(lat, lon, it.lat, it.lon) }
        val mobile = rows.filter { (r, km) -> r.radiusKm > 0 && km <= r.radiusKm + ATLAS_MOBILE_PAD_KM }
        var fixed = rows.filter { (r, km) -> r.radiusKm == 0.0 && km <= ATLAS_FIXED_KM }
        if (fixed.size + mobile.size < 1) fixed = rows.filter { (r, km) -> r.radiusKm == 0.0 && km <= ATLAS_FIXED_WIDE_KM }
        val all = (fixed + mobile).map { (r, km) -> AgencyHit(r.key, agencyTitle(r.name), r.kind, r.mode, r.call, r.source, km, r.radiusKm == 0.0, r.hz) }
            .sortedWith(compareByDescending<AgencyHit> { it.fixed }.thenBy { it.km })
        val seen = HashSet<String>()
        return all.filter { seen.add(it.key) }
    }

    /** Up to 3 agencies licensed on [hz] that the listener at [lat], [lon] can be hearing. */
    fun at(hz: Long, lat: Double, lon: Double): List<AgencyHit> = candidates(hz, lat, lon).take(3)

    /**
     * The agencies behind a system heard on [freqs] (control, voice and site channels): a point for every frequency an
     * agency is licensed on, one more when its license mode is the protocol decoded ([mode], as [atlasModeOf]), ties to
     * the nearer. Top 3.
     */
    fun forSystem(freqs: Collection<Long>, mode: String, lat: Double, lon: Double): List<AgencyHit> {
        val uniq = ArrayList<Long>()
        for (f in freqs.sorted()) if (f > 0 && uniq.none { abs(it - f) <= ATLAS_TOL_HZ }) uniq.add(f)
        class Tally(var best: AgencyHit, var matched: Int, var modeHit: Boolean)
        val t = LinkedHashMap<String, Tally>()
        for (f in uniq) for (h in candidates(f, lat, lon)) {
            val modeHit = mode.isNotEmpty() && near(f).any { it.key == h.key && it.mode == mode }
            val x = t[h.key]
            if (x == null) { t[h.key] = Tally(h, 1, modeHit); continue }
            x.matched++; x.modeHit = x.modeHit || modeHit
            // the agency's nearest row stands for it (a fixed one before a mobile one)
            if ((h.fixed && !x.best.fixed) || (h.fixed == x.best.fixed && h.km < x.best.km)) x.best = h
        }
        return t.values.map { it.best.copy(matched = it.matched, score = it.matched + if (it.modeHit) 1 else 0) }
            .sortedWith(compareByDescending<AgencyHit> { it.score }.thenBy { it.km }).take(3)
    }

    /** The airports within [km] that have VHF voice channels, nearest first, their channels in frequency order. */
    fun airports(lat: Double, lon: Double, km: Double = 150.0): List<AtlasAirport> {
        val by = LinkedHashMap<String, Pair<AtlasAir, ArrayList<AtlasAir>>>()
        for (a in airs) {
            val hz = airTuneHz(a.hz)
            if (hz < ATLAS_AIR_LO - 5_000 || hz > ATLAS_AIR_HI + 5_000 || !isVoiceType(a.type)) continue
            val p = by.getOrPut(a.icao) { a to ArrayList() }
            if (p.second.none { it.hz == hz && it.type == a.type }) p.second.add(a.copy(hz = hz))
        }
        return by.map { (id, p) -> AtlasAirport(id, p.first.airport, p.first.lat, p.first.lon, atlasKm(lat, lon, p.first.lat, p.first.lon), p.second.sortedBy { it.hz }) }
            .filter { it.km <= km && it.freqs.isNotEmpty() }.sortedBy { it.km }
    }

    /**
     * The airfields within [km] that publish military UHF channels (225 to 400 MHz), nearest first, every row in the band
     * whatever its type (military fields name them TWR, GND, APP, OPS, PMSV, RDO and more). Twin of web atlas.ts uhfAirports.
     */
    fun uhfAirports(lat: Double, lon: Double, km: Double = 150.0): List<AtlasAirport> {
        val by = LinkedHashMap<String, Pair<AtlasAir, ArrayList<AtlasAir>>>()
        for (a in airs) {
            if (a.hz < MIL_AIR_LO || a.hz > MIL_AIR_HI) continue
            val p = by.getOrPut(a.icao) { a to ArrayList() }
            if (p.second.none { it.hz == a.hz && it.type == a.type }) p.second.add(a)
        }
        return by.map { (id, p) -> AtlasAirport(id, p.first.airport, p.first.lat, p.first.lon, atlasKm(lat, lon, p.first.lat, p.first.lon), p.second.sortedBy { it.hz }) }
            .filter { it.km <= km && it.freqs.isNotEmpty() }.sortedBy { it.km }
    }

    companion object {
        val EMPTY = AtlasData(emptyList())
        /** A grouping decision for Dispatch's systems list: confident enough to put a system under an agency header. */
        fun sure(hits: List<AgencyHit>): Boolean {
            val m = hits.firstOrNull() ?: return false
            return m.score >= 2 || (m.matched == 1 && m.fixed && m.km <= ATLAS_FIXED_KM)
        }
    }
}

/** The credit lines every build shows, whatever the index says. The en dash is the official Canadian wording. */
val ATLAS_CREDITS_BASE = listOf(
    "FCC Universal Licensing System (public domain)",
    "Contains information licensed under the Open Government Licence – Canada.",
    "Based on Australian Communications and Media Authority information.",
    "OurAirports (public domain)",
)
/** The Data sources list: the index's credits, and any of the required lines it did not carry. */
fun atlasCredits(index: List<String>?): List<String> {
    val out = index.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
    fun has(s: String) = out.any { it.lowercase().contains(s.lowercase()) }
    if (!has("FCC")) out.add(ATLAS_CREDITS_BASE[0])
    if (ATLAS_CREDITS_BASE[1] !in out) out.add(ATLAS_CREDITS_BASE[1])
    if (ATLAS_CREDITS_BASE[2] !in out) out.add(ATLAS_CREDITS_BASE[2])
    if (!has("OurAirports")) out.add(ATLAS_CREDITS_BASE[3])
    return out
}
