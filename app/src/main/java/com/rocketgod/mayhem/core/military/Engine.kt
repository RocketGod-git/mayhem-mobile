package com.rocketgod.mayhem.core.military

import com.rocketgod.mayhem.core.IqProcessor
import com.rocketgod.mayhem.core.airband.AirbandEngine

/*
 * The Military app's receiver: the bands picked, on whatever span the radio is on now. On HF (below 30 MHz) the HFGCS
 * voice watcher and the ALE reader share the span; on UHF the military aviation receiver (Airband's, on its own
 * channels) takes it. The app moves the span between the bands picked. Twin of web dsp/military/engine.ts.
 */

enum class MilBand { HFGCS, ALE, UHF }
val MIL_BANDS: List<MilBand> = MilBand.entries

class MilitaryEngine(
    clock: () -> Double = { System.currentTimeMillis().toDouble() },
    perf: () -> Double = { System.nanoTime() / 1e6 },
) : IqProcessor {
    val hf = HfgcsEngine(clock, perf)
    val ale = AleScanner(clock, perf)
    val uhf = AirbandEngine(clock, perf, name = "Military air")
    /** The bands picked: a band not picked is not run even when its span is up. */
    @Volatile var on: Map<MilBand, Boolean> = MIL_BANDS.associateWith { true }
    @Volatile private var center = 9_870_000L

    var centerHz: Long
        get() = center
        set(hz) {
            val was = onHf
            center = hz
            // coming back to HF from UHF: what was open there closes, and the measurements start over on the new signal
            if (hz < HF_TOP_HZ) {
                if (!was || hf.centerHz != hz) { hf.centerHz = hz; hf.restart() }
                if (!was || ale.centerHz != hz) { ale.centerHz = hz; ale.restart() }
            } else uhf.centerHz = hz
        }
    /** Whether the span is on HF now. */
    val onHf: Boolean get() = center < HF_TOP_HZ

    override val producesAudio = true
    override fun reset(rate: Int) { /* each part resets itself on its first block at a new rate */ }
    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        if (onHf) {
            if (on[MilBand.HFGCS] == true) hf.onIq(iq, len, rate)
            if (on[MilBand.ALE] == true) ale.onIq(iq, len, rate)
        } else if (on[MilBand.UHF] == true) uhf.onIq(iq, len, rate)
    }
    /** The audio of the band the span is on (the other band's receiver keeps nothing new). */
    override fun drainAudio(dst: FloatArray, max: Int): Int {
        val a = if (onHf) hf else uhf; val b = if (onHf) uhf else hf
        val n = a.drainAudio(dst, max)
        // a replay started from the other band's list still plays
        return if (n > 0) n else b.drainAudio(dst, max)
    }
}
