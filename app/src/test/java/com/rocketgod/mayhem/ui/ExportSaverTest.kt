package com.rocketgod.mayhem.ui

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.Serializable
import kotlin.coroutines.EmptyCoroutineContext

class ExportSaverTest {
    @get:Rule val tmp = TemporaryFolder()

    private class NoApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun onClear() {}
    }

    // an activity's saved state holds only what a Bundle can, which a Serializable stands in for here
    private fun compose(restored: Map<String, List<Any?>>?, content: @Composable () -> Unit): Pair<Composition, SaveableStateRegistry> {
        val registry = SaveableStateRegistry(restored) { it is Serializable }
        val c = Composition(NoApplier(), Recomposer(EmptyCoroutineContext))
        c.setContent { CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { content() } }
        return c to registry
    }

    @Test fun pendingExportSurvivesRecreationWhileThePickerIsOpen() {
        var held: StagedExport? = null
        val screen: @Composable () -> Unit = { held = rememberStagedExport() }
        val (first, registry) = compose(null, screen)
        val before = held!!
        before.path = "/cache/export/export123.bin"; before.name = "scan.csv"
        val saved = registry.performSave()
        first.dispose()

        val (second, _) = compose(saved, screen)
        val after = held
        assertNotSame(before, after)
        assertEquals("/cache/export/export123.bin", after!!.path)
        assertEquals("scan.csv", after.name)
        second.dispose()
    }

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
