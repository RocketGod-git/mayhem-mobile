package com.rocketgod.mayhem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GeoCountryNearTest {
    private class Fake(val land: Map<Pair<Double, Double>, String>) {
        val asked = mutableListOf<Pair<Double, Double>>()
        fun lookup(lat: Double, lon: Double): String? { asked += lat to lon; return land[lat to lon] }
    }

    @Test fun aLandPointIsAskedAlone() {
        val f = Fake(mapOf((52.0 to 0.0) to "GB"))
        assertEquals("GB", Geo.countryNear(51.5074 to -0.1278, 52.0 to 0.0, f::lookup))
        assertEquals(listOf(52.0 to 0.0), f.asked)
    }

    @Test fun aSeaPointTakesTheNeighbourNearestTheFix() {
        // Singapore rounds to (1, 104): (2, 104) is Malaysia, (1, 103) and (0, 104) Indonesia
        val land = mapOf((2.0 to 104.0) to "MY", (2.0 to 103.0) to "MY", (1.0 to 103.0) to "ID", (0.0 to 104.0) to "ID", (0.0 to 103.0) to "ID")
        assertEquals("MY", Geo.countryNear(1.45 to 103.9, 1.0 to 104.0, Fake(land)::lookup))
        assertEquals("ID", Geo.countryNear(0.7 to 103.6, 1.0 to 104.0, Fake(land)::lookup))
        // Miami rounds to (26, -80) offshore: (26, -81) is the Everglades
        assertEquals("US", Geo.countryNear(25.76 to -80.19, 26.0 to -80.0, Fake(mapOf((26.0 to -81.0) to "US", (25.0 to -81.0) to "US"))::lookup))
    }

    @Test fun theGeocoderSeesOnlyWholeDegreesInAnOrderTheFixDoesNotChange() {
        val a = Fake(mapOf((22.0 to -159.0) to "US")); val b = Fake(mapOf((22.0 to -159.0) to "US"))
        Geo.countryNear(21.31 to -157.86, 21.0 to -158.0, a::lookup)
        Geo.countryNear(20.6 to -158.4, 21.0 to -158.0, b::lookup)
        assertEquals(a.asked, b.asked)
        assertEquals(9, a.asked.size)
        for ((lat, lon) in a.asked) {
            assertEquals(Math.rint(lat), lat, 0.0); assertEquals(Math.rint(lon), lon, 0.0)
            assertEquals(true, Math.abs(lat - 21.0) <= 1.0 && Math.abs(lon + 158.0) <= 1.0)
        }
    }

    @Test fun neighboursWrapAtTheDateLineAndStopAtThePoles() {
        val f = Fake(mapOf((-17.0 to -179.0) to "FJ"))
        assertEquals("FJ", Geo.countryNear(-17.2 to 179.8, -17.0 to 180.0, f::lookup))
        for ((_, lon) in f.asked) assertEquals(true, lon in -180.0..180.0)
        val p = Fake(emptyMap())
        assertNull(Geo.countryNear(89.8 to 10.0, 90.0 to 10.0, p::lookup))
        for ((lat, _) in p.asked) assertEquals(true, lat <= 90.0)
        assertEquals(6, p.asked.size)
    }
}
