package com.rocketgod.mayhem.core.apps

import com.rocketgod.mayhem.Diag
import com.rocketgod.mayhem.core.IqProcessor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * IQ capture (Mayhem proc_capture / Capture app): writes the raw stream as signed 8-bit interleaved I/Q (`.c8`,
 * the HackRF's native `hackrf_transfer` format) plus a Mayhem-style `.txt` sidecar with sample_rate and
 * center_frequency. A writer thread drains a queue so the DSP thread never blocks on flash.
 */
class IqRecorder(private val dir: File) : IqProcessor {
    // One per recording, so a writer still draining after stop() never takes buffers meant for the next file.
    private class Session(val out: OutputStream) {
        val queue = LinkedBlockingQueue<ByteArray>(64)
        @Volatile var open = true
    }
    @Volatile private var session: Session? = null
    private var thread: Thread? = null
    private val _bytes = MutableStateFlow(0L)
    val bytes: StateFlow<Long> = _bytes.asStateFlow()
    private val _file = MutableStateFlow<String?>(null)
    val file: StateFlow<String?> = _file.asStateFlow()
    private val _dropped = MutableStateFlow(0)
    val dropped: StateFlow<Int> = _dropped.asStateFlow()
    val recording: Boolean get() = session != null
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun start(freqHz: Long, rate: Int) {
        stop()
        dir.mkdirs()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = "${ts}_${"%.3f".format(Locale.ROOT, freqHz / 1e6)}MHz_${rate / 1000}k"
        File(dir, "$base.txt").writeText("sample_rate=$rate\ncenter_frequency=$freqHz\nformat=c8 (signed int8 I,Q)\n")
        val f = File(dir, "$base.c8")
        val s = Session(BufferedOutputStream(FileOutputStream(f), 1 shl 20))
        _file.value = f.name
        _bytes.value = 0L
        _dropped.value = 0
        _error.value = null
        session = s
        _active.value = true
        thread = Thread({ writer(s, f.name) }, "iq-writer").apply { isDaemon = true; start() }
        Diag.log("capture: recording to ${f.absolutePath}")
    }

    fun stop() {
        val s = session ?: return
        session = null
        _active.value = false
        s.open = false
        thread?.join(3000)
        thread = null
        Diag.log("capture: stopped, ${_bytes.value} bytes, ${_dropped.value} dropped buffers")
    }

    /** Recordings, newest first. */
    fun captureFiles(): List<File> =
        (dir.listFiles() ?: emptyArray()).filter { it.name.endsWith(".c8") }.sortedByDescending { it.lastModified() }

    /** The recording and its .txt sidecar. */
    fun filesOf(c8: File): List<File> = listOf(c8, File(c8.parentFile, c8.name.removeSuffix(".c8") + ".txt")).filter { it.exists() }

    fun delete(c8: File) { filesOf(c8).forEach { it.delete() } }

    val directory: String get() = dir.absolutePath

    override fun reset(rate: Int) {}

    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        val s = session ?: return
        val c = ByteArray(len)
        for (i in 0 until len) c[i] = (iq[i].toInt() xor 0x80).toByte()   // offset-128 → signed int8
        if (!s.queue.offer(c)) _dropped.value = _dropped.value + 1
    }

    private fun writer(s: Session, name: String) {
        var n = 0L
        fun put(b: ByteArray) { s.out.write(b); n += b.size; if (session === s || session == null) _bytes.value = n }
        try {
            while (true) {
                val b = s.queue.poll(200, TimeUnit.MILLISECONDS)
                if (b == null) { if (!s.open) break else continue }
                put(b)
            }
            while (true) { put(s.queue.poll() ?: break) }
            runCatching { s.out.flush() }.onFailure { fail(s, name, it) }
        } catch (t: Throwable) {
            fail(s, name, t)
        } finally {
            runCatching { s.out.close() }
        }
    }

    private fun fail(s: Session, name: String, t: Throwable) {
        Diag.log("capture write error: ${t.message}")
        val live = session === s
        if (live) session = null
        s.open = false
        val lost = 1 + s.queue.size
        s.queue.clear()
        if (live) { _dropped.value = _dropped.value + lost; _file.value = "$name · write failed: ${t.message}"; _error.value = _file.value; _active.value = false }
    }
}
