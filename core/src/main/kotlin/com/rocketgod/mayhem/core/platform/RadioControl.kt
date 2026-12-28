package com.rocketgod.mayhem.core.platform

/**
 * The live-control fields the receive engine pushes into the attached driver (read at bring-up and between buffers).
 * Android delegates to the usb/net singletons; desktop supplies its own implementation.
 */
interface RadioControl {
    fun biasTee(on: Boolean)
    fun tunerAgc(on: Boolean)
    fun rtlAgc(on: Boolean)
    fun plutoAgc(on: Boolean)
    fun ppm(v: Int)
    fun directSampling(on: Boolean)
    fun bbFilter(hz: Int)

    /** HackRF and Pluto sample rate. */
    fun targetRateHz(hz: Int)

    /** RTL-SDR sample rate. */
    fun rtlRateHz(hz: Int)

    /** HackRF and RTL-SDR centre frequency; a Pluto keeps its held receive LO unless [plutoHz] says otherwise. */
    fun targetFreqHz(hz: Long, plutoHz: Long? = null)

    /** HackRF's three gain stages, held as the receiver's own targets. */
    fun gains(lna: Int, vga: Int, amp: Boolean)

    /** Pluto's single RF gain. */
    fun plutoGain(db: Int)

    /** RTL-SDR's tuner gain in tenths of a dB. */
    fun rtlGain(tenthDb: Int)
}

/** Read side of the attached radio, for labels, limits and the app's AGC. */
interface RadioFacts {
    fun boardLabel(): String
    fun txActive(): Boolean
    fun plutoHwAgc(): Boolean
    fun targetFreqHz(): Long
    fun maxRtlGainDb(): Double

    /** Labels as the drivers name themselves; empty when the radio is not attached. */
    fun hackRfLabel(): String
    fun plutoLabel(): String
    fun rtlLabel(): String
    fun rtlTuner(): String

    fun hackRfBbFilters(): List<Int>
    fun plutoLimits(): com.rocketgod.mayhem.core.Radio.Limits
    fun rtlHfReady(): Boolean
    fun rtlCanDirectSample(): Boolean

    fun networkActive(): Boolean
    fun networkLabel(): String
    fun networkTuner(): String
    fun networkHfReady(): Boolean
    fun networkCanDirectSample(): Boolean
}
