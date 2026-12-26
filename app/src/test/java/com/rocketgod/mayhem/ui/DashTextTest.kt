package com.rocketgod.mayhem.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DashTextTest {
    @Test
    fun connectedShowsTheReadingAsItIs() {
        assertEquals("SIGNAL +12 dB", dashText(true, "SIGNAL +12 dB", "SIGNAL"))
        assertEquals("0", dashText(true, "0"))
    }

    @Test
    fun noRadioKeepsTheLabelAndDashesTheValue() {
        assertEquals("SIGNAL —", dashText(false, "SIGNAL +0 dB", "SIGNAL"))
        assertEquals("—", dashText(false, "0"))
        assertEquals("—", dashText(false, ""))
    }
}
