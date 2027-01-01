/**
 * Mayhem Chat screens: the sign-in screen, the room, the long-press sheet, the name sheet and the photo viewer.
 * Everything is built here when Chat opens; Google Identity Services and Sign in with Apple JS load only then.
 * Text from other people is always set with textContent, never as markup.
 */
import {
  ChatClient, ChatError, SERVER_TS, ONLINE_EVERY_MS, ONLINE_FRESH_MS, TYPING_EVERY_MS, TYPING_FRESH_MS, MAX_TEXT, PHOTOS_PER_DAY,
  actionsFor, applyMsgs, applySse, avatarHue, nameHues, checkName, claimPatch, dbQuery, fitPhoto, freshEntries, handleKey, isUnread,
  mentionParts, onlineCount, parseMsg, photoQuota, pushId, randomNonce, reactionChips, reactionKey, sha256hex, signInReady, typingLine,
  PROVIDER_NAME, accountCleanupPatch, linkButtons, linkedLabel, linkedText,
  MAYHEM_REACTS, FREQUENT_MAX, HEART_KEY, bumpUsage, dayLabel, fxFor, groupsWith, newDay, parseUsage, parseUsers, noteName, noteNames, mergeNames, withCurrentName,
  AVATAR_PX, avatarJpeg, avatarPhotoBody, avatarEmojiBody, centerSquare, parseAvatar, type Avatar, quickStrip, reactionEmoji, saveUsage,
  searchEmoji, toggleFav, isReactKey, isSpriteKey, parseSprites, searchSprites, RAIN_IMG,
  type Action, type EmojiEntry, type Fx, type SpriteEntry, type Msg, type NameMap, type Provider, type Roles,
} from './chat.js';
import { CHAT_CONFIG } from './chat-config.js';

const READ_KEY = 'mm.chat.read', BLOCK_KEY = 'mm.chat.blocked', PHOTO_KEY = 'mm.chat.photos';
const FAV_KEY = 'mm.chat.react.fav', USAGE_KEY = 'mm.chat.react.usage';
const GSI_SRC = 'https://accounts.google.com/gsi/client';
const APPLE_SRC = 'https://appleid.cdn-apple.com/appleauth/static/jsapi/appleid/1/en_US/appleid.auth.js';
const SEND_GAP_MS = 1200;

const store = (() => { try { return window.localStorage; } catch { return null; } })();
const get = (k: string) => { try { return store?.getItem(k) ?? null; } catch { return null; } };
const set = (k: string, v: string) => { try { store?.setItem(k, v); } catch { /* private mode */ } };

let client: ChatClient | null = null;
const cl = () => (client ??= new ChatClient(store));

// ---------------------------------------------------------------------------------------------------------------
// Small DOM helpers

function el<K extends keyof HTMLElementTagNameMap>(tag: K, cls = '', text?: string): HTMLElementTagNameMap[K] {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}
const svg = (d: string, extra = '') => `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"${extra}>${d}</svg>`;
const ICON = {
  chat: '<path d="M4 5h16v11H9l-5 4z"/><path d="M8 9h8M8 12h5"/>',
  close: '<path d="M6 6l12 12M18 6L6 18"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  send: '<path d="M4 12l16-8-6 16-2-6z"/>',
  pin: '<path d="M9 3h6l-1 6 4 4H6l4-4zM12 13v8"/>',
  more: '<circle cx="5" cy="12" r="1.2"/><circle cx="12" cy="12" r="1.2"/><circle cx="19" cy="12" r="1.2"/>',
  reply: '<path d="M10 8L4 13l6 5M4 13h11a5 5 0 0 1 5 5v1"/>',
  copy: '<rect x="8" y="8" width="12" height="12" rx="2"/><path d="M16 8V4H4v12h4"/>',
  edit: '<path d="M4 20h4L19 9l-4-4L4 16z"/>',
  trash: '<path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13"/>',
  block: '<circle cx="12" cy="12" r="9"/><path d="M6 6l12 12"/>',
  flag: '<path d="M5 21V4h11l-2 4 2 4H5"/>',
  mute: '<path d="M4 9v6h4l5 4V5L8 9z"/><path d="M17 9l4 6M21 9l-4 6"/>',
  ban: '<circle cx="12" cy="12" r="9"/><path d="M5.6 18.4L18.4 5.6"/>',
  mod: '<path d="M12 3l7 3v5c0 4.5-3 8.2-7 10-4-1.8-7-5.5-7-10V6z"/>',
  user: '<circle cx="12" cy="8" r="4"/><path d="M4 21c1.5-4 4.5-6 8-6s6.5 2 8 6"/>',
  out: '<path d="M10 4H5v16h5M14 8l4 4-4 4M18 12H9"/>',
};
const APPLE_LOGO = '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M16.4 12.6c0-2.4 2-3.6 2.1-3.7-1.2-1.7-3-1.9-3.6-1.9-1.5-.2-3 .9-3.8.9-.8 0-2-.9-3.3-.9-1.7 0-3.3 1-4.2 2.5-1.8 3.1-.5 7.7 1.3 10.2.9 1.2 1.9 2.6 3.2 2.6 1.3-.1 1.8-.8 3.3-.8 1.6 0 2 .8 3.3.8 1.4 0 2.3-1.3 3.1-2.5 1-1.4 1.4-2.8 1.4-2.9-.1 0-2.8-1-2.8-4.3zM13.9 5.3c.7-.9 1.2-2 1-3.2-1 .1-2.2.7-2.9 1.5-.6.7-1.2 1.9-1 3.1 1.1.1 2.2-.6 2.9-1.4z"/></svg>';
const GOOGLE_LOGO = '<svg viewBox="0 0 24 24" aria-hidden="true"><path fill="#4285f4" d="M21.6 12.2c0-.7-.1-1.4-.2-2H12v3.8h5.4a4.6 4.6 0 0 1-2 3v2.5h3.2c1.9-1.7 3-4.3 3-7.3z"/><path fill="#34a853" d="M12 22c2.7 0 5-.9 6.6-2.4l-3.2-2.5c-.9.6-2 1-3.4 1-2.6 0-4.8-1.8-5.6-4.1H3.1v2.6A10 10 0 0 0 12 22z"/><path fill="#fbbc05" d="M6.4 14c-.2-.6-.3-1.3-.3-2s.1-1.4.3-2V7.4H3.1a10 10 0 0 0 0 9.2z"/><path fill="#ea4335" d="M12 5.9c1.5 0 2.8.5 3.8 1.5l2.9-2.9A10 10 0 0 0 3.1 7.4L6.4 10c.8-2.4 3-4.1 5.6-4.1z"/></svg>';

function iconBtn(icon: string, cls: string, label: string): HTMLButtonElement {
  const b = el('button', cls); b.type = 'button'; b.setAttribute('aria-label', label); b.title = label; b.innerHTML = svg(icon); return b;
}

const scripts = new Map<string, Promise<void>>();
function loadScript(src: string): Promise<void> {
  let p = scripts.get(src);
  if (!p) {
    p = new Promise<void>((ok, bad) => {
      const s = document.createElement('script'); s.src = src; s.async = true;
      s.onload = () => ok(); s.onerror = () => { scripts.delete(src); bad(new ChatError('net', "Couldn't load the sign-in, check your connection")); };
      document.head.appendChild(s);
    });
    scripts.set(src, p);
  }
  return p;
}

// ---------------------------------------------------------------------------------------------------------------
// The header button's dot

function setDot(on: boolean): void {
  document.querySelectorAll<HTMLElement>('.cdot').forEach(d => { d.hidden = !on; });
}
function setOn(on: boolean): void {
  for (const id of ['chat-btn', 'nav-chat']) document.getElementById(id)?.classList.toggle('on', on);
}

let unreadStop: (() => void) | null = null;
let latestKey: string | null = null;
let visBound = false;
/** One cheap stream on the newest message while signed in, the app is in front and Chat is closed. */
export function watchUnread(): void {
  if (!visBound) { visBound = true; document.addEventListener('visibilitychange', () => watchUnread()); }
  const want = !!cl().auth && !document.hidden && !chatOpen();
  if (!want) { unreadStop?.(); unreadStop = null; if (!cl().auth) setDot(false); return; }
  if (unreadStop) return;
  let tree: Record<string, unknown> = {};
  unreadStop = cl().listen('msgs', dbQuery({ orderBy: '$key', limitToLast: 1 }), (ev, path, data) => {
    tree = applyMsgs(tree, ev, path, data);
    const keys = Object.keys(tree).sort();
    latestKey = keys[keys.length - 1] ?? latestKey;
    setDot(isUnread(latestKey, get(READ_KEY)));
  });
}
function markRead(key: string | null): void {
  if (!key) return;
  const was = get(READ_KEY);
  if (!was || key > was) set(READ_KEY, key);
  setDot(false);
}

// ---------------------------------------------------------------------------------------------------------------
// The overlay

let modal: HTMLElement | null = null;
let card: HTMLElement | null = null;
export const chatOpen = () => !!modal && !modal.hidden;

export function toggleChat(): void { if (chatOpen()) closeChat(); else openChat(); }

export function openChat(): void {
  if (!modal) build();
  modal!.hidden = false;
  setOn(true);
  unreadStop?.(); unreadStop = null;
  void route();
  card!.focus();
}

export function closeChat(): void {
  if (!modal || modal.hidden) return;
  leaveRoom();
  modal.hidden = true;
  setOn(false);
  watchUnread();
}

function build(): void {
  modal = el('div', 'setmodal chatmodal'); modal.id = 'chatmodal'; modal.hidden = true;
  card = el('div', 'setcard chatcard');
  card.setAttribute('role', 'dialog'); card.setAttribute('aria-modal', 'true'); card.setAttribute('aria-label', 'Chat'); card.tabIndex = -1;
  modal.appendChild(card);
  modal.addEventListener('click', (e) => { if (e.target === modal) closeChat(); });
  // keys typed in Chat stay in Chat: the app's shortcuts (tune, mute, connect) never see them
  modal.addEventListener('keydown', (e) => {
    e.stopPropagation();
    if (e.key === 'Escape') { if (!closeTopSheet()) closeChat(); }
  });
  document.body.appendChild(modal);
}

/** The screen to show: sign-in, banned, or the room. */
async function route(): Promise<void> {
  const c = cl();
  if (!c.auth) { showSignIn(); return; }
  if (!c.auth.name) { showSignIn(); void checkProfile(); return; }
  await enterRoom();
}

function head(title: string): { bar: HTMLElement; fill: HTMLElement } {
  const bar = el('div', 'chathead');
  bar.appendChild(el('b', '', title));
  const fill = el('span', 'ch-fill');
  bar.appendChild(fill);
  const x = iconBtn(ICON.close, 'ch-x', 'Close'); x.onclick = closeChat;
  bar.appendChild(x);
  return { bar, fill };
}

// ---------------------------------------------------------------------------------------------------------------
// Sign-in screen

let signStatus: HTMLElement | null = null;
let nameInput: HTMLInputElement | null = null;
let nameCheckEl: HTMLElement | null = null;
let joinBtn: HTMLButtonElement | null = null;
let iAmOwner = false;
let nameOk = false;

function showSignIn(note = ''): void {
  leaveRoom();
  card!.replaceChildren();
  card!.appendChild(head('CHAT').bar);
  const body = el('div', 'csign');
  const ico = el('div', 'csign-ico'); ico.innerHTML = svg(ICON.chat); body.appendChild(ico);
  body.appendChild(el('h1', '', 'Talk with other Mayhem users'));
  body.appendChild(el('p', '', 'Sign in once to post. Only Chat needs an account, every other app works without one.'));
  const c = cl();
  const ready = signInReady(CHAT_CONFIG);
  const btns = el('div', 'csign-btns');
  if (!c.auth) {
    const apple = el('button', 'cbtn cbtn-apple'); apple.type = 'button'; apple.innerHTML = APPLE_LOGO; apple.append('Sign in with Apple');
    const google = el('button', 'cbtn cbtn-google'); google.type = 'button'; google.innerHTML = GOOGLE_LOGO; google.append('Sign in with Google');
    apple.disabled = !ready.apple; google.disabled = !ready.google;
    apple.onclick = () => void signInApple(apple);
    google.onclick = () => void signInGoogle(google);
    const slot = el('div', 'gsi-slot'); slot.id = 'gsi-slot'; slot.hidden = true;
    btns.append(apple, google, slot);
    if (!ready.apple || !ready.google) btns.appendChild(el('div', 'csetup', 'Chat sign-in is being set up'));
    // the sign-in scripts load only now, and only for a flow that can work
    if (ready.google) void loadScript(GSI_SRC).catch(() => {});
    if (ready.apple) void loadScript(APPLE_SRC).catch(() => {});
  } else {
    const who = el('div', 'csigned', `Signed in with ${c.auth.src === 'apple' ? 'Apple' : 'Google'}`);
    const out = el('button', 'clink', 'Sign out'); out.type = 'button'; out.onclick = () => void signOut();
    // before a chat name is picked this is the only place to delete the account
    const del = el('button', 'clink clink-danger', 'Delete account'); del.type = 'button'; del.onclick = () => void deleteAccount();
    who.append(' · ', out, ' · ', del);
    btns.appendChild(who);
  }
  body.appendChild(btns);

  const box = el('div', 'cname-box');
  const lab = el('label', '', 'THEN PICK YOUR CHAT NAME'); lab.htmlFor = 'cname';
  nameInput = el('input'); nameInput.id = 'cname'; nameInput.maxLength = 24; nameInput.autocomplete = 'off'; nameInput.spellcheck = false;
  nameInput.setAttribute('autocapitalize', 'off');
  nameInput.value = get('mm.chat.wantname') ?? '';
  nameCheckEl = el('div', 'cname-check');
  joinBtn = el('button', 'cbtn cbtn-join', 'JOIN CHAT'); joinBtn.type = 'button'; joinBtn.hidden = !c.auth; joinBtn.disabled = true;
  joinBtn.onclick = () => void claimName(nameInput!.value.trim(), null);
  box.append(lab, nameInput, nameCheckEl, el('div', 'cname-note', 'Others only see this name. Your email and real name are never shown.'), joinBtn);
  nameInput.oninput = () => { set('mm.chat.wantname', nameInput!.value.trim()); liveCheck(nameInput!.value.trim(), nameCheckEl!, (ok) => { nameOk = ok; joinBtn!.disabled = !ok; }); };
  nameInput.onkeydown = (e) => { if (e.key === 'Enter' && nameOk && cl().auth) void claimName(nameInput!.value.trim(), null); };
  body.appendChild(box);
  signStatus = el('div', 'cstatus', note);
  body.appendChild(signStatus);
  card!.appendChild(body);
  if (nameInput.value) nameInput.oninput(new Event('input'));
}
const signSayMain = (t: string) => { if (signStatus) signStatus.textContent = t; };
const signSay = signSayMain;

let checkTimer = 0, checkSeq = 0;
/** Format first, then (signed in) whether someone else holds the name. */
function liveCheck(name: string, out: HTMLElement, done: (ok: boolean) => void, current: string | null = null): void {
  clearTimeout(checkTimer);
  const seq = ++checkSeq;
  out.className = 'cname-check';
  if (!name) { out.textContent = ''; done(false); return; }
  const f = checkName(name, iAmOwner);
  if (!f.ok) { out.textContent = f.why; out.classList.add('bad'); done(false); return; }
  if (current && current === name) { out.textContent = 'That is your name now'; done(false); return; }
  const c = cl();
  if (!c.auth) { out.textContent = ''; done(false); return; }
  out.textContent = 'Checking…';
  checkTimer = setTimeout(async () => {
    try {
      const holder = await c.call('GET', `handles/${handleKey(name)}`);
      if (seq !== checkSeq) return;
      const free = holder === null || holder === c.auth?.uid;
      out.textContent = free ? 'Available' : 'Taken';
      out.classList.add(free ? 'good' : 'bad');
      done(free);
    } catch (e) {
      if (seq !== checkSeq) return;
      out.textContent = e instanceof ChatError ? e.message : "Couldn't check that name";
      out.classList.add('bad'); done(false);
    }
  }, 350) as unknown as number;
}

/** The provider's id token, handed to sign-in or to linking. */
type TokenFn = (p: Provider, idToken: string, raw?: string) => Promise<void>;

async function signInGoogle(btn: HTMLButtonElement, onToken: TokenFn = finishSignIn, signSay: (t: string) => void = signSayMain, slotId = 'gsi-slot', fail = ''): Promise<void> {
  signSay('');
  btn.disabled = true;
  try {
    await loadScript(GSI_SRC);
    const g = (window as unknown as { google?: GoogleId }).google?.accounts?.id;
    if (!g) throw new ChatError('net', "Couldn't load the Google sign-in");
    g.initialize({
      client_id: CHAT_CONFIG.googleWebClientId, auto_select: false, use_fedcm_for_prompt: true, itp_support: true,
      callback: (r) => { if (r?.credential) { got = true; void onToken('google', r.credential); } },
    });
    let shown = false, got = false;
    const fallback = () => {
      // Google's own button when its one-tap prompt can't show (cooled down, or blocked by the browser)
      const slot = document.getElementById(slotId);
      if (!slot || shown) return;
      shown = true; slot.hidden = false; slot.replaceChildren();
      g.renderButton(slot, { theme: 'filled_black', size: 'large', text: 'continue_with', shape: 'rectangular', width: Math.min(360, slot.clientWidth || 300) });
      signSay('Use the Google button to continue');
    };
    g.prompt((n) => {
      try { if (n?.isNotDisplayed?.() || n?.isSkippedMoment?.()) fallback(); } catch { fallback(); }
    });
    setTimeout(() => { if (!got) fallback(); }, 4000);
  } catch (e) {
    signSay(fail || (e instanceof ChatError ? e.message : "Couldn't sign in, try again"));
  } finally { btn.disabled = !signInReady(CHAT_CONFIG).google; }
}

async function signInApple(btn: HTMLButtonElement, onToken: TokenFn = finishSignIn, signSay: (t: string) => void = signSayMain, fail = ''): Promise<void> {
  signSay('');
  btn.disabled = true;
  try {
    await loadScript(APPLE_SRC);
    const a = (window as unknown as { AppleID?: AppleIdApi }).AppleID;
    if (!a) throw new ChatError('net', "Couldn't load the Apple sign-in");
    const raw = randomNonce(), state = randomNonce().slice(0, 24);
    // no scopes: the chat never asks Apple for a name or an email
    a.auth.init({ clientId: CHAT_CONFIG.appleServicesId, redirectURI: CHAT_CONFIG.appleRedirect, state, nonce: await sha256hex(raw), usePopup: true });
    const r = await a.auth.signIn();
    const tok = r?.authorization?.id_token;
    if (!tok || r.authorization.state !== state) throw new ChatError('auth', "Couldn't sign in, try again");
    await onToken('apple', tok, raw);
  } catch (e) {
    const err = (e as { error?: string })?.error;
    if (err === 'popup_closed_by_user' || err === 'user_cancelled_authorize') signSay('');
    else signSay(fail || (e instanceof ChatError ? e.message : "Couldn't sign in, try again"));
  } finally { btn.disabled = !signInReady(CHAT_CONFIG).apple; }
}

async function finishSignIn(p: Provider, idToken: string, raw?: string): Promise<void> {
  signSay('Signing in…');
  try {
    await cl().signIn(p, idToken, raw);
    await checkProfile();
  } catch (e) { signSay(e instanceof ChatError ? e.message : "Couldn't sign in, try again"); }
}

/** After sign-in: an existing chat name goes straight to the room, otherwise the name step. */
async function checkProfile(): Promise<void> {
  const c = cl(); if (!c.auth) return;
  try {
    const [u, own] = await Promise.all([c.call('GET', `users/${c.auth.uid}`), c.call('GET', `owners/${c.auth.uid}`)]);
    iAmOwner = own === true;
    const name = (u as { name?: unknown } | null)?.name;
    if (typeof name === 'string') { c.setName(name); if (chatOpen()) await enterRoom(); return; }
    if (chatOpen()) { showSignIn(); signSay('Signed in, now pick your chat name'); }
  } catch (e) {
    if (chatOpen()) { showSignIn(); signSay(e instanceof ChatError ? e.message : "Couldn't reach Chat, check your connection"); }
  }
}

/** Claim (or change to) a name in one PATCH: handles/<new>, users/<uid>, and the old handle freed. */
async function claimName(name: string, old: string | null): Promise<boolean> {
  const c = cl(); if (!c.auth) return false;
  const f = checkName(name, iAmOwner);
  if (!f.ok) { say(f.why); signSay(f.why); return false; }
  try {
    const holder = await c.call('GET', `handles/${handleKey(name)}`);
    if (holder !== null && holder !== c.auth.uid) { say('Taken'); signSay('That name is taken, try another'); return false; }
    await c.call('PATCH', '', claimPatch(c.auth.uid, name, c.auth.src, old, holder === c.auth.uid));
    c.setName(name);
    if (room) {
      room.me.name = name;
      // my old messages take the new name at once
      const uid = c.auth.uid, prev = room.nameAt[uid]?.ts ?? 0;
      room.nameAt = noteName(room.nameAt, uid, name, Math.max(Date.now(), prev + 1));
    }
    if (!old) await enterRoom();
    return true;
  } catch (e) {
    const t = e instanceof ChatError && e.kind === 'denied' ? "Couldn't save that name, try another" : e instanceof ChatError ? e.message : "Couldn't save that name";
    say(t); signSay(t);
    return false;
  }
}

async function signOut(): Promise<void> {
  const c = cl();
  if (c.auth) {
    const uid = c.auth.uid;
    await c.call('PATCH', '', { [`online/${uid}`]: null, [`typing/${uid}`]: null }).catch(() => {});
  }
  leaveRoom();
  c.signOutLocal();
  setDot(false);
  iAmOwner = false;
  showSignIn('Signed out');
}

// ---------------------------------------------------------------------------------------------------------------
// The room

interface Room {
  me: { uid: string; name: string };
  stops: (() => void)[];
  timers: number[];
  msgs: Record<string, unknown>;
  extra: Map<string, Msg>;
  reacts: Record<string, unknown>;
  typing: Record<string, unknown>;
  online: Record<string, unknown>;
  pin: { text: string; name: string; by: string } | null;
  roles: Roles;
  noOlder: boolean;
  replyTo: Msg | null;
  editing: Msg | null;
  lastSend: number;
  lastTyping: number;
  typingSet: boolean;
  /** Per message: its wrapper (day divider + row) and the row itself. */
  els: Map<string, { el: HTMLElement; row: HTMLElement; sig: string }>;
  /** The reaction counts last drawn, msgId -> key -> count, to animate what changed. */
  counts: Map<string, Map<string, number>>;
  /** My own add that just happened, so its chip bursts and its effect plays. */
  myAdd: { id: string; key: string } | null;
  /** Messages that arrived while scrolled up, for the jump button's badge. */
  unseen: number;
  /** Newest message id at the last render. */
  newest: string | null;
  names: Map<string, string>;
  /** Everyone's current name by uid (users read when the room opens, moved forward by newer messages). */
  nameAt: NameMap;
  reactsLoaded: boolean;
  ui: {
    list: HTMLElement; msgs: HTMLElement; older: HTMLButtonElement; pin: HTMLElement; online: HTMLElement; meBtn: HTMLButtonElement;
    typing: HTMLElement; status: HTMLElement; mode: HTMLElement; input: HTMLInputElement; send: HTMLButtonElement; plus: HTMLButtonElement; file: HTMLInputElement;
    jump: HTMLButtonElement; fx: HTMLElement;
  };
  io: IntersectionObserver | null;
  first: boolean;
}
let room: Room | null = null;

const blocked = (): Set<string> => { try { return new Set(JSON.parse(get(BLOCK_KEY) ?? '[]') as string[]); } catch { return new Set(); } };
const say = (t: string) => { if (room) room.ui.status.textContent = t; };

function leaveRoom(): void {
  const r = room; if (!r) return;
  room = null;
  r.stops.forEach(s => s()); r.timers.forEach(t => clearInterval(t));
  r.io?.disconnect();
  const c = cl();
  if (c.auth) void c.call('PATCH', '', { [`online/${r.me.uid}`]: null, ...(r.typingSet ? { [`typing/${r.me.uid}`]: null } : {}) }).catch(() => {});
}

async function loadRoles(): Promise<Roles> {
  const c = cl();
  const keys = (v: unknown) => new Set(v && typeof v === 'object' ? Object.keys(v).filter(k => (v as Record<string, unknown>)[k] === true) : []);
  const [o, a, m, b] = await Promise.all(['owners', 'admins', 'muted', 'banned'].map(n => c.call('GET', n).catch(() => null)));
  return { owners: keys(o), admins: keys(a), muted: keys(m), banned: keys(b) };
}

async function enterRoom(): Promise<void> {
  const c = cl(); if (!c.auth || !c.auth.name) { showSignIn(); return; }
  leaveRoom();
  card!.replaceChildren();
  const loading = el('div', 'cstatus cwait', 'Opening Chat…');
  card!.append(head('CHAT').bar, loading);
  let roles: Roles;
  try {
    const banned = await c.call('GET', `banned/${c.auth.uid}`);
    if (banned === true) { showBanned(); return; }
    roles = await loadRoles();
  } catch (e) {
    if (e instanceof ChatError && e.kind === 'auth' && !cl().auth) { showSignIn('Sign in again to use Chat'); return; }
    loading.textContent = e instanceof ChatError ? e.message : "Couldn't reach Chat, check your connection";
    const again = el('button', 'tog', 'TRY AGAIN'); again.type = 'button'; again.onclick = () => void enterRoom();
    card!.appendChild(again);
    return;
  }
  if (!chatOpen()) return;
  iAmOwner = roles.owners.has(c.auth.uid);
  buildRoom(c.auth.uid, c.auth.name, roles);
}

function showBanned(): void {
  card!.replaceChildren();
  card!.append(head('CHAT').bar, el('div', 'cstatus cwait', "You can't use Chat"));
}

function buildRoom(uid: string, name: string, roles: Roles): void {
  card!.replaceChildren();
  const bar = el('div', 'chathead');
  bar.appendChild(el('b', '', 'CHAT'));
  const online = el('span', 'c-online', '');
  bar.appendChild(online);
  bar.appendChild(el('span', 'ch-fill'));
  bar.appendChild(el('span', 'c-as', 'as'));
  const meAv = el('button', 'c-av c-av-sm'); meAv.type = 'button'; meAv.title = 'Your avatar'; meAv.setAttribute('aria-label', 'Your avatar');
  bar.appendChild(meAv);
  const meBtn = el('button', 'c-me', name); meBtn.type = 'button'; meBtn.title = 'Your chat name';
  bar.appendChild(meBtn);
  const x = iconBtn(ICON.close, 'ch-x', 'Close'); x.onclick = closeChat;
  bar.appendChild(x);

  const pin = el('div', 'c-pin'); pin.hidden = true;
  const list = el('div', 'c-list');
  const older = el('button', 'tog c-older', 'OLDER'); older.type = 'button'; older.hidden = true;
  const msgs = el('div', 'c-msgs');
  list.append(older, msgs);
  const typing = el('div', 'c-typing');
  const status = el('div', 'c-status');
  const mode = el('div', 'c-mode'); mode.hidden = true;
  const compose = el('div', 'c-compose');
  const plus = iconBtn(ICON.plus, 'c-plus', 'Add photo');
  const input = el('input', 'c-input'); input.placeholder = 'Message Mayhem chat'; input.maxLength = MAX_TEXT; input.setAttribute('aria-label', 'Message'); input.enterKeyHint = 'send';
  const send = iconBtn(ICON.send, 'c-send', 'Send');
  const file = el('input'); file.type = 'file'; file.accept = 'image/*'; file.hidden = true;
  compose.append(plus, input, send, file);
  // jump to latest (shown when scrolled up) and the effects layer, both over the list
  const listWrap = el('div', 'c-listwrap');
  const jump = el('button', 'c-jump'); jump.type = 'button'; jump.setAttribute('aria-label', 'Jump to latest'); jump.title = 'Jump to latest';
  jump.innerHTML = svg('<path d="M12 5v14M6 13l6 6 6-6"/>'); jump.hidden = true;
  const fx = el('div', 'c-fx'); fx.setAttribute('aria-hidden', 'true');
  listWrap.append(list, jump, fx);
  card!.append(bar, pin, listWrap, typing, status, mode, compose);

  void loadSprites().catch(() => undefined);
  room = {
    me: { uid, name }, stops: [], timers: [], msgs: {}, extra: new Map(), reacts: {}, typing: {}, online: {}, pin: null, roles,
    noOlder: false, replyTo: null, editing: null, lastSend: 0, lastTyping: 0, typingSet: false, els: new Map(),
    counts: new Map(), myAdd: null, unseen: 0, newest: null, names: new Map(), nameAt: {}, reactsLoaded: false,
    ui: { list, msgs, older, pin, online, meBtn, typing, status, mode, input, send, plus, file, jump, fx }, io: null, first: true,
  };
  const r = room;
  jump.onclick = () => { list.scrollTo({ top: list.scrollHeight, behavior: calm() ? 'auto' : 'smooth' }); };
  r.io = 'IntersectionObserver' in window ? new IntersectionObserver((es) => {
    for (const e of es) if (e.isIntersecting) { r.io?.unobserve(e.target); void showPhoto(e.target as HTMLElement); }
  }, { root: list, rootMargin: '300px' }) : null;

  meBtn.onclick = () => meSheet();
  meAv.onclick = () => avatarSheet();
  paintMeAvatar(meAv, uid, name, roles);
  send.onclick = () => void submit();
  input.onkeydown = (e) => { if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); void submit(); } };
  input.oninput = () => typingTick();
  plus.onclick = () => file.click();
  file.onchange = () => { const f = file.files?.[0]; file.value = ''; if (f) void sendPhoto(f); };
  older.onclick = () => void loadOlder();
  list.addEventListener('scroll', () => { if (atBottom()) { markRead(newestKey()); r.unseen = 0; } renderJump(); }, { passive: true });
  pin.addEventListener('contextmenu', (e) => { if (r.roles.owners.has(r.me.uid)) { e.preventDefault(); pinSheet(); } });
  longPress(pin, () => { if (r.roles.owners.has(r.me.uid)) pinSheet(); });
  applyMuted();

  const c = cl();
  // everyone's current name in one read; until it lands a message shows the name stored with it
  void c.call('GET', 'users').then((v) => {
    if (room !== r) return;
    r.nameAt = mergeNames(r.nameAt, parseUsers(v));
    render(); renderPin();
  }).catch(() => { /* stored names stay */ });
  r.stops.push(c.listen('msgs', dbQuery({ orderBy: '$key', limitToLast: 100 }), (ev, p, d) => {
    if (room !== r) return;
    r.msgs = applyMsgs(r.msgs, ev, p, d);
    if (r.first && ev === 'put' && p === '/') {
      r.first = false;
      r.noOlder = Object.keys(r.msgs).length < 100;
      const keys = Object.keys(r.msgs).sort();
      // reactions for the loaded window, live
      // never a whole-node read: from the oldest loaded message on, or the newest 100 in an empty room
      r.stops.push(c.listen('reactions', keys.length ? dbQuery({ orderBy: '$key', startAt: keys[0] }) : dbQuery({ orderBy: '$key', limitToLast: 100 }), (e2, p2, d2) => {
        if (room !== r) return;
        // the first load draws the chips without animation
        const quiet = !r.reactsLoaded; r.reactsLoaded = true;
        r.reacts = applySse(r.reacts, e2, p2, d2); render(quiet);
      }));
    }
    render();
  }, (ok) => { if (room === r) { if (!ok) say("Chat isn't reachable right now, retrying"); else if (r.ui.status.textContent?.startsWith("Chat isn't")) say(''); } }));
  r.stops.push(c.listen('typing', '', (ev, p, d) => { if (room !== r) return; r.typing = applySse(r.typing, ev, p, d); renderTyping(); }));
  r.stops.push(c.listen('online', '', (ev, p, d) => { if (room !== r) return; r.online = applySse(r.online, ev, p, d); renderOnline(); }));
  let pinTree: Record<string, unknown> = {};
  r.stops.push(c.listen('pin', '', (ev, p, d) => {
    if (room !== r) return;
    pinTree = p === '/' && ev === 'put' ? (d && typeof d === 'object' ? { ...(d as Record<string, unknown>) } : {}) : applySse(pinTree, ev, p, d);
    r.pin = typeof pinTree.text === 'string'
      ? { text: pinTree.text, name: typeof pinTree.name === 'string' ? pinTree.name : '', by: typeof pinTree.by === 'string' ? pinTree.by : '' } : null;
    renderPin();
  }));
  const beat = async () => {
    if (room !== r) return;
    await c.call('PUT', `online/${uid}`, { name: r.me.name, ts: { ".sv": "timestamp" } }).catch(() => {});
    const roles2 = await loadRoles().catch(() => null);
    if (room !== r || !roles2) return;
    if (roles2.banned.has(uid)) { leaveRoom(); showBanned(); return; }
    r.roles = roles2; applyMuted(); render();
  };
  void c.call('PUT', `online/${uid}`, { name: r.me.name, ts: { ".sv": "timestamp" } }).catch(() => {});
  r.timers.push(setInterval(() => void beat(), ONLINE_EVERY_MS) as unknown as number);
  // freshness lines age out on their own
  r.timers.push(setInterval(() => { renderTyping(); renderOnline(); }, 2000) as unknown as number);
  input.focus();
}

function applyMuted(): void {
  const r = room; if (!r) return;
  const muted = r.roles.muted.has(r.me.uid);
  r.ui.input.disabled = muted; r.ui.send.disabled = muted; r.ui.plus.disabled = muted;
  r.ui.input.placeholder = muted ? 'You are muted' : 'Message Mayhem chat';
}

const atBottom = () => { const l = room?.ui.list; return !l || l.scrollHeight - l.scrollTop - l.clientHeight < 48; };
function newestKey(): string | null { const ks = Object.keys(room?.msgs ?? {}).sort(); return ks[ks.length - 1] ?? null; }

function allMsgs(): Msg[] {
  const r = room!; const out: Msg[] = [];
  for (const [id, v] of Object.entries(r.msgs)) { const m = parseMsg(id, v); if (m) out.push(m); }
  out.sort((a, b) => (a.id < b.id ? -1 : 1));
  // a rename shows up on the person's next message
  r.nameAt = noteNames(r.nameAt, out);
  return out.map(m => withCurrentName(m, r.nameAt));
}

function findMsg(id: string): Msg | null {
  const r = room; if (!r) return null;
  const m = parseMsg(id, r.msgs[id]) ?? r.extra.get(id) ?? null;
  return m && withCurrentName(m, r.nameAt);
}

/** Brings the message list up to date, keeping each unchanged message's element. */
function render(quiet = false): void {
  const r = room; if (!r) return;
  const stick = atBottom();
  const block = blocked();
  const ms = allMsgs().filter(m => !block.has(m.uid));
  r.ui.older.hidden = r.noOlder || ms.length === 0;
  const want = new Set(ms.map(m => m.id));
  for (const [id, x] of r.els) if (!want.has(id)) { x.el.remove(); r.els.delete(id); }
  const now = Date.now();
  let prev: HTMLElement | null = null, pm: Msg | null = null;
  const changed: { id: string; row: HTMLElement; was: Map<string, number> }[] = [];
  for (const m of ms) {
    const chips = m.deleted ? [] : reactionChips(r.reacts[m.id] as Record<string, Record<string, unknown>> | undefined, r.me.uid, spriteKnown);
    const quoted = m.re ? findMsg(m.re) : null;
    const day = m.ts && newDay(pm?.ts ?? null, m.ts) ? dayLabel(m.ts, now) : '';
    const grouped = !day && groupsWith(pm, m);
    const sig = JSON.stringify([m, chips, quoted && [quoted.name, quoted.text, quoted.img, quoted.deleted], r.roles.owners.has(m.uid), r.roles.admins.has(m.uid), r.me.name, day, grouped, !!sprites]);
    let x = r.els.get(m.id);
    if (!x || x.sig !== sig) {
      const row = msgEl(m, chips, quoted, grouped);
      const wrap = el('div', 'c-item');
      if (day) { const d = el('div', 'c-day'); d.appendChild(el('span', '', day)); wrap.appendChild(d); }
      wrap.appendChild(row);
      if (x) { x.el.replaceWith(wrap); changed.push({ id: m.id, row, was: r.counts.get(m.id) ?? new Map() }); }
      x = { el: wrap, row, sig }; r.els.set(m.id, x);
    }
    r.counts.set(m.id, new Map(chips.map(c => [c.key, c.count])));
    const shouldFollow: ChildNode | null = prev ? prev.nextSibling : r.ui.msgs.firstChild;
    if (shouldFollow !== x.el) r.ui.msgs.insertBefore(x.el, shouldFollow);
    prev = x.el; pm = m;
  }
  if (!ms.length && !r.first) { if (!r.ui.msgs.querySelector('.c-empty')) r.ui.msgs.appendChild(el('div', 'c-empty', 'No messages yet, say hello')); }
  else r.ui.msgs.querySelector('.c-empty')?.remove();
  // reaction counts that moved get their animation
  if (!quiet) for (const c of changed) animateChips(c.id, c.row, c.was);
  r.myAdd = null;
  const newest = ms.length ? ms[ms.length - 1] : null;
  if (newest && r.newest && newest.id > r.newest && !stick && newest.uid !== r.me.uid) r.unseen++;
  r.newest = newest?.id ?? r.newest;
  if (stick) {
    r.ui.list.scrollTop = r.ui.list.scrollHeight; r.unseen = 0; if (!document.hidden) markRead(newestKey());
  }
  renderJump();
}

/** The round jump-to-latest button: shown when you're more than a screen up, with a count of what arrived since. */
function renderJump(): void {
  const r = room; if (!r) return;
  const l = r.ui.list;
  const far = l.scrollHeight - l.scrollTop - l.clientHeight > l.clientHeight;
  r.ui.jump.hidden = !far && !r.unseen || atBottom();
  r.ui.jump.dataset.n = r.unseen ? (r.unseen > 99 ? '99+' : String(r.unseen)) : '';
}

// ---------------------------------------------------------------------------------------------------------------
// Reaction animation

const calm = () => { try { return matchMedia('(prefers-reduced-motion: reduce)').matches; } catch { return false; } };

/** Springs, rolls, bursts and effects for the chips of a message that was just redrawn. */
function animateChips(id: string, row: HTMLElement, was: Map<string, number>): void {
  const r = room; if (!r || calm()) return;
  const mine = r.myAdd && r.myAdd.id === id ? r.myAdd.key : null;
  row.querySelectorAll<HTMLElement>('.c-chip[data-k]').forEach((chip) => {
    const k = chip.dataset.k!, n = Number(chip.dataset.n), before = was.get(k) ?? 0;
    if (n === before) return;
    const num = chip.querySelector<HTMLElement>('.c-n');
    if (num && before) num.classList.add(n > before ? 'up' : 'down');
    if (k === mine && n > before) {
      chip.classList.add(before ? 'spring' : 'born');
      burst(chip, k);
      const f = fxFor(k);
      if (f) playFx(f, chip, chip.dataset.e ?? '');
    } else if (n > before) chip.classList.add(before ? 'pulse' : 'born');
  });
}

/** Six small copies of the emoji (or picture) fly up out of the chip and fade. */
function burst(from: HTMLElement, key: string): void {
  const r = room; if (!r || (!isSpriteKey(key) && !reactionEmoji(key))) return;
  const box = r.ui.fx.getBoundingClientRect(), b = from.getBoundingClientRect();
  for (let i = 0; i < 6; i++) {
    const s = glyph(key, 'c-bit');
    s.style.left = `${b.left - box.left + b.width / 2}px`; s.style.top = `${b.top - box.top + b.height / 2}px`;
    r.ui.fx.appendChild(s);
    const ang = (-90 + (i - 2.5) * 22 + (Math.random() * 14 - 7)) * Math.PI / 180, dist = 46 + Math.random() * 30;
    s.animate([
      { transform: 'translate(-50%, -50%) scale(.6)', opacity: 1 },
      { transform: `translate(calc(-50% + ${Math.cos(ang) * dist}px), calc(-50% + ${Math.sin(ang) * dist}px)) scale(1.05)`, opacity: 0 },
    ], { duration: 650, easing: 'cubic-bezier(.2,.7,.3,1)' }).onfinish = () => s.remove();
  }
}

/** How long the fire plays, in ms (Android and the iOS Fx seconds match it). */
const FIRE_MS = 2400;

/** ~2.4 s of fire along the bottom edge, drawn on one canvas that removes itself: an ignition flash, a flickering heat
 *  wash, two layers of procedural flame tongues (a darker, taller back row and a bright front row with a hot core) that
 *  surge, dance and sway, ~40 glowing embers shooting up with drift and curl, and ~10 🔥 rising through it. Over the
 *  last 0.6 s the flames sink back below the bottom edge and the wash fades while the embers drift out. The layout is
 *  seeded once, so every frame draws the same fire. */
function playFire(layer: HTMLElement, W: number, H: number): void {
  if (W < 2 || H < 2) return;
  const cv = el('canvas', 'c-fire'), dpr = Math.min(2, window.devicePixelRatio || 1);
  cv.width = Math.round(W * dpr); cv.height = Math.round(H * dpr);
  const ctx = cv.getContext('2d'); if (!ctx) return;
  layer.appendChild(cv);
  let seed = (Date.now() ^ 0x9e3779b9) >>> 0;
  const rnd = () => { seed = (seed + 0x6d2b79f5) >>> 0; let z = seed; z = Math.imul(z ^ (z >>> 15), z | 1); z ^= z + Math.imul(z ^ (z >>> 7), z | 61); return ((z ^ (z >>> 14)) >>> 0) / 4294967296; };
  const rf = (lo: number, hi: number) => lo + (hi - lo) * rnd();
  const span = (t: number, a: number, b: number) => Math.min(1, Math.max(0, (t - a) / (b - a)));
  type Tongue = { x: number; jitter: number; wide: number; peak: number; f1: number; p1: number; f2: number; p2: number; fs: number; ps: number; sway: number };
  const row = (n: number, off: number, pLo: number, pHi: number, wLo: number, wHi: number): Tongue[] => Array.from({ length: n }, (_, i) => ({
    x: (i + off) / n, jitter: rf(-0.15, 0.15), wide: rf(wLo, wHi), peak: rf(pLo, pHi), f1: rf(6, 10), p1: rf(0, 6.28),
    f2: rf(13, 21), p2: rf(0, 6.28), fs: rf(3, 6), ps: rf(0, 6.28), sway: rf(0.25, 0.5),
  }));
  const back = row(14, 0, 0.42, 0.52, 1.8, 2.2), front = row(14, 0.5, 0.35, 0.45, 1.5, 1.9);
  const mix = (a: number[], b: number[], k: number) => a.map((v, i) => Math.round(v + (b[i] - v) * k));
  const embers = Array.from({ length: 40 }, () => {
    const born = rf(0.06, 1.56);
    return { x: rf(0.02, 0.98), y: rf(0, 0.18), born, life: Math.min(rf(0.7, 1.2), 2.38 - born), rise: rf(0.3, 0.85),
      drift: rf(-0.1, 0.1), curl: rf(6, 18), curlF: rf(4, 9), phase: rf(0, 6.28), size: rf(2.2, 4.2),
      rgb: mix([255, 210, 58], [255, 106, 0], rnd()) };
  });
  const bits = Array.from({ length: 10 }, () => ({ x: rf(0.04, 0.88), delay: rf(0.1, 0.9), life: rf(1.1, 1.4), rise: rf(0.5, 0.75),
    size: 24 + Math.floor(rnd() * 21), phase: rf(0, 6.28), rate: rf(30, 45), sway: rf(6, 16) }));
  // [offset, r, g, b, a] from the base up to the tip
  const FRONT = [[0, 255, 242, 184, 1], [0.18, 255, 216, 74, 1], [0.45, 255, 154, 31, 1], [0.75, 232, 66, 12, 1], [0.92, 176, 21, 10, 0.85], [1, 160, 16, 10, 0.2]];
  const BACK = [[0, 255, 179, 71, 1], [0.4, 240, 98, 15, 1], [0.75, 184, 35, 10, 1], [1, 112, 10, 5, 0.13]];
  const CORE = [[0, 255, 251, 224, 0.8], [0.45, 255, 228, 138, 0.6], [1, 255, 192, 48, 0]];

  const tongues = (ts: Tongue[], t: number, base: number, env: number, stops: number[][], alpha: number, core: boolean) => {
    const step = W / ts.length;
    ctx.globalAlpha = alpha;
    ctx.globalCompositeOperation = core ? 'lighter' : 'source-over';
    for (const g of ts) {
      const dance = 0.72 + 0.17 * Math.sin(t * g.f1 + g.p1) + 0.11 * Math.sin(t * g.f2 + g.p2);
      const fh = H * g.peak * dance * env;
      if (fh < 1) continue;
      const cx = (g.x + g.jitter / ts.length) * W, half = step * g.wide * (core ? 0.3 : 0.5);
      const sway = step * g.sway * Math.sin(t * g.fs + g.ps) * (core ? 0.8 : 1), tipX = cx + sway, tipY = base - fh;
      const grad = ctx.createLinearGradient(0, base, 0, tipY);
      for (const s of stops) grad.addColorStop(s[0], `rgba(${s[1]},${s[2]},${s[3]},${s[4]})`);
      ctx.fillStyle = grad;
      ctx.beginPath();
      ctx.moveTo(cx - half, base);
      ctx.bezierCurveTo(cx - half * 1.3, base - fh * 0.45, cx + sway * 0.6 - half * 0.55, base - fh * 0.8, tipX, tipY);
      ctx.bezierCurveTo(cx + sway * 0.6 + half * 0.55, base - fh * 0.8, cx + half * 1.3, base - fh * 0.45, cx + half, base);
      ctx.closePath();
      ctx.fill();
    }
    ctx.globalAlpha = 1; ctx.globalCompositeOperation = 'source-over';
  };

  const frame = (t: number) => {
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, W, H);
    const gs = span(t, 0.02, 0.5), grow = 1 - (1 - gs) ** 3 + 0.15 * Math.sin(Math.PI * gs);
    const ss = span(t, 1.8, 2.4), sink = ss * ss * (3 - 2 * ss);
    // heat wash: deep red/orange from the bottom edge, gone by 60% height, with a fast flicker
    const flick = 0.82 + 0.1 * Math.sin(t * 37) + 0.08 * Math.sin(t * 23 + 1.3);
    const wash = span(t, 0, 0.15) * (1 - ss) * flick;
    if (wash > 0) {
      const g = ctx.createLinearGradient(0, H, 0, H * 0.4);
      g.addColorStop(0, `rgba(230,60,10,${0.5 * wash})`); g.addColorStop(0.4, `rgba(255,100,20,${0.28 * wash})`); g.addColorStop(1, 'rgba(255,100,20,0)');
      ctx.fillStyle = g; ctx.fillRect(0, 0, W, H);
    }
    // ignition flash: a yellow-white burst along the bottom edge that settles into the wash
    const flash = t < 0.05 ? t / 0.05 : Math.exp(-(t - 0.05) / 0.08);
    if (flash > 0.01) {
      const g = ctx.createLinearGradient(0, H, 0, H * 0.65);
      g.addColorStop(0, `rgba(255,246,208,${0.85 * flash})`); g.addColorStop(1, 'rgba(255,246,208,0)');
      ctx.fillStyle = g; ctx.fillRect(0, 0, W, H);
      const rg = ctx.createRadialGradient(W / 2, H, 0, W / 2, H, W * 0.75);
      rg.addColorStop(0, `rgba(255,255,255,${0.5 * flash})`); rg.addColorStop(1, 'rgba(255,255,255,0)');
      ctx.fillStyle = rg; ctx.fillRect(0, 0, W, H);
    }
    const env = grow * (1 - sink), base = H + 4 + sink * H * 0.12;
    if (env > 0) {
      tongues(back, t, base, env, BACK, 0.85, false);
      tongues(front, t, base, env, FRONT, 0.95, false);
      tongues(front, t, base, env * 0.5, CORE, 0.8, true);
    }
    // embers: a soft additive glow and a hot speck each
    for (const e of embers) {
      if (t < e.born) continue;
      const k = (t - e.born) / e.life; if (k >= 1) continue;
      const ease = 1 - (1 - k) * (1 - k);
      const x = e.x * W + e.drift * W * k + e.curl * Math.sin(k * e.curlF + e.phase) * k, y = H * (1 - e.y) - H * e.rise * ease;
      const rad = e.size * (1 - 0.65 * k), a = (1 - k) * (0.75 + 0.25 * Math.sin(t * 40 + e.phase)), [r, g, b] = e.rgb;
      const rg = ctx.createRadialGradient(x, y, 0, x, y, rad * 4.5);
      rg.addColorStop(0, `rgba(${r},${g},${b},${0.7 * a})`); rg.addColorStop(0.35, `rgba(${r},${g},${b},${0.28 * a})`); rg.addColorStop(1, `rgba(${r},${g},${b},0)`);
      ctx.globalCompositeOperation = 'lighter'; ctx.fillStyle = rg;
      ctx.beginPath(); ctx.arc(x, y, rad * 4.5, 0, Math.PI * 2); ctx.fill();
      ctx.globalCompositeOperation = 'source-over';
      const [cr, cg, cb] = mix([255, 246, 208], e.rgb, 0.35);
      ctx.fillStyle = `rgba(${cr},${cg},${cb},${a})`;
      ctx.beginPath(); ctx.arc(x, y, rad, 0, Math.PI * 2); ctx.fill();
    }
    // the 🔥 rising through it, flickering
    ctx.textAlign = 'center'; ctx.textBaseline = 'bottom';
    for (const b of bits) {
      const k = span(t, b.delay, b.delay + b.life);
      if (t < b.delay || k >= 1) continue;
      const a = (k < 0.12 ? k / 0.12 : k < 0.6 ? 1 : 1 - (k - 0.6) / 0.4) * (0.85 + 0.15 * Math.sin(b.phase * 3 + t * 31));
      const s = 1 + 0.12 * Math.sin(b.phase + t * b.rate);
      const x = W * b.x + b.size / 2 + b.sway * Math.sin(b.phase + k * 6), y = H + 10 + b.size - (H * b.rise + 10) * k;
      ctx.globalAlpha = Math.max(0, a);
      ctx.save(); ctx.translate(x, y); ctx.scale(s, s);
      ctx.font = `${b.size}px "Apple Color Emoji","Segoe UI Emoji","Noto Color Emoji",sans-serif`;
      ctx.fillText('🔥', 0, 0);
      ctx.restore();
    }
    ctx.globalAlpha = 1;
  };

  const t0 = performance.now();
  const tick = (now: number) => {
    const ms = now - t0;
    if (ms >= FIRE_MS || !cv.isConnected) { cv.remove(); return; }
    frame(ms / 1000);
    requestAnimationFrame(tick);
  };
  requestAnimationFrame(tick);
}

/** The full-chat effect for my own add. Nothing here takes a tap (the layer is pointer-events none). */
function playFx(f: Fx, from: HTMLElement, emoji: string): void {
  const r = room; if (!r) return;
  const layer = r.ui.fx, W = layer.clientWidth, H = layer.clientHeight;
  if (f === 'hearts') {
    for (let i = 0; i < 14; i++) {
      const s = el('span', 'c-float', emoji);
      s.style.left = `${8 + Math.random() * (W - 40)}px`; s.style.top = `${H}px`;
      s.style.fontSize = `${18 + Math.random() * 16}px`;
      layer.appendChild(s);
      const sway = Math.random() * 60 - 30;
      s.animate([
        { transform: 'translate(0, 0) scale(.7)', opacity: 0 },
        { transform: `translate(${sway / 2}px, ${-H * .35}px) scale(1)`, opacity: 1, offset: .25 },
        { transform: `translate(${sway}px, ${-H * .9}px) scale(1.1)`, opacity: 0 },
      ], { duration: 1300 + Math.random() * 500, delay: Math.random() * 350, easing: 'ease-out', fill: 'backwards' }).onfinish = () => s.remove();
    }
  } else if (f === 'siren') {
    const red = el('div', 'c-siren red'), blue = el('div', 'c-siren blue');
    layer.append(red, blue);
    const blink = (n: HTMLElement, delay: number) => n.animate([{ opacity: 0 }, { opacity: 1 }, { opacity: 0 }], { duration: 430, iterations: 3, delay, easing: 'ease-in-out', fill: 'backwards' });
    blink(red, 0); blink(blue, 215).onfinish = () => { red.remove(); blue.remove(); };
  } else if (f === 'waves') {
    const box = layer.getBoundingClientRect(), b = from.getBoundingClientRect();
    for (let i = 0; i < 3; i++) {
      const ring = el('span', 'c-ring');
      ring.style.left = `${b.left - box.left + b.width / 2}px`; ring.style.top = `${b.top - box.top + b.height / 2}px`;
      layer.appendChild(ring);
      ring.animate([{ transform: 'translate(-50%, -50%) scale(.3)', opacity: .9 }, { transform: 'translate(-50%, -50%) scale(3.2)', opacity: 0 }],
        { duration: 900, delay: i * 150, easing: 'ease-out', fill: 'backwards' }).onfinish = () => ring.remove();
    }
  } else if (f === 'rocket') {
    // a rocket launching from the bottom center up and off the top, speeding up, with a wobble and a smoke trail
    const rk = el('span', 'c-rocket', '🚀');
    rk.style.left = `${W / 2}px`; rk.style.top = `${H + 30}px`;
    layer.appendChild(rk);
    const frames: Keyframe[] = [];
    for (let i = 0; i <= 20; i++) {
      const s = i / 20, e = .45 * s + .55 * s * s;
      frames.push({ transform: `translate(calc(-50% + ${7 * Math.sin(s * 14)}px), ${-(H + 90) * e}px) rotate(${-45 + 6 * Math.cos(s * 14)}deg)`, offset: s });
    }
    rk.animate(frames, { duration: 1200, easing: 'linear' }).onfinish = () => rk.remove();
    for (let i = 0; i < 12; i++) {
      const puff = el('span', 'c-puff');
      layer.appendChild(puff);
      const t0 = i / 12, e = .45 * t0 + .55 * t0 * t0;   // where the nozzle is at that moment
      puff.style.left = `${W / 2 + 7 * Math.sin(t0 * 14)}px`; puff.style.top = `${H + 75 - (H + 90) * e}px`;
      puff.animate([{ transform: 'translate(-50%, -50%) scale(.4)', opacity: .45 }, { transform: 'translate(-50%, -50%) scale(1.8)', opacity: 0 }],
        { duration: 600, delay: t0 * 1200, easing: 'ease-out', fill: 'backwards' }).onfinish = () => puff.remove();
    }
  } else if (f === 'money') {
    // the emoji raining down at random sizes and speeds, tumbling
    for (let i = 0; i < 22; i++) {
      const s = el('span', 'c-float', emoji);
      s.style.left = `${Math.random() * (W - 30)}px`; s.style.top = '-50px';
      s.style.fontSize = `${24 + Math.random() * 20}px`;
      layer.appendChild(s);
      const spin = Math.random() * 540 - 270, drift = Math.random() * 60 - 30;
      s.animate([
        { transform: 'translate(0, 0) rotate(0)', opacity: 1 },
        { transform: `translate(${drift}px, ${H + 100}px) rotate(${spin}deg)`, opacity: .9 },
      ], { duration: 900 + Math.random() * 700, delay: Math.random() * 900, easing: 'cubic-bezier(.4,.1,.8,1)', fill: 'backwards' }).onfinish = () => s.remove();
    }
  } else if (f === 'doubloons' || f === 'peen') {
    // Wardrive Go's sprite rain: ~22 big tumbling pictures at random spots, sizes and speeds over ~3 s, fading at the end
    const src = `${RX_DIR}${RAIN_IMG[f]}`;
    for (let i = 0; i < 22; i++) {
      const s = el('img', 'c-rain'); s.src = src; s.alt = ''; s.draggable = false; s.decoding = 'async';
      // ~11 to 20% of the width like Wardrive Go on a phone, held to 34..120 px so a wide window doesn't get giant art
      const size = Math.min(120, Math.max(34, W * (.11 + Math.random() * .09))), delay = Math.random() * 1650;
      s.style.width = `${size}px`; s.style.left = `${Math.random() * W - size / 2}px`; s.style.top = `${-size * 1.2}px`;
      layer.appendChild(s);
      const spin = (90 + Math.random() * 450) * (Math.random() < .5 ? 1 : -1), drift = (Math.random() - .5) * W * .1;
      // each falls at its own speed; the whole shower fades over its last ~0.5 s so it ends at ~3 s
      const end = 3000 - delay, dur = Math.max(900, end * (.7 + Math.random() * .6));
      const fadeFrom = (2460 - delay) / dur, fadeTo = Math.min(1, end / dur);
      const fade: Keyframe[] = fadeFrom < 1 ? [{ opacity: 1, offset: fadeFrom }, { opacity: 0, offset: fadeTo }] : [];
      s.animate([
        { transform: 'translate(0, 0) rotate(0)', opacity: 1, offset: 0 },
        ...fade,
        { transform: `translate(${drift}px, ${H + size * 2.4}px) rotate(${spin}deg)`, opacity: fadeFrom < 1 ? 0 : 1, offset: 1 },
      ], { duration: dur, delay, easing: 'linear', fill: 'backwards' }).onfinish = () => s.remove();
    }
  } else if (f === 'lightning') {
    // two quick soft white flashes and a jagged bolt with a fork drawn top to bottom, then fading
    const NS = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(NS, 'svg');
    svg.setAttribute('class', 'c-bolt'); svg.setAttribute('viewBox', `0 0 ${W} ${H}`);
    let x = .3 + Math.random() * .4;
    const pts: [number, number][] = [];
    for (let i = 0; i <= 10; i++) { if (i) x = Math.min(.92, Math.max(.08, x + (Math.random() - .5) * .14)); pts.push([x * W, i / 10 * H]); }
    const dir = Math.random() < .5 ? 1 : -1, [fx0, fy0] = pts[4];
    const fork: [number, number][] = [[fx0, fy0], [fx0 + dir * .07 * W, fy0 + .08 * H], [fx0 + dir * .11 * W, fy0 + .17 * H]];
    const line = (p: [number, number][], w: number, c: string) => {
      const n = document.createElementNS(NS, 'polyline');
      n.setAttribute('points', p.map(q => q.join(',')).join(' '));
      n.setAttribute('fill', 'none'); n.setAttribute('stroke', c); n.setAttribute('stroke-width', String(w));
      n.setAttribute('stroke-linecap', 'round'); n.setAttribute('stroke-linejoin', 'round'); n.setAttribute('pathLength', '1');
      n.style.strokeDasharray = '1'; svg.appendChild(n); return n;
    };
    const parts = [line(pts, 10, 'rgba(185,200,255,.22)'), line(pts, 2.5, 'rgba(255,255,255,.8)'), line(fork, 7, 'rgba(185,200,255,.16)'), line(fork, 1.6, 'rgba(255,255,255,.6)')];
    const flash = el('div', 'c-flash');
    layer.append(flash, svg);
    flash.animate([{ opacity: 0 }, { opacity: 1, offset: .07 }, { opacity: 0, offset: .14 }, { opacity: 0, offset: .22 }, { opacity: 1, offset: .29 }, { opacity: 0, offset: .36 }, { opacity: 0 }], { duration: 700 });
    parts.forEach((n, i) => n.animate([{ strokeDashoffset: 1 }, { strokeDashoffset: 0 }], { duration: 126, delay: i >= 2 ? 50 : 0, fill: 'both' }));
    svg.animate([{ opacity: 1 }, { opacity: 1, offset: .45 }, { opacity: 0 }], { duration: 700 }).onfinish = () => { svg.remove(); flash.remove(); };
  } else if (f === 'fire') {
    playFire(layer, W, H);
  } else if (f === 'laugh') {
    // copies of the emoji hopping in from the bottom across the screen, two parabolic hops each, wobbling
    for (let i = 0; i < 7; i++) {
      const s = el('span', 'c-float', emoji), size = 34 + Math.random() * 16;
      s.style.left = '0px'; s.style.top = '0px'; s.style.fontSize = `${size}px`;
      layer.appendChild(s);
      const dir = i % 2 ? 1 : -1, x0 = (i + .5) / 7 * W - size / 2, dx = dir * (W * (.15 + Math.random() * .15));
      const yOut = H + 10, yMid = H * (.72 + Math.random() * .12) - size, h1 = H * (.25 + Math.random() * .15), h2 = h1 * .7;
      const frames: Keyframe[] = [];
      for (let k = 0; k <= 24; k++) {
        const t = k / 24, hop = t < .5 ? t * 2 : (t - .5) * 2;
        const y = t < .5 ? yOut + (yMid - yOut) * hop - h1 * 4 * hop * (1 - hop) : yMid + (yOut - yMid) * hop - h2 * 4 * hop * (1 - hop);
        frames.push({ transform: `translate(${x0 + dx * t}px, ${y}px) rotate(${15 * Math.sin(t * Math.PI * 6)}deg)`, opacity: t > .8 ? (1 - t) / .2 : 1, offset: t });
      }
      s.animate(frames, { duration: 1300 + Math.random() * 300, delay: Math.random() * 200, easing: 'linear', fill: 'backwards' }).onfinish = () => s.remove();
    }
  } else if (f === 'skull') {
    // the chat dims, one big emoji fades and scales in at center, holds, then drops off the bottom as the dim lifts
    const dim = el('div', 'c-dim'), s = el('span', 'c-float', emoji);
    s.style.left = `${W / 2}px`; s.style.top = `${H / 2}px`; s.style.fontSize = '120px';
    layer.append(dim, s);
    dim.animate([{ opacity: 0 }, { opacity: 1, offset: .15 }, { opacity: 1, offset: .6 }, { opacity: 0 }], { duration: 1400, easing: 'ease-in-out' });
    s.animate([
      { transform: 'translate(-50%, -50%) scale(.6)', opacity: 0 },
      { transform: 'translate(-50%, -50%) scale(1.08)', opacity: 1, offset: .2 },
      { transform: 'translate(-50%, -50%) scale(1)', opacity: 1, offset: .3 },
      { transform: 'translate(-50%, -50%) scale(1)', opacity: 1, offset: .6, easing: 'cubic-bezier(.5,0,.9,.6)' },
      { transform: `translate(-50%, calc(-50% + ${H / 2 + 140}px)) scale(1)`, opacity: 1 },
    ], { duration: 1400 }).onfinish = () => { s.remove(); dim.remove(); };
  } else if (f === 'eyes') {
    // big eyes peek in from the left edge, pause, shake, and slide back out
    const s = el('span', 'c-float', '👀');
    s.style.left = '0px'; s.style.top = `${H / 2}px`; s.style.fontSize = '90px';
    layer.appendChild(s);
    const inX = W * .2 - 45, out = -110, y = 'translateY(-50%)';
    s.animate([
      { transform: `translateX(${out}px) ${y}`, offset: 0, easing: 'cubic-bezier(.2,.8,.3,1)' },
      { transform: `translateX(${inX}px) ${y}`, offset: .25 },
      { transform: `translateX(${inX}px) ${y}`, offset: .45 },
      { transform: `translateX(${inX - 7}px) ${y}`, offset: .5 },
      { transform: `translateX(${inX + 7}px) ${y}`, offset: .55 },
      { transform: `translateX(${inX - 7}px) ${y}`, offset: .6 },
      { transform: `translateX(${inX}px) ${y}`, offset: .65 },
      { transform: `translateX(${inX}px) ${y}`, offset: .75, easing: 'cubic-bezier(.6,0,.8,.4)' },
      { transform: `translateX(${out}px) ${y}`, offset: 1 },
    ], { duration: 1600 }).onfinish = () => s.remove();
  } else if (f === 'thumbs') {
    // the emoji pops at center with short accent rays bursting out from behind it
    const cx = W / 2, cy = H / 2;
    for (let i = 0; i < 12; i++) {
      const ray = el('span', 'c-ray');
      ray.style.left = `${cx}px`; ray.style.top = `${cy}px`;
      layer.appendChild(ray);
      const a = i * 30;
      ray.animate([
        { transform: `translate(-50%, -50%) rotate(${a}deg) translateY(-40px) scaleY(.4)`, opacity: 0 },
        { transform: `translate(-50%, -50%) rotate(${a}deg) translateY(-70px) scaleY(1)`, opacity: 1, offset: .3 },
        { transform: `translate(-50%, -50%) rotate(${a}deg) translateY(-120px) scaleY(.6)`, opacity: 0 },
      ], { duration: 700, delay: 120, easing: 'ease-out', fill: 'backwards' }).onfinish = () => ray.remove();
    }
    const s = el('span', 'c-float', emoji);
    s.style.left = `${cx}px`; s.style.top = `${cy}px`; s.style.fontSize = '110px';
    layer.appendChild(s);
    s.animate([
      { transform: 'translate(-50%, -50%) scale(0)', opacity: 1 },
      { transform: 'translate(-50%, -50%) scale(1.25)', opacity: 1, offset: .2 },
      { transform: 'translate(-50%, -50%) scale(1)', opacity: 1, offset: .35 },
      { transform: 'translate(-50%, -50%) scale(1)', opacity: 1, offset: .7 },
      { transform: 'translate(-50%, -50%) scale(1)', opacity: 0 },
    ], { duration: 1200, easing: 'ease-out' }).onfinish = () => s.remove();
  } else if (f === 'target') {
    // three red rings close in on the center one after another, then a white flash and the emoji pops there
    const cx = W / 2, cy = H / 2, d = Math.hypot(W, H);
    for (let i = 0; i < 3; i++) {
      const ring = el('span', 'c-target');
      ring.style.left = `${cx}px`; ring.style.top = `${cy}px`;
      layer.appendChild(ring);
      // size, not scale, so the stroke stays 3 px all the way in
      ring.animate([{ width: `${d}px`, height: `${d}px`, opacity: 0 }, { width: `${d * .75}px`, height: `${d * .75}px`, opacity: 1, offset: .2 }, { width: '8px', height: '8px', opacity: 1 }],
        { duration: 560, delay: i * 120, easing: 'cubic-bezier(.5,0,.9,.7)', fill: 'backwards' }).onfinish = () => ring.remove();
    }
    const flash = el('span', 'c-dot'), s = el('span', 'c-float', '🎯');
    flash.style.left = s.style.left = `${cx}px`; flash.style.top = s.style.top = `${cy}px`;
    flash.style.width = flash.style.height = '80px'; flash.style.background = 'rgba(255, 255, 255, .6)'; flash.style.opacity = '0';
    s.style.fontSize = '64px';
    layer.append(flash, s);
    flash.animate([{ transform: 'translate(-50%, -50%) scale(.5)', opacity: 1 }, { transform: 'translate(-50%, -50%) scale(1.3)', opacity: 0 }],
      { duration: 400, delay: 800, easing: 'ease-out' }).onfinish = () => flash.remove();
    s.animate([
      { transform: 'translate(-50%, -50%) scale(0)', opacity: 1 },
      { transform: 'translate(-50%, -50%) scale(1.2)', opacity: 1, offset: .3 },
      { transform: 'translate(-50%, -50%) scale(1)', opacity: 1, offset: .5 },
      { transform: 'translate(-50%, -50%) scale(1)', opacity: 0 },
    ], { duration: 420, delay: 800, easing: 'ease-out', fill: 'backwards' }).onfinish = () => s.remove();
  } else if (f === 'flyby') {
    // the emoji flies left to right along a gentle wave at about 35% height with a short trail of fading dots
    const y0 = H * .35, size = 56, ufo = emoji.startsWith('🛸'), plane = emoji.startsWith('✈');
    const path = (rot: boolean) => {
      const frames: Keyframe[] = [];
      for (let k = 0; k <= 20; k++) {
        const t = k / 20, x = -size + (W + size * 2) * t, y = y0 + 20 * Math.sin(t * Math.PI * 3);
        const r = !rot ? 0 : ufo ? 10 * Math.sin(t * Math.PI * 8) : plane ? -8 : 0;
        frames.push({ transform: `translate(${x}px, ${y}px) translate(-50%, -50%) rotate(${r}deg)`, offset: t });
      }
      return frames;
    };
    for (let i = 6; i >= 1; i--) {
      const dot = el('span', 'c-dot');
      dot.style.left = dot.style.top = '0px'; dot.style.width = dot.style.height = `${10 - i}px`;
      dot.style.background = `rgba(255, 255, 255, ${.5 - i * .06})`;
      layer.appendChild(dot);
      dot.animate(path(false), { duration: 1600, delay: i * 55, easing: 'linear', fill: 'backwards' }).onfinish = () => dot.remove();
    }
    const s = el('span', 'c-float', emoji);
    s.style.left = s.style.top = '0px'; s.style.fontSize = `${size}px`;
    layer.appendChild(s);
    s.animate(path(true), { duration: 1600, easing: 'linear' }).onfinish = () => s.remove();
  } else if (f === 'balloons') {
    // balloons float up from below the bottom edge with a slow sway and tilt, exiting off the top
    for (let i = 0; i < 9; i++) {
      const s = el('span', 'c-float', '🎈'), size = 30 + Math.random() * 20;
      s.style.left = `${(i + .2 + Math.random() * .6) / 9 * W - size / 2}px`; s.style.top = `${H}px`; s.style.fontSize = `${size}px`;
      layer.appendChild(s);
      const amp = 10 + Math.random() * 14, ph = Math.random() * Math.PI * 2, rise = H + size * 2.4, frames: Keyframe[] = [];
      for (let k = 0; k <= 16; k++) {
        const t = k / 16, sw = Math.sin(ph + t * Math.PI * 2.5);
        frames.push({ transform: `translate(${amp * sw}px, ${-rise * t}px) rotate(${6 * sw}deg)`, offset: t });
      }
      s.animate(frames, { duration: 1500 + Math.random() * 300, delay: Math.random() * 350, easing: 'ease-in', fill: 'backwards' }).onfinish = () => s.remove();
    }
  } else if (f === 'sound') {
    // an equalizer along the bottom edge bouncing a few times and settling, the emoji pulsing above it
    const bw = W / 24, step = W / 16, top = H * .25;
    for (let i = 0; i < 16; i++) {
      const bar = el('span', 'c-eq');
      bar.style.left = `${step * (i + .5) - bw / 2}px`; bar.style.width = `${bw}px`; bar.style.height = `${top}px`;
      layer.appendChild(bar);
      const frames: Keyframe[] = [{ transform: 'scaleY(0)', offset: 0 }];
      for (let k = 1; k <= 5; k++) frames.push({ transform: `scaleY(${.15 + Math.random() * .85})`, offset: k / 6.5 });
      frames.push({ transform: 'scaleY(0)', offset: 1 });
      bar.animate(frames, { duration: 1400, easing: 'ease-in-out' }).onfinish = () => bar.remove();
    }
    const s = el('span', 'c-float', emoji);
    s.style.left = `${W / 2}px`; s.style.top = `${H - top - 34}px`; s.style.fontSize = '48px';
    layer.appendChild(s);
    s.animate([
      { transform: 'translate(-50%, -50%) scale(.6)', opacity: 0 },
      { transform: 'translate(-50%, -50%) scale(1.15)', opacity: 1, offset: .12 },
      { transform: 'translate(-50%, -50%) scale(.95)', opacity: 1, offset: .3 },
      { transform: 'translate(-50%, -50%) scale(1.15)', opacity: 1, offset: .48 },
      { transform: 'translate(-50%, -50%) scale(.95)', opacity: 1, offset: .66 },
      { transform: 'translate(-50%, -50%) scale(1.1)', opacity: 1, offset: .82 },
      { transform: 'translate(-50%, -50%) scale(1)', opacity: 0 },
    ], { duration: 1400, easing: 'ease-in-out' }).onfinish = () => s.remove();
  } else if (f === 'radiation') {
    // a green glow pulsing twice from the center, and green bubbles rising from the bottom with a sway
    const glow = el('div', 'c-glow rad');
    layer.appendChild(glow);
    glow.animate([{ opacity: 0 }, { opacity: 1, offset: .22 }, { opacity: .15, offset: .45 }, { opacity: 1, offset: .67 }, { opacity: 0 }], { duration: 1600, easing: 'ease-in-out' }).onfinish = () => glow.remove();
    for (let i = 0; i < 16; i++) {
      const b = el('span', 'c-dot'), d = 8 + Math.random() * 12;
      b.style.left = `${Math.random() * W}px`; b.style.top = `${H + d}px`; b.style.width = b.style.height = `${d}px`;
      b.style.background = 'rgba(57, 255, 106, .6)';
      layer.appendChild(b);
      const amp = 6 + Math.random() * 12, ph = Math.random() * Math.PI * 2, rise = H * (.5 + Math.random() * .4), frames: Keyframe[] = [];
      for (let k = 0; k <= 12; k++) {
        const t = k / 12;
        frames.push({ transform: `translate(calc(-50% + ${amp * Math.sin(ph + t * Math.PI * 3)}px), ${-rise * t}px)`, opacity: t < .7 ? 1 : (1 - t) / .3, offset: t });
      }
      b.animate(frames, { duration: 1100 + Math.random() * 400, delay: Math.random() * 300, easing: 'ease-out', fill: 'backwards' }).onfinish = () => b.remove();
    }
  } else {
    const COLORS = ['#ff4d6d', '#ffd54a', '#39d98a', '#00e5ff', '#b44cff', '#ff9f1c'];
    for (let i = 0; i < 24; i++) {
      const s = el('span', 'c-confetti');
      s.style.left = `${Math.random() * W}px`; s.style.top = '-12px'; s.style.background = COLORS[i % COLORS.length];
      layer.appendChild(s);
      s.animate([
        { transform: 'translateY(0) rotate(0)', opacity: 1 },
        { transform: `translate(${Math.random() * 80 - 40}px, ${H + 20}px) rotate(${360 + Math.random() * 360}deg)`, opacity: .9 },
      ], { duration: 1100 + Math.random() * 500, delay: Math.random() * 250, easing: 'cubic-bezier(.3,.1,.6,1)', fill: 'backwards' }).onfinish = () => s.remove();
    }
  }
}

/** The big heart over a message after a double-tap. */
function heartPop(row: HTMLElement): void {
  const r = room; if (!r || calm()) return;
  const box = r.ui.fx.getBoundingClientRect(), b = row.getBoundingClientRect();
  const s = el('span', 'c-pop', '❤️');
  s.style.left = `${b.left - box.left + b.width / 2}px`; s.style.top = `${b.top - box.top + b.height / 2}px`;
  r.ui.fx.appendChild(s);
  s.animate([
    { transform: 'translate(-50%, -50%) scale(0)', opacity: 1 },
    { transform: 'translate(-50%, -50%) scale(1.4)', opacity: 1, offset: .3 },
    { transform: 'translate(-50%, -50%) scale(1)', opacity: 1, offset: .55 },
    { transform: 'translate(-50%, -90%) scale(1)', opacity: 0 },
  ], { duration: 800, easing: 'ease-out' }).onfinish = () => s.remove();
}

function fmtTime(ts: number): string {
  if (!ts) return '';
  return new Date(ts).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
}

const CROWN = '<svg viewBox="0 0 24 24" aria-hidden="true"><path fill="currentColor" d="M3 7l4.5 4L12 4l4.5 7L21 7l-2 12H5z"/></svg>';
const SHIELD = '<svg viewBox="0 0 24 24" aria-hidden="true"><path fill="currentColor" d="M12 2l8 3.5v6c0 5-3.4 9.3-8 10.5-4.6-1.2-8-5.5-8-10.5v-6z"/></svg>';
const ADD_REACT = '<circle cx="11" cy="13" r="8"/><path d="M8 15c.8 1 1.8 1.5 3 1.5s2.2-.5 3-1.5M8.5 11h0M13.5 11h0M19 2v6M16 5h6"/>';

/** The OWNER or MOD capsule after a name. */
function roleBadge(owner: boolean): HTMLElement {
  const b = el('span', 'c-badge ' + (owner ? 'owner' : 'mod'));
  b.innerHTML = owner ? CROWN : SHIELD;
  b.append(owner ? 'OWNER' : 'MOD');
  return b;
}

/** Sets --c0..--c2 on a node from the author's name gradient (2 stop gradients repeat the middle as a blend). */
function paintHues<T extends HTMLElement>(n: T, name: string): T {
  const c = nameHues(name);
  n.style.setProperty('--c0', c[0]);
  n.style.setProperty('--c1', c.length >= 3 ? c[1] : `color-mix(in srgb, ${c[0]}, ${c[c.length - 1]})`);
  n.style.setProperty('--c2', c[c.length - 1]);
  return n;
}

// ---------------------------------------------------------------------------------------------------------------
// Avatars, the Wardrive Go way: keyed by uid (never in messages), from the disk cache at once, then one read of
// avatars/<uid> per session when the row first shows. Kept in memory (most recently drawn 200) and in the Cache API.

const AV_CACHE = 'mm-chat-avatars';
const AV_MEM_MAX = 200;
/** uid -> avatar (null = none) for the ones drawn lately. */
const avMem = new Map<string, Avatar | null>();
/** Read from the database this session. */
const avAsked = new Set<string>();
const avDisk = new Map<string, Promise<void>>();

function avSet(uid: string, a: Avatar | null): void {
  avMem.delete(uid); avMem.set(uid, a);
  while (avMem.size > AV_MEM_MAX) { const k = avMem.keys().next().value; if (k === undefined) break; avMem.delete(k); avDisk.delete(k); }
}
const avUrl = (uid: string) => `/mm-chat-avatar/${encodeURIComponent(uid)}`;
async function avDiskGet(uid: string): Promise<Avatar | null | undefined> {
  try {
    if (typeof caches === 'undefined') return undefined;
    const hit = await (await caches.open(AV_CACHE)).match(avUrl(uid));
    return hit ? parseAvatar(await hit.json()) : undefined;
  } catch { return undefined; }
}
async function avDiskPut(uid: string, a: Avatar | null): Promise<void> {
  try {
    if (typeof caches === 'undefined') return;
    const c = await caches.open(AV_CACHE);
    if (a) await c.put(avUrl(uid), new Response(JSON.stringify(a), { headers: { 'Content-Type': 'application/json' } }));
    else await c.delete(avUrl(uid));
  } catch { /* private mode or storage off: memory only */ }
}

/** `uid`'s avatar known: memory, else the disk cache, then one database read per session. */
async function ensureAvatar(uid: string): Promise<void> {
  if (!uid) return;
  if (!avMem.has(uid)) {
    let p = avDisk.get(uid);
    if (!p) {
      p = avDiskGet(uid).then((d) => { if (d !== undefined && !avMem.has(uid)) { avSet(uid, d); repaintAvatars(uid); } });
      avDisk.set(uid, p);
    }
    await p;
  }
  if (avAsked.has(uid) || !cl().auth) return;
  avAsked.add(uid);
  try {
    const a = parseAvatar(await cl().call('GET', `avatars/${uid}`));
    avSet(uid, a); void avDiskPut(uid, a); repaintAvatars(uid);
  } catch { avAsked.delete(uid); /* offline: try again the next time it shows */ }
}

/** Draws an avatar circle: the photo, the emoji or picture on the tinted circle, else the first letter. */
function drawAvatar(av: HTMLElement, uid: string, name: string): void {
  const a = avMem.get(uid);
  av.replaceChildren();
  av.classList.remove('has-img', 'has-e');
  if (a?.img) {
    const img = el('img', 'c-av-img'); img.alt = ''; img.draggable = false; img.decoding = 'async';
    img.src = 'data:image/jpeg;base64,' + a.img;
    av.classList.add('has-img'); av.appendChild(img);
  } else if (a?.e && (isSpriteKey(a.e) ? spriteKnown(a.e) : !!reactionEmoji(a.e))) {
    av.classList.add('has-e'); av.appendChild(glyph(a.e, 'c-av-e'));
  } else av.appendChild(el('span', 'c-av-l', [...name.trim()][0]?.toUpperCase() ?? '?'));
}

/** An avatar circle for `uid`, looked up the first time it shows. */
function avatarInto(av: HTMLElement, uid: string, name: string): void {
  av.dataset.uid = uid; av.dataset.name = name;
  drawAvatar(av, uid, name);
  if (!avMem.has(uid) || !avAsked.has(uid)) void ensureAvatar(uid);
}

/** Every drawn avatar of `uid` again (it changed, or my name did). */
function repaintAvatars(uid: string): void {
  if (!card) return;
  const sel = `.c-av[data-uid="${typeof CSS !== 'undefined' && CSS.escape ? CSS.escape(uid) : uid}"]`;
  card.querySelectorAll<HTMLElement>(sel).forEach((av) => {
    const name = uid === room?.me.uid ? room.me.name : av.dataset.name ?? '';
    av.dataset.name = name; paintHues(av, name);
    drawAvatar(av, uid, name);
  });
}

function paintMeAvatar(av: HTMLElement, uid: string, name: string, roles: Roles): void {
  const owner = roles.owners.has(uid), mod = !owner && roles.admins.has(uid);
  av.classList.toggle('owner', owner); av.classList.toggle('mod', mod);
  paintHues(av, name); avatarInto(av, uid, name);
}

/** Right after I change mine: read it again (its server ts) instead of waiting for the next session. */
async function refreshMine(uid: string): Promise<void> { avAsked.delete(uid); await ensureAvatar(uid); }

async function setAvatarPhoto(f: File): Promise<void> {
  const r = room; if (!r) return;
  const uid = r.me.uid;
  say('Getting the photo ready…');
  try {
    const bmp = await createImageBitmap(f);
    const { x, y, side } = centerSquare(bmp.width, bmp.height);
    const cv = document.createElement('canvas'); cv.width = AVATAR_PX; cv.height = AVATAR_PX;
    const g = cv.getContext('2d')!;
    g.fillStyle = '#ffffff'; g.fillRect(0, 0, AVATAR_PX, AVATAR_PX); // JPEG has no alpha: flattened on white
    g.imageSmoothingQuality = 'high';
    g.drawImage(bmp, x, y, side, side, 0, 0, AVATAR_PX, AVATAR_PX);
    bmp.close();
    const blob = await avatarJpeg((q) => new Promise<Blob>((ok, bad) => cv.toBlob(b => (b ? ok(b) : bad(new Error('encode'))), 'image/jpeg', q)));
    if (!blob) { say("That photo can't be made small enough"); return; }
    const img = await new Promise<string>((ok, bad) => {
      const fr = new FileReader();
      fr.onload = () => ok(String(fr.result).replace(/^data:[^,]*,/, '')); fr.onerror = () => bad(fr.error);
      fr.readAsDataURL(blob);
    });
    await cl().call('PUT', `avatars/${uid}`, avatarPhotoBody(img));
    say('');
    await refreshMine(uid);
  } catch (e) { say(e instanceof ChatError ? "Couldn't save your avatar, check your connection" : "Couldn't use that photo"); }
}

async function setAvatarEmoji(key: string): Promise<void> {
  const r = room; if (!r || !isReactKey(key)) return;
  try { await cl().call('PUT', `avatars/${r.me.uid}`, avatarEmojiBody(key)); await refreshMine(r.me.uid); }
  catch { say("Couldn't save your avatar, check your connection"); }
}

async function clearAvatar(uid: string): Promise<void> {
  try { await cl().call('DELETE', `avatars/${uid}`); avSet(uid, null); void avDiskPut(uid, null); repaintAvatars(uid); say(uid === room?.me.uid ? '' : 'Avatar removed'); }
  catch { say("Couldn't remove the avatar"); }
}

/** Your avatar: it drawn large, then Choose photo, Pick emoji and Remove avatar. */
function avatarSheet(): void {
  const r = room; if (!r) return;
  const { panel, close } = sheet();
  const big = el('div', 'c-av c-av-xl'); paintHues(big, r.me.name); avatarInto(big, r.me.uid, r.me.name);
  const top = el('div', 'c-av-top'); top.appendChild(big); panel.appendChild(top);
  const acts = el('div', 'c-acts');
  const file = el('input'); file.type = 'file'; file.accept = 'image/*'; file.hidden = true;
  file.onchange = () => { const f = file.files?.[0]; file.value = ''; close(); if (f) void setAvatarPhoto(f); };
  panel.appendChild(file);
  row(acts, ICON.plus, 'Choose photo', () => file.click());
  row(acts, ADD_REACT, 'Pick emoji', () => { close(); void pickerSheet(null, (k) => void setAvatarEmoji(k)); });
  if (avMem.get(r.me.uid)) row(acts, ICON.trash, 'Remove avatar', () => { close(); void clearAvatar(r.me.uid); }, true);
  panel.appendChild(acts);
}

function msgEl(m: Msg, chips: ReturnType<typeof reactionChips>, quoted: Msg | null, grouped = false): HTMLElement {
  const r = room!;
  const row = el('div', 'c-msg' + (grouped ? ' grouped' : '')); row.dataset.id = m.id;
  const owner = r.roles.owners.has(m.uid), mod = !owner && r.roles.admins.has(m.uid);
  const av = el('div', 'c-av' + (owner ? ' owner' : mod ? ' mod' : ''));
  if (!grouped) avatarInto(av, m.uid, m.name);
  paintHues(av, m.name); av.setAttribute('aria-hidden', 'true');
  const main = el('div', 'c-main');
  /** The photo's pending single-tap timer and when the last heart fired (a touch double-tap can also send dblclick). */
  const tap = { photo: 0, heartAt: 0 };
  if (m.re) {
    // the reply quote sits above the author line, with a curved connector down to the avatar
    const q = el('button', 'c-quote'); q.type = 'button';
    const qt = quoted ? (quoted.deleted ? 'message deleted' : quoted.text || 'Photo') : 'an earlier message';
    if (quoted) { const qn = el('b', 'c-quote-name', quoted.name); qn.style.color = nameHues(quoted.name)[0]; q.appendChild(qn); }
    q.appendChild(el('span', 'c-quote-text', qt.length > 60 ? qt.slice(0, 60) + '…' : qt));
    q.onclick = () => void jumpTo(m.re!);
    if (!quoted) void fetchExtra(m.re);
    row.classList.add('has-quote');
    row.appendChild(q);
  }
  if (!grouped) {
    const meta = el('div', 'c-meta');
    const nm = el('span', 'c-name c-gname' + (owner ? ' owner' : ''), m.name);
    paintHues(nm, m.name);
    meta.appendChild(nm);
    if (owner || mod) meta.appendChild(roleBadge(owner));
    meta.appendChild(el('span', 'c-time', fmtTime(m.ts)));
    main.appendChild(meta);
  } else row.title = fmtTime(m.ts);
  if (m.deleted) main.appendChild(el('div', 'c-text c-gone', 'message deleted'));
  else {
    if (m.text) {
      const t = el('div', 'c-text');
      for (const part of mentionParts(m.text, r.me.name)) t.appendChild(part.me ? paintHues(el('span', 'c-at c-gname', part.t), r.me.name) : document.createTextNode(part.t));
      if (m.edited) t.appendChild(el('span', 'c-edited', ' (edited)'));
      main.appendChild(t);
    }
    if (m.img) {
      const ph = el('button', 'c-photo'); ph.type = 'button'; ph.dataset.id = m.id; ph.setAttribute('aria-label', 'Photo, open full screen');
      if (m.w && m.h) ph.style.aspectRatio = `${m.w} / ${m.h}`;
      // one tap opens the viewer, unless a second tap (the heart) follows
      ph.onclick = () => { if (tap.photo || Date.now() - tap.heartAt < 400) return; tap.photo = setTimeout(() => { tap.photo = 0; viewer(m.id); }, 260) as unknown as number; };
      main.appendChild(ph);
      const have = photoCache.get(m.id);
      if (have) setPhoto(ph, have); else if (r.io) r.io.observe(ph); else void showPhoto(ph);
    }
    if (chips.length) {
      const cw = el('div', 'c-chips');
      for (const ch of chips) {
        const b = el('button', 'c-chip' + (ch.mine ? ' mine' : '')); b.type = 'button';
        b.dataset.k = ch.key; b.dataset.n = String(ch.count); b.dataset.e = ch.emoji;
        b.append(glyph(ch.key, 'c-e'));
        const n = el('span', 'c-nw'); n.appendChild(el('span', 'c-n', String(ch.count))); b.appendChild(n);
        b.setAttribute('aria-pressed', String(ch.mine));
        b.setAttribute('aria-label', `${reactLabel(ch.key)} ${ch.count}${ch.mine ? ', yours' : ''}, hold for who reacted`);
        let held = false;
        b.onclick = (e) => { e.stopPropagation(); if (held) { held = false; return; } void toggleReact(m, ch.key); };
        b.addEventListener('contextmenu', (e) => { e.preventDefault(); e.stopPropagation(); void whoSheet(m); });
        longPress(b, () => { held = true; void whoSheet(m); });
        cw.appendChild(b);
      }
      const add = iconBtn(ADD_REACT, 'c-chip c-chip-add', 'Add a reaction');
      add.onclick = (e) => { e.stopPropagation(); void pickerSheet(m); };
      cw.appendChild(add);
      main.appendChild(cw);
    }
  }
  row.append(av, main);
  if (!m.deleted) {
    // double-tap (or double-click) anywhere on the message = your heart
    const heart = () => {
      clearTimeout(tap.photo); tap.photo = 0;
      if (Date.now() - tap.heartAt < 400) return;
      tap.heartAt = Date.now();
      if (mineHas(m, HEART_KEY)) void toggleReact(m, HEART_KEY);
      else if (!r.roles.muted.has(r.me.uid)) { heartPop(row); void toggleReact(m, HEART_KEY); }
    };
    row.addEventListener('dblclick', (e) => { if ((e.target as HTMLElement).closest('.c-chip, .c-more, .c-quote')) return; e.preventDefault(); window.getSelection()?.removeAllRanges(); heart(); });
    let lastTap = 0, tx = 0, ty = 0;
    row.addEventListener('pointerup', (e) => {
      if (e.pointerType === 'mouse' || (e.target as HTMLElement).closest('.c-chip, .c-more, .c-quote')) return;
      const t = e.timeStamp;
      if (t - lastTap < 300 && Math.hypot(e.clientX - tx, e.clientY - ty) < 30) { lastTap = 0; e.preventDefault(); heart(); }
      else { lastTap = t; tx = e.clientX; ty = e.clientY; }
    });
    const more = iconBtn(ICON.more, 'c-more', 'More'); more.onclick = (e) => { e.stopPropagation(); msgSheet(m); };
    row.appendChild(more);
    row.addEventListener('contextmenu', (e) => { e.preventDefault(); msgSheet(m); });
    longPress(row, () => msgSheet(m));
  }
  return row;
}

/** Press and hold (phones): opens after 480 ms unless the finger moves or lifts first. */
function longPress(target: HTMLElement, fire: () => void): void {
  let t = 0, x = 0, y = 0;
  const cancel = () => { clearTimeout(t); t = 0; };
  target.addEventListener('pointerdown', (e) => {
    if (e.pointerType === 'mouse') return;
    x = e.clientX; y = e.clientY;
    cancel();
    t = setTimeout(() => { t = 0; fire(); }, 480) as unknown as number;
  });
  target.addEventListener('pointermove', (e) => { if (t && Math.hypot(e.clientX - x, e.clientY - y) > 10) cancel(); });
  for (const ev of ['pointerup', 'pointercancel', 'pointerleave']) target.addEventListener(ev, cancel);
}

/** Quoted messages already asked for, so a missing one is asked for once. */
const asked = new Set<string>();
async function fetchExtra(id: string): Promise<void> {
  const r = room; if (!r || r.extra.has(id) || asked.has(id)) return;
  asked.add(id);
  try {
    // msgs are only read as a $key window: the one message at or before the id, kept only if it is that id
    const v = await cl().call('GET', 'msgs', undefined, dbQuery({ orderBy: '$key', endAt: id, limitToLast: 1 })) as Record<string, unknown> | null;
    const m = parseMsg(id, v?.[id]);
    if (m && room === r) { r.extra.set(id, m); render(); }
  } catch { /* the quote stays generic */ }
}

async function jumpTo(id: string): Promise<void> {
  const r = room; if (!r) return;
  let x = r.els.get(id);
  for (let i = 0; !x && i < 5 && !r.noOlder; i++) { const oldest = Object.keys(r.msgs).sort()[0]; if (!oldest || id > oldest) break; await loadOlder(); x = r.els.get(id); }
  if (!x) { say('That message is too old to show'); return; }
  x.row.scrollIntoView({ block: 'center', behavior: calm() ? 'auto' : 'smooth' });
  x.row.classList.remove('flash'); void x.row.offsetWidth; x.row.classList.add('flash');
}

async function loadOlder(): Promise<void> {
  const r = room; if (!r || r.noOlder) return;
  const oldest = Object.keys(r.msgs).sort()[0]; if (!oldest) return;
  r.ui.older.disabled = true;
  try {
    const page = (await cl().call('GET', 'msgs', undefined, dbQuery({ orderBy: '$key', endAt: oldest, limitToLast: 101 })) ?? {}) as Record<string, unknown>;
    delete page[oldest];
    const keys = Object.keys(page).sort();
    if (keys.length < 100) r.noOlder = true;
    if (keys.length) {
      const rs = await cl().call('GET', 'reactions', undefined, dbQuery({ orderBy: '$key', startAt: keys[0], endAt: keys[keys.length - 1] })).catch(() => null);
      const h0 = r.ui.list.scrollHeight, top = r.ui.list.scrollTop;
      r.msgs = { ...page, ...r.msgs };
      if (rs && typeof rs === 'object') r.reacts = { ...(rs as Record<string, unknown>), ...r.reacts };
      render();
      r.ui.list.scrollTop = top + (r.ui.list.scrollHeight - h0);
    } else render();
  } catch (e) { say(e instanceof ChatError ? e.message : "Couldn't load older messages"); }
  finally { r.ui.older.disabled = false; }
}

function renderTyping(): void {
  const r = room; if (!r) return;
  const skip = [r.me.uid, ...blocked()];
  r.ui.typing.textContent = typingLine(freshEntries(r.typing, Date.now(), TYPING_FRESH_MS, skip).map(e => e.name));
}
function renderOnline(): void {
  const r = room; if (!r) return;
  const n = Math.max(1, onlineCount(r.online, Date.now()));
  r.ui.online.textContent = `${n} online`;
  r.ui.online.title = freshEntries(r.online, Date.now(), ONLINE_FRESH_MS).map(e => e.name).join(', ');
}
function renderPin(): void {
  const r = room; if (!r) return;
  const p = r.pin;
  r.ui.pin.hidden = !p;
  r.ui.pin.replaceChildren();
  if (!p) return;
  const ico = el('span', 'c-pin-ico'); ico.innerHTML = svg(ICON.pin);
  const body = el('div', 'c-pin-body');
  const who = (p.by && r.nameAt[p.by]?.name) || p.name;
  body.append(el('b', '', `PINNED${who ? ' · ' + who.toUpperCase() : ''}`), el('div', '', p.text));
  r.ui.pin.append(ico, body);
}

// ---------------------------------------------------------------------------------------------------------------
// Writes

function typingTick(): void {
  const r = room; if (!r) return;
  const has = r.ui.input.value.trim().length > 0;
  const now = Date.now();
  if (has && !r.editing && now - r.lastTyping >= TYPING_EVERY_MS) {
    r.lastTyping = now; r.typingSet = true;
    void cl().call('PUT', `typing/${r.me.uid}`, { name: r.me.name, ts: { ".sv": "timestamp" } }).catch(() => {});
  } else if (!has) clearTyping();
}
function clearTyping(): void {
  const r = room; if (!r || !r.typingSet) return;
  r.typingSet = false; r.lastTyping = 0;
  void cl().call('DELETE', `typing/${r.me.uid}`).catch(() => {});
}

function gate(): boolean {
  const r = room!;
  if (r.roles.muted.has(r.me.uid)) { say('You are muted'); return false; }
  const now = Date.now();
  if (now - r.lastSend < SEND_GAP_MS) { say('Slow down a second'); return false; }
  r.lastSend = now;
  return true;
}

async function submit(): Promise<void> {
  const r = room; if (!r) return;
  const text = r.ui.input.value.trim().slice(0, MAX_TEXT);
  if (!text) return;
  if (r.editing) { await saveEdit(r.editing, text); return; }
  if (!gate()) return;
  const body: Record<string, unknown> = { uid: r.me.uid, name: r.me.name, ts: SERVER_TS, text };
  if (r.replyTo) body.re = r.replyTo.id;
  r.ui.input.value = '';
  clearTyping();
  setMode(null, null);
  say('');
  try {
    await cl().call('POST', 'msgs', body);
    r.ui.list.scrollTop = r.ui.list.scrollHeight;
  } catch (e) {
    if (room === r) { r.ui.input.value = text; say(e instanceof ChatError && e.kind === 'denied' ? "Couldn't send, Chat refused that message" : "Couldn't send, check your connection"); }
  }
}

async function saveEdit(m: Msg, text: string): Promise<void> {
  const r = room!;
  setMode(null, null);
  r.ui.input.value = '';
  if (text === m.text) return;
  try {
    // the old text goes to history first, then the message changes
    await cl().call('PUT', `history/${m.id}/${pushId()}`, { text: m.text, ts: SERVER_TS });
    await cl().call('PATCH', `msgs/${m.id}`, { text, edited: SERVER_TS });
    say('');
  } catch (e) { r.ui.input.value = text; say(e instanceof ChatError && e.kind === 'net' ? "Couldn't save the edit, check your connection" : "Couldn't save the edit"); }
}

function setMode(reply: Msg | null, edit: Msg | null): void {
  const r = room; if (!r) return;
  r.replyTo = reply; r.editing = edit;
  r.ui.mode.hidden = !reply && !edit;
  r.ui.mode.replaceChildren();
  if (!reply && !edit) return;
  r.ui.mode.appendChild(el('span', '', reply ? `Replying to ${reply.name}` : 'Editing your message'));
  const x = el('button', 'c-mode-x', '✕'); x.type = 'button'; x.setAttribute('aria-label', reply ? 'Cancel reply' : 'Cancel edit');
  x.onclick = () => { if (r.editing) r.ui.input.value = ''; setMode(null, null); };
  r.ui.mode.appendChild(x);
  r.ui.input.focus();
}

async function toggleReact(m: Msg, key: string): Promise<void> {
  const r = room; if (!r) return;
  const by = (r.reacts[m.id] as Record<string, Record<string, unknown>> | undefined)?.[key];
  const mine = !!by && by[r.me.uid] === true;
  if (!mine && (r.roles.muted.has(r.me.uid))) { say('You are muted'); return; }
  const path = `${m.id}/${key}/${r.me.uid}`;
  if (mine && Object.values(by!).filter(v => v === true).length === 1 && !calm()) {
    // the last one: the chip shrinks out first
    const chip = r.els.get(m.id)?.row.querySelector<HTMLElement>(`.c-chip[data-k="${key}"]`);
    if (chip) { chip.classList.add('gone'); await new Promise(ok => setTimeout(ok, 170)); if (room !== r) return; }
  }
  if (!mine) { r.myAdd = { id: m.id, key }; set(USAGE_KEY, saveUsage(bumpUsage(parseUsage(get(USAGE_KEY)), key, Date.now()))); }
  const before = r.reacts;
  r.reacts = applySse(r.reacts, 'put', '/' + path, mine ? null : true);
  render();
  try { await cl().call(mine ? 'DELETE' : 'PUT', `reactions/${path}`, mine ? undefined : true); }
  catch { if (room === r) { r.reacts = before; render(); say("Couldn't react, check your connection"); } }
}

function mineHas(m: Msg, key: string): boolean {
  const r = room; if (!r) return false;
  return (r.reacts[m.id] as Record<string, Record<string, unknown>> | undefined)?.[key]?.[r.me.uid] === true;
}

const favs = (): string[] => { try { const v = JSON.parse(get(FAV_KEY) ?? '[]'); return Array.isArray(v) ? v.filter((k): k is string => typeof k === 'string' && isReactKey(k)) : []; } catch { return []; } };

// ---------------------------------------------------------------------------------------------------------------
// Picture (sprite) reactions: the Wardrive Go catalog, loaded on first use like the emoji table

const RX_DIR = 'assets/rx/';
/** The picture catalog by key once loaded (null before), and in picker order. */
let sprites: Map<string, SpriteEntry> | null = null;
let spriteList: SpriteEntry[] = [];
let spriteLoad: Promise<SpriteEntry[]> | null = null;
function loadSprites(): Promise<SpriteEntry[]> {
  spriteLoad ??= fetch('assets/reactions.json').then(r => (r.ok ? r.json() : Promise.reject(new Error(String(r.status)))))
    .then((raw: unknown) => {
      spriteList = parseSprites(raw);
      sprites = new Map(spriteList.map(x => [x.k, x]));
      // pictures drawn before the catalog arrived get their image now, and chips redraw (unknown keys drop out)
      document.querySelectorAll<HTMLImageElement>('img.c-sp[data-k]:not([src])').forEach(i => fillSprite(i, i.dataset.k!));
      if (room) render(true);
      return spriteList;
    })
    .catch((e) => { spriteLoad = null; throw e; });
  return spriteLoad;
}
/** A picture key the catalog has (every picture key counts until the catalog loads, so nothing flickers out). */
const spriteKnown = (key: string) => !isSpriteKey(key) || !sprites || sprites.has(key);
/** The picture's name, or the emoji itself, for labels. */
const reactLabel = (key: string) => (isSpriteKey(key) ? sprites?.get(key)?.n ?? 'reaction' : reactionEmoji(key) ?? '');
function fillSprite(img: HTMLImageElement, key: string): void {
  const x = sprites?.get(key); if (!x) return;
  img.src = RX_DIR + x.img; img.alt = x.n;
}
/** A reaction drawn at emoji size: the emoji as text, or the picture as an img (GIFs animate) inside the same span. */
function glyph(key: string, cls: string, lazy = false): HTMLSpanElement {
  if (!isSpriteKey(key)) return el('span', cls, reactionEmoji(key) ?? '');
  const s = el('span', cls);
  const img = el('img', 'c-sp'); img.dataset.k = key; img.alt = ''; img.draggable = false; img.decoding = 'async';
  if (lazy) img.loading = 'lazy';
  fillSprite(img, key);
  s.appendChild(img);
  return s;
}

/** One emoji button for the quick strip or the picker; long-press or right-click stars it (picker only). */
function emojiBtn(m: Msg | null, key: string, cls: string, close: () => void, starable: boolean, pick?: (key: string) => void): HTMLButtonElement | null {
  if (isSpriteKey(key) ? !spriteKnown(key) : !reactionEmoji(key)) return null;
  const mine = m ? mineHas(m, key) : false;
  const b = el('button', cls + (mine ? ' mine' : '')); b.type = 'button'; b.setAttribute('aria-pressed', String(mine));
  b.appendChild(glyph(key, 'c-g', cls === 'c-pick'));
  if (isSpriteKey(key)) { b.setAttribute('aria-label', reactLabel(key)); b.title = reactLabel(key); }
  let held = false;
  b.onclick = () => { if (held) { held = false; return; } close(); if (pick) pick(key); else if (m) void toggleReact(m, key); };
  if (starable) {
    const star = () => {
      const was = favs().includes(key);
      set(FAV_KEY, JSON.stringify(toggleFav(favs(), key)));
      b.classList.toggle('fav', !was);
      say(was ? 'Removed from favorites' : 'Added to favorites');
    };
    if (favs().includes(key)) b.classList.add('fav');
    b.addEventListener('contextmenu', (ev) => { ev.preventDefault(); star(); });
    longPress(b, () => { held = true; star(); });
  }
  return b;
}

let emojiTable: Promise<{ cats: string[]; emoji: EmojiEntry[] }> | null = null;
function loadEmoji(): Promise<{ cats: string[]; emoji: EmojiEntry[] }> {
  emojiTable ??= fetch('assets/emoji.json').then(r => (r.ok ? r.json() : Promise.reject(new Error(String(r.status)))))
    .catch((e) => { emojiTable = null; throw e; });
  return emojiTable;
}

/** The full picker: search, then FAVORITES, FREQUENTLY USED, MAYHEM and the Unicode groups. */
async function pickerSheet(m: Msg | null, pick?: (key: string) => void): Promise<void> {
  const r = room; if (!r) return;
  const { panel, close } = sheet();
  panel.classList.add('c-picker');
  if (m) r.els.get(m.id)?.row.classList.add('sel');
  const search = el('input', 'c-pick-search'); search.type = 'search'; search.placeholder = 'Search emoji'; search.setAttribute('aria-label', 'Search emoji');
  search.autocomplete = 'off'; search.spellcheck = false;
  const body = el('div', 'c-pick-body');
  panel.append(search, body);
  const section = (title: string, keys: string[]) => {
    const btns = keys.map(k => emojiBtn(m, k, 'c-pick', close, true, pick)).filter((b): b is HTMLButtonElement => !!b);
    if (!btns.length) return;
    body.appendChild(el('div', 'c-sheet-label', title));
    const g = el('div', 'c-pick-grid'); g.append(...btns); body.appendChild(g);
  };
  const keyOf = (e: string) => reactionKey(e);
  const fill = (table: { cats: string[]; emoji: EmojiEntry[] } | null) => {
    body.replaceChildren();
    const q = search.value.trim();
    if (q) {
      // pictures first (by name and search words), then emoji
      const hits = [...searchSprites(spriteList, q).map(x => x.k), ...(table ? searchEmoji(table.emoji, q).map(x => keyOf(x.e)).filter((k): k is string => !!k) : [])];
      if (!hits.length) body.appendChild(el('div', 'c-pick-none', table ? 'No emoji found' : "Couldn't load the emoji list"));
      else section('RESULTS', hits);
      return;
    }
    section('FAVORITES', favs());
    section('FREQUENTLY USED', parseUsage(get(USAGE_KEY)).slice(0, FREQUENT_MAX).map(u => u.key));
    section('MAYHEM', MAYHEM_REACTS.map(keyOf).filter((k): k is string => !!k));
    section('TPP', spriteList.map(x => x.k));
    if (!table) { body.appendChild(el('div', 'c-pick-none', 'Loading more emoji')); return; }
    table.cats.forEach((cat, i) => section(cat.toUpperCase(), table.emoji.filter(x => x.c === i).map(x => keyOf(x.e)).filter((k): k is string => !!k)));
  };
  let table: { cats: string[]; emoji: EmojiEntry[] } | null = null;
  fill(null);
  search.oninput = () => fill(table);
  // the picture catalog may still be on its way: redraw when it lands (unless the emoji table redraws first)
  if (!sprites) void loadSprites().then(() => { if (panel.isConnected) fill(table); }).catch(() => undefined);
  try { table = await loadEmoji(); if (panel.isConnected) fill(table); }
  catch { if (panel.isConnected && !search.value) body.querySelector('.c-pick-none')?.replaceWith(el('div', 'c-pick-none', "Couldn't load the full emoji list, check your connection")); }
}

/** Who reacted: each emoji with its count, then the names ("You" for you). */
async function whoSheet(m: Msg): Promise<void> {
  const r = room; if (!r) return;
  const byKey = (r.reacts[m.id] ?? {}) as Record<string, Record<string, unknown>>;
  const chips = reactionChips(byKey, r.me.uid);
  if (!chips.length) return;
  const { panel } = sheet();
  r.els.get(m.id)?.row.classList.add('sel');
  panel.appendChild(el('div', 'c-sheet-label', 'WHO REACTED'));
  const lists: [string[], HTMLElement][] = [];
  for (const c of chips) {
    const sec = el('div', 'c-who');
    const head = el('div', 'c-who-head');
    head.append(glyph(c.key, 'c-who-e'), el('span', 'c-who-n', String(c.count)));
    const names = el('div', 'c-who-names');
    sec.append(head, names); panel.appendChild(sec);
    const uids = Object.keys(byKey[c.key] ?? {}).filter(u => byKey[c.key][u] === true);
    // you first, then the others
    uids.sort((a, b) => (a === r.me.uid ? -1 : b === r.me.uid ? 1 : 0));
    lists.push([uids, names]);
  }
  const draw = () => {
    for (const [uids, box] of lists) {
      box.replaceChildren(...uids.map(u => {
        const nm = u === r.me.uid ? 'You' : r.nameAt[u]?.name || r.names.get(u) || 'someone';
        const s = el('span', 'c-who-name', nm); s.style.setProperty('--h', String(avatarHue(u))); return s;
      }));
    }
  };
  draw();
  const unknown = [...new Set(lists.flatMap(([u]) => u))].filter(u => u !== r.me.uid && !r.nameAt[u] && !r.names.has(u));
  await Promise.all(unknown.slice(0, 60).map(async (u) => {
    try { const n = await cl().call('GET', `users/${u}/name`); r.names.set(u, typeof n === 'string' ? n : ''); } catch { /* stays "someone" */ }
  }));
  if (panel.isConnected) draw();
}

async function markDeleted(m: Msg): Promise<void> {
  try { await cl().call('PATCH', `msgs/${m.id}`, { deleted: true, deletedAt: SERVER_TS, deletedBy: room!.me.uid }); }
  catch { say("Couldn't delete that message"); return; }
  // Best effort: clear the text and remove the photo so a deleted message leaves nothing readable in the database (the
  // img/w/h flags carry no content). Works once the matching rules are live; quietly rejected before that, and the
  // message is still marked deleted either way.
  void cl().call('PATCH', `msgs/${m.id}`, { text: null }).catch(() => { /* rules not live yet */ });
  if (m.img) void cl().call('DELETE', `images/${m.id}`).catch(() => { /* already gone or not permitted yet */ });
  photoCache.delete(m.id);
}

async function setFlag(node: 'muted' | 'banned' | 'admins', uid: string, on: boolean, done: string): Promise<void> {
  try {
    await cl().call(on ? 'PUT' : 'DELETE', `${node}/${uid}`, on ? true : undefined);
    const r = room; if (r) { const s = r.roles[node === 'admins' ? 'admins' : node]; if (on) s.add(uid); else s.delete(uid); applyMuted(); render(); }
    say(done);
  } catch { say("Couldn't change that, check your connection"); }
}

// ---------------------------------------------------------------------------------------------------------------
// Photos

const photoCache = new Map<string, string>();
const photoLoading = new Map<string, Promise<string | null>>();

function idb(): Promise<IDBDatabase | null> {
  return new Promise((ok) => {
    try {
      const q = indexedDB.open('mm-chat', 1);
      q.onupgradeneeded = () => q.result.createObjectStore('img');
      q.onsuccess = () => ok(q.result); q.onerror = () => ok(null);
    } catch { ok(null); }
  });
}
async function diskGet(id: string): Promise<string | null> {
  const db = await idb(); if (!db) return null;
  return new Promise((ok) => {
    try { const q = db.transaction('img').objectStore('img').get(id); q.onsuccess = () => ok(typeof q.result === 'string' ? q.result : null); q.onerror = () => ok(null); }
    catch { ok(null); }
  });
}
async function diskPut(id: string, data: string): Promise<void> {
  const db = await idb(); if (!db) return;
  try { db.transaction('img', 'readwrite').objectStore('img').put(data, id); } catch { /* full or blocked */ }
}

/** A photo's bytes, loaded at most once per viewer (memory, then this device, then the database). */
function photoData(id: string): Promise<string | null> {
  const have = photoCache.get(id);
  if (have) return Promise.resolve(have);
  let p = photoLoading.get(id);
  if (!p) {
    p = (async () => {
      let d = await diskGet(id);
      if (!d) {
        const v = await cl().call('GET', `images/${id}`).catch(() => null) as { data?: unknown } | null;
        if (v && typeof v.data === 'string') { d = v.data; void diskPut(id, d); }
      }
      if (d) photoCache.set(id, d);
      photoLoading.delete(id);
      return d;
    })();
    photoLoading.set(id, p);
  }
  return p;
}
function setPhoto(ph: HTMLElement, data: string): void {
  if (ph.querySelector('img')) return;
  const img = el('img'); img.alt = ''; img.src = `data:image/jpeg;base64,${data}`;
  ph.appendChild(img);
}
async function showPhoto(ph: HTMLElement): Promise<void> {
  const id = ph.dataset.id; if (!id) return;
  const d = await photoData(id);
  if (d) setPhoto(ph, d); else ph.classList.add('fail');
}

function today(): string { const d = new Date(); return `${d.getFullYear()}-${d.getMonth() + 1}-${d.getDate()}`; }

async function sendPhoto(f: File): Promise<void> {
  const r = room; if (!r) return;
  const quota = photoQuota(get(PHOTO_KEY), today());
  if (quota.n >= PHOTOS_PER_DAY) { say(`That's ${PHOTOS_PER_DAY} photos today, try again tomorrow`); return; }
  if (!gate()) return;
  say('Getting the photo ready…');
  try {
    const bmp = await createImageBitmap(f);
    const cv = document.createElement('canvas');
    const encode = (w: number, h: number, q: number) => new Promise<Blob>((ok, bad) => {
      cv.width = w; cv.height = h;
      const g = cv.getContext('2d')!;
      g.fillStyle = '#ffffff'; g.fillRect(0, 0, w, h); // transparent parts turn white, as JPEG has no alpha
      g.drawImage(bmp, 0, 0, w, h);
      cv.toBlob(b => (b ? ok(b) : bad(new Error('encode'))), 'image/jpeg', q);
    });
    const fit = await fitPhoto(bmp.width, bmp.height, encode);
    bmp.close();
    if (!fit) { say("That photo can't be made small enough"); return; }
    const data = await new Promise<string>((ok, bad) => {
      const fr = new FileReader();
      fr.onload = () => ok(String(fr.result).replace(/^data:[^,]*,/, '')); fr.onerror = () => bad(fr.error);
      fr.readAsDataURL(fit.blob);
    });
    const id = pushId();
    const caption = r.ui.input.value.trim().slice(0, MAX_TEXT);
    // the image first, then the message that points at it
    await cl().call('PUT', `images/${id}`, { uid: r.me.uid, data, w: fit.w, h: fit.h, ts: SERVER_TS });
    const body: Record<string, unknown> = { uid: r.me.uid, name: r.me.name, ts: SERVER_TS, img: true, w: fit.w, h: fit.h };
    if (caption && !r.editing) { body.text = caption; r.ui.input.value = ''; clearTyping(); }
    if (r.replyTo) body.re = r.replyTo.id;
    await cl().call('PUT', `msgs/${id}`, body);
    photoCache.set(id, data); void diskPut(id, data);
    set(PHOTO_KEY, JSON.stringify({ day: quota.day, n: quota.n + 1 }));
    if (!r.editing) setMode(null, null);
    if (room === r) { say(''); r.ui.list.scrollTop = r.ui.list.scrollHeight; }
  } catch (e) {
    say(e instanceof ChatError && e.kind === 'net' ? "Couldn't send the photo, check your connection" : e instanceof ChatError ? "Couldn't send the photo, Chat refused it" : "Couldn't read that photo");
  }
}

function viewer(id: string): void {
  const data = photoCache.get(id); if (!data || !card) return;
  const v = el('div', 'c-viewer c-layer'); v.setAttribute('role', 'dialog'); v.setAttribute('aria-label', 'Photo');
  const img = el('img'); img.src = `data:image/jpeg;base64,${data}`; img.alt = 'Photo';
  const x = iconBtn(ICON.close, 'c-viewer-x', 'Close photo');
  v.append(img, x);
  v.onclick = () => v.remove();
  card.appendChild(v);
}

// ---------------------------------------------------------------------------------------------------------------
// Sheets

function closeTopSheet(): boolean {
  const layers = card?.querySelectorAll('.c-layer');
  const top = layers?.[layers.length - 1];
  if (top) { top.remove(); document.querySelector('.c-msg.sel')?.classList.remove('sel'); return true; }
  return false;
}

function sheet(): { wrap: HTMLElement; panel: HTMLElement; close: () => void } {
  closeTopSheet();
  const wrap = el('div', 'c-sheet c-layer');
  const panel = el('div', 'c-sheet-panel'); panel.setAttribute('role', 'dialog');
  panel.appendChild(el('div', 'c-grab'));
  wrap.appendChild(panel);
  const close = () => { wrap.remove(); card?.querySelector('.c-msg.sel')?.classList.remove('sel'); };
  wrap.onclick = (e) => { if (e.target === wrap) close(); };
  // a swipe down on the sheet closes it too
  let y0 = -1;
  panel.addEventListener('pointerdown', (e) => { y0 = e.clientY; });
  panel.addEventListener('pointerup', (e) => { if (y0 >= 0 && e.clientY - y0 > 70) close(); y0 = -1; });
  card!.appendChild(wrap);
  return { wrap, panel, close };
}

function row(panel: HTMLElement, icon: string, label: string, fn: () => void, danger = false): HTMLButtonElement {
  const b = el('button', 'c-act' + (danger ? ' danger' : '')); b.type = 'button';
  b.innerHTML = svg(icon); b.append(label);
  b.onclick = fn;
  panel.appendChild(b);
  return b;
}

function confirmSheet(text: string, ok: string): Promise<boolean> {
  return new Promise((res) => {
    const { panel, close, wrap } = sheet();
    panel.appendChild(el('p', 'c-confirm', text));
    const btns = el('div', 'c-confirm-btns');
    const no = el('button', 'tog', 'CANCEL'); no.type = 'button';
    const yes = el('button', 'tog c-danger', ok); yes.type = 'button';
    btns.append(no, yes); panel.appendChild(btns);
    let done = false;
    const finish = (v: boolean) => { if (done) return; done = true; close(); res(v); };
    no.onclick = () => finish(false); yes.onclick = () => finish(true);
    new MutationObserver((_, o) => { if (!wrap.isConnected) { o.disconnect(); finish(false); } }).observe(card!, { childList: true });
    yes.focus();
  });
}

const LABEL: Record<Action, (n: string) => string> = {
  reply: () => 'Reply', copy: () => 'Copy', edit: () => 'Edit', delete: () => 'Delete', block: n => `Block ${n}`, report: () => 'Report',
  mute: n => `Mute ${n}`, unmute: n => `Unmute ${n}`, ban: n => `Ban ${n}`, mod: () => 'Make mod', unmod: () => 'Remove mod', pin: () => 'Pin',
};
const ACT_ICON: Record<Action, string> = {
  reply: ICON.reply, copy: ICON.copy, edit: ICON.edit, delete: ICON.trash, block: ICON.block, report: ICON.flag,
  mute: ICON.mute, unmute: ICON.mute, ban: ICON.ban, mod: ICON.mod, unmod: ICON.mod, pin: ICON.pin,
};

function msgSheet(m: Msg): void {
  const r = room; if (!r) return;
  const { panel, close } = sheet();
  r.els.get(m.id)?.row.classList.add('sel');
  panel.appendChild(el('div', 'c-sheet-label', 'REACT'));
  const grid = el('div', 'c-react-grid');
  for (const key of quickStrip(favs(), parseUsage(get(USAGE_KEY)))) {
    const b = emojiBtn(m, key, 'c-react', close, false);
    if (b) grid.appendChild(b);
  }
  const more = iconBtn(ICON.plus, 'c-react c-react-more', 'More emoji');
  more.onclick = () => { close(); void pickerSheet(m); };
  grid.appendChild(more);
  panel.appendChild(grid);
  const acts = el('div', 'c-acts');
  if (reactionChips(r.reacts[m.id] as Record<string, Record<string, unknown>> | undefined, r.me.uid).length) {
    row(acts, ADD_REACT, 'See who reacted', () => { close(); void whoSheet(m); });
  }
  for (const a of actionsFor(m, r.me.uid, r.roles)) {
    const danger = a === 'delete' || a === 'report' || a === 'ban';
    row(acts, ACT_ICON[a], LABEL[a](m.name), () => { close(); void act(a, m); }, danger);
  }
  const staff = r.roles.owners.has(r.me.uid) || r.roles.admins.has(r.me.uid);
  if (staff && m.uid !== r.me.uid && !r.roles.owners.has(m.uid) && avMem.get(m.uid)) {
    row(acts, ICON.user, 'Remove avatar', () => { close(); void clearAvatar(m.uid); }, true);
  }
  panel.appendChild(acts);
}

async function act(a: Action, m: Msg): Promise<void> {
  const r = room; if (!r) return;
  switch (a) {
    case 'reply': setMode(m, null); break;
    case 'copy':
      try { await navigator.clipboard.writeText(m.text); say('Copied'); } catch { say("Couldn't copy"); }
      break;
    case 'edit': setMode(null, m); r.ui.input.value = m.text; break;
    case 'delete':
      if (await confirmSheet(m.uid === r.me.uid ? 'Delete this message?' : `Delete this message from ${m.name}?`, 'DELETE')) await markDeleted(m);
      break;
    case 'block':
      if (await confirmSheet(`Block ${m.name}? Their messages are hidden on this device.`, 'BLOCK')) {
        const b = blocked(); b.add(m.uid); set(BLOCK_KEY, JSON.stringify([...b])); render(); renderTyping(); say(`${m.name} is blocked`);
      }
      break;
    case 'report':
      if (await confirmSheet(`Report this message from ${m.name}?`, 'REPORT')) {
        try {
          await cl().call('PUT', `reports/${pushId()}`, { msg: m.id, uid: m.uid, name: m.name.slice(0, 24), text: m.text.slice(0, 500), by: r.me.uid, ts: SERVER_TS });
          say('Reported, thanks');
        } catch { say("Couldn't send the report, check your connection"); }
      }
      break;
    case 'mute': if (await confirmSheet(`Mute ${m.name}? They can read but not post.`, 'MUTE')) await setFlag('muted', m.uid, true, `${m.name} is muted`); break;
    case 'unmute': await setFlag('muted', m.uid, false, `${m.name} can post again`); break;
    case 'ban': if (await confirmSheet(`Ban ${m.name}? They can't use Chat at all.`, 'BAN')) await setFlag('banned', m.uid, true, `${m.name} is banned`); break;
    case 'mod': if (await confirmSheet(`Make ${m.name} a mod?`, 'MAKE MOD')) await setFlag('admins', m.uid, true, `${m.name} is a mod`); break;
    case 'unmod': if (await confirmSheet(`Remove ${m.name} as a mod?`, 'REMOVE')) await setFlag('admins', m.uid, false, `${m.name} is no longer a mod`); break;
    case 'pin':
      if (await confirmSheet('Pin this message for everyone?', 'PIN')) {
        try { await cl().call('PUT', 'pin', { text: m.text.slice(0, 300), by: r.me.uid, name: m.name.slice(0, 24), ts: SERVER_TS }); say('Pinned'); }
        catch { say("Couldn't pin that message"); }
      }
      break;
  }
}

function pinSheet(): void {
  const r = room; if (!r || !r.pin) return;
  const { panel, close } = sheet();
  row(panel, ICON.pin, 'Unpin', async () => {
    close();
    if (!(await confirmSheet('Unpin this message for everyone?', 'UNPIN'))) return;
    try { await cl().call('DELETE', 'pin'); say('Unpinned'); } catch { say("Couldn't unpin"); }
  }, true);
}

function meSheet(): void {
  const r = room; if (!r) return;
  const { panel, close } = sheet();
  panel.appendChild(el('div', 'c-sheet-label', `YOU ARE ${r.me.name.toUpperCase()}`));
  linkedRow(panel);
  const acts = el('div', 'c-acts');
  row(acts, ICON.user, 'Change avatar', () => { close(); avatarSheet(); });
  row(acts, ICON.edit, 'Change name', () => { close(); nameSheet(); });
  const b = blocked();
  if (b.size) row(acts, ICON.block, `Unblock everyone (${b.size})`, () => { close(); set(BLOCK_KEY, '[]'); render(); say('Nobody is blocked now'); });
  row(acts, ICON.out, 'Sign out', () => { close(); void signOut(); });
  row(acts, ICON.trash, 'Delete account', () => { close(); void deleteAccount(); }, true);
  panel.appendChild(acts);
}

/**
 * LINKED with the providers on this account, and a Link button for each one not linked yet. A button runs that
 * provider's own sign-in flow (the same one the sign-in screen uses) and links its id token to this uid.
 */
const LINK_FAIL = 'Could not link, try again';
function linkedRow(panel: HTMLElement): void {
  const c = cl(); if (!c.auth) return;
  const box = el('div', 'c-linked');
  const line = el('div', 'c-linked-row');
  const val = el('span', 'c-linked-val', PROVIDER_NAME[c.auth.src]);
  line.append(el('span', 'c-sheet-label', 'LINKED'), val);
  const btns = el('div', 'c-link-btns');
  const slot = el('div', 'gsi-slot'); slot.id = 'gsi-link-slot'; slot.hidden = true;
  const status = el('div', 'cstatus c-link-status');
  box.append(line, btns, slot, status);
  panel.appendChild(box);
  const ready = signInReady(CHAT_CONFIG);
  const tell = (t: string) => { status.textContent = t; if (t) say(t); };
  const fill = (ps: Provider[]) => {
    val.textContent = linkedLabel(ps);
    btns.replaceChildren();
    for (const { provider, label } of linkButtons(ps)) {
      const b = el('button', `cbtn cbtn-sm cbtn-${provider}`); b.type = 'button';
      b.innerHTML = provider === 'apple' ? APPLE_LOGO : GOOGLE_LOGO; b.append(label);
      b.disabled = !ready[provider];
      // the sign-in script loads now, so the tap opens the popup right away
      if (ready[provider]) void loadScript(provider === 'apple' ? APPLE_SRC : GSI_SRC).catch(() => {});
      b.onclick = () => void (provider === 'apple' ? signInApple(b, linkWith, tell, LINK_FAIL) : signInGoogle(b, linkWith, tell, 'gsi-link-slot', LINK_FAIL));
      btns.appendChild(b);
    }
  };
  let known: Provider[] = [c.auth.src];
  const lookup = async () => {
    // merged, so a lookup that lags right after a link never takes a linked provider back off the row
    try { const got = await c.providers(); known = [...got, ...known.filter(p => !got.includes(p))]; } catch { /* keep what is known */ }
    if (box.isConnected) fill(known);
  };
  const linkWith: TokenFn = async (p, idToken, raw) => {
    tell('Linking…');
    try {
      await c.link(p, idToken, raw);
      slot.hidden = true; slot.replaceChildren();
      known = known.includes(p) ? known : [...known, p];
      fill(known);
      tell(linkedText(p));
      void lookup();
    } catch (e) {
      tell(e instanceof ChatError ? e.message : LINK_FAIL);
    }
  };
  void lookup();
}

function nameSheet(): void {
  const r = room; if (!r) return;
  const { panel, close } = sheet();
  const box = el('div', 'cname-box');
  const lab = el('label', '', 'YOUR CHAT NAME'); lab.htmlFor = 'cname2';
  const inp = el('input'); inp.id = 'cname2'; inp.maxLength = 24; inp.value = r.me.name; inp.autocomplete = 'off'; inp.spellcheck = false;
  inp.setAttribute('autocapitalize', 'off');
  const chk = el('div', 'cname-check');
  const save = el('button', 'cbtn cbtn-join', 'SAVE'); save.type = 'button'; save.disabled = true;
  box.append(lab, inp, chk, el('div', 'cname-note', 'Others only see this name. Your email and real name are never shown.'), save);
  panel.appendChild(box);
  inp.oninput = () => liveCheck(inp.value.trim(), chk, ok => { save.disabled = !ok; }, r.me.name);
  const go = async () => {
    save.disabled = true;
    const old = r.me.name, name = inp.value.trim();
    if (await claimName(name, old)) {
      close();
      r.ui.meBtn.textContent = name; render(); repaintAvatars(r.me.uid);
      void cl().call('PUT', `online/${r.me.uid}`, { name, ts: { ".sv": "timestamp" } }).catch(() => {});
      say(`You are ${name} now`);
    } else { chk.textContent = "Couldn't save that name, try another"; chk.className = 'cname-check bad'; }
  };
  save.onclick = () => void go();
  inp.onkeydown = (e) => { if (e.key === 'Enter' && !save.disabled) void go(); };
  inp.focus(); inp.select();
}

/** From my sheet in the room, or from the sign-in screen before a chat name is picked. */
async function deleteAccount(): Promise<void> {
  const c = cl(), r = room; if (!c.auth) return;
  if (!(await confirmSheet('Delete your chat account? Your messages are removed and your name is freed.', 'DELETE'))) return;
  const tell = r ? say : signSay;
  const uid = c.auth.uid;
  tell('Deleting your account…');
  try {
    // off the sign-in screen the name is read first, so an account whose profile failed to load is still cleaned up
    const name = r ? r.me.name : ((await c.call('GET', `users/${uid}`)) as { name?: unknown } | null)?.name;
    const cleanup = accountCleanupPatch(uid, typeof name === 'string' ? name : null);
    if (cleanup) await cleanupMine(c, uid, cleanup);
    leaveRoom();
    await c.deleteAccount();
    c.signOutLocal();
    set(READ_KEY, '');
    set('mm.chat.wantname', '');
    setDot(false);
    iAmOwner = false;
    showSignIn('Your chat account is deleted');
  } catch (e) {
    tell(e instanceof ChatError && e.kind === 'net' ? "Couldn't delete your account, check your connection" : "Couldn't delete your account, try again");
  }
}

/** My messages marked deleted, then my name, presence and typing freed. */
async function cleanupMine(c: ChatClient, uid: string, cleanup: Record<string, null>): Promise<void> {
  const mine = (await c.call('GET', 'msgs', undefined, dbQuery({ orderBy: 'uid', equalTo: uid })) ?? {}) as Record<string, { deleted?: unknown; img?: unknown }>;
  const ids = Object.keys(mine).filter(id => mine[id]?.deleted !== true);
  for (let i = 0; i < ids.length; i += 150) {
    const p: Record<string, unknown> = {};
    for (const id of ids.slice(i, i + 150)) { p[`msgs/${id}/deleted`] = true; p[`msgs/${id}/deletedAt`] = SERVER_TS; p[`msgs/${id}/deletedBy`] = uid; }
    await c.call('PATCH', '', p);
  }
  // Best effort: also clear the text and remove the photo of every message of mine, so deleting the account really
  // removes them as the privacy page says. Works once the matching rules are live; quietly skipped before that.
  const all = Object.keys(mine);
  for (let i = 0; i < all.length; i += 150) {
    const p: Record<string, null> = {};
    for (const id of all.slice(i, i + 150)) { p[`msgs/${id}/text`] = null; if (mine[id]?.img) p[`images/${id}`] = null; }
    await c.call('PATCH', '', p).catch(() => { /* rules not live yet */ });
  }
  await c.call('PATCH', '', cleanup);
}

// ---------------------------------------------------------------------------------------------------------------
// The sign-in libraries' shapes (only what is used)

interface GoogleId {
  accounts?: {
    id?: {
      initialize(o: { client_id: string; callback: (r: { credential?: string }) => void; auto_select?: boolean; use_fedcm_for_prompt?: boolean; itp_support?: boolean }): void;
      prompt(cb?: (n: { isNotDisplayed?: () => boolean; isSkippedMoment?: () => boolean }) => void): void;
      renderButton(el: HTMLElement, o: Record<string, unknown>): void;
    };
  };
}
interface AppleIdApi {
  auth: {
    init(o: { clientId: string; redirectURI: string; state: string; nonce: string; usePopup: boolean }): void;
    signIn(): Promise<{ authorization: { id_token?: string; state?: string } }>;
  };
}
