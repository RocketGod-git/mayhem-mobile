package com.rocketgod.mayhem.core.r433.devices

import com.rocketgod.mayhem.core.r433.*

/*
 * DirecTV RC66RX remote, Vivint security sensor and the Silver Spring Networks utility mesh.
 *
 * Ported from rtl_433 (GPL-2.0-or-later): directv.c, vivint.c. Silver Spring is our own decoder (../Ssn.kt), worked
 * out from recordings. Twin of web/src/dsp/r433/devices/deferred.ts.
 */

private val BAND_345 = listOf(345_000_000L)
private val BAND_433 = listOf(433_920_000L)
private val BAND_915 = listOf(915_000_000L)

private val DTV_BUTTON = mapOf(
    0x01 to "1", 0x02 to "2", 0x03 to "3", 0x04 to "4", 0x05 to "5", 0x06 to "6", 0x07 to "7", 0x08 to "8", 0x09 to "9",
    0x0d to "CH UP", 0x0e to "CH DOWN", 0x0f to "CH PREV", 0x10 to "PWR", 0x11 to "0", 0x12 to "DASH", 0x13 to "ENTER",
    0x14 to "DASH REPEAT", 0x15 to "ENTER REPEAT", 0x20 to "MENU", 0x21 to "UP", 0x22 to "DOWN", 0x23 to "LEFT",
    0x24 to "RIGHT", 0x25 to "SELECT", 0x26 to "EXIT", 0x27 to "BACK", 0x28 to "GUIDE", 0x29 to "ACTIVE", 0x2a to "LIST",
    0x2b to "LIST REPEAT", 0x2c to "INFO REPEAT", 0x2d to "GUIDE REPEAT", 0x2e to "INFO",
    0x30 to "VCR PLAY", 0x31 to "VCR STOP", 0x32 to "VCR PAUSE", 0x33 to "VCR RWD", 0x34 to "VCR FFD", 0x35 to "VCR REC",
    0x36 to "VCR BACK", 0x37 to "VCR SKIP", 0x38 to "VCR SKIP REPEAT", 0x3a to "VCR PLAY REPEAT",
    0x3b to "VCR PAUSE REPEAT", 0x3c to "VCR RWD REPEAT", 0x3d to "VCR FFD REPEAT", 0x3e to "VCR REC REPEAT",
    0x3f to "VCR BACK REPEAT",
    0x41 to "RED", 0x42 to "YELLOW", 0x43 to "GREEN", 0x44 to "BLUE", 0x45 to "MENU REPEAT", 0x46 to "ACTIVE REPEAT",
    0x4a to "RED REPEAT", 0x4b to "YELLOW REPEAT", 0x4c to "GREEN REPEAT", 0x4d to "BLUE REPEAT",
    0x51 to "TV: VCR ALERT", 0x59 to "VOLUME ALERT", 0x5a to "AV1/AV2/TV: IR ALERT 1", 0x5b to "DTV: IR ALERT",
    0x5c to "AV1/AV2/TV: IR ALERT 2", 0x5d to "TV: DTV ALERT", 0x5e to "AV1: DTV ALERT", 0x5f to "AV2: DTV ALERT",
    0x60 to "0 REPEAT", 0x61 to "1 REPEAT", 0x62 to "2 REPEAT", 0x63 to "3 REPEAT", 0x64 to "4 REPEAT", 0x65 to "5 REPEAT",
    0x66 to "6 REPEAT", 0x67 to "7 REPEAT", 0x68 to "8 REPEAT", 0x69 to "9 REPEAT",
    0x73 to "FORMAT", 0x75 to "FORMAT REPEAT",
    0x80 to "DTV: DTV&TV POWER ON", 0x81 to "DTV: DTV&TV POWER OFF", 0xd6 to "SELECT RELEASE",
)

private class Dpwm(val bits: LongArray, val count: Int, val syncLen: Long)

/**
 * Differential pulse width: only run lengths carry data. The counter starts at all ones so the first transition
 * ends a sync of length zero; a sync discards everything before it, and the run after a sync is a marker.
 */
private fun dpwmDecode(row: UBytes, bitLen: Int, start: Int): Dpwm {
    val out = LongArray(bitLen + 1)
    var bufPos = -1
    var cur = 0xffffffffL
    var syncLen = 0L
    var syncing = true
    var prev = 0xff
    for (p in start until bitLen) {
        val b = bitAt(row, p)
        if (b == prev) {
            cur = (cur + 1) and 0xffffffffL
            if (cur > 1) syncing = true                   // three or more alike symbols is a sync, not data
        } else {
            if (syncing) {
                syncLen = (cur + 1) and 0xffffffffL
                bufPos = -1
                syncing = false
            } else {
                if (bufPos >= 0) out[bufPos] = cur
                bufPos++
            }
            cur = 0
        }
        prev = b
    }
    // A sync running to the end of the row takes the bit before it with it.
    if (syncing) bufPos -= 1
    if (bufPos < 0) bufPos = 0
    return Dpwm(out, bufPos, syncLen)
}

private fun directv(d: RDevice, bits: BitBuffer, ctx: DecodeCtx): Int {
    val bitLen = bits.bitsPerRow[0]
    if (bitLen < 44 || bitLen > 99) return DECODE_FAIL_SANITY
    val logical = dpwmDecode(bits.bb[0], bitLen, 0)
    if (logical.count != 40) return DECODE_ABORT_LENGTH
    val b = UBytes(5)
    for (i in 0 until 40) if (logical.bits[i] != 0L) b[i shr 3] = b[i shr 3] or (0x80 shr (i and 7))
    if (b[0] != 0x10) return DECODE_FAIL_SANITY
    var sum = 0
    for (i in 0 until 4) sum += (b[i] shr 4) + (b[i] and 0x0f)
    sum = (sum + (b[4] shr 4)) and 0x0f
    if (sum != (b[4] and 0x0f)) return DECODE_FAIL_MIC
    val id = (b[1] shl 12) or (b[2] shl 4) or (b[3] shr 4)
    if (id > 999999) return DECODE_FAIL_SANITY
    val button = ((b[3] shl 4) or (b[4] shr 4)) and 0xff
    ctx.emit(data("model" to "DirecTV-RC66RX", "type" to "Remote", "id" to id, "button_id" to button, "button_name" to (DTV_BUTTON[button] ?: "unknown"),
        // A long run-in marks the first send of a message, a short one a repeat.
        "event" to if (logical.syncLen > 5) "INITIAL" else "REPEAT", "mic" to "CHECKSUM"))
    return 1
}

/**
 * The status byte is encrypted under a per-device seed never sent; upstream reports raw hex without one, and so
 * does this. Ordinary frames carry a packed twelve-bit check, startup beacons a plain CRC-16.
 */
private fun vivint(d: RDevice, bits: BitBuffer, ctx: DecodeCtx): Int {
    if (bits.numRows != 1) return DECODE_ABORT_EARLY
    bits.invert()
    val pos = bits.search(0, 0, UBytes.of(0xff, 0xe0), 12) + 12
    if (bits.bitsPerRow[0] - pos < 80) return DECODE_ABORT_LENGTH
    val b = bits.bytes(0, pos, 80)
    val eventType = b[0]
    val id = u32be(b, 4)
    if (id == 0L || id == 0xffffffffL) return DECODE_FAIL_SANITY
    val valid = if (eventType == 0xd0) {
        ((b[8] shl 8) or b[9]) == crc16(b, 8, 0x8050, 0)
    } else {
        // The low nibble of b[8] belongs to the check, so the CRC covers only its top nibble.
        val full = b[8]
        b[8] = full and 0xf0
        val check12 = crc16(b, 9, 0x8050, 0) shr 4
        b[8] = full
        check12 == (((full and 0x0f) shl 8) or b[9])
    }
    if (!valid) return DECODE_FAIL_MIC
    // Printed on the sensor as two decimal groups.
    val idStr = "${((id ushr 20) and 0xfff).toString().padStart(4, '0')}-${(id and 0xfffff).toString().padStart(7, '0')}"
    ctx.emit(data("model" to "Vivint-Security", "type" to "Security", "id" to idStr, "counter" to ((b[1] shl 8) or b[2]), "flags" to b[3],
        "event_type" to eventType, "data" to hexBytes(b, 10), "mic" to "CRC"))
    return 1
}

/** Silver Spring Networks mesh: our own decoder (../Ssn.kt), registered here to keep its place in the list. */
private fun silverSpring(d: RDevice, bits: BitBuffer, ctx: DecodeCtx): Int {
    if (bits.numRows != 1) return DECODE_ABORT_EARLY
    val row = bits.bb[0]; val n = bits.bitsPerRow[0]
    if (n < 64) return DECODE_ABORT_LENGTH
    val frames = ssnFrames({ bitAt(row, it) }, n)
    if (frames.isEmpty()) return DECODE_ABORT_EARLY
    for (f in frames) ctx.emit(ssnData(f))
    return frames.size
}

internal val DEFERRED: List<RDevice> = listOf(
    dev(128, "DirecTV RC66RX Remote Control", Mod.FSK_PCM, 600, 600, 50000, gapLimit = 30000, bands = BAND_433, what = "satellite television remote", decode = ::directv),
    dev(342, "Vivint Door/Window Sensor, V-DW21R-345/V-DW11-345", Mod.OOK_MANCHESTER_ZEROBIT, 150, 0, 300, bands = BAND_345, what = "security sensor", decode = ::vivint),
    dev(383, "Silver Spring Networks utility mesh", Mod.FSK_PCM, 10, 10, 1000, bands = BAND_915, what = "utility mesh node", decode = ::silverSpring),
)
