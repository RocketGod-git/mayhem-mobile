package com.rocketgod.mayhem.core.airband

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/*
 * Airband's second band: military aviation UHF, 225.000 to 399.975 MHz AM on the 25 kHz grid. The same receiver as the
 * civil VHF band (every channel in the span at once), but the band is 175 MHz wide, so no radio holds it in one span:
 * SCAN BAND steps the span through it window by window and lists the channels actually heard. A channel is named only
 * where the data names it: 243.000 MHz is GUARD (the international military aviation emergency channel), and the UHF
 * frequency rows OurAirports publishes for nearby fields name theirs (EGVA TWR). Everything else shows its frequency.
 * Twin of web dsp/airband/uhf.ts.
 */

const val MIL_LO = 225_000_000L
const val MIL_HI = 399_975_000L
const val MIL_STEP = 25_000L
/** International military aviation emergency (Guard). */
const val GUARD_HZ = 243_000_000L
const val GUARD_LABEL = "GUARD"
/** Published UHF rows are tuned on this grid (a few fields publish 5 kHz steps). */
const val MIL_TUNE_STEP = 5_000L
/** SCAN BAND stays on a window at least this long, and this long after the last channel heard in it closes (ms). */
const val MIL_DWELL_MS = 8_000.0
const val MIL_HANG_MS = 4_000.0

/** Whether a frequency is in the military UHF band. */
fun isMilUhf(hz: Long): Boolean = hz >= MIL_LO - 2_500 && hz <= MIL_HI + 2_500
/** A published UHF frequency on the receiver's grid (the nearest 5 kHz). */
fun milTuneHz(hz: Long): Long = Math.round(hz / MIL_TUNE_STEP.toDouble()) * MIL_TUNE_STEP

/** Every channel of the band, 225.000 to 399.975 MHz. */
fun milScanList(): List<Long> = (0..((MIL_HI - MIL_LO) / MIL_STEP)).map { MIL_LO + it * MIL_STEP }

/**
 * The span's step through the band at a sample rate: windows a multiple of 50 kHz wide whose centers sit halfway
 * between two channels (never on a channel's DC), each holding every channel inside it with room to spare.
 */
fun milWindowStep(rate: Int): Long = max(50_000L, Math.floor(2 * (airSpanHalf(rate) - 16_500) / 50_000).toLong() * 50_000)
/** SCAN BAND's window centers at a sample rate, lowest first. */
fun milWindows(rate: Int): List<Long> {
    val step = milWindowStep(rate); val out = ArrayList<Long>()
    var lo = MIL_LO
    while (lo <= MIL_HI) { out.add(lo + step / 2 - MIL_STEP / 2); lo += step }
    return out
}
/** The channels a window holds. */
fun milWindowChans(centerHz: Long, rate: Int): List<Long> {
    val half = milWindowStep(rate) / 2
    val lo = max(MIL_LO, ceil((centerHz - half - MIL_LO) / MIL_STEP.toDouble()).toLong() * MIL_STEP + MIL_LO)
    val out = ArrayList<Long>(); var hz = lo
    while (hz < centerHz + half && hz <= MIL_HI) { out.add(hz); hz += MIL_STEP }
    return out
}
/** The window holding [hz] (its index), or -1. */
fun milWindowOf(hz: Long, rate: Int): Int {
    val w = milWindows(rate); val half = milWindowStep(rate) / 2
    return w.indexOfFirst { hz >= it - half && hz < it + half }
}

/** An airport's UHF channel as the data has it. */
data class MilAirChan(val hz: Long, val type: String)
/** A field with UHF channels. */
data class MilField(val ident: String, val chans: List<MilAirChan>)

/** SCAN BAND's labels: GUARD on 243.000, and each frequency a nearby field publishes named for the nearest field using it. */
fun milLabels(aps: List<MilField>): Map<Long, String> {
    val out = LinkedHashMap<Long, String>(); out[GUARD_HZ] = GUARD_LABEL
    for (a in aps) for (c in a.chans) { val hz = milTuneHz(c.hz); if (hz !in out) out[hz] = "${a.ident} ${airTypeName(c.type)}" }
    return out
}
/** A field's UHF channels as rows name them (one a frequency), GUARD named as GUARD whoever lists it. */
fun milAirportChans(ap: MilField): List<Pair<Long, String>> {
    val out = ArrayList<Pair<Long, String>>()
    for (c in ap.chans) {
        val hz = milTuneHz(c.hz)
        if (out.none { it.first == hz }) out.add(hz to if (hz == GUARD_HZ) GUARD_LABEL else "${ap.ident} ${airTypeName(c.type)}")
    }
    return out.sortedBy { it.first }
}
/** An atlas airport as a UHF field. */
fun milField(a: com.rocketgod.mayhem.core.atlas.AtlasAirport): MilField = MilField(a.icao, a.freqs.map { MilAirChan(it.hz, it.type) })

/**
 * SCAN BAND's stepper: each window for at least [MIL_DWELL_MS], longer while a channel in it is on the air and for
 * [MIL_HANG_MS] after (a scan never cuts a conversation), then the next. Paused, it stays where it is.
 */
class MilScan(val n: Int, now: Double, idx: Int = 0) {
    var idx = max(0, min(n - 1, idx)); var until = now + MIL_DWELL_MS; var hold = 0.0; var paused = false
    /** The window to move to now, or null to stay. [open]: a channel in this window is on the air. */
    fun step(now: Double, open: Boolean): Int? {
        if (open) hold = now + MIL_HANG_MS
        if (paused || n < 2 || now < until || now < hold) return null
        idx = (idx + 1) % n; until = now + MIL_DWELL_MS
        return idx
    }
    /** Moved by hand (or by a retune): the dwell starts over there. */
    fun moved(i: Int, now: Double) { idx = i; until = now + MIL_DWELL_MS; hold = 0.0 }
    /** Seconds left on this window (0 while held by a channel on the air). */
    fun left(now: Double): Int = max(0, ceil((max(until, hold) - now) / 1000).toInt())
}
