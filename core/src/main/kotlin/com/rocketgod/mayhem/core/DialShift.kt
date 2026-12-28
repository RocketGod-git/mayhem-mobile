package com.rocketgod.mayhem.core

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * Where the radio sits when the user dials a frequency by hand (the web's dial-shift.ts, the same numbers). Every SDR
 * has a strong spike at the center of its span (the LO leaking through and the DC offset of the mixers, about 30 kHz
 * either side), so a radio tuned exactly onto the dialed frequency buries it. The radio goes 250 kHz above the channel
 * instead (the same shift AIS, APRS and HAM already use) and the engine mixes the channel back down through its
 * offset, so what was dialed is heard clean and the readout still shows it.
 *
 * The shift is bounded by the span: the channel keeps [EDGE_GUARD] clear of the span edge, where the anti-alias filter
 * rolls off. A rate too narrow for the full 250 kHz takes the largest shift that fits, and one that cannot fit even
 * [MIN_SHIFT] gets none (a shift smaller than the spike buys nothing).
 */
object DialShift {
    const val SHIFT = 250_000L
    /** Half the width of the spike at the radio's center. */
    const val DC_CLEAR = 30_000L
    /** How far a channel keeps from the edge of the span. */
    const val EDGE_GUARD = 40_000L
    /** The smallest shift worth making. */
    const val MIN_SHIFT = 60_000L
    /** HD Radio's digital sidebands reach this far either side of the station's center. */
    const val HD_SIDEBAND = 200_000L
    /** The margin HD keeps between its sidebands and the span edge (the 260 kHz from the center [com.rocketgod.mayhem.core.hd.HdApp.REACH] keeps). */
    const val HD_MARGIN = 60_000L
    /** Dispatch: the width of one of its channels. */
    const val FLEET_BW = 12_500L

    /** The width a plain receiver's channel takes in each mode. */
    fun bw(mode: SdrEngine.Mode): Long = when (mode) {
        SdrEngine.Mode.WFM -> 200_000L; SdrEngine.Mode.NFM -> 12_500L; SdrEngine.Mode.AM -> 10_000L
        SdrEngine.Mode.USB, SdrEngine.Mode.LSB -> 3_000L; SdrEngine.Mode.NONE -> 0L
    }

    /** How far off a channel of width [bw] the radio may sit at [rate] samples per second (0: no room). */
    fun shift(rate: Int, bw: Long, half: Double = rate / 2.0): Long {
        val s = minOf(SHIFT, floor(half - bw / 2.0 - EDGE_GUARD).toLong())
        return if (s >= MIN_SHIFT) s else 0L
    }

    /** The radio's center for a channel dialed at [f]: [shift] above it, or below when above would pass the radio's top. */
    fun loFor(f: Long, shift: Long, min: Long, max: Long): Long {
        var lo = f + shift
        if (lo > max && f - shift >= min) lo = f - shift
        return lo.coerceIn(min, max)
    }

    /** The radio's center for a channel of width [bw] dialed at [f], at [rate]. */
    fun lo(f: Long, rate: Int, bw: Long, min: Long, max: Long): Long = loFor(f, shift(rate, bw), min, max)

    /** Whether a channel of width [bw] at [f] takes in the spike of a radio centered on [lo]. */
    fun onSpike(f: Long, lo: Long, bw: Long): Boolean = abs(f - lo) < bw / 2.0 + DC_CLEAR

    /**
     * A plain receiver's center after a frequency is dialed by hand at [f], with the radio now at [lo]: it stays where
     * it is while the channel is inside the span ([guard] from its edge) and clear of the spike, so the waterfall is
     * not thrown sideways; otherwise it goes to [lo] for the dial.
     */
    fun handLo(f: Long, lo: Long, rate: Int, bw: Long, guard: Long, min: Long, max: Long): Long =
        if (abs(f - lo) > rate / 2 - guard || onSpike(f, lo, bw)) lo(f, rate, bw, min, max) else lo

    /** HD Radio: how far off the station the radio may sit and still hold both sidebands with margin (0: no room). */
    fun hdShift(rate: Int): Long {
        val s = minOf(SHIFT, rate / 2 - HD_SIDEBAND - HD_MARGIN)
        return if (s >= MIN_SHIFT) s else 0L
    }

    /** HD Radio's center after a station is picked by hand: the same rule, with HD's own reach and shift. */
    fun hdHandLo(f: Long, lo: Long, rate: Int, reach: Long, min: Long, max: Long): Long =
        if (abs(f - lo) > reach || onSpike(f, lo, HD_SIDEBAND)) loFor(f, hdShift(rate), min, max) else lo

    /** Dispatch reads carriers out to 0.44 of its rate either side of the center (its own span). */
    fun fleetShift(rate: Int): Long = shift(rate, FLEET_BW, rate * 0.44 - FLEET_BW / 2.0)

    /**
     * Dispatch following one call: halfway between the voice channel and the control channel when both fit, else the
     * voice channel a fifth of the span in. When that would put the voice channel on the spike (a control channel right
     * beside it), the radio goes [shift] above the voice channel instead.
     */
    fun followCenter(voice: Long, cc: Long?, span: Double, shift: Long): Long {
        val c = if (cc != null && abs(voice - cc) < span * 0.8) (voice + cc) / 2 else (voice + span * 0.2).roundToLong()
        return if (shift != 0L && onSpike(voice, c, FLEET_BW)) voice + shift else c
    }

    /**
     * Dispatch locked on a system: the scan window that holds its control channel, unless none does or its center would
     * put the control channel on the spike; then null (the control channel itself is dialed).
     */
    fun lockWindow(cc: Long, windowHz: Long?): Long? = if (windowHz != null && !onSpike(cc, windowHz, FLEET_BW)) windowHz else null
}
