package com.rocketgod.mayhem.desktop.platform

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The settings file seam: typed round-trip, rollback when a commit fails, quarantine of a file that cannot be read. */
class DesktopKeyValueStoreTest {

    private fun tempFile(): File = File(Files.createTempDirectory("mayhem-store").toFile(), "mayhem.properties")

    @Test
    fun taggedValuesSurviveAReload() {
        val file = tempFile()
        val store = DesktopKeyValueStore(file)
        store.putString("dial", "100100000")
        store.putBoolean("bias", true)
        store.putLong("rate", 2_000_000L)
        store.putInt("gain", 24)
        assertNull(store.lastError)

        // A fresh instance reads the file, so this covers the whole write path, not just the in-memory map.
        val reloaded = DesktopKeyValueStore(file)
        assertEquals("100100000", reloaded.getString("dial"))
        assertTrue(reloaded.getBoolean("bias", false))
        assertEquals(2_000_000L, reloaded.getLong("rate", 0L))
        assertEquals(24, reloaded.getInt("gain", 0))
        // The type tag is what stops a long from coming back as the string "2000000" or as an int.
        assertEquals(0, reloaded.getInt("rate", 0))
        assertNull(reloaded.getString("rate"))
        assertFalse(reloaded.getBoolean("dial", false))

        reloaded.remove("dial")
        assertNull(DesktopKeyValueStore(file).getString("dial"))
    }

    @Test
    fun aFailedCommitRollsMemoryBack() {
        val dir = Files.createTempDirectory("mayhem-store").toFile()
        // The parent below is a regular file, so mkdirs and the temp write both fail: the commit cannot land.
        val blocked = File(dir, "blocked").apply { writeText("not a directory") }
        val store = DesktopKeyValueStore(File(blocked, "mayhem.properties"))

        store.putString("dial", "92300000")
        assertNull(store.getString("dial"))
        assertNotNull(store.lastError)

        // edit() is one transaction over the same commit, so its block rolls back as a whole.
        store.edit { it.putString("dial", "92300000"); it.putInt("gain", 24) }
        assertNull(store.getString("dial"))
        assertEquals(0, store.getInt("gain", 0))
        assertNotNull(store.lastError)
    }

    @Test
    fun anUnreadableFileIsKeptAsideAsBad() {
        val file = tempFile()
        // A malformed \u escape is what Properties.load rejects; the old contents must not be lost or overwritten.
        val damaged = "stale=s:old\ndial=\\uZZZZ\n"
        file.writeText(damaged)

        val store = DesktopKeyValueStore(file)
        assertNull(store.getString("stale"))
        assertEquals(damaged, File(file.parentFile, "${file.name}.bad").readText())
        assertFalse(file.exists())

        store.putString("dial", "92300000")
        val reloaded = DesktopKeyValueStore(file)
        assertEquals("92300000", reloaded.getString("dial"))
        assertNull(reloaded.getString("stale"))
    }
}
