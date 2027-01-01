package com.rocketgod.mayhem.core.chat

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import androidx.browser.customtabs.CustomTabsIntent
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.rocketgod.mayhem.Diag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Mayhem Chat over Firebase REST and server-sent events, no Firebase SDK. Sign-in is Apple or Google, only for Chat;
 * the refresh token lives in private prefs (`mm_chat`). Every path is under /mm_chat and every write matches
 * firebase/mm_chat.rules.json. The streams run only while the app is in front: the room's while Chat is open, and
 * one cheap one on the newest message for the CHAT dot while it is not.
 */
object Chat {
    class ChatError(msg: String, val code: Int = 0) : Exception(msg)

    data class Pin(val text: String, val by: String, val name: String, val ts: Long)

    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tokenLock = Mutex()

    // ---- who I am
    private var refreshToken: String? = null
    @Volatile private var idToken: String? = null
    @Volatile private var expiry = 0L
    val uid = MutableStateFlow<String?>(null)
    val src = MutableStateFlow<String?>(null)
    val myName = MutableStateFlow<String?>(null)
    /** users/<uid> has been read since sign-in (so a null name means "not picked yet", not "unknown"). */
    val profileLoaded = MutableStateFlow(false)
    val signingIn = MutableStateFlow(false)
    val authError = MutableStateFlow("")

    // ---- the room
    val msgs = MutableStateFlow<List<ChatLogic.Msg>>(emptyList())
    val reactions = MutableStateFlow<Map<String, Any?>>(emptyMap())
    val typing = MutableStateFlow<Map<String, Any?>>(emptyMap())
    val online = MutableStateFlow<Map<String, Any?>>(emptyMap())
    val pin = MutableStateFlow<Pin?>(null)
    val owners = MutableStateFlow<Set<String>>(emptySet())
    val admins = MutableStateFlow<Set<String>>(emptySet())
    val muted = MutableStateFlow<Set<String>>(emptySet())
    val banned = MutableStateFlow(false)
    val status = MutableStateFlow("")
    val loaded = MutableStateFlow(false)
    val hasOlder = MutableStateFlow(true)
    val unread = MutableStateFlow(false)
    val blocked = MutableStateFlow<Set<String>>(emptySet())

    private var liveTree = LinkedHashMap<String, Any?>()
    private val olderTree = LinkedHashMap<String, Any?>()
    private var reactTree = LinkedHashMap<String, Any?>()
    private var typingTree = LinkedHashMap<String, Any?>()
    private var onlineTree = LinkedHashMap<String, Any?>()
    private var latestTree = LinkedHashMap<String, Any?>()

    private var fg = false
    private var roomWanted = false
    private var roomJobs = ArrayList<Job>()
    private var reactJob: Job? = null
    private var reactFrom: String? = null
    private var unreadJob: Job? = null
    private var lastSend = 0L
    private var typingSentAt = 0L
    private var typingOn = false

    val signedIn: Boolean get() = uid.value != null

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        prefs = app.getSharedPreferences("mm_chat", Context.MODE_PRIVATE)
        refreshToken = prefs.getString("refresh", null)
        if (refreshToken != null) { uid.value = prefs.getString("uid", null); src.value = prefs.getString("src", null) }
        if (uid.value == null) refreshToken = null
        myName.value = prefs.getString("name", null)
        blocked.value = prefs.getStringSet("blocked", emptySet())?.toSet() ?: emptySet()
    }

    // ================================================================ lifecycle

    /** The app came to the front or went away: streams only run while it is in front. */
    fun setForeground(on: Boolean) { fg = on; reconcile() }

    fun openRoom() { roomWanted = true; reconcile() }

    fun closeRoom() { roomWanted = false; reconcile() }

    private fun roomShouldRun() = roomWanted && fg && uid.value != null && myName.value != null && profileLoaded.value

    private fun reconcile() {
        if (!::app.isInitialized) return
        val room = roomShouldRun()
        if (room && roomJobs.isEmpty()) startRoom()
        if (!room && roomJobs.isNotEmpty()) stopRoom()
        val watch = !room && fg && uid.value != null && ChatConfig.apiKey.isNotEmpty()
        if (watch && unreadJob == null) {
            latestTree = LinkedHashMap()
            unreadJob = scope.launch { listen("msgs", "orderBy=${q("\$key")}&limitToLast=1") { e, p, d -> applyEvent(latestTree, e, p, d); updateUnread() } }
        }
        if (!watch) { unreadJob?.cancel(); unreadJob = null }
        if (roomWanted && fg && uid.value != null && !profileLoaded.value) scope.launch { loadProfile() }
    }

    private fun updateUnread() {
        val k = latestTree.keys.maxOrNull()
        val u = (latestTree[k] as? Map<*, *>)?.get("uid") as? String
        unread.value = ChatLogic.hasUnread(k, u, prefs.getString("last_read", null), uid.value)
    }

    private fun markRead() {
        val k = msgs.value.lastOrNull()?.id ?: return
        val prev = prefs.getString("last_read", null)
        if (prev == null || k > prev) prefs.edit().putString("last_read", k).apply()
        unread.value = false
    }

    private fun startRoom() {
        liveTree = LinkedHashMap(); olderTree.clear(); reactTree = LinkedHashMap(); typingTree = LinkedHashMap(); onlineTree = LinkedHashMap()
        loaded.value = false; hasOlder.value = true; reactFrom = null
        // everyone's current name in one read, so old messages show who wrote them as they are called now
        roomJobs.add(scope.launch { loadUsers() })
        roomJobs.add(scope.launch {
            refreshRoles()
            if (banned.value) return@launch
            listen("msgs", "orderBy=${q("\$key")}&limitToLast=${ChatLogic.PAGE}") { e, p, d -> onMsgEvent(e, p, d) }
        })
        roomJobs.add(scope.launch { listen("typing", "") { e, p, d -> applyEvent(typingTree, e, p, d); typing.value = LinkedHashMap(typingTree) } })
        roomJobs.add(scope.launch { listen("online", "") { e, p, d -> applyEvent(onlineTree, e, p, d); online.value = LinkedHashMap(onlineTree) } })
        roomJobs.add(scope.launch {
            val t = LinkedHashMap<String, Any?>()
            listen("pin", "") { e, p, d ->
                // a single object: nest it so the same tree code applies
                val wrap = LinkedHashMap<String, Any?>(); if (t.isNotEmpty()) wrap["v"] = LinkedHashMap(t)
                applyEvent(wrap, e, "/v$p".trimEnd('/'), d)
                t.clear(); (wrap["v"] as? Map<*, *>)?.forEach { (k, v) -> t[k.toString()] = v }
                val text = t["text"] as? String
                pin.value = if (text.isNullOrEmpty()) null else Pin(text, t["by"] as? String ?: "", t["name"] as? String ?: "", ChatLogic.num(t["ts"]))
            }
        })
        // presence every minute, and the roles with it
        roomJobs.add(scope.launch {
            while (currentCoroutineContext().isActive) {
                val me = uid.value; val n = myName.value
                if (me != null && n != null && !banned.value) runCatching { db("PUT", "online/$me", mapOf("name" to n, "ts" to ChatLogic.SERVER_TS)) }
                delay(ChatLogic.ONLINE_EVERY_MS)
                refreshRoles()
            }
        })
    }

    private fun stopRoom() {
        roomJobs.forEach { it.cancel() }; roomJobs.clear()
        reactJob?.cancel(); reactJob = null
        val me = uid.value
        if (me != null) scope.launch {
            runCatching { db("PATCH", "", mapOf("online/$me" to null, "typing/$me" to null)) }
        }
        typingOn = false
    }

    private fun onMsgEvent(e: String, p: String, d: Any?) {
        val before = HashMap(liveTree)
        applyEvent(liveTree, e, p, d)
        // a message that slid out of the newest-100 window stays on screen (nothing is ever hard-deleted)
        for ((k, v) in before) if (k !in liveTree && v != null) olderTree[k] = v
        if (e == "put" && p == "/") { loaded.value = true; if (liveTree.size < ChatLogic.PAGE && olderTree.isEmpty()) hasOlder.value = false }
        rebuild()
    }

    private fun rebuild() {
        val all = java.util.TreeMap<String, Any?>()
        all.putAll(olderTree); all.putAll(liveTree)
        val raw = all.mapNotNull { (k, v) -> ChatLogic.parseMsg(k, v) }
        synchronized(namesLock) {
            rawMsgs = raw
            // a rename shows up on the person's next message
            val next = ChatLogic.noteNames(nameTimes, raw)
            if (next !== nameTimes) { nameTimes = next; userNames.value = userNames.value + next.mapValues { it.value.name } }
            msgs.value = ChatLogic.withCurrentNames(raw, nameTimes)
        }
        if (roomJobs.isNotEmpty()) markRead()
        val oldest = if (all.isEmpty()) null else all.firstKey()
        if (oldest != null && oldest != reactFrom) {
            reactFrom = oldest
            reactJob?.cancel()
            reactTree = LinkedHashMap()
            reactJob = scope.launch {
                listen("reactions", "orderBy=${q("\$key")}&startAt=${q(oldest)}") { e, p, d -> applyEvent(reactTree, e, p, d); reactions.value = LinkedHashMap(reactTree) }
            }
        }
    }

    private fun applyEvent(tree: MutableMap<String, Any?>, e: String, p: String, d: Any?) = ChatLogic.applyEvent(tree, e, p, d)

    /** "Older": the 100 before the oldest on screen. */
    suspend fun loadOlder(): String? {
        val oldest = msgs.value.firstOrNull()?.id ?: return null
        return try {
            val r = db("GET", "msgs", query = "orderBy=${q("\$key")}&endAt=${q(oldest)}&limitToLast=${ChatLogic.PAGE + 1}") as? Map<*, *> ?: emptyMap<String, Any?>()
            withContext(Dispatchers.Main) {
                r.forEach { (k, v) -> if (k != oldest && v != null) olderTree[k.toString()] = v }
                if (r.size <= ChatLogic.PAGE) hasOlder.value = false
                rebuild()
            }
            null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't load older messages, check your connection" }
    }

    // ================================================================ roles

    suspend fun refreshRoles() {
        val me = uid.value ?: return
        try {
            val b = db("GET", "banned/$me")
            banned.value = b == true
            owners.value = ChatLogic.trueKeys(db("GET", "owners"))
            admins.value = ChatLogic.trueKeys(db("GET", "admins"))
            muted.value = ChatLogic.trueKeys(db("GET", "muted"))
        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
    }

    fun isOwner(u: String?) = u != null && u in owners.value
    fun isMod(u: String?) = u != null && u in admins.value && u !in owners.value
    fun isStaff(u: String?) = isOwner(u) || (u != null && u in admins.value)
    val amMuted: Boolean get() = uid.value?.let { it in muted.value } == true

    // ================================================================ auth

    private fun adopt(token: String, refresh: String?, u: String?, expiresIn: Any?) {
        idToken = token
        val secs = expiresIn?.toString()?.toLongOrNull() ?: 3600L
        expiry = System.currentTimeMillis() + (secs - 120) * 1000
        if (!refresh.isNullOrEmpty()) { refreshToken = refresh; prefs.edit().putString("refresh", refresh).apply() }
        if (!u.isNullOrEmpty() && u != uid.value) { uid.value = u; prefs.edit().putString("uid", u).apply() }
    }

    private suspend fun token(): String {
        tokenLock.lock()
        try { return tokenLocked() } finally { tokenLock.unlock() }
    }

    private suspend fun tokenLocked(): String {
        idToken?.let { if (System.currentTimeMillis() < expiry) return it }
        val r = refreshToken ?: throw ChatError("Signed out")
        val (code, body) = http("POST", "https://securetoken.googleapis.com/v1/token?key=${ChatConfig.apiKey}", ChatLogic.refreshBody(r),
            "application/x-www-form-urlencoded")
        if (code == 200) {
            val j = JSONObject(body)
            adopt(j.getString("id_token"), j.optString("refresh_token"), j.optString("user_id"), j.opt("expires_in"))
            return idToken!!
        }
        if (code in 400..403) { withContext(Dispatchers.Main) { signOutLocal() }; authError.value = "Signed out, sign in again"; throw ChatError("Signed out", code) }
        throw ChatError("Couldn't reach Chat, check your connection", code)
    }

    /** accounts:signInWithIdp with the provider's id token; null when signed in, else what went wrong in plain words. */
    private suspend fun signInWithIdp(provider: String, providerToken: String, rawNonce: String?): String? {
        return try {
            val (code, body) = http("POST", "https://identitytoolkit.googleapis.com/v1/accounts:signInWithIdp?key=${ChatConfig.apiKey}",
                ChatLogic.signInBody(provider, providerToken, rawNonce))
            if (code != 200) {
                Diag.log("CHAT sign-in refused: HTTP $code ${runCatching { JSONObject(body).getJSONObject("error").optString("message") }.getOrDefault("")}")
                return "Couldn't sign in, try again"
            }
            val j = JSONObject(body)
            val s = if (provider == "apple.com") "apple" else "google"
            withContext(Dispatchers.Main) {
                profileLoaded.value = false; myName.value = null; linked.value = null
                adopt(j.getString("idToken"), j.optString("refreshToken"), j.optString("localId"), j.opt("expiresIn"))
                src.value = s; prefs.edit().putString("src", s).remove("name").apply()
            }
            loadProfile()
            null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't sign in, check your connection" }
    }

    suspend fun loadProfile() {
        val me = uid.value ?: return
        try {
            val u = db("GET", "users/$me") as? Map<*, *>
            owners.value = ChatLogic.trueKeys(db("GET", "owners"))
            withContext(Dispatchers.Main) {
                val n = u?.get("name") as? String
                myName.value = n
                if (n != null) prefs.edit().putString("name", n).apply() else prefs.edit().remove("name").apply()
                profileLoaded.value = true
                reconcile()
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
    }

    /**
     * Google's id token through Credential Manager (authorized accounts first, then the Sign in with Google sheet),
     * with the raw nonce whose hash it carries. Used by sign-in and by linking.
     */
    private suspend fun googleIdToken(activity: Activity): Pair<String, String>? {
        val raw = ChatLogic.randomToken()
        val hashed = ChatLogic.sha256Hex(raw)
        val cm = CredentialManager.create(activity)
        val first = GetGoogleIdOption.Builder().setServerClientId(ChatConfig.googleWebClientId).setFilterByAuthorizedAccounts(true)
            .setAutoSelectEnabled(true).setNonce(hashed).build()
        val res = try {
            cm.getCredential(activity, GetCredentialRequest.Builder().addCredentialOption(first).build())
        } catch (_: NoCredentialException) {
            val any = GetSignInWithGoogleOption.Builder(ChatConfig.googleWebClientId).setNonce(hashed).build()
            cm.getCredential(activity, GetCredentialRequest.Builder().addCredentialOption(any).build())
        }
        val c = res.credential
        return if (c is CustomCredential && c.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
            GoogleIdTokenCredential.createFrom(c.data).idToken to raw else null
    }

    suspend fun signInGoogle(activity: Activity) {
        if (!ChatConfig.googleReady || signingIn.value) return
        signingIn.value = true; authError.value = ""
        try {
            val g = googleIdToken(activity)
            if (g != null) signInWithIdp("google.com", g.first, g.second)?.let { authError.value = it }
            else authError.value = "Couldn't sign in with Google"
        } catch (_: GetCredentialCancellationException) {
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            Diag.log("CHAT Google sign-in failed: ${e.javaClass.simpleName} ${e.message}")
            authError.value = "Couldn't sign in with Google"
        } finally { signingIn.value = false }
    }

    /**
     * Apple in a Custom Tab; its callback page comes back as mayhemchat://apple#... ([onAppleReturn]). With [link]
     * the token is linked to this account instead of signing in.
     */
    fun startApple(ctx: Context, link: Boolean = false) {
        if (!ChatConfig.appleReady) return
        val raw = ChatLogic.randomToken(); val state = ChatLogic.randomToken(16)
        prefs.edit().putString("apple_nonce", raw).putString("apple_state", state).putBoolean("apple_link", link).apply()
        if (!link) authError.value = ""
        val url = ChatLogic.appleAuthorizeUrl(ChatConfig.appleServicesId, ChatConfig.appleRedirect, raw, state)
        runCatching { CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(ctx, Uri.parse(url)) }
            .onFailure { authError.value = "No browser found for Apple sign-in" }
    }

    fun onAppleReturn(uri: Uri?) {
        if (!::prefs.isInitialized || uri == null) return
        val state = prefs.getString("apple_state", null); val raw = prefs.getString("apple_nonce", null)
        val link = prefs.getBoolean("apple_link", false)
        prefs.edit().remove("apple_state").remove("apple_nonce").remove("apple_link").apply()
        val r = ChatLogic.appleResult(uri.encodedFragment ?: uri.encodedQuery, state)
        if (link) {
            // a cancel says nothing; anything else that kept the token from us is a plain failed link
            r.onFailure { if (it.message != "Sign-in canceled") linkNote.value = ChatLogic.LINK_FAILED }
            r.onSuccess { t ->
                linking.value = true
                scope.launch { try { linkNote.value = linkWithIdp("apple.com", t, raw) } finally { linking.value = false } }
            }
            return
        }
        r.onFailure { authError.value = it.message ?: "Apple sign-in failed" }
        r.onSuccess { t ->
            signingIn.value = true
            scope.launch { try { signInWithIdp("apple.com", t, raw)?.let { authError.value = it } } finally { signingIn.value = false } }
        }
    }

    // ================================================================ linking Apple and Google

    /** Firebase provider ids on this account (apple.com, google.com), null until read since sign-in. */
    val linked = MutableStateFlow<List<String>?>(null)
    val linking = MutableStateFlow(false)
    /** A link result for the room's status line; the screen shows it and clears it. */
    val linkNote = MutableStateFlow("")

    /** accounts:lookup for the providers on this account. */
    suspend fun refreshLinked() {
        if (uid.value == null || ChatConfig.apiKey.isEmpty()) return
        try {
            val t = token()
            val (code, body) = http("POST", "https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=${ChatConfig.apiKey}", JSONObject().put("idToken", t).toString())
            if (code == 200) ChatLogic.linkedProviders(body).let { if (it.isNotEmpty()) linked.value = it }
            else Diag.log("CHAT accounts:lookup HTTP $code")
        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
    }

    /** Link Google to this account: the same Credential Manager flow as sign-in, then [linkWithIdp]. */
    suspend fun linkGoogle(activity: Activity) {
        if (!ChatConfig.googleReady) { linkNote.value = ChatConfig.SETTING_UP; return }
        if (linking.value || uid.value == null) return
        linking.value = true
        try {
            val g = googleIdToken(activity)
            linkNote.value = if (g != null) linkWithIdp("google.com", g.first, g.second) else ChatLogic.LINK_FAILED
        } catch (_: GetCredentialCancellationException) {
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            Diag.log("CHAT Google link failed: ${e.javaClass.simpleName} ${e.message}")
            linkNote.value = ChatLogic.LINK_FAILED
        } finally { linking.value = false }
    }

    /** Link Apple to this account: the same Custom Tab as sign-in; the result lands in [linkNote]. */
    fun linkApple(ctx: Context) {
        if (!ChatConfig.appleReady) { linkNote.value = ChatConfig.SETTING_UP; return }
        if (linking.value || uid.value == null) return
        startApple(ctx, link = true)
    }

    /**
     * accounts:signInWithIdp with this account's Firebase token, so [provider] joins the same uid. Only a reply for
     * this same uid is kept; anything else leaves the session as it was. Returns the status line.
     */
    private suspend fun linkWithIdp(provider: String, providerToken: String, rawNonce: String?): String {
        val me = uid.value ?: return ChatLogic.LINK_FAILED
        return try {
            val (code, body) = http("POST", "https://identitytoolkit.googleapis.com/v1/accounts:signInWithIdp?key=${ChatConfig.apiKey}",
                ChatLogic.linkBody(token(), provider, providerToken, rawNonce))
            when (val o = ChatLogic.linkOutcome(code, body, provider, me)) {
                is ChatLogic.LinkOutcome.Failed -> {
                    Diag.log("CHAT link refused: HTTP $code ${runCatching { JSONObject(body).let { j -> j.optJSONObject("error")?.optString("message") ?: j.optString("errorMessage") } }.getOrDefault("")}")
                    o.message
                }
                is ChatLogic.LinkOutcome.Linked -> {
                    withContext(Dispatchers.Main) {
                        if (uid.value == me) {
                            adopt(o.idToken, o.refreshToken, me, o.expiresIn)
                            linked.value = ((linked.value ?: emptyList()) + provider).distinct()
                        }
                    }
                    refreshLinked()
                    ChatLogic.linkedNote(provider)
                }
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { ChatLogic.LINK_FAILED }
    }

    private fun signOutLocal() {
        stopRoom()
        unreadJob?.cancel(); unreadJob = null
        idToken = null; refreshToken = null; expiry = 0
        prefs.edit().remove("refresh").remove("uid").remove("src").remove("name").apply()
        uid.value = null; src.value = null; myName.value = null; profileLoaded.value = false
        synchronized(namesLock) { nameTimes = emptyMap(); rawMsgs = emptyList() }
        synchronized(nameAsked) { nameAsked.clear() }
        userNames.value = emptyMap()
        msgs.value = emptyList(); unread.value = false; banned.value = false; linked.value = null
        reconcile()
    }

    fun signOut() {
        val me = uid.value
        if (me != null) scope.launch { runCatching { db("PATCH", "", mapOf("online/$me" to null, "typing/$me" to null)) } ; withContext(Dispatchers.Main) { signOutLocal() } }
        else signOutLocal()
    }

    /**
     * Required by Apple: every message of mine marked deleted, my name freed, the account removed, signed out. With no
     * chat name yet (the sign-in screen's Delete account) there is nothing in the database, so only accounts:delete runs.
     */
    suspend fun deleteAccount(): String? {
        val me = uid.value ?: return null
        return try {
            val cleanup = ChatLogic.accountCleanup(me, myName.value)
            if (cleanup != null) {
                val mine = db("GET", "msgs", query = "orderBy=${q("uid")}&equalTo=${q(me)}") as? Map<*, *> ?: emptyMap<String, Any?>()
                mine.entries.filter { (it.value as? Map<*, *>)?.get("deleted") != true }.map { it.key.toString() }.chunked(80).forEach { ids ->
                    val patch = LinkedHashMap<String, Any?>()
                    for (id in ids) { patch["msgs/$id/deleted"] = true; patch["msgs/$id/deletedAt"] = ChatLogic.SERVER_TS; patch["msgs/$id/deletedBy"] = me }
                    db("PATCH", "", patch)
                }
                db("PATCH", "", cleanup)
            }
            val t = token()
            val (code, _) = http("POST", "https://identitytoolkit.googleapis.com/v1/accounts:delete?key=${ChatConfig.apiKey}", JSONObject().put("idToken", t).toString())
            if (code != 200) {
                Diag.log("CHAT accounts:delete HTTP $code")
                // nameless: the account is all there is, so a refused delete stays signed in and says so
                if (cleanup == null) return "Couldn't delete your account, check your connection"
            }
            withContext(Dispatchers.Main) { signOutLocal() }
            null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't delete your account, check your connection" }
    }

    // ================================================================ names

    /** True when someone else holds the name, false when it's free or mine, null when it can't be checked. */
    suspend fun nameTaken(name: String): Boolean? = try {
        val v = db("GET", "handles/${ChatLogic.handleKey(name)}")
        v != null && v != uid.value
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    suspend fun claimName(name: String): String? {
        val me = uid.value ?: return "Sign in first"
        val s = src.value ?: return "Sign in first"
        if (ChatLogic.checkName(name, isOwner(me)) == ChatLogic.NameCheck.RESERVED) return "That name is reserved"
        return try {
            db("PATCH", "", ChatLogic.claimPatch(me, name, s, myName.value))
            withContext(Dispatchers.Main) {
                myName.value = name; profileLoaded.value = true
                prefs.edit().putString("name", name).apply()
                applyNames { ChatLogic.noteName(it, me, name, maxOf(System.currentTimeMillis(), (it[me]?.ts ?: 0L) + 1)) }
                reconcile()
            }
            null
        } catch (e: CancellationException) { throw e } catch (e: ChatError) {
            if (e.code == 401 || e.code == 403) "That name is taken" else "Couldn't save that name, check your connection"
        } catch (_: Exception) { "Couldn't save that name, check your connection" }
    }

    // ================================================================ writes

    private fun gate(): String? {
        val now = System.currentTimeMillis()
        if (now - lastSend < ChatLogic.SEND_GAP_MS) return "Slow down a second"
        lastSend = now
        return null
    }

    suspend fun send(text: String, replyTo: String?): String? {
        val t = text.trim().take(ChatLogic.MAX_TEXT)
        if (t.isEmpty()) return null
        if (amMuted) return "You are muted"
        gate()?.let { return it }
        val me = uid.value ?: return "Sign in first"
        val n = myName.value ?: return "Pick a chat name first"
        return try {
            val m = LinkedHashMap<String, Any?>(); m["uid"] = me; m["name"] = n; m["ts"] = ChatLogic.SERVER_TS; m["text"] = t
            if (replyTo != null) m["re"] = replyTo
            db("POST", "msgs", m)
            clearTyping()
            null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't send, check your connection" }
    }

    private fun today(): Int = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()).toInt()

    fun photosLeftToday(): Boolean = ChatLogic.photoAllowed(today(), prefs.getInt("photo_day", 0), prefs.getInt("photo_count", 0))

    /** The image first (images/<id>), then the message that points at it. */
    suspend fun sendPhoto(jpeg: ByteArray, w: Int, h: Int, caption: String, replyTo: String?): String? {
        if (amMuted) return "You are muted"
        if (!photosLeftToday()) return "That's 20 photos today, try again tomorrow"
        gate()?.let { return it }
        val me = uid.value ?: return "Sign in first"
        val n = myName.value ?: return "Pick a chat name first"
        val id = ChatLogic.pushId()
        return try {
            val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
            db("PUT", "images/$id", mapOf("uid" to me, "data" to b64, "w" to w, "h" to h, "ts" to ChatLogic.SERVER_TS))
            savePhoto(id, jpeg)
            val m = LinkedHashMap<String, Any?>(); m["uid"] = me; m["name"] = n; m["ts"] = ChatLogic.SERVER_TS; m["img"] = true; m["w"] = w; m["h"] = h
            caption.trim().take(ChatLogic.MAX_TEXT).takeIf { it.isNotEmpty() }?.let { m["text"] = it }
            if (replyTo != null) m["re"] = replyTo
            db("PUT", "msgs/$id", m)
            val d = today()
            val c = if (prefs.getInt("photo_day", 0) == d) prefs.getInt("photo_count", 0) else 0
            prefs.edit().putInt("photo_day", d).putInt("photo_count", c + 1).apply()
            null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't send the photo, check your connection" }
    }

    suspend fun edit(m: ChatLogic.Msg, newText: String): String? {
        val t = newText.trim().take(ChatLogic.MAX_TEXT)
        if (t.isEmpty()) return "A message can't be empty, delete it instead"
        if (t == m.text) return null
        if (amMuted) return "You are muted"
        return try {
            if (m.text.isNotEmpty()) db("POST", "history/${m.id}", mapOf("text" to m.text, "ts" to ChatLogic.SERVER_TS))
            db("PATCH", "msgs/${m.id}", mapOf("text" to t, "edited" to ChatLogic.SERVER_TS))
            null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't save the edit, check your connection" }
    }

    suspend fun delete(m: ChatLogic.Msg): String? {
        val me = uid.value ?: return "Sign in first"
        return try {
            db("PATCH", "msgs/${m.id}", mapOf("deleted" to true, "deletedAt" to ChatLogic.SERVER_TS, "deletedBy" to me)); null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't delete, check your connection" }
    }

    /** Adds my reaction, or takes it off when it's there. */
    suspend fun toggleReaction(m: ChatLogic.Msg, key: String): String? {
        val me = uid.value ?: return null
        if (!ChatLogic.isReactionKey(key)) return null
        val on = me !in (ChatLogic.reactionsOf(reactions.value, m.id)[key] ?: emptySet())
        if (on && amMuted) return "You are muted"
        // shown at once; the stream confirms it
        withContext(Dispatchers.Main) {
            ChatLogic.applyEvent(reactTree, "put", "/${m.id}/$key/$me", if (on) true else null)
            reactions.value = LinkedHashMap(reactTree)
        }
        return try { if (on) db("PUT", "reactions/${m.id}/$key/$me", true) else db("DELETE", "reactions/${m.id}/$key/$me"); null }
        catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't react, check your connection" }
    }

    // ---- reaction favorites and usage (local only, this device)

    /** Bumped on every favorites or usage change, so the strip and the picker recompose. */
    val reactPrefsVersion = MutableStateFlow(0)

    fun reactFavs(): List<String> = if (::prefs.isInitialized) ChatLogic.parseFavs(prefs.getString(ChatLogic.FAV_PREF, null)) else emptyList()

    fun reactUsage(): List<ChatLogic.Usage> = if (::prefs.isInitialized) ChatLogic.parseUsage(prefs.getString(ChatLogic.USAGE_PREF, null)) else emptyList()

    /** Stars or unstars [key]; true when it is now a favorite. */
    fun toggleReactFav(key: String): Boolean {
        val next = ChatLogic.toggleFav(reactFavs(), key)
        prefs.edit().putString(ChatLogic.FAV_PREF, ChatLogic.saveFavs(next)).apply()
        reactPrefsVersion.value++
        return key in next
    }

    /** You just ADDED reaction [key] (removes never count). */
    fun recordReactUse(key: String) {
        if (!::prefs.isInitialized) return
        prefs.edit().putString(ChatLogic.USAGE_PREF, ChatLogic.saveUsage(ChatLogic.bumpUsage(reactUsage(), key, System.currentTimeMillis()))).apply()
        reactPrefsVersion.value++
    }

    // ---- current chat names by uid: every author line, reply quote and WHO REACTED goes by these, not the name a
    // message was sent with. Filled by one read of users when the room opens, moved forward by newer messages, and
    // set at once for my own rename. Until it loads, a message shows the name stored with it.

    val userNames = MutableStateFlow<Map<String, String?>>(emptyMap())
    private val nameAsked = HashSet<String>()
    private val namesLock = Any()
    private var nameTimes: Map<String, ChatLogic.NameAt> = emptyMap()
    private var rawMsgs: List<ChatLogic.Msg> = emptyList()

    private fun applyNames(update: (Map<String, ChatLogic.NameAt>) -> Map<String, ChatLogic.NameAt>) {
        synchronized(namesLock) {
            val next = update(nameTimes)
            if (next === nameTimes) return
            nameTimes = next
            userNames.value = userNames.value + next.mapValues { it.value.name }
            msgs.value = ChatLogic.withCurrentNames(rawMsgs, next)
        }
    }

    private suspend fun loadUsers() {
        val u = try { ChatLogic.parseUsers(db("GET", "users")) } catch (e: CancellationException) { throw e } catch (_: Exception) { return }
        applyNames { ChatLogic.mergeNames(it, u) }
    }

    fun ensureNames(uids: Collection<String>) {
        val known = synchronized(namesLock) { nameTimes.keys }
        val want = synchronized(nameAsked) { uids.filter { it !in known && nameAsked.add(it) } }
        for (u in want) scope.launch {
            val n = try { db("GET", "users/$u/name") as? String } catch (e: CancellationException) { throw e } catch (_: Exception) {
                synchronized(nameAsked) { nameAsked.remove(u) }; return@launch
            }
            withContext(Dispatchers.Main) {
                userNames.value = userNames.value + (u to n)
                // time 0: any real sighting of this uid wins over a lone lookup
                if (n != null) applyNames { ChatLogic.noteName(it, u, n, 0L) }
            }
        }
    }

    suspend fun report(m: ChatLogic.Msg): String? {
        val me = uid.value ?: return null
        return try {
            db("POST", "reports", mapOf("msg" to m.id, "uid" to m.uid.take(128), "name" to m.name.take(24), "text" to m.text.take(ChatLogic.MAX_TEXT),
                "by" to me, "ts" to ChatLogic.SERVER_TS)); null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't report, check your connection" }
    }

    suspend fun pinMessage(m: ChatLogic.Msg): String? {
        val me = uid.value ?: return null
        val t = m.text.trim().take(ChatLogic.PIN_MAX)
        if (t.isEmpty()) return "Only a message with text can be pinned"
        return try {
            db("PUT", "pin", mapOf("text" to t, "by" to me, "name" to (myName.value ?: "").take(24), "ts" to ChatLogic.SERVER_TS)); null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't pin" }
    }

    suspend fun unpin(): String? = try { db("DELETE", "pin"); null } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't unpin" }

    suspend fun setFlag(node: String, who: String, on: Boolean): String? = try {
        if (on) db("PUT", "$node/$who", true) else db("DELETE", "$node/$who")
        refreshRoles(); null
    } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't change that, check your connection" }

    fun setBlocked(who: String, on: Boolean) {
        val s = if (on) blocked.value + who else blocked.value - who
        blocked.value = s
        prefs.edit().putStringSet("blocked", s).apply()
    }

    /** The composer changed: while it has text, typing/<me> at most every 3 s; emptied, it goes. */
    fun typingChanged(hasText: Boolean) {
        if (!hasText) { clearTyping(); return }
        val now = System.currentTimeMillis()
        val me = uid.value ?: return; val n = myName.value ?: return
        if (now - typingSentAt < ChatLogic.TYPING_EVERY_MS || amMuted) return
        typingSentAt = now; typingOn = true
        scope.launch { runCatching { db("PUT", "typing/$me", mapOf("name" to n, "ts" to ChatLogic.SERVER_TS)) } }
    }

    private fun clearTyping() {
        if (!typingOn) return
        typingOn = false; typingSentAt = 0L
        val me = uid.value ?: return
        scope.launch { runCatching { db("DELETE", "typing/$me") } }
    }

    // ================================================================ photos in

    private val photoMem = object : LruCache<String, ByteArray>(4 * 1024 * 1024) { override fun sizeOf(key: String, value: ByteArray) = value.size }
    private fun photoFile(id: String) = File(File(app.cacheDir, "mm_chat_img").apply { mkdirs() }, "$id.jpg")

    private fun savePhoto(id: String, b: ByteArray) {
        photoMem.put(id, b)
        runCatching { photoFile(id).writeBytes(b) }
    }

    /** A photo's JPEG: memory, then disk, then once from the database. */
    suspend fun photo(id: String): ByteArray? {
        photoMem.get(id)?.let { return it }
        val f = photoFile(id)
        if (f.exists()) runCatching { f.readBytes() }.getOrNull()?.let { photoMem.put(id, it); return it }
        return try {
            val s = db("GET", "images/$id/data") as? String ?: return null
            val b = Base64.decode(s, Base64.DEFAULT)
            savePhoto(id, b); b
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    // ================================================================ REST and SSE

    private fun q(v: String) = URLEncoder.encode("\"$v\"", "UTF-8")

    private fun dbUrl(path: String, query: String, token: String): String {
        val p = if (path.isEmpty()) ChatConfig.root else "${ChatConfig.root}/$path"
        return "${ChatConfig.dbUrl}/$p.json?${if (query.isEmpty()) "" else "$query&"}auth=$token"
    }

    private object NoBody

    /** One database call; the parsed JSON back as plain maps. Throws [ChatError] with the HTTP code on a refusal. */
    suspend fun db(method: String, path: String, body: Any? = NoBody, query: String = ""): Any? {
        if (ChatConfig.apiKey.isEmpty()) throw ChatError(ChatConfig.SETTING_UP)
        val t = token()
        val payload = if (body === NoBody) null else when (val j = ChatLogic.toJson(body)) {
            is String -> JSONObject.quote(j)
            else -> j.toString()
        }
        val (code, text) = http(method, dbUrl(path, query, t), payload)
        if (code == 401) idToken = null
        if (code !in 200..299) throw ChatError("HTTP $code", code)
        if (text.isBlank() || text == "null") return null
        return ChatLogic.plain(org.json.JSONTokener(text).nextValue())
    }

    private suspend fun http(method: String, url: String, body: String?, type: String = "application/json"): Pair<Int, String> = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            // HttpURLConnection has no PATCH: the database takes the override header
            if (method == "PATCH") { c.requestMethod = "POST"; c.setRequestProperty("X-HTTP-Method-Override", "PATCH") } else c.requestMethod = method
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", type)
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val text = runCatching { (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: "" }.getOrDefault("")
            code to text
        } finally { c.disconnect() }
    }

    /** A live stream on [path]; each put/patch goes to [onEvent] on the main thread. Reconnects with backoff until canceled. */
    private suspend fun listen(path: String, query: String, onEvent: (String, String, Any?) -> Unit) {
        var backoff = 1_000L
        while (currentCoroutineContext().isActive) {
            var conn: HttpURLConnection? = null
            val hook = currentCoroutineContext().job.invokeOnCompletion { runCatching { conn?.disconnect() } }
            try {
                val t = token()
                val c = URL(dbUrl(path, query, t)).openConnection() as HttpURLConnection
                conn = c
                c.setRequestProperty("Accept", "text/event-stream")
                c.connectTimeout = 15_000; c.readTimeout = 90_000
                val code = c.responseCode
                if (code == 401) {
                    idToken = null
                    if (path == "msgs") { refreshRoles(); if (banned.value) return }
                    throw ChatError("HTTP 401", code)
                }
                if (code != 200) throw ChatError("HTTP $code", code)
                if (status.value.isNotEmpty() && path == "msgs") status.value = ""
                backoff = 1_000L
                c.inputStream.bufferedReader().use { r ->
                    var ev = ""
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("event:")) { ev = line.substring(6).trim(); continue }
                        if (!line.startsWith("data:")) continue
                        val payload = line.substring(5).trim()
                        when (ev) {
                            "put", "patch" -> {
                                val j = JSONObject(payload)
                                val p = j.optString("path", "/")
                                val d = ChatLogic.plain(j.opt("data"))
                                withContext(Dispatchers.Main) { onEvent(ev, p, d) }
                            }
                            "auth_revoked" -> { idToken = null; break }
                            "cancel" -> throw ChatError("canceled")
                        }
                    }
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                if (path == "msgs" && e !is ChatError) status.value = "Chat isn't reachable, check your connection"
            } finally { hook.dispose(); runCatching { conn?.disconnect() } }
            delay(backoff)
            backoff = minOf(backoff * 2, 30_000L)
        }
    }

    /** For callers outside a coroutine. */
    fun go(block: suspend () -> Unit) { scope.launch { block() } }
}
