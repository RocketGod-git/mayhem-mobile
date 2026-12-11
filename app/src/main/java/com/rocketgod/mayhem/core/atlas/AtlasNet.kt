package com.rocketgod.mayhem.core.atlas

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * The atlas on the phone: the index and the 3x3 tiles around the listener, kept in the app's files for 7 days (as the
 * Repeaters lists are) and read from there offline. The tiles load again when the listener moves to a new center
 * tile. With no position ever, nothing loads and [data] stays empty.
 */
object Atlas {
    private const val DAY = 86_400_000L
    private const val WEEK = 7 * DAY
    private var dir: File? = null
    private val _data = MutableStateFlow(AtlasData.EMPTY)
    /** The tiles around the listener (empty: no position, no atlas, or nothing there). */
    val data: StateFlow<AtlasData> = _data.asStateFlow()
    private val _credits = MutableStateFlow<List<String>>(emptyList())
    /** The credit lines of the index, for Settings > About. */
    val credits: StateFlow<List<String>> = _credits.asStateFlow()
    @Volatile private var center = ""
    @Volatile private var busy = false
    /** The listener's position the tiles were loaded for (null: never had one). */
    @Volatile var at: Pair<Double, Double>? = null; private set

    fun init(c: Context) {
        dir = File(c.filesDir, "atlas/v1")
        // the credits of a kept index show at once, before any position
        runCatching { File(dir, "index.json").takeIf { it.exists() }?.readText()?.let { AtlasFormat.parseIndex(it) }?.let { _credits.value = it.credits } }
    }

    private fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("Accept-Encoding", "gzip"); c.setRequestProperty("User-Agent", "MayhemMobile")
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            val ins = if (c.contentEncoding == "gzip") GZIPInputStream(c.inputStream) else c.inputStream
            return ins.use { it.readBytes() }
        } finally { c.disconnect() }
    }
    /** The file kept for [name], fetched again when older than a week; what is on disk when offline. */
    private fun cached(name: String): String? {
        val d = dir ?: return null
        val f = File(d, name)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < WEEK
        if (!fresh) {
            try {
                val b = get(ATLAS_BASE + name)
                d.mkdirs(); val tmp = File(f.path + ".part"); tmp.writeBytes(b); tmp.renameTo(f)
            } catch (_: Exception) { /* offline, or not served: what is kept */ }
        }
        return if (f.exists()) runCatching { f.readText() }.getOrNull() else null
    }

    /**
     * The listener is at [pos] (null: no position): the tiles around it load in the background when the center tile
     * changed (or a week went by). Safe to call often.
     */
    fun update(pos: Pair<Double, Double>?) {
        if (pos == null) return
        at = pos
        val key = AtlasFormat.tileKey(pos.first, pos.second)
        val now = System.currentTimeMillis()
        // a failed try (offline, nothing kept) is tried again a minute later, not on every fix
        if ((key == center && !stale()) || busy || dir == null || (key == tried && now - triedMs < 60_000)) return
        busy = true; tried = key; triedMs = now
        Thread {
            try {
                val idx = cached("index.json")?.let { AtlasFormat.parseIndex(it) }
                if (idx != null) {
                    _credits.value = idx.credits
                    val tiles = AtlasFormat.around(pos.first, pos.second).filter { it in idx.tiles }.mapNotNull { k -> cached("$k.json")?.let { AtlasFormat.parseTile(k, it) } }
                    _data.value = AtlasData(tiles)
                    center = key; loadedMs = System.currentTimeMillis()
                }
            } catch (_: Throwable) { /* nothing new: what was loaded stays */ } finally { busy = false }
        }.start()
    }
    @Volatile private var loadedMs = 0L
    @Volatile private var tried = ""; @Volatile private var triedMs = 0L
    private fun stale() = System.currentTimeMillis() - loadedMs > WEEK
}
