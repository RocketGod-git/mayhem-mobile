package com.rocketgod.mayhem.core.atlas

import com.rocketgod.mayhem.core.cb.CB_CHANNELS
import com.rocketgod.mayhem.core.cb.cbChannel
import com.rocketgod.mayhem.core.cb.cbName
import com.rocketgod.mayhem.core.gmrs.GMRS_CHANNELS
import com.rocketgod.mayhem.core.gmrs.GmrsKind
import com.rocketgod.mayhem.core.gmrs.MURS_CHANNELS
import com.rocketgod.mayhem.core.gmrs.gmrsChan
import com.rocketgod.mayhem.core.gmrs.gmrsTitle
import com.rocketgod.mayhem.core.UnitSystem
import com.rocketgod.mayhem.core.Units
import com.rocketgod.mayhem.core.ham.segmentOf
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/*
 * FQ, the frequency directory: the logic under its screens, with no UI and no network (FqData.kt loads, ui/FqScreen.kt
 * draws). Twin of the web app's fq.ts and its tests, one to one: the same names and the same behavior.
 *
 * It reads the Agency Atlas tiles as they are (Atlas.kt, format v1) and the optional sidecars the atlas build writes
 * under {ATLAS_BASE}fq/ (tools/atlas/places.mjs):
 *   fq/index.json     { v:1, built, n:[name shard keys], z:[postal shard keys], x:bool, credits:[...] }
 *   fq/n/{p}.json     { v:1, p:[[name, admin, cc, lat1e4, lon1e4, size, "c"|"k"], ...] }     p = placeShard(fold)
 *   fq/z/{p}.json     { v:1, z:[[code, cc, place, admin, lat1e4, lon1e4], ...] }              p = postalShard(code)
 *   fq/x/{tile}.json  { v:1, n, h, t:["", "PW|FB2", ...], i:[...] }   per lic row: FCC radio service | station class
 *   fq/w/...          the worldwide name index (tools/atlas/names.mjs, index.json "w"; see "worldwide name search")
 * Without them FQ still searches frequencies, names, call signs, airports and categories around the device.
 */

/** Where the sidecars are served. */
const val FQ_BASE = ATLAS_BASE + "fq/"
/** Near me: licensees with a site within this (km). */
const val FQ_NEAR_KM = 25.0
/** Airports listed near me within this (km). */
const val FQ_AIR_KM = 40.0
/** A frequency query looks this far around the reference (km). */
const val FQ_FREQ_KM = 80.0
/** A frequency typed with decimals also lists what is licensed within this of it (Hz). */
const val FQ_NEARBY_HZ = 12_500L
/** Tiles kept parsed at once (an LA tile is 46,000 rows). */
const val FQ_TILE_CACHE = 16

/** A position to measure from. */
data class FqPos(val lat: Double, val lon: Double)

/** Great-circle distance in km, as the web's kmBetween writes it. */
fun kmBetween(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = Math.PI / 180; val dLat = (lat2 - lat1) * r; val dLon = (lon2 - lon1) * r
    val a = sin(dLat / 2).let { it * it } + cos(lat1 * r) * cos(lat2 * r) * sin(dLon / 2).let { it * it }
    return 6371 * 2 * atan2(sqrt(a), sqrt(max(0.0, 1 - a)))
}

// ---- rows --------------------------------------------------------------------------------------------------------

/** One license row. [tile] and [i]: the tile it came from and its place in that tile's lic list (a fq/x sidecar's key). */
data class FqRow(
    val hz: Long, val name: String, val key: String, val kind: String, val mode: String,
    val lat: Double, val lon: Double, val radiusKm: Double, val call: String, val src: String,
    val tile: String, val i: Int,
)
data class FqAirRow(val hz: Long, val ident: String, val name: String, val type: String, val desc: String, val lat: Double, val lon: Double)
class FqTile(val key: String, val rows: List<FqRow>, val air: List<FqAirRow>, val n: Int, val hash: Long)

private val KINDS = setOf("ps", "gov", "util", "trans", "biz", "air", "other")
private val MODES = setOf("P25", "DMR", "NXDN", "TETRA", "analog", "other")

private fun fnv(h0: Int, s: String): Int {
    var h = h0
    for (ch in s) { h = h xor ch.code; h *= 16777619 }
    return h
}
private const val FNV_SEED = -2128831035 // 2166136261 as a signed 32 bit int

/** A JSON value as JavaScript's String() writes it: whole numbers without a decimal point. */
private fun jsString(v: Any?): String = when (v) {
    null -> "undefined"
    JSONObject.NULL -> "null"
    is Int, is Long -> v.toString()
    is Number -> { val d = v.toDouble(); if (d.isFinite() && d == floor(d) && abs(d) < 1e21) d.toLong().toString() else d.toString() }
    else -> v.toString()
}
private fun jsNum(v: Any?): Double = when (v) {
    is Number -> v.toDouble()
    is String -> v.trim().let { if (it.isEmpty()) 0.0 else it.toDoubleOrNull() ?: Double.NaN }
    is Boolean -> if (v) 1.0 else 0.0
    null -> Double.NaN
    JSONObject.NULL -> 0.0
    else -> Double.NaN
}
private fun JSONArray.at(i: Int): Any? = if (i < length()) opt(i) else null

/**
 * FNV-1a (32 bit) over every lic row as `${hz},${call};` in the tile's order: the same as the build's placeHash(), so
 * a sidecar is only used with the tile it was written for.
 */
fun tileHash(rows: List<Pair<Long, String>>): Long {
    var h = FNV_SEED
    for ((hz, call) in rows) h = fnv(h, "$hz,$call;")
    return h.toLong() and 0xffffffffL
}

/** A tile as FQ reads it. A bad row is skipped (it still counts for the hash, which is over the file as written). */
fun parseTile(key: String, t: JSONObject?): FqTile {
    val rows = ArrayList<FqRow>(); val air = ArrayList<FqAirRow>()
    val lic = t?.optJSONArray("lic") ?: JSONArray()
    val names = t?.optJSONArray("names") ?: JSONArray()
    val keys = Array(names.length()) { (names.opt(it) as? String)?.let { n -> agencyKey(n) } ?: "" }
    var h = FNV_SEED
    for (i in 0 until lic.length()) {
        val r = lic.opt(i) as? JSONArray
        val call = r?.at(7)?.takeIf { it != JSONObject.NULL }?.let { jsString(it) } ?: ""
        h = fnv(h, "${if (r == null) "undefined" else jsString(r.at(0))},$call;")
        if (r == null) continue
        val idx = jsNum(r.at(1))
        val name = if (idx.isFinite() && idx == floor(idx) && idx >= 0 && idx < names.length()) names.opt(idx.toInt()) as? String else null
        val hz = jsNum(r.at(0))
        if (name == null || !hz.isFinite() || r.at(0) !is Number) continue
        val lat = jsNum(r.at(4)) / 1e4; val lon = jsNum(r.at(5)) / 1e4
        val kind = (r.at(2) as? String)?.takeIf { it in KINDS } ?: "other"
        val mode = (r.at(3) as? String)?.takeIf { it in MODES } ?: "other"
        val rad = jsNum(r.at(6)).let { if (it.isNaN() || it == 0.0) 0.0 else it }
        rows.add(FqRow(Math.round(hz), name, keys[idx.toInt()], kind, mode, lat, lon, max(0.0, rad), call,
            atlasSource(call, lat, (r.at(8) as? String) ?: ""), key, i))
    }
    val airs = t?.optJSONArray("air") ?: JSONArray()
    for (k in 0 until airs.length()) {
        val a = airs.opt(k) as? JSONArray ?: continue
        val hz = jsNum(a.at(0)); if (!hz.isFinite() || a.at(0) !is Number) continue
        air.add(FqAirRow(Math.round(hz), jsString(a.at(1)), jsString(a.at(2)), jsString(a.at(3)).uppercase(),
            a.at(4)?.takeIf { it != JSONObject.NULL }?.let { jsString(it) } ?: "", jsNum(a.at(5)) / 1e4, jsNum(a.at(6)) / 1e4))
    }
    return FqTile(key, rows, air, lic.length(), h.toLong() and 0xffffffffL)
}

/** The tiles a circle touches, the center tile first, at most [max] of them (longitude wraps at the date line). */
fun tilesForRadius(lat: Double, lon: Double, km: Double, max: Int = FQ_TILE_CACHE): List<String> {
    val dLat = km / 111.2; val dLon = km / (111.2 * max(0.05, cos(lat * Math.PI / 180)))
    val y0 = max(-90, floor(lat - dLat).toInt()); val y1 = min(89, floor(lat + dLat).toInt())
    val x0 = floor(lon - dLon).toInt(); val x1 = floor(lon + dLon).toInt()
    val out = ArrayList<Pair<String, Double>>()
    for (y in y0..y1) for (x in x0..x1) {
        var xx = x; while (xx < -180) xx += 360; while (xx > 179) xx -= 360
        val k = "${y}_$xx"
        if (out.none { it.first == k }) out.add(k to hypot(y + 0.5 - lat, (x + 0.5 - lon) * cos(lat * Math.PI / 180)))
    }
    return out.sortedBy { it.second }.take(max).map { it.first }
}

/** Every row of some tiles, by frequency: what one search reads. */
class FqSet(tiles: List<FqTile?>) {
    val rows: List<FqRow>
    val air: List<FqAirRow>
    val tiles: List<String>
    init {
        val r = ArrayList<FqRow>(); val a = ArrayList<FqAirRow>(); val k = ArrayList<String>()
        for (t in tiles) { if (t == null) continue; k.add(t.key); r.addAll(t.rows); a.addAll(t.air) }
        rows = r.sortedBy { it.hz }; air = a; this.tiles = k
    }
    val empty: Boolean get() = rows.isEmpty() && air.isEmpty()
    /** The rows from [lo] to [hi] (Hz, both included). */
    fun range(lo: Long, hi: Long): List<FqRow> {
        var a = 0; var b = rows.size
        while (a < b) { val m = (a + b) ushr 1; if (rows[m].hz < lo) a = m + 1 else b = m }
        val out = ArrayList<FqRow>()
        var i = a
        while (i < rows.size && rows[i].hz <= hi) { out.add(rows[i]); i++ }
        return out
    }
}

// ---- the query ---------------------------------------------------------------------------------------------------

/** The words FQ reads as a category. "safety" to "biz" are license kinds, the name words are read from the licensee. */
private val CAT_WORDS: Map<String, String> = mapOf(
    "safety" to "safety", "public safety" to "safety", "ps" to "safety", "emergency" to "safety",
    "police" to "police", "sheriff" to "police", "sheriffs" to "police", "pd" to "police", "cops" to "police", "law" to "police", "patrol" to "police",
    "fire" to "fire", "fd" to "fire", "firefighters" to "fire",
    "ems" to "ems", "ambulance" to "ems", "paramedic" to "ems", "paramedics" to "ems", "medic" to "ems", "rescue" to "ems",
    "school" to "school", "schools" to "school", "college" to "school", "university" to "school",
    "gov" to "gov", "government" to "gov",
    "utility" to "util", "utilities" to "util", "water" to "util", "power" to "util", "electric" to "util", "gas" to "util",
    "transit" to "trans", "transport" to "trans", "transportation" to "trans", "bus" to "trans",
    "rail" to "rail", "railroad" to "rail", "railway" to "rail", "train" to "rail", "trains" to "rail",
    "air" to "air", "aviation" to "air", "airport" to "air", "airports" to "air", "airband" to "air", "tower" to "air",
    "business" to "biz", "biz" to "biz",
    "ham" to "ham", "amateur" to "ham", "repeater" to "ham", "repeaters" to "ham",
    "marine" to "marine", "boat" to "marine", "boats" to "marine", "ship" to "marine", "ships" to "marine", "maritime" to "marine",
    "weather" to "weather", "noaa" to "weather", "wx" to "weather",
    "gmrs" to "gmrs", "frs" to "gmrs", "murs" to "murs", "cb" to "cb",
    "p25" to "P25", "dmr" to "DMR", "nxdn" to "NXDN", "tetra" to "TETRA", "analog" to "analog", "fm" to "analog",
)
/** The categories that are a channel plan rather than licensees. */
val PLAN_CATS = listOf("ham", "marine", "weather", "gmrs", "murs", "cb")
val MODE_CATS = listOf("P25", "DMR", "NXDN", "TETRA", "analog")

/** Every way a text can be read. */
sealed class FqReading {
    /** A frequency. exact: typed with decimals (or as Hz/kHz), matched within ATLAS_TOL_HZ; else the whole MHz [lo, hi]. */
    data class Freq(val hz: Long, val lo: Long, val hi: Long, val exact: Boolean) : FqReading()
    data class Zip(val code: String) : FqReading()
    data class Airport(val ident: String) : FqReading()
    data class Call(val call: String) : FqReading()
    data class Place(val text: String) : FqReading()
    data class Name(val text: String) : FqReading()
    /** The reading's kind as the web names it ("freq", "zip", ...). */
    val t: String get() = when (this) { is Freq -> "freq"; is Zip -> "zip"; is Airport -> "airport"; is Call -> "call"; is Place -> "place"; is Name -> "name" }
}
/** [readings] the likeliest first, [cats] the category words in it ("pasadena fire" is fire, in Pasadena), [rest] the text without them. */
data class FqQuery(val raw: String, val readings: List<FqReading>, val cats: List<String>, val rest: String)

private const val MHZ_MAX = 6_000.0
private val FREQ_RX = Regex("^(\\d+(?:\\.\\d*)?|\\.\\d+)(mhz|m|khz|k|hz|ghz|g)?$")
/**
 * A number as a frequency. "155.475", "155,475 MHz", "460.1", "460100000", "7200k", "1.09 GHz" are exact; a whole
 * number of MHz with no decimals ("460") is the whole MHz. Null when it is not one.
 */
fun parseFreq(text: String): FqReading.Freq? {
    val s = text.trim().lowercase().replace(Regex("(\\d),(\\d)"), "$1.$2").replace(Regex("\\s+"), "")
    val m = FREQ_RX.find(s) ?: return null
    val num = m.groupValues[1]; val unit = m.groupValues[2]; val dec = num.contains('.')
    val v = num.toDoubleOrNull() ?: return null
    if (!v.isFinite() || v <= 0) return null
    var hz: Double
    if (unit == "khz" || unit == "k") hz = v * 1e3
    else if (unit == "hz") hz = v
    else if (unit == "ghz" || unit == "g") hz = v * 1e9
    else if (unit.isEmpty() && !dec && v >= 1e6) hz = v                       // 460100000
    else {
        if (unit.isEmpty() && !dec && (num.length == 5 || v > MHZ_MAX)) return null   // a ZIP, or no frequency
        if (v > MHZ_MAX) return null
        hz = v * 1e6
        if (!dec) return FqReading.Freq(Math.round(hz), Math.round(hz), Math.round(hz + 1e6 - 1), false)
    }
    val h = Math.round(hz)
    if (h < 100_000 || h > (MHZ_MAX * 1e6).toLong()) return null
    return FqReading.Freq(h, h, h, true)
}

/** A US ZIP, a Canadian FSA or postal code, a UK outward code, an Australian postcode, a Polish code. */
fun parsePostal(text: String): String? {
    val s = text.trim().uppercase()
    if (Regex("^\\d{5}(-\\d{4})?$").matches(s)) return s.substring(0, 5)
    if (Regex("^[A-Z]\\d[A-Z](\\s?\\d[A-Z]\\d)?$").matches(s)) return s.substring(0, 3)
    if (Regex("^\\d{2}-\\d{3}$").matches(s)) return s.replaceFirst("-", "")
    if (Regex("^[A-Z]{1,2}\\d[A-Z\\d]?(\\s?\\d[A-Z]{2})?$").matches(s) && s.any { it.isDigit() } && s.length <= 8) return s.split(Regex("\\s"))[0].replace(Regex("\\s"), "")
    return null
}
/** A license call sign: letters and digits, starting with a letter, a digit in it (WQNY590, KTA903, XKC467, VX9DR). */
fun isCallSign(s: String): Boolean = Regex("^[A-Z]{1,4}\\d[A-Z0-9]{0,5}$").matches(s) && s.length in 4..9
/** An airport ident as OurAirports writes it: 4 letters (KLAX), or 3 (LAX, read as KLAX too in the US). */
fun isAirportIdent(s: String): Boolean = Regex("^[A-Z]{3,4}$").matches(s) || Regex("^[A-Z]{2}\\d{2}$").matches(s) || Regex("^\\d[A-Z]\\d$").matches(s)

/** The text as readings, in order: frequency, postal code, airport, call sign, then place and agency name. */
fun parseQuery(raw: String): FqQuery {
    val text = raw.trim().replace(Regex("\\s+"), " ")
    val readings = ArrayList<FqReading>()
    val f = parseFreq(text)
    if (f != null) readings.add(f)
    // category words: whole words, and "public safety" as one
    val cats = ArrayList<String>()
    var rest = text
    val low = " ${text.lowercase()} "
    if (low.contains(" public safety ")) { cats.add("safety"); rest = " $rest ".replaceFirst(Regex(" public safety ", RegexOption.IGNORE_CASE), " ").trim() }
    rest = rest.split(' ').filter { w -> val c = CAT_WORDS[w.lowercase()]; if (c != null && f == null) { if (c !in cats) cats.add(c); false } else true }.joinToString(" ")
    if (f == null && rest.isNotEmpty()) {
        val up = rest.uppercase()
        val zip = parsePostal(rest)
        if (zip != null && zip.any { it.isDigit() }) readings.add(FqReading.Zip(zip))
        if (isAirportIdent(up)) readings.add(FqReading.Airport(up))
        val noSpace = up.replace(Regex("\\s"), "")
        if (isCallSign(noSpace)) readings.add(FqReading.Call(noSpace))
        if (rest.any { it.isLetter() } && rest.length >= 2) { readings.add(FqReading.Place(rest)); readings.add(FqReading.Name(rest)) }
        // a 4 digit Australian postcode when it is not read as MHz
        if (zip == null && Regex("^\\d{4}$").matches(rest)) readings.add(FqReading.Zip(rest))
    } else if (f != null && Regex("^\\d{4}$").matches(text)) readings.add(FqReading.Zip(text))
    return FqQuery(raw, readings, cats, rest)
}

// ---- places ------------------------------------------------------------------------------------------------------

private val MARKS = Regex("[\\u0300-\\u036f]")
private val NOT_ALNUM = Regex("[^a-z0-9]+")
/** Twins of tools/atlas/places.mjs: how a name and a postal code are compared and which shard holds them. */
fun placeFold(s: String?): String =
    Normalizer.normalize(s ?: "", Normalizer.Form.NFD).replace(MARKS, "").lowercase().replace(NOT_ALNUM, " ").trim()
fun placeShard(fold: String): String = (fold.replace(" ", "") + "__").substring(0, 2)
fun postalFold(s: String?): String = (s ?: "").uppercase().replace(Regex("[^A-Z0-9]"), "")
fun postalShard(fold: String): String = (fold.lowercase() + "__").substring(0, 2)

data class FqIndex(val v: Int, val built: String, val n: List<String>, val z: List<String>, val x: Boolean, val credits: List<String>, val w: FqWorldIndex? = null)
/** A place to search around: a city ("c"), county ("k"), postal code ("z"), airport ("a") or the device ("me"). */
data class FqPlace(val name: String, val admin: String, val cc: String, val lat: Double, val lon: Double, val size: Double, val type: String, val code: String? = null) {
    val pos: FqPos get() = FqPos(lat, lon)
}

private fun isOne(v: Any?) = v is Number && v.toDouble() == 1.0
private fun strList(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { jsString(a.opt(it)) }

fun parseIndex(j: Any?): FqIndex? {
    val o = j as? JSONObject ?: return null
    if (!isOne(o.opt("v"))) return null
    val c = o.optJSONArray("credits")
    return FqIndex(1, o.opt("built")?.takeIf { it != JSONObject.NULL }?.let { jsString(it) } ?: "", strList(o.optJSONArray("n")), strList(o.optJSONArray("z")),
        o.opt("x") == true, if (c == null) emptyList() else (0 until c.length()).mapNotNull { c.opt(it) as? String }, parseWorldIndex(o.opt("w")))
}
fun parsePlaces(j: Any?): List<FqPlace> {
    val o = j as? JSONObject ?: return emptyList()
    val p = o.optJSONArray("p")
    if (!isOne(o.opt("v")) || p == null) return emptyList()
    val out = ArrayList<FqPlace>()
    for (k in 0 until p.length()) {
        val r = p.opt(k) as? JSONArray ?: continue
        val name = r.at(0) as? String ?: continue
        val lat = jsNum(r.at(3)) / 1e4; val lon = jsNum(r.at(4)) / 1e4
        if (!lat.isFinite() || !lon.isFinite()) continue
        out.add(FqPlace(name, r.optString(1, ""), r.optString(2, ""), lat, lon, jsNum(r.at(5)).let { if (it.isNaN()) 0.0 else it }, if (r.at(6) == "k") "k" else "c"))
    }
    return out
}
fun parseZips(j: Any?): List<FqPlace> {
    val o = j as? JSONObject ?: return emptyList()
    val z = o.optJSONArray("z")
    if (!isOne(o.opt("v")) || z == null) return emptyList()
    val out = ArrayList<FqPlace>()
    for (k in 0 until z.length()) {
        val r = z.opt(k) as? JSONArray ?: continue
        val code = r.at(0) as? String ?: continue
        val lat = jsNum(r.at(4)) / 1e4; val lon = jsNum(r.at(5)) / 1e4
        if (!lat.isFinite() || !lon.isFinite()) continue
        out.add(FqPlace(r.optString(2, code), r.optString(3, ""), r.optString(1, ""), lat, lon, 0.0, "z", code))
    }
    return out
}

/** How likely a place is the one meant: bigger and nearer wins (Pasadena CA from Los Angeles, Paris France from anywhere far). */
fun placeScore(p: FqPlace, ref: FqPos?): Double {
    val size = if (p.type == "k") p.size * 300 else if (p.type == "z") 20_000.0 else p.size
    val km = if (ref != null) kmBetween(ref.lat, ref.lon, p.lat, p.lon) else 2_000.0
    return log10(max(10.0, size)) - 1.5 * log10(1 + km / 50)
}
/**
 * The places a shard holds for [text], best first: the exact name, or its name with " county" or " city" after it,
 * then (three letters or more) names that start with it.
 */
fun findPlaces(rows: List<FqPlace>, text: String, ref: FqPos?, max: Int = 6): List<FqPlace> {
    val q = placeFold(text); if (q.isEmpty()) return emptyList()
    val scored = ArrayList<Pair<FqPlace, Double>>()
    for (p in rows) {
        val f = placeFold(p.name)
        val bonus = when {
            f == q -> 3.0
            f == "$q county" || f == "$q city" || f == "city of $q" -> 2.0
            q.length >= 3 && f.startsWith(q) -> 0.0
            else -> continue
        }
        scored.add(p to bonus + placeScore(p, ref))
    }
    val sorted = scored.sortedByDescending { it.second }
    val seen = HashSet<String>(); val out = ArrayList<FqPlace>()
    for ((p) in sorted) { val id = "${placeFold(p.name)}|${p.admin}|${p.cc}"; if (!seen.add(id)) continue; out.add(p); if (out.size >= max) break }
    return out
}
/** The postal codes matching [code], the device's country (nearest) first. */
fun findZips(rows: List<FqPlace>, code: String, ref: FqPos?): List<FqPlace> {
    val c = postalFold(code)
    return rows.filter { r -> r.code == c || (c.length == 3 && r.code?.startsWith(c) == true && r.cc == "CA") }
        .map { p -> p to (if (ref != null) kmBetween(ref.lat, ref.lon, p.lat, p.lon) else 0.0) }.sortedBy { it.second }.map { it.first }
}
/** How far around a place FQ looks (km): a city by its size, a county by its area, a postal code a few km. */
fun placeRadius(p: FqPlace): Double = when (p.type) {
    "me" -> FQ_NEAR_KM
    "z" -> 6.0
    "a" -> 8.0
    "k" -> Math.round(min(40.0, max(10.0, sqrt(p.size / Math.PI)))).toDouble()
    else -> Math.round(min(25.0, max(3.0, 2 + sqrt(p.size) / 90))).toDouble()
}
/** A place as the strip says it: "Pasadena, CA", "Toronto, ON", "91101 Pasadena, CA". */
fun placeLabel(p: FqPlace): String {
    val where = if (p.cc == "US" || p.cc == "CA" || p.cc == "AU") p.admin else if (p.admin.isNotEmpty()) "${p.admin}, ${p.cc}" else p.cc
    if (p.type == "a") return if (p.admin.isNotEmpty()) "${p.code} ${p.admin}" else p.code ?: p.name
    val main = if (p.type == "z") "${p.code} ${p.name}" else p.name
    return if (where.isNotEmpty()) "$main, $where" else main
}

// ---- kinds and names ---------------------------------------------------------------------------------------------

/** The sections results are grouped in, in order. Business and roaming are folded. */
val SEC_ORDER = listOf("ps", "gov", "util", "trans", "air", "other", "biz", "roam")
val SEC_FOLDED = setOf("biz", "roam")
val SEC_LABEL = mapOf("ps" to "Safety", "gov" to "Gov", "util" to "Utility", "trans" to "Transit", "air" to "Air", "other" to "Other", "biz" to "Business", "roam" to "Roaming")
/** The family color each section wears (the web's CSS custom property names; ui/FqScreen.kt maps them to colors). */
val SEC_COLOR = mapOf("ps" to "--fam-safety", "gov" to "--fam-voice", "util" to "--fam-util", "trans" to "--fam-bcast", "air" to "--fam-air", "other" to "--fam-sea", "biz" to "--fq-biz", "roam" to "--muted")
/** Which kind counts for an agency with rows of several: the most specific, business last. */
private val KIND_RANK = mapOf("ps" to 0, "gov" to 1, "util" to 2, "trans" to 3, "air" to 4, "other" to 5, "biz" to 6)
private fun kindRank(k: String) = KIND_RANK[k] ?: 5

/** Words the licensee's name says (the same words the atlas build reads for public safety). */
private val NAME_RX: Map<String, Regex> = mapOf(
    "police" to Regex("\\b(POLICE|SHERIFFS?|LASD|PD|MARSHALS?|HIGHWAY PATROL|STATE PATROL|CHP|LAW ENFORCEMENT|CORRECTIONS?|CORRECTIONAL|RCMP|OPP|CONSTABULARY|POLICIA|POLICJA|GENDARMERIE)\\b"),
    "fire" to Regex("\\b(FIRE|FIREFIGHTERS?|LACOFD|FD|FIRE PROTECTION|FIRE DISTRICT|RURAL FIRE|COUNTRY FIRE|POMPIERS?|BOMBEIROS|STRAZ)\\b"),
    "ems" to Regex("\\b(EMS|AMBULANCE|PARAMEDICS?|RESCUE|EMERGENCY MEDICAL|SAMU)\\b"),
    "school" to Regex("\\b(SCHOOLS?|COLLEGE|UNIVERSITY|USD|ISD|ACADEMY|SCHOOL DISTRICT)\\b"),
    "rail" to Regex("\\b(RAIL|RAILWAY|RAILROAD|RAILWAYS|METROLINK|AMTRAK|BNSF|UNION PACIFIC|CSX|NORFOLK SOUTHERN|CPKC|CANADIAN PACIFIC|CANADIAN NATIONAL|VIA RAIL)\\b"),
)
/** Whether an agency matches a category word. */
fun catMatches(cat: String, a: FqAgency): Boolean = when (cat) {
    "safety" -> a.kind == "ps"
    "gov" -> a.kind == "gov"
    "util" -> a.kind == "util"
    "trans" -> a.kind == "trans"
    "air" -> a.kind == "air"
    "biz" -> a.kind == "biz"
    "P25", "DMR", "NXDN", "TETRA", "analog" -> (a.modes[cat] ?: 0) > 0
    else -> NAME_RX[cat]?.containsMatchIn(a.key) == true
}

// ---- agencies ----------------------------------------------------------------------------------------------------

/**
 * An agency: [rows] every row of it in the area (or on the frequency) searched, [freqs] its distinct frequencies low
 * to high, [modes] how many of its frequencies each mode carries, [km] the nearest FIXED site (for a license with only
 * mobile rows, the distance to the center of its operating area), [areaKm] that area's radius (0 with a fixed site),
 * [fixed] it has a fixed site in the area, [nameHit] its name has the place's name in it (City of Pasadena, for Pasadena).
 */
data class FqAgency(
    val key: String, val name: String, val kind: String, val src: String,
    val rows: List<FqRow>, val freqs: List<Long>, val modes: Map<String, Int>,
    val sites: Int, val calls: List<String>, val km: Double, val areaKm: Double, val fixed: Boolean, val nameHit: Boolean,
)
private fun uniqHz(hzs: List<Long>): List<Long> {
    val out = ArrayList<Long>()
    for (h in hzs.sorted()) if (out.isEmpty() || h - out.last() > ATLAS_TOL_HZ) out.add(h)
    return out
}
/** One agency from its rows, measured from [ref]. */
fun agencyOf(rows: List<FqRow>, ref: FqPos, nameWords: List<String> = emptyList()): FqAgency {
    var kind = "biz"; var km = Double.POSITIVE_INFINITY; var fixed = false
    val srcs = LinkedHashMap<String, Int>(); val siteSet = HashSet<String>(); val callSet = HashSet<String>()
    for (r in rows) {
        if (kindRank(r.kind) < kindRank(kind)) kind = r.kind
        srcs[r.src] = (srcs[r.src] ?: 0) + 1
        if (r.call.isNotEmpty()) callSet.add(r.call)
        val d = kmBetween(ref.lat, ref.lon, r.lat, r.lon)
        if (r.radiusKm == 0.0) { fixed = true; siteSet.add("${r.lat},${r.lon}"); if (d < km) km = d }
    }
    // mobile rows only: their position is the center of an operating area, not a site; the card says the area, not a distance
    var areaKm = 0.0
    if (!fixed) for (r in rows) { val d = kmBetween(ref.lat, ref.lon, r.lat, r.lon); if (d < km) { km = d; areaKm = r.radiusKm } }
    val freqs = uniqHz(rows.map { it.hz })
    val modes = LinkedHashMap<String, Int>()
    for (f in freqs) {
        val m = rows.firstOrNull { abs(it.hz - f) <= ATLAS_TOL_HZ && it.mode != "other" }?.mode ?: rows.firstOrNull { abs(it.hz - f) <= ATLAS_TOL_HZ }?.mode ?: "other"
        modes[m] = (modes[m] ?: 0) + 1
    }
    val key = rows.firstOrNull()?.key ?: ""
    return FqAgency(
        key, agencyTitle(rows.firstOrNull()?.name ?: key), kind, srcs.entries.sortedByDescending { it.value }.firstOrNull()?.key ?: "",
        rows, freqs, modes, siteSet.size, callSet.sorted(), if (km.isFinite()) km else 0.0, areaKm, fixed,
        nameWords.isNotEmpty() && nameWords.all { w -> " $key ".contains(" $w ") },
    )
}
/**
 * How far [p] is from an agency's nearest FIXED site (km), or null when it has none (mobile rows only). A detail card
 * measures from the device, while its result card measures from the place searched.
 */
fun nearestFixedKm(a: FqAgency, p: FqPos): Double? {
    var km = Double.POSITIVE_INFINITY
    for (r in a.rows) if (r.radiusKm == 0.0) km = min(km, kmBetween(p.lat, p.lon, r.lat, r.lon))
    return if (km.isFinite()) km else null
}
/** Rows grouped into agencies (by agencyKey). */
fun groupAgencies(rows: List<FqRow>, ref: FqPos, nameWords: List<String> = emptyList()): List<FqAgency> {
    val by = LinkedHashMap<String, ArrayList<FqRow>>()
    for (r in rows) by.getOrPut(r.key) { ArrayList() }.add(r)
    return by.values.map { agencyOf(it, ref, nameWords) }
}

/**
 * Everything licensed around [ref] within [km]: fixed sites inside the circle, and mobile licenses whose operating
 * area covers the reference (their rows, all of them, for the roaming fold).
 */
fun areaRows(set: FqSet, ref: FqPos, km: Double): List<FqRow> {
    val out = ArrayList<FqRow>()
    val dLat = km / 111.2 + 0.01
    for (r in set.rows) {
        if (r.radiusKm == 0.0) { if (abs(r.lat - ref.lat) > dLat) continue; if (kmBetween(ref.lat, ref.lon, r.lat, r.lon) <= km) out.add(r) }
        else if (kmBetween(ref.lat, ref.lon, r.lat, r.lon) <= r.radiusKm + ATLAS_MOBILE_PAD_KM) out.add(r)
    }
    return out
}

/** The rows a frequency reading matches where [ref] is: exact within the tolerance, or in the whole MHz. */
fun freqRows(set: FqSet, f: FqReading.Freq, ref: FqPos, km: Double = FQ_FREQ_KM, around: Long = 0): List<FqRow> {
    val lo = if (f.exact) f.hz - ATLAS_TOL_HZ - around else f.lo; val hi = if (f.exact) f.hz + ATLAS_TOL_HZ + around else f.hi
    return set.range(lo, hi).filter { r ->
        val d = kmBetween(ref.lat, ref.lon, r.lat, r.lon)
        if (r.radiusKm == 0.0) d <= km else d <= r.radiusKm + ATLAS_MOBILE_PAD_KM
    }
}
/** Whether a row is on the frequency typed (within the atlas tolerance). */
fun onFreq(hz: Long, target: Long): Boolean = abs(hz - target) <= ATLAS_TOL_HZ

/** The rows with a call sign, anywhere in the set. */
fun callRows(set: FqSet, call: String): List<FqRow> { val c = call.uppercase(); return set.rows.filter { it.call.uppercase() == c } }

/**
 * Whether an agency name matches the text: every word of it starts a word of the name, or (four letters or more) the
 * text with its spaces taken out is inside the name with its spaces taken out ("LARICS", "LA-RICS", "pasadena water").
 */
fun nameMatches(key: String, text: String): Boolean {
    val q = agencyKey(text); if (q.isEmpty()) return false
    val words = " $key"
    if (q.split(' ').all { w -> words.contains(" $w") }) return true
    val cq = q.replace(" ", "")
    return cq.length >= 4 && key.replace(" ", "").contains(cq)
}
fun nameRows(set: FqSet, text: String): List<FqRow> {
    val hit = HashMap<String, Boolean>()
    return set.rows.filter { r -> hit.getOrPut(r.key) { nameMatches(r.key, text) } }
}

// ---- sections ----------------------------------------------------------------------------------------------------

data class FqSection(val sec: String, val agencies: List<FqAgency>, val folded: Boolean)
/** A filter: one section ("all" for every one) and/or a mode ("" for any). */
data class FqFilter(val sec: String = "all", val mode: String = "")
/** The section an agency goes in: its kind, or the roaming fold when it has no fixed site in the area. */
fun secOf(a: FqAgency): String = if (!a.fixed) "roam" else if (a.kind == "biz") "biz" else a.kind
private val NAME_ORDER: java.text.Collator = java.text.Collator.getInstance(java.util.Locale.US)
/** Within a section: the place's own agencies first, then nearest, then the bigger systems. */
fun rankAgencies(list: List<FqAgency>): List<FqAgency> = list.sortedWith(
    compareByDescending<FqAgency> { it.nameHit }.thenBy { it.km }.thenByDescending { it.freqs.size }.thenComparator { a, b -> NAME_ORDER.compare(a.name, b.name) })
data class FqCounts(val all: Int, val sec: Map<String, Int>, val mode: Map<String, Int>)
/** Counts per section and per mode (for the filter chips), before any filter. */
fun counts(list: List<FqAgency>): FqCounts {
    val sec = LinkedHashMap<String, Int>(); val mode = LinkedHashMap<String, Int>()
    for (a in list) {
        val s = secOf(a); sec[s] = (sec[s] ?: 0) + 1
        for (m in a.modes.keys) mode[m] = (mode[m] ?: 0) + 1
    }
    return FqCounts(list.size, sec, mode)
}
/**
 * Agencies into sections in SEC_ORDER, ranked inside. Business and roaming stay folded unless the filter asks for
 * them; a filter keeps one section and/or the agencies with a mode.
 */
fun sections(list: List<FqAgency>, filter: FqFilter = FqFilter()): List<FqSection> {
    val by = HashMap<String, ArrayList<FqAgency>>()
    for (a in list) {
        if (filter.mode.isNotEmpty() && (a.modes[filter.mode] ?: 0) == 0) continue
        val s = secOf(a)
        if (filter.sec != "all" && s != filter.sec) continue
        by.getOrPut(s) { ArrayList() }.add(a)
    }
    return SEC_ORDER.filter { by.containsKey(it) }.map { s -> FqSection(s, rankAgencies(by[s]!!), s in SEC_FOLDED && filter.sec != s) }
}

// ---- airports ----------------------------------------------------------------------------------------------------

data class FqAirChan(val hz: Long, val type: String, val desc: String)
data class FqAirport(val ident: String, val name: String, val lat: Double, val lon: Double, val km: Double, val chans: List<FqAirChan>, val uhf: List<FqAirChan>)
/** The airports in a set with VHF voice channels (or military UHF ones), nearest first, channels low to high. */
fun airports(set: FqSet, ref: FqPos, km: Double = FQ_AIR_KM): List<FqAirport> {
    class Ap(val ident: String, val name: String, val lat: Double, val lon: Double, val km: Double) { val chans = ArrayList<FqAirChan>(); val uhf = ArrayList<FqAirChan>() }
    val by = LinkedHashMap<String, Ap>()
    for (a in set.air) {
        val vhf = airTuneHz(a.hz)
        val isVhf = vhf >= ATLAS_AIR_LO - 5_000 && vhf <= ATLAS_AIR_HI + 5_000 && isVoiceType(a.type)
        val isUhf = a.hz >= MIL_AIR_LO && a.hz <= MIL_AIR_HI
        if (!isVhf && !isUhf) continue
        val p = by.getOrPut(a.ident) { Ap(a.ident, a.name, a.lat, a.lon, kmBetween(ref.lat, ref.lon, a.lat, a.lon)) }
        val list = if (isVhf) p.chans else p.uhf; val hz = if (isVhf) vhf else a.hz
        if (list.none { it.hz == hz && it.type == a.type }) list.add(FqAirChan(hz, a.type, a.desc))
    }
    return by.values.filter { it.km <= km && (it.chans.isNotEmpty() || it.uhf.isNotEmpty()) }
        .map { FqAirport(it.ident, it.name, it.lat, it.lon, it.km, it.chans.sortedBy { c -> c.hz }, it.uhf.sortedBy { c -> c.hz }) }.sortedBy { it.km }
}
/** An airport's channel for a type, in the order a card lists them (tower, ground, ATIS first). */
private val AIR_TYPE_ORDER = listOf("TWR", "GND", "ATIS", "CTAF", "UNIC", "APP", "DEP", "CLD", "DEL", "A/D", "ARR", "AFIS", "AWOS", "ASOS")
fun airTypeRank(t: String): Int { val i = AIR_TYPE_ORDER.indexOfFirst { t.startsWith(it) }; return if (i < 0) 99 else i }
/** The first channel of each type, in card order (TWR 118.700, GND 121.650, ATIS 134.500). */
fun airSummary(a: FqAirport, max: Int = 3): List<FqAirChan> {
    val seen = HashSet<String>(); val out = ArrayList<FqAirChan>()
    for (c in a.chans.sortedWith(compareBy<FqAirChan> { airTypeRank(it.type) }.thenBy { it.hz })) {
        val t = AIR_TYPE_ORDER.firstOrNull { c.type.startsWith(it) } ?: c.type
        if (!seen.add(t)) continue; out.add(c); if (out.size >= max) break
    }
    return out
}
/** The idents a typed ident can be (LAX is KLAX in the US). */
fun identCandidates(ident: String): List<String> = if (ident.length == 3 && Regex("^[A-Z]{3}$").matches(ident)) listOf("K$ident", ident) else listOf(ident)

// ---- the band plan -----------------------------------------------------------------------------------------------

/**
 * Where LISTEN sends a frequency: the app ("fleet", "audio", "airband", "gmrs", "cb", "hamplus", "ham", "trains",
 * "pager", "ais", "aprs", "adsb", "uat", "sondes"), the frequency, the mode ("NFM", "AM", "WFM", "USB", "LSB"), and for
 * Airband the field.
 */
data class FqTarget(val app: String, val hz: Long, val mode: String, val ident: String? = null, val uhf: Boolean? = null)
/** The color of the app a target opens (the web's CSS custom property): blue Dispatch, green Audio, amber Airband. */
val APP_COLOR = mapOf(
    "fleet" to "--fam-voice", "audio" to "--fam-ham", "airband" to "--fam-air", "gmrs" to "--fam-duplex", "cb" to "--fam-duplex", "hamplus" to "--fam-sea", "ham" to "--fam-sea",
    "trains" to "--fam-bcast", "pager" to "--fam-safety", "ais" to "--fam-sea", "aprs" to "--fam-sea", "adsb" to "--fam-air", "uat" to "--fam-air", "sondes" to "--fam-space",
)
private fun near(a: Long, b: Long, tol: Long = ATLAS_TOL_HZ) = abs(a - b) <= tol
val NOAA: List<Pair<String, Long>> = listOf("WX1" to 162_550_000L, "WX2" to 162_400_000L, "WX3" to 162_475_000L, "WX4" to 162_425_000L, "WX5" to 162_450_000L, "WX6" to 162_500_000L, "WX7" to 162_525_000L)
private val TRAINS: List<Pair<String, Long>> = listOf("EOT" to 457_937_500L, "HOT" to 452_937_500L, "DPU" to 457_925_000L)
/** A VHF marine channel by its ship side frequency (international plan): 1 to 28 from 156.050, 60 to 88 from 156.025. */
fun marineChannel(hz: Long): Int {
    if (hz < 156_025_000 - 1_250 || hz > 157_425_000 + 1_250) return 0
    val a = (hz - 156_000_000) / 50_000.0; val b = (hz - 156_025_000) / 50_000.0
    val ra = Math.round(a); val rb = Math.round(b)
    if (abs(a - ra) * 50_000 <= 1_250 && ra in 1..28) return ra.toInt()
    if (abs(b - rb) * 50_000 <= 1_250 && rb in 0..28) return 60 + rb.toInt()
    return 0
}
fun marineHz(ch: Int): Long = if (ch >= 60) 156_025_000L + (ch - 60) * 50_000L else 156_000_000L + ch * 50_000L
/** The channels a marine card lists: distress and calling, bridge to bridge, the working ones, AIS. */
val MARINE_LIST = listOf(16, 9, 13, 6, 22, 68, 69, 71, 72, 78)

/** What the band plan calls a frequency: the named channel ("CB 19", "GMRS 20", "Marine 16", "WX2"), or the band's segment. */
fun planName(hz: Long): String {
    val cb = cbChannel(hz); if (cb != 0) return "CB $cb${if (cbName(cb).isNotEmpty()) " · " + cbName(cb) else ""}"
    val g = gmrsChan(hz); if (g != null) return if (g.kind == GmrsKind.MURS) gmrsTitle(g) else if (g.kind == GmrsKind.FRS) "FRS/GMRS ${g.id}" else "GMRS ${g.id}"
    val wx = NOAA.firstOrNull { near(it.second, hz) }; if (wx != null) return "NOAA ${wx.first}"
    if (near(hz, 161_975_000) || near(hz, 162_025_000)) return "AIS"
    val tr = TRAINS.firstOrNull { near(it.second, hz, 700) }; if (tr != null) return tr.first
    if (near(hz, 144_390_000)) return "APRS"
    if (near(hz, 121_500_000)) return "Air guard"
    if (near(hz, 243_000_000)) return "Military guard"
    if (near(hz, 1_090_000_000, 100_000)) return "ADS-B"
    if (near(hz, 978_000_000, 100_000)) return "UAT"
    val m = marineChannel(hz); if (m != 0) return "Marine $m"
    if (hz in 929_000_000..932_000_000) return "Pagers"
    if (hz in 400_000_000..406_000_000) return "Weather balloons"
    if (hz in 88_000_000..108_000_000) return "FM broadcast"
    if (hz in ATLAS_AIR_LO..ATLAS_AIR_HI) return "Airband"
    if (hz >= MIL_AIR_LO && hz < 380_000_000) return "Military air"
    return segmentOf(hz)
}

/** The band a frequency row is grouped under on a detail card. */
fun bandName(hz: Long): String {
    val m = hz / 1e6
    return when {
        m >= 25 && m < 50 -> "VHF LOW"
        m >= 50 && m < 88 -> "6 M"
        m >= 136 && m < 174 -> "VHF"
        m >= 216 && m < 225 -> "220"
        m >= 225 && m < 380 -> "UHF AIR"
        m >= 380 && m < 470 -> "UHF"
        m >= 470 && m < 512 -> "T-BAND"
        m >= 746 && m < 806 -> "700"
        m >= 806 && m < 870 -> "800"
        m >= 896 && m < 941 -> "900"
        else -> "${floor(m).toLong()} MHZ"
    }
}

private val DIGITAL = setOf("P25", "DMR", "NXDN", "TETRA")
/**
 * The app a frequency is heard in: Dispatch for a digital license, the app built for the band where there is one (CB,
 * GMRS, Trains, Pagers, Ships, Ham Map, Flights), Airband for a field, else Audio in the band's mode.
 */
fun targetFor(hz: Long, mode: String = "", ident: String = ""): FqTarget {
    if (ident.isNotEmpty()) return FqTarget("airband", hz, "AM", ident, hz >= MIL_AIR_LO && hz <= MIL_AIR_HI)
    if (mode.isNotEmpty() && mode in DIGITAL) return FqTarget("fleet", hz, "NFM")
    if (cbChannel(hz) != 0) return FqTarget("cb", hz, "AM")
    if (gmrsChan(hz) != null) return FqTarget("gmrs", hz, "NFM")
    if (TRAINS.any { near(it.second, hz, 700) }) return FqTarget("trains", hz, "NFM")
    if (near(hz, 161_975_000) || near(hz, 162_025_000)) return FqTarget("ais", hz, "NFM")
    if (near(hz, 144_390_000)) return FqTarget("aprs", hz, "NFM")
    if (near(hz, 1_090_000_000, 100_000)) return FqTarget("adsb", hz, "NFM")
    if (near(hz, 978_000_000, 100_000)) return FqTarget("uat", hz, "NFM")
    if (hz in 929_000_000..932_000_000) return FqTarget("pager", hz, "NFM")
    if (hz in 400_000_000..406_000_000) return FqTarget("sondes", hz, "NFM")
    if (hz in 144_000_000..148_000_000 || hz in 222_000_000..225_000_000 || (hz in 420_000_000..450_000_000 && mode.isEmpty())) return FqTarget("hamplus", hz, "NFM")
    if (hz < 30_000_000) return FqTarget("ham", hz, if (hz < 10_000_000) "LSB" else "USB")
    if (hz in 88_000_000..108_000_000) return FqTarget("audio", hz, "WFM")
    if ((hz >= ATLAS_AIR_LO - 5_000 && hz <= ATLAS_AIR_HI + 5_000) || (hz >= MIL_AIR_LO && hz < 380_000_000)) return FqTarget("audio", if (hz <= ATLAS_AIR_HI + 5_000) airTuneHz(hz) else hz, "AM")
    return FqTarget("audio", hz, "NFM")
}

data class FqChan(val hz: Long, val name: String, val target: FqTarget)
/** A channel plan category as channels, each with where it is heard. */
fun planChannels(cat: String): List<FqChan> {
    fun ch(hz: Long, name: String) = FqChan(hz, name, targetFor(hz))
    val noaa = { NOAA.map { (n, hz) -> ch(hz, "NOAA $n") }.sortedBy { it.hz } }
    return when (cat) {
        "cb" -> CB_CHANNELS.mapIndexed { i, hz -> ch(hz, "CB ${i + 1}${if (cbName(i + 1).isNotEmpty()) " · " + cbName(i + 1) else ""}") }
        "gmrs" -> GMRS_CHANNELS.map { c -> ch(c.hz, if (c.kind == GmrsKind.FRS) "FRS/GMRS ${c.id}" else "GMRS ${c.id}") }
        "murs" -> MURS_CHANNELS.map { c -> ch(c.hz, gmrsTitle(c)) }
        "weather" -> noaa()
        "marine" -> MARINE_LIST.map { n -> ch(marineHz(n), "Marine $n") } + noaa() + listOf(ch(161_975_000, "AIS"), ch(162_025_000, "AIS"))
        "ham" -> listOf(ch(146_520_000, "2 m simplex"), ch(144_390_000, "APRS"), ch(223_500_000, "1.25 m simplex"), ch(446_000_000, "70 cm simplex"),
            ch(52_525_000, "6 m simplex"), ch(29_600_000, "10 m simplex"), ch(145_825_000, "Satellite APRS"))
        else -> emptyList()
    }
}

// ---- a detail card -----------------------------------------------------------------------------------------------

/** The FCC radio service (fq/x sidecar) an agency's rows are licensed under, spelled out where the code is certain. */
val SVC_NAME = mapOf(
    "PW" to "Public Safety Pool", "YW" to "Public Safety Pool, trunked", "IG" to "Industrial/Business Pool", "YG" to "Industrial/Business Pool, trunked",
    "GE" to "Public Safety 800", "YE" to "Public Safety 800, trunked", "GF" to "Public Safety 821 to 824", "YF" to "Public Safety 821 to 824, trunked",
    "SG" to "Public Safety 700", "SY" to "Public Safety 700, trunked", "GB" to "Business 800", "YB" to "Business 800, trunked",
)
data class FqExtra(val svc: List<String>, val cls: List<String>)
/** A fq/x sidecar for [tile], by row index, or null when it was written for another build of the tile. */
fun parseExtras(j: Any?, tile: FqTile): Map<Int, FqExtra>? {
    val o = j as? JSONObject ?: return null
    val n = o.opt("n"); val h = o.opt("h")
    val t = o.optJSONArray("t"); val idx = o.optJSONArray("i")
    if (!isOne(o.opt("v")) || n !is Number || n.toDouble() != tile.n.toDouble()) return null
    if ((if (h is Number) h.toDouble() else -1.0) != tile.hash.toDouble() || t == null || idx == null || idx.length() != tile.n) return null
    val table = (0 until t.length()).map { k ->
        val x = t.opt(k).let { if (it == null || it == JSONObject.NULL) "" else jsString(it) }
        val parts = x.split('|'); val s = parts[0]; val c = parts.getOrNull(1) ?: ""
        FqExtra(if (s.isNotEmpty()) s.split(',') else emptyList(), if (c.isNotEmpty()) c.split(',') else emptyList())
    }
    val out = HashMap<Int, FqExtra>()
    for (i in 0 until idx.length()) {
        val k = jsNum(idx.opt(i))
        val e = if (k.isFinite() && k == floor(k) && k >= 0 && k < table.size) table[k.toInt()] else null
        if (e != null && (e.svc.isNotEmpty() || e.cls.isNotEmpty())) out[i] = e
    }
    return out
}
/** A station class a mobile or control station transmits on: an input, not something a base sends. */
fun isInputClass(c: String): Boolean = c.startsWith("MO") || c.startsWith("FX")

/** Band offsets that make a frequency the input of another the same agency holds: [lo, hi, the output is at hz + delta]. */
private val INPUT_PAIRS = listOf(
    Triple(455_000_000L, 460_000_000L, -5_000_000L), Triple(465_000_000L, 470_000_000L, -5_000_000L),
    Triple(473_000_000L, 515_000_000L, -3_000_000L),
    Triple(806_000_000L, 824_000_000L, 45_000_000L),
    Triple(799_000_000L, 805_000_000L, -30_000_000L),
    Triple(896_000_000L, 902_000_000L, 39_000_000L),
)
/** Whether [hz] is an input by the band plan: the agency also holds the output it pairs with. */
fun pairedInput(hz: Long, freqs: List<Long>): Boolean {
    for ((lo, hi, d) in INPUT_PAIRS) if (hz in lo..hi && freqs.any { near(it, hz + d) }) return true
    return false
}

data class FqFreqRow(val hz: Long, val calls: List<String>, val mode: String, val input: Boolean, val target: FqTarget, val km: Double)
data class FqGroup(val mode: String, val band: String, val rows: List<FqFreqRow>)
val MODE_ORDER = listOf("P25", "DMR", "NXDN", "TETRA", "analog", "other")
/**
 * An agency's frequencies grouped by mode and band (P25 T-BAND, ANALOG UHF), outputs before inputs and low to high.
 * An input is what the sidecar's station class says (mobile or control station), else what the band offsets say.
 */
fun freqGroups(a: FqAgency, ref: FqPos, extras: ((FqRow) -> FqExtra?)? = null): List<FqGroup> {
    val rows = ArrayList<FqFreqRow>()
    for (hz in a.freqs) {
        val on = a.rows.filter { near(it.hz, hz) }
        val mode = on.firstOrNull { it.mode != "other" }?.mode ?: on.firstOrNull()?.mode ?: "other"
        val cls = if (extras != null) on.flatMap { extras(it)?.cls ?: emptyList() } else emptyList()
        val input = if (cls.isNotEmpty()) cls.all { isInputClass(it) } else pairedInput(hz, a.freqs)
        val km = on.minOfOrNull { kmBetween(ref.lat, ref.lon, it.lat, it.lon) } ?: Double.POSITIVE_INFINITY
        rows.add(FqFreqRow(hz, on.map { it.call }.filter { it.isNotEmpty() }.toSortedSet().toList(), mode, input, targetFor(hz, mode), km))
    }
    val by = LinkedHashMap<String, Pair<String, ArrayList<FqFreqRow>>>()
    for (r in rows) by.getOrPut("${r.mode}|${bandName(r.hz)}") { r.mode to ArrayList() }.second.add(r)
    val groups = by.values.map { (mode, l) -> FqGroup(mode, bandName(l[0].hz), l.sortedWith(compareBy<FqFreqRow> { it.input }.thenBy { it.hz })) }
    // the modes in their order, then the band with the most outputs first
    return groups.sortedWith(compareBy<FqGroup> { MODE_ORDER.indexOf(it.mode) }.thenByDescending { g -> g.rows.count { !it.input } }.thenBy { it.rows[0].hz })
}
/**
 * What LISTEN opens for an agency: its digital system in Dispatch when it has one (the output nearest the reference,
 * on the mode it has most of), else its nearest analog output in Audio.
 */
fun listenFor(groups: List<FqGroup>): FqTarget? {
    val outs = groups.flatMap { g -> g.rows.filter { !it.input } }
    val pool = outs.ifEmpty { groups.flatMap { it.rows } }
    if (pool.isEmpty()) return null
    val digital = pool.filter { it.mode in DIGITAL }
    val byMode = LinkedHashMap<String, Int>(); for (r in digital) byMode[r.mode] = (byMode[r.mode] ?: 0) + 1
    val best = byMode.entries.sortedByDescending { it.value }.firstOrNull()?.key
    val from = if (best != null) digital.filter { it.mode == best } else pool
    return from.sortedWith(compareBy<FqFreqRow> { it.km }.thenBy { it.hz })[0].target
}
data class FqSite(val lat: Double, val lon: Double, val km: Double)
/** The sites of an agency (fixed rows, one per position), nearest first. */
fun sitesOf(a: FqAgency, ref: FqPos): List<FqSite> {
    val by = LinkedHashMap<String, FqSite>()
    for (r in a.rows) if (r.radiusKm == 0.0) { val k = "${r.lat},${r.lon}"; if (!by.containsKey(k)) by[k] = FqSite(r.lat, r.lon, kmBetween(ref.lat, ref.lon, r.lat, r.lon)) }
    return by.values.sortedBy { it.km }
}
/** The outputs a result card lists (up to [max]), the nearest system's first. */
fun cardFreqs(a: FqAgency, max: Int = 5): List<Long> {
    val ins = a.freqs.filter { pairedInput(it, a.freqs) }.toSet()
    // its digital system first (the mode it has most of), then analog, then low to high
    fun modeOf(f: Long) = a.rows.firstOrNull { near(it.hz, f) && it.mode != "other" }?.mode ?: "other"
    fun rank(m: String) = (if (m == "other") 2e6 else if (m in DIGITAL) 0.0 else 1e6) - (a.modes[m] ?: 0) * 10 + MODE_ORDER.indexOf(m)
    return a.freqs.filter { it !in ins }.map { it to rank(modeOf(it)) }.sortedWith(compareBy<Pair<Long, Double>> { it.second }.thenBy { it.first }).take(max).map { it.first }
}

// ---- worldwide name search ---------------------------------------------------------------------------------------
//
// The atlas build (tools/atlas/names.mjs) indexes every licensee and airport of the tiles by each word of its name and
// by its category, with a point per tile it is in, so a name or category typed here finds matches anywhere in the
// world, nearest first, without loading their tiles. fq/index.json says it is there:
//   "w": { v:1, n:licensees, p:airports, s:[split 2 letter prefixes], b:{bucket: entries}, g:{bucket: {d:deg, c:{cell: entries}}} }
//   fq/w/{bucket}.json or fq/w/{bucket}.{cell}.json   { v:1, a:[agency, ...], p:[airport, ...] }
//     agency  [name, kind, flags, modes, rows, freqs, [[lat1e4, lon1e4, rows, r], ...], id?]   r >= 0 fixed (spread km), r < 0 mobile (-r radius km)
//             one per region of a name (tiles at most 2 apart); id, its tile with the most rows, only when the name has several
//     airport [ident, name, lat1e4, lon1e4, chans]
// A word's bucket is its first two characters, or three when that prefix is in s; category buckets start with "_".
// A bucket in g is one file per cell of d degrees ("30_-120": lat 30 to 30+d, lon -120 to -120+d), fetched nearest
// cell first, so the first page of "fire" near LA is one small file.

/** Results per page of a world search. */
const val FQ_WORLD_PAGE = 30
/** Files one world search call downloads at most (the rest wait for "more"). */
const val FQ_WORLD_FILES = 12
/** Words the index leaves out (twin of names.mjs NAME_STOP): they still match, they never pick a bucket. */
val WORLD_STOP = setOf("of", "the", "and", "de", "del", "des", "du", "et", "for", "at", "in", "on", "by", "to", "an", "inc", "llc", "ltd", "dba", "da", "do", "dos", "das")
/** The name flags the index carries (names.mjs NAME_FLAGS, the same words as NAME_RX). */
val WORLD_FLAG: Map<String, Int> = mapOf("police" to 1, "fire" to 2, "ems" to 4, "school" to 8, "rail" to 16)
/** The category bucket a category word also searches. */
val WORLD_CAT_BUCKET: Map<String, String> = mapOf(
    "police" to "_police", "fire" to "_fire", "ems" to "_ems", "school" to "_school", "rail" to "_rail",
    "safety" to "_ps", "gov" to "_gov", "util" to "_util", "trans" to "_trans", "air" to "_air",
)
/** Words read as a category in a world search only (as well as the literal word): "so" is a sheriff's office. */
private val WORLD_SYN: Map<String, String> = mapOf("so" to "police", "sheriff" to "police", "firefighter" to "fire")
private val WORLD_KIND: Map<String, String> = mapOf("safety" to "ps", "gov" to "gov", "util" to "util", "trans" to "trans", "air" to "air", "biz" to "biz")

/** A JSON number as JavaScript's Number(v) || 0 reads it. */
private fun num0(v: Any?): Double = jsNum(v).let { if (it.isNaN()) 0.0 else it }

data class FqWorldCells(val d: Double, val c: Map<String, Int>)
data class FqWorldIndex(val v: Int, val n: Int, val p: Int, val s: List<String>, val b: Map<String, Int>, val g: Map<String, FqWorldCells>)
fun parseWorldIndex(j: Any?): FqWorldIndex? {
    val o = j as? JSONObject ?: return null
    if (!isOne(o.opt("v"))) return null
    val ob = o.opt("b") as? JSONObject ?: return null
    val b = LinkedHashMap<String, Int>(); val g = LinkedHashMap<String, FqWorldCells>()
    for (k in ob.keys()) b[k] = num0(ob.opt(k)).toInt()
    val og = o.opt("g") as? JSONObject
    if (og != null) for (k in og.keys()) {
        val v = og.opt(k) as? JSONObject ?: continue
        val d = jsNum(v.opt("d"))
        val oc = v.opt("c") as? JSONObject
        if (!(d > 0) || oc == null) continue
        val c = LinkedHashMap<String, Int>()
        for (cell in oc.keys()) c[cell] = num0(oc.opt(cell)).toInt()
        g[k] = FqWorldCells(d, c)
    }
    return FqWorldIndex(1, num0(o.opt("n")).toInt(), num0(o.opt("p")).toInt(), strList(o.opt("s") as? JSONArray), b, g)
}

/** One tile a licensee is in: its point there (fixed: the center of its sites, r their spread; mobile: r < 0). */
data class FqWorldTile(val tile: String, val lat: Double, val lon: Double, val rows: Int, val r: Double)
data class FqWorldEntry(
    /** "agency" or "airport". */
    val t: String,
    /** agencyKey(name) for a licensee, the ident for an airport. */
    val key: String,
    /** Which region of the name ("" when it has one): the same name far away is another entry. */
    val id: String,
    val name: String, val kind: String, val flags: Int, val modes: Map<String, Int>,
    val rows: Int, val freqs: Int, val tiles: List<FqWorldTile>,
    /** The folded words of the name (and an airport's ident), what a query matches. */
    val words: List<String>,
)
fun worldTileKey(lat: Double, lon: Double): String = "${floor(lat).toLong()}_${floor(lon).toLong()}"
/** The entries of one fq/w file (none when it is not one). */
fun parseWorldShard(j: Any?): List<FqWorldEntry> {
    val o = j as? JSONObject ?: return emptyList()
    if (!isOne(o.opt("v"))) return emptyList()
    val out = ArrayList<FqWorldEntry>()
    val a = o.opt("a") as? JSONArray ?: JSONArray()
    for (k in 0 until a.length()) {
        val r = a.opt(k) as? JSONArray ?: continue
        val name = r.at(0) as? String ?: continue
        val tl = r.at(6) as? JSONArray ?: continue
        val key = agencyKey(name)
        val tiles = ArrayList<FqWorldTile>()
        for (m in 0 until tl.length()) {
            val t = tl.opt(m) as? JSONArray ?: continue
            val lat = jsNum(t.at(0)) / 1e4; val lon = jsNum(t.at(1)) / 1e4
            if (!lat.isFinite() || !lon.isFinite()) continue
            tiles.add(FqWorldTile(worldTileKey(lat, lon), lat, lon, num0(t.at(2)).toInt(), num0(t.at(3))))
        }
        val modes = LinkedHashMap<String, Int>()
        (r.at(3) as? JSONObject)?.let { mo -> for (mk in mo.keys()) if (mk in MODES) modes[mk] = num0(mo.opt(mk)).toInt() }
        val kind = jsString(r.at(1)).takeIf { it in KINDS } ?: "other"
        out.add(FqWorldEntry("agency", key, r.at(7) as? String ?: "", name, kind, num0(r.at(2)).toInt(), modes,
            num0(r.at(4)).toInt(), num0(r.at(5)).toInt(), tiles, placeFold(key).split(' ')))
    }
    val p = o.opt("p") as? JSONArray ?: JSONArray()
    for (k in 0 until p.length()) {
        val r = p.opt(k) as? JSONArray ?: continue
        val ident0 = r.at(0) as? String ?: continue
        val lat = jsNum(r.at(2)) / 1e4; val lon = jsNum(r.at(3)) / 1e4
        if (!lat.isFinite() || !lon.isFinite()) continue
        val ident = ident0.uppercase()
        val name = r.at(1).let { if (it == null || it == JSONObject.NULL) "" else jsString(it) }
        val n = num0(r.at(4)).toInt()
        out.add(FqWorldEntry("airport", ident, "", name, "air", 0, emptyMap(), n, n,
            listOf(FqWorldTile(worldTileKey(lat, lon), lat, lon, n, 0.0)), placeFold(name).split(' ') + ident.lowercase()))
    }
    return out
}

/** One word of a world query: the word (a prefix), the category it also means, and the buckets that hold its matches. */
data class FqWorldTerm(
    val word: String, val cat: String?,
    val buckets: List<String>,
    /** Its buckets hold every entry it can match (false for a mode word, "business", a STOP word, one letter). */
    val complete: Boolean,
)
private fun FqWorldIndex.has(k: String) = b.containsKey(k) || g.containsKey(k)
/** The word buckets a word's matches are in: its two letter prefix, its three letter one when split, all of a split prefix for a two letter word. */
fun worldWordBuckets(word: String, w: FqWorldIndex): List<String> {
    if (word.length < 2 || word in WORLD_STOP) return emptyList()
    val p2 = word.substring(0, 2)
    if (p2 !in w.s) return if (w.has(p2)) listOf(p2) else emptyList()
    if (word.length >= 3) { val p3 = word.substring(0, 3); return if (w.has(p3)) listOf(p3) else emptyList() }
    return (w.b.keys + w.g.keys).filter { it.length == 3 && it.startsWith(p2) }.sorted()
}
private val PUBLIC_SAFETY = Regex(" public safety ")
/** The words of a query with what each means ("pasadena fd" is the prefix "pasadena" and the prefix "fd" or fire). */
fun worldTerms(text: String, w: FqWorldIndex): List<FqWorldTerm> {
    val words = " ${placeFold(text)} ".replace(PUBLIC_SAFETY, " ps ").trim().split(' ').filter { it.isNotEmpty() }
    val out = ArrayList<FqWorldTerm>()
    for (word in words.distinct()) {
        val cat = CAT_WORDS[word] ?: WORLD_SYN[word]
        val lit = worldWordBuckets(word, w)
        val cb = if (cat != null) WORLD_CAT_BUCKET[cat] else null
        val buckets = lit + (if (cb != null && w.has(cb)) listOf(cb) else emptyList())
        // a category with no bucket of its own (a mode, business, a channel plan) can match entries its words' buckets miss
        val litOk = word.length >= 2 && word !in WORLD_STOP
        val complete = litOk && (cat == null || cb != null || cat in PLAN_CATS)
        out.add(FqWorldTerm(word, cat, buckets, complete))
    }
    return out
}
/** A cell nearer than this (km) counts in full toward what a term costs to read; a farther one waits for "more". */
const val FQ_WORLD_NEAR_KM = 400.0
/**
 * What reading a term's buckets would cost (entries): a whole bucket in full, a bucket served per cell by its cells
 * within FQ_WORLD_NEAR_KM of [ref] in full and the rest at a twentieth (they are read nearest first, as asked for).
 * Without [ref], every entry in full.
 */
fun worldCost(buckets: List<String>, w: FqWorldIndex, ref: FqPos? = null): Double {
    var n = 0.0
    for (k in buckets) {
        val whole = w.b[k]
        if (whole != null) { n += whole; continue }
        val g = w.g[k] ?: continue
        for ((cell, c) in g.c) n += if (ref == null || cellMinKm(ref, cell, g.d) <= FQ_WORLD_NEAR_KM) c.toDouble() else c / 20.0
    }
    return n
}

/** The nearest a point in a cell can be from [ref] (km): 0 inside it, the distance to its nearest edge or corner outside. */
fun cellMinKm(ref: FqPos, cell: String, d: Double): Double {
    val parts = cell.split('_').map { it.toDoubleOrNull() ?: Double.NaN }
    val la0 = parts.getOrElse(0) { Double.NaN }; val lo0 = parts.getOrElse(1) { Double.NaN }
    val la1 = la0 + d; val lo1 = lo0 + d
    fun dl(a: Double) = ((a % 360) + 540) % 360 - 180   // -180..180
    val inLon = dl(ref.lon - lo0) >= 0 && dl(ref.lon - lo0) <= d
    fun clampLat(x: Double) = min(la1, max(la0, x))
    if (inLon) return kmBetween(ref.lat, ref.lon, clampLat(ref.lat), ref.lon)
    // outside its longitudes: the nearest point is on the nearer meridian edge, where tan(lat) = tan(lat ref) / cos(dlon)
    val e0 = abs(dl(ref.lon - lo0)); val e1 = abs(dl(ref.lon - lo1))
    val edge = if (e0 <= e1) lo0 else lo1; val dLon = min(e0, e1)
    if (dLon >= 90) return min(kmBetween(ref.lat, ref.lon, la0, edge), kmBetween(ref.lat, ref.lon, la1, edge))
    val r = Math.PI / 180
    val lat = atan(tan(ref.lat * r) / cos(dLon * r)) / r
    return kmBetween(ref.lat, ref.lon, clampLat(lat), edge)
}

data class FqWorldFile(val name: String, val minKm: Double)
data class FqWorldPlan(
    val terms: List<FqWorldTerm>,
    /** The term whose buckets are read; every other term filters. */
    val by: FqWorldTerm,
    /** The files to read, nearest cell first (a whole bucket is at 0 km). */
    val files: List<FqWorldFile>,
    /** No term could cover all its matches (a mode or "business" alone): some may be missing. */
    val partial: Boolean,
)
/**
 * How a query is searched worldwide: the term with the fewest entries to read (one whose buckets cover all its
 * matches when there is one), and its files nearest first. Null when no word can pick a bucket (one letter, a
 * STOP word, a mode alone): the caller searches around the device instead.
 */
fun worldPlan(text: String, w: FqWorldIndex, ref: FqPos): FqWorldPlan? {
    val terms = worldTerms(text, w)
    if (terms.isEmpty()) return null
    fun pick(l: List<FqWorldTerm>) = l.map { it to worldCost(it.buckets, w, ref) }
        .sortedWith(compareBy<Pair<FqWorldTerm, Double>> { it.second }.thenByDescending { it.first.word.length }).firstOrNull()?.first
    val full = terms.filter { it.complete }
    val by = (if (full.isNotEmpty()) pick(full) else pick(terms.filter { it.buckets.isNotEmpty() })) ?: return null
    val files = ArrayList<FqWorldFile>(); val seen = HashSet<String>()
    for (k in by.buckets) {
        if (w.b.containsKey(k)) { if (seen.add(k)) files.add(FqWorldFile(k, 0.0)); continue }
        val g = w.g[k] ?: continue
        for (cell in g.c.keys) { val n = "$k.$cell"; if (seen.add(n)) files.add(FqWorldFile(n, cellMinKm(ref, cell, g.d))) }
    }
    files.sortWith(compareBy<FqWorldFile> { it.minKm }.thenBy { it.name })
    return FqWorldPlan(terms, by, files, full.isEmpty())
}

/** Whether an entry matches a term: a word of its name starts with the term, or it is of the term's category. */
fun worldTermMatches(e: FqWorldEntry, t: FqWorldTerm): Boolean {
    if (e.words.any { it.startsWith(t.word) }) return true
    val c = t.cat ?: return false
    WORLD_FLAG[c]?.let { return (e.flags and it) != 0 }
    WORLD_KIND[c]?.let { return e.kind == it }
    if (c in MODE_CATS) return (e.modes[c] ?: 0) != 0
    return false
}
/** Whether an entry matches every term (AND). */
fun worldMatches(e: FqWorldEntry, terms: List<FqWorldTerm>): Boolean = terms.all { worldTermMatches(e, it) }

/** Entries from several files as one per licensee or airport, the tiles of a licensee split across cells joined. */
fun mergeWorld(lists: List<List<FqWorldEntry>>): List<FqWorldEntry> {
    val by = LinkedHashMap<String, Pair<FqWorldEntry, ArrayList<FqWorldTile>>>()
    for (l in lists) for (e in l) {
        val id = "${e.t}|${e.key}|${e.id}"; val have = by[id]
        if (have == null) { by[id] = e to ArrayList(e.tiles); continue }
        for (t in e.tiles) if (have.second.none { it.tile == t.tile }) have.second.add(t)
    }
    return by.values.map { (e, tiles) -> e.copy(tiles = tiles) }
}

data class FqWorldHit(
    val entry: FqWorldEntry,
    /** How far its nearest fixed site tile point is (km); for a licensee with only mobile rows, its nearest area's center. */
    val km: Double,
    /** The tile that is nearest (the one a detail card loads first). */
    val near: FqWorldTile,
    /** It has a fixed site somewhere (false: mobile rows only, the roaming fold). */
    val fixed: Boolean,
    /** The operating radius of [near] when it is mobile only (km), else 0. */
    val areaKm: Double,
    val sec: String,
    /** Display name (agencyTitle for a licensee, the airport's own name). */
    val title: String,
)
/** An entry measured from [ref]. */
fun worldHit(e: FqWorldEntry, ref: FqPos): FqWorldHit {
    val fixedTiles = e.tiles.filter { it.r >= 0 }; val pool = fixedTiles.ifEmpty { e.tiles }
    var near = pool.firstOrNull(); var km = Double.POSITIVE_INFINITY
    for (t in pool) { val d = kmBetween(ref.lat, ref.lon, t.lat, t.lon); if (d < km) { km = d; near = t } }
    val fixed = fixedTiles.isNotEmpty() || e.t == "airport"
    val sec = if (e.t == "airport") "air" else if (!fixed) "roam" else if (e.kind == "biz") "biz" else e.kind
    return FqWorldHit(
        e, if (km.isFinite()) km else 0.0, near ?: FqWorldTile("", 0.0, 0.0, 0, 0.0), fixed, if (fixed) 0.0 else -(near?.r ?: 0.0), sec,
        if (e.t == "airport") e.name.ifEmpty { e.key } else agencyTitle(e.name),
    )
}
/** The entries matching every term, nearest first (then the bigger ones). */
fun worldHits(entries: List<FqWorldEntry>, terms: List<FqWorldTerm>, ref: FqPos): List<FqWorldHit> =
    entries.filter { worldMatches(it, terms) }.map { worldHit(it, ref) }
        .sortedWith(compareBy<FqWorldHit> { it.km }.thenByDescending { it.entry.rows }.thenComparator { a, b -> NAME_ORDER.compare(a.title, b.title) })
/** How many of the first hits are certain to be in their final order: none of the files not read yet can be nearer. */
fun worldCertain(hits: List<FqWorldHit>, nextMinKm: Double): Int {
    var n = 0
    while (n < hits.size && hits[n].km <= nextMinKm) n++
    return n
}

data class FqWorldSection(val sec: String, val hits: List<FqWorldHit>, val folded: Boolean)
/** World hits into the sections of SEC_ORDER, nearest first in each; a filter keeps one section and/or a mode. */
fun worldSections(hits: List<FqWorldHit>, filter: FqFilter = FqFilter()): List<FqWorldSection> {
    val by = HashMap<String, ArrayList<FqWorldHit>>()
    for (h in hits) {
        if (filter.mode.isNotEmpty() && (h.entry.modes[filter.mode] ?: 0) == 0) continue
        if (filter.sec != "all" && h.sec != filter.sec) continue
        by.getOrPut(h.sec) { ArrayList() }.add(h)
    }
    return SEC_ORDER.filter { by.containsKey(it) }.map { s ->
        FqWorldSection(s, by[s]!!.sortedWith(compareBy<FqWorldHit> { it.km }.thenByDescending { it.entry.rows }), s in SEC_FOLDED && filter.sec != s)
    }
}
/** Counts per section and per mode of world hits (the filter chips). */
fun worldCounts(hits: List<FqWorldHit>): FqCounts {
    val sec = LinkedHashMap<String, Int>(); val mode = LinkedHashMap<String, Int>()
    for (h in hits) { sec[h.sec] = (sec[h.sec] ?: 0) + 1; for (m in h.entry.modes.keys) mode[m] = (mode[m] ?: 0) + 1 }
    return FqCounts(hits.size, sec, mode)
}
/** The first [pages] pages of a list, and how many are left after them. */
data class FqPage<T>(val shown: List<T>, val left: Int)
fun <T> worldPage(list: List<T>, pages: Int = 1, size: Int = FQ_WORLD_PAGE): FqPage<T> {
    val n = max(0, pages) * size
    return FqPage(list.take(n), max(0, list.size - n))
}

// ---- recent searches ---------------------------------------------------------------------------------------------

/** The recent searches with [q] put first (no duplicates, case blind), at most [max]. */
fun pushRecent(list: List<String>, q: String, max: Int = 8): List<String> {
    val t = q.trim(); if (t.isEmpty()) return list.take(max)
    return (listOf(t) + list.filter { it.lowercase() != t.lowercase() }).take(max)
}

/** A frequency as FQ prints it: MHz with four decimals (155.4750), kHz below 30 MHz. */
fun fmtHz(hz: Long): String {
    if (hz < 30_000_000) return "%.${if (hz % 1000 != 0L) 1 else 0}f kHz".format(java.util.Locale.US, hz / 1e3)
    return "%.4f".format(java.util.Locale.US, hz / 1e6)
}
/** A distance given in km as a stat prints it, number and unit apart: ("6.7", "km"), ("19", "km"), ("4.2", "mi"). */
fun distParts(km: Double, u: UnitSystem = UnitSystem.METRIC): Pair<String, String> {
    val v = if (u == UnitSystem.IMPERIAL) km / Units.KM_PER_MI else km
    val num = if (v < 10) "%.1f".format(java.util.Locale.US, v) else "${Math.round(v)}"
    return num to (if (u == UnitSystem.IMPERIAL) "mi" else "km")
}
/** A distance given in km as a card prints it: 0.2 km, 6.7 km, 19 km, or 0.1 mi, 4.2 mi, 12 mi. */
fun fmtKm(km: Double, u: UnitSystem = UnitSystem.METRIC): String { val (v, w) = distParts(km, u); return "$v $w" }

// ---- range: how far and how close a search looks ----------------------------------------------------------------

/** The reaches a search can be widened to past its own (km). */
val FQ_WIDE_KM = listOf(250.0, 1000.0)
/**
 * The farthest a frequency search reaches (km). Its tiles are read nearest first, FQ_SCAN_TILES at a time, and only the
 * rows near the frequency are kept; the whole world would be every tile (thousands), so there is no World step.
 */
const val FQ_FREQ_MAX_KM = 1000.0
/** The farthest an area search (a place, or around the device) reaches (km): every row in it is kept. */
const val FQ_AREA_MAX_KM = 250.0
/** New tiles read per page of a wide search. */
const val FQ_SCAN_TILES = 8
/** How close a frequency search looks (Hz past the atlas tolerance): exact, then nearby frequencies. */
val FQ_CLOSE_HZ = listOf(0L, 25_000L, 100_000L)
/** Nearby frequencies are grouped by how far they are off (Hz): within 12.5 kHz, 25 kHz, 50 kHz, 100 kHz. */
val FQ_NEAR_BANDS = listOf(FQ_NEARBY_HZ, 25_000L, 50_000L, 100_000L)
/** The miles a chip says for a step (the same radius, a round label). */
private val MI_STEP = mapOf(25.0 to 15L, 80.0 to 50L, 250.0 to 150L, 1000.0 to 600L)

/** The distance steps of a search whose own reach is [defKm]: it first, then the wider ones up to [maxKm]. */
fun distSteps(defKm: Double, maxKm: Double): List<Double> = listOf(defKm) + FQ_WIDE_KM.filter { it > defKm && it <= maxKm }
/** A distance chip: "80 km", "1,000 km", or in miles a round value for the same radius ("50 mi", "600 mi"). */
fun distLabel(km: Double, u: UnitSystem = UnitSystem.METRIC): String {
    if (u != UnitSystem.IMPERIAL) return "%,d km".format(java.util.Locale.US, Math.round(km))
    val raw = km / Units.KM_PER_MI
    val mi = MI_STEP[km] ?: if (raw < 10) max(1L, Math.round(raw)) else Math.round(raw / 5) * 5
    return "%,d mi".format(java.util.Locale.US, mi)
}
/** A closeness chip or a nearby group: "Exact", "±12.5 kHz", "±25 kHz". */
fun closeLabel(hz: Long): String {
    if (hz == 0L) return "Exact"
    val k = hz / 1e3
    return "±${if (k == floor(k)) k.toLong().toString() else k.toString()} kHz"
}

data class FqScanTile(val key: String, val minKm: Double)
/** Every tile the index has within [km] of [ref], nearest first (by the nearest point of the tile). */
fun scanTiles(ref: FqPos, km: Double, have: Set<String>): List<FqScanTile> {
    val dLat = km / 111.2; val dLon = min(180.0, km / (111.2 * max(0.05, cos(ref.lat * Math.PI / 180))))
    val y0 = max(-90, floor(ref.lat - dLat).toInt()); val y1 = min(89, floor(ref.lat + dLat).toInt())
    val x0 = floor(ref.lon - dLon).toInt(); val x1 = floor(ref.lon + dLon).toInt()
    val out = ArrayList<FqScanTile>(); val seen = HashSet<String>()
    for (y in y0..y1) for (x in x0..x1) {
        var xx = x; while (xx < -180) xx += 360; while (xx > 179) xx -= 360
        val key = "${y}_$xx"
        if (key in seen || key !in have) continue
        seen.add(key)
        val minKm = cellMinKm(ref, key, 1.0)
        if (minKm <= km) out.add(FqScanTile(key, minKm))
    }
    return out.sortedWith(compareBy<FqScanTile> { it.minKm }.thenBy { it.key })
}
/** What a wide frequency search keeps of a tile: the rows and airport channels from [lo] to [hi] (Hz). */
fun freqPart(t: FqTile, lo: Long, hi: Long): FqTile =
    FqTile(t.key, t.rows.filter { it.hz in lo..hi }, t.air.filter { it.hz in lo..hi }, 0, 0)
/** What a wide area search keeps of a tile: the rows areaRows() could list within [km] of [ref], and its airports. */
fun areaPart(t: FqTile, ref: FqPos, km: Double): FqTile = FqTile(t.key, areaRows(FqSet(listOf(t)), ref, km), t.air, 0, 0)

data class FqNearBand(val hz: Long, val agencies: List<FqAgency>)
/**
 * Agencies next to a frequency grouped by how close they come to [target]: each in the first of FQ_NEAR_BANDS (up to
 * [maxHz]) that its nearest row is within, past the atlas tolerance. Fixed before roaming, then nearest, in each.
 */
fun nearBands(list: List<FqAgency>, target: Long, maxHz: Long): List<FqNearBand> {
    val bands = FQ_NEAR_BANDS.filter { it <= max(FQ_NEARBY_HZ, maxHz) }
    val by = HashMap<Long, MutableList<FqAgency>>()
    for (a in list) {
        var off = Long.MAX_VALUE
        for (r in a.rows) off = min(off, abs(r.hz - target))
        val b = bands.firstOrNull { off <= it + ATLAS_TOL_HZ } ?: continue
        by.getOrPut(b) { ArrayList() }.add(a)
    }
    val order = compareByDescending<FqAgency> { it.fixed }.thenBy { it.km }
    return bands.filter { it in by }.map { b -> FqNearBand(b, by.getValue(b).sortedWith(order)) }
}
data class FqDetailArea(val lat: Double, val lon: Double, val km: Double, val far: Boolean)
/**
 * Where a detail card reads an agency's other rows: around [ref] as far as it is (at least FQ_NEAR_KM, at most
 * FQ_FREQ_KM), or, for one found farther out by a wide search, around its nearest row.
 */
fun detailArea(a: FqAgency, ref: FqPos): FqDetailArea {
    if (a.km + 20 <= FQ_FREQ_KM || a.rows.isEmpty()) return FqDetailArea(ref.lat, ref.lon, max(FQ_NEAR_KM, min(FQ_FREQ_KM, a.km + 20)), false)
    var best = a.rows[0]; var d = Double.POSITIVE_INFINITY
    for (r in a.rows) { val k = kmBetween(ref.lat, ref.lon, r.lat, r.lon) + (if (r.radiusKm > 0) 1e6 else 0.0); if (k < d) { d = k; best = r } }
    return FqDetailArea(best.lat, best.lon, 30.0, true)
}

