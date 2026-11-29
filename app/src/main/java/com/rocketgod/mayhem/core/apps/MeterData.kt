package com.rocketgod.mayhem.core.apps

import com.rocketgod.mayhem.core.r433.R433Data
import com.rocketgod.mayhem.core.r433.fmtValue
import com.rocketgod.mayhem.core.r433.jsStr

/*
 * Every utility-meter reading, whichever receiver heard it, put into one shape for the Utility Meters app: who made
 * the meter, what it measures, its register and the unit that register counts in (where the frame says), and every
 * other field the frame carries, named in plain words. The readings come from the rtl_433 meter decoders (run on each
 * burst the meter finder isolates) and from the app's own chip-level ERT / R900 receiver, which hands its packets to
 * the same decoders so both paths read the same fields. Twin of web/src/dsp/meter-data.ts.
 */

class MeterReading(
    /** The card this reading belongs to: protocol family and meter id. */
    val key: String,
    /** The meter id as shown. */
    val id: String,
    /** A numeric form of the id, for sorting and the existing device table. */
    val num: Long,
    val protocol: String,
    val maker: String,
    /** electric, gas, water, heat, or what the frame names. */
    val commodity: String,
    /** The main register, or null when the frame has none. */
    val cons: Double?,
    /** What the register counts in, when the frame says; "" for a bare register count. */
    val unit: String,
    val fields: List<Pair<String, String>>,
    /** The interval history some meters send (Itron IDM), oldest last as sent. */
    val intervals: List<Int>?,
    val intervalNote: String,
    /** The interval counter that ticks with each new interval (IDM), to work out the interval length. */
    val intervalCount: Int?,
    /** The frame as received, hex. */
    val raw: String,
)

/** ERT type nibble to commodity (rtl_433's table; the values were assigned over decades of product lines). */
fun ertCommodity(t: Int): String = when (t and 0x0f) {
    4, 5, 7, 8 -> "electric"
    0, 1, 2, 9, 12 -> "gas"
    3, 11, 13 -> "water"
    else -> "unknown"
}

/** R900 "days" bands: no use, leak. */
private val R900_DAYS = arrayOf("none", "1-2 days", "3-7 days", "8-14 days", "15-21 days", "22-34 days", "35 days or more", "code 7")
private const val REGISTER_NOTE = "register count (the utility holds the multiplier, so the unit is not on the air)"

/** JavaScript's Number(): a number as is, a numeric string parsed, anything else NaN. */
private val NUMERIC = Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?$")
private val HEXNUM = Regex("^0[xX][0-9a-fA-F]+$")
internal fun jsNumber(v: Any?): Double = when (v) {
    null -> Double.NaN
    is Number -> v.toDouble()
    is Boolean -> if (v) 1.0 else 0.0
    is String -> {
        val t = v.trim()
        if (t.isEmpty()) 0.0
        else if (NUMERIC.matches(t)) t.toDouble()
        else if (HEXNUM.matches(t)) java.math.BigInteger(t.substring(2), 16).toDouble()
        else Double.NaN
    }
    else -> Double.NaN
}

/** JavaScript's truthiness of Number(v): nonzero and not NaN. */
private fun truthy(v: Any?): Boolean { val x = jsNumber(v); return x != 0.0 && !x.isNaN() }

/** A value as the web app's String() writes it (an array joined with spaces). */
private fun str(v: Any?): String = when (v) {
    null -> "undefined"
    is List<*> -> v.joinToString(" ") { if (it is Double) jsStr(it) else fmtValue(it) }
    is Double -> jsStr(v)
    else -> fmtValue(v)
}
private fun yes(v: Any?) = if (truthy(v)) "yes" else "no"
private fun hexId(v: Any?): String = when (v) {
    is Int, is Long -> java.lang.Long.toHexString((v as Number).toLong()).uppercase()
    else -> str(v)
}
/** A small band index (JavaScript's `Number(x) & n`, NaN reading as 0). */
private fun band(v: Any?, mask: Int): Int { val x = jsNumber(v); return if (x.isNaN() || x.isInfinite()) 0 else (x.toLong().toInt() and mask) }

/** A key as the detail panel shows it: ApplicationVersion -> APPLICATION VERSION, last_yr_heating -> LAST YR HEATING. */
fun fieldName(k: String): String =
    k.replace("_", " ").replace(CAMEL, "$1 $2").replace(ACRONYM, "$1 $2").uppercase()

private val HIDDEN = setOf("model", "type", "mic", "protocol", "raw", "id")
private val WMBUS_REGISTER = Regex("^(Volume|Energy|Heat cost allocator units)(:| \\(tariff)")
private val WMBUS_VALUE = Regex(": (-?[0-9.]+) ?(.*)$")
private val HEATING = Regex("heat|cooling|steam")
private val CAMEL = Regex("([a-z])([A-Z])")
private val ACRONYM = Regex("([A-Z]+)([A-Z][a-z])")

/** A rtl_433 meter decoder's reading in the app's shape. Null for a model this app does not treat as a meter. */
fun meterReading(d: R433Data): MeterReading? {
    val model = d["model"]?.toString() ?: ""
    val f = ArrayList<Pair<String, String>>()
    val used = HashSet<String>()
    fun has(key: String) = d[key] != null
    fun put(name: String, key: String?, value: (() -> String)? = null) {
        if (key != null) { if (!has(key)) return; used.add(key) }
        f.add(name to (value?.invoke() ?: if (key != null) str(d[key]) else ""))
    }
    var protocol = model; var maker = ""; var commodity = "unknown"; var cons: Double? = null; var unit = ""; var family = model
    var intervals: List<Int>? = null; var intervalNote = ""; var intervalCount: Int? = null
    val id = if (d["id"] != null) str(d["id"]) else ""
    when (model) {
        "ERT-SCM" -> {
            protocol = "Itron ERT SCM"; maker = "Itron"; family = "ert"
            commodity = ertCommodity(band(d["ert_type"], 0x7fffffff)); cons = jsNumber(d["consumption_data"]); used.add("consumption_data")
            val c = commodity
            put("ERT TYPE", "ert_type") { "${str(d["ert_type"])} ($c)" }
            put("PHYSICAL TAMPER", "physical_tamper") { str(d["physical_tamper"]) + if (truthy(d["physical_tamper"])) " (the meter has been moved or opened)" else " (none)" }
            put("ENCODER TAMPER", "encoder_tamper") { str(d["encoder_tamper"]) + if (truthy(d["encoder_tamper"])) " (the register encoder reported tampering)" else " (none)" }
            unit = ""
        }
        "SCMplus" -> {
            protocol = "Itron ERT SCM+"; maker = "Itron"; family = "ert"
            commodity = (d["MeterType"]?.let { str(it) } ?: "unknown").lowercase(); cons = jsNumber(d["Consumption"]); used.add("Consumption"); used.add("MeterType")
            val c = commodity
            put("ENDPOINT TYPE", "EndpointType") { "${str(d["EndpointType"])} ($c)" }
            put("PROTOCOL ID", "ProtocolID")
            put("TAMPER FLAGS", "Tamper")
            put("PACKET CRC", "PacketCRC")
            used.add("EndpointID")
        }
        "IDM", "NETIDM" -> {
            val net = model == "NETIDM"
            protocol = if (net) "Itron ERT IDM (net meter)" else "Itron ERT IDM"; maker = "Itron"; family = "ert"
            commodity = (d["MeterType"]?.let { str(it) } ?: "unknown").lowercase(); used.add("MeterType")
            cons = jsNumber(if (net) d["LastConsumptionNet"] else d["LastConsumptionCount"]); used.add(if (net) "LastConsumptionNet" else "LastConsumptionCount")
            val c = commodity
            put("ERT TYPE", "ERTType") { "${str(d["ERTType"])} ($c)" }
            used.add("ERTSerialNumber")
            put("PACKET TYPE", "PacketTypeID"); put("PACKET LENGTH", "PacketLength"); put("APPLICATION VERSION", "ApplicationVersion")
            put("INTERVAL COUNTER", "ConsumptionIntervalCount") { "${str(d["ConsumptionIntervalCount"])} (steps once each interval, wraps at 255)" }
            put("PROGRAMMING STATE", "ModuleProgrammingState")
            put("TAMPER COUNTERS", "TamperCounters")
            if (net) {
                put("LAST GENERATION COUNT", "LastGenerationCount") { "${str(d["LastGenerationCount"])} (energy sent back to the grid)" }
                put("UNKNOWN 1", "Unknown_field_1"); put("UNKNOWN 2", "Unknown_field_2")
            } else {
                put("ASYNCHRONOUS COUNTERS", "AsynchronousCounters")
                put("POWER OUTAGE FLAGS", "PowerOutageFlags")
            }
            put("TRANSMIT TIME OFFSET", "TransmitTimeOffset")
            put("METER ID CRC", "MeterIdCRC"); put("PACKET CRC", "PacketCRC")
            val ic = jsNumber(d["ConsumptionIntervalCount"])
            intervalCount = if (ic.isNaN()) null else ic.toInt()
            val iv = d["DifferentialConsumptionIntervals"]
            if (iv is List<*>) {
                intervals = iv.map { (it as Number).toInt() }
                intervalNote = "${intervals.size} intervals of use, newest first (${if (net) "14" else "9"}-bit counts per interval)"
                used.add("DifferentialConsumptionIntervals")
            }
        }
        "Neptune-R900", "Neptune-R900BCD" -> {
            protocol = "Neptune R900"; maker = "Neptune"; family = "r900"; commodity = "water"
            cons = jsNumber(d["consumption"]); used.add("consumption")
            if (model == "Neptune-R900BCD") put("REGISTER", null) { "packed decimal (T-10 and similar)" }
            put("LEAK", "leak") { "${R900_DAYS[band(d["leak"], 7)]} of leaking in the last 35 days" }
            put("LEAKING NOW", "leaknow") { arrayOf("no", "intermittent in the last 24 h", "continuous: water used in every 15-minute interval of the last 24 h", "code 3")[band(d["leaknow"], 3)] }
            put("BACKFLOW", "backflow") { "${arrayOf("none", "low", "high", "code 3")[band(d["backflow"], 3)]} (last 35 days)" }
            put("NO USE", "nouse") { "${R900_DAYS[band(d["nouse"], 7)]} without use in the last 35 days" }
            put("METER TYPE", "metertype")
            put("UNKNOWN", null) { "${str(d["unkn1"])} · ${str(d["unkn2"])} · ${str(d["extra"])}" }; used.add("unkn1"); used.add("unkn2"); used.add("extra")
        }
        "Badger-ORION" -> {
            protocol = "Badger ORION"; maker = "Badger Meter"; family = "orion"; commodity = "water"
            cons = jsNumber(d["volume_gal"]); unit = "gal"; used.add("volume_gal")
            put("FLAGS 1", "flags_1"); put("FLAGS 2", "flags_2")
        }
        "Orion-Endpoint" -> {
            protocol = "Badger ORION endpoint"; maker = "Badger Meter"; family = "orionep"; commodity = "water"
            cons = jsNumber(d["reading"]); used.add("reading")
            put("ENDPOINT MODEL", "endpoint_model")
            put("LEAKING", "leaking") { yes(d["leaking"]) }
            put("DAILY READING", "daily_reading")
            put("FLAGS 1", "flags_1") { hexId(d["flags_1"]) }; put("FLAGS 2", "flags_2") { hexId(d["flags_2"]) }
        }
        "AradMsMeter-Dialog3G" -> {
            protocol = "Arad / Master Meter Dialog3G"; maker = "Master Meter"; family = "dialog3g"; commodity = "water"
            cons = jsNumber(d["volume"]); unit = d["unit"]?.let { str(it) } ?: ""; used.add("volume"); used.add("unit")
            val u = unit
            put("LEAKING", "leaking") { yes(d["leaking"]) }
            put("GEAR", "gear") { "${str(d["gear"])} $u a count" }
            put("UID", "uid"); put("FLAGS 1", "flags1"); put("FLAGS 2", "flags2")
            put("BITS CORRECTED", "corrections")
        }
        "ApatorMetra-ERM30", "ApatorMetra-EITN30" -> {
            val heat = model.endsWith("EITN30")
            protocol = if (heat) "Apator Metra E-ITN 30" else "Apator Metra E-RM 30"; maker = "Apator"; family = "apator"
            commodity = if (heat) "heat" else "water"
            if (heat) { cons = jsNumber(d["current_heating"]); used.add("current_heating"); put("LAST YEAR", "last_yr_heating"); unit = "units" }
            else { cons = jsNumber(d["volume_m3"]); unit = "m³"; used.add("volume_m3") }
            put("DATE", "date")
        }
        "Wireless-MBus", "KNX-RF" -> {
            protocol = if (model == "KNX-RF") "KNX-RF" else "Wireless M-Bus mode ${d["mode"]?.let { str(it) } ?: "?"}"
            maker = d["manufacturer"]?.let { str(it) } ?: ""; family = "wmbus"
            val t = (d["device_type_string"]?.let { str(it) } ?: "").lowercase()
            commodity = if (t.contains("electric")) "electric" else if (t.contains("gas")) "gas" else if (t.contains("water")) "water"
                else if (HEATING.containsMatchIn(t)) "heat" else t.ifEmpty { "unknown" }
            put("MANUFACTURER", "manufacturer") { d["manufacturer"]?.let { str(it) } ?: "" }
            put("DEVICE TYPE", "device_type") {
                val s = d["device_type_string"]?.let { str(it) } ?: ""
                "${str(d["device_type"])} (${s.ifEmpty { "unlisted" }})"
            }
            used.add("device_type_string")
            put("VERSION", "version")
            if (truthy(d["payload_encrypted"])) put("PAYLOAD", "payload_encrypted") { "encrypted (AES with the meter's own key): not read" }
            val recs = d["records"]
            if (recs is List<*>) {
                used.add("records")
                for (r0 in recs) {
                    val r = r0.toString()
                    val i = r.indexOf(": ")
                    f.add((if (i >= 0) r.substring(0, i) else r.dropLast(1)).uppercase() to (if (i >= 0) r.substring(i + 2) else r.drop(1)))
                    // the first plain volume or energy record is the register
                    if (cons == null && WMBUS_REGISTER.containsMatchIn(r) && !r.contains("stored")) {
                        val m = WMBUS_VALUE.find(r)
                        if (m != null) { cons = jsNumber(m.groupValues[1]); unit = m.groupValues[2] }
                    }
                }
            }
        }
        "RADIAN" -> { protocol = "RADIAN"; maker = "Itron / Sappel"; family = "radian" }
        else -> return null
    }
    for ((k, v) in d) if (k !in HIDDEN && k !in used && v != null && v != "") f.add(fieldName(k) to str(v))
    if (cons != null && unit.isEmpty()) f.add(0, "UNITS" to REGISTER_NOTE)
    val raw = d["raw"] as? String ?: ""
    var num = jsNumber(id)
    val numU: Long
    if (!num.isFinite()) {
        var h = 0L
        for (c in id) h = (h * 31 + c.code) and 0xFFFF_FFFFL
        numU = h
    } else {
        // JavaScript's `>>> 0`: toward zero, then modulo 2^32
        num = if (num < 0) kotlin.math.ceil(num) else kotlin.math.floor(num)
        var m = num % 4294967296.0
        if (m < 0) m += 4294967296.0
        numU = m.toLong()
    }
    val c = cons
    return MeterReading("$family/$id", id, numU, protocol, maker, commodity, if (c != null && c.isFinite()) c else null, unit, f,
        intervals, intervalNote, intervalCount, raw)
}

/**
 * The rtl_433 meter protocols the Utility Meters app runs on every burst. Gridstream and Neptune R900 have their own
 * receivers there (Gridstream's reads more of the frame; R900's checks the Reed-Solomon parity rtl_433 skips).
 */
val METER_PROTOCOLS: Set<Int> = linkedSetOf(
    149, 154, 160, 161,          // Itron ERT SCM, SCM+, IDM, NetIDM
    223, 282, 290,               // Badger ORION, ORION endpoint (2014, 2020)
    260,                         // Arad / Master Meter Dialog3G
    104, 105, 238, 106, 107,     // wireless M-Bus modes C/T, S, T downlink, R, F
    277, 296,                    // Apator Metra water, heat
    379,                         // RADIAN
)
