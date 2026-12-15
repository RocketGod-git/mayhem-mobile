package com.rocketgod.mayhem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoCoarseTest {
    @Test fun roundsToTheNearestWholeDegree() {
        assertEquals(52.0 to 0.0, Geo.coarse(51.5074, -0.1278))
        assertEquals(34.0 to -119.0, Geo.coarse(34.2694, -118.7815))
        assertEquals(-34.0 to 151.0, Geo.coarse(-33.8688, 151.2093))
        assertEquals(-23.0 to -47.0, Geo.coarse(-23.4, -46.6))
    }

    @Test fun neverPassesAFractionOrMovesMoreThanHalfADegree() {
        var lat = -89.97
        while (lat < 90.0) {
            var lon = -179.93
            while (lon < 180.0) {
                val (a, b) = Geo.coarse(lat, lon)
                assertEquals("lat $lat", Math.rint(a), a, 0.0)
                assertEquals("lon $lon", Math.rint(b), b, 0.0)
                assertTrue("lat $lat -> $a", Math.abs(a - lat) <= 0.5)
                assertTrue("lon $lon -> $b", Math.abs(b - lon) <= 0.5)
                lon += 0.731
            }
            lat += 0.617
        }
    }
}
