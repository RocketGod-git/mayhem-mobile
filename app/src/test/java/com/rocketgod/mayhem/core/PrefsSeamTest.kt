package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.core.platform.AppPaths
import com.rocketgod.mayhem.core.platform.AppState
import com.rocketgod.mayhem.core.platform.AudioOutputs
import com.rocketgod.mayhem.core.platform.BuildInfo
import com.rocketgod.mayhem.core.platform.CorePlatform
import com.rocketgod.mayhem.core.platform.CorePlatformServices
import com.rocketgod.mayhem.core.platform.DeviceInfo
import com.rocketgod.mayhem.core.platform.KeyValueStore
import com.rocketgod.mayhem.core.platform.LogSink
import com.rocketgod.mayhem.core.platform.Threads
import com.rocketgod.mayhem.core.MayhemApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Round-trips the migrated preferences consumers through a fake store, guarding key names and write grouping. */
class PrefsSeamTest {
    private lateinit var store: FakeStore

    @Before
    fun installFakePlatform() {
        store = FakeStore()
        CorePlatform.install(object : CorePlatformServices {
            override val log = LogSink { _, _ -> }
            override val build = BuildInfo("test", 0, "test")
            override val device = DeviceInfo("test", "test", "test")
            override val paths = AppPaths(File("files"), File("cache"), null)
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
            override fun radioLabel() = "none attached"
            override fun keyValue(name: String): KeyValueStore = store
        })
    }

    @Test
    fun stationRoundTrips() {
        store.putString(
            "station",
            """{"call":"N0CALL","name":"Operator","grid":"FN31","license":"TEST","dmrId":"1","aprsSsid":"7"}""",
        )
        Station.load()
        assertEquals("N0CALL", Station.info.value.call)

        Station.update { it.copy(name = "New Name") }
        assertTrue(store.strings["station"]!!.contains("New Name"))
        Station.load()
        assertEquals("New Name", Station.info.value.name)
    }

    @Test
    fun bookmarksLoadTheSavedList() {
        store.putString("bookmarks", """[{"name":"Test","hz":100000000,"mode":"NFM"}]""")
        Bookmarks.load()
        assertEquals(1, Bookmarks.list.value.size)
        assertEquals("Test", Bookmarks.list.value.first().name)
    }

    @Test
    fun navBarReadsAndWritesItsGroupInOneEdit() {
        store.putString("nav_order", "METERS")
        NavBar.load()
        assertTrue(NavBar.order.value.isNotEmpty())
        assertEquals(1, store.edits) // load syncs order, checked and known in one transaction

        NavBar.setFlightBand(MayhemApp.HFDL)
        assertEquals(2, store.edits) // the coupled band keys land together
        assertEquals("HFDL", store.strings["flight_band"])
        assertEquals(false, store.booleans["flight_band_vdl"])
    }
}

private class FakeStore : KeyValueStore {
    val strings = mutableMapOf<String, String?>()
    val booleans = mutableMapOf<String, Boolean>()
    var edits = 0

    override fun getString(key: String): String? = strings[key]

    override fun putString(key: String, value: String?) {
        strings[key] = value
    }

    override fun getBoolean(key: String, default: Boolean): Boolean = booleans[key] ?: default

    override fun putBoolean(key: String, value: Boolean) {
        booleans[key] = value
    }

    override fun getLong(key: String, default: Long): Long = strings[key]?.toLongOrNull() ?: default

    override fun putLong(key: String, value: Long) {
        strings[key] = value.toString()
    }

    override fun getInt(key: String, default: Int): Int = strings[key]?.toIntOrNull() ?: default

    override fun putInt(key: String, value: Int) {
        strings[key] = value.toString()
    }

    override fun contains(key: String): Boolean = strings.containsKey(key) || booleans.containsKey(key)

    override fun remove(key: String) {
        strings.remove(key)
        booleans.remove(key)
    }

    override fun edit(block: (KeyValueStore.Editor) -> Unit) {
        edits++
        block(object : KeyValueStore.Editor {
            override fun putString(key: String, value: String?) {
                strings[key] = value
            }

            override fun putBoolean(key: String, value: Boolean) {
                booleans[key] = value
            }

            override fun putLong(key: String, value: Long) {
                strings[key] = value.toString()
            }

            override fun putInt(key: String, value: Int) {
                strings[key] = value.toString()
            }

            override fun remove(key: String) {
                strings.remove(key)
                booleans.remove(key)
            }
        })
    }
}
