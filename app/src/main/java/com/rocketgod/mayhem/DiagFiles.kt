package com.rocketgod.mayhem

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Android-only ways to hand the shared [Diag] dump to the user; the desktop app writes plain files. */
object DiagFiles {
    private val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    /** Writes the dump into the cache so it can be handed to the share sheet through the FileProvider. */
    fun writeShareFile(ctx: Context): File {
        val dir = File(ctx.cacheDir, "logs").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }   // one at a time; these are throwaway
        return File(dir, "mayhem-${stamp.format(Date())}.log").apply { writeText(Diag.dump()) }
    }

    /**
     * Saves the dump where the user can find it later. Downloads via MediaStore needs no permission on
     * Android 10+; below that there is no unprivileged path into a shared folder, so it lands in the app's
     * own external files directory and the caller reports that path instead.
     */
    fun saveToDownloads(ctx: Context): String? = runCatching {
        val name = "mayhem-${stamp.format(Date())}.log"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return@runCatching null
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(Diag.dump().toByteArray()) }
            "Downloads/$name"
        } else {
            val f = File(ctx.getExternalFilesDir(null), name)
            f.writeText(Diag.dump())
            f.absolutePath
        }
    }.getOrNull()
}
