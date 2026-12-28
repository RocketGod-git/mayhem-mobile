package com.rocketgod.mayhem

import com.rocketgod.mayhem.core.platform.BuildInfo
import com.rocketgod.mayhem.core.platform.CorePlatform
import com.rocketgod.mayhem.core.platform.CorePlatformServices
import com.rocketgod.mayhem.core.platform.DeviceInfo
import com.rocketgod.mayhem.core.platform.KeyValueStore
import com.rocketgod.mayhem.core.platform.LogSink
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
            override fun radioLabel() = "HackRF One"
            override fun keyValue(name: String): KeyValueStore = object : KeyValueStore {
                override fun getString(key: String): String? = null
                override fun putString(key: String, value: String?) = Unit
                override fun getBoolean(key: String, default: Boolean): Boolean = default
                override fun putBoolean(key: String, value: Boolean) = Unit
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
