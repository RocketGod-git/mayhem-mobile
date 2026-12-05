package com.rocketgod.mayhem.core.hamid

import java.io.File
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The Android side of the HAM+ identity directories: downloads into the app's files, refreshed weekly, read offline
 * otherwise. Blocking: call from a background thread.
 *
 *   · DMR radio IDs: radioid.net's user list (about 17 MB, 4.5 MB as sent compressed), kept compressed on disk and
 *     parsed into the compact table on first use;
 *   · talkgroups: Brandmeister's list (45 KB);
 *   · repeaters: HearHam's directory (10 MB, 1.1 MB compressed) and Brandmeister's devices (the DMR repeaters);
 *   · callsigns heard on the air: callook.info, one at a time, kept 30 days (a miss for a day);
 *   · radio IDs heard on the air (DMR, and NXDN from its own list): radioid.net's per-ID API, one at a time, kept 30
 *     days (a miss for a day). Repeaters looks IDs up this way rather than downloading the whole list; the app has no
 *     browser CORS rule, so it asks radioid.net directly (the web goes through its pass-through).
 */
object HamIdNet {
    const val BM_TALKGROUPS_URL = "https://api.brandmeister.network/v2/talkgroup"
    const val RADIOID_USERS_URL = "https://radioid.net/static/user.csv"
    const val BM_DEVICES_URL = "https://api.brandmeister.network/v2/device"
    const val HEARHAM_URL = "https://hearham.com/api/repeaters/v1"
    /** radioid.net's NXDN ID list (the same columns), for NXDN unit IDs. */
    const val RADIOID_NXDN_URL = "https://radioid.net/static/nxdn.csv"
    fun radioIdUrl(id: Int, nxdn: Boolean = false) = "https://radioid.net/api/${if (nxdn) "nxdn" else "dmr"}/user/?id=$id"
    fun callookUrl(call: String) = "https://callook.info/${URLEncoder.encode(call, "UTF-8")}/json"
    private const val DAY = 86_400_000L; private const val WEEK = 7 * DAY; private const val MONTH = 30 * DAY

    private fun get(url: String, timeoutMs: Int = 15_000): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs * 4
        c.setRequestProperty("Accept-Encoding", "gzip"); c.setRequestProperty("User-Agent", "MayhemMobile")
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            val ins = if (c.contentEncoding == "gzip") GZIPInputStream(c.inputStream) else c.inputStream
            return ins.use { it.readBytes() }
        } finally { c.disconnect() }
    }
    /** Ensure the cached [file] is present and fresh (download if older than [maxAge]); return it, or null if absent. */
    private fun ensureCached(file: File, url: String, maxAge: Long, gzip: Boolean = false): File? {
        val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < maxAge
        if (!fresh) {
            try {
                val b = get(url)
                file.parentFile?.mkdirs()
                val tmp = File(file.path + ".part")
                if (gzip) GZIPOutputStream(tmp.outputStream()).use { it.write(b) } else tmp.writeBytes(b)
                tmp.renameTo(file)
            } catch (_: Exception) { /* offline: use what is on disk */ }
        }
        return if (file.exists()) file else null
    }
    /** The cached file read whole into a String. Use only for small files; large ones go through [cachedReader]. */
    private fun cached(file: File, url: String, maxAge: Long, gzip: Boolean = false): String? {
        val f = ensureCached(file, url, maxAge, gzip) ?: return null
        return if (gzip) GZIPInputStream(f.inputStream()).use { String(it.readBytes(), Charsets.UTF_8) } else f.readText()
    }
    /** A buffered reader over the cached file (gunzipped if [gzip]), for streaming parse. The caller closes it. */
    private fun cachedReader(file: File, url: String, maxAge: Long, gzip: Boolean = false): Reader? {
        val f = ensureCached(file, url, maxAge, gzip) ?: return null
        val ins = if (gzip) GZIPInputStream(f.inputStream()) else f.inputStream()
        return ins.bufferedReader(Charsets.UTF_8)
    }

    fun loadRadioIds(res: HamIdResolver, dir: File): Int {
        val r = cachedReader(File(dir, "hamid/radioid-users.csv.gz"), RADIOID_USERS_URL, WEEK, gzip = true) ?: return 0
        val table = r.use { RadioIdTable.fromCsvReader(it) }; if (table.size > 0) res.users = table
        return table.size
    }
    fun loadNxdnIds(res: HamIdResolver, dir: File): Int {
        val r = cachedReader(File(dir, "hamid/radioid-nxdn.csv.gz"), RADIOID_NXDN_URL, WEEK, gzip = true) ?: return 0
        val table = r.use { RadioIdTable.fromCsvReader(it) }; if (table.size > 0) res.nxdnUsers = table
        return table.size
    }
    fun loadTalkgroups(res: HamIdResolver, dir: File): Int {
        val t = cached(File(dir, "hamid/bm-talkgroups.json"), BM_TALKGROUPS_URL, WEEK) ?: return 0
        return try { res.talkgroups.addBrandmeister(t) } catch (_: Exception) { 0 }
    }
    fun loadHearHam(res: HamIdResolver, dir: File): Int {
        val r = cachedReader(File(dir, "hamid/hearham.json.gz"), HEARHAM_URL, WEEK, gzip = true) ?: return 0
        return try { r.use { parseHearHam(it) }.also { res.repeaters.add(it) }.size } catch (_: Exception) { 0 }
    }
    fun loadBrandmeisterRepeaters(res: HamIdResolver, dir: File): Int {
        val r = cachedReader(File(dir, "hamid/bm-devices.json.gz"), BM_DEVICES_URL, WEEK, gzip = true) ?: return 0
        return try { r.use { parseBrandmeisterDevices(it) }.also { res.repeaters.add(it) }.size } catch (_: Exception) { 0 }
    }
    /** Looks up to [max] of the radio IDs the resolver has queued (DMR, then NXDN), one request each. */
    fun lookupWantedIds(res: HamIdResolver, dir: File, max: Int = 2): Int {
        var n = 0
        fun one(id: Int, nxdn: Boolean) {
            val f = File(dir, "hamid/${if (nxdn) "nxdn" else "ids"}/$id.json")
            val add: (RadioIdUser) -> Unit = { if (nxdn) res.addNxdnUser(it) else res.addUser(it) }
            val drop = { if (nxdn) res.wantedNxdn.remove(id) else res.wantedIds.remove(id) }
            if (f.exists()) {
                val text = f.readText(); val age = System.currentTimeMillis() - f.lastModified()
                if (age < if (text.isNotEmpty()) MONTH else DAY) { val u = if (text.isNotEmpty()) runCatching { parseRadioIdApi(text) }.getOrNull() else null; if (u != null) add(u) else drop(); return }
            }
            try {
                val text = String(get(radioIdUrl(id, nxdn)), Charsets.UTF_8)
                val u = runCatching { parseRadioIdApi(text) }.getOrNull()
                f.parentFile?.mkdirs(); f.writeText(if (u != null) text else "")
                if (u != null) { add(u); n++ } else drop()
            } catch (e: java.io.IOException) {
                // a 404 is no such ID (kept a day as a miss); offline tries again later
                if (e.message == "HTTP 404") { f.parentFile?.mkdirs(); f.writeText(""); drop() }
            } catch (_: Exception) { /* try again later */ }
        }
        for (id in res.wantedIds.toList().take(max)) one(id, false)
        for (id in res.wantedNxdn.toList().take(max)) one(id, true)
        return n
    }

    /** Looks up to [max] of the callsigns the resolver has queued. */
    fun lookupWanted(res: HamIdResolver, dir: File, max: Int = 2): Int {
        var n = 0
        for (call in res.wanted.toList().take(max)) {
            val f = File(dir, "hamid/calls/$call.json")
            if (f.exists()) {
                val text = f.readText(); val age = System.currentTimeMillis() - f.lastModified()
                if (age < if (text.isNotEmpty()) MONTH else DAY) { val r = if (text.isNotEmpty()) runCatching { parseCallook(text) }.getOrNull() else null; if (r != null) res.addCall(r) else res.wanted.remove(call); continue }
            }
            try {
                val text = String(get(callookUrl(call)), Charsets.UTF_8)
                val r = parseCallook(text)
                f.parentFile?.mkdirs(); f.writeText(if (r != null) text else "")
                if (r != null) { res.addCall(r); n++ } else res.wanted.remove(call)
            } catch (_: Exception) { /* offline: try again later */ }
        }
        return n
    }
}
