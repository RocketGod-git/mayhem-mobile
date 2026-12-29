package com.rocketgod.mayhem.desktop.platform

import com.rocketgod.mayhem.core.platform.LogSink
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The desktop [LogSink]: every diagnostic line goes to the console and is appended to one file, because a field log
 * from a user's machine is the only evidence a desktop build will ever get.
 *
 * Logging happens from the radio thread mid-buffer, so the writer is opened lazily, each line is flushed, and any I/O
 * failure stops file logging for good rather than throwing into the receiver or retrying on every line.
 */
class DesktopLogSink(private val file: File) : LogSink {
    private val lock = Any()
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var out: BufferedWriter? = null
    private var broken = false

    override fun log(tag: String, message: String) {
        val line = synchronized(lock) {
            val text = "${stamp.format(Date())} $tag: $message"
            if (!broken) {
                try {
                    val w = out ?: open()
                    w.write(text)
                    w.newLine()
                    w.flush()
                } catch (e: Exception) {
                    broken = true
                    runCatching { out?.close() }
                    out = null
                }
            }
            text
        }
        System.out.println(line)
    }

    private fun open(): BufferedWriter {
        file.parentFile?.mkdirs()
        val w = BufferedWriter(FileWriter(file, true))
        out = w
        return w
    }
}
