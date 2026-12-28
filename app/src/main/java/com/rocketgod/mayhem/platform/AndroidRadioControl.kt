package com.rocketgod.mayhem.platform

import com.rocketgod.mayhem.core.platform.RadioControl
import com.rocketgod.mayhem.core.platform.RadioFacts
import com.rocketgod.mayhem.usb.HackRfOne
import com.rocketgod.mayhem.usb.PlutoSdr
import com.rocketgod.mayhem.usb.RtlSdr

/** Writes the engine's live-control fields into the same usb singletons the Android app always used. */
class AndroidRadioControl : RadioControl {
    override fun biasTee(on: Boolean) {
        RtlSdr.targetBiasTee = on
        HackRfOne.biasT = on
    }

    override fun tunerAgc(on: Boolean) {
        RtlSdr.tunerAgc = on
        PlutoSdr.hwAgc = on
    }

    override fun rtlAgc(on: Boolean) {
        RtlSdr.rtlAgc = on
    }

    override fun plutoAgc(on: Boolean) {
        PlutoSdr.hwAgc = on
    }

    override fun ppm(v: Int) {
        RtlSdr.ppm = v
        HackRfOne.ppm = v
        PlutoSdr.ppm = v
    }

    override fun directSampling(on: Boolean) {
        RtlSdr.setDirectSampling(on)
    }

    override fun bbFilter(hz: Int) {
        HackRfOne.bbFilterHz = hz
    }

    override fun targetRateHz(hz: Int) {
        HackRfOne.targetRateHz = hz
        PlutoSdr.targetRateHz = hz
    }

    override fun rtlRateHz(hz: Int) {
        RtlSdr.targetRateHz = hz
    }

    override fun targetFreqHz(hz: Long, plutoHz: Long?) {
        HackRfOne.targetFreqHz = hz
        RtlSdr.targetFreqHz = hz
        PlutoSdr.targetFreqHz = plutoHz ?: hz
    }

    override fun gains(lna: Int, vga: Int, amp: Boolean) {
        HackRfOne.ovrLnaDb = lna
        HackRfOne.ovrVgaDb = vga
        HackRfOne.ovrAmp = if (amp) 1 else 0
    }

    override fun plutoGain(db: Int) {
        PlutoSdr.targetGainDb = db
    }

    override fun rtlGain(tenthDb: Int) {
        RtlSdr.targetGainTenthDb = tenthDb
    }
}

class AndroidRadioFacts : RadioFacts {
    override fun boardLabel(): String = HackRfOne.boardLabel
    override fun txActive(): Boolean = HackRfOne.txActive
    override fun plutoHwAgc(): Boolean = PlutoSdr.hwAgc
    override fun targetFreqHz(): Long = HackRfOne.targetFreqHz
    override fun maxRtlGainDb(): Double = RtlSdr.MAX_GAIN_DB

    override fun hackRfLabel(): String =
        HackRfOne.boardLabel.ifEmpty { "HackRF" } + if (HackRfOne.firmware.isNotEmpty()) " · fw ${HackRfOne.firmware}" else ""
    override fun plutoLabel(): String = PlutoSdr.label + if (PlutoSdr.firmware.isNotEmpty()) " · fw ${PlutoSdr.firmware}" else ""
    override fun rtlLabel(): String = if (networkActive()) com.rocketgod.mayhem.net.RtlTcp.label else RtlSdr.label
    override fun rtlTuner(): String = if (networkActive()) com.rocketgod.mayhem.net.RtlTcp.tuner else RtlSdr.tuner
    override fun hackRfBbFilters(): List<Int> = HackRfOne.BB_FILTER_BW.toList()
    override fun plutoLimits(): com.rocketgod.mayhem.core.Radio.Limits = PlutoSdr.limits
    override fun rtlHfReady(): Boolean = if (networkActive()) com.rocketgod.mayhem.net.RtlTcp.hfReady else RtlSdr.hfReady
    override fun rtlCanDirectSample(): Boolean = if (networkActive()) com.rocketgod.mayhem.net.RtlTcp.canDirectSample else RtlSdr.canDirectSample
    override fun networkActive(): Boolean = com.rocketgod.mayhem.net.RtlTcp.active
    override fun networkLabel(): String = com.rocketgod.mayhem.net.RtlTcp.label
    override fun networkTuner(): String = com.rocketgod.mayhem.net.RtlTcp.tuner
    override fun networkHfReady(): Boolean = com.rocketgod.mayhem.net.RtlTcp.hfReady
    override fun networkCanDirectSample(): Boolean = com.rocketgod.mayhem.net.RtlTcp.canDirectSample
}
