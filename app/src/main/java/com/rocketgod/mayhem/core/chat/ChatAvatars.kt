package com.rocketgod.mayhem.core.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Chat avatars, the same way Wardrive Go does them: mm_chat/avatars/<uid> = a 160 px JPEG (img, base64) or a reaction
 * key (e), keyed by uid and never written into messages. Known avatars come from disk at once (photos as
 * <uid>_<ts>.jpg in the cache folder, the rest in prefs), then each uid is read once per session when its row first
 * shows. Photos stay decoded in a small memory cache. The whole avatars node is never read.
 */
object ChatAvatars {
    private const val PREF = "mm_chat_avatars"

    private val _state = MutableStateFlow<Map<String, ChatLogic.Avatar>>(emptyMap())
    val state: StateFlow<Map<String, ChatLogic.Avatar>> = _state
    private val lock = Any()
    private val fetched = HashSet<String>()
    @Volatile private var diskLoaded = false
    // 160 px RGB_565 is about 50 KB each; 4 MB holds about 80, the rest come back from disk
    private val mem = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    private fun dir(ctx: Context) = File(ctx.applicationContext.cacheDir, "mm_chat_avatar").apply { mkdirs() }
    private fun file(ctx: Context, uid: String, ts: Long) = File(dir(ctx), uid + "_" + ts + ".jpg")
    private fun memKey(uid: String, ts: Long) = "$uid|$ts"

    private fun loadDisk(ctx: Context) {
        if (diskLoaded) return
        synchronized(lock) {
            if (diskLoaded) return
            diskLoaded = true
            runCatching {
                val o = JSONObject(prefs(ctx).getString("meta", "{}") ?: "{}")
                val m = HashMap<String, ChatLogic.Avatar>()
                for (k in o.keys()) {
                    val e = o.optJSONObject(k) ?: continue
                    val key = e.optString("e").takeIf { it.isNotEmpty() && ChatLogic.isReactionKey(it) }
                    val img = e.optBoolean("i")
                    if (img || key != null) m[k] = ChatLogic.Avatar(e.optLong("t"), if (img) null else key, img)
                }
                _state.value = m + _state.value
            }
        }
    }

    private fun saveMeta(ctx: Context) {
        val o = JSONObject()
        _state.value.forEach { (uid, a) ->
            o.put(uid, JSONObject().put("t", a.ts).put("i", a.hasImg).apply { a.emoji?.let { put("e", it) } })
        }
        prefs(ctx).edit().putString("meta", o.toString()).apply()
    }

    private fun put(ctx: Context, uid: String, a: ChatLogic.Avatar?) {
        synchronized(lock) { _state.value = if (a == null) _state.value - uid else _state.value + (uid to a) }
        saveMeta(ctx)
        // this uid's older photos go
        runCatching {
            val keep = if (a != null && a.hasImg) file(ctx, uid, a.ts).name else null
            dir(ctx).listFiles()?.forEach { f -> if (f.name.startsWith(uid + "_") && f.name != keep) f.delete() }
        }
    }

    /** [uid]'s avatar known: from disk at once, then one read of avatars/<uid> per session. */
    suspend fun ensure(ctx: Context, uid: String) {
        if (uid.isBlank() || !Chat.signedIn) return
        withContext(Dispatchers.IO) {
            loadDisk(ctx)
            val first = synchronized(lock) { fetched.add(uid) }
            if (!first) return@withContext
            val v = try { Chat.db("GET", "avatars/$uid") } catch (e: CancellationException) {
                synchronized(lock) { fetched.remove(uid) }; throw e
            } catch (_: Exception) {
                // offline or refused: try again the next time the row shows
                synchronized(lock) { fetched.remove(uid) }; return@withContext
            }
            apply(ctx, uid, v)
        }
    }

    private fun apply(ctx: Context, uid: String, v: Any?) {
        val r = ChatLogic.parseAvatar(v)
        if (r == null) { put(ctx, uid, null); return }
        val (a, img) = r
        if (img != null) {
            val f = file(ctx, uid, a.ts)
            if (!f.exists()) {
                val bytes = runCatching { Base64.decode(img, Base64.NO_WRAP) }.getOrNull()
                val bmp = bytes?.let { decode(it) }
                if (bytes == null || bmp == null) { put(ctx, uid, null); return }
                runCatching { f.writeBytes(bytes) }
                mem.put(memKey(uid, a.ts), bmp)
            }
        }
        put(ctx, uid, a)
    }

    private fun decode(b: ByteArray): Bitmap? =
        BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })

    /** The photo for [uid]'s avatar [a]: memory, then disk. Null when it isn't a photo or isn't cached. */
    suspend fun bitmap(ctx: Context, uid: String, a: ChatLogic.Avatar): Bitmap? {
        if (!a.hasImg) return null
        mem.get(memKey(uid, a.ts))?.let { return it }
        return withContext(Dispatchers.IO) {
            val b = runCatching { file(ctx, uid, a.ts).takeIf { it.exists() }?.readBytes() }.getOrNull()?.let { decode(it) }
            // the cache is gone: the next ensure reads it again
            if (b == null) synchronized(lock) { fetched.remove(uid) }
            b?.also { mem.put(memKey(uid, a.ts), it) }
        }
    }

    /** My avatar from the photo at [uri]. Null when it worked, else what went wrong. */
    suspend fun setPhoto(ctx: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        val uid = Chat.uid.value ?: return@withContext "Sign in first"
        val bytes = ChatImage.avatar(ctx, uri) ?: return@withContext "Couldn't use that photo"
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        try { Chat.db("PUT", "avatars/$uid", ChatLogic.avatarPhotoBody(b64)) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { return@withContext "Couldn't save your avatar, check your connection" }
        refreshMine(ctx, uid)
        null
    }

    /** Reaction [key] as my avatar. Null when it worked. */
    suspend fun setEmoji(ctx: Context, key: String): String? = withContext(Dispatchers.IO) {
        val uid = Chat.uid.value ?: return@withContext "Sign in first"
        if (!ChatLogic.isReactionKey(key)) return@withContext "Can't use that one"
        try { Chat.db("PUT", "avatars/$uid", ChatLogic.avatarEmojiBody(key)) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { return@withContext "Couldn't save your avatar, check your connection" }
        refreshMine(ctx, uid)
        null
    }

    /** Removes [uid]'s avatar: mine, or someone else's for an owner or mod. Null when it worked. */
    suspend fun clear(ctx: Context, uid: String): String? = withContext(Dispatchers.IO) {
        try { Chat.db("DELETE", "avatars/$uid") }
        catch (e: CancellationException) { throw e } catch (_: Exception) { return@withContext "Couldn't remove the avatar" }
        loadDisk(ctx)
        put(ctx, uid, null)
        null
    }

    /** Right after I change mine: read it again (its server ts) instead of waiting for the next session. */
    private suspend fun refreshMine(ctx: Context, uid: String) {
        synchronized(lock) { fetched.remove(uid) }
        ensure(ctx, uid)
    }
}
