/**
 * Mayhem Chat: the REST and server-sent-events client for the Realtime Database under /mm_chat, the Identity Toolkit
 * sign-in (Apple or Google only), and the pure rules the screens use (reaction keys, chat names, unread, typing and
 * online freshness, message parsing, the photo size target). No Firebase SDK. Nothing here touches the page when
 * imported, so the logic runs under node for the tests.
 */
import { CHAT_CONFIG, type ChatConfig } from './chat-config.js';

// ---------------------------------------------------------------------------------------------------------------
// Reactions

/** The default quick set, in this order (your favorites and most used go first, see quickStrip). */
export const QUICK_REACTS = ['❤️', '🔥', '😂', '📡', '👍', '💀', '👀', '⚡', '🛰️', '📻', '🎯'];
export const REACT_KEY_RE = /^u[0-9a-f]{2,6}(_[0-9a-f]{2,6}){0,7}$/;
/** Picture (sprite) reaction keys, the same strings Wardrive Go writes: `peen` and `x_` + a short lowercase name. */
export const SPRITE_KEY_RE = /^(peen|x_[a-z0-9]{1,20})$/;
/** Whether a key is a picture reaction (drawn from assets/reactions.json) rather than an emoji. */
export const isSpriteKey = (key: string) => SPRITE_KEY_RE.test(key);
/** Whether a key is any reaction key: an emoji code point key or a picture key. */
export const isReactKey = (key: string) => REACT_KEY_RE.test(key) || SPRITE_KEY_RE.test(key);

/** `u` + the emoji's code points in lowercase hex joined by `_`, FE0F dropped. Null when it can't be a key. */
export function reactionKey(emoji: string): string | null {
  const cps: string[] = [];
  for (const ch of emoji) {
    const cp = ch.codePointAt(0)!;
    if (cp === 0xfe0f) continue;
    cps.push(cp.toString(16));
  }
  if (!cps.length) return null;
  const k = 'u' + cps.join('_');
  return REACT_KEY_RE.test(k) ? k : null;
}

/** The emoji a key stands for, or null for a key that isn't one. */
export function reactionEmoji(key: string): string | null {
  if (!REACT_KEY_RE.test(key)) return null;
  try {
    const cps = key.slice(1).split('_').map(h => parseInt(h, 16));
    if (cps.some(c => !(c > 0 && c <= 0x10ffff) || (c >= 0xd800 && c <= 0xdfff))) return null;
    // FE0F was dropped from the key: put it back after a symbol that draws as text without it (🛰️, ✈️)
    let s = '';
    cps.forEach((c, i) => {
      const ch = String.fromCodePoint(c);
      s += ch;
      const next = cps[i + 1];
      if (TEXT_DEFAULT.test(ch) && !(next !== undefined && next >= 0x1f3fb && next <= 0x1f3ff)) s += '️';
    });
    return isEmoji(s) ? s : null;
  } catch { return null; }
}

const PICTO = /\p{Extended_Pictographic}|\p{Regional_Indicator}/u;
const TEXT_DEFAULT = /^(?=\p{Extended_Pictographic})\P{Emoji_Presentation}$/u;
/** Whether text starts with something drawn as an emoji (so a key can never carry plain text). */
export function isEmoji(s: string): boolean { return PICTO.test(s); }

/** The first emoji typed into a field (one grapheme), or null. */
export function firstEmoji(text: string): string | null {
  const Seg = (Intl as unknown as { Segmenter?: new (l?: string, o?: { granularity: string }) => { segment(s: string): Iterable<{ segment: string }> } }).Segmenter;
  const parts: string[] = Seg ? Array.from(new Seg(undefined, { granularity: 'grapheme' }).segment(text), x => x.segment) : Array.from(text);
  for (const p of parts) if (isEmoji(p) && reactionKey(p)) return p;
  return null;
}

/**
 * Chips under a message: the quick set first in its order, then any other reaction by key. `emoji` is empty for a
 * picture key; `known` (when given) drops picture keys the catalog doesn't have.
 */
export function reactionChips(byKey: Record<string, Record<string, unknown>> | undefined, me: string | null, known?: (key: string) => boolean): { key: string; emoji: string; count: number; mine: boolean }[] {
  if (!byKey) return [];
  const quick = QUICK_REACTS.map(e => reactionKey(e));
  const out: { key: string; emoji: string; count: number; mine: boolean; rank: number }[] = [];
  for (const [key, uids] of Object.entries(byKey)) {
    const sprite = isSpriteKey(key);
    const emoji = sprite ? '' : reactionEmoji(key);
    if ((!sprite && !emoji) || (sprite && known && !known(key)) || !uids || typeof uids !== 'object') continue;
    const who = Object.keys(uids).filter(u => uids[u] === true);
    if (!who.length) continue;
    const q = quick.indexOf(key);
    out.push({ key, emoji: emoji ?? '', count: who.length, mine: !!me && who.includes(me), rank: q < 0 ? 100 : q });
  }
  out.sort((a, b) => a.rank - b.rank || (a.key < b.key ? -1 : a.key > b.key ? 1 : 0));
  return out.map(({ rank: _r, ...c }) => c);
}

// ---------------------------------------------------------------------------------------------------------------
// Reaction picker, usage and effects

/** The picker's MAYHEM section, in this order. */
export const MAYHEM_REACTS = ['📡', '📻', '🛰️', '🔊', '⚡', '🎈', '✈️', '🎯', '🚨', '📶', '🛸', '🚁', '🚀', '🔭', '🎧', '🔋', '🧲', '🔌', '💾', '🧪', '☢️', '🌩️', '🗼', '🏴‍☠️'];
export const QUICK_SLOTS = 11;
export const FREQUENT_MAX = 16;
export const USAGE_MAX = 200;

/** One used reaction: how often you added it and when you last did. */
export interface Usage { key: string; n: number; last: number }

/** Reads the stored `key|count|lastMs` list, dropping anything that isn't a reaction key. */
export function parseUsage(raw: string | null | undefined): Usage[] {
  let list: unknown;
  try { list = JSON.parse(raw ?? '[]'); } catch { return []; }
  if (!Array.isArray(list)) return [];
  const out: Usage[] = [];
  for (const s of list) {
    if (typeof s !== 'string') continue;
    const [key, n, last] = s.split('|');
    if (!isReactKey(key) || !(Number(n) > 0)) continue;
    out.push({ key, n: Math.floor(Number(n)), last: Number(last) || 0 });
  }
  return rankUsage(out);
}
/** Most used first, the newest wins a tie. */
export const rankUsage = (u: Usage[]) => [...u].sort((a, b) => b.n - a.n || b.last - a.last);
/** Counts one add of `key`, keeping at most USAGE_MAX entries. */
export function bumpUsage(u: Usage[], key: string, now: number): Usage[] {
  const out = u.filter(x => x.key !== key);
  const was = u.find(x => x.key === key);
  out.push({ key, n: (was?.n ?? 0) + 1, last: now });
  return rankUsage(out).slice(0, USAGE_MAX);
}
export const saveUsage = (u: Usage[]) => JSON.stringify(u.map(x => `${x.key}|${x.n}|${x.last}`));

/** The quick strip: favorites, then most used, then the default set, no repeats, QUICK_SLOTS long. */
export function quickStrip(favs: string[], usage: Usage[], n = QUICK_SLOTS): string[] {
  const out: string[] = [];
  const add = (k: string | null) => { if (k && isReactKey(k) && !out.includes(k) && out.length < n) out.push(k); };
  favs.forEach(add);
  rankUsage(usage).forEach(u => add(u.key));
  QUICK_REACTS.forEach(e => add(reactionKey(e)));
  return out;
}

/** Stars or unstars a key, newest favorite last. */
export const toggleFav = (favs: string[], key: string) => (favs.includes(key) ? favs.filter(k => k !== key) : [...favs, key]);

export type Fx = 'hearts' | 'siren' | 'waves' | 'confetti' | 'rocket' | 'money' | 'lightning' | 'doubloons' | 'peen'
  | 'fire' | 'laugh' | 'skull' | 'eyes' | 'thumbs' | 'target' | 'flyby' | 'balloons' | 'sound' | 'radiation';
const FX: Partial<Record<Fx, string[]>> = {
  hearts: ['❤️', '🧡', '💛', '💚', '💙', '💜', '🖤', '🤍', '🩷', '🩵', '💖', '💕', '💗', '💓', '💞', '😍', '🥰'],
  siren: ['🚨', '🚓'],
  waves: ['📡', '📶', '🛰️'],
  confetti: ['🎉', '🎊', '🥳'],
  rocket: ['🚀'],
  money: ['💸', '💰', '🤑', '💵'],
  lightning: ['⚡', '🌩️'],
  fire: ['🔥'],
  laugh: ['😂', '🤣'],
  skull: ['💀', '☠️'],
  eyes: ['👀'],
  thumbs: ['👍', '💯'],
  target: ['🎯'],
  flyby: ['✈️', '🛸', '🚁'],
  balloons: ['🎈'],
  sound: ['📻', '🔊', '🎧'],
  radiation: ['☢️', '🧪'],
  doubloons: ['🏴‍☠️'],   // the pirate flag plays the same doubloon rain as the x_tpp picture
};
/** Every fire picture, which plays the same fire as 🔥 (as Wardrive Go plays them). */
export const FIRE_SPRITES = ['x_fire1', 'x_fire2', 'x_fire3', 'x_fire4', 'x_firegood', 'x_fireguy', 'x_tppfire', 'x_tppfirebounce'];
/** Picture keys with an effect (the `fx` field in reactions.json, as Wardrive Go plays them, and the fire pictures). */
const SPRITE_FX: Record<string, Fx> = {
  x_tpp: 'doubloons', peen: 'peen', x_loot: 'confetti',
  ...Object.fromEntries(FIRE_SPRITES.map(k => [k, 'fire' as Fx])),
};
/** The image each picture effect rains, a file under assets/rx/. */
export const RAIN_IMG: Partial<Record<Fx, string>> = { doubloons: 'rx_doubloon.png', peen: 'adult_toy_rain.png' };
/** The full-chat effect a reaction plays when you add it, if any. */
export function fxFor(key: string): Fx | null {
  const sprite = SPRITE_FX[key];
  if (sprite) return sprite;
  for (const [fx, list] of Object.entries(FX) as [Fx, string[]][]) if (list.some(e => reactionKey(e) === key)) return fx;
  return null;
}
export const HEART_KEY = reactionKey('❤️')!;

/** One picker entry from emoji.json. */
export interface EmojiEntry { e: string; n: string; c: number }
/** Emoji whose name has a word starting with every typed word, in table order. */
export function searchEmoji(table: EmojiEntry[], q: string, max = 160): EmojiEntry[] {
  const words = q.toLowerCase().split(/\s+/).filter(Boolean);
  if (!words.length) return [];
  const out: EmojiEntry[] = [];
  for (const x of table) {
    const nw = x.n.toLowerCase().split(/[\s:,_-]+/);
    if (words.every(w => nw.some(n => n.startsWith(w)))) { out.push(x); if (out.length >= max) break; }
  }
  return out;
}

/** One picture reaction from assets/reactions.json: key, name, search words, image file under assets/rx/, effect. */
export interface SpriteEntry { k: string; n: string; a?: string; img: string; fx?: string }
/** The picture catalog: the TPP customs first, then the server set (the picker's TPP section, in this order). */
export interface SpriteCatalog { custom: SpriteEntry[]; server: SpriteEntry[] }
/** Reads the catalog, keeping only well formed entries with a picture key and a plain image file name. */
export function parseSprites(raw: unknown): SpriteEntry[] {
  const o = raw as Partial<SpriteCatalog> | null;
  const out: SpriteEntry[] = [];
  for (const list of [o?.custom, o?.server]) {
    if (!Array.isArray(list)) continue;
    for (const x of list as Partial<SpriteEntry>[]) {
      if (!x || typeof x.k !== 'string' || !isSpriteKey(x.k) || typeof x.n !== 'string' || typeof x.img !== 'string' || !/^[a-z0-9_]+\.(png|gif)$/.test(x.img)) continue;
      if (out.some(y => y.k === x.k)) continue;
      out.push({ k: x.k, n: x.n, a: typeof x.a === 'string' ? x.a : undefined, img: x.img, fx: typeof x.fx === 'string' ? x.fx : undefined });
    }
  }
  return out;
}
/** Pictures whose name or search words have a word starting with every typed word, in catalog order. */
export function searchSprites(list: SpriteEntry[], q: string, max = 160): SpriteEntry[] {
  const words = q.toLowerCase().split(/\s+/).filter(Boolean);
  if (!words.length) return [];
  const out: SpriteEntry[] = [];
  for (const x of list) {
    const nw = `${x.n} ${x.a ?? ''}`.toLowerCase().split(/[\s:,_-]+/);
    if (words.every(w => nw.some(n => n.startsWith(w)))) { out.push(x); if (out.length >= max) break; }
  }
  return out;
}

// ---------------------------------------------------------------------------------------------------------------
// Message list: grouping and day dividers

export const GROUP_GAP_MS = 5 * 60_000;
const dayKey = (d: Date) => `${d.getFullYear()}-${d.getMonth()}-${d.getDate()}`;
/** Whether `m` sits under the previous message's name row instead of getting its own. */
export function groupsWith(prev: Msg | null, m: Msg): boolean {
  if (!prev || prev.uid !== m.uid || prev.name !== m.name || prev.deleted || m.re) return false;
  if (!prev.ts || !m.ts || m.ts - prev.ts > GROUP_GAP_MS || m.ts < prev.ts) return false;
  return dayKey(new Date(prev.ts)) === dayKey(new Date(m.ts));
}
/** The day divider text: TODAY, YESTERDAY, else "MON, NOV 3", with the year when it isn't this year. */
export function dayLabel(ts: number, now: number): string {
  const d = new Date(ts), n = new Date(now);
  if (dayKey(d) === dayKey(n)) return 'TODAY';
  const y = new Date(n.getFullYear(), n.getMonth(), n.getDate() - 1);
  if (dayKey(d) === dayKey(y)) return 'YESTERDAY';
  const DAYS = ['SUN', 'MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT'];
  const MONTHS = ['JAN', 'FEB', 'MAR', 'APR', 'MAY', 'JUN', 'JUL', 'AUG', 'SEP', 'OCT', 'NOV', 'DEC'];
  const s = `${DAYS[d.getDay()]}, ${MONTHS[d.getMonth()]} ${d.getDate()}`;
  return d.getFullYear() === n.getFullYear() ? s : `${s}, ${d.getFullYear()}`;
}
/** Whether two timestamps fall on different days (a divider goes between them). */
export const newDay = (prevTs: number | null, ts: number) => !prevTs || dayKey(new Date(prevTs)) !== dayKey(new Date(ts));


// ---------------------------------------------------------------------------------------------------------------
// Chat names

export const NAME_RE = /^[A-Za-z0-9_-]{3,24}$/;
const RESERVED = /(rocketgod|mayhem|admin|moderator|owner)/i;

export type NameCheck = { ok: true } | { ok: false; why: string };
/** Whether a chat name may be claimed (owners may take a reserved one, the rules agree). */
export function checkName(name: string, owner = false): NameCheck {
  if (!NAME_RE.test(name)) return { ok: false, why: '3 to 24 letters, numbers, dash or underscore' };
  if (!owner && RESERVED.test(name)) return { ok: false, why: 'That name is reserved' };
  return { ok: true };
}
export const handleKey = (name: string) => name.toLowerCase();

/** The one PATCH at /mm_chat that claims a name (and frees the old one on a rename). */
export function claimPatch(uid: string, name: string, src: 'apple' | 'google', old: string | null, handleIsMine: boolean): Record<string, unknown> {
  const p: Record<string, unknown> = {};
  const h = handleKey(name);
  if (!handleIsMine) p[`handles/${h}`] = uid;
  p[`users/${uid}`] = { name, src, ts: SERVER_TS };
  if (old && handleKey(old) !== h) p[`handles/${handleKey(old)}`] = null;
  return p;
}

// ---------------------------------------------------------------------------------------------------------------
// Unread, typing, online

/** A newer message than the last one read on this device. Push ids sort by time, so a string compare does. */
export function isUnread(latestKey: string | null | undefined, lastRead: string | null | undefined): boolean {
  if (!latestKey) return false;
  return !lastRead || latestKey > lastRead;
}

export const TYPING_FRESH_MS = 6_000;
export const TYPING_EVERY_MS = 3_000;
export const ONLINE_FRESH_MS = 150_000;
export const ONLINE_EVERY_MS = 60_000;
/** Entries more than this far in the future come from a wrong clock and are ignored. */
const SKEW_MS = 10 * 60_000;

/** Entries of a {uid: {name, ts}} tree written within `within` ms of now. */
export function freshEntries(tree: unknown, now: number, within: number, skip: Iterable<string> = []): { uid: string; name: string }[] {
  if (!tree || typeof tree !== 'object') return [];
  const no = new Set(skip);
  const out: { uid: string; name: string }[] = [];
  for (const [uid, v] of Object.entries(tree as Record<string, unknown>)) {
    if (no.has(uid) || !v || typeof v !== 'object') continue;
    const { name, ts } = v as { name?: unknown; ts?: unknown };
    if (typeof ts !== 'number' || typeof name !== 'string') continue;
    const age = now - ts;
    if (age < within && age > -SKEW_MS) out.push({ uid, name });
  }
  return out.sort((a, b) => a.name.localeCompare(b.name));
}
export function typingLine(names: string[]): string {
  if (!names.length) return '';
  if (names.length === 1) return `${names[0]} is typing…`;
  return `${names.length} people are typing…`;
}
export const onlineCount = (tree: unknown, now: number) => freshEntries(tree, now, ONLINE_FRESH_MS).length;

// ---------------------------------------------------------------------------------------------------------------
// Messages

export interface Msg {
  id: string; uid: string; name: string; ts: number; text: string; re: string | null;
  img: boolean; w: number; h: number; edited: number; deleted: boolean;
}
export const MAX_TEXT = 500;
/** One /mm_chat/msgs child, or null for an empty or malformed node. */
export function parseMsg(id: string, v: unknown): Msg | null {
  if (!v || typeof v !== 'object') return null;
  const c = v as Record<string, unknown>;
  const num = (k: string) => (typeof c[k] === 'number' && isFinite(c[k] as number) ? c[k] as number : 0);
  const text = typeof c.text === 'string' ? c.text : '';
  const img = c.img === true;
  const deleted = c.deleted === true;
  if (!text && !img && !deleted) return null;
  if (typeof c.uid !== 'string') return null;
  return {
    id, uid: c.uid, name: typeof c.name === 'string' ? c.name : '?', ts: num('ts'), text: deleted ? '' : text,
    re: typeof c.re === 'string' && c.re ? c.re : null, img: img && !deleted, w: num('w'), h: num('h'),
    edited: num('edited'), deleted,
  };
}

// ---------------------------------------------------------------------------------------------------------------
// Current names by uid: a message keeps the name it was sent with, but is drawn under its author's name now

/** A chat name and the server time it is known from: users/<uid>.ts, or the ts of a message that carried it. */
export interface NameAt { name: string; ts: number }
export type NameMap = Record<string, NameAt>;

/** The whole users node in one read: uid to current name and when it was claimed. */
export function parseUsers(v: unknown): NameMap {
  const out: NameMap = {};
  if (!v || typeof v !== 'object') return out;
  for (const [uid, u] of Object.entries(v as Record<string, unknown>)) {
    if (!u || typeof u !== 'object') continue;
    const { name, ts } = u as { name?: unknown; ts?: unknown };
    if (typeof name === 'string' && name) out[uid] = { name, ts: typeof ts === 'number' && isFinite(ts) ? ts : 0 };
  }
  return out;
}

/**
 * One sighting of `uid` going by `name` at server time `ts`; the newer sighting wins, so an old message loaded later
 * never undoes a rename. Returns `names` itself when nothing changed.
 */
export function noteName(names: NameMap, uid: string, name: string, ts: number): NameMap {
  if (!uid || !name || name === '?') return names;
  const cur = names[uid];
  if (cur && (cur.name === name || ts <= cur.ts)) return names;
  return { ...names, [uid]: { name, ts } };
}

/** Every message's own name noted in turn (a message only moves an entry forward in time). */
export function noteNames(names: NameMap, msgs: readonly Msg[]): NameMap {
  let out = names;
  for (const m of msgs) out = noteName(out, m.uid, m.name, m.ts);
  return out;
}

/** Two maps merged entry by entry, the newer sighting winning. */
export function mergeNames(a: NameMap, b: NameMap): NameMap {
  let out = a;
  for (const [uid, n] of Object.entries(b)) out = noteName(out, uid, n.name, n.ts);
  return out;
}

/** Who wrote `m` as they are called now: the current name by uid, else the name stored with the message. */
export const authorName = (names: NameMap, m: Pick<Msg, 'uid' | 'name'>): string => names[m.uid]?.name ?? m.name;

/** `m` under its author's current name (avatar, colors, quotes and grouping all follow it). */
export function withCurrentName(m: Msg, names: NameMap): Msg {
  const n = authorName(names, m);
  return n === m.name ? m : { ...m, name: n };
}

/** Parts of a message's text with @mentions of my name marked, for highlighting. */
export function mentionParts(text: string, me: string | null): { t: string; me: boolean }[] {
  if (!me) return [{ t: text, me: false }];
  const out: { t: string; me: boolean }[] = [];
  const needle = '@' + me.toLowerCase(), low = text.toLowerCase();
  let from = 0, at = low.indexOf(needle);
  const word = (ch: string | undefined) => !!ch && /[A-Za-z0-9_-]/.test(ch);
  while (at >= 0) {
    const end = at + needle.length;
    if (!word(text[end]) && !word(text[at - 1])) {
      if (at > from) out.push({ t: text.slice(from, at), me: false });
      out.push({ t: text.slice(at, end), me: true });
      from = end;
    }
    at = low.indexOf(needle, end);
  }
  if (from < text.length) out.push({ t: text.slice(from), me: false });
  return out.length ? out : [{ t: text, me: false }];
}

/** An avatar's hue from the uid, so a person keeps one color everywhere. */
/** Each author's 2 or 3 stop name gradient, shared with Wardrive Go and the Android and Apple apps (same order). */
const NAME_COMBOS: string[][] = [
  ['#00E5FF', '#8B5CFF'], ['#FF3CAC', '#FFC93C'], ['#B6FF3B', '#00E5FF'], ['#FF6A3D', '#FF2E93'],
  ['#A06BFF', '#FF3CAC', '#FFD24A'], ['#FFD24A', '#FF6A3D'], ['#2BFFC6', '#C6FF4A'], ['#7FD8FF', '#B18CFF'],
  ['#FF4FD8', '#3DE7FF'], ['#FF5E3A', '#FFC93C', '#B6FF3B'], ['#8B5CFF', '#3DE7FF', '#8CFF6B'], ['#FF5C8A', '#FFA14A'],
];
const hueCache = new Map<string, string[]>();

/** djb2 over the lower-cased name's code points, unsigned 64-bit wrapping, then the combo at hash mod 12. */
export function nameHues(name: string): string[] {
  const hit = hueCache.get(name);
  if (hit) return hit;
  let h = 5381n;
  for (const ch of name.toLowerCase()) h = (h * 33n + BigInt(ch.codePointAt(0)!)) & 0xFFFFFFFFFFFFFFFFn;
  const c = NAME_COMBOS[Number(h % BigInt(NAME_COMBOS.length))];
  hueCache.set(name, c);
  return c;
}

export function avatarHue(uid: string): number {
  let h = 2166136261;
  for (let i = 0; i < uid.length; i++) { h ^= uid.charCodeAt(i); h = Math.imul(h, 16777619); }
  return (h >>> 0) % 360;
}

/** Apply one SSE put or patch at `path` ("/", "/a", "/a/b") to a JSON tree, returning the new tree. */
export function applySse(tree: Record<string, unknown>, event: string, path: string, data: unknown): Record<string, unknown> {
  const parts = path.split('/').filter(Boolean);
  if (event === 'patch') {
    if (!data || typeof data !== 'object') return tree;
    let t = tree;
    for (const [k, v] of Object.entries(data as Record<string, unknown>)) t = setIn(t, [...parts, ...k.split('/').filter(Boolean)], v);
    return t;
  }
  if (!parts.length) return data && typeof data === 'object' ? { ...(data as Record<string, unknown>) } : {};
  return setIn(tree, parts, data);
}
function setIn(tree: Record<string, unknown>, path: string[], v: unknown): Record<string, unknown> {
  const [head, ...rest] = path;
  const out = { ...tree };
  if (!rest.length) {
    if (v === null || v === undefined) delete out[head]; else out[head] = v;
    return out;
  }
  const child = out[head] && typeof out[head] === 'object' ? out[head] as Record<string, unknown> : {};
  const next = setIn(child, rest, v);
  if (Object.keys(next).length) out[head] = next; else delete out[head];
  return out;
}
/**
 * The msgs stream is a window of the last 100: a message leaving the window arrives as a null put, and a reconnect
 * re-sends the window. Messages are never hard-deleted, so both keep what is already here.
 */
export function applyMsgs(tree: Record<string, unknown>, event: string, path: string, data: unknown): Record<string, unknown> {
  const parts = path.split('/').filter(Boolean);
  if (event === 'put' && parts.length === 0) {
    if (!data || typeof data !== 'object') return tree;
    return { ...tree, ...(data as Record<string, unknown>) };
  }
  if (event === 'put' && parts.length === 1 && (data === null || data === undefined)) return tree;
  return applySse(tree, event, path, data);
}

// ---------------------------------------------------------------------------------------------------------------
// Long-press actions

export type Action = 'reply' | 'copy' | 'edit' | 'delete' | 'block' | 'report' | 'mute' | 'unmute' | 'ban' | 'mod' | 'unmod' | 'pin';
export interface Roles { owners: Set<string>; admins: Set<string>; muted: Set<string>; banned: Set<string> }
/** What the long-press sheet offers on a message, in order. */
export function actionsFor(m: Msg, me: string, r: Roles): Action[] {
  const owner = r.owners.has(me), staff = owner || r.admins.has(me);
  if (m.deleted) return [];
  const out: Action[] = ['reply'];
  if (m.text) out.push('copy');
  if (m.uid === me) {
    // the rules refuse a muted user's edits, so Edit is not offered while muted
    if (m.text && !r.muted.has(me)) out.push('edit');
    out.push('delete');
  } else {
    out.push('block', 'report');
    const theyOwner = r.owners.has(m.uid), theyAdmin = r.admins.has(m.uid);
    if (staff) {
      out.push('delete');
      if (!theyOwner && (!theyAdmin || owner)) out.push(r.muted.has(m.uid) ? 'unmute' : 'mute');
    }
    if (owner && !theyOwner) out.push('ban', theyAdmin ? 'unmod' : 'mod');
  }
  if (owner && m.text) out.push('pin');
  return out;
}

// ---------------------------------------------------------------------------------------------------------------
// Avatars: mm_chat/avatars/<uid> = { img: base64 JPEG } or { e: reaction key }, with ts. Read per uid, never as a node.

export const AVATAR_PX = 160;
export const AVATAR_MAX_B64 = 60_000;
export const AVATAR_QUALITIES = [0.8, 0.7, 0.6, 0.5, 0.4];
/** A photo (img, base64 JPEG) or emoji (e, reaction key) avatar and its server time. */
export interface Avatar { ts: number; e: string | null; img: string | null }

/** One avatars/<uid> record, or null when empty or malformed. */
export function parseAvatar(v: unknown): Avatar | null {
  if (!v || typeof v !== 'object') return null;
  const c = v as Record<string, unknown>;
  const ts = typeof c.ts === 'number' && isFinite(c.ts) ? c.ts : 0;
  if (typeof c.img === 'string' && c.img && c.img.length <= AVATAR_MAX_B64) return { ts, e: null, img: c.img };
  if (typeof c.e === 'string' && isReactKey(c.e)) return { ts, e: c.e, img: null };
  return null;
}
/** Base64 length (padded, unwrapped) of `bytes` bytes. */
export const base64Len = (bytes: number) => Math.ceil(bytes / 3) * 4;
/** The first quality (0.8 down to 0.4) whose JPEG fits AVATAR_MAX_B64 base64 chars, or null if none does. */
export async function avatarJpeg(encode: (q: number) => Promise<Blob>): Promise<Blob | null> {
  for (const q of AVATAR_QUALITIES) {
    const b = await encode(q);
    if (base64Len(b.size) <= AVATAR_MAX_B64) return b;
  }
  return null;
}
/** The centered square of a `w` by `h` picture. */
export function centerSquare(w: number, h: number): { x: number; y: number; side: number } {
  const side = Math.max(1, Math.min(w, h));
  return { x: Math.max(0, Math.floor((w - side) / 2)), y: Math.max(0, Math.floor((h - side) / 2)), side };
}
export const avatarPhotoBody = (img: string) => ({ img, ts: SERVER_TS });
export const avatarEmojiBody = (e: string) => ({ e, ts: SERVER_TS });

// ---------------------------------------------------------------------------------------------------------------
// Photos

export const PHOTO_MAX_SIDE = 800;
export const PHOTO_MAX_BYTES = 110 * 1024;
export const PHOTOS_PER_DAY = 20;
/** The size a photo is drawn at: the long side at most `max`, never enlarged. */
export function shrinkDims(w: number, h: number, max = PHOTO_MAX_SIDE): { w: number; h: number } {
  const s = Math.min(1, max / Math.max(w, h, 1));
  return { w: Math.max(1, Math.round(w * s)), h: Math.max(1, Math.round(h * s)) };
}
/** Step the JPEG quality down, then the size, until it fits. `encode` draws at w x h and returns the bytes. */
export async function fitPhoto<B extends { size: number }>(w: number, h: number, encode: (w: number, h: number, q: number) => Promise<B>, maxBytes = PHOTO_MAX_BYTES): Promise<{ blob: B; w: number; h: number } | null> {
  let d = shrinkDims(w, h);
  for (let round = 0; round < 8; round++) {
    for (const q of [0.82, 0.72, 0.62, 0.52, 0.42]) {
      const blob = await encode(d.w, d.h, q);
      if (blob.size <= maxBytes) return { blob, w: d.w, h: d.h };
    }
    if (Math.max(d.w, d.h) <= 120) break;
    d = { w: Math.max(1, Math.round(d.w * 0.8)), h: Math.max(1, Math.round(d.h * 0.8)) };
  }
  return null;
}
/** The local photo count (20 a day per device). */
export function photoQuota(saved: string | null, today: string): { day: string; n: number } {
  try {
    const j = JSON.parse(saved ?? '') as { day?: unknown; n?: unknown };
    if (j.day === today && typeof j.n === 'number') return { day: today, n: j.n };
  } catch { /* a fresh count */ }
  return { day: today, n: 0 };
}

// ---------------------------------------------------------------------------------------------------------------
// Sign-in

export type Provider = 'apple' | 'google';
export const SERVER_TS = { '.sv': 'timestamp' } as const;

/** The accounts:signInWithIdp body. The RAW nonce goes here, the provider was given its SHA-256. */
export function signInBody(provider: Provider, idToken: string, requestUri: string, rawNonce?: string): Record<string, unknown> {
  let post = `id_token=${encodeURIComponent(idToken)}&providerId=${provider === 'apple' ? 'apple.com' : 'google.com'}`;
  if (rawNonce) post += `&nonce=${encodeURIComponent(rawNonce)}`;
  return { postBody: post, requestUri, returnSecureToken: true, returnIdpCredential: true };
}
export async function sha256hex(s: string): Promise<string> {
  const d = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(s));
  return Array.from(new Uint8Array(d), b => b.toString(16).padStart(2, '0')).join('');
}
export function randomNonce(): string {
  const b = new Uint8Array(32); crypto.getRandomValues(b);
  return Array.from(b, x => x.toString(16).padStart(2, '0')).join('');
}
/** Which sign-in buttons can work with the values set. */
export function signInReady(c: ChatConfig): { apple: boolean; google: boolean } {
  return { apple: !!(c.apiKey && c.appleServicesId && c.appleRedirect), google: !!(c.apiKey && c.googleWebClientId) };
}

// ---------------------------------------------------------------------------------------------------------------
// Linking the other provider to the same account

export const PROVIDER_ID: Record<Provider, string> = { apple: 'apple.com', google: 'google.com' };
export const PROVIDER_NAME: Record<Provider, string> = { apple: 'Apple', google: 'Google' };

/** The signInWithIdp body that links: the sign-in body plus the current Firebase id token. */
export function linkBody(provider: Provider, providerToken: string, currentIdToken: string, requestUri: string, rawNonce?: string): Record<string, unknown> {
  return { idToken: currentIdToken, ...signInBody(provider, providerToken, requestUri, rawNonce) };
}

/**
 * What a link reply means. It must carry fresh tokens for the SAME uid, anything else keeps the old session.
 * With returnIdpCredential the service can answer 200 with an errorMessage, so that is checked too.
 */
export function linkResult(j: Record<string, unknown>, uid: string): { ok: true; idToken: string; refresh: string; expiresIn: unknown } | { ok: false; code: string } {
  if (typeof j.errorMessage === 'string' && j.errorMessage) return { ok: false, code: j.errorMessage };
  if (typeof j.idToken !== 'string' || typeof j.refreshToken !== 'string' || typeof j.localId !== 'string') return { ok: false, code: 'NO_TOKENS' };
  if (j.localId !== uid) return { ok: false, code: 'UID_MISMATCH' };
  return { ok: true, idToken: j.idToken, refresh: j.refreshToken, expiresIn: j.expiresIn };
}

/** The status line for a failed link ('' for a cancel, which says nothing). */
export function linkErrorText(code: string, provider: Provider): string {
  const c = code.split(/[\s:]/)[0];
  if (c === 'CANCELED') return '';
  if (c === 'FEDERATED_USER_ID_ALREADY_LINKED' || c === 'CREDENTIAL_ALREADY_IN_USE') {
    const p = PROVIDER_NAME[provider];
    return `That ${p} sign-in already has its own chat account. Delete it first (sign in with it, then Delete account on the sign-in screen), then link again.`;
  }
  return 'Could not link, try again';
}
export const linkedText = (provider: Provider) => `${PROVIDER_NAME[provider]} linked, either sign-in opens this chat name`;

/** The providers on the account, from accounts:lookup, in the service's order (ours only, no repeats). */
export function linkedProviders(lookup: unknown): Provider[] {
  const infos = (lookup as { users?: { providerUserInfo?: { providerId?: unknown }[] }[] } | null)?.users?.[0]?.providerUserInfo;
  const out: Provider[] = [];
  for (const i of Array.isArray(infos) ? infos : []) {
    const p = i?.providerId === 'apple.com' ? 'apple' : i?.providerId === 'google.com' ? 'google' : null;
    if (p && !out.includes(p)) out.push(p);
  }
  return out;
}
/** The LINKED row's value, e.g. "Google, Apple". */
export const linkedLabel = (ps: Provider[]) => ps.map(p => PROVIDER_NAME[p]).join(', ');
/** The Link buttons for providers not on the account yet, Apple first like the sign-in screen. */
export function linkButtons(ps: Provider[]): { provider: Provider; label: string }[] {
  return (['apple', 'google'] as Provider[]).filter(p => !ps.includes(p)).map(p => ({ provider: p, label: `Link ${PROVIDER_NAME[p]}` }));
}

/**
 * The one PATCH that frees an account's chat data before accounts:delete, or null for an account that never picked
 * a chat name (it has no name, no messages and no presence, so only the Firebase account is deleted).
 */
export function accountCleanupPatch(uid: string, name: string | null | undefined): Record<string, null> | null {
  if (!name) return null;
  return { [`users/${uid}`]: null, [`handles/${handleKey(name)}`]: null, [`online/${uid}`]: null, [`typing/${uid}`]: null };
}

// Push ids, the same shape the database makes: 8 time characters, then 12 random ones that count up within a ms.
const PUSH_CHARS = '-0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz';
let lastPushTime = 0;
const lastRand: number[] = [];
export function pushId(now = Date.now()): string {
  const dup = now === lastPushTime;
  lastPushTime = now;
  let t = now, head = '';
  for (let i = 0; i < 8; i++) { head = PUSH_CHARS.charAt(t % 64) + head; t = Math.floor(t / 64); }
  if (!dup || lastRand.length !== 12) { for (let i = 0; i < 12; i++) lastRand[i] = Math.floor(Math.random() * 64); }
  else { let i = 11; for (; i >= 0 && lastRand[i] === 63; i--) lastRand[i] = 0; if (i >= 0) lastRand[i]++; }
  return head + lastRand.map(r => PUSH_CHARS.charAt(r)).join('');
}

/** A query string for the database REST API (values JSON-quoted where the API wants it). */
export function dbQuery(q: Record<string, string | number>): string {
  return Object.entries(q).map(([k, v]) => `${k}=${encodeURIComponent(typeof v === 'string' ? JSON.stringify(v) : String(v))}`).join('&');
}

// ---------------------------------------------------------------------------------------------------------------
// The client

export const AUTH_KEY = 'mm.chat.auth';
export interface Auth { uid: string; refresh: string; src: Provider; name?: string }
export class ChatError extends Error {
  constructor(public kind: 'net' | 'denied' | 'auth' | 'setup', msg: string, public code = '') { super(msg); }
}
type Store = { getItem(k: string): string | null; setItem(k: string, v: string): void; removeItem(k: string): void };

export function loadAuth(store: Store | null): Auth | null {
  try {
    const j = JSON.parse(store?.getItem(AUTH_KEY) ?? '') as Partial<Auth>;
    if (typeof j.uid === 'string' && typeof j.refresh === 'string' && (j.src === 'apple' || j.src === 'google')) return { uid: j.uid, refresh: j.refresh, src: j.src, name: typeof j.name === 'string' ? j.name : undefined };
  } catch { /* not signed in */ }
  return null;
}

const requestUri = () => typeof location !== 'undefined' && /^https?:/.test(location.origin) ? location.origin : 'http://localhost';

export class ChatClient {
  auth: Auth | null;
  private idToken = '';
  private expires = 0;
  private refreshing: Promise<string> | null = null;
  constructor(private store: Store | null, private cfg: ChatConfig = CHAT_CONFIG) { this.auth = loadAuth(store); }

  private save(): void {
    try { if (this.auth) this.store?.setItem(AUTH_KEY, JSON.stringify(this.auth)); else this.store?.removeItem(AUTH_KEY); } catch { /* private mode */ }
  }
  setName(name: string): void { if (this.auth) { this.auth.name = name; this.save(); } }

  async signIn(provider: Provider, idToken: string, rawNonce?: string): Promise<Auth> {
    if (!this.cfg.apiKey) throw new ChatError('setup', 'Chat sign-in is being set up');
    const j = await this.post(`https://identitytoolkit.googleapis.com/v1/accounts:signInWithIdp?key=${this.cfg.apiKey}`, signInBody(provider, idToken, requestUri(), rawNonce));
    if (typeof j.idToken !== 'string' || typeof j.refreshToken !== 'string' || typeof j.localId !== 'string') throw new ChatError('auth', "Couldn't sign in, try again");
    this.auth = { uid: j.localId, refresh: j.refreshToken, src: provider };
    this.adopt(j.idToken, j.expiresIn);
    this.save();
    return this.auth;
  }
  /**
   * Link the other provider to this account. The reply must be the same uid, otherwise the old session stays and
   * this throws with the reason in `code` (see linkErrorText).
   */
  async link(provider: Provider, providerToken: string, rawNonce?: string): Promise<void> {
    const a = this.auth;
    if (!a) throw new ChatError('auth', 'Sign in to use Chat');
    const t = await this.token();
    let j: Record<string, unknown>;
    try {
      j = await this.post(`https://identitytoolkit.googleapis.com/v1/accounts:signInWithIdp?key=${this.cfg.apiKey}`, linkBody(provider, providerToken, t, requestUri(), rawNonce));
    } catch (e) {
      if (e instanceof ChatError) throw new ChatError(e.kind, linkErrorText(e.code, provider), e.code);
      throw e;
    }
    const r = linkResult(j, a.uid);
    if (!r.ok) throw new ChatError('auth', linkErrorText(r.code, provider), r.code);
    if (this.auth !== a) return; // signed out meanwhile
    a.refresh = r.refresh;
    this.adopt(r.idToken, r.expiresIn);
    this.save();
  }

  /** The providers on this account (accounts:lookup). */
  async providers(): Promise<Provider[]> {
    const t = await this.token();
    return linkedProviders(await this.post(`https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=${this.cfg.apiKey}`, { idToken: t }));
  }

  private adopt(token: string, expiresIn: unknown): void {
    this.idToken = token;
    const s = Number(expiresIn) || 3600;
    this.expires = Date.now() + (s - 120) * 1000;
  }
  private async post(url: string, body: unknown, form = false): Promise<Record<string, unknown>> {
    let r: Response;
    try {
      r = await fetch(url, form
        ? { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: body as string }
        : { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
    } catch { throw new ChatError('net', "Couldn't reach Chat, check your connection"); }
    const j = await r.json().catch(() => ({})) as Record<string, unknown>;
    const code = String((j.error as { message?: unknown } | undefined)?.message ?? '');
    if (!r.ok) throw new ChatError(r.status >= 400 && r.status < 500 ? 'auth' : 'net', r.status >= 500 ? "Chat isn't reachable right now" : "Couldn't sign in, try again", code);
    return j;
  }

  /** A fresh id token, refreshed from the saved refresh token when needed. */
  async token(): Promise<string> {
    if (!this.auth) throw new ChatError('auth', 'Sign in to use Chat');
    if (this.idToken && Date.now() < this.expires) return this.idToken;
    if (!this.refreshing) {
      this.refreshing = (async () => {
        const a = this.auth!;
        try {
          const j = await this.post(`https://securetoken.googleapis.com/v1/token?key=${this.cfg.apiKey}`, `grant_type=refresh_token&refresh_token=${encodeURIComponent(a.refresh)}`, true);
          if (typeof j.id_token !== 'string') throw new ChatError('auth', 'Sign in again to use Chat');
          if (typeof j.refresh_token === 'string' && this.auth) { this.auth.refresh = j.refresh_token; this.save(); }
          this.adopt(j.id_token, j.expires_in);
          return j.id_token;
        } catch (e) {
          // a refused refresh token (account deleted or disabled) signs this device out; a network error doesn't
          if (e instanceof ChatError && e.kind === 'auth') this.signOutLocal();
          throw e;
        } finally { this.refreshing = null; }
      })();
    }
    return this.refreshing;
  }

  url(path: string, query = '', token = ''): string {
    const p = path ? `/mm_chat/${path}.json` : '/mm_chat.json';
    const qs = [query, token ? `auth=${encodeURIComponent(token)}` : ''].filter(Boolean).join('&');
    return `${this.cfg.dbUrl}${p}${qs ? '?' + qs : ''}`;
  }

  /** One database call; `path` is under /mm_chat ("" for the multi-path PATCH at /mm_chat itself). */
  async call(method: 'GET' | 'PUT' | 'PATCH' | 'POST' | 'DELETE', path: string, body?: unknown, query = ''): Promise<unknown> {
    const t = await this.token();
    let r: Response;
    try {
      r = await fetch(this.url(path, query, t), { method, headers: body === undefined ? undefined : { 'Content-Type': 'application/json' }, body: body === undefined ? undefined : JSON.stringify(body) });
    } catch { throw new ChatError('net', "Couldn't reach Chat, check your connection"); }
    if (r.status === 401 || r.status === 403) throw new ChatError('denied', 'Chat refused that');
    if (!r.ok) throw new ChatError('net', "Chat isn't reachable right now");
    return r.json().catch(() => null);
  }

  /**
   * A live stream of `path` (server-sent events). Reconnects with a fresh token after auth_revoked, cancel or an
   * error, backing off up to 30 s. Returns the function that stops it.
   */
  listen(path: string, query: string, on: (event: string, path: string, data: unknown) => void, state?: (ok: boolean) => void): () => void {
    let es: EventSource | null = null, stopped = false, backoff = 1000, timer = 0;
    const retry = () => {
      es?.close(); es = null;
      if (stopped) return;
      state?.(false);
      timer = setTimeout(open, backoff) as unknown as number;
      backoff = Math.min(backoff * 2, 30_000);
    };
    const handle = (ev: string) => (e: MessageEvent) => {
      backoff = 1000;
      try {
        const j = JSON.parse(e.data) as { path?: string; data?: unknown };
        if (typeof j.path === 'string') on(ev, j.path, j.data ?? null);
      } catch { /* not ours */ }
    };
    const open = async () => {
      if (stopped) return;
      let t: string;
      try { t = await this.token(); } catch (e) { if (!(e instanceof ChatError && e.kind === 'auth')) retry(); else state?.(false); return; }
      if (stopped) return;
      es = new EventSource(this.url(path, query, t));
      es.onopen = () => state?.(true);
      es.addEventListener('put', handle('put') as EventListener);
      es.addEventListener('patch', handle('patch') as EventListener);
      const again = () => { this.idToken = ''; retry(); };
      es.addEventListener('auth_revoked', again);
      es.addEventListener('cancel', again);
      es.onerror = () => { if (es && es.readyState === EventSource.CLOSED) retry(); else state?.(false); };
    };
    void open();
    return () => { stopped = true; clearTimeout(timer); es?.close(); es = null; };
  }

  /** Forget the account on this device only. */
  signOutLocal(): void { this.auth = null; this.idToken = ''; this.expires = 0; this.save(); }

  /** Delete the Firebase account (after the caller has cleaned up the account's data). */
  async deleteAccount(): Promise<void> {
    const t = await this.token();
    await this.post(`https://identitytoolkit.googleapis.com/v1/accounts:delete?key=${this.cfg.apiKey}`, { idToken: t });
  }
}
