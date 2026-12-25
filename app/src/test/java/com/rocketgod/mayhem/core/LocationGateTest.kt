package com.rocketgod.mayhem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LocationGateTest {
    private fun ask(granted: Boolean = false, manual: Boolean = false, dismissed: Boolean = false, asked: Boolean = false, rationale: Boolean = false) =
        locationAsk(granted, manual, dismissed, asked, rationale)

    @Test fun captureLocationRequiresBothTheCaptureScreenAndPermission() {
        assertEquals(false, canUseCaptureLocation(MayhemApp.DEVICES, true))
        assertEquals(false, canUseCaptureLocation(null, true))
        assertEquals(false, canUseCaptureLocation(MayhemApp.PROTOPIRATE, false))
        assertEquals(true, canUseCaptureLocation(MayhemApp.PROTOPIRATE, true))
    }

    @Test fun grantedUsesLocationWithNoCard() {
        assertEquals(LocationAsk.USE, ask(granted = true))
        assertEquals(LocationAsk.USE, ask(granted = true, dismissed = true, asked = true))
        assertEquals(LocationAsk.USE, ask(granted = true, manual = true))
    }

    @Test fun neverAskedShowsTheCard() {
        assertEquals(LocationAsk.ASK, ask())
    }

    @Test fun deniedOnceShowsTheCardWithTheMessage() {
        assertEquals(LocationAsk.DENIED, ask(asked = true, rationale = true))
    }

    @Test fun permanentlyDeniedSendsToSettings() {
        // asked before, and Android no longer shows the dialog
        assertEquals(LocationAsk.BLOCKED, ask(asked = true, rationale = false))
    }

    @Test fun beforeTheFirstAskTheMissingRationaleIsNotABlock() {
        assertEquals(LocationAsk.ASK, ask(asked = false, rationale = false))
    }

    @Test fun aGridSetByHandCountsAsALocation() {
        assertEquals(LocationAsk.MANUAL, ask(manual = true))
        assertEquals(LocationAsk.MANUAL, ask(manual = true, asked = true))
        assertEquals(LocationAsk.MANUAL, ask(manual = true, asked = true, rationale = true))
    }

    @Test fun notNowHidesTheCardInEveryUnansweredState() {
        assertEquals(LocationAsk.HIDDEN, ask(dismissed = true))
        assertEquals(LocationAsk.HIDDEN, ask(dismissed = true, asked = true, rationale = true))
        assertEquals(LocationAsk.HIDDEN, ask(dismissed = true, asked = true))
    }

    @Test fun everySentenceSaysWhereThePositionGoes() {
        for ((app, why) in LOCATION_WHY) {
            assertTrue("${app.name}: names the screen", why.startsWith(app.title))
            assertTrue("${app.name}: says where it goes", why.contains("It stays on this device") || why.contains("about "))
        }
    }

    private val src = File("src/main/java/com/rocketgod/mayhem")
    private fun files() = src.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    private fun rel(f: File) = f.relativeTo(src).path.replace('\\', '/')

    /** Each pattern may appear only in the files listed with it: everything else goes through [LocationGate]. */
    @Test fun onlyTheGateAsksForOrReadsLocation() {
        assertTrue("source not found from ${File(".").absolutePath}", src.isDirectory)
        val rules = listOf(
            Regex("""\bGeo\.(ask|request)\(""") to emptySet(),
            Regex("""\baskLocation\(""") to setOf("core/Geo.kt", "core/LocationGate.kt", "MainActivity.kt"),
            Regex("""\bGeo\.start\(""") to setOf("core/LocationGate.kt", "MainActivity.kt"),
            Regex("""ACCESS_(FINE|COARSE|BACKGROUND)_LOCATION""") to setOf("core/Geo.kt", "core/LocationGate.kt"),
            Regex("""LocationManager|getLastKnownLocation|requestLocationUpdates|getCurrentLocation|FusedLocation""") to setOf("core/Geo.kt"),
            Regex("""RequestMultiplePermissions""") to setOf("MainActivity.kt"),
        )
        val bad = mutableListOf<String>()
        for (f in files()) {
            val text = f.readText(); val r = rel(f)
            for ((re, allowed) in rules) if (r !in allowed && re.containsMatchIn(text)) bad += "$r: ${re.pattern}"
        }
        assertEquals(emptyList<String>(), bad)
    }

    @Test fun mainActivityAsksOnlyFromTheGate() {
        val main = File(src, "MainActivity.kt").readText()
        // the launcher's only caller is askLocation, and askLocation's only caller is LocationGate.use
        assertEquals(1, Regex("""locationAsk\.launch\(""").findAll(main).count())
        val gate = File(src, "core/LocationGate.kt").readText()
        assertEquals(1, Regex("""askLocation\(""").findAll(gate).count())
        val use = gate.substringAfter("fun use(").substringBefore("\n    }")
        assertTrue(use.contains("askLocation("))
    }
}
