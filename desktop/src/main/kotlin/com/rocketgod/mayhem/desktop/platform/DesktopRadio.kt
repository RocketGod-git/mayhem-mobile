package com.rocketgod.mayhem.desktop.platform

import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.platform.AppState
import com.rocketgod.mayhem.core.platform.RadioControl
import com.rocketgod.mayhem.core.platform.RadioFacts
import com.rocketgod.mayhem.desktop.usb.DesktopHackRf

/** The engine's live controls land in the desktop HackRF transport's fields. */
class DesktopRadioControl : RadioControl {
    override fun biasTee(on: Boolean) {
        DesktopHackRf.biasT = on
    }

    override fun tunerAgc(on: Boolean) = Unit
    override fun rtlAgc(on: Boolean) = Unit
    override fun plutoAgc(on: Boolean) = Unit

    override fun ppm(v: Int) {
        DesktopHackRf.ppm = v
    }

    override fun directSampling(on: Boolean) = Unit

    override fun bbFilter(hz: Int) {
        DesktopHackRf.bbFilterHz = hz
    }

    override fun targetRateHz(hz: Int) {
        DesktopHackRf.targetRateHz = hz
    }

    override fun rtlRateHz(hz: Int) = Unit

    override fun targetFreqHz(hz: Long, plutoHz: Long?) {
        DesktopHackRf.targetFreqHz = hz
    }

    override fun gains(lna: Int, vga: Int, amp: Boolean) {
        DesktopHackRf.ovrLnaDb = lna
        DesktopHackRf.ovrVgaDb = vga
        DesktopHackRf.ovrAmp = if (amp) 1 else 0
    }

    override fun plutoGain(db: Int) = Unit
    override fun rtlGain(tenthDb: Int) = Unit
}

/** What the engine and the RADIO panel read back from the desktop HackRF transport. */
class DesktopRadioFacts : RadioFacts {
    override fun boardLabel(): String = DesktopHackRf.boardLabel
    override fun txActive(): Boolean = false
    override fun plutoHwAgc(): Boolean = false
    override fun targetFreqHz(): Long = DesktopHackRf.targetFreqHz
    override fun maxRtlGainDb(): Double = 0.0

    override fun hackRfLabel(): String =
        DesktopHackRf.boardLabel.ifEmpty { "HackRF" } + if (DesktopHackRf.firmware.isNotEmpty()) " · fw ${DesktopHackRf.firmware}" else ""
    override fun plutoLabel(): String = ""
    override fun rtlLabel(): String = ""
    override fun rtlTuner(): String = ""

    override fun hackRfBbFilters(): List<Int> = DesktopHackRf.BB_FILTER_BW.toList()
    override fun plutoLimits(): Radio.Limits = Radio.HACKRF
    override fun rtlHfReady(): Boolean = false
    override fun rtlCanDirectSample(): Boolean = false

    override fun networkActive(): Boolean = false
    override fun networkLabel(): String = ""
    override fun networkTuner(): String = ""
    override fun networkHfReady(): Boolean = false
    override fun networkCanDirectSample(): Boolean = false
}

/** The app layer the engine asks about; the desktop launcher does not exist yet. */
class DesktopAppState : AppState {
    override fun playing(): MayhemApp? = null
    override fun sweepPass(): Int = -1
    override fun sweepPeakRms(): Double = 0.0
    override fun scannerActive(): Boolean = false
}
