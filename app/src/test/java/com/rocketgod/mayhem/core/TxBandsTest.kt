package com.rocketgod.mayhem.core

import android.content.SharedPreferences
import com.rocketgod.mayhem.usb.HackRfOne
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class TxBandsTest {
    private val vectors = JSONObject(File("../testdata/vectors/tx-bands.json").readText())

    private class Prefs(private val m: Map<String, Any?>) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = m.toMutableMap()
        override fun getString(key: String?, defValue: String?) = m[key] as String? ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = m[key] as Int? ?: defValue
        override fun getLong(key: String?, defValue: Long) = m[key] as Long? ?: defValue
        override fun getFloat(key: String?, defValue: Float) = m[key] as Float? ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = m[key] as Boolean? ?: defValue
        override fun contains(key: String?) = m.containsKey(key)
        override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    // A HackRF that is streaming and records every job handed to it instead of keying.
    private val jobs = mutableListOf<HackRfOne.TxJob>()
    private lateinit var realPipe: Tx.Pipe

    @Before fun setUp() {
        realPipe = Tx.pipe
        Tx.pipe = object : Tx.Pipe {
            override val running = true
            override fun transmit(job: HackRfOne.TxJob): Boolean { jobs += job; return true }
            override fun abort() {}
        }
        Radio.attached(Radio.Kind.HACKRF)
        Tx.acknowledgeSafety()
        ready(protected = false)
    }

    @After fun tearDown() {
        Tx.pipe = realPipe
        Tx.armSafety()
        Radio.attached(Radio.Kind.NONE)
        Tx.load(Prefs(emptyMap()))
    }

    private fun ready(protected: Boolean) = Tx.load(Prefs(mapOf("tx_enabled" to true, "tx_protected_bands" to protected)))

    @Test fun bandTableIsTheSharedTable() {
        val want = vectors.getJSONArray("bands")
        assertEquals(want.length(), TxBands.BLOCKED.size)
        for (i in 0 until want.length()) {
            val b = want.getJSONObject(i)
            assertEquals(TxBands.Band(b.getString("name"), b.getLong("loHz"), b.getLong("hiHz")), TxBands.BLOCKED[i])
        }
    }

    @Test fun frequencyVectors() {
        val cases = vectors.getJSONArray("frequencies")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val hz = c.getLong("hz")
            assertEquals("$hz Hz", if (c.isNull("blocked")) null else c.getString("blocked"), TxBands.blocked(hz)?.name)
        }
    }

    @Test fun spanVectors() {
        val cases = vectors.getJSONArray("spans")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val lo = c.getLong("loHz"); val hi = c.getLong("hiHz")
            assertEquals("$lo-$hi Hz", if (c.isNull("blocked")) null else c.getString("blocked"), TxBands.blocked(lo, hi)?.name)
        }
    }

    @Test fun freshInstallStartsWithTransmitAndOverrideOff() {
        Tx.load(Prefs(emptyMap()))
        assertFalse(Tx.enabled.value)
        assertFalse(Tx.allowProtected.value)
    }

    @Test fun savedTransmitChoiceIsKept() {
        Tx.load(Prefs(mapOf("tx_enabled" to true)))
        assertTrue(Tx.enabled.value)
        Tx.load(Prefs(mapOf("tx_enabled" to false)))
        assertFalse(Tx.enabled.value)
        Tx.load(Prefs(mapOf("tx_protected_bands" to true)))
        assertTrue(Tx.allowProtected.value)
    }

    @Test fun protectedFrequencyNeverReachesTheRadioUntilTheOverrideIsOn() {
        for (hz in listOf(1_575_420_000L, 121_500_000L, 243_000_000L, 406_025_000L, 1_030_000_000L, 881_520_000L, 2_140_000_000L)) {
            ready(protected = false); jobs.clear()
            assertFalse("$hz Hz", Tx.sigGen(hz, Tx.SigMode.CW))
            assertTrue("$hz Hz keyed", jobs.isEmpty())
            assertEquals("blocked: ${TxBands.blocked(hz)!!.name}. Allow protected bands in Settings", Tx.status.value)
            ready(protected = true)
            assertTrue("$hz Hz with the override", Tx.sigGen(hz, Tx.SigMode.CW))
            assertEquals(1, jobs.size)
            Tx.stop(); forceIdle()
        }
    }

    @Test fun openFrequencyTransmitsWithTheOverrideOff() {
        assertTrue(Tx.sigGen(433_920_000L, Tx.SigMode.CW))
        assertEquals(1, jobs.size)
        forceIdle()
    }

    @Test fun adsbNeedsTheOverride() {
        assertFalse(Tx.adsb("ABCDEF", 0L))
        assertTrue(jobs.isEmpty())
        assertTrue(Tx.status.value, Tx.status.value.contains("1090 MHz ADS-B"))
        ready(protected = true)
        assertTrue(Tx.adsb("ABCDEF", 0L))
        assertEquals(1_090_000_000L, jobs.single().freqHz)
        forceIdle()
    }

    @Test fun adsbRefusesMissingOrMalformedIcao() {
        ready(protected = true)
        for (icao in listOf("", "   ", "000000", "A19E4", "GGGGGG", "A19E431")) {
            assertFalse("'$icao'", Tx.adsb(icao, 0L))
            assertTrue("'$icao' keyed", jobs.isEmpty())
            assertTrue(Tx.status.value, Tx.status.value.startsWith("ICAO address"))
        }
    }

    @Test fun hopperIsRefusedWhenAnyHopIsProtected() {
        assertFalse(Tx.frequencyHopper(longArrayOf(433_100_000L, 433_500_000L, 1_090_000_000L), 20))
        assertTrue(jobs.isEmpty())
        assertTrue(Tx.status.value, Tx.status.value.contains("1090 MHz ADS-B"))
        assertTrue(Tx.frequencyHopper(longArrayOf(433_100_000L, 433_500_000L), 20))
        forceIdle()
    }

    @Test fun replayIsRefusedWhenItsRateReachesAProtectedBand() {
        val dir = kotlin.io.path.createTempDirectory("txbands").toFile()
        try {
            val c8 = File(dir, "x.c8").apply { writeBytes(ByteArray(64)) }
            val side = File(dir, "x.txt")
            side.writeText("center_frequency=1555000000\nsample_rate=10000000\n")
            assertFalse(Tx.replay(c8))
            assertTrue(Tx.status.value, Tx.status.value.contains("GNSS L1"))
            side.writeText("center_frequency=1550000000\nsample_rate=10000000\n")
            assertTrue(Tx.replay(c8))
            forceIdle()
        } finally { dir.deleteRecursively() }
    }

    // The stand-in radio never finishes a job, so end it the way the radio would.
    private fun forceIdle() { jobs.lastOrNull()?.onDone?.invoke(null); jobs.clear() }
}
