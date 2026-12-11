package com.rocketgod.mayhem.core.chat

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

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

    /** The quick reactions, in this order, then a + for any one emoji. */
    val QUICK = listOf("📡", "📻", "🛰️", "🔊", "⚡", "🔥",
        "🎈", "✈️", "🎯", "👍", "😂")

    private val KEY_RE = Regex("^u[0-9a-f]{2,6}(_[0-9a-f]{2,6}){0,7}$")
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

    fun isReactionKey(key: String): Boolean = KEY_RE.matches(key)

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

    /** What a key shows as: the quick set's own spelling, or a lone code point asked to draw as an emoji. */
    fun displayKey(key: String): String? {
        QUICK.firstOrNull { reactionKey(it) == key }?.let { return it }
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
