package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.Diag
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

object FileSave {
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "file-save").apply { isDaemon = true } }

    fun atomic(f: File, text: String) {
        val tmp = File.createTempFile(f.name + ".", ".tmp", f.absoluteFile.parentFile)
        try {
            FileOutputStream(tmp).use { it.write(text.toByteArray()); it.fd.sync() }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    // Tasks run one at a time in the order queued, so the last save queued is the one left on disk.
    fun later(f: File, text: () -> String) {
        writer.execute { runCatching { atomic(f, text()) }.onFailure { Diag.log("save ${f.name} failed: ${it.message}") } }
    }

    fun drain() { writer.submit {}.get() }
}
