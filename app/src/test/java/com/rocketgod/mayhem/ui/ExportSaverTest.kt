package com.rocketgod.mayhem.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

class ExportSaverTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun stagedBytesReachThePickedFileWhole() {
        val bytes = ByteArray(300_000) { (it * 31 + 7).toByte() }
        val f = stageExport(tmp.newFolder("export"), bytes)
        assertNotNull(f)
        val out = ByteArrayOutputStream()
        assertTrue(writeStaged(f!!.path) { out })
        assertArrayEquals(bytes, out.toByteArray())
        assertFalse("the staged copy is removed once written", f.exists())
    }

    @Test fun lostExportFailsWithoutOpeningTheTarget() {
        var opened = false
        val open = { opened = true; ByteArrayOutputStream() as OutputStream }
        assertFalse(writeStaged("", open))
        assertFalse(writeStaged(File(tmp.root, "gone.bin").path, open))
        assertFalse("a lost export must not write an empty file", opened)
    }

    @Test fun failedWriteReportsFailure() {
        val f = stageExport(tmp.newFolder("export"), ByteArray(10) { 1 })!!
        val broken = object : OutputStream() { override fun write(b: Int) { throw IOException("full") } }
        assertFalse(writeStaged(f.path) { broken })
        assertFalse(writeStaged(stageExport(tmp.root.resolve("e2"), ByteArray(1))!!.path) { null })
    }

    @Test fun newExportClearsAnAbandonedOne() {
        val dir = tmp.newFolder("export")
        val old = stageExport(dir, ByteArray(4))!!
        val new = stageExport(dir, ByteArray(8))!!
        assertFalse(old.exists())
        assertEquals(listOf(new.name), dir.listFiles()!!.map { it.name })
    }
}
