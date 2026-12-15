package com.rocketgod.mayhem

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatesTest {
    @Test fun offersOnlyAHigherVersion() {
        assertTrue(AppUpdates.isNewer("v0.9.99", "0.9.98"))
        assertTrue(AppUpdates.isNewer("0.9.100", "0.9.98"))
        assertTrue(AppUpdates.isNewer("0.10.0", "0.9.98"))
        assertTrue(AppUpdates.isNewer("1.0.0", "0.9.98"))
        assertTrue(AppUpdates.isNewer("1.0.1", "1.0"))
    }

    @Test fun neverOffersTheSameOrAnOlderVersion() {
        assertFalse(AppUpdates.isNewer("0.9.98", "0.9.98"))
        assertFalse(AppUpdates.isNewer("v0.9.98", "0.9.98"))
        assertFalse(AppUpdates.isNewer("0.9.97", "0.9.98"))
        assertFalse(AppUpdates.isNewer("0.9.98", "0.9.100"))
        assertFalse(AppUpdates.isNewer("0.9.99", "0.10.0"))
        assertFalse(AppUpdates.isNewer("1.0", "1.0.0"))
        assertFalse(AppUpdates.isNewer("0.9.98", "0.9.98-test"))
    }

    @Test fun neverOffersAnUnreadableVersion() {
        assertFalse(AppUpdates.isNewer("latest", "0.9.98"))
        assertFalse(AppUpdates.isNewer("", "0.9.98"))
        assertFalse(AppUpdates.isNewer("0.9.99", ""))
    }
}
