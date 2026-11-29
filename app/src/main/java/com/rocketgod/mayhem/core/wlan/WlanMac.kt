package com.rocketgod.mayhem.core.wlan

/**
 * 802.11 MAC frames as the census reads them (port of web/src/dsp/wlan/mac.ts): the frame control, the addresses, and
 * for beacons, probe responses and probe requests the information elements (SSID, channel, rates, country, vendor
 * IEs and the WPS attributes inside the Microsoft one). Data frames are only counted: a protected body is named as
 * such, never read.
 */

private val CRC_TABLE = IntArray(256).also { t ->
    for (n in 0 until 256) { var c = n; repeat(8) { c = if (c and 1 != 0) 0xEDB88320.toInt() xor (c ushr 1) else c ushr 1 }; t[n] = c }
}

/** The IEEE CRC-32 (the 802.11 FCS and zlib's crc32), over the first [end] bytes. */
fun crc32(b: ByteArray, end: Int = b.size): Long {
    var c = -1
    for (i in 0 until end) c = CRC_TABLE[(c xor b[i].toInt()) and 0xFF] xor (c ushr 8)
    return (c.inv().toLong() and 0xFFFFFFFFL)
}

/** True when the last four bytes are the CRC-32 of the rest (little-endian). */
fun fcsOk(p: ByteArray): Boolean {
    val n = p.size
    if (n < 14) return false
    val rx = (p[n - 4].toLong() and 0xFF) or ((p[n - 3].toLong() and 0xFF) shl 8) or ((p[n - 2].toLong() and 0xFF) shl 16) or ((p[n - 1].toLong() and 0xFF) shl 24)
    return crc32(p, n - 4) == rx
}

fun macStr(b: ByteArray, at: Int): String {
    val sb = StringBuilder(17)
    for (i in 0 until 6) { if (i > 0) sb.append(':'); sb.append("%02x".format(b[at + i].toInt() and 0xFF)) }
    return sb.toString()
}

/** A locally administered address (the bit a phone sets when it randomizes its MAC). */
fun isRandomMac(m: String): Boolean = (m.substring(0, 2).toInt(16) and 2) != 0
fun isGroupMac(m: String): Boolean = (m.substring(0, 2).toInt(16) and 1) != 0

private val SUBTYPE = mapOf(
    0x00 to "assoc-req", 0x01 to "assoc-resp", 0x02 to "reassoc-req", 0x03 to "reassoc-resp", 0x04 to "probe-req", 0x05 to "probe-resp", 0x06 to "timing-adv",
    0x08 to "beacon", 0x09 to "atim", 0x0A to "disassoc", 0x0B to "auth", 0x0C to "deauth", 0x0D to "action", 0x0E to "action-noack",
    0x14 to "beamform-report", 0x15 to "ndp-announce", 0x18 to "block-ack-req", 0x19 to "block-ack", 0x1A to "ps-poll", 0x1B to "rts", 0x1C to "cts", 0x1D to "ack", 0x1E to "cf-end", 0x1F to "cf-end-ack",
    0x20 to "data", 0x24 to "null", 0x28 to "qos-data", 0x2C to "qos-null",
)

class Ie(val id: Int, val data: ByteArray)

data class Wps(
    var manufacturer: String? = null, var model: String? = null, var modelNo: String? = null, var serial: String? = null,
    var deviceName: String? = null, var state: Int? = null, var deviceType: String? = null,
)

class MacFrame(
    /** 0 management, 1 control, 2 data */
    val type: Int,
    val subtype: Int,
    val name: String,
    val flags: Int,
    /** receiver (addr1) */
    val a1: String,
    val toDs: Boolean,
    val fromDs: Boolean,
    /** the body is encrypted (the Protected Frame bit) */
    val protected: Boolean,
) {
    /** transmitter (addr2), when the frame has one */
    var a2: String? = null
    /** BSSID or the third address */
    var a3: String? = null
    var ies: List<Ie>? = null
    /** beacon / probe-response capability field */
    var capability: Int? = null
    var beaconTu: Int? = null
}

private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

private fun decodeUtf8(b: ByteArray): String = String(b, Charsets.UTF_8)
private fun clean(t: String): String = t.replace(Regex("[\\x00-\\x1F\\x7F]"), "").trim()

fun parseIes(b: ByteArray, at: Int, end: Int): List<Ie> {
    val out = ArrayList<Ie>()
    var i = at
    while (i + 2 <= end) {
        val id = u8(b, i); val len = u8(b, i + 1)
        if (i + 2 + len > end) break
        out.add(Ie(id, b.copyOfRange(i + 2, i + 2 + len)))
        i += 2 + len
    }
    return out
}

/** Reads the MAC header of a frame whose FCS has been checked (the FCS is still on the end). */
fun parseMac(p: ByteArray): MacFrame? {
    if (p.size < 10) return null
    val fc = u8(p, 0) or (u8(p, 1) shl 8)
    val type = (fc shr 2) and 3; val subtype = (fc shr 4) and 15; val key = (type shl 4) or subtype
    val flags = fc shr 8
    val f = MacFrame(type, subtype, SUBTYPE[key] ?: "t${type}s$subtype", flags, macStr(p, 4), flags and 1 != 0, flags and 2 != 0, flags and 0x40 != 0)
    if (type == 1) {
        // RTS, PS-Poll, BlockAck and friends carry a transmitter address; ACK and CTS do not
        if (p.size >= 20 && subtype != 0x0C && subtype != 0x0D) f.a2 = macStr(p, 10)
        return f
    }
    if (p.size < 28) return f
    f.a2 = macStr(p, 10); f.a3 = macStr(p, 16)
    if (type == 0) {
        var body = 24
        if (flags and 0x80 != 0 && !f.protected) body += 4 // +HTC (order bit) on management frames
        val end = p.size - 4
        if (f.protected) return f
        if (subtype == 8 || subtype == 5) {
            if (end < body + 12) return f
            f.beaconTu = u8(p, body + 8) or (u8(p, body + 9) shl 8)
            f.capability = u8(p, body + 10) or (u8(p, body + 11) shl 8)
            f.ies = parseIes(p, body + 12, end)
        } else if (subtype == 4) {
            f.ies = parseIes(p, body, end)
        } else if (subtype == 0 || subtype == 2) {
            val skip = if (subtype == 0) 4 else 10
            if (end >= body + skip) f.ies = parseIes(p, body + skip, end)
        }
    }
    return f
}

private val WPS_CATEGORY = mapOf(
    1 to "computer", 2 to "input device", 3 to "printer", 4 to "camera", 5 to "storage", 6 to "network infrastructure", 7 to "display", 8 to "multimedia",
    9 to "gaming", 10 to "telephone", 11 to "audio", 12 to "docking", 255 to "other",
)
private val WPS_NET_SUB = mapOf(1 to "access point", 2 to "router", 3 to "switch", 4 to "gateway", 5 to "bridge")
private fun wpsDeviceType(v: ByteArray): String? {
    if (v.size < 8) return null
    val cat = (u8(v, 0) shl 8) or u8(v, 1); val sub = (u8(v, 6) shl 8) or u8(v, 7)
    if (cat == 0) return null
    val c = WPS_CATEGORY[cat] ?: "category $cat"
    return if (cat == 6 && WPS_NET_SUB[sub] != null) WPS_NET_SUB[sub] else c
}

/** The WPS attributes inside the Microsoft vendor IE type 4 (00:50:F2:04). */
fun parseWps(v: ByteArray): Wps {
    val out = Wps()
    var i = 4
    while (i + 4 <= v.size) {
        val t = (u8(v, i) shl 8) or u8(v, i + 1); val l = (u8(v, i + 2) shl 8) or u8(v, i + 3)
        val vv = v.copyOfRange(i + 4, minOf(v.size, i + 4 + l))
        when (t) {
            0x1021 -> out.manufacturer = clean(decodeUtf8(vv))
            0x1023 -> out.model = clean(decodeUtf8(vv))
            0x1024 -> out.modelNo = clean(decodeUtf8(vv))
            0x1042 -> out.serial = clean(decodeUtf8(vv))
            0x1011 -> out.deviceName = clean(decodeUtf8(vv))
            0x1044 -> out.state = if (vv.isNotEmpty()) u8(vv, 0) else null
            0x1054 -> out.deviceType = wpsDeviceType(vv)
        }
        i += 4 + l
    }
    return out
}

fun hex(b: ByteArray, at: Int = 0, n: Int = b.size - at): String {
    val sb = StringBuilder()
    var i = at
    while (i < at + n && i < b.size) { sb.append("%02x".format(u8(b, i))); i++ }
    return sb.toString()
}

/** The company behind a vendor-specific IE's OUI (the ones routers and phones put in beacons and probes). */
val VENDOR_IE = mapOf(
    "0050f2" to "Microsoft (WPA/WMM/WPS)", "00904c" to "Broadcom (Epigram)", "001018" to "Broadcom", "00037f" to "Atheros", "506f9a" to "Wi-Fi Alliance",
    "8cfdf0" to "Qualcomm", "000c43" to "MediaTek (Ralink)", "00e04c" to "Realtek", "f4f5e8" to "Google", "0017f2" to "Apple", "0000f0" to "Samsung",
    "00a040" to "Apple", "00146c" to "Netgear", "000ce7" to "MediaTek", "001d0f" to "TP-Link", "00e0fc" to "Huawei", "0013ef" to "Kingjon",
    "00156d" to "Ubiquiti", "0024e2" to "Hasegawa", "0026ff" to "BlackBerry", "000b86" to "Aruba", "004096" to "Cisco", "00000c" to "Cisco",
    "001977" to "Aerohive", "506f9a04" to "Wi-Fi Alliance", "00119a" to "Alcatel-Lucent", "002686" to "Quantenna", "0003a0" to "Cisco Meraki",
    "18fe34" to "Espressif", "2c3ae8" to "Espressif", "00117f" to "Sony", "000393" to "Apple", "001c57" to "Cisco", "0009c8" to "Sinbon",
)

/** Names a vendor IE by its OUI and, for the well-known ones, its type. */
fun vendorIeName(v: ByteArray): String {
    if (v.size < 3) return "vendor"
    val oui = hex(v, 0, 3); val t = if (v.size > 3) u8(v, 3) else -1
    if (oui == "0050f2") return when (t) { 1 -> "WPA"; 2 -> "WMM"; 4 -> "WPS"; else -> "Microsoft" }
    if (oui == "506f9a") return when (t) { 9 -> "Wi-Fi Direct"; 10 -> "Wi-Fi Display"; 0x10 -> "Hotspot 2.0"; 0x1c -> "OWE transition"; 0x1a -> "Wi-Fi Aware"; 0x1b -> "Multi-AP (EasyMesh)"; else -> "Wi-Fi Alliance" }
    return VENDOR_IE[oui] ?: oui.chunked(2).joinToString(":")
}

/** Rates in a Supported Rates / Extended Supported Rates IE, in Mbps (basic rates included). */
fun rates(v: ByteArray): List<Double> {
    val out = ArrayList<Double>()
    for (x in v) { val r = (x.toInt() and 0x7F) / 2.0; if (r != 0.0 && r != 63.5) out.add(r) }
    return out
}

private val AKM = mapOf(1 to "802.1X", 2 to "PSK", 3 to "FT-802.1X", 4 to "FT-PSK", 5 to "802.1X-SHA256", 6 to "PSK-SHA256", 8 to "SAE", 9 to "FT-SAE", 12 to "802.1X-Suite-B", 18 to "OWE", 24 to "SAE-EXT")

/** The security a network advertises: Open, WEP, WPA, WPA2-PSK, WPA3-SAE, Enterprise, OWE... */
fun security(f: MacFrame): String {
    val rsn = f.ies?.firstOrNull { it.id == 48 }?.data
    val wpa = f.ies?.any { it.id == 221 && it.data.size >= 4 && hex(it.data, 0, 3) == "0050f2" && u8(it.data, 3) == 1 } == true
    val privacy = ((f.capability ?: 0) and 0x10) != 0
    if (rsn != null && rsn.size >= 8) {
        val nPair = u8(rsn, 6) or (u8(rsn, 7) shl 8)
        val at = 8 + 4 * nPair
        val akms = ArrayList<String>()
        if (rsn.size >= at + 2) {
            val nAkm = u8(rsn, at) or (u8(rsn, at + 1) shl 8)
            var k = 0
            while (k < nAkm && at + 2 + 4 * k + 4 <= rsn.size) { val s = u8(rsn, at + 2 + 4 * k + 3); akms.add(AKM[s] ?: "AKM $s"); k++ }
        }
        val sae = akms.any { "SAE" in it }; val psk = akms.any { "PSK" in it }; val ent = akms.any { "802.1X" in it }; val owe = "OWE" in akms
        if (owe) return "OWE"
        if (sae && psk) return "WPA2/WPA3"
        if (sae) return "WPA3"
        if (ent) return if (akms.any { "Suite-B" in it || "SHA256" in it }) "WPA3-Enterprise" else "WPA2-Enterprise"
        return if (wpa) "WPA/WPA2" else "WPA2"
    }
    if (wpa) return "WPA"
    return if (privacy) "WEP" else "Open"
}

/** What a beacon says about its PHY: 802.11b/g/n/ac/ax and the channel width. */
fun phyGen(f: MacFrame): String {
    val ies = f.ies ?: emptyList()
    fun has(id: Int) = ies.any { it.id == id }
    fun ext(t: Int) = ies.any { it.id == 255 && it.data.isNotEmpty() && u8(it.data, 0) == t }
    if (ext(106) || ext(108)) return "Wi-Fi 7"
    if (ext(35) || ext(36)) return "Wi-Fi 6"
    if (has(191)) return "Wi-Fi 5"
    if (has(45)) return "Wi-Fi 4"
    val r = ies.filter { it.id == 1 || it.id == 50 }.flatMap { rates(it.data) }
    return if (r.any { it > 11 }) "802.11g" else "802.11b"
}

/** Probe request SSID, or "" for a wildcard probe; null when the frame has no SSID element. */
fun ssidOf(f: MacFrame): String? = f.ies?.firstOrNull { it.id == 0 }?.let { clean(decodeUtf8(it.data)) }
