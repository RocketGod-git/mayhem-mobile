package com.rocketgod.mayhem.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

internal fun stageExport(dir: File, bytes: ByteArray): File? = runCatching {
    dir.mkdirs()
    dir.listFiles()?.forEach { it.delete() }
    File.createTempFile("export", ".bin", dir).also { it.writeBytes(bytes) }
}.getOrNull()

internal fun writeStaged(path: String, open: () -> OutputStream?): Boolean {
    val f = if (path.isEmpty()) null else File(path)
    if (f == null || !f.isFile) return false
    return try {
        val out = open() ?: return false
        out.use { o -> f.inputStream().use { it.copyTo(o) } }
        true
    } catch (_: Exception) {
        false
    } finally {
        f.delete()
    }
}

internal class StagedExport(path: String = "", name: String = "") {
    var path by mutableStateOf(path)
    var name by mutableStateOf(name)
    fun clear() { path = ""; name = "" }
    companion object { val saver = listSaver<StagedExport, String>({ listOf(it.path, it.name) }, { StagedExport(it[0], it[1]) }) }
}

// the bytes wait in a cache file while the picker is open: plain state is lost if the activity is recreated meanwhile
@Composable
internal fun rememberStagedExport(): StagedExport = rememberSaveable(saver = StagedExport.saver) { StagedExport() }

@Composable
internal fun rememberBytesSaver(mime: String, onSaved: (String) -> Unit = {}): (String, ByteArray) -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val staged = rememberStagedExport()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        val path = staged.path; val name = staged.name
        staged.clear()
        scope.launch {
            if (uri == null) { if (path.isNotEmpty()) withContext(Dispatchers.IO) { File(path).delete() }; return@launch }
            val gone = withContext(Dispatchers.IO) { path.isEmpty() || !File(path).isFile }
            val ok = !gone && withContext(Dispatchers.IO) { writeStaged(path) { ctx.contentResolver.openOutputStream(uri) } }
            if (ok) onSaved(name)
            else Toast.makeText(ctx, if (gone) "Could not save the file, export it again" else "Could not save the file", Toast.LENGTH_LONG).show()
        }
    }
    return remember(launcher, scope, staged) {
        { name, bytes ->
            scope.launch {
                val f = withContext(Dispatchers.IO) { stageExport(File(ctx.cacheDir, "export"), bytes) }
                if (f == null) { Toast.makeText(ctx, "Could not save the file", Toast.LENGTH_LONG).show(); return@launch }
                staged.path = f.path; staged.name = name
                runCatching { launcher.launch(name) }.onFailure { staged.clear(); withContext(Dispatchers.IO) { f.delete() } }
            }
        }
    }
}
