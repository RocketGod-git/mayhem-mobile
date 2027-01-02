package com.rocketgod.mayhem.core.atlas

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.GZIPInputStream
import kotlin.math.max
import kotlin.math.min

/*
 * FQ's downloads (twin of the web app's fq-data.ts): atlas tiles anywhere (not only the 3x3 around the device that
 * Dispatch keeps), the place and postal shards, the per-tile extras and the airport list. Each file is kept where the
 * atlas keeps its tiles (the app's files, atlas/v1, by name), so a tile Dispatch already fetched is not fetched again,
 * and is used for 7 days, then offline after that. A sidecar that is not there yet (404) is remembered as missing for
 * a while and FQ works without it. The worldwide name index (fq/w) is read the same way: worldSearch() is null until the
 * build publishes it, and the caller then searches the tiles around the reference as before. Every call blocks: run it
 * off the main thread.
 */

/** How long a missing sidecar is not asked for again (ms). */
const val FQ_MISS_MS = 30 * 60_000L
/** How long a kept file is used before it is fetched again (ms), as the atlas. */
const val FQ_MAX_AGE = 7 * 86_400_000L
/** World index files kept parsed at once. */
const val FQ_WORLD_CACHE = 96

/** A world search so far: its hits nearest first, how many of them are final, and whether "more" can add any. */
data class FqWorldResult(
    val plan: FqWorldPlan,
    val hits: List<FqWorldHit>,
    /** The first [certain] hits are in their final order (no file not read yet can hold a nearer one). */
    val certain: Int,
    /** Files of the plan not read yet (a next call with a bigger want reads them). */
    val left: Int,
    /** More can be shown: hits past want, or files not read yet. */
    val more: Boolean,
)

/** A file at a URL, or null when it is not served (or there is no network). */
fun interface FqFetch { fun get(url: String): String? }
/** A kept copy of a file: when it was kept ([Kept.at], ms) and its text. */
data class FqKept(val at: Long, val text: String)
interface FqStore {
    fun get(url: String): FqKept?
    fun put(url: String, text: String)
}

/** The files the atlas keeps (the app's files, atlas/v1), by their name under [base]. */
class FqFileStore(private val dir: File, private val base: String = ATLAS_BASE) : FqStore {
    private fun fileOf(url: String): File? = if (url.startsWith(base)) File(dir, url.removePrefix(base)) else null
    override fun get(url: String): FqKept? {
        val f = fileOf(url) ?: return null
        if (!f.exists()) return null
        return runCatching { FqKept(f.lastModified(), f.readText()) }.getOrNull()
    }
    override fun put(url: String, text: String) {
        val f = fileOf(url) ?: return
        runCatching { f.parentFile?.mkdirs(); val tmp = File(f.path + ".part"); tmp.writeText(text); if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) } }
    }
}

/** An HTTP GET (gzip on the wire), null for anything but 200. */
val fqHttpFetch = FqFetch { url ->
    runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("Accept-Encoding", "gzip"); c.setRequestProperty("User-Agent", "MayhemMobile")
        try {
            if (c.responseCode != 200) null
            else (if (c.contentEncoding == "gzip") GZIPInputStream(c.inputStream) else c.inputStream).use { String(it.readBytes(), Charsets.UTF_8) }
        } finally { c.disconnect() }
    }.getOrNull()
}

/**
 * The credit lines of FQ's sidecars (the place and postal data: GeoNames CC BY 4.0, the US Census), for Settings > About >
 * Data sources, merged with the atlas's there. Known once the FQ index is kept on the phone or has been loaded; GeoNames
 * asks for its credit wherever the place data is used.
 */
object FqCredits {
    private val _lines = kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())
    val lines: kotlinx.coroutines.flow.StateFlow<List<String>> = _lines
    fun set(credits: List<String>) { if (credits.isNotEmpty() && credits != _lines.value) _lines.value = credits }
    /** The credits of the index kept in the app's files (no network), if there is one. */
    fun load(c: android.content.Context) {
        if (_lines.value.isNotEmpty()) return
        runCatching { File(c.filesDir, "atlas/v1/fq/index.json").takeIf { it.exists() }?.readText()?.let { parseIndex(JSONTokener(it).nextValue()) }?.let { set(it.credits) } }
    }
}

/**
 * A wide search so far: the tiles in its circle nearest first, how many are read, and what was kept of each (only
 * the part a search needs, so a thousand km of tiles is not held in memory). [set] is everything kept, as one set;
 * [left] the tiles of the plan not read yet.
 */
class FqScan(val plan: List<FqScanTile>, val read: Int, val parts: List<FqTile>, val set: FqSet, val left: Int)

class FqData(
    val base: String = ATLAS_BASE,
    private val fetchFn: FqFetch = fqHttpFetch,
    private val store: FqStore,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** The airport list the app ships ([ident, lat, lon, name] rows), or null. */
    private val airportsText: () -> String? = { null },
) {
    private val lock = Any()
    private val tiles = LinkedHashMap<String, FqTile>(16, 0.75f, true)
    private val pending = HashMap<String, Future<FqTile?>>()
    private val extras = HashMap<String, Map<Int, FqExtra>?>()
    private val shards = LinkedHashMap<String, List<FqPlace>>()
    private val world = LinkedHashMap<String, List<FqWorldEntry>>(16, 0.75f, true)
    private val missAt = HashMap<String, Long>()
    private var idx: Set<String>? = null
    private var fqIdx: Pair<Long, FqIndex?>? = null
    private var airList: Map<String, Triple<Double, Double, String>>? = null
    private val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "fq-data").apply { isDaemon = true } }

    /** A file: the kept copy while younger than 7 days, else a fresh one, else the kept copy however old. */
    private fun file(name: String): String? {
        val url = base + name
        val kept = runCatching { store.get(url) }.getOrNull()
        if (kept != null && now() - kept.at < FQ_MAX_AGE) return kept.text
        val miss = synchronized(lock) { missAt[name] }
        if (kept == null && miss != null && now() - miss < FQ_MISS_MS) return null
        val t = fetchFn.get(url)
        if (t != null) { runCatching { store.put(url, t) }; return t }
        if (kept == null) synchronized(lock) { missAt[name] = now() }
        return kept?.text
    }
    private fun json(name: String): Any? {
        val t = file(name) ?: return null
        return runCatching { JSONTokener(t).nextValue() }.getOrNull()
    }

    /** The atlas index: which tiles exist. */
    fun index(): Set<String>? {
        synchronized(lock) { idx?.let { return it } }
        val o = json("index.json") as? JSONObject
        val t = o?.opt("tiles") as? JSONArray ?: return null
        val s = (0 until t.length()).map { t.opt(it).toString() }.toSet()
        synchronized(lock) { idx = s }
        return s
    }
    /** The sidecar index, or null until the atlas build has written one (asked again after FQ_MISS_MS). */
    fun fqIndex(): FqIndex? {
        synchronized(lock) { fqIdx?.let { if (now() - it.first < FQ_MISS_MS) return it.second } }
        val at = now()
        val i = parseIndex(json("fq/index.json"))
        synchronized(lock) { fqIdx = at to i }
        if (i != null) FqCredits.set(i.credits)
        return i
    }

    /** One tile, parsed, kept among the FQ_TILE_CACHE used last. */
    fun tile(key: String): FqTile? = tileAsync(key).let { runCatching { it.get() }.getOrNull() }
    private fun tileAsync(key: String): Future<FqTile?> = synchronized(lock) {
        tiles[key]?.let { have -> return java.util.concurrent.CompletableFuture.completedFuture(have) }
        pending.getOrPut(key) { pool.submit(Callable { load(key) }) }
    }
    private fun load(key: String): FqTile? {
        val j = try { json("$key.json") } catch (_: Throwable) { null }
        val t = if (j == null) null else parseTile(key, j as? JSONObject)
        synchronized(lock) {
            pending.remove(key)
            if (t != null) {
                tiles[key] = t
                while (tiles.size > FQ_TILE_CACHE) { val old = tiles.keys.first(); tiles.remove(old); extras.remove(old) }
            }
        }
        return t
    }
    /** The rows of every tile a circle touches (the ones the index lists). */
    fun around(lat: Double, lon: Double, km: Double): FqSet {
        val have = index() ?: emptySet()
        val keys = tilesForRadius(lat, lon, km).filter { it in have }
        val fs = keys.map { tileAsync(it) }
        return FqSet(fs.map { runCatching { it.get() }.getOrNull() })
    }

    /** A wide search around [ref] out to [km], nothing read yet (scanMore() reads it). */
    fun scanStart(ref: FqPos, km: Double): FqScan {
        val plan = scanTiles(ref, km, index() ?: emptySet())
        return FqScan(plan, 0, emptyList(), FqSet(emptyList()), plan.size)
    }
    /**
     * The next [budget] tiles of a wide search, nearest first, four at a time: [pick] keeps what the search needs of
     * each, the tile itself goes back to the cache of the ones used last.
     */
    fun scanMore(sc: FqScan, pick: (FqTile) -> FqTile, budget: Int = FQ_SCAN_TILES): FqScan {
        val parts = ArrayList(sc.parts)
        var read = sc.read
        val end = min(sc.plan.size, read + max(1, budget))
        while (read < end) {
            val keys = sc.plan.subList(read, min(end, read + 4)).map { it.key }
            val fs = keys.map { tileAsync(it) }
            for (f in fs) runCatching { f.get() }.getOrNull()?.let { parts.add(pick(it)) }
            read += keys.size
        }
        return FqScan(sc.plan, read, parts, FqSet(parts), sc.plan.size - read)
    }

    /** The FCC service and station class of a tile's rows, when the sidecar is there and was written for this tile. */
    fun extrasFor(t: FqTile): Map<Int, FqExtra>? {
        synchronized(lock) { if (extras.containsKey(t.key)) return extras[t.key] }
        val fi = fqIndex()
        val x = if (fi?.x == true) parseExtras(json("fq/x/${t.key}.json"), t) else null
        synchronized(lock) { extras[t.key] = x }
        return x
    }
    /** The parsed tiles in memory (a detail card reads their extras). */
    fun loaded(key: String): FqTile? = synchronized(lock) { tiles[key] }

    /** The places whose name could be [text] (one shard), or none while there is no place index. */
    fun placeRows(text: String): List<FqPlace> {
        val fi = fqIndex() ?: return emptyList()
        val k = placeShard(placeFold(text))
        if (k !in fi.n) return emptyList()
        return shard("n/$k", ::parsePlaces)
    }
    /** The postal codes in the shard of [code], or none. */
    fun zipRows(code: String): List<FqPlace> {
        val fi = fqIndex() ?: return emptyList()
        val k = postalShard(postalFold(code))
        if (k !in fi.z) return emptyList()
        return shard("z/$k", ::parseZips)
    }
    private fun shard(name: String, parse: (Any?) -> List<FqPlace>): List<FqPlace> {
        synchronized(lock) { shards[name]?.let { return it } }
        val rows = parse(json("fq/$name.json"))
        synchronized(lock) {
            if (shards.size > 24) shards.remove(shards.keys.first())
            shards[name] = rows
        }
        return rows
    }

    /** The worldwide name index, or null while the build has not published one. */
    fun worldIndex(): FqWorldIndex? = fqIndex()?.w
    /** One fq/w file, parsed and kept among the FQ_WORLD_CACHE used last (none when it is missing). */
    private fun worldFile(name: String): List<FqWorldEntry> {
        synchronized(lock) { world[name]?.let { return it } }
        val j = json("fq/w/$name.json")
        val rows = parseWorldShard(j)
        // a file that is not there (the 404 backoff in file()) is asked for again later, not kept as empty
        if (j == null) return rows
        synchronized(lock) {
            world[name] = rows
            while (world.size > FQ_WORLD_CACHE) world.remove(world.keys.first())
        }
        return rows
    }
    /** Whether a world file is parsed already (it costs no download). */
    private fun worldHas(name: String): Boolean = synchronized(lock) { world.containsKey(name) }

    /**
     * Licensees and airports anywhere in the world whose name has every word of [text] (each as a word start, accent
     * and case blind) or that are of the category a word names ("fd" is fire too), nearest to [ref] first. Reads the
     * plan's files nearest first until [want] hits are certain, at most [maxFiles] new downloads per call; call again
     * with a bigger [want] for more (what was read is kept). Null when there is no world index yet or no word of
     * [text] can be looked up: then search the tiles around [ref] (around(), nameRows()).
     */
    fun worldSearch(text: String, ref: FqPos, want: Int = FQ_WORLD_PAGE, maxFiles: Int = FQ_WORLD_FILES): FqWorldResult? {
        val w = worldIndex() ?: return null
        val plan = worldPlan(text, w, ref) ?: return null
        val lists = ArrayList<List<FqWorldEntry>>()
        var i = 0; var fetched = 0; var hits: List<FqWorldHit> = emptyList()
        while (i < plan.files.size) {
            // the next files in distance order, at most four at once and [maxFiles] new downloads per call
            val batch = ArrayList<String>()
            while (i < plan.files.size && batch.size < 4) {
                val f = plan.files[i]
                if (!worldHas(f.name)) { if (fetched >= maxFiles) break; fetched++ }
                batch.add(f.name); i++
            }
            if (batch.isEmpty()) break
            val fs = batch.map { n -> pool.submit(Callable { worldFile(n) }) }
            lists.addAll(fs.map { runCatching { it.get() }.getOrElse { emptyList() } })
            hits = worldHits(mergeWorld(lists), plan.terms, ref)
            val next = plan.files.getOrNull(i)?.minKm ?: Double.POSITIVE_INFINITY
            if (worldCertain(hits, next) >= want) break
        }
        val next = plan.files.getOrNull(i)?.minKm ?: Double.POSITIVE_INFINITY
        val left = plan.files.size - i
        return FqWorldResult(plan, hits, worldCertain(hits, next), left, left > 0 || hits.size > want)
    }

    /**
     * A world hit as a full agency for its detail card: its rows in the tiles nearest [ref] (at most [maxTiles], the
     * nearest first), measured from [ref]. Null when those tiles no longer have it (another week's build).
     */
    fun worldAgency(hit: FqWorldHit, ref: FqPos, maxTiles: Int = 4): FqAgency? {
        if (hit.entry.t != "agency") return null
        val have = index() ?: emptySet()
        val keys = (listOf(hit.near) + hit.entry.tiles).map { it.tile }.distinct().filter { it in have }
            .mapNotNull { k -> hit.entry.tiles.firstOrNull { it.tile == k }?.let { k to it } }
            .sortedWith(compareBy<Pair<String, FqWorldTile>> { if (it.first == hit.near.tile) 0 else 1 }.thenBy { distSq(ref, it.second.lat, it.second.lon) })
            .take(max(1, min(maxTiles, FQ_TILE_CACHE))).map { it.first }
        val fs = keys.map { tileAsync(it) }
        val set = FqSet(fs.map { runCatching { it.get() }.getOrNull() })
        val rows = set.rows.filter { it.key == hit.entry.key }
        return if (rows.isNotEmpty()) agencyOf(rows, ref) else null
    }
    /** A world airport hit as the airport card reads it, from its tile. */
    fun worldAirport(hit: FqWorldHit, ref: FqPos): FqAirport? {
        if (hit.entry.t != "airport") return null
        val t = tile(hit.near.tile)
        return airports(FqSet(listOf(t)), ref, Double.POSITIVE_INFINITY).firstOrNull { it.ident == hit.entry.key }
    }

    /** Every airport the app ships (ident to position and name), for an ident typed anywhere in the world. */
    fun airportList(): Map<String, Triple<Double, Double, String>> {
        synchronized(lock) { airList?.let { return it } }
        val m = HashMap<String, Triple<Double, Double, String>>()
        runCatching {
            val rows = airportsText()?.let { JSONArray(it) } ?: JSONArray()
            for (i in 0 until rows.length()) {
                val r = rows.opt(i) as? JSONArray ?: continue
                val id = r.opt(0) as? String ?: continue
                m[id] = Triple(r.optDouble(1), r.optDouble(2), r.optString(3, ""))
            }
        }
        // no list: airports are still found in the tiles around (and asked for again next time)
        if (m.isNotEmpty()) synchronized(lock) { airList = m }
        return m
    }
}

private fun distSq(a: FqPos, lat: Double, lon: Double): Double {
    val dLon = (((lon - a.lon) % 360) + 540) % 360 - 180
    val dLat = lat - a.lat; val x = dLon * kotlin.math.cos(a.lat * Math.PI / 180)
    return dLat * dLat + x * x
}
