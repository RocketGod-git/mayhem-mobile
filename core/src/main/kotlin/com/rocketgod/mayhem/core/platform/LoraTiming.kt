package com.rocketgod.mayhem.core.platform

/** The LoRa scanner's timing hooks the DSP loop needs, without the engine depending on the LoRa package. */
interface LoraTiming {
    val loraAtMs: Long
    fun gap(back: Long, slack: Long = 0L)
    fun load(dropShare: Double, skippedSec: Double)
    val skipped: Long
    val busy: Double
    var onLosing: ((Int) -> Unit)?
    fun takeLevel(): Pair<Double, Double>
}
