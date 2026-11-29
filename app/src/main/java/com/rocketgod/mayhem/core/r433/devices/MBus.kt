package com.rocketgod.mayhem.core.r433.devices

import com.rocketgod.mayhem.core.r433.*
import kotlin.math.max
import kotlin.math.min

/*
 * Wireless M-Bus (EN 13757-4) in modes C, T, S, R and F, and the RADIAN meter that wraps a wired M-Bus
 * telegram. Headers are decoded, the payload reported as hex, the data records of a telegram in the clear read
 * (EN 13757-3), and an encrypted payload flagged as such.
 *
 * Ported from rtl_433 (GPL-2.0-or-later): m_bus.c, radian.c. Twin of web/src/dsp/r433/devices/mbus.ts.
 */

private const val BLOCK1A_SIZE = 12
private const val BLOCK1B_SIZE = 10
private const val BLOCK2B_SIZE = 118
private const val BUF_SIZE = 512

private fun hex2(v: Int) = hexUp(v and 0xff, 2)
private fun hex4(v: Int) = hexUp(v and 0xffff, 4)
private fun hexN(m: UBytes, n: Int) = hexBytes(m, min(n, m.size))
/** Serial numbers travel as BCD, two digits to the byte. */
private fun bcd2int(b: Int) = (b shr 4) * 10 + (b and 0x0f)

/** A byte that need not be byte-aligned. */
private fun byteAt(m: UBytes, off: Int): Int {
    val i = off shr 3; val s = off and 7
    if (s == 0) return m[i]
    return (((m[i] shl 8) or m[i + 1]) shr (8 - s)) and 0xff
}

/** Three letters packed five bits each, offset from '@'. */
private fun manufDecode(f: Int) = String(charArrayOf((((f shr 10) and 0x1f) + 0x40).toChar(), (((f shr 5) and 0x1f) + 0x40).toChar(), ((f and 0x1f) + 0x40).toChar()))

private fun deviceTypeStr(t: Int): String = when (t) {
    0x00 -> "Other"; 0x01 -> "Oil"; 0x02 -> "Electricity"; 0x03 -> "Gas"; 0x04 -> "Heat"; 0x05 -> "Steam"
    0x06 -> "Warm Water"; 0x07 -> "Water"; 0x08 -> "Heat Cost Allocator"; 0x09 -> "Compressed Air"
    0x0a, 0x0b -> "Cooling load meter"; 0x0c -> "Heat"; 0x0d -> "Heat/Cooling load meter"; 0x0e -> "Bus/System component"
    0x0f -> "Unknown"; 0x15 -> "Hot Water"; 0x16 -> "Cold Water"; 0x17 -> "Hot/Cold Water meter"; 0x18 -> "Pressure"
    0x19 -> "A/D Converter"; 0x1a -> "Smoke detector"; 0x1b -> "Room sensor"; 0x1c -> "Gas detector"
    0x20 -> "Breaker (electricity)"; 0x21 -> "Valve (gas or water)"; 0x25 -> "Customer unit (display device)"
    0x28 -> "Waste water meter"; 0x29 -> "Garbage"; 0x2a -> "Carbon dioxide"; 0x31 -> "Communication controller"
    0x32 -> "Unidirectional repeater"; 0x33 -> "Bidirectional repeater"; 0x36 -> "Radio converter (system side)"
    0x37 -> "Radio converter (meter side)"
    else -> ""
}

/** Mode T: each nibble travels as six bits with exactly three set; anything else cannot legally have been sent. */
private fun decode3of6(byte: Int): Int = when (byte) {
    22 -> 0x00; 13 -> 0x01; 14 -> 0x02; 11 -> 0x03; 28 -> 0x04; 25 -> 0x05; 26 -> 0x06; 19 -> 0x07
    44 -> 0x08; 37 -> 0x09; 38 -> 0x0a; 35 -> 0x0b; 52 -> 0x0c; 49 -> 0x0d; 50 -> 0x0e; 41 -> 0x0f
    else -> 0xf0
}

/**
 * A bad symbol becomes a zero nibble rather than abandoning the frame: the per-block CRC is the real arbiter.
 * Returns how many bytes decoded cleanly before the first bad symbol.
 */
private fun decode3of6Buffer(bits: UBytes, bitOffset: Int, out: UBytes, numBytes: Int): Int {
    var contiguous = -1
    val n = min(numBytes, out.size)
    for (i in 0 until n) {
        val hi = decode3of6(byteAt(bits, i * 12 + bitOffset) shr 2)
        var lo = decode3of6(byteAt(bits, i * 12 + bitOffset + 6) shr 2)
        if (hi > 0x0f || lo > 0x0f) { lo = lo and 0x0f; if (contiguous < 0) contiguous = i }
        out[i] = ((hi shl 4) or lo) and 0xff
    }
    return if (contiguous < 0) n else contiguous
}

/** Every block carries its own CRC: the M-Bus polynomial, complemented, stored big-endian. */
private fun crcValid(b: UBytes, at: Int, n: Int): Boolean {
    if (n < 0 || at + n + 1 >= b.size) return false
    val calc = crc16(b, n, 0x3d65, 0, at).inv() and 0xffff
    return calc == (((b[at + n] shl 8) or b[at + n + 1]) and 0xffff)
}

private class MBusData { var length = 0; val data = UBytes(BUF_SIZE) }

private class Block2 {
    var ci = 0; var ac = 0; var st = 0; var cw = 0; var plOffset = 0
    var ellCi = 0; var ellCc = 0; var ellAcc = 0; var ellSecMode = 0
    var knxCtrl = 0; var src = 0; var dst = 0; var lNpci = 0; var tpci = 0; var apci = 0
    var qdsWalkBy = 0
}

private class Block1 {
    var l = 0; var c = 0; var mStr = ""; var aId = 0; var aVersion = 0; var aDevType = 0
    var knxMode = false; val knxSn = UBytes(6); val block2 = Block2()
    /** Format B keeps its last CRC on the end of the telegram. */
    var fmtB = false
}

/** The extended link layer's sub-header length by its control byte; negative means this is not one. */
private fun ellLen(ci: Int) = when (ci) { 0x8c -> 2; 0x8d -> 8; 0x8e -> 10; 0x8f -> 16; else -> -1 }

/**
 * Step over the optional layers in front of the payload (extended link, authentication, transport). Each names
 * its own length, so they are skipped without decoding. An encrypted layer stops the walk with plOffset zero,
 * which tells the caller not to read records from it.
 */
private fun parseCi(b: UBytes, at: Int, remaining: Int, plBase: Int, b2: Block2, depth: Int = 0) {
    if (remaining < 1 || depth > 4) return
    b2.ci = b[at]
    val el = ellLen(b2.ci)
    if (el >= 0) {
        if (remaining < 1 + el) return
        b2.ellCi = b2.ci
        b2.ellCc = b[at + 1]
        b2.ellAcc = b[at + 2]
        b2.ellSecMode = if (b2.ci == 0x8d || b2.ci == 0x8f) {
            val snOff = if (b2.ci == 0x8f) 11 else 3
            val sn = b[at + snOff] or (b[at + snOff + 1] shl 8) or (b[at + snOff + 2] shl 16) or (b[at + snOff + 3] shl 24)
            (sn ushr 29) and 0x7
        } else 0
        if (b2.ellSecMode != 0) return
        parseCi(b, at + 1 + el, remaining - 1 - el, plBase + 1 + el, b2, depth + 1)
        return
    }
    if (b2.ci == 0x90) {
        if (remaining < 2) return
        val aflLen = b[at + 1]
        if (remaining < 2 + aflLen) return
        parseCi(b, at + 2 + aflLen, remaining - 2 - aflLen, plBase + 2 + aflLen, b2, depth + 1)
        return
    }
    when (b2.ci) {
        0x7a -> { b2.ac = b[at + 1]; b2.st = b[at + 2]; b2.cw = ((b[at + 4] shl 8) or b[at + 3]) and 0xffff; b2.plOffset = plBase + 5 }
        0x72 -> { b2.ac = b[at + 9]; b2.st = b[at + 10]; b2.cw = ((b[at + 12] shl 8) or b[at + 11]) and 0xffff; b2.plOffset = plBase + 13 }
        0x78 -> b2.plOffset = plBase + 1
    }
    // Qundis walk-by reuses that control byte with a fixed layout of its own.
    if (b2.ci == 0x78 && b[at + 1] == 0x0d && b[at + 2] == 0xff && b[at + 3] == 0x5f && b[at + 4] == 0x35) {
        b2.ac = b[at + 7]; b2.st = b[at + 5]; b2.cw = ((b[at + 9] shl 8) or b[at + 8]) and 0xffff
        b2.plOffset = plBase + 1
        b2.qdsWalkBy = 1
    }
}

private fun parseBlock2(inp: MBusData, b1: Block1, block1Size: Int, plBase: Int) {
    val b = inp.data
    val b2 = b1.block2
    if (b1.knxMode) {
        b2.knxCtrl = b[block1Size]
        b2.src = ((b[block1Size + 1] shl 8) or b[block1Size + 2]) and 0xffff
        b2.dst = ((b[block1Size + 3] shl 8) or b[block1Size + 4]) and 0xffff
        b2.lNpci = b[block1Size + 5]; b2.tpci = b[block1Size + 6]; b2.apci = b[block1Size + 7]
    } else {
        parseCi(b, block1Size, if (inp.length > block1Size) inp.length - block1Size else 0, plBase, b2)
    }
}

private fun readIdentity(d: UBytes, b1: Block1) {
    b1.mStr = manufDecode(((d[3] shl 8) or d[2]) and 0xffff)
    b1.aId = bcd2int(d[7]) * 1000000 + bcd2int(d[6]) * 10000 + bcd2int(d[5]) * 100 + bcd2int(d[4])
    b1.aVersion = d[8]
    b1.aDevType = d[9]
}

/** Format A: block 1, then sixteen-byte data blocks each closed by a CRC, which is dropped as they are joined. */
private fun decodeFormatA(inp: MBusData, out: MBusData, b1: Block1): Boolean {
    val d = inp.data
    b1.l = d[0]; b1.c = d[1]
    // KNX-RF puts fixed values where the manufacturer would be, and a six-byte serial after it.
    if (d[2] == 0xff && d[3] == 0x03) { b1.knxMode = true; b1.knxSn.setAll(d.sub(4, 10)) } else readIdentity(d, b1)
    out.length = b1.l - 9 + BLOCK1A_SIZE - 2
    if (!crcValid(d, 0, 10)) return false
    val numDataBlocks = Math.floorDiv(b1.l - 9 + 15, 16)
    if (b1.l < 9 || (b1.l - 9) + numDataBlocks * 2 > inp.length - BLOCK1A_SIZE) return false
    out.data.setAll(d.sub(0, BLOCK1A_SIZE - 2), 0)
    for (n in 0 until numDataBlocks) {
        val inAt = BLOCK1A_SIZE + n * 18
        val outAt = n * 16 + BLOCK1A_SIZE - 2
        val blockSize = min(b1.l - 9 - n * 16, 16) + 2
        if (blockSize < 2 || outAt + blockSize > BUF_SIZE) return false
        if (!crcValid(d, inAt, blockSize - 2)) return false
        out.data.setAll(d.sub(inAt, inAt + blockSize), outAt)
    }
    parseBlock2(inp, b1, BLOCK1A_SIZE, BLOCK1A_SIZE - 2)
    return true
}

/** Format B: one CRC over blocks 1 and 2 together, and a third block for long telegrams. */
private fun decodeFormatB(inp: MBusData, out: MBusData, b1: Block1): Boolean {
    val d = inp.data
    b1.l = d[0]; b1.c = d[1]
    b1.fmtB = true
    readIdentity(d, b1)
    out.length = b1.l - (9 + 2) + BLOCK1B_SIZE - 2
    if (b1.l < 12 || b1.l + 1 > inp.length) return false
    if (!crcValid(d, 0, min(b1.l - 1, (BLOCK1B_SIZE + BLOCK2B_SIZE) - 2))) return false
    val take = min(b1.l - 11, BLOCK2B_SIZE - 2) + BLOCK1B_SIZE
    out.data.setAll(d.sub(0, max(0, min(take, BUF_SIZE))), 0)
    val lOffset = BLOCK1B_SIZE + BLOCK2B_SIZE - 1
    if (b1.l > lOffset + 2) {
        val n = b1.l - lOffset - 2
        if (!crcValid(d, BLOCK1B_SIZE + BLOCK2B_SIZE, n)) return false
        out.data.setAll(d.sub(BLOCK2B_SIZE, BLOCK2B_SIZE + n), BLOCK2B_SIZE - 2)
        out.length -= 2
    }
    out.length += 2                                      // keep the final CRC, so a decrypting tool can check it
    parseBlock2(inp, b1, BLOCK1B_SIZE, BLOCK1B_SIZE)
    return true
}

/** One data record of a wireless M-Bus telegram: what it measures, its value and unit. */
data class MBusRecord(val name: String, val value: String, val unit: String)

private val FUNC = arrayOf("", "maximum ", "minimum ", "error-state ")

/** A number scaled by a power of ten, without float noise (12.300000000000001). */
private fun scaled(v: Double, e: Int): String {
    if (e >= 0) return jsStr(v * Math.pow(10.0, e.toDouble()))
    val s = fixed(v / Math.pow(10.0, (-e).toDouble()), -e)
    return if (s.contains('.')) s.trimEnd('0').removeSuffix(".") else s
}

private val TIME_UNITS = arrayOf("s", "min", "h", "days")

/** Date type G (16 bits), as EN 13757-3 lays it out. */
private fun dateG(v: Long): String {
    val day = v and 0x1f; val month = (v shr 8) and 0x0f; val year = ((v shr 5) and 0x07) or ((v shr 9) and 0x78)
    return "${2000 + year}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
}

/** Date and time type F (32 bits). */
private fun dateF(v: Long): String {
    val min = v and 0x3f; val hour = (v shr 8) and 0x1f; val d = (v ushr 16) and 0xffff
    return "${dateG(d)} ${hour.toString().padStart(2, '0')}:${min.toString().padStart(2, '0')}"
}

private enum class QKind { NONE, DATE, DATETIME, ID }

private class Quantity(val name: String, val unit: String, val exp: Int, val kind: QKind = QKind.NONE)

/** What a primary VIF names: the quantity, its unit and the power of ten on the value. Null when reserved. */
private fun primaryVif(v: Int): Quantity? {
    val n = v and 0x07; val m = v and 0x03
    when (v and 0x78) {
        0x00 -> return Quantity("Energy", "Wh", n - 3)
        0x08 -> return Quantity("Energy", "J", n)
        0x10 -> return Quantity("Volume", "m³", n - 6)
        0x18 -> return Quantity("Mass", "kg", n - 3)
        0x28 -> return Quantity("Power", "W", n - 3)
        0x30 -> return Quantity("Power", "J/h", n)
        0x38 -> return Quantity("Volume flow", "m³/h", n - 6)
        0x40 -> return Quantity("Volume flow", "m³/min", n - 7)
        0x48 -> return Quantity("Volume flow", "m³/s", n - 9)
        0x50 -> return Quantity("Mass flow", "kg/h", n - 3)
    }
    when (v and 0x7c) {
        0x20 -> return Quantity("On time", TIME_UNITS[m], 0)
        0x24 -> return Quantity("Operating time", TIME_UNITS[m], 0)
        0x58 -> return Quantity("Flow temperature", "°C", m - 3)
        0x5c -> return Quantity("Return temperature", "°C", m - 3)
        0x60 -> return Quantity("Temperature difference", "K", m - 3)
        0x64 -> return Quantity("External temperature", "°C", m - 3)
        0x68 -> return Quantity("Pressure", "bar", m - 3)
        0x70 -> return Quantity("Averaging duration", TIME_UNITS[m], 0)
        0x74 -> return Quantity("Actuality duration", TIME_UNITS[m], 0)
    }
    return when (v and 0x7f) {
        0x6c -> Quantity("Date", "", 0, QKind.DATE)
        0x6d -> Quantity("Date and time", "", 0, QKind.DATETIME)
        0x6e -> Quantity("Heat cost allocator units", "", 0)
        0x78 -> Quantity("Fabrication number", "", 0, QKind.ID)
        0x79 -> Quantity("Identification", "", 0, QKind.ID)
        0x7a -> Quantity("Bus address", "", 0, QKind.ID)
        else -> null
    }
}

private val EXT_FD = mapOf(
    0x08 to "Access number", 0x09 to "Medium", 0x0a to "Manufacturer", 0x0b to "Parameter set", 0x0c to "Model / version",
    0x0d to "Hardware version", 0x0e to "Firmware version", 0x0f to "Software version", 0x10 to "Customer location",
    0x11 to "Customer", 0x16 to "Password", 0x17 to "Error flags", 0x1a to "Digital output", 0x1b to "Digital input",
    0x1c to "Baud rate", 0x3a to "Dimensionless count", 0x60 to "Reset counter", 0x61 to "Cumulation counter",
    0x74 to "Battery life remaining (days)",
)

/** The commonly sent codes of the 0xFD extension table. */
private fun extFd(v: Int): Quantity? {
    val c = v and 0x7f
    if (c in 0x40..0x4f) return Quantity("Voltage", "V", (c and 0x0f) - 9)
    if (c in 0x50..0x5f) return Quantity("Current", "A", (c and 0x0f) - 12)
    val name = EXT_FD[c] ?: return null
    return Quantity(name, "", 0, if (c == 0x17 || c == 0x1a || c == 0x1b) QKind.ID else QKind.NONE)
}

private val DATA_LEN = intArrayOf(0, 1, 2, 3, 4, 4, 6, 8, 0, 1, 2, 3, 4, 0, 6, 0)
private val PRINTABLE = Regex("^[\\x20-\\x7e]*$")
private val DIGITS = Regex("^[0-9]+$")

/**
 * The data records of an unencrypted wireless M-Bus telegram (EN 13757-3): DIF and its extensions (function,
 * storage number, tariff, sub-unit), VIF and its extensions, then the value in the coding the DIF names. Stops at
 * the first record it cannot size; manufacturer data (DIF 0x0F / 0x1F) runs to the end and is shown as hex.
 */
fun mbusRecords(b: UBytes, from: Int, to: Int): List<MBusRecord> {
    val out = ArrayList<MBusRecord>()
    var i = from
    while (i < to && out.size < 64) {
        val dif = b[i++]
        if (dif == 0x2f) continue                                     // idle filler
        if (dif == 0x0f || dif == 0x1f) {
            if (i < to) out.add(MBusRecord("Manufacturer data", hexN(b.sub(i, to), to - i), ""))
            break
        }
        var storage = (dif shr 6) and 1; var tariff = 0; var subunit = 0; var shift = 1; var shiftT = 0; var shiftS = 0
        var more = dif and 0x80
        while (more != 0 && i < to) {
            val dife = b[i++]
            storage = storage or ((dife and 0x0f) shl shift); shift += 4
            tariff = tariff or (((dife shr 4) and 3) shl shiftT); shiftT += 2
            subunit = subunit or (((dife shr 6) and 1) shl shiftS); shiftS += 1
            more = dife and 0x80
        }
        if (i >= to) break
        var vif = b[i++]
        val q: Quantity
        if (vif == 0xfd || vif == 0xfb) {
            val tbl = vif
            if (i >= to) break
            vif = b[i++]
            q = (if (tbl == 0xfd) extFd(vif) else null) ?: Quantity("Extended quantity ${hex2(tbl)} ${hex2(vif and 0x7f)}", "", 0)
        } else if ((vif and 0x7f) == 0x7c) {
            val len = b[i++]                                          // a unit spelled out, sent backwards
            val plain = StringBuilder()
            for (k in len - 1 downTo 0) plain.append((if (i + k < b.size) b[i + k] else 32).toChar())
            i += len
            q = Quantity("Value", plain.toString(), 0)
        } else if ((vif and 0x7f) == 0x7f) {
            q = Quantity("Manufacturer-specific value", "", 0)
        } else {
            q = primaryVif(vif) ?: Quantity("Quantity ${hex2(vif and 0x7f)}", "", 0)
        }
        // VIF extensions (per time unit, corrections, error codes): kept as codes beside the name
        val vifes = ArrayList<Int>()
        while ((vif and 0x80) != 0 && i < to) { vif = b[i++]; vifes.add(vif and 0x7f) }
        val code = dif and 0x0f
        var len = DATA_LEN[code]
        if (code == 0x0d) { len = b[i]; i++; if (len >= 0xc0) len = 0 }
        if (code == 0x08 || i + len > to) break
        val at = i
        fun le(n: Int): Double { var v = 0.0; for (k in n - 1 downTo 0) v = v * 256 + b[at + k]; return v }
        val value: String
        if (code == 0) value = "(no data)"
        else if (code == 0x0d) {
            val sb = StringBuilder()
            for (k in len - 1 downTo 0) sb.append(b[at + k].toChar())
            val s = sb.toString()
            value = if (PRINTABLE.matches(s)) s else hexN(b.sub(at, at + len), len)
        } else if (code == 5) {
            value = scaled(java.lang.Float.intBitsToFloat(le(4).toLong().toInt()).toDouble(), 0)
        } else if (code >= 9) {
            val sb = StringBuilder()
            for (k in len - 1 downTo 0) { val x = b[at + k]; sb.append(Integer.toHexString(x shr 4)).append(Integer.toHexString(x and 0x0f)) }
            val s = sb.toString()
            val neg = s.startsWith("f")
            val digits = if (neg) s.substring(1) else s
            value = if (!DIGITS.matches(digits)) hexN(b.sub(at, at + len), len)
                else if (q.kind != QKind.NONE) digits else scaled((if (neg) -1 else 1) * digits.toDouble(), q.exp)
        } else {
            val raw = le(len)
            val v = if (raw >= Math.pow(2.0, (8 * len - 1).toDouble())) raw - Math.pow(2.0, (8 * len).toDouble()) else raw
            value = if (q.kind == QKind.DATE && len == 2) dateG(raw.toLong())
                else if (q.kind == QKind.DATETIME && len == 4) dateF(raw.toLong())
                else if (q.kind == QKind.ID) java.math.BigDecimal(raw).toBigInteger().toString(16).uppercase().padStart(len * 2, '0')
                else scaled(v, q.exp)
        }
        i += len
        val tags = ArrayList<String>()
        if (storage != 0) tags.add("stored #$storage")
        if (tariff != 0) tags.add("tariff $tariff")
        if (subunit != 0) tags.add("sub-unit $subunit")
        if (vifes.isNotEmpty()) tags.add("ext ${vifes.joinToString(" ") { hex2(it) }}")
        val base = "${FUNC[(dif shr 4) and 3]}${q.name}"
        val name = base.replaceFirstChar { it.uppercaseChar() } + if (tags.isNotEmpty()) " (${tags.joinToString(", ")})" else ""
        out.add(MBusRecord(name, value, if (q.kind != QKind.NONE) "" else q.unit))
    }
    return out
}

private fun emitMBus(ctx: DecodeCtx, out: MBusData, b1: Block1, mode: String): Int {
    val b2 = b1.block2
    val rec = if (b1.knxMode) {
        data("model" to "KNX-RF", "type" to "Meter", "mode" to mode, "id" to hexN(b1.knxSn, 6).uppercase(), "sn" to hexN(b1.knxSn, 6),
            "knx_ctrl" to hex2(b2.knxCtrl), "src" to hex4(b2.src), "dst" to hex4(b2.dst), "l_npci" to hex2(b2.lNpci),
            "tpci" to hex2(b2.tpci), "apci" to hex2(b2.apci))
    } else {
        data("model" to "Wireless-MBus", "type" to "Meter", "mode" to mode, "manufacturer" to b1.mStr, "id" to b1.aId.toString(),
            "version" to b1.aVersion, "device_type" to hex2(b1.aDevType), "device_type_string" to deviceTypeStr(b1.aDevType),
            "control" to hex2(b1.c))
    }
    rec["data"] = hexN(out.data, max(0, min(out.length, BUF_SIZE)))
    if (b2.ellCi != 0) { rec["ell_ci"] = hex2(b2.ellCi); rec["ell_cc"] = hex2(b2.ellCc); rec["ell_acc"] = hex2(b2.ellAcc) }
    if (b2.ci != 0 && b2.ci != b2.ellCi) {
        rec["CI"] = hex2(b2.ci)
        if (b2.plOffset != 0) { rec["AC"] = hex2(b2.ac); rec["ST"] = hex2(b2.st); rec["CW"] = hex4(b2.cw) }
    }
    if (b2.qdsWalkBy != 0) rec["qds_walk_by"] = 1
    // Say plainly when the records are locked away.
    if (!b1.knxMode && b2.plOffset == 0) {
        if (b2.ellCi != 0 && b2.ellSecMode != 0) rec["payload_encrypted"] = 1
    } else if ((b2.cw and 0x0500) != 0) {
        rec["payload_encrypted"] = 1
    } else if (b2.plOffset != 0 && !b1.knxMode) {
        // In the clear: the records themselves (EN 13757-3), each with its quantity, value and unit.
        val end = min(out.length - (if (b1.fmtB) 2 else 0), BUF_SIZE)
        val recs = mbusRecords(out.data, b2.plOffset, end)
        if (recs.isNotEmpty()) rec["records"] = recs.map { r -> "${r.name}: ${r.value}" + if (r.unit.isNotEmpty()) " " + r.unit else "" }
    }
    rec["mic"] = "CRC"
    ctx.emit(rec)
    return 1
}

private val PREAMBLE_T = UBytes.of(0x54, 0x3d)
private val PREAMBLE_RA = UBytes.of(0x55, 0x54, 0x76, 0x96)
private val PREAMBLE_F = UBytes.of(0x55, 0xf6)
private val PREAMBLE_S = UBytes.of(0x54, 0x76, 0x96)
private val PREAMBLE_T_DN = UBytes.of(0xaa, 0xab, 0x32)

/** C and T share a preamble; the next byte tells them apart. T is 3-of-6 coded and always format A. */
private fun modeCt(d: RDevice, bits: BitBuffer, ctx: DecodeCtx): Int {
    val n = bits.bitsPerRow[0]
    if (n < 32 + 13 * 8 || n > 64 + 256 * 12) return DECODE_ABORT_LENGTH
    var at = bits.search(0, 0, PREAMBLE_T, 16)
    if (at + 13 * 8 >= n) return DECODE_ABORT_EARLY
    at += 16
    val row = bits.bb[0]
    val inp = MBusData(); val out = MBusData(); val b1 = Block1()
    var next = byteAt(row, at)
    at += 8
    val mode: String
    if (next == 0x54) {
        mode = "C"
        next = byteAt(row, at)
        at += 8
        inp.length = min(Math.floorDiv(n - at, 8), BUF_SIZE)
        when (next) {
            0xcd -> { bits.extractBytes(0, at, inp.data, inp.length * 8); if (!decodeFormatA(inp, out, b1)) return DECODE_FAIL_SANITY }
            0x3d -> { bits.extractBytes(0, at, inp.data, inp.length * 8); if (!decodeFormatB(inp, out, b1)) return DECODE_FAIL_SANITY }
            else -> return DECODE_ABORT_EARLY
        }
    } else {
        mode = "T"
        at -= 8                                          // that byte was payload, not a mode marker
        inp.length = min(Math.floorDiv(n - at, 12), BUF_SIZE)
        if (decode3of6Buffer(row, at, inp.data, inp.length) < 0) return DECODE_FAIL_SANITY
        if (!decodeFormatA(inp, out, b1)) return DECODE_FAIL_SANITY
    }
    return emitMBus(ctx, out, b1, mode)
}

/** Mode S, Manchester, format A. The mode T downlink shares the band and is stepped around. */
private fun modeS(d: RDevice, bits: BitBuffer, ctx: DecodeCtx): Int {
    val n = bits.bitsPerRow[0]
    if (n < 32 + 13 * 8 || n > 64 + 256 * 8) return DECODE_ABORT_LENGTH
    val dn = bits.search(0, 0, PREAMBLE_T_DN, 24)
    if (dn + 24 < n) return DECODE_ABORT_EARLY
    var at = bits.search(0, 0, PREAMBLE_S, 24)
    at += 24
    if (at >= n) return DECODE_ABORT_EARLY
    val packet = BitBuffer()
    bits.manchesterDecode(0, at, packet, 800)
    val decodedBits = packet.bitsPerRow[0]
    if (decodedBits < BLOCK1A_SIZE * 8) return DECODE_ABORT_LENGTH
    val inp = MBusData(); val out = MBusData(); val b1 = Block1()
    // rtl_433 passes the raw bit count as a byte count here; the bytes the Manchester decode produced are used.
    inp.length = min(decodedBits shr 3, BUF_SIZE)
    packet.extractBytes(0, 0, inp.data, inp.length * 8)
    if (!decodeFormatA(inp, out, b1)) return DECODE_FAIL_SANITY
    return emitMBus(ctx, out, b1, "S")
}

private fun modeR(d: RDevice, bits: BitBuffer, ctx: DecodeCtx): Int {
    val n = bits.bitsPerRow[0]
    if (n < 32 + 13 * 8 || n > 64 + 256 * 8) return DECODE_ABORT_LENGTH
    var at = bits.search(0, 0, PREAMBLE_RA, 32)
    if (at + 13 * 8 >= n) return DECODE_ABORT_EARLY
    at += 32
    val inp = MBusData(); val out = MBusData(); val b1 = Block1()
    inp.length = min(Math.floorDiv(n - at, 8), BUF_SIZE)
    bits.extractBytes(0, at, inp.data, inp.length * 8)
    if (!decodeFormatA(inp, out, b1)) return DECODE_FAIL_SANITY
    return emitMBus(ctx, out, b1, "R")
}

/**
 * Mode F: its framing has never been confirmed upstream, so only the sighting is reported, without a mic: a
 * two-byte preamble and a known format byte.
 */
private fun modeF(d: RDevice, bits: BitBuffer, ctx: DecodeCtx): Int {
    val n = bits.bitsPerRow[0]
    if (n < 32 + 13 * 8 || n > 64 + 256 * 8) return DECODE_ABORT_LENGTH
    var at = bits.search(0, 0, PREAMBLE_F, 16)
    if (at + 13 * 8 >= n) return DECODE_ABORT_EARLY
    at += 16
    val next = byteAt(bits.bb[0], at)
    if (next != 0x8d && next != 0x72) return DECODE_ABORT_EARLY
    ctx.emit(data("model" to "Wireless-MBus", "type" to "Meter", "mode" to "F", "format" to if (next == 0x8d) "A" else "B",
        "note" to "preamble and format byte recognized; payload framing unverified upstream"))
    return 1
}

private const val RADIAN_MAX_FRAME_BYTES = 256
private const val RADIAN_MIN_FRAME_BYTES = 6
private val RADIAN_SYNC = UBytes.of(0x0f, 0xff, 0xff, 0xff, 0xf0)

private fun radianControlString(c: Int) = when (c) { 0x06 -> "ack"; 0x10 -> "request"; 0x11 -> "response"; else -> "unknown" }

/** The wired telegram is found by its self-checking START, length, length, START framing, not a fixed offset. */
private fun radianFindWmbusFrame(body: UBytes, bodyLen: Int): Pair<Int, Int>? {
    var i = 0
    while (i + 4 <= bodyLen) {
        if (body[i] == 0x68 && body[i + 3] == 0x68 && body[i + 1] == body[i + 2]) {
            val wlen = body[i + 1]
            if (i + 4 + wlen + 2 <= bodyLen) {
                val at = i + 4
                var sum = 0
                for (j in 0 until wlen) sum = (sum + body[at + j]) and 0xff
                if (sum == body[at + wlen] && body[at + wlen + 1] == 0x16) return at to wlen
            }
        }
        i++
    }
    return null
}

private fun radianRow(bits: BitBuffer, ctx: DecodeCtx, row: Int): Int {
    val rowBits = bits.bitsPerRow[row]
    var pos = bits.search(row, 0, RADIAN_SYNC, 36)
    if (pos >= rowBits) return DECODE_ABORT_EARLY
    pos += 36
    if (pos >= rowBits) return DECODE_ABORT_LENGTH
    val frame = UBytes(RADIAN_MAX_FRAME_BYTES)
    val frameLen = extractBytesUart8n2(bits.bb[row], pos, min(rowBits - pos, RADIAN_MAX_FRAME_BYTES * 11), frame)
    if (frameLen < RADIAN_MIN_FRAME_BYTES) return DECODE_ABORT_LENGTH
    val declared = frame[0]
    if (declared < RADIAN_MIN_FRAME_BYTES || declared > RADIAN_MAX_FRAME_BYTES) return DECODE_FAIL_SANITY
    if (frameLen < declared) return DECODE_ABORT_LENGTH
    val crcRx = (frame[declared - 2] or (frame[declared - 1] shl 8)) and 0xffff
    if (crc16lsb(frame, declared - 2, 0x8408, 0x0000) != crcRx) return DECODE_FAIL_MIC
    val control = frame[1]
    // Two header layouts: compact (the one captured sample) and spaced, with a zero byte before each address.
    var addrOff = 2; var bodyOff = 12; var spaced = 0
    if (declared >= 18 && frame[2] == 0x00 && frame[8] == 0x00 && frame[14] == 0x00) { addrOff = 3; bodyOff = 15; spaced = 1 }
    if (bodyOff + 2 > declared) return DECODE_FAIL_SANITY
    val bodyLen = declared - bodyOff - 2
    val senderId = hexN(frame.sub(addrOff + 5 + spaced, addrOff + 10 + spaced), 5)
    val out = data("model" to "RADIAN", "type" to "Meter", "id" to senderId, "len" to declared, "control" to hex2(control),
        "control_string" to radianControlString(control), "header_variant" to if (spaced != 0) "spaced" else "compact",
        "receiver_id" to hexN(frame.sub(addrOff, addrOff + 5), 5), "sender_id" to senderId, "body_len" to bodyLen,
        "body" to hexN(frame.sub(bodyOff, bodyOff + bodyLen), bodyLen), "crc" to hex4(crcRx), "data" to hexN(frame, declared))
    // The body wraps a whole wired M-Bus telegram, read with the same header code as the radio modes.
    val wm = radianFindWmbusFrame(frame.sub(bodyOff, bodyOff + bodyLen), bodyLen)
    if (wm != null) {
        val b2 = Block2()
        val wired = frame.sub(bodyOff + wm.first, bodyOff + wm.first + wm.second)
        parseCi(wired, 2, if (wm.second > 2) wm.second - 2 else 0, 2, b2)
        if (b2.ci != 0) out["wmbus_ci"] = hex2(b2.ci)
        if (b2.plOffset != 0) { out["wmbus_ac"] = hex2(b2.ac); out["wmbus_st"] = hex2(b2.st); out["wmbus_cw"] = hex4(b2.cw) }
    }
    out["mic"] = "CRC"
    ctx.emit(out)
    return 1
}

private fun radian(d: RDevice, bits: BitBuffer, ctx: DecodeCtx): Int {
    var events = 0; var aborts = 0; var fails = 0
    for (row in 0 until bits.numRows) {
        if (bits.bitsPerRow[row] < 36 + RADIAN_MIN_FRAME_BYTES * 11) { aborts++; continue }
        val ret = radianRow(bits, ctx, row)
        if (ret > 0) events += ret else if (ret == DECODE_FAIL_MIC || ret == DECODE_FAIL_SANITY) fails++ else aborts++
    }
    if (events != 0) return events
    if (fails != 0) return DECODE_FAIL_MIC
    if (aborts != 0) return DECODE_ABORT_EARLY
    return DECODE_ABORT_LENGTH
}

private const val METER = "utility meter"
private const val S_BIT = 1000 / 32.768

internal val MBUS: List<RDevice> = listOf(
    dev(104, "Wireless M-Bus, Mode C&T, 100kbps", Mod.FSK_PCM, 10, 10, 500, bands = listOf(868_950_000L), what = METER, decode = ::modeCt),
    dev(105, "Wireless M-Bus, Mode S, 32.768kbps", Mod.FSK_PCM, S_BIT, S_BIT, S_BIT * 9, bands = listOf(868_300_000L), what = METER, decode = ::modeS),
    dev(106, "Wireless M-Bus, Mode R, 4.8kbps", Mod.FSK_MANCHESTER_ZEROBIT, 1000 / 4.8 / 2, 0, (1000 / 4.8) * 1.5, disabled = true,
        bands = listOf(868_330_000L), what = METER, decode = ::modeR),
    dev(107, "Wireless M-Bus, Mode F, 2.4kbps", Mod.FSK_PCM, 1000 / 2.4, 1000 / 2.4, 5000, disabled = true,
        bands = listOf(433_820_000L), what = METER, decode = ::modeF),
    dev(238, "Wireless M-Bus, Mode T, 32.768kbps (downlink)", Mod.FSK_PCM, S_BIT, S_BIT, S_BIT * 9, bands = listOf(868_300_000L), what = METER, decode = ::modeCt),
    dev(379, "RADIAN/RADIAN0 meter", Mod.FSK_PCM, 416, 416, 20000, what = METER, decode = ::radian),
)
