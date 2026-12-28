package com.rocketgod.mayhem

import com.rocketgod.mayhem.core.platform.BuildInfo
import com.rocketgod.mayhem.core.platform.CorePlatform
import com.rocketgod.mayhem.core.platform.CorePlatformServices
import com.rocketgod.mayhem.core.platform.AppState
import com.rocketgod.mayhem.core.platform.AudioOutputs
import com.rocketgod.mayhem.core.platform.DeviceInfo
import com.rocketgod.mayhem.core.platform.KeyValueStore
import com.rocketgod.mayhem.core.platform.LogSink
import com.rocketgod.mayhem.core.platform.Threads
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagTest {
    @Test
    fun logReachesPlatformSinkAndBuffer() {
        val sunk = mutableListOf<String>()
        CorePlatform.install(object : CorePlatformServices {
            override val log = LogSink { tag, message -> sunk.add("$tag $message") }
            override val build = BuildInfo("1.2.3", 42, "abc123")
            override val device = DeviceInfo("Android 15 (API 35)", "Test Model", "x86_64")
            override val paths = com.rocketgod.mayhem.core.platform.AppPaths(File("files"), File("cache"), null)
            override val audio = object : AudioOutputs {
                override fun maxOutputChannels() = 2
                override fun watch(onChange: () -> Unit) = Unit
                override fun stopWatching() = Unit
                override fun open(channels: Int) = null
            }
            override val threads = object : Threads {
                override fun audioThread() = Unit
                override fun urgentAudioThread() = Unit
                override fun maxPriorityThread() = Unit
                override fun nice(n: Int) = Unit
            }
            override val apps = object : AppState {
                override fun playing() = null
                override fun sweepPass() = -1
                override fun sweepPeakRms() = 0.0
                override fun scannerActive() = false
            }
            override val radio = object : com.rocketgod.mayhem.core.platform.RadioControl {
                override fun biasTee(on: Boolean) = Unit
                override fun tunerAgc(on: Boolean) = Unit
                override fun rtlAgc(on: Boolean) = Unit
                override fun plutoAgc(on: Boolean) = Unit
                override fun ppm(v: Int) = Unit
                override fun directSampling(on: Boolean) = Unit
                override fun bbFilter(hz: Int) = Unit
                override fun targetRateHz(hz: Int) = Unit
                override fun rtlRateHz(hz: Int) = Unit
                override fun targetFreqHz(hz: Long, plutoHz: Long?) = Unit
                override fun gains(lna: Int, vga: Int, amp: Boolean) = Unit
                override fun plutoGain(db: Int) = Unit
                override fun rtlGain(tenthDb: Int) = Unit
            }
            override val radioFacts = object : com.rocketgod.mayhem.core.platform.RadioFacts {
                override fun boardLabel() = ""
                override fun txActive() = false
                override fun plutoHwAgc() = false
                override fun targetFreqHz() = 0L
                override fun maxRtlGainDb() = 0.0
                override fun hackRfLabel() = ""
                override fun plutoLabel() = ""
                override fun rtlLabel() = ""
                override fun rtlTuner() = ""
                override fun hackRfBbFilters() = emptyList<Int>()
                override fun plutoLimits() = com.rocketgod.mayhem.core.Radio.HACKRF
                override fun rtlHfReady() = false
                override fun rtlCanDirectSample() = false
                override fun networkActive() = false
                override fun networkLabel() = ""
                override fun networkTuner() = ""
                override fun networkHfReady() = false
                override fun networkCanDirectSample() = false
            }
            override fun radioLabel() = "HackRF One"
            override fun keyValue(name: String): KeyValueStore = object : KeyValueStore {
                override fun getString(key: String): String? = null
                override fun putString(key: String, value: String?) = Unit
                override fun getBoolean(key: String, default: Boolean): Boolean = default
                override fun putBoolean(key: String, value: Boolean) = Unit
                override fun getLong(key: String, default: Long): Long = default
                override fun putLong(key: String, value: Long) = Unit
                override fun getInt(key: String, default: Int): Int = default
                override fun putInt(key: String, value: Int) = Unit
                override fun contains(key: String): Boolean = false
                override fun remove(key: String) = Unit
                override fun edit(block: (KeyValueStore.Editor) -> Unit) = Unit
            }
        })
        Diag.clear()

        Diag.log("hello")

        assertEquals(listOf("Mayhem hello"), sunk)
        assertTrue(Diag.lines.value.last().endsWith("hello"))
        assertTrue(Diag.header()[0].contains("1.2.3"))
        assertEquals("Radio HackRF One", Diag.header()[3])
    }

    @Test
    fun clearEmptiesTheBuffer() {
        Diag.log("x")
        Diag.clear()
        assertTrue(Diag.lines.value.isEmpty())
    }
}
