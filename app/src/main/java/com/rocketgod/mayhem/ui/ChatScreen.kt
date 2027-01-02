package com.rocketgod.mayhem.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rocketgod.mayhem.core.chat.Chat
import com.rocketgod.mayhem.core.chat.ChatConfig
import com.rocketgod.mayhem.core.chat.ChatImage
import com.rocketgod.mayhem.core.chat.ChatAvatars
import com.rocketgod.mayhem.core.chat.ChatLogic
import com.rocketgod.mayhem.core.chat.ChatLogic.Msg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Chat over the open app (which keeps running underneath): opened by CHAT in the top bar, closed by it or back. */
object ChatUi { var open by mutableStateOf(false) }

/** A speech bubble, for CHAT in the top bar. */
val ChatIcon: ImageVector by lazy {
    ImageVector.Builder("Chat", 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes("M20 2H4c-1.1 0-2 .9-2 2v18l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H5.17L4 17.17V4h16v12z"), fill = SolidColor(Color.Black))
        .build()
}

private fun Context.activity(): Activity? { var c: Context? = this; while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }; return null }

/** The keyboard resizes the window instead of sliding the whole window up (a slide plus the lift below doubled the gap). */
@Suppress("DEPRECATION")
private fun android.view.Window.resizeForKeyboard() {
    val m = attributes.softInputMode
    if (m and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST != WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setSoftInputMode((m and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
}

/**
 * Lifts the content just clear of the keyboard, measured on screen: only the part of the keyboard that actually
 * covers this view counts. Phones that shrink the window for the keyboard and still report its full height no
 * longer get the gap twice, and the app strip and the navigation bar under Chat are not counted again.
 */
@Composable
private fun Modifier.clearOfKeyboard(): Modifier {
    val density = LocalDensity.current
    val ctx = LocalContext.current
    val ime = WindowInsets.ime.getBottom(density)
    var bottomOnScreen by remember { mutableIntStateOf(-1) }
    val lift = if (ime <= 0 || bottomOnScreen < 0) 0 else {
        val screenBottom = if (android.os.Build.VERSION.SDK_INT >= 30)
            (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds.bottom
        else ctx.resources.displayMetrics.heightPixels
        (bottomOnScreen - (screenBottom - ime)).coerceAtLeast(0)
    }
    return onGloballyPositioned { c -> bottomOnScreen = (c.positionOnScreen().y + c.size.height).roundToInt() }
        .padding(bottom = with(density) { lift.toDp() })
}

@Suppress("DEPRECATION") // adjustResize: still what Android 8 to 10 need to hand the keyboard's inset to Compose
@Composable
fun ChatScreen() {
    val ctx = LocalContext.current
    // the keyboard resizes this screen (only while Chat is open), so the composer stays above it
    DisposableEffect(Unit) {
        val w = ctx.activity()?.window
        val before = w?.attributes?.softInputMode
        w?.resizeForKeyboard()
        val ours = w?.attributes?.softInputMode
        Chat.openRoom()
        // put back what was there, unless something else changed it since
        onDispose { Chat.closeRoom(); if (w != null && before != null && w.attributes.softInputMode == ours) w.setSoftInputMode(before) }
    }
    val uid by Chat.uid.collectAsState()
    val name by Chat.myName.collectAsState()
    val loadedProfile by Chat.profileLoaded.collectAsState()
    val banned by Chat.banned.collectAsState()
    // opaque, and nothing under it takes a touch
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(if (Palette.glass) Glass.paneSolid else Palette.paper).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }.clearOfKeyboard()) {
            when {
                uid != null && banned -> { ChatBar(null); Notice("You can't use Chat") }
                uid == null || name == null -> SignInScreen(signedIn = uid != null, loading = uid != null && !loadedProfile)
                else -> Room(uid!!, name!!)
            }
        }
        // hearts, siren and confetti after your add: drawn over everything, never takes a touch
        ChatFxLayer(Modifier.fillMaxSize())
    }
}

// ---------------------------------------------------------------- sign-in (first open)

@Composable
private fun SignInScreen(signedIn: Boolean, loading: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val err by Chat.authError.collectAsState()
    val busy by Chat.signingIn.collectAsState()
    val src by Chat.src.collectAsState()
    val owners by Chat.owners.collectAsState()
    val uid by Chat.uid.collectAsState()
    var pick by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saveErr by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    val check = rememberNameCheck(pick, signedIn, uid != null && uid in owners, null)
    val glass = Palette.glass
    Row(Modifier.fillMaxWidth().background(if (glass) Brush.verticalGradient(listOf(Color(160, 190, 255).copy(alpha = 0.06f), Color.Transparent)) else SolidColor(Palette.surface))
        .padding(start = if (glass) 16.dp else 14.dp, end = 4.dp, top = if (glass) 4.dp else 0.dp, bottom = if (glass) 4.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
        if (glass) Text("Chat", color = Glass.inkHi, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.weight(1f))
        else Text("CHAT", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 1.sp, modifier = Modifier.weight(1f))
        Box(Modifier.size(44.dp).clickable { ChatUi.open = false }, contentAlignment = Alignment.Center) { Text("✕", color = Glass.muted, fontSize = 18.sp) }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(if (glass) Glass.line else Palette.line))
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Layered Glass: the chat glyph in a lit accent orb, the headline in Space Grotesk
        if (glass) IconOrb(Palette.accent, 64.dp) { Icon(ChatIcon, null, tint = Color.White, modifier = Modifier.size(32.dp)) }
        else Box(Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(Palette.panel).border(1.dp, Palette.accent, RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center) { Icon(ChatIcon, null, tint = Palette.accent, modifier = Modifier.size(32.dp)) }
        Text("Talk with other Mayhem users", color = Glass.ink, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = if (glass) 28.sp else 24.sp, lineHeight = if (glass) 34.sp else 30.sp)
        Text("Sign in once to post. Only Chat needs an account, every other app works without one.", color = Glass.muted, fontFamily = Mono, fontSize = 14.sp, lineHeight = 21.sp)
        if (!signedIn) {
            val apple = ChatConfig.appleReady && !busy
            val google = ChatConfig.googleReady && !busy
            SignInButton("Sign in with Apple", light = true, enabled = apple) { Chat.startApple(ctx) }
            SignInButton("Sign in with Google", light = false, enabled = google) { ctx.activity()?.let { a -> scope.launch { Chat.signInGoogle(a) } } }
            if (!ChatConfig.appleReady || !ChatConfig.googleReady) Text(ChatConfig.SETTING_UP, color = Palette.muted, fontFamily = Mono, fontSize = 12.sp)
            if (busy) Text("Signing in…", color = Palette.muted, fontFamily = Mono, fontSize = 12.sp)
        } else {
            Text(if (loading) "Opening Chat…" else "Signed in with ${if (src == "apple") "Apple" else "Google"}", color = Palette.ok, fontFamily = Mono, fontSize = 13.sp)
        }
        if (err.isNotEmpty()) Text(err, color = Palette.danger, fontFamily = Mono, fontSize = 12.sp)
        Column(Modifier.fillMaxWidth().padding(top = 6.dp)
            .then(if (glass) Modifier.raised(RoundedCornerShape(18.dp)) else Modifier.clip(RoundedCornerShape(12.dp)).background(Palette.surface).border(1.dp, Palette.line, RoundedCornerShape(12.dp)))
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("THEN PICK YOUR CHAT NAME", color = Glass.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.sp)
            NameField(pick, enabled = !loading) { pick = it; saveErr = "" }
            if (check.first.isNotEmpty()) Text(check.first, color = check.second, fontFamily = Mono, fontSize = 12.sp)
            Text("Others only see this name. Your email and real name are never shown.", color = Glass.muted, fontFamily = Mono, fontSize = 12.sp, lineHeight = 17.sp)
            if (saveErr.isNotEmpty()) Text(saveErr, color = Palette.danger, fontFamily = Mono, fontSize = 12.sp)
            if (signedIn && !loading) {
                val ok = check.third && !saving
                val jshape = RoundedCornerShape(if (glass) 16.dp else 10.dp)
                Box(Modifier.fillMaxWidth().height(46.dp)
                    .pressable(enabled = ok, look = if (glass && ok) Modifier.lit(Palette.accent, jshape) else Modifier.clip(jshape).background(if (ok) Palette.accent else Palette.panel)) { saving = true; scope.launch { saveErr = Chat.claimName(pick.trim()) ?: ""; saving = false } },
                    contentAlignment = Alignment.Center) {
                    Text(if (saving) "SAVING…" else "JOIN CHAT", color = if (ok) (if (glass) Glass.litInk else inkOn(Palette.accent)) else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Text("Sign out", color = Palette.muted, fontFamily = Mono, fontSize = 12.sp, modifier = Modifier.clickable { Chat.signOut() }.padding(vertical = 4.dp))
                    Text("Delete account", color = Palette.danger, fontFamily = Mono, fontSize = 12.sp,
                        modifier = Modifier.clickable(enabled = !saving) { confirmDelete = true }.padding(vertical = 4.dp))
                }
            }
        }
    }
    if (confirmDelete) ConfirmDialog("Delete your chat account?", "Your messages are removed and your name is freed.", "Delete", { confirmDelete = false }) {
        confirmDelete = false; scope.launch { saveErr = Chat.deleteAccount() ?: "" }
    }
}

@Composable
private fun SignInButton(label: String, light: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val glass = Palette.glass
    val shape = RoundedCornerShape(if (glass) 16.dp else 12.dp)
    val bg = if (light) Palette.ink else Palette.panel
    val fg = if (light) Palette.paper else Palette.ink
    // Layered Glass: Apple a bright raised button, Google a raised card, both press and spring back
    val look = if (glass) (if (light) Modifier.shadow(6.dp, shape, ambientColor = Color.Black, spotColor = Color.Black).clip(shape)
            .background(Brush.verticalGradient(listOf(Color.White, Color(0xFFDFE5EF))), alpha = if (enabled) 1f else 0.35f)
        else Modifier.raised(shape).then(if (enabled) Modifier else Modifier.alpha(0.5f)))
        else Modifier.clip(shape).background(if (enabled) bg else bg.copy(alpha = 0.35f)).then(if (light) Modifier else Modifier.border(1.dp, Palette.line, shape))
    Box(Modifier.fillMaxWidth().height(52.dp).pressable(enabled = enabled, look = look) { onClick() },
        contentAlignment = Alignment.Center) {
        Text(label, color = if (enabled) fg else fg.copy(alpha = 0.5f), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 15.sp)
    }
}

@Composable
private fun NameField(value: String, enabled: Boolean = true, onChange: (String) -> Unit) {
    BasicTextField(value, { onChange(it.filter { c -> !c.isWhitespace() }.take(24)) }, enabled = enabled, singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(color = Palette.ink, fontFamily = Mono, fontSize = 15.sp),
        cursorBrush = SolidColor(Palette.accent), keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().height(if (Palette.glass) 48.dp else 44.dp).clip(RoundedCornerShape(if (Palette.glass) 12.dp else 10.dp)).background(if (Palette.glass) Glass.well else Palette.paper)
                .border(1.dp, if (value.isNotEmpty()) Palette.accent else if (Palette.glass) Glass.ctlLine else Palette.line, RoundedCornerShape(if (Palette.glass) 12.dp else 10.dp)).padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text("your_name", color = Palette.muted.copy(alpha = 0.6f), fontFamily = Mono, fontSize = 15.sp)
                inner()
            }
        })
}

/** The live name check: (line, its color, ok to save). Format and reserved words at once, taken after a pause. */
@Composable
private fun rememberNameCheck(name: String, signedIn: Boolean, owner: Boolean, current: String?): Triple<String, Color, Boolean> {
    val n = name.trim()
    val local = when {
        n.isEmpty() -> Triple("", Palette.muted, false)
        ChatLogic.checkName(n, owner) == ChatLogic.NameCheck.FORMAT -> Triple("3 to 24 letters, numbers, dash or underscore", Palette.muted, false)
        ChatLogic.checkName(n, owner) == ChatLogic.NameCheck.RESERVED -> Triple("That name is reserved", Palette.danger, false)
        current != null && n == current -> Triple("", Palette.muted, false)
        else -> null
    }
    val remote by produceState<Boolean?>(null, n, signedIn) {
        value = null
        if (local != null || !signedIn) return@produceState
        delay(400)
        value = Chat.nameTaken(n)
    }
    return local ?: when {
        !signedIn -> Triple("", Palette.muted, false)
        remote == null -> Triple("Checking…", Palette.muted, false)
        remote == true -> Triple("Taken", Palette.danger, false)
        else -> Triple("Available", Palette.ok, true)
    }
}

// ---------------------------------------------------------------- the room

@Composable
private fun ChatBar(me: String?, onlineCount: Int = 0, onMe: () -> Unit = {}, myUid: String? = null, owner: Boolean = false, mod: Boolean = false, onAvatar: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (Palette.glass) Text("Chat", color = Glass.inkHi, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = 20.sp)
        else Text("CHAT", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 1.sp)
        Spacer(Modifier.width(10.dp))
        if (me != null) Text("$onlineCount online", color = Palette.ok, fontFamily = Mono, fontSize = 12.sp)
        Spacer(Modifier.weight(1f))
        if (me != null) {
            Text("as", color = Palette.muted, fontFamily = Mono, fontSize = 12.sp)
            Spacer(Modifier.width(8.dp))
            if (myUid != null) {
                ChatAvatar(me, 30.dp, owner, mod, Modifier.clip(CircleShape).clickable { onAvatar() }, uid = myUid)
                Spacer(Modifier.width(8.dp))
            }
            Text(me, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.widthIn(max = 180.dp).clip(RoundedCornerShape(14.dp)).background(Palette.panel).border(1.dp, Palette.line, RoundedCornerShape(14.dp))
                    .clickable { onMe() }.padding(horizontal = 10.dp, vertical = 7.dp))
        } else Box(Modifier.size(44.dp).clickable { ChatUi.open = false }, contentAlignment = Alignment.Center) { Text("✕", color = Palette.muted, fontSize = 18.sp) }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
}

@Composable
private fun Notice(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, color = Palette.muted, fontFamily = Mono, fontSize = 14.sp)
    }
}

private sealed interface Confirm {
    data class Delete(val m: Msg) : Confirm
    data class Block(val m: Msg) : Confirm
    data class Report(val m: Msg) : Confirm
    data class Mute(val m: Msg) : Confirm
    data class Ban(val m: Msg) : Confirm
    data object Unpin : Confirm
    data object DeleteAccount : Confirm
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ColumnScope.Room(me: String, myName: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val all by Chat.msgs.collectAsState()
    val reacts by Chat.reactions.collectAsState()
    val typingTree by Chat.typing.collectAsState()
    val onlineTree by Chat.online.collectAsState()
    val pin by Chat.pin.collectAsState()
    val currentNames by Chat.userNames.collectAsState()
    val owners by Chat.owners.collectAsState()
    val admins by Chat.admins.collectAsState()
    val mutedSet by Chat.muted.collectAsState()
    val blocked by Chat.blocked.collectAsState()
    val streamStatus by Chat.status.collectAsState()
    val loaded by Chat.loaded.collectAsState()
    val hasOlder by Chat.hasOlder.collectAsState()
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(1_000); value = System.currentTimeMillis() } }

    var draft by remember { mutableStateOf("") }
    var replyTo by remember { mutableStateOf<Msg?>(null) }
    var editing by remember { mutableStateOf<Msg?>(null) }
    var sheetFor by remember { mutableStateOf<Msg?>(null) }
    var pickEmojiFor by remember { mutableStateOf<Msg?>(null) }
    var whoFor by remember { mutableStateOf<Msg?>(null) }
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    var meSheet by remember { mutableStateOf(false) }
    var avatarSheet by remember { mutableStateOf(false) }
    var avatarEmoji by remember { mutableStateOf(false) }
    val avatars by ChatAvatars.state.collectAsState()
    var renaming by remember { mutableStateOf(false) }
    var pinSheet by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<ImageBitmap?>(null) }
    var note by remember { mutableStateOf("") }
    var noteSeq by remember { mutableStateOf(0) }
    var olderBusy by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    fun say(s: String?) { if (!s.isNullOrEmpty()) { note = s; noteSeq++ } }
    // long lines (the link errors) stay up long enough to read
    LaunchedEffect(noteSeq) { if (note.isNotEmpty()) { delay(if (note.length > 60) 9_000 else 4_000); note = "" } }
    val linkNote by Chat.linkNote.collectAsState()
    LaunchedEffect(linkNote) { if (linkNote.isNotEmpty()) { say(linkNote); Chat.linkNote.value = "" } }
    val linked by Chat.linked.collectAsState()
    val linking by Chat.linking.collectAsState()
    val src by Chat.src.collectAsState()

    val amOwner = me in owners
    val amStaff = amOwner || me in admins
    val amMuted = me in mutedSet
    val visible = remember(all, blocked) { all.filter { it.uid !in blocked } }
    val byId = remember(all) { all.associateBy { it.id } }
    val shown = remember(visible) { visible.asReversed() }
    val onlineCount = remember(onlineTree, now) { ChatLogic.freshNames(onlineTree, now, ChatLogic.ONLINE_FRESH_MS, blocked).size.coerceAtLeast(1) }
    val typingLine = remember(typingTree, now, blocked) { ChatLogic.typingLine(ChatLogic.freshNames(typingTree, now, ChatLogic.TYPING_FRESH_MS, blocked + me)) }

    LaunchedEffect(Unit) { EmojiStore.ensure(ctx) }
    LaunchedEffect(Unit) { ReactSprites.ensure(ctx) }
    val table by EmojiStore.table.collectAsState()
    // grouping and day dividers, worked out oldest first (the list draws newest first)
    val hour = now / 3_600_000L
    val rowInfo = remember(visible, hour) {
        val out = HashMap<String, Pair<Boolean, String?>>(visible.size * 2)
        var prev: Msg? = null
        val t = System.currentTimeMillis()
        for (m in visible) {
            val day = if (ChatLogic.newDay(prev?.ts, m.ts) && m.ts > 0) ChatLogic.dayLabel(m.ts, t) else null
            out[m.id] = (!ChatLogic.groupsWith(prev, m)) to day
            prev = m
        }
        out
    }

    val list = rememberLazyListState()
    val atBottom by remember { derivedStateOf { list.firstVisibleItemIndex <= 1 } }
    // more than about a screen up from the newest
    val far by remember { derivedStateOf {
        val info = list.layoutInfo
        val seen = info.visibleItemsInfo
        if (list.firstVisibleItemIndex == 0 || seen.isEmpty()) false
        else list.firstVisibleItemIndex * (seen.sumOf { it.size }.toFloat() / seen.size) + list.firstVisibleItemScrollOffset > info.viewportSize.height
    } }
    var unseen by remember { mutableStateOf(0) }
    val newest = visible.lastOrNull()
    LaunchedEffect(newest?.id) {
        if (newest == null) return@LaunchedEffect
        if (atBottom || newest.uid == me) runCatching { list.animateScrollToItem(0) } else unseen++
    }
    LaunchedEffect(atBottom) { if (atBottom) unseen = 0 }

    /** Toggles my [key] on [m]; an add counts toward Frequently used and plays its effect. */
    fun react(m: Msg, key: String) {
        val adding = me !in (ChatLogic.reactionsOf(reacts, m.id)[key] ?: emptySet())
        if (adding && !amMuted) {
            Chat.recordReactUse(key)
            ChatFx.play(key, reactEmoji(key, table) ?: "")
        }
        scope.launch { say(Chat.toggleReaction(m, key)) }
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (!Chat.photosLeftToday()) { say("That's 20 photos today, try again tomorrow"); return@rememberLauncherForActivityResult }
        val re = replyTo?.id
        scope.launch {
            sending = true
            val p = withContext(Dispatchers.Default) { ChatImage.prepare(ctx, uri) }
            if (p == null) say("Couldn't read that photo") else { say(Chat.sendPhoto(p.first, p.second, p.third, "", re)); replyTo = null }
            sending = false
        }
    }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { say(ChatAvatars.setPhoto(ctx, uri)) }
    }

    fun jumpTo(id: String) {
        val i = shown.indexOfFirst { it.id == id }
        if (i < 0) say("That message is further back") else scope.launch { runCatching { list.animateScrollToItem(i) } }
    }

    fun doSend() {
        val text = draft.trim()
        if (text.isEmpty()) return
        val ed = editing
        scope.launch {
            val err = if (ed != null) Chat.edit(ed, text) else Chat.send(text, replyTo?.id)
            if (err == null) { draft = ""; editing = null; replyTo = null; Chat.typingChanged(false) } else say(err)
        }
    }

    ChatBar(myName, onlineCount, onMe = { meSheet = true }, myUid = me, owner = amOwner, mod = !amOwner && me in admins, onAvatar = { avatarSheet = true })
    val line = note.ifEmpty { streamStatus }
    if (line.isNotEmpty()) Text(line, color = Palette.danger, fontFamily = Mono, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp))
    pin?.let { p -> PinCard(p.copy(name = currentNames[p.by] ?: p.name), onLong = { if (amOwner) pinSheet = true }) }

    Box(Modifier.weight(1f).fillMaxWidth()) {
        if (!loaded) Notice("Loading…")
        else if (visible.isEmpty()) Notice("No messages yet, say hi")
        val sheen = rememberChatSheen()   // one sweep phase for every name in the list
        LazyColumn(state = list, reverseLayout = true, modifier = Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
            items(shown, key = { it.id }) { m ->
                val (head, day) = rowInfo[m.id] ?: (true to null)
                MessageRow(m, byId[m.re ?: ""], me, myName, owners, admins, ChatLogic.reactionsOf(reacts, m.id), head, day, table, sheen,
                    selected = sheetFor?.id == m.id || pickEmojiFor?.id == m.id || whoFor?.id == m.id,
                    canReact = !amMuted,
                    onLong = { if (!m.deleted) sheetFor = m },
                    onQuote = { m.re?.let { jumpTo(it) } },
                    onReact = { k -> react(m, k) },
                    onWho = { whoFor = m },
                    onAdd = { pickEmojiFor = m },
                    onPhoto = { viewer = it })
            }
            if (loaded && hasOlder && visible.isNotEmpty()) item(key = "older") {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(if (olderBusy) "Loading…" else "Older", color = Palette.accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 12.sp,
                        modifier = Modifier.clip(RoundedCornerShape(12.dp)).border(1.dp, Palette.line, RoundedCornerShape(12.dp))
                            .clickable(enabled = !olderBusy) { olderBusy = true; scope.launch { say(Chat.loadOlder()); olderBusy = false } }
                            .padding(horizontal = 14.dp, vertical = 6.dp))
                }
            }
        }
        if (!atBottom && (far || unseen > 0)) JumpButton(unseen, Modifier.align(Alignment.BottomEnd).padding(end = 10.dp, bottom = 10.dp)) {
            scope.launch { if (Motion.reduced) list.scrollToItem(0) else runCatching { list.animateScrollToItem(0) } }
        }
    }
    if (typingLine.isNotEmpty()) Text(typingLine, color = Palette.muted, fontFamily = Mono, fontStyle = FontStyle.Italic, fontSize = 12.sp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp))

    // ---- composer
    Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
    Column(Modifier.fillMaxWidth().background(Palette.surface).padding(horizontal = 14.dp, vertical = 10.dp)) {
        val ctxLine = editing?.let { "Editing message" } ?: replyTo?.let { "Replying to ${currentNames[it.uid] ?: it.name}" }
        if (ctxLine != null && !amMuted) Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(ctxLine, color = Palette.accent, fontFamily = Mono, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text("✕", color = Palette.muted, fontSize = 15.sp, modifier = Modifier.clickable { if (editing != null) draft = ""; editing = null; replyTo = null }.padding(horizontal = 8.dp))
        }
        if (amMuted) Text("You are muted", color = Palette.muted, fontFamily = Mono, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp))
        else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(Palette.panel).border(1.dp, Palette.line, RoundedCornerShape(12.dp))
                .clickable(enabled = !sending && editing == null) { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                contentAlignment = Alignment.Center) { Text(if (sending) "…" else "+", color = Palette.muted, fontSize = 22.sp) }
            BasicTextField(draft, { v -> draft = v.take(ChatLogic.MAX_TEXT); if (editing == null) Chat.typingChanged(draft.isNotBlank()) },
                // set again as the keyboard opens, in case anything changed it while Chat was open
                modifier = Modifier.weight(1f).onFocusChanged { if (it.isFocused) ctx.activity()?.window?.resizeForKeyboard() }, maxLines = 5,
                textStyle = androidx.compose.ui.text.TextStyle(color = Palette.ink, fontFamily = Human, fontSize = 16.sp),
                cursorBrush = SolidColor(Palette.accent), keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                decorationBox = { inner ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp)).background(Palette.paper)
                        .border(1.dp, Palette.line, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) Text("Message Mayhem chat", color = Palette.muted, fontFamily = Human, fontSize = 16.sp)
                        inner()
                    }
                })
            val canSend = draft.isNotBlank()
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(if (canSend) Palette.accent else Palette.panel).clickable(enabled = canSend) { doSend() },
                contentAlignment = Alignment.Center) {
                Text(if (editing != null) "✓" else "➤", color = if (canSend) inkOn(Palette.accent) else Palette.muted, fontSize = 18.sp)
            }
        }
    }

    // ---- the long-press sheet
    sheetFor?.let { m ->
        val mine = m.uid == me
        val close = { sheetFor = null }
        val msgReacts = ChatLogic.reactionsOf(reacts, m.id)
        val myKeys = msgReacts.filterValues { me in it }.keys
        val acts = buildList<Triple<String, Boolean, () -> Unit>> {
            add(Triple("Reply", false) { replyTo = m; editing = null; close() })
            if (m.text.isNotEmpty()) add(Triple("Copy", false) {
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("chat", m.text)); close()
            })
            if (mine) {
                if (m.text.isNotEmpty() && !amMuted) add(Triple("Edit", false) { editing = m; replyTo = null; draft = m.text; close() })
                add(Triple("Delete", true) { confirm = Confirm.Delete(m); close() })
            } else {
                add(Triple("Block ${m.name}", false) { confirm = Confirm.Block(m); close() })
                add(Triple("Report", true) { confirm = Confirm.Report(m); close() })
                val targetOwner = m.uid in owners
                if (amStaff && !targetOwner) {
                    add(Triple("Delete", true) { confirm = Confirm.Delete(m); close() })
                    if (avatars[m.uid] != null) add(Triple("Remove avatar", true) { scope.launch { say(ChatAvatars.clear(ctx, m.uid) ?: "Avatar removed") }; close() })
                    if (amOwner || m.uid !in admins) {
                        if (m.uid in mutedSet) add(Triple("Unmute ${m.name}", false) { scope.launch { say(Chat.setFlag("muted", m.uid, false) ?: "Unmuted ${m.name}") }; close() })
                        else add(Triple("Mute ${m.name}", true) { confirm = Confirm.Mute(m); close() })
                    }
                }
                if (amOwner && !targetOwner) {
                    add(Triple("Ban ${m.name}", true) { confirm = Confirm.Ban(m); close() })
                    if (m.uid in admins) add(Triple("Remove mod", false) { scope.launch { say(Chat.setFlag("admins", m.uid, false) ?: "${m.name} is no longer a mod") }; close() })
                    else add(Triple("Make mod", false) { scope.launch { say(Chat.setFlag("admins", m.uid, true) ?: "${m.name} is now a mod") }; close() })
                }
            }
            if (amOwner && m.text.isNotEmpty()) add(Triple("Pin", false) { scope.launch { say(Chat.pinMessage(m) ?: "Pinned") }; close() })
            if (msgReacts.isNotEmpty()) add(Triple("See who reacted", false) { whoFor = m; close() })
        }
        ActionSheet(onDismiss = close) {
            Column {
                Text(m.name, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(ChatLogic.snippet(m, 80), color = Palette.muted, fontFamily = Mono, fontSize = 12.sp)
            }
            if (!amMuted) {
                Text("REACT", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.sp, modifier = Modifier.padding(top = 4.dp))
                ReactQuickStrip(myKeys, onPick = { k -> close(); react(m, k) }, onMore = { close(); pickEmojiFor = m })
            }
            ActionList(acts)
        }
    }
    pickEmojiFor?.let { m ->
        val mine = ChatLogic.reactionsOf(reacts, m.id).filterValues { me in it }.keys
        EmojiPickerSheet(mine, onPick = { k -> react(m, k) }, onDismiss = { pickEmojiFor = null })
    }
    whoFor?.let { m -> WhoReactedSheet(ChatLogic.reactionsOf(reacts, m.id), me, table, onDismiss = { whoFor = null }) }

    if (pinSheet) ActionSheet(onDismiss = { pinSheet = false }) {
        ActionList(listOf(Triple("Unpin", true) { pinSheet = false; confirm = Confirm.Unpin }))
    }
    if (meSheet) ActionSheet(onDismiss = { meSheet = false }) {
        Text(myName, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        LaunchedEffect(Unit) { Chat.refreshLinked() }
        LinkedRow(linked, src, linking,
            onLink = { p -> meSheet = false; if (p == "apple.com") Chat.linkApple(ctx) else ctx.activity()?.let { a -> scope.launch { Chat.linkGoogle(a) } } })
        ActionList(listOf(
            Triple("Change avatar", false) { meSheet = false; avatarSheet = true },
            Triple("Change name", false) { meSheet = false; renaming = true },
            Triple("Sign out", false) { meSheet = false; Chat.signOut() },
            Triple("Delete account", true) { meSheet = false; confirm = Confirm.DeleteAccount },
        ))
    }
    if (avatarSheet) ActionSheet(onDismiss = { avatarSheet = false }) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { ChatAvatar(myName, 88.dp, amOwner, !amOwner && me in admins, uid = me) }
        ActionList(buildList {
            add(Triple("Choose photo", false) { avatarSheet = false; avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
            add(Triple("Pick emoji", false) { avatarSheet = false; avatarEmoji = true })
            if (avatars[me] != null) add(Triple("Remove avatar", true) { avatarSheet = false; scope.launch { say(ChatAvatars.clear(ctx, me) ?: "Avatar removed") } })
        })
    }
    if (avatarEmoji) EmojiPickerSheet(setOfNotNull(avatars[me]?.emoji), onPick = { k -> avatarEmoji = false; scope.launch { say(ChatAvatars.setEmoji(ctx, k)) } },
        onDismiss = { avatarEmoji = false })
    if (renaming) RenameDialog(myName, amOwner, onDismiss = { renaming = false }) { renaming = false; say("You are now $it") }
    viewer?.let { bmp ->
        Dialog(onDismissRequest = { viewer = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxSize().background(Color.Black).clickable { viewer = null }, contentAlignment = Alignment.Center) {
                Image(bmp, null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            }
        }
    }

    confirm?.let { c ->
        val dismiss = { confirm = null }
        when (c) {
            is Confirm.Delete -> ConfirmDialog("Delete this message?", "Everyone sees \"message deleted\" in its place.", "Delete", dismiss) {
                dismiss(); scope.launch { say(Chat.delete(c.m)) }; if (editing?.id == c.m.id) { editing = null; draft = "" }; if (replyTo?.id == c.m.id) replyTo = null
            }
            is Confirm.Block -> ConfirmDialog("Block ${c.m.name}?", "Their messages are hidden on this device.", "Block", dismiss) {
                dismiss(); Chat.setBlocked(c.m.uid, true); say("Blocked ${c.m.name}")
            }
            is Confirm.Report -> ConfirmDialog("Report this message?", "The moderators will take a look.", "Report", dismiss) {
                dismiss(); scope.launch { say(Chat.report(c.m) ?: "Reported, thanks") }
            }
            is Confirm.Mute -> ConfirmDialog("Mute ${c.m.name}?", "They can still read Chat but can't post or react.", "Mute", dismiss) {
                dismiss(); scope.launch { say(Chat.setFlag("muted", c.m.uid, true) ?: "Muted ${c.m.name}") }
            }
            is Confirm.Ban -> ConfirmDialog("Ban ${c.m.name}?", "They can't read or post in Chat.", "Ban", dismiss) {
                dismiss(); scope.launch { say(Chat.setFlag("banned", c.m.uid, true) ?: "Banned ${c.m.name}") }
            }
            Confirm.Unpin -> ConfirmDialog("Unpin this message?", "It leaves the top of Chat for everyone.", "Unpin", dismiss) {
                dismiss(); scope.launch { say(Chat.unpin()) }
            }
            Confirm.DeleteAccount -> ConfirmDialog("Delete your chat account?", "Your messages are removed and your name is freed.", "Delete", dismiss) {
                dismiss(); scope.launch { say(Chat.deleteAccount()) }
            }
        }
    }
}

@Composable
private fun PinCard(p: Chat.Pin, onLong: () -> Unit) {
    @OptIn(ExperimentalFoundationApi::class)
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 10.dp).clip(RoundedCornerShape(10.dp)).background(Palette.panel)
        .border(1.dp, Palette.accent2, RoundedCornerShape(10.dp)).combinedClickable(onClick = {}, onLongClick = onLong).padding(horizontal = 12.dp, vertical = 10.dp)) {
        Column {
            Text("PINNED · ${p.name.uppercase()}", color = Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.sp)
            Text(p.text, color = Palette.ink, fontFamily = Mono, fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageRow(
    m: Msg, replied: Msg?, me: String, myName: String, owners: Set<String>, admins: Set<String>, reacts: Map<String, Set<String>>,
    head: Boolean, day: String?, table: EmojiStore.Loaded?, sheen: androidx.compose.runtime.State<Float>, selected: Boolean, canReact: Boolean,
    onLong: () -> Unit, onQuote: () -> Unit, onReact: (String) -> Unit, onWho: () -> Unit, onAdd: () -> Unit, onPhoto: (ImageBitmap) -> Unit,
) {
    val owner = m.uid in owners
    val mod = !owner && m.uid in admins
    var pop by remember(m.id) { mutableStateOf(0) }
    // double-tap toggles my heart, with a big one popping over the message when it's an add
    val doubleTap: () -> Unit = {
        if (canReact && !m.deleted) {
            val adding = me !in (reacts[ChatLogic.HEART_KEY] ?: emptySet())
            onReact(ChatLogic.HEART_KEY)
            if (adding && !Motion.reduced) pop++
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = if (day != null) 10.dp else if (head) 16.dp else 4.dp)) {
        if (day != null) { DayDivider(day); Spacer(Modifier.height(if (head) 12.dp else 4.dp)) }
        // the reply quote sits above the author line, with a curved connector down to the avatar; tap jumps to it
        if (m.re != null) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable { onQuote() }.padding(bottom = 4.dp), verticalAlignment = Alignment.Top) {
                ReplyConnector(Modifier.padding(start = 17.dp, top = 8.dp))
                Spacer(Modifier.width(4.dp))
                if (replied != null) {
                    Text(replied.name, color = chatNameColor(replied.name), fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, softWrap = false)
                    Spacer(Modifier.width(5.dp))
                }
                Text(if (replied == null) "earlier message" else ChatLogic.snippet(replied, 60), color = Palette.muted, fontFamily = Human, fontSize = 13.sp,
                    maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Clip)
            }
        }
        // the message being acted on (its sheet or picker is open): a 2 dp accent outline, fading out over 350 ms
        val selA by androidx.compose.animation.core.animateFloatAsState(if (selected) 1f else 0f,
            androidx.compose.animation.core.tween(if (selected) 120 else 350), label = "selected")
        Box(Modifier.fillMaxWidth().drawWithContent {
            drawContent()
            if (selA > 0.01f) {
                val sw = 2.dp.toPx(); val pad = 6.dp.toPx()
                drawRoundRect(Palette.accent.copy(alpha = 0.55f * selA), topLeft = Offset(-pad + sw / 2, -pad / 2),
                    size = androidx.compose.ui.geometry.Size(size.width + 2 * pad - sw, size.height + pad),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
            }
        }) {
            Row(Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = onLong, onDoubleClick = doubleTap), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (head) ChatAvatar(m.name, 38.dp, owner, mod, uid = m.uid) else Spacer(Modifier.width(38.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (head) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChatGradientName(m.name, sheen, 16.sp, Modifier.weight(1f, fill = false), owner = owner)
                        if (owner || mod) RoleBadge(owner)
                        Text(ChatLogic.timeOnly(m.ts), color = Palette.muted, fontFamily = Human, fontSize = 12.sp, softWrap = false)
                    }
                    if (m.deleted) Text("message deleted", color = Palette.muted, fontFamily = Human, fontStyle = FontStyle.Italic, fontSize = 15.sp)
                    else {
                        if (m.img) ChatPhoto(m, onPhoto, onLong, doubleTap)
                        if (m.text.isNotEmpty()) {
                            val ranges = ChatLogic.mentionRanges(m.text, myName)
                            val body = buildAnnotatedString {
                                var at = 0
                                for (r in ranges) {
                                    append(m.text.substring(at, r.first))
                                    withStyle(SpanStyle(brush = Brush.linearGradient(chatNameHues(myName)), fontWeight = FontWeight.Bold)) { append(m.text.substring(r.first, r.last + 1)) }
                                    at = r.last + 1
                                }
                                append(m.text.substring(at))
                                if (m.edited > 0) withStyle(SpanStyle(color = Palette.muted, fontSize = 11.sp)) { append("  (edited)") }
                            }
                            Text(body, color = Palette.ink, fontFamily = Human, fontSize = 16.sp, lineHeight = 24.sp)
                        }
                        val sprites = ReactSprites.loaded
                        val chips = remember(reacts, me, sprites) {
                            reacts.map { (k, uids) -> ReactChip(k, uids.size, me in uids) }
                                .filter { if (ChatLogic.isSpriteKey(it.key)) ReactSprites.has(it.key) else ChatLogic.displayKey(it.key) != null }
                        }
                        ReactChipRow(chips, table, onToggle = { k -> if (canReact) onReact(k) }, onLong = { onWho() }, onAdd = { if (canReact) onAdd() })
                    }
                }
            }
            if (pop > 0) key(pop) { BigPop("❤️", Modifier.align(Alignment.Center)) }
        }
    }
}

private val bitmapCache = android.util.LruCache<String, ImageBitmap>(40)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatPhoto(m: Msg, onOpen: (ImageBitmap) -> Unit, onLong: () -> Unit, onDouble: () -> Unit) {
    val bmp by produceState(bitmapCache.get(m.id), m.id) {
        if (value != null) return@produceState
        val b = Chat.photo(m.id) ?: return@produceState
        value = withContext(Dispatchers.Default) { runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull() }?.also { bitmapCache.put(m.id, it) }
    }
    val ratio = if (m.w > 0 && m.h > 0) (m.w.toFloat() / m.h).coerceIn(0.4f, 2.5f) else 4f / 3f
    Box(Modifier.widthIn(max = 240.dp).fillMaxWidth().aspectRatio(ratio).clip(RoundedCornerShape(10.dp)).background(Palette.panel)
        .combinedClickable(onClick = { bmp?.let(onOpen) }, onLongClick = onLong, onDoubleClick = onDouble), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Text("photo", color = Palette.muted, fontFamily = Mono, fontSize = 11.sp)
    }
}

// ---------------------------------------------------------------- sheets and dialogs

/**
 * The profile sheet's LINKED row: the providers on this account and a Link button for each one not linked yet.
 * Until accounts:lookup answers it shows the provider this session signed in with and offers nothing.
 */
@Composable
private fun LinkedRow(linked: List<String>?, src: String?, busy: Boolean, onLink: (String) -> Unit) {
    val have = linked ?: listOfNotNull(when (src) { "apple" -> "apple.com"; "google" -> "google.com"; else -> null })
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text("LINKED", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.sp)
            Text(ChatLogic.linkedLine(have), color = Palette.ink, fontFamily = Mono, fontSize = 13.sp)
        }
        if (linked != null) for (p in ChatLogic.linkable(linked)) {
            Box(Modifier.clip(RoundedCornerShape(10.dp)).border(1.dp, Palette.line, RoundedCornerShape(10.dp))
                .clickable(enabled = !busy) { onLink(p) }.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text("Link ${ChatLogic.providerLabel(p)}", color = if (busy) Palette.muted else Palette.ink, fontFamily = Mono, fontSize = 13.sp)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActionSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Palette.surface,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Palette.line) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
}

@Composable
private fun ActionList(acts: List<Triple<String, Boolean, () -> Unit>>) {
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
        for ((label, danger, go) in acts) {
            Row(Modifier.fillMaxWidth().height(50.dp).clickable { go() }, verticalAlignment = Alignment.CenterVertically) {
                Text(label, color = if (danger) Palette.danger else Palette.ink, fontFamily = Mono, fontSize = 15.sp)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
        }
    }
}

@Composable
private fun ConfirmDialog(title: String, body: String, action: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onCancel, containerColor = Palette.surface,
        title = { Text(title, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = { Text(body, color = Palette.muted, fontFamily = Mono, fontSize = 13.sp) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(action, color = Palette.danger, fontFamily = Mono) } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel", color = Palette.accent, fontFamily = Mono) } })
}

@Composable
private fun RenameDialog(current: String, owner: Boolean, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var v by remember { mutableStateOf(current) }
    var err by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val check = rememberNameCheck(v, true, owner, current)
    AlertDialog(onDismissRequest = onDismiss, containerColor = Palette.surface,
        title = { Text("Change name", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NameField(v) { v = it; err = "" }
                if (check.first.isNotEmpty()) Text(check.first, color = check.second, fontFamily = Mono, fontSize = 12.sp)
                Text("Others only see this name. Your email and real name are never shown.", color = Palette.muted, fontFamily = Mono, fontSize = 12.sp)
                if (err.isNotEmpty()) Text(err, color = Palette.danger, fontFamily = Mono, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = { busy = true; scope.launch { val e = Chat.claimName(v.trim()); busy = false; if (e == null) onDone(v.trim()) else err = e } },
                enabled = check.third && !busy) { Text("Save", color = if (check.third) Palette.accent else Palette.muted, fontFamily = Mono) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Palette.muted, fontFamily = Mono) } })
}
