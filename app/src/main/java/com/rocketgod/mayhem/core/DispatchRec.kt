package com.rocketgod.mayhem.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.rocketgod.mayhem.core.fleet.Call
import com.rocketgod.mayhem.core.fleet.CallRow
import com.rocketgod.mayhem.core.fleet.DispatchRecs
import com.rocketgod.mayhem.core.fleet.MAKEUP
import com.rocketgod.mayhem.core.fleet.RecRow
import com.rocketgod.mayhem.core.fleet.TgNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * REC: every call Dispatch hears, kept on the device when it ends. A clear call that brought audio is saved with it as a
 * WAV (8 kHz, 16-bit mono, as heard); an encrypted call or one with no audio is kept as a row. Everything lives in
 * filesDir/dispatch-rec/ (one .wav a call and calls.jsonl), written on a thread of its own, never the screen's or the
 * radio's. No cap: when the storage is full REC turns itself off and says so. The talkgroup names are kept here too.
 */
object DispatchRec {
    private const val PREFS = "mayhem"
    private const val K_REC = "fleet.rec"
    /** Room kept free on the device: a call that would leave less turns REC off rather than fill the storage. */
    private const val FREE_MIN = 16L * 1024 * 1024
    private var ctx: Context? = null
    private var dir: File? = null
    private var namesFile: File? = null
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "dispatch-rec").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    private val _on = MutableStateFlow(false)
    /** REC is on: every call is kept. Off by default, remembered on the device. */
    val on: StateFlow<Boolean> = _on.asStateFlow()
    private val _rows = MutableStateFlow<List<RecRow>>(emptyList())
    /** The recorded calls, newest first. */
    val rows: StateFlow<List<RecRow>> = _rows.asStateFlow()
    private val _status = MutableStateFlow("")
    /** The status line: storage full, an import, an export. */
    val status: StateFlow<String> = _status.asStateFlow()
    private var statusAt = 0L; private var sticky = false
    /** The ids taken (io thread only). */
    private val ids = HashSet<String>()

    fun init(c: Context) {
        ctx = c.applicationContext
        dir = File(c.filesDir, "dispatch-rec")
        namesFile = File(c.filesDir, "fleet_tgnames.json")
        _on.value = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_REC, false)
        Apps.fleet.calls.onDone = { ended(it) }
        Apps.fleet.calls.rec = _on.value
        TgNames.onChange = { saveNames() }
        io.execute {
            runCatching { namesFile?.takeIf { it.exists() }?.readText() }.getOrNull()?.let { TgNames.load(it) }
            load()
        }
    }

    /** REC on or off (remembered). On: a call's audio is kept up to 30 minutes instead of the 2 minute replay. */
    fun setOn(v: Boolean) {
        _on.value = v
        Apps.fleet.calls.rec = v
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean(K_REC, v)?.apply()
        if (v && _status.value.isNotEmpty()) note("")
    }
    /** A line on the status line; a passing one clears itself after a while, a [stay] one (the storage) stays until REC is on again. */
    fun note(text: String, stay: Boolean = false) { _status.value = text; statusAt = System.currentTimeMillis(); sticky = stay }
    /** Clears a passing status line (the screen calls it on its tick). */
    fun tick(now: Long) { if (_status.value.isNotEmpty() && !sticky && now - statusAt > 8_000) _status.value = "" }

    /**
     * A call that ended while REC is on (the radio's thread, see CallTracker.rec): what is needed is copied (the list
     * of its audio blocks, not the audio), the writing is done on REC's thread.
     */
    private fun ended(c: Call) {
        val row = c.row()
        val chunks = if (c.pcmN > 0 && !c.encrypted) ArrayList(c.pcm) else null
        val name = if (row.group) TgNames.name(row.sys, row.tg) else ""
        val agency = runCatching { Dispatch.agencyName(row.sys, row.hz) }.getOrDefault("")
        io.execute { save(row, chunks, name, agency) }
    }

    private fun full() {
        setOn(false)
        note("REC turned off, this device is out of storage space. Export and clear to make room.", stay = true)
    }
    private fun save(c: CallRow, chunks: List<FloatArray>?, tgName: String, agency: String = "") {
        val d = dir ?: return
        d.mkdirs()
        val snap = Apps.fleet.snap.value
        val sysLabel = snap?.systems?.firstOrNull { it.key == c.sys }?.let { Dispatch.sysTitle(it) } ?: c.sys
        val unitAlias = if (c.src != 0) snap?.units?.firstOrNull { it.key == "${c.sys}/${c.src}" }?.alias ?: "" else ""
        val id = DispatchRecs.unique(DispatchRecs.baseName(c.startMs, c.tg, c.src), ids)
        var audio = ""; var audioMs = 0L; var bytes = 0L
        if (chunks != null && chunks.isNotEmpty()) {
            val n = chunks.sumOf { it.size }
            if (d.usableSpace < 44L + 2L * n + FREE_MIN) { full(); return }
            val f = File(d, "$id.wav")
            try {
                f.outputStream().buffered(65536).use { DispatchRecs.writeHeard(it, chunks) }
                audio = f.name; audioMs = n * 1000L / DispatchRecs.RATE; bytes = f.length()
            } catch (e: IOException) {
                f.delete()
                if (d.usableSpace < FREE_MIN) full() else note("could not save a recorded call")
                return
            }
        }
        val r = DispatchRecs.row(c, id, sysLabel, tgName, unitAlias, audio, audioMs, bytes, agency)
        val line = DispatchRecs.toJson(r).toString() + "\n"
        try {
            File(d, DispatchRecs.ROWS_FILE).appendText(line)
        } catch (e: IOException) {
            if (audio.isNotEmpty()) File(d, audio).delete()
            if (d.usableSpace < FREE_MIN) full() else note("could not save a recorded call")
            return
        }
        ids.add(id)
        _rows.value = listOf(r) + _rows.value
    }
    private fun load() {
        val d = dir ?: return
        val rows = runCatching { File(d, DispatchRecs.ROWS_FILE).takeIf { it.exists() }?.readText() }.getOrNull()?.let { DispatchRecs.parseRows(it) } ?: emptyList()
        // a row whose audio file went missing keeps its row, with no audio
        val kept = rows.map { r -> if (r.audio.isNotEmpty() && !File(d, r.audio).isFile) r.copy(audio = "", audioMs = 0, bytes = 0) else r }
        ids.clear(); ids.addAll(kept.map { it.id })
        _rows.value = kept.reversed()
    }

    /** CLEAR: every recorded call and its audio, gone. */
    fun clear() {
        io.execute {
            dir?.listFiles()?.forEach { it.delete() }
            ids.clear(); _rows.value = emptyList()
            if (sticky) note("")
        }
    }

    /**
     * EXPORT: one zip with calls.csv (every row, every field) and the .wav files, written on REC's thread into the
     * cache's share folder, then handed to [share] on the main thread (null when it could not be written).
     */
    fun export(share: (File?) -> Unit) {
        val c = ctx ?: return
        note("making the export…")
        io.execute {
            val d = dir; val rows = _rows.value
            val out = File(File(c.cacheDir, "logs").apply { mkdirs() }, "dispatch-recorded-${DispatchRecs.baseName(System.currentTimeMillis(), 0, 0).substringBefore('_')}.zip")
            // older exports are not kept in the cache
            out.parentFile?.listFiles { f -> f.name.startsWith("dispatch-recorded-") && f != out }?.forEach { it.delete() }
            val ok = d != null && runCatching { out.outputStream().buffered(65536).use { DispatchRecs.zip(it, rows, d) } }.isSuccess
            if (!ok) out.delete()
            note(if (ok) "" else if (c.cacheDir.usableSpace < FREE_MIN) "could not export, this device is out of storage space" else "could not export")
            main.post { share(if (ok) out else null) }
        }
    }

    /** Plays a recorded call through Dispatch's replay path and speaker, read from its file as it plays. */
    fun play(r: RecRow) {
        val d = dir ?: return
        if (r.audio.isEmpty()) return
        Thread {
            runCatching {
                File(d, r.audio).inputStream().buffered(65536).use { input ->
                    val blocks = DispatchRecs.wavBlocks(input) ?: run { note("could not read that recording"); return@use }
                    // the file is as heard: the replay's make-up is taken back off so it plays at the level it was heard
                    Dispatch.playBlocks(blocks.map { b -> for (i in b.indices) b[i] = (b[i] / MAKEUP).toFloat(); b })
                }
            }.onFailure { note("could not read that recording") }
        }.start()
    }

    // ------------------------------------------------------------------------------------------------ talkgroup names
    private fun saveNames() {
        val f = namesFile ?: return
        val json = TgNames.toJson()
        io.execute { runCatching { val tmp = File(f.path + ".tmp"); tmp.writeText(json); if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) } } }
    }
    /** IMPORT NAMES: a talkgroup CSV for system [sys], read off the screen's thread; the status line says how many were named. */
    fun importNames(sys: String, read: () -> String?) {
        io.execute {
            val text = runCatching { read() }.getOrNull()
            if (text == null) { note("that file could not be read"); return@execute }
            val n = TgNames.merge(sys, TgNames.parseCsv(text))
            note(if (n == 0) "no talkgroup names found in that file, it needs a number column and a name column" else "named $n talkgroups")
        }
    }
}
