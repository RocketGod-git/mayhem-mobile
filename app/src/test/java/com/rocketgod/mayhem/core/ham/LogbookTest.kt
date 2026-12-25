package com.rocketgod.mayhem.core.ham

import com.rocketgod.mayhem.core.FileSave
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LogbookTest {
    private lateinit var dir: File
    private lateinit var f: File

    @Before fun setUp() { dir = Files.createTempDirectory("logbook").toFile(); f = File(dir, "logbook.json") }
    @After fun tearDown() { FileSave.drain(); dir.deleteRecursively() }

    private fun log(call: String, mode: String = "USB", freq: Long = 14_200_000, notes: String = "") {
        Logbook.prefill(Logbook.Draft(call = call, notes = notes, mode = mode))
        assertEquals(null, Logbook.save(freq, mode))
    }

    private fun onDisk(): List<String> { FileSave.drain(); val a = JSONArray(f.readText()); return (0 until a.length()).map { a.getJSONObject(it).getString("id") } }

    @Test fun corruptFileIsKeptAsideNotOverwritten() {
        val junk = """[{"id":"1700000000000-K1ABC","call":"K1ABC","ts":17000"""
        f.writeText(junk)
        Logbook.load(f)
        assertEquals(0, Logbook.entries.value.size)
        log("W1AW")
        val ids = onDisk()
        assertEquals(1, ids.size)
        assertTrue(ids[0].endsWith("-W1AW"))
        val kept = dir.listFiles()!!.filter { it.name != f.name && it.readText() == junk }
        assertEquals("the unreadable logbook is kept byte for byte", 1, kept.size)
    }

    @Test fun rapidSavesEndWithTheFinalEntries() {
        Logbook.load(f)
        // large early snapshots and a small last one, so an unordered writer finishes the stale ones last
        val big = "x".repeat(50_000)
        for (i in 0 until 60) {
            log("K${i}AB", notes = big)
            if (i % 3 == 2) Logbook.delete(Logbook.entries.value[1].id)
        }
        Logbook.deleteAll()
        log("N0CD")
        assertEquals(Logbook.entries.value.map { it.id }, onDisk())
        Logbook.load(f)
        assertEquals(listOf("N0CD"), Logbook.entries.value.map { it.call })
    }

    @Test fun reimportingTheAppsOwnExportAddsNothing() {
        Logbook.load(f)
        // seconds in TIME_ON, which the export drops
        val start = "<EOH>" +
            "<CALL:5>DL1AB<QSO_DATE:8>20250102<TIME_ON:6>123456<FREQ:9>14.074000<MODE:3>FT8<EOR>" +
            "<CALL:5>JA1XY<QSO_DATE:8>20250102<TIME_ON:6>130015<FREQ:9>7.150000<MODE:3>SSB<SUBMODE:3>LSB<EOR>" +
            "<CALL:5>G4ABC<QSO_DATE:8>20250103<TIME_ON:6>080159<FREQ:10>146.520000<MODE:2>FM<EOR>" +
            "<CALL:5>VK2XX<QSO_DATE:8>20250103<TIME_ON:6>090101<FREQ:9>3.573000<MODE:4>RTTY<EOR>"
        assertEquals(4, Logbook.import(start))
        assertEquals(0, Logbook.import(start))
        for (m in listOf("FM", "NFM", "SSB", "USB", "LSB", "CW", "AM", "DMR", "APRS", "PSK31")) log("W${m.length}X$m".take(6), mode = m, freq = 145_500_000)
        val n = Logbook.entries.value.size
        val adif = toAdif(Logbook.entries.value, "N0CALL", "FN31")
        assertEquals(0, Logbook.import(adif))
        assertEquals(n, Logbook.entries.value.size)

        // same call and minute on another band is a different contact
        val other = "<EOH><CALL:5>DL1AB<QSO_DATE:8>20250102<TIME_ON:6>123410<FREQ:9>7.074000<MODE:3>FT8<EOR>"
        assertEquals(1, Logbook.import(other))
    }
}
