package com.rocketgod.mayhem.platform

import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.platform.AppState

/** The two app-layer facts the shared engine still needs. */
class AndroidAppState : AppState {
    override fun playing(): MayhemApp? = Apps.playing()

    override fun sweepPass(): Int = Apps.sweep.value?.sweeps?.value ?: -1

    override fun sweepPeakRms(): Double = Apps.sweep.value?.passPeakRms ?: 0.0

    override fun scannerActive(): Boolean = com.rocketgod.mayhem.core.Scanner.active.value
}
