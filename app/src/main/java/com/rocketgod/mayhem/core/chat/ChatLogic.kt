package com.rocketgod.mayhem.core.chat

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Mayhem Chat's pure rules: reaction keys, chat names, unread, typing and online freshness, message parsing, the
 * photo size target, the sign-in request bodies and the SSE tree updates. No Android here, so the unit tests run
 * it on the JVM. The database contract is firebase/mm_chat.rules.json.
 */
object ChatLogic {
    const val MAX_TEXT = 500
    const val PAGE = 100
    const val TYPING_FRESH_MS = 6_000L
    const val TYPING_EVERY_MS = 3_000L
    const val ONLINE_FRESH_MS = 150_000L
    const val ONLINE_EVERY_MS = 60_000L
    const val SEND_GAP_MS = 1_200L
    const val PHOTOS_PER_DAY = 20
    const val PHOTO_MAX_SIDE = 800
    const val PHOTO_MAX_BYTES = 110 * 1024
    const val PIN_MAX = 300

    /** The quick strip's defaults, in this order: what fills it after your favorites and your most used. */
    val QUICK = listOf("❤️", "🔥", "😂", "📡", "👍", "💀", "👀", "⚡", "🛰️", "📻", "🎯")

    private val KEY_RE = Regex("^u[0-9a-f]{2,6}(_[0-9a-f]{2,6}){0,7}$")
    /** Picture (sprite) reaction keys, the same strings Wardrive Go writes: `peen` and `x_<name>`. */
    private val SPRITE_RE = Regex("^(peen|x_[a-z0-9]{1,20})$")
    private val NAME_RE = Regex("^[A-Za-z0-9_-]{3,24}$")
    private val RESERVED = listOf("rocketgod", "mayhem", "admin", "moderator", "owner")

    // ---------------------------------------------------------------- reactions

    /** `u` + the code points in lowercase hex joined by `_`, FE0F dropped; null for text that can't be a key. */
    fun reactionKey(emoji: String): String? {
        val cps = emoji.trim().codePoints().toArray().filter { it != 0xFE0F }
        if (cps.isEmpty() || cps.size > 8) return null
        val k = "u" + cps.joinToString("_") { Integer.toHexString(it) }
        return if (KEY_RE.matches(k)) k else null
    }

    /** A key this app may write or read: an emoji `u` key or a picture (sprite) key. */
    fun isReactionKey(key: String): Boolean = KEY_RE.matches(key) || SPRITE_RE.matches(key)

    /** A picture reaction (`peen` or `x_<name>`), drawn as its image from the TPP catalog, not as emoji text. */
    fun isSpriteKey(key: String): Boolean = SPRITE_RE.matches(key)

    /** Text stand-in for the peen picture where only text can go. */
    const val PEEN_TEXT = "🍆"

    /** The code points a key names, FE0F still dropped; null for a malformed key. */
    fun decodeKey(key: String): String? {
        if (!KEY_RE.matches(key)) return null
        val sb = StringBuilder()
        for (h in key.substring(1).split('_')) {
            val cp = h.toIntOrNull(16) ?: return null
            if (!Character.isValidCodePoint(cp)) return null
            sb.appendCodePoint(cp)
        }
        return sb.toString()
    }

    /**
     * What a key shows as: the quick set's own spelling, or a lone code point asked to draw as an emoji. A picture key
     * gives its text stand-in (🍆 for peen, `:name:` for an `x_` key); the UI draws the picture itself, and hides a
     * picture key the catalog doesn't know.
     */
    fun displayKey(key: String): String? {
        if (SPRITE_RE.matches(key)) return if (key == "peen") PEEN_TEXT else ":" + key.removePrefix("x_") + ":"
        KNOWN_SPELLING[key]?.let { return it }
        val plain = decodeKey(key) ?: return null
        return if (plain.codePointCount(0, plain.length) == 1 && plain.codePointAt(0) < 0x1F000) plain + "️" else plain
    }

    /** True when [s] reads as one emoji (no letters, no plain digits unless a keycap). */
    fun looksLikeEmoji(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        val cps = t.codePoints().toArray()
        if (cps.size > 8) return false
        val keycap = 0x20E3 in cps
        return cps.all { c ->
            c >= 0xA9 || (keycap && (c == 0x23 || c == 0x2A || c in 0x30..0x39))
        } && cps.none { Character.isLetter(it) || Character.isWhitespace(it) }
    }

    // ---------------------------------------------------------------- reaction picker, usage and effects

    /** The picker's MAYHEM section, in this order. */
    val MAYHEM_REACTS = listOf("📡", "📻", "🛰️", "🔊", "⚡", "🎈", "✈️", "🎯", "🚨", "📶", "🛸", "🚁", "🚀", "🔭", "🎧",
        "🔋", "🧲", "🔌", "💾", "🧪", "☢️", "🌩️", "🗼", "🏴‍☠️")
    const val QUICK_SLOTS = 11
    const val FREQUENT_MAX = 16
    const val USAGE_MAX = 200
    const val FAV_PREF = "mm.chat.react.fav"
    const val USAGE_PREF = "mm.chat.react.usage"

    /** DOUBLOONS and PEEN rain a picture (the doubloon, the peen) over the chat, the TPP skull's and peen's own effects. */
    enum class Fx {
        HEARTS, SIREN, WAVES, CONFETTI, ROCKET, MONEY, LIGHTNING, DOUBLOONS, PEEN,
        FIRE, LAUGH, SKULL, EYES, THUMBS, TARGET, FLYBY, BALLOONS, SOUND, RADIATION, PIRATE,
    }

    /** Every fire picture, which plays the same fire as 🔥 (as Wardrive Go plays them). */
    val FIRE_SPRITES: List<String> =
        listOf("x_fire1", "x_fire2", "x_fire3", "x_fire4", "x_firegood", "x_fireguy", "x_tppfire", "x_tppfirebounce")

    /** Picture triggers, as Wardrive Go plays them (the catalog's `fx` for x_tpp and peen, the chest's confetti and the
     *  fire pictures' fire). */
    private val FX_SPRITES: Map<String, Fx> =
        mapOf("x_tpp" to Fx.DOUBLOONS, "peen" to Fx.PEEN, "x_loot" to Fx.CONFETTI) + FIRE_SPRITES.associateWith { Fx.FIRE }

    /** A catalog `fx` name to its effect (null = just the normal burst). */
    fun fxNamed(name: String?): Fx? = when (name) { "doubloons" -> Fx.DOUBLOONS; "peen" -> Fx.PEEN; else -> null }

    private val FX_EMOJI: Map<Fx, List<String>> = mapOf(
        Fx.HEARTS to listOf("❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "🩷", "🩵", "💖", "💕", "💗", "💓", "💞", "😍", "🥰"),
        Fx.SIREN to listOf("🚨", "🚓"),
        Fx.WAVES to listOf("📡", "📶", "🛰️"),
        Fx.CONFETTI to listOf("🎉", "🎊", "🥳"),
        Fx.ROCKET to listOf("🚀"),
        Fx.MONEY to listOf("💸", "💰", "🤑", "💵"),
        Fx.LIGHTNING to listOf("⚡", "🌩️"),
        Fx.FIRE to listOf("🔥"),
        Fx.LAUGH to listOf("😂", "🤣"),
        Fx.SKULL to listOf("💀", "☠️"),
        Fx.EYES to listOf("👀"),
        Fx.THUMBS to listOf("👍", "💯"),
        Fx.TARGET to listOf("🎯"),
        Fx.FLYBY to listOf("✈️", "🛸", "🚁"),
        Fx.BALLOONS to listOf("🎈"),
        Fx.SOUND to listOf("📻", "🔊", "🎧"),
        Fx.RADIATION to listOf("☢️", "🧪"),
        Fx.PIRATE to listOf("🏴‍☠️"),
    )
    private val FX_BY_KEY: Map<String, Fx> by lazy {
        HashMap<String, Fx>().also { m ->
            FX_EMOJI.forEach { (fx, list) -> list.forEach { e -> reactionKey(e)?.let { m[it] = fx } } }
            m.putAll(FX_SPRITES)
        }
    }

    /** The full-chat effect a reaction plays when you add it, if any. */
    fun fxFor(key: String): Fx? = FX_BY_KEY[key]

    /** ❤️, what a double-tap toggles. */
    val HEART_KEY: String = "u2764"

    /** The emoji as they are best spelled (with FE0F where it belongs), for keys from the lists above. */
    private val KNOWN_SPELLING: Map<String, String> by lazy {
        LinkedHashMap<String, String>().also { m ->
            (QUICK + MAYHEM_REACTS + FX_EMOJI.values.flatten()).forEach { e -> reactionKey(e)?.let { k -> m.putIfAbsent(k, e) } }
        }
    }

    /** One used reaction: how often you added it and when you last did. */
    data class Usage(val key: String, val n: Int, val last: Long)

    /** Most used first, the newest wins a tie. */
    fun rankUsage(u: List<Usage>): List<Usage> = u.sortedWith(compareByDescending<Usage> { it.n }.thenByDescending { it.last })

    /** The stored list (a JSON array of `key|count|lastMs`), dropping anything that isn't a reaction key. */
    fun parseUsage(raw: String?): List<Usage> {
        val a = runCatching { JSONArray(raw ?: "[]") }.getOrNull() ?: return emptyList()
        val out = ArrayList<Usage>()
        for (i in 0 until a.length()) {
            val s = a.opt(i) as? String ?: continue
            val p = s.split('|')
            if (p.size < 2 || !isReactionKey(p[0])) continue
            val n = p[1].toDoubleOrNull()?.toInt() ?: continue
            if (n <= 0) continue
            out.add(Usage(p[0], n, p.getOrNull(2)?.toDoubleOrNull()?.toLong() ?: 0L))
        }
        return rankUsage(out.distinctBy { it.key })
    }

    fun saveUsage(u: List<Usage>): String = JSONArray(u.map { "${it.key}|${it.n}|${it.last}" }).toString()

    /** Counts one add of [key], keeping at most [USAGE_MAX] entries. */
    fun bumpUsage(u: List<Usage>, key: String, now: Long): List<Usage> {
        if (!isReactionKey(key)) return u
        val was = u.firstOrNull { it.key == key }
        return rankUsage(u.filter { it.key != key } + Usage(key, (was?.n ?: 0) + 1, now)).take(USAGE_MAX)
    }

    /** Your top [n] reaction keys. */
    fun frequent(u: List<Usage>, n: Int = FREQUENT_MAX): List<String> = rankUsage(u).map { it.key }.distinct().take(n)

    /** The stored favorites (a JSON array of keys, oldest first). */
    fun parseFavs(raw: String?): List<String> {
        val a = runCatching { JSONArray(raw ?: "[]") }.getOrNull() ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.opt(it) as? String }.filter { isReactionKey(it) }.distinct()
    }

    fun saveFavs(favs: List<String>): String = JSONArray(favs).toString()

    /** Stars or unstars a key, newest favorite last. */
    fun toggleFav(favs: List<String>, key: String): List<String> = if (key in favs) favs - key else favs + key

    /** The quick strip: favorites, then most used, then the defaults, no repeats, [n] long. */
    fun quickStrip(favs: List<String>, usage: List<Usage>, n: Int = QUICK_SLOTS, shown: (String) -> Boolean = { true }): List<String> {
        val out = ArrayList<String>(n)
        fun add(k: String?) { if (k != null && isReactionKey(k) && shown(k) && k !in out && out.size < n) out.add(k) }
        favs.forEach { add(it) }
        rankUsage(usage).forEach { add(it.key) }
        QUICK.forEach { add(reactionKey(it)) }
        return out
    }

    /** One picker entry from emoji.json: the emoji, its name, its category index and the Unicode version. */
    data class EmojiEntry(val e: String, val n: String, val c: Int, val v: Double = 0.0) {
        val words: List<String> by lazy { n.lowercase().split(WORD_SPLIT).filter { it.isNotEmpty() } }
    }

    data class EmojiTable(val cats: List<String>, val emoji: List<EmojiEntry>)

    private val WORD_SPLIT = Regex("[\\s:,_.“”&()-]+")

    /** emoji.json (`{"cats":[...],"emoji":[{"e","n","c","v"}]}`); null when it can't be read. */
    fun parseEmojiTable(json: String): EmojiTable? = runCatching {
        val o = JSONObject(json)
        val ca = o.getJSONArray("cats")
        val arr = o.getJSONArray("emoji")
        EmojiTable(List(ca.length()) { ca.getString(it) }, List(arr.length()) { i ->
            val j = arr.getJSONObject(i)
            EmojiEntry(j.getString("e"), j.optString("n"), j.optInt("c", 0), j.optDouble("v", 0.0))
        })
    }.getOrNull()

    /** Emoji whose name has a word starting with every typed word (any case), in table order. */
    fun searchEmoji(table: List<EmojiEntry>, q: String, max: Int = 160): List<EmojiEntry> {
        val words = q.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val out = ArrayList<EmojiEntry>()
        for (x in table) {
            if (words.all { w -> x.words.any { it.startsWith(w) } }) { out.add(x); if (out.size >= max) break }
        }
        return out
    }

    // ---------------------------------------------------------------- picture reactions (assets/reactions_tpp.json)

    /**
     * One picture reaction from the TPP catalog (a trimmed copy of Wardrive Go's reactions.json): its key, name, search
     * words, art name (res/drawable-nodpi, or res/raw for an animated GIF), and its effect on your own add.
     */
    data class SpriteEntry(val k: String, val n: String, val a: String, val img: String, val anim: Boolean, val fx: Fx?) {
        val words: List<String> by lazy { (n + " " + a).lowercase().split(WORD_SPLIT).filter { it.isNotEmpty() } }
    }

    /** The catalog in picker order: the Wardrive Go customs (`custom`), then the Pirates' Plunder emoji (`server`). */
    data class SpriteCatalog(val custom: List<SpriteEntry>, val server: List<SpriteEntry>) {
        val all: List<SpriteEntry> get() = custom + server
    }

    /** reactions_tpp.json; entries with a bad key or no art name are dropped, duplicates keep the first. Null if unreadable. */
    fun parseSpriteCatalog(json: String): SpriteCatalog? = runCatching {
        val o = JSONObject(json)
        val seen = HashSet<String>()
        fun list(name: String): List<SpriteEntry> {
            val arr = o.optJSONArray(name) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val j = arr.optJSONObject(i) ?: return@mapNotNull null
                val k = j.optString("k"); val img = j.optString("img")
                if (!SPRITE_RE.matches(k) || img.isEmpty() || !seen.add(k)) return@mapNotNull null
                SpriteEntry(k, j.optString("n", k.removePrefix("x_")), j.optString("a"), img, j.optBoolean("anim", false), fxNamed(j.optString("fx")))
            }
        }
        SpriteCatalog(list("custom"), list("server"))
    }.getOrNull()

    /** Pictures where every typed word starts a word of the name or search words, or sits inside the name (server names run together). */
    fun searchSprites(entries: List<SpriteEntry>, q: String): List<SpriteEntry> {
        val words = q.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return entries.filter { x -> words.all { w -> x.words.any { it.startsWith(w) } || x.n.lowercase().contains(w) } }
    }

    // ---------------------------------------------------------------- message list: grouping and day dividers

    const val GROUP_GAP_MS = 5 * 60_000L

    fun sameDay(a: Long, b: Long, tz: TimeZone = TimeZone.getDefault()): Boolean {
        val ca = Calendar.getInstance(tz).apply { timeInMillis = a }
        val cb = Calendar.getInstance(tz).apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
    }

    /** Whether [m] sits under the previous shown message's name row instead of getting its own. */
    fun groupsWith(prev: Msg?, m: Msg, tz: TimeZone = TimeZone.getDefault()): Boolean {
        if (prev == null || prev.uid != m.uid || prev.name != m.name || prev.deleted || m.re != null) return false
        if (prev.ts <= 0 || m.ts <= 0 || m.ts < prev.ts || m.ts - prev.ts > GROUP_GAP_MS) return false
        return sameDay(prev.ts, m.ts, tz)
    }

    /** Whether a day divider goes above a message at [ts] after one at [prevTs]. */
    fun newDay(prevTs: Long?, ts: Long, tz: TimeZone = TimeZone.getDefault()): Boolean =
        prevTs == null || prevTs <= 0 || !sameDay(prevTs, ts, tz)

    /** The day divider: TODAY, YESTERDAY, else "MON, NOV 3", with the year when it isn't this year. */
    fun dayLabel(ts: Long, now: Long, tz: TimeZone = TimeZone.getDefault()): String {
        if (ts <= 0) return ""
        if (sameDay(ts, now, tz)) return "TODAY"
        val y = Calendar.getInstance(tz).apply { timeInMillis = now; add(Calendar.DAY_OF_YEAR, -1) }.timeInMillis
        if (sameDay(ts, y, tz)) return "YESTERDAY"
        val d = Calendar.getInstance(tz).apply { timeInMillis = ts }
        val n = Calendar.getInstance(tz).apply { timeInMillis = now }
        val s = "${DAYS[d.get(Calendar.DAY_OF_WEEK) - 1]}, ${MONTHS[d.get(Calendar.MONTH)]} ${d.get(Calendar.DAY_OF_MONTH)}"
        return if (d.get(Calendar.YEAR) == n.get(Calendar.YEAR)) s else "$s, ${d.get(Calendar.YEAR)}"
    }

    /** A row's stamp, time only ("9:41 PM"): the day lives in the divider above. */
    /** The hue (0..359) of a uid, the same FNV-1a hash as web avatarHue, so a person has one color everywhere. */
    fun nameHue(uid: String): Int {
        var h = 2166136261L.toInt()
        for (c in uid) { h = h xor c.code; h *= 16777619 }
        return ((h.toLong() and 0xFFFFFFFFL) % 360L).toInt()
    }

    fun timeOnly(ts: Long, tz: TimeZone = TimeZone.getDefault()): String {
        if (ts <= 0) return ""
        return SimpleDateFormat("h:mm a", Locale.US).apply { timeZone = tz }.format(Date(ts))
    }

    private val DAYS = listOf("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT")
    private val MONTHS = listOf("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC")

    /** Who reacted with one emoji: "You" first, then names (any case order), "someone" for a uid with no name. */
    fun whoReacted(uids: Set<String>, me: String?, names: Map<String, String?>): List<String> {
        val mine = me != null && me in uids
        val others = uids.filter { it != me }.map { names[it]?.takeIf { n -> n.isNotBlank() } ?: "someone" }
            .sortedWith(compareBy<String> { it == "someone" }.thenBy { it.lowercase() })
        return if (mine) listOf("You") + others else others
    }

    // ---------------------------------------------------------------- names

    enum class NameCheck { OK, FORMAT, RESERVED }

    fun checkName(name: String, owner: Boolean = false): NameCheck = when {
        !NAME_RE.matches(name) -> NameCheck.FORMAT
        !owner && isReserved(name) -> NameCheck.RESERVED
        else -> NameCheck.OK
    }

    fun isReserved(name: String): Boolean = name.lowercase().let { n -> RESERVED.any { it in n } }

    fun handleKey(name: String): String = name.lowercase()

    /** The one PATCH at /mm_chat that claims a name (and frees the old one on a rename). Values are JSON-ready. */
    fun claimPatch(uid: String, name: String, src: String, oldName: String?): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        val newKey = handleKey(name)
        val oldKey = oldName?.let { handleKey(it) }
        if (oldKey != newKey) m["handles/$newKey"] = uid
        m["users/$uid"] = mapOf("name" to name, "src" to src, "ts" to SERVER_TS)
        if (oldKey != null && oldKey != newKey) m["handles/$oldKey"] = null
        return m
    }

    val SERVER_TS: Map<String, String> = mapOf(".sv" to "timestamp")

    // ---------------------------------------------------------------- unread, typing, online

    /** A message newer than my last read exists (my own never counts). Push ids sort by time. */
    fun hasUnread(latestKey: String?, latestUid: String?, lastRead: String?, myUid: String?): Boolean =
        latestKey != null && latestUid != myUid && (lastRead == null || latestKey > lastRead)

    fun fresh(ts: Long, now: Long, windowMs: Long): Boolean = ts > 0 && now - ts < windowMs

    data class Presence(val uid: String, val name: String, val ts: Long)

    fun presence(tree: Map<String, Any?>): List<Presence> = tree.mapNotNull { (uid, v) ->
        val o = v as? Map<*, *> ?: return@mapNotNull null
        Presence(uid, o["name"] as? String ?: return@mapNotNull null, num(o["ts"]))
    }

    fun freshNames(tree: Map<String, Any?>, now: Long, windowMs: Long, except: Set<String>): List<String> =
        presence(tree).filter { it.uid !in except && fresh(it.ts, now, windowMs) }.sortedBy { it.name.lowercase() }.map { it.name }

    fun typingLine(names: List<String>): String = when (names.size) {
        0 -> ""
        1 -> "${names[0]} is typing…"
        else -> "${names.size} people are typing…"
    }

    // ---------------------------------------------------------------- messages

    data class Msg(
        val id: String, val uid: String, val name: String, val ts: Long, val text: String = "", val re: String? = null,
        val img: Boolean = false, val w: Int = 0, val h: Int = 0, val edited: Long = 0L, val deleted: Boolean = false,
        val deletedBy: String? = null,
    )

    fun parseMsg(id: String, any: Any?): Msg? {
        val c = (if (any is JSONObject) plain(any) else any) as? Map<*, *> ?: return null
        val text = c["text"] as? String ?: ""
        val img = c["img"] == true
        val deleted = c["deleted"] == true
        if (text.isEmpty() && !img && !deleted) return null
        return Msg(id = id, uid = c["uid"] as? String ?: "", name = c["name"] as? String ?: "?", ts = num(c["ts"]), text = text,
            re = (c["re"] as? String)?.takeIf { it.isNotEmpty() }, img = img, w = num(c["w"]).toInt(), h = num(c["h"]).toInt(),
            edited = num(c["edited"]), deleted = deleted, deletedBy = c["deletedBy"] as? String)
    }

    // ---------------------------------------------------------------- current names by uid

    /** A chat name and the server time it is known from: users/<uid>.ts, or the ts of a message that carried it. */
    data class NameAt(val name: String, val ts: Long)

    /** The whole users node in one read: uid to current name and when it was claimed. */
    fun parseUsers(any: Any?): Map<String, NameAt> {
        val c = (if (any is JSONObject) plain(any) else any) as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, NameAt>()
        for ((k, v) in c) {
            val u = v as? Map<*, *> ?: continue
            val n = u["name"] as? String ?: continue
            if (n.isNotEmpty()) out[k.toString()] = NameAt(n, num(u["ts"]))
        }
        return out
    }

    /**
     * One sighting of [uid] going by [name] at server time [ts]; the newer sighting wins, so an old message loaded
     * later never undoes a rename. Returns [names] itself when nothing changed.
     */
    fun noteName(names: Map<String, NameAt>, uid: String, name: String, ts: Long): Map<String, NameAt> {
        if (uid.isEmpty() || name.isEmpty() || name == "?") return names
        val cur = names[uid]
        if (cur != null && (cur.name == name || ts <= cur.ts)) return names
        return names + (uid to NameAt(name, ts))
    }

    /** Every message's own name noted in turn (a message only moves an entry forward in time). */
    fun noteNames(names: Map<String, NameAt>, msgs: List<Msg>): Map<String, NameAt> {
        var out = names
        for (m in msgs) out = noteName(out, m.uid, m.name, m.ts)
        return out
    }

    /** Two maps merged entry by entry, the newer sighting winning. */
    fun mergeNames(a: Map<String, NameAt>, b: Map<String, NameAt>): Map<String, NameAt> {
        var out = a
        for ((u, n) in b) out = noteName(out, u, n.name, n.ts)
        return out
    }

    /** Who wrote [m] as they are called now: the current name by uid, else the name stored with the message. */
    fun authorName(names: Map<String, NameAt>, m: Msg): String = names[m.uid]?.name ?: m.name

    /** Every message drawn under its author's current name (avatar, colors, quotes and grouping all follow it). */
    fun withCurrentNames(msgs: List<Msg>, names: Map<String, NameAt>): List<Msg> =
        if (names.isEmpty()) msgs else msgs.map { m -> authorName(names, m).let { n -> if (n == m.name) m else m.copy(name = n) } }

    /** "↳ name: text…" for a reply quote or a sheet preview. */
    fun snippet(m: Msg?, max: Int = 60): String = when {
        m == null -> "an earlier message"
        m.deleted -> "message deleted"
        m.text.isNotEmpty() -> m.text.replace('\n', ' ').let { if (it.length > max) it.take(max).trimEnd() + "…" else it }
        m.img -> "photo"
        else -> ""
    }

    /** Where `@name` (any case) sits in [text], whole words only, so @bob never lights @bobby. */
    fun mentionRanges(text: String, name: String): List<IntRange> {
        if (name.isEmpty()) return emptyList()
        val out = ArrayList<IntRange>()
        fun word(c: Char) = c.isLetterOrDigit() || c == '_' || c == '.' || c == '-'
        var i = text.indexOf('@')
        while (i >= 0) {
            val end = i + 1 + name.length
            if ((i == 0 || !word(text[i - 1])) && end <= text.length && text.regionMatches(i + 1, name, 0, name.length, ignoreCase = true) &&
                (end == text.length || !word(text[end]))) out.add(i until end)
            i = text.indexOf('@', i + 1)
        }
        return out
    }

    /** A steady color index for a uid's avatar. */
    fun avatarIndex(uid: String, n: Int): Int {
        var h = 0
        for (c in uid) h = h * 31 + c.code
        return ((h % n) + n) % n
    }

    // ---------------------------------------------------------------- photos

    /** The long side brought down to [max], aspect kept. */
    fun fitSize(w: Int, h: Int, max: Int = PHOTO_MAX_SIDE): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 0 to 0
        val long = maxOf(w, h)
        if (long <= max) return w to h
        val s = max.toDouble() / long
        return maxOf(1, Math.round(w * s).toInt()) to maxOf(1, Math.round(h * s).toInt())
    }

    val QUALITIES = intArrayOf(85, 75, 65, 55, 45)

    /**
     * The photo shrink: start at ≤800 px on the long side, step the JPEG quality down, then the size (to 80 percent)
     * and the qualities again, until it fits [maxBytes]. [encode] is (w, h, quality) → JPEG bytes. Null if even a
     * small one won't fit.
     */
    fun shrink(w: Int, h: Int, maxBytes: Int = PHOTO_MAX_BYTES, encode: (Int, Int, Int) -> ByteArray): Triple<ByteArray, Int, Int>? {
        var (cw, ch) = fitSize(w, h)
        if (cw == 0) return null
        while (true) {
            for (q in QUALITIES) {
                val b = encode(cw, ch, q)
                if (b.size <= maxBytes) return Triple(b, cw, ch)
            }
            if (maxOf(cw, ch) <= 160) return null
            cw = maxOf(1, (cw * 0.8).toInt()); ch = maxOf(1, (ch * 0.8).toInt())
        }
    }

    // ---------------------------------------------------------------- avatars (mm_chat/avatars/<uid>, read per uid)

    const val AVATAR_PX = 160
    const val AVATAR_MAX_B64 = 60_000
    val AVATAR_QUALITIES = intArrayOf(80, 70, 60, 50, 40)

    /** A photo or emoji avatar; [ts] is its server time (the photo's cache key). */
    data class Avatar(val ts: Long, val emoji: String?, val hasImg: Boolean)

    /** One avatars/<uid> record: the avatar and, for a photo, its base64 JPEG. Null when empty or malformed. */
    fun parseAvatar(any: Any?): Pair<Avatar, String?>? {
        val c = (if (any is JSONObject) plain(any) else any) as? Map<*, *> ?: return null
        val ts = num(c["ts"])
        val img = (c["img"] as? String)?.takeIf { it.isNotEmpty() && it.length <= AVATAR_MAX_B64 }
        if (img != null) return Avatar(ts, null, true) to img
        val e = (c["e"] as? String)?.takeIf { isReactionKey(it) } ?: return null
        return Avatar(ts, e, false) to null
    }

    /** Base64 length (no wrapping, padded) of [bytes] bytes. */
    fun base64Len(bytes: Int): Int = (bytes + 2) / 3 * 4

    /** The first quality (80 down to 40) whose JPEG fits [AVATAR_MAX_B64] base64 chars, with its bytes; null if none. */
    fun avatarJpeg(encode: (Int) -> ByteArray): Pair<Int, ByteArray>? {
        for (q in AVATAR_QUALITIES) {
            val b = encode(q)
            if (base64Len(b.size) <= AVATAR_MAX_B64) return q to b
        }
        return null
    }

    /** The centered square of a [w] by [h] picture: (left, top, side). */
    fun centerSquare(w: Int, h: Int): Triple<Int, Int, Int> {
        val side = maxOf(1, minOf(w, h))
        return Triple(maxOf(0, (w - side) / 2), maxOf(0, (h - side) / 2), side)
    }

    fun avatarPhotoBody(b64: String): Map<String, Any?> = mapOf("img" to b64, "ts" to SERVER_TS)
    fun avatarEmojiBody(key: String): Map<String, Any?> = mapOf("e" to key, "ts" to SERVER_TS)

    /** Today's photo count, reset when the day changes. */
    fun photoAllowed(day: Int, savedDay: Int, savedCount: Int): Boolean = savedDay != day || savedCount < PHOTOS_PER_DAY

    // ---------------------------------------------------------------- sign-in

    private val rng = SecureRandom()

    fun randomToken(bytes: Int = 24): String {
        val b = ByteArray(bytes); rng.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * The accounts:signInWithIdp body. The provider's token carries sha256hex(raw nonce); Firebase gets the RAW one
     * and checks the two match.
     */
    fun signInBody(provider: String, idToken: String, rawNonce: String?, requestUri: String = "http://localhost"): String {
        val post = StringBuilder("id_token=").append(enc(idToken)).append("&providerId=").append(enc(provider))
        if (!rawNonce.isNullOrEmpty()) post.append("&nonce=").append(enc(rawNonce))
        return JSONObject().put("postBody", post.toString()).put("requestUri", requestUri)
            .put("returnSecureToken", true).put("returnIdpCredential", true).toString()
    }

    /** Linking is the same signInWithIdp call plus the current Firebase id token, so the provider joins this uid. */
    fun linkBody(firebaseIdToken: String, provider: String, idToken: String, rawNonce: String?, requestUri: String = "http://localhost"): String =
        JSONObject(signInBody(provider, idToken, rawNonce, requestUri)).put("idToken", firebaseIdToken).toString()

    /** "Apple" or "Google" for a Firebase provider id, null for anything else. */
    fun providerLabel(providerId: String): String? = when (providerId) {
        "apple.com" -> "Apple"
        "google.com" -> "Google"
        else -> null
    }

    /** accounts:lookup's providers on this account, in the order Firebase lists them, only Apple and Google. */
    fun linkedProviders(lookupJson: String): List<String> {
        val users = runCatching { JSONObject(lookupJson).optJSONArray("users") }.getOrNull() ?: return emptyList()
        val infos = users.optJSONObject(0)?.optJSONArray("providerUserInfo") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until infos.length()) {
            val p = infos.optJSONObject(i)?.optString("providerId") ?: continue
            if (providerLabel(p) != null && p !in out) out.add(p)
        }
        return out
    }

    /** The LINKED row's text, e.g. "Google, Apple". */
    fun linkedLine(providers: List<String>): String = providers.mapNotNull { providerLabel(it) }.joinToString(", ")

    /** The providers this account could still add, Apple first. */
    fun linkable(providers: List<String>): List<String> = listOf("apple.com", "google.com").filter { it !in providers }

    sealed class LinkOutcome {
        data class Linked(val idToken: String, val refreshToken: String, val expiresIn: Any?) : LinkOutcome()
        data class Failed(val message: String) : LinkOutcome()
    }

    /**
     * What a link call came back with. Success only when Firebase returned THIS uid (anything else keeps the old
     * session). The provider-already-has-an-account codes become the "delete it first" line, everything else is generic.
     */
    fun linkOutcome(code: Int, body: String, provider: String, currentUid: String?): LinkOutcome {
        val j = runCatching { JSONObject(body) }.getOrNull()
        val err = when {
            code != 200 -> j?.optJSONObject("error")?.optString("message").orEmpty()
            // with returnIdpCredential, an already-linked credential can come back as 200 plus errorMessage
            else -> j?.optString("errorMessage").orEmpty()
        }
        if (code != 200 || err.isNotEmpty()) return LinkOutcome.Failed(linkError(err, provider))
        val local = j?.optString("localId").orEmpty()
        val tok = j?.optString("idToken").orEmpty()
        if (currentUid.isNullOrEmpty() || local != currentUid || tok.isEmpty()) return LinkOutcome.Failed(LINK_FAILED)
        return LinkOutcome.Linked(tok, j?.optString("refreshToken").orEmpty(), j?.opt("expiresIn"))
    }

    /** Firebase's error code (e.g. "CREDENTIAL_ALREADY_IN_USE : ...") in plain words. */
    fun linkError(serverMessage: String, provider: String): String {
        val code = serverMessage.substringBefore(':').trim()
        val name = providerLabel(provider) ?: "That"
        return if (code == "FEDERATED_USER_ID_ALREADY_LINKED" || code == "CREDENTIAL_ALREADY_IN_USE")
            "That $name sign-in already has its own chat account. Delete it first (sign in with it, then Delete account on the sign-in screen), then link again."
        else LINK_FAILED
    }

    /**
     * Delete account's database cleanup: my name freed and my presence gone. Null without a chat name (signed in, name
     * never picked), when only the Firebase account is deleted and nothing else is touched.
     */
    fun accountCleanup(uid: String, name: String?): Map<String, Any?>? {
        if (name.isNullOrEmpty()) return null
        val gone = LinkedHashMap<String, Any?>()
        gone["users/$uid"] = null; gone["online/$uid"] = null; gone["typing/$uid"] = null
        gone["handles/${handleKey(name)}"] = null
        return gone
    }

    fun linkedNote(provider: String): String = "${providerLabel(provider) ?: "Account"} linked, either sign-in opens this chat name"

    const val LINK_FAILED = "Could not link, try again"

    fun refreshBody(refreshToken: String): String = "grant_type=refresh_token&refresh_token=${enc(refreshToken)}"

    fun appleAuthorizeUrl(servicesId: String, redirect: String, rawNonce: String, state: String): String =
        "https://appleid.apple.com/auth/authorize?client_id=${enc(servicesId)}&redirect_uri=${enc(redirect)}" +
            "&response_type=code%20id_token&response_mode=fragment&nonce=${sha256Hex(rawNonce)}&state=${enc(state)}"

    /** The `a=b&c=d` pairs of a URL fragment (or query), decoded. */
    fun fragmentParams(fragment: String?): Map<String, String> {
        if (fragment.isNullOrEmpty()) return emptyMap()
        return fragment.removePrefix("#").split('&').filter { it.isNotEmpty() }.associate { p ->
            val i = p.indexOf('=')
            val k = if (i < 0) p else p.substring(0, i)
            val v = if (i < 0) "" else p.substring(i + 1)
            java.net.URLDecoder.decode(k, "UTF-8") to java.net.URLDecoder.decode(v, "UTF-8")
        }
    }

    /** Apple's return: the id_token when [state] matches, else why not. */
    fun appleResult(fragment: String?, expectedState: String?): Result<String> {
        val p = fragmentParams(fragment)
        p["error"]?.let { return Result.failure(IllegalStateException(if (it == "user_cancelled_authorize") "Sign-in canceled" else "Apple sign-in failed")) }
        if (expectedState.isNullOrEmpty() || p["state"] != expectedState) return Result.failure(IllegalStateException("Sign-in expired, try again"))
        val t = p["id_token"]
        return if (t.isNullOrEmpty()) Result.failure(IllegalStateException("Apple sign-in failed")) else Result.success(t)
    }

    // ---------------------------------------------------------------- push ids

    private const val PUSH_CHARS = "-0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz"
    private var lastPushTime = 0L
    private val lastRand = IntArray(12)

    /** A Firebase push id (time-ordered), made here so a photo's image can be written before its message. */
    @Synchronized
    fun pushId(now: Long = System.currentTimeMillis()): String {
        val dup = now == lastPushTime
        lastPushTime = now
        val ts = CharArray(8)
        var t = now
        for (i in 7 downTo 0) { ts[i] = PUSH_CHARS[(t % 64).toInt()]; t /= 64 }
        if (!dup) for (i in 0 until 12) lastRand[i] = rng.nextInt(64)
        else {
            var i = 11
            while (i >= 0 && lastRand[i] == 63) { lastRand[i] = 0; i-- }
            if (i >= 0) lastRand[i]++
        }
        return String(ts) + lastRand.joinToString("") { PUSH_CHARS[it].toString() }
    }

    // ---------------------------------------------------------------- SSE trees

    /** JSON (org.json) to plain maps and lists, JSON null to null. */
    fun plain(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> LinkedHashMap<String, Any?>().also { m -> v.keys().forEach { k -> plain(v.opt(k))?.let { m[k] = it } } }
        is JSONArray -> (0 until v.length()).map { plain(v.opt(it)) }
        else -> v
    }

    /** One SSE put/patch at [path] ("/", "/id", "/id/field") applied to a tree. */
    fun applyEvent(tree: MutableMap<String, Any?>, event: String, path: String, data: Any?) {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (event == "patch") {
            val d = data as? Map<*, *> ?: return
            for ((k, v) in d) setPath(tree, parts + k.toString().split('/').filter { it.isNotEmpty() }, v)
        } else if (parts.isEmpty()) {
            tree.clear()
            (data as? Map<*, *>)?.forEach { (k, v) -> if (v != null) tree[k.toString()] = v }
        } else setPath(tree, parts, data)
    }

    @Suppress("UNCHECKED_CAST")
    private fun setPath(tree: MutableMap<String, Any?>, path: List<String>, value: Any?) {
        if (path.isEmpty()) return
        if (path.size == 1) { if (value == null) tree.remove(path[0]) else tree[path[0]] = value; return }
        val child = (tree[path[0]] as? Map<String, Any?>)?.let { LinkedHashMap(it) } ?: LinkedHashMap()
        setPath(child, path.drop(1), value)
        if (child.isEmpty()) tree.remove(path[0]) else tree[path[0]] = child
    }

    /** Reactions for one message: key → the uids that chose it. */
    fun reactionsOf(tree: Map<String, Any?>, msgId: String): Map<String, Set<String>> {
        val m = tree[msgId] as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, Set<String>>()
        for ((k, v) in m) {
            val key = k.toString()
            if (!isReactionKey(key)) continue
            val uids = (v as? Map<*, *>)?.filterValues { it == true }?.keys?.map { it.toString() }?.toSet() ?: continue
            if (uids.isNotEmpty()) out[key] = uids
        }
        return out
    }

    fun trueKeys(any: Any?): Set<String> = (any as? Map<*, *>)?.filterValues { it == true }?.keys?.map { it.toString() }?.toSet() ?: emptySet()

    fun num(v: Any?): Long = when (v) { is Number -> v.toLong(); is String -> v.toLongOrNull() ?: 0L; else -> 0L }

    fun toJson(v: Any?): Any? = when (v) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().also { o -> v.forEach { (k, x) -> o.put(k.toString(), toJson(x)) } }
        is List<*> -> JSONArray().also { a -> v.forEach { a.put(toJson(it)) } }
        else -> v
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
