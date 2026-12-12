package com.rocketgod.mayhem.core.hfdl

import java.util.Locale

/*
 * HFDL frames above the physical layer: what a burst's octets carry, read and (for tests and tools) built.
 *
 * - An SPDU (first octet's low bit 0) is a ground station's squitter: 66 octets with its ID, the TDMA frame, the
 *   system table version and, for itself and two other stations, which of their frequencies are in use (a 20-bit mask
 *   over the system table's order). Its frame check covers the first 64 octets.
 * - An MPDU (low bit 1) is data: a header (downlink: the aircraft's ID and the ground station's; uplink: the station and
 *   each aircraft it addresses) with its own frame check, then LPDUs, each with its own check. An LPDU is a logon
 *   (carrying the aircraft's ICAO address), or unnumbered data holding an HFNPDU: ACARS (FF FF, SOH, the ACARS
 *   block), performance data or frequency data (both with the flight and the aircraft's position), or others.
 * Frame checks are the X.25 CRC (Phy.kt); nothing that fails one is believed.
 *
 * Twin of web/src/dsp/hfdl/pdu.ts (same names, same numbers). Octets are IntArrays of 0..255.
 */

/** A station a squitter reports on (the sender first): its ID, whether it is UTC synced, its frequencies in use. */
data class HfdlSqStation(val id: Int, val mask: Int, val utcSync: Boolean = true)

/** One burst's frame: a squitter or an MPDU. */
sealed interface HfdlPdu

data class HfdlSquitter(
    val gs: Int, val utcSync: Boolean, val version: Int, val change: Int, val frame: Int, val slotOffset: Int, val tableVersion: Int,
    /** The sender first, then the two other stations it reports on. */
    val stations: List<HfdlSqStation>,
) : HfdlPdu

data class HfdlPos(val lat: Double, val lon: Double)
data class HfdlProp(val gs: Int, val heard: Int, val tuned: Int)

data class HfdlNet(
    val type: Int, val name: String,
    val flight: String? = null, val pos: HfdlPos? = null, val utcS: Int? = null,
    /** Performance data: the station and frequency (index in its table) the aircraft is logged on to. */
    val gs: Int? = null, val freqIdx: Int? = null,
    /** Frequency data: per station, the frequencies (masks) the aircraft hears. */
    val prop: List<HfdlProp>? = null,
    /** ACARS: the octets after SOH (mode, registration, ... ETX). */
    val acars: List<Int>? = null,
)

data class HfdlLpdu(
    val ac: Int, val type: Int, val name: String, val icao: String? = null, val acId: Int? = null, val reason: Int? = null,
    val net: HfdlNet? = null, val ok: Boolean,
)

data class HfdlMpdu(val down: Boolean, val gs: Int, val ac: List<Int>, val lpdus: List<HfdlLpdu>, val badLpdus: Int) : HfdlPdu

private val LPDU_NAMES = mapOf(
    0x0D to "unnumbered data", 0x1D to "unnumbered ack'ed data", 0x2F to "logon denied", 0x3F to "logoff request", 0x4F to "logon resume",
    0x5F to "logon resume confirm", 0x8F to "logon request", 0x9F to "logon confirm", 0xBF to "logon request (DLS)",
)
private val NET_NAMES = mapOf(
    0xD0 to "system table", 0xD1 to "performance data", 0xD2 to "system table request", 0xD5 to "frequency data", 0xDE to "delayed echo", 0xFF to "ACARS",
)

fun lpduName(t: Int): String = LPDU_NAMES[t] ?: "LPDU %02X".format(Locale.US, t)

private fun rev8(b: Int): Int { var r = 0; for (i in 0 until 8) r = r or (((b shr i) and 1) shl (7 - i)); return r }
/** An ICAO address as an LPDU carries it (three octets, each bit reversed). */
private fun icaoOf(b: IntArray, at: Int): String = "%06X".format(Locale.US, (rev8(b[at]) shl 16) or (rev8(b[at + 1]) shl 8) or rev8(b[at + 2]))
/** A 20-bit signed coordinate in units of 180 / 0x7FFFF degrees. */
private fun coord(v: Int): Double = ((if (v and 0x80000 != 0) v - 0x100000 else v) * 180).toDouble() / 0x7FFFF
private fun ascii(b: IntArray, at: Int, n: Int): String {
    val s = StringBuilder()
    for (i in 0 until n) { val c = b[at + i] and 0x7F; s.append(if (c in 0x20 until 0x7F) c.toChar() else ' ') }
    return s.toString().trim()
}

private fun parseNet(b: IntArray): HfdlNet? {
    if (b.size < 2 || b[0] != 0xFF) return null
    val type = b[1]
    val name = NET_NAMES[type] ?: "HFNPDU ${Integer.toHexString(type).uppercase(Locale.US)}"
    var flight: String? = null; var pos: HfdlPos? = null; var utcS: Int? = null
    var gs: Int? = null; var freqIdx: Int? = null; var prop: MutableList<HfdlProp>? = null; var acars: List<Int>? = null
    if ((type == 0xD1 && b.size >= 47) || (type == 0xD5 && b.size >= 15)) {
        flight = ascii(b, 2, 6)
        val lat = coord(b[8] or (b[9] shl 8) or ((b[10] and 0xF) shl 16)); val lon = coord((b[10] shr 4) or (b[11] shl 4) or (b[12] shl 12))
        if (kotlin.math.abs(lat) <= 90 && kotlin.math.abs(lon) <= 180 && !(lat == 0.0 && lon == 0.0)) pos = HfdlPos(lat, lon)
        utcS = 2 * (b[13] or (b[14] shl 8))
        if (type == 0xD1) { gs = b[17] and 0x7F; freqIdx = b[18] }
        else {
            prop = ArrayList()
            var p = 15
            while (p + 6 <= b.size && prop.size < 6) {
                prop.add(HfdlProp(b[p] and 0x7F, b[p + 1] or (b[p + 2] shl 8) or ((b[p + 3] and 0xF) shl 16), (b[p + 3] shr 4) or (b[p + 4] shl 4) or (b[p + 5] shl 12)))
                p += 6
            }
        }
    }
    if (type == 0xFF && b.size > 3 && b[2] == 0x01) acars = b.copyOfRange(3, b.size).toList()
    return HfdlNet(type, name, flight, pos, utcS, gs, freqIdx, prop, acars)
}

private fun parseLpdu(b: IntArray, ac: Int): HfdlLpdu {
    val type = b[0]; val name = lpduName(type)
    if (b.size < 3 || !fcsOk(b, 0, b.size - 2)) return HfdlLpdu(ac, type, name, ok = false)
    val body = b.copyOfRange(0, b.size - 2)
    return when {
        (type == 0x8F || type == 0xBF || type == 0x4F) && body.size >= 4 -> HfdlLpdu(ac, type, name, icao = icaoOf(body, 1), ok = true)
        (type == 0x9F || type == 0x5F) && body.size >= 5 -> HfdlLpdu(ac, type, name, icao = icaoOf(body, 1), acId = body[4], ok = true)
        (type == 0x2F || type == 0x3F) && body.size >= 5 -> HfdlLpdu(ac, type, name, icao = icaoOf(body, 1), reason = body[4], ok = true)
        type == 0x0D || type == 0x1D -> HfdlLpdu(ac, type, name, net = parseNet(body.copyOfRange(1, body.size)), ok = true)
        else -> HfdlLpdu(ac, type, name, ok = true)
    }
}

/** One burst's octets as the frame it holds; null when its header fails its check. */
fun parseHfdlPdu(b: IntArray): HfdlPdu? {
    if (b.isEmpty()) return null
    if (b[0] and 1 == 0) {
        if (b.size < 66 || !fcsOk(b, 0, 64)) return null
        return HfdlSquitter(
            gs = b[1] and 0x7F, utcSync = b[1] and 0x80 != 0, version = (b[0] shr 2) and 3, change = b[0] shr 6,
            frame = b[2] or ((b[3] and 0xF) shl 8), slotOffset = b[3] shr 4, tableVersion = b[53] or ((b[54] and 0xF) shl 8),
            stations = listOf(
                HfdlSqStation(b[1] and 0x7F, (b[54] shr 4) or (b[55] shl 4) or (b[56] shl 12), b[1] and 0x80 != 0),
                HfdlSqStation(b[57] and 0x7F, b[58] or (b[59] shl 8) or ((b[60] and 0xF) shl 16), b[57] and 0x80 != 0),
                HfdlSqStation((b[60] shr 4) or ((b[61] and 7) shl 4), (b[61] shr 4) or (b[62] shl 4) or (b[63] shl 12), b[61] and 8 != 0),
            ).filter { it.id != 0 },
        )
    }
    val down = b[0] and 2 != 0
    // the header: per aircraft (one on a downlink), its LPDUs' lengths
    val dsts = ArrayList<Pair<Int, List<Int>>>()
    var hdr: Int; val gs: Int
    if (down) {
        val n = (b[0] shr 2) and 0xF; hdr = 6 + n
        if (b.size < hdr + 2) return null
        gs = b[1] and 0x7F
        dsts.add(b[2] to List(n) { b[6 + it] + 1 })
    } else {
        val nAc = ((b[0] shr 4) and 7) + 1; hdr = 2; gs = b[1] and 0x7F
        for (i in 0 until nAc) {
            if (b.size < hdr + 2) return null
            val ac = b[hdr]; val n = b[hdr + 1] shr 4
            if (b.size < hdr + 2 + n) return null
            val h = hdr
            dsts.add(ac to List(n) { b[h + 2 + it] + 1 })
            hdr += 2 + n
        }
        if (b.size < hdr + 2) return null
    }
    if (!fcsOk(b, 0, hdr)) return null
    val lpdus = ArrayList<HfdlLpdu>()
    var p = hdr + 2; var bad = 0
    for ((ac, lens) in dsts) for (len in lens) {
        if (p + len > b.size) { bad++; break }
        val l = parseLpdu(b.copyOfRange(p, p + len), ac)
        if (l.ok) lpdus.add(l) else bad++
        p += len
    }
    return HfdlMpdu(down, gs, dsts.map { it.first }, lpdus, bad)
}

private const val DEL = 0x7F
private const val STX = 0x02
private const val ETX = 0x03
private const val ETB = 0x17

/**
 * An ACARS block (mode, registration, ack, label, block ID, then STX and the text) as the ACARS app's message line,
 * with HFDL and the frequency in front: the same line the VDL2 receiver gives, so the same cards read it.
 */
fun hfdlAcarsLine(mhz: String, down: Boolean, raw: List<Int>): String? {
    val b = raw.map { it and 0x7F }; val n = b.size
    if (n < 12) return null
    fun ch(i: Int) = b[i].toChar()
    val mode = ch(0)
    val reg = (1..7).joinToString("") { ch(it).toString() }.trim('.', ' ')
    val ack = if (b[8] == 0x15) "NAK" else ch(8).toString()
    val label = ch(9).toString() + (if (b[10] == DEL) "d" else ch(10).toString())
    val blk = ch(11)
    var p = 12; var msn = ""; var flight = ""
    if (b[p] == STX) {
        p++
        if (down && n - p >= 11) {
            msn = (0 until 4).joinToString("") { ch(p + it).toString() }
            flight = (4 until 10).joinToString("") { ch(p + it).toString() }.trim()
            p += 10
        }
    }
    val text = StringBuilder()
    while (p < n) {
        val c = b[p++]
        if (c == ETX || c == ETB) break
        text.append(if (c in 0x20..0x7e) c.toChar() else if (c == 0x0a || c == 0x0d) ' ' else '·')
    }
    val head = "HFDL $mhz ${if (down) "↓" else "↑"} $reg  $label  blk $blk  ack $ack${if (msn.isNotEmpty()) "  #$msn $flight" else ""}${if (mode != '2') "  mode $mode" else ""}"
    val body = text.toString().trim()
    return if (body.isNotEmpty()) "$head\n$body" else head
}

// ---- building frames (tests and tools) ----
private fun withFcs(b: IntArray): IntArray { val c = hfdlFcs(b, 0, b.size); return b + intArrayOf(c and 0xFF, c shr 8) }

/** A squitter from [gs] for itself and up to two more stations (masks over each one's table order). */
fun buildSquitter(gs: Int, frame: Int, tableVersion: Int, stations: List<HfdlSqStation>): IntArray {
    val b = IntArray(64)
    val none = HfdlSqStation(0, 0)
    val s0 = stations[0]; val s1 = stations.getOrNull(1) ?: none; val s2 = stations.getOrNull(2) ?: none
    b[0] = 0 or (1 shl 2); b[1] = (gs and 0x7F) or (if (!s0.utcSync) 0 else 0x80)
    b[2] = frame and 0xFF; b[3] = (frame shr 8) and 0xF
    b[53] = tableVersion and 0xFF; b[54] = ((tableVersion shr 8) and 0xF) or ((s0.mask and 0xF) shl 4); b[55] = (s0.mask shr 4) and 0xFF; b[56] = (s0.mask shr 12) and 0xFF
    b[57] = (s1.id and 0x7F) or (if (!s1.utcSync || s1.id == 0) 0 else 0x80); b[58] = s1.mask and 0xFF; b[59] = (s1.mask shr 8) and 0xFF
    b[60] = ((s1.mask shr 16) and 0xF) or ((s2.id and 0xF) shl 4); b[61] = ((s2.id shr 4) and 7) or (if (!s2.utcSync || s2.id == 0) 0 else 8) or ((s2.mask and 0xF) shl 4)
    b[62] = (s2.mask shr 4) and 0xFF; b[63] = (s2.mask shr 12) and 0xFF
    return withFcs(b)
}

/** An LPDU: its type, body and frame check. */
fun buildLpdu(type: Int, body: IntArray): IntArray = withFcs(intArrayOf(type) + body)

/** A downlink MPDU from aircraft [ac] to station [gs]. */
fun buildDownlink(gs: Int, ac: Int, lpdus: List<IntArray>): IntArray {
    val h = withFcs(intArrayOf(1 or 2 or (lpdus.size shl 2), gs and 0x7F, ac, 0, 0, 0) + lpdus.map { it.size - 1 }.toIntArray())
    return lpdus.fold(h) { acc, l -> acc + l }
}

/** One aircraft an uplink addresses, with its LPDUs. */
data class HfdlUplinkDst(val ac: Int, val lpdus: List<IntArray>)

/** An uplink MPDU from station [gs] to each aircraft with its LPDUs. */
fun buildUplink(gs: Int, dsts: List<HfdlUplinkDst>): IntArray {
    val h = ArrayList<Int>(); h.add(((dsts.size - 1) shl 4) or 1); h.add(gs and 0x7F)
    for (d in dsts) { h.add(d.ac); h.add(d.lpdus.size shl 4); d.lpdus.forEach { h.add(it.size - 1) } }
    var out = withFcs(h.toIntArray())
    for (d in dsts) for (l in d.lpdus) out += l
    return out
}

/** Seven-bit text with the odd parity bit ACARS sends. */
private fun odd(c: Int): Int { var p = c; var x = 1; while (p != 0) { x = x xor (p and 1); p = p shr 1 }; return c or (x shl 7) }

/** ACARS in unnumbered data: FF FF, SOH, mode, registration, ack, label, block, STX (MSN and flight down), text, ETX. */
fun buildAcarsNet(
    reg: String, label: String, blk: String, down: Boolean, text: String,
    mode: String = "2", ack: String = 0x15.toChar().toString(), msn: String = "M01A", flight: String = "",
): IntArray {
    val s = mode + reg.padStart(7, '.') + ack + label + blk
    val t = (if (down) msn + flight.padEnd(6, ' ') else "") + text
    val body = (s.map { it.code } + STX + t.map { it.code } + ETX).map(::odd)
    // a block check (CRC-16, reflected 0x1021 from 0, as VHF ACARS sends it) and DEL; the receiver does not read them
    var c = 0
    for (x in body) { c = c xor x; for (k in 0 until 8) c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
    return (listOf(0xFF, 0xFF, 0x01) + body + listOf(c and 0xFF, c shr 8, DEL)).toIntArray()
}

/** Performance data: the flight, the position and the station and frequency logged on to. */
fun buildPerfData(flight: String, lat: Double, lon: Double, utcS: Int, gs: Int, freqIdx: Int): IntArray {
    val b = IntArray(47)
    b[0] = 0xFF; b[1] = 0xD1
    val f = flight.padEnd(6, ' ')
    for (i in 0 until 6) b[2 + i] = f[i].code and 0x7F
    val la = Math.round(lat * 0x7FFFF / 180).toInt() and 0xFFFFF; val lo = Math.round(lon * 0x7FFFF / 180).toInt() and 0xFFFFF
    b[8] = la and 0xFF; b[9] = (la shr 8) and 0xFF; b[10] = ((la shr 16) and 0xF) or ((lo and 0xF) shl 4); b[11] = (lo shr 4) and 0xFF; b[12] = (lo shr 12) and 0xFF
    val t = utcS / 2; b[13] = t and 0xFF; b[14] = t shr 8
    b[15] = 1; b[17] = gs and 0x7F; b[18] = freqIdx
    return b
}

/** A logon request from an aircraft (its ICAO address, hex). */
fun buildLogonRequest(icao: String): IntArray {
    val v = icao.toInt(16)
    return buildLpdu(0x8F, intArrayOf(rev8((v shr 16) and 0xFF), rev8((v shr 8) and 0xFF), rev8(v and 0xFF)))
}
