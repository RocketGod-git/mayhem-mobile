/**
 * Mayhem Chat screens: the sign-in screen, the room, the long-press sheet, the name sheet and the photo viewer.
 * Everything is built here when Chat opens; Google Identity Services and Sign in with Apple JS load only then.
 * Text from other people is always set with textContent, never as markup.
 */
import {
  ChatClient, ChatError, QUICK_REACTS, SERVER_TS, ONLINE_EVERY_MS, ONLINE_FRESH_MS, TYPING_EVERY_MS, TYPING_FRESH_MS, MAX_TEXT, PHOTOS_PER_DAY,
  actionsFor, applyMsgs, applySse, avatarHue, checkName, claimPatch, dbQuery, firstEmoji, fitPhoto, freshEntries, handleKey, isUnread,
  mentionParts, onlineCount, parseMsg, photoQuota, pushId, randomNonce, reactionChips, reactionKey, sha256hex, signInReady, typingLine,
  PROVIDER_NAME, accountCleanupPatch, linkButtons, linkedLabel, linkedText,
  type Action, type Msg, type Provider, type Roles,
} from './chat.js';
import { CHAT_CONFIG } from './chat-config.js';

const READ_KEY = 'mm.chat.read', BLOCK_KEY = 'mm.chat.blocked', PHOTO_KEY = 'mm.chat.photos';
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
    if (room) room.me.name = name;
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
  pin: { text: string; name: string } | null;
  roles: Roles;
  noOlder: boolean;
  replyTo: Msg | null;
  editing: Msg | null;
  lastSend: number;
  lastTyping: number;
  typingSet: boolean;
  els: Map<string, { el: HTMLElement; sig: string }>;
  ui: {
    list: HTMLElement; msgs: HTMLElement; older: HTMLButtonElement; pin: HTMLElement; online: HTMLElement; meBtn: HTMLButtonElement;
    typing: HTMLElement; status: HTMLElement; mode: HTMLElement; input: HTMLInputElement; send: HTMLButtonElement; plus: HTMLButtonElement; file: HTMLInputElement;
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
  card!.append(bar, pin, list, typing, status, mode, compose);

  room = {
    me: { uid, name }, stops: [], timers: [], msgs: {}, extra: new Map(), reacts: {}, typing: {}, online: {}, pin: null, roles,
    noOlder: false, replyTo: null, editing: null, lastSend: 0, lastTyping: 0, typingSet: false, els: new Map(),
    ui: { list, msgs, older, pin, online, meBtn, typing, status, mode, input, send, plus, file }, io: null, first: true,
  };
  const r = room;
  r.io = 'IntersectionObserver' in window ? new IntersectionObserver((es) => {
    for (const e of es) if (e.isIntersecting) { r.io?.unobserve(e.target); void showPhoto(e.target as HTMLElement); }
  }, { root: list, rootMargin: '300px' }) : null;

  meBtn.onclick = () => meSheet();
  send.onclick = () => void submit();
  input.onkeydown = (e) => { if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); void submit(); } };
  input.oninput = () => typingTick();
  plus.onclick = () => file.click();
  file.onchange = () => { const f = file.files?.[0]; file.value = ''; if (f) void sendPhoto(f); };
  older.onclick = () => void loadOlder();
  list.addEventListener('scroll', () => { if (atBottom()) markRead(newestKey()); }, { passive: true });
  pin.addEventListener('contextmenu', (e) => { if (r.roles.owners.has(r.me.uid)) { e.preventDefault(); pinSheet(); } });
  longPress(pin, () => { if (r.roles.owners.has(r.me.uid)) pinSheet(); });
  applyMuted();

  const c = cl();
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
        r.reacts = applySse(r.reacts, e2, p2, d2); render();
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
    r.pin = typeof pinTree.text === 'string' ? { text: pinTree.text, name: typeof pinTree.name === 'string' ? pinTree.name : '' } : null;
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
  return out.sort((a, b) => (a.id < b.id ? -1 : 1));
}

function findMsg(id: string): Msg | null {
  const r = room; if (!r) return null;
  return parseMsg(id, r.msgs[id]) ?? r.extra.get(id) ?? null;
}

/** Brings the message list up to date, keeping each unchanged message's element. */
function render(): void {
  const r = room; if (!r) return;
  const stick = atBottom();
  const block = blocked();
  const ms = allMsgs().filter(m => !block.has(m.uid));
  r.ui.older.hidden = r.noOlder || ms.length === 0;
  const want = new Set(ms.map(m => m.id));
  for (const [id, x] of r.els) if (!want.has(id)) { x.el.remove(); r.els.delete(id); }
  let prev: HTMLElement | null = null;
  for (const m of ms) {
    const chips = m.deleted ? [] : reactionChips(r.reacts[m.id] as Record<string, Record<string, unknown>> | undefined, r.me.uid);
    const quoted = m.re ? findMsg(m.re) : null;
    const sig = JSON.stringify([m, chips, quoted && [quoted.name, quoted.text, quoted.img, quoted.deleted], r.roles.owners.has(m.uid), r.roles.admins.has(m.uid), r.me.name]);
    let x = r.els.get(m.id);
    if (!x || x.sig !== sig) {
      const e = msgEl(m, chips, quoted);
      if (x) x.el.replaceWith(e);
      x = { el: e, sig }; r.els.set(m.id, x);
    }
    const shouldFollow: ChildNode | null = prev ? prev.nextSibling : r.ui.msgs.firstChild;
    if (shouldFollow !== x.el) r.ui.msgs.insertBefore(x.el, shouldFollow);
    prev = x.el;
  }
  if (!ms.length && !r.first) { if (!r.ui.msgs.querySelector('.c-empty')) r.ui.msgs.appendChild(el('div', 'c-empty', 'No messages yet, say hello')); }
  else r.ui.msgs.querySelector('.c-empty')?.remove();
  if (stick) { r.ui.list.scrollTop = r.ui.list.scrollHeight; if (!document.hidden) markRead(newestKey()); }
}

function fmtTime(ts: number): string {
  if (!ts) return '';
  const d = new Date(ts), now = new Date();
  const t = d.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  return d.toDateString() === now.toDateString() ? t : `${d.toLocaleDateString([], { month: 'short', day: 'numeric' })} ${t}`;
}

function msgEl(m: Msg, chips: ReturnType<typeof reactionChips>, quoted: Msg | null): HTMLElement {
  const r = room!;
  const row = el('div', 'c-msg'); row.dataset.id = m.id;
  const hue = avatarHue(m.uid);
  const av = el('div', 'c-av', (m.name[0] ?? '?').toUpperCase()); av.style.setProperty('--h', String(hue)); av.setAttribute('aria-hidden', 'true');
  const main = el('div', 'c-main');
  if (m.re) {
    const q = el('button', 'c-quote'); q.type = 'button';
    const qt = quoted ? (quoted.deleted ? 'message deleted' : quoted.text || 'Photo') : 'an earlier message';
    q.textContent = `↳ ${quoted ? quoted.name + ': ' : ''}${qt.length > 60 ? qt.slice(0, 60) + '…' : qt}`;
    q.onclick = () => void jumpTo(m.re!);
    if (!quoted) void fetchExtra(m.re);
    main.appendChild(q);
  }
  const meta = el('div', 'c-meta');
  const owner = r.roles.owners.has(m.uid), mod = !owner && r.roles.admins.has(m.uid);
  meta.appendChild(el('span', 'c-name' + (owner ? ' owner' : mod ? ' mod' : ''), m.name));
  if (owner) meta.appendChild(el('span', 'c-badge owner', 'OWNER'));
  else if (mod) meta.appendChild(el('span', 'c-badge mod', 'MOD'));
  meta.appendChild(el('span', 'c-time', fmtTime(m.ts)));
  main.appendChild(meta);
  if (m.deleted) main.appendChild(el('div', 'c-text c-gone', 'message deleted'));
  else {
    if (m.text) {
      const t = el('div', 'c-text');
      for (const part of mentionParts(m.text, r.me.name)) t.appendChild(part.me ? el('span', 'c-at', part.t) : document.createTextNode(part.t));
      if (m.edited) t.appendChild(el('span', 'c-edited', ' (edited)'));
      main.appendChild(t);
    }
    if (m.img) {
      const ph = el('button', 'c-photo'); ph.type = 'button'; ph.dataset.id = m.id; ph.setAttribute('aria-label', 'Photo, open full screen');
      if (m.w && m.h) ph.style.aspectRatio = `${m.w} / ${m.h}`;
      ph.onclick = () => void viewer(m.id);
      main.appendChild(ph);
      const have = photoCache.get(m.id);
      if (have) setPhoto(ph, have); else if (r.io) r.io.observe(ph); else void showPhoto(ph);
    }
    if (chips.length) {
      const cw = el('div', 'c-chips');
      for (const ch of chips) {
        const b = el('button', 'c-chip' + (ch.mine ? ' mine' : ''), `${ch.emoji} ${ch.count}`); b.type = 'button';
        b.setAttribute('aria-pressed', String(ch.mine));
        b.onclick = () => void toggleReact(m, ch.key);
        cw.appendChild(b);
      }
      main.appendChild(cw);
    }
  }
  row.append(av, main);
  if (!m.deleted) {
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
  x.el.scrollIntoView({ block: 'center', behavior: 'smooth' });
  x.el.classList.remove('flash'); void x.el.offsetWidth; x.el.classList.add('flash');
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
  body.append(el('b', '', `PINNED${p.name ? ' · ' + p.name.toUpperCase() : ''}`), el('div', '', p.text));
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
  const before = r.reacts;
  r.reacts = applySse(r.reacts, 'put', '/' + path, mine ? null : true);
  render();
  try { await cl().call(mine ? 'DELETE' : 'PUT', `reactions/${path}`, mine ? undefined : true); }
  catch { if (room === r) { r.reacts = before; render(); say("Couldn't react, check your connection"); } }
}

async function markDeleted(m: Msg): Promise<void> {
  try { await cl().call('PATCH', `msgs/${m.id}`, { deleted: true, deletedAt: SERVER_TS, deletedBy: room!.me.uid }); }
  catch { say("Couldn't delete that message"); }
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
const PHOTO_MEM_MAX = 60, PHOTO_DISK_MAX = 300;
function cachePhoto(id: string, data: string): void {
  photoCache.delete(id); photoCache.set(id, data);
  for (const k of photoCache.keys()) { if (photoCache.size <= PHOTO_MEM_MAX) break; photoCache.delete(k); }
}

let idbOpen: Promise<IDBDatabase | null> | null = null;
function idb(): Promise<IDBDatabase | null> {
  return idbOpen ??= new Promise((ok) => {
    try {
      const q = indexedDB.open('mm-chat', 1);
      q.onupgradeneeded = () => q.result.createObjectStore('img');
      q.onsuccess = () => { const db = q.result; db.onversionchange = () => { db.close(); idbOpen = null; }; ok(db); };
      q.onerror = () => ok(null);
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
  try {
    const s = db.transaction('img', 'readwrite').objectStore('img');
    s.put(data, id);
    // photo ids are push ids, which sort by the time they were sent: the lowest keys are the oldest photos
    const c = s.count();
    c.onsuccess = () => {
      let extra = c.result - PHOTO_DISK_MAX; if (extra <= 0) return;
      const k = s.openKeyCursor();
      k.onsuccess = () => { const cur = k.result; if (!cur || extra <= 0) return; if (cur.primaryKey !== id) { s.delete(cur.primaryKey); extra--; } cur.continue(); };
    };
  } catch { /* full or blocked */ }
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
      if (d) cachePhoto(id, d);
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
    cachePhoto(id, data); void diskPut(id, data);
    set(PHOTO_KEY, JSON.stringify({ day: quota.day, n: quota.n + 1 }));
    if (!r.editing) setMode(null, null);
    if (room === r) { say(''); r.ui.list.scrollTop = r.ui.list.scrollHeight; }
  } catch (e) {
    say(e instanceof ChatError && e.kind === 'net' ? "Couldn't send the photo, check your connection" : e instanceof ChatError ? "Couldn't send the photo, Chat refused it" : "Couldn't read that photo");
  }
}

async function viewer(id: string): Promise<void> {
  const data = photoCache.get(id) ?? await photoData(id); if (!data || !card) return;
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
  r.els.get(m.id)?.el.classList.add('sel');
  panel.appendChild(el('div', 'c-sheet-label', 'REACT'));
  const grid = el('div', 'c-react-grid');
  const mineKeys = new Set(reactionChips(r.reacts[m.id] as Record<string, Record<string, unknown>> | undefined, r.me.uid).filter(c => c.mine).map(c => c.key));
  for (const e of QUICK_REACTS) {
    const key = reactionKey(e)!;
    const b = el('button', 'c-react' + (mineKeys.has(key) ? ' mine' : ''), e); b.type = 'button'; b.setAttribute('aria-pressed', String(mineKeys.has(key)));
    b.onclick = () => { close(); void toggleReact(m, key); };
    grid.appendChild(b);
  }
  const more = iconBtn(ICON.plus, 'c-react c-react-more', 'Any emoji');
  more.onclick = () => {
    // any one emoji from the keyboard
    grid.replaceChildren();
    const inp = el('input', 'c-emoji-in'); inp.placeholder = 'Type or pick one emoji'; inp.setAttribute('aria-label', 'Emoji');
    inp.oninput = () => { const e = firstEmoji(inp.value); if (e) { close(); void toggleReact(m, reactionKey(e)!); } };
    grid.appendChild(inp); inp.focus();
  };
  grid.appendChild(more);
  panel.appendChild(grid);
  const acts = el('div', 'c-acts');
  for (const a of actionsFor(m, r.me.uid, r.roles)) {
    const danger = a === 'delete' || a === 'report' || a === 'ban';
    row(acts, ACT_ICON[a], LABEL[a](m.name), () => { close(); void act(a, m); }, danger);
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
      r.ui.meBtn.textContent = name; render();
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
  const mine = (await c.call('GET', 'msgs', undefined, dbQuery({ orderBy: 'uid', equalTo: uid })) ?? {}) as Record<string, unknown>;
  const ids = Object.keys(mine).filter(id => (mine[id] as { deleted?: unknown } | null)?.deleted !== true);
  for (let i = 0; i < ids.length; i += 150) {
    const p: Record<string, unknown> = {};
    for (const id of ids.slice(i, i + 150)) { p[`msgs/${id}/deleted`] = true; p[`msgs/${id}/deletedAt`] = SERVER_TS; p[`msgs/${id}/deletedBy`] = uid; }
    await c.call('PATCH', '', p);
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
