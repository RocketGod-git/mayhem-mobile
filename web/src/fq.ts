/**
 * FQ, the frequency directory: the logic under its screens, with no DOM and no network (fq-data.ts loads, fq-ui.ts
 * draws). The Android (core/atlas/Fq.kt) and iOS (MayhemCore/core/atlas/Fq.swift) twins follow this file and its tests.
 *
 * It reads the Agency Atlas tiles as they are (atlas.ts, format v1) and two optional sidecars the atlas build writes
 * under {ATLAS_BASE}fq/ (tools/atlas/places.mjs):
 *   fq/index.json     { v:1, built, n:[name shard keys], z:[postal shard keys], x:bool, credits:[...] }
 *   fq/n/{p}.json     { v:1, p:[[name, admin, cc, lat1e4, lon1e4, size, "c"|"k"], ...] }     p = placeShard(fold)
 *   fq/z/{p}.json     { v:1, z:[[code, cc, place, admin, lat1e4, lon1e4], ...] }              p = postalShard(code)
 *   fq/x/{tile}.json  { v:1, n, h, t:["", "PW|FB2", ...], i:[...] }   per lic row: FCC radio service | station class
 *   fq/w/...          the worldwide name index (tools/atlas/names.mjs, index.json "w"; see "worldwide name search")
 * Without them FQ still searches frequencies, names, call signs, airports and categories around the device.
 */
import {
  ATLAS_BASE, ATLAS_TOL_HZ, ATLAS_MOBILE_PAD_KM, AIR_LO, AIR_HI, MIL_AIR_LO, MIL_AIR_HI,
  agencyKey, titleName, kmBetween, licSource, airTuneHz, isVoiceType,
  type AtlasKind, type AtlasMode, type AtlasTile,
} from './atlas.js';
import { segmentOf } from './bands.js';
import { KM_PER_MI, type UnitSystem } from './units.js';
import { cbChannel, cbName, CB_CHANNELS } from './dsp/cb/plan.js';
import { gmrsChan, gmrsTitle, GMRS_CHANNELS, MURS_CHANNELS } from './dsp/gmrs/plan.js';

/** Where the sidecars are served. */
export const FQ_BASE = ATLAS_BASE + 'fq/';
/** Near me: licensees with a site within this (km). */
export const FQ_NEAR_KM = 25;
/** Airports listed near me within this (km). */
export const FQ_AIR_KM = 40;
/** A frequency query looks this far around the reference (km). */
export const FQ_FREQ_KM = 80;
/** A frequency typed with decimals also lists what is licensed within this of it (Hz). */
export const FQ_NEARBY_HZ = 12_500;
/** Tiles kept parsed at once (an LA tile is 46,000 rows). */
export const FQ_TILE_CACHE = 16;

// ---- rows --------------------------------------------------------------------------------------------------------

export interface FqRow {
  hz: number; name: string; key: string; kind: AtlasKind; mode: AtlasMode;
  lat: number; lon: number; radiusKm: number; call: string; src: string;
  /** The tile it came from and its place in that tile's lic list (what a fq/x sidecar is keyed by). */
  tile: string; i: number;
}
export interface FqAirRow { hz: number; ident: string; name: string; type: string; desc: string; lat: number; lon: number }
export interface FqTile { key: string; rows: FqRow[]; air: FqAirRow[]; n: number; hash: number }

const KINDS = new Set(['ps', 'gov', 'util', 'trans', 'biz', 'air', 'other']);
const MODES = new Set(['P25', 'DMR', 'NXDN', 'TETRA', 'analog', 'other']);

/**
 * FNV-1a (32 bit) over every lic row as `${hz},${call};` in the tile's order: the same as the build's placeHash(), so
 * a sidecar is only used with the tile it was written for.
 */
export function tileHash(rows: ArrayLike<[number, string]> | [number, string][]): number {
  let h = 2166136261;
  for (let k = 0; k < rows.length; k++) {
    const s = `${rows[k][0]},${rows[k][1]};`;
    for (let i = 0; i < s.length; i++) { h ^= s.charCodeAt(i); h = Math.imul(h, 16777619) >>> 0; }
  }
  return h >>> 0;
}

/** A tile as FQ reads it. A bad row is skipped (it still counts for the hash, which is over the file as written). */
export function parseTile(key: string, t: AtlasTile | null | undefined): FqTile {
  const rows: FqRow[] = [], air: FqAirRow[] = [];
  const lic = t && Array.isArray(t.lic) ? t.lic : [];
  const names = t && Array.isArray(t.names) ? t.names : [];
  const keys = names.map(n => typeof n === 'string' ? agencyKey(n) : '');
  let h = 2166136261;
  for (let i = 0; i < lic.length; i++) {
    const r = lic[i];
    const call = String(r?.[7] ?? '');
    const s = `${r?.[0]},${call};`;
    for (let c = 0; c < s.length; c++) { h ^= s.charCodeAt(c); h = Math.imul(h, 16777619) >>> 0; }
    const name = names[r?.[1]];
    if (!r || typeof name !== 'string' || !Number.isFinite(r[0])) continue;
    const lat = r[4] / 1e4, lon = r[5] / 1e4;
    rows.push({
      hz: r[0], name, key: keys[r[1]], kind: (KINDS.has(r[2]) ? r[2] : 'other') as AtlasKind, mode: (MODES.has(r[3]) ? r[3] : 'other') as AtlasMode,
      lat, lon, radiusKm: Math.max(0, Number(r[6]) || 0), call, src: licSource(call, lat, r[8]), tile: key, i,
    });
  }
  for (const a of (t && Array.isArray(t.air) ? t.air : [])) {
    if (!a || !Number.isFinite(a[0])) continue;
    air.push({ hz: a[0], ident: String(a[1]), name: String(a[2]), type: String(a[3]).toUpperCase(), desc: String(a[4] ?? ''), lat: a[5] / 1e4, lon: a[6] / 1e4 });
  }
  return { key, rows, air, n: lic.length, hash: h >>> 0 };
}

/** The tiles a circle touches, the center tile first, at most [max] of them (longitude wraps at the date line). */
export function tilesForRadius(lat: number, lon: number, km: number, max = FQ_TILE_CACHE): string[] {
  const dLat = km / 111.2, dLon = km / (111.2 * Math.max(0.05, Math.cos(lat * Math.PI / 180)));
  const y0 = Math.max(-90, Math.floor(lat - dLat)), y1 = Math.min(89, Math.floor(lat + dLat));
  const x0 = Math.floor(lon - dLon), x1 = Math.floor(lon + dLon);
  const out: { k: string; d: number }[] = [];
  for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) {
    let xx = x; while (xx < -180) xx += 360; while (xx > 179) xx -= 360;
    const k = `${y}_${xx}`;
    if (!out.some(o => o.k === k)) out.push({ k, d: Math.hypot(y + 0.5 - lat, (x + 0.5 - lon) * Math.cos(lat * Math.PI / 180)) });
  }
  return out.sort((a, b) => a.d - b.d).slice(0, max).map(o => o.k);
}

/** Every row of some tiles, by frequency: what one search reads. */
export class FqSet {
  readonly rows: FqRow[];
  readonly air: FqAirRow[];
  readonly tiles: string[];
  constructor(tiles: (FqTile | null | undefined)[]) {
    const rows: FqRow[] = [], air: FqAirRow[] = [], keys: string[] = [];
    for (const t of tiles) { if (!t) continue; keys.push(t.key); for (const r of t.rows) rows.push(r); for (const a of t.air) air.push(a); }
    this.rows = rows.sort((a, b) => a.hz - b.hz); this.air = air; this.tiles = keys;
  }
  get empty(): boolean { return !this.rows.length && !this.air.length; }
  /** The rows from [lo] to [hi] (Hz, both included). */
  range(lo: number, hi: number): FqRow[] {
    const l = this.rows; let a = 0, b = l.length;
    while (a < b) { const m = (a + b) >> 1; if (l[m].hz < lo) a = m + 1; else b = m; }
    const out: FqRow[] = [];
    for (let i = a; i < l.length && l[i].hz <= hi; i++) out.push(l[i]);
    return out;
  }
}

// ---- the query ---------------------------------------------------------------------------------------------------

/** The words FQ reads as a category. 'safety' to 'biz' are license kinds, the name words are read from the licensee. */
export type FqCat = 'safety' | 'police' | 'fire' | 'ems' | 'school' | 'gov' | 'util' | 'trans' | 'rail' | 'air' | 'biz'
  | 'ham' | 'marine' | 'weather' | 'gmrs' | 'murs' | 'cb' | 'P25' | 'DMR' | 'NXDN' | 'TETRA' | 'analog';
const CAT_WORDS: Record<string, FqCat> = {
  safety: 'safety', 'public safety': 'safety', ps: 'safety', emergency: 'safety',
  police: 'police', sheriff: 'police', sheriffs: 'police', pd: 'police', cops: 'police', law: 'police', patrol: 'police',
  fire: 'fire', fd: 'fire', firefighters: 'fire',
  ems: 'ems', ambulance: 'ems', paramedic: 'ems', paramedics: 'ems', medic: 'ems', rescue: 'ems',
  school: 'school', schools: 'school', college: 'school', university: 'school',
  gov: 'gov', government: 'gov',
  utility: 'util', utilities: 'util', water: 'util', power: 'util', electric: 'util', gas: 'util',
  transit: 'trans', transport: 'trans', transportation: 'trans', bus: 'trans',
  rail: 'rail', railroad: 'rail', railway: 'rail', train: 'rail', trains: 'rail',
  air: 'air', aviation: 'air', airport: 'air', airports: 'air', airband: 'air', tower: 'air',
  business: 'biz', biz: 'biz',
  ham: 'ham', amateur: 'ham', repeater: 'ham', repeaters: 'ham',
  marine: 'marine', boat: 'marine', boats: 'marine', ship: 'marine', ships: 'marine', maritime: 'marine',
  weather: 'weather', noaa: 'weather', wx: 'weather',
  gmrs: 'gmrs', frs: 'gmrs', murs: 'murs', cb: 'cb',
  p25: 'P25', dmr: 'DMR', nxdn: 'NXDN', tetra: 'TETRA', analog: 'analog', fm: 'analog',
};
/** The categories that are a channel plan rather than licensees. */
export const PLAN_CATS: FqCat[] = ['ham', 'marine', 'weather', 'gmrs', 'murs', 'cb'];
export const MODE_CATS: FqCat[] = ['P25', 'DMR', 'NXDN', 'TETRA', 'analog'];

export type FqReading =
  /** A frequency. exact: typed with decimals (or as Hz/kHz), matched within ATLAS_TOL_HZ; else the whole MHz [lo, hi). */
  | { t: 'freq'; hz: number; lo: number; hi: number; exact: boolean }
  | { t: 'zip'; code: string }
  | { t: 'airport'; ident: string }
  | { t: 'call'; call: string }
  | { t: 'place'; text: string }
  | { t: 'name'; text: string };
export interface FqQuery {
  raw: string;
  /** Every way the text can be read, the likeliest first. */
  readings: FqReading[];
  /** The category words in it ("pasadena fire" is fire, in Pasadena). */
  cats: FqCat[];
  /** The text once the category words are taken out. */
  rest: string;
}

const MHZ_MAX = 6_000;
/**
 * A number as a frequency. "155.475", "155,475 MHz", "460.1", "460100000", "7200k", "1.09 GHz" are exact; a whole
 * number of MHz with no decimals ("460") is the whole MHz. Null when it is not one.
 */
export function parseFreq(text: string): FqReading | null {
  const s = text.trim().toLowerCase().replace(/(\d),(\d)/g, '$1.$2').replace(/\s+/g, '');
  const m = /^(\d+(?:\.\d*)?|\.\d+)(mhz|m|khz|k|hz|ghz|g)?$/.exec(s);
  if (!m) return null;
  const v = Number(m[1]), unit = m[2] ?? '', dec = m[1].includes('.');
  if (!Number.isFinite(v) || v <= 0) return null;
  let hz: number;
  if (unit === 'khz' || unit === 'k') hz = v * 1e3;
  else if (unit === 'hz') hz = v;
  else if (unit === 'ghz' || unit === 'g') hz = v * 1e9;
  else if (!unit && !dec && v >= 1e6) hz = v;                       // 460100000
  else {
    if (!unit && !dec && (m[1].length === 5 || v > MHZ_MAX)) return null;   // a ZIP, or no frequency
    if (v > MHZ_MAX) return null;
    hz = v * 1e6;
    if (!dec) return { t: 'freq', hz: Math.round(hz), lo: Math.round(hz), hi: Math.round(hz + 1e6 - 1), exact: false };
  }
  hz = Math.round(hz);
  if (hz < 100_000 || hz > MHZ_MAX * 1e6) return null;
  return { t: 'freq', hz, lo: hz, hi: hz, exact: true };
}

/** A US ZIP, a Canadian FSA or postal code, a UK outward code, an Australian postcode, a Polish code. */
export function parsePostal(text: string): string | null {
  const s = text.trim().toUpperCase();
  if (/^\d{5}(-\d{4})?$/.test(s)) return s.slice(0, 5);
  if (/^[A-Z]\d[A-Z](\s?\d[A-Z]\d)?$/.test(s)) return s.slice(0, 3);
  if (/^\d{2}-\d{3}$/.test(s)) return s.replace('-', '');
  if (/^[A-Z]{1,2}\d[A-Z\d]?(\s?\d[A-Z]{2})?$/.test(s) && /\d/.test(s) && s.length <= 8) return s.split(/\s/)[0].replace(/\s/g, '');
  return null;
}
/** A license call sign: letters and digits, starting with a letter, a digit in it (WQNY590, KTA903, XKC467, VX9DR). */
export const isCallSign = (s: string) => /^[A-Z]{1,4}\d[A-Z0-9]{0,5}$/.test(s) && s.length >= 4 && s.length <= 9;
/** An airport ident as OurAirports writes it: 4 letters (KLAX), or 3 (LAX, read as KLAX too in the US). */
export const isAirportIdent = (s: string) => /^[A-Z]{3,4}$/.test(s) || /^[A-Z]{2}\d{2}$/.test(s) || /^\d[A-Z]\d$/.test(s);

/** The text as readings, in order: frequency, postal code, airport, call sign, then place and agency name. */
export function parseQuery(raw: string): FqQuery {
  const text = raw.trim().replace(/\s+/g, ' ');
  const readings: FqReading[] = [];
  const f = parseFreq(text);
  if (f) readings.push(f);
  // category words: whole words, and "public safety" as one
  const cats: FqCat[] = [];
  let rest = text;
  const low = ` ${text.toLowerCase()} `;
  if (low.includes(' public safety ')) { cats.push('safety'); rest = ` ${rest} `.replace(/ public safety /i, ' ').trim(); }
  rest = rest.split(' ').filter(w => { const c = CAT_WORDS[w.toLowerCase()]; if (c && !f) { if (!cats.includes(c)) cats.push(c); return false; } return true; }).join(' ');
  if (!f && rest) {
    const up = rest.toUpperCase();
    const zip = parsePostal(rest);
    if (zip && /\d/.test(zip)) readings.push({ t: 'zip', code: zip });
    if (isAirportIdent(up)) readings.push({ t: 'airport', ident: up });
    if (isCallSign(up.replace(/\s/g, ''))) readings.push({ t: 'call', call: up.replace(/\s/g, '') });
    if (/\p{L}/u.test(rest) && rest.length >= 2) readings.push({ t: 'place', text: rest }, { t: 'name', text: rest });
    // a 4 digit Australian postcode when it is not read as MHz
    if (!zip && /^\d{4}$/.test(rest)) readings.push({ t: 'zip', code: rest });
  } else if (f && /^\d{4}$/.test(text)) readings.push({ t: 'zip', code: text });
  return { raw, readings, cats, rest };
}

// ---- places ------------------------------------------------------------------------------------------------------

/** Twins of tools/atlas/places.mjs: how a name and a postal code are compared and which shard holds them. */
export function placeFold(s: string): string {
  return String(s || '').normalize('NFD').replace(/[̀-ͯ]/g, '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
}
export const placeShard = (fold: string) => (fold.replace(/ /g, '') + '__').slice(0, 2);
export const postalFold = (s: string) => String(s || '').toUpperCase().replace(/[^A-Z0-9]/g, '');
export const postalShard = (fold: string) => (fold.toLowerCase() + '__').slice(0, 2);

export interface FqIndex { v: number; built: string; n: string[]; z: string[]; x: boolean; credits: string[]; w?: FqWorldIndex | null }
/** A place to search around: a city ('c'), county ('k'), postal code ('z'), airport ('a') or the device ('me'). */
export interface FqPlace { name: string; admin: string; cc: string; lat: number; lon: number; size: number; type: 'c' | 'k' | 'z' | 'a' | 'me'; code?: string }

export function parseIndex(j: unknown): FqIndex | null {
  const o = j as Partial<FqIndex> | null;
  if (!o || o.v !== 1) return null;
  return { v: 1, built: String(o.built ?? ''), n: Array.isArray(o.n) ? o.n.map(String) : [], z: Array.isArray(o.z) ? o.z.map(String) : [], x: o.x === true, credits: Array.isArray(o.credits) ? o.credits.filter(c => typeof c === 'string') : [], w: parseWorldIndex(o.w) };
}
export function parsePlaces(j: unknown): FqPlace[] {
  const o = j as { v?: number; p?: unknown[] } | null;
  if (!o || o.v !== 1 || !Array.isArray(o.p)) return [];
  const out: FqPlace[] = [];
  for (const r of o.p as unknown[][]) {
    if (!Array.isArray(r) || typeof r[0] !== 'string') continue;
    const lat = Number(r[3]) / 1e4, lon = Number(r[4]) / 1e4;
    if (!Number.isFinite(lat) || !Number.isFinite(lon)) continue;
    out.push({ name: r[0], admin: String(r[1] ?? ''), cc: String(r[2] ?? ''), lat, lon, size: Number(r[5]) || 0, type: r[6] === 'k' ? 'k' : 'c' });
  }
  return out;
}
export function parseZips(j: unknown): FqPlace[] {
  const o = j as { v?: number; z?: unknown[] } | null;
  if (!o || o.v !== 1 || !Array.isArray(o.z)) return [];
  const out: FqPlace[] = [];
  for (const r of o.z as unknown[][]) {
    if (!Array.isArray(r) || typeof r[0] !== 'string') continue;
    const lat = Number(r[4]) / 1e4, lon = Number(r[5]) / 1e4;
    if (!Number.isFinite(lat) || !Number.isFinite(lon)) continue;
    out.push({ name: String(r[2] ?? r[0]), admin: String(r[3] ?? ''), cc: String(r[1] ?? ''), lat, lon, size: 0, type: 'z', code: r[0] });
  }
  return out;
}

/** How likely a place is the one meant: bigger and nearer wins (Pasadena CA from Los Angeles, Paris France from anywhere far). */
export function placeScore(p: FqPlace, ref: { lat: number; lon: number } | null): number {
  const size = p.type === 'k' ? p.size * 300 : p.type === 'z' ? 20_000 : p.size;
  const km = ref ? kmBetween(ref.lat, ref.lon, p.lat, p.lon) : 2_000;
  return Math.log10(Math.max(10, size)) - 1.5 * Math.log10(1 + km / 50);
}
/**
 * The places a shard holds for [text], best first: the exact name, or its name with " county" or " city" after it,
 * then (three letters or more) names that start with it.
 */
export function findPlaces(rows: FqPlace[], text: string, ref: { lat: number; lon: number } | null, max = 6): FqPlace[] {
  const q = placeFold(text); if (!q) return [];
  const scored: { p: FqPlace; s: number }[] = [];
  for (const p of rows) {
    const f = placeFold(p.name);
    let bonus: number;
    if (f === q) bonus = 3;
    else if (f === `${q} county` || f === `${q} city` || f === `city of ${q}`) bonus = 2;
    else if (q.length >= 3 && f.startsWith(q)) bonus = 0;
    else continue;
    scored.push({ p, s: bonus + placeScore(p, ref) });
  }
  scored.sort((a, b) => b.s - a.s);
  const seen = new Set<string>(), out: FqPlace[] = [];
  for (const { p } of scored) { const id = `${placeFold(p.name)}|${p.admin}|${p.cc}`; if (seen.has(id)) continue; seen.add(id); out.push(p); if (out.length >= max) break; }
  return out;
}
/** The postal codes matching [code], the device's country (nearest) first. */
export function findZips(rows: FqPlace[], code: string, ref: { lat: number; lon: number } | null): FqPlace[] {
  const c = postalFold(code);
  return rows.filter(r => r.code === c || (c.length === 3 && r.code?.startsWith(c) && r.cc === 'CA'))
    .map(p => ({ p, km: ref ? kmBetween(ref.lat, ref.lon, p.lat, p.lon) : 0 })).sort((a, b) => a.km - b.km).map(x => x.p);
}
/** How far around a place FQ looks (km): a city by its size, a county by its area, a postal code a few km. */
export function placeRadius(p: FqPlace): number {
  if (p.type === 'me') return FQ_NEAR_KM;
  if (p.type === 'z') return 6;
  if (p.type === 'a') return 8;
  if (p.type === 'k') return Math.round(Math.min(40, Math.max(10, Math.sqrt(p.size / Math.PI))));
  return Math.round(Math.min(25, Math.max(3, 2 + Math.sqrt(p.size) / 90)));
}
/** A place as the strip says it: "Pasadena, CA", "Toronto, ON", "91101 Pasadena, CA". */
export function placeLabel(p: FqPlace): string {
  const where = p.cc === 'US' || p.cc === 'CA' || p.cc === 'AU' ? p.admin : p.admin ? `${p.admin}, ${p.cc}` : p.cc;
  if (p.type === 'a') return p.admin ? `${p.code} ${p.admin}` : p.code ?? p.name;
  const main = p.type === 'z' ? `${p.code} ${p.name}` : p.name;
  return where ? `${main}, ${where}` : main;
}

// ---- kinds and names ---------------------------------------------------------------------------------------------

/** The sections results are grouped in, in order. Business and roaming are folded. */
export type FqSec = 'ps' | 'gov' | 'util' | 'trans' | 'air' | 'other' | 'biz' | 'roam';
export const SEC_ORDER: FqSec[] = ['ps', 'gov', 'util', 'trans', 'air', 'other', 'biz', 'roam'];
export const SEC_FOLDED = new Set<FqSec>(['biz', 'roam']);
export const SEC_LABEL: Record<FqSec, string> = { ps: 'Safety', gov: 'Gov', util: 'Utility', trans: 'Transit', air: 'Air', other: 'Other', biz: 'Business', roam: 'Roaming' };
/** The family color each section wears (CSS custom property names, styles.css). */
export const SEC_COLOR: Record<FqSec, string> = { ps: '--fam-safety', gov: '--fam-voice', util: '--fam-util', trans: '--fam-bcast', air: '--fam-air', other: '--fam-sea', biz: '--fq-biz', roam: '--muted' };
/** Which kind counts for an agency with rows of several: the most specific, business last. */
const KIND_RANK: Record<AtlasKind, number> = { ps: 0, gov: 1, util: 2, trans: 3, air: 4, other: 5, biz: 6 };

/** Words the licensee's name says (the same words the atlas build reads for public safety). */
const NAME_RX: Partial<Record<FqCat, RegExp>> = {
  police: /\b(POLICE|SHERIFFS?|LASD|PD|MARSHALS?|HIGHWAY PATROL|STATE PATROL|CHP|LAW ENFORCEMENT|CORRECTIONS?|CORRECTIONAL|RCMP|OPP|CONSTABULARY|POLICIA|POLICJA|GENDARMERIE)\b/,
  fire: /\b(FIRE|FIREFIGHTERS?|LACOFD|FD|FIRE PROTECTION|FIRE DISTRICT|RURAL FIRE|COUNTRY FIRE|POMPIERS?|BOMBEIROS|STRAZ)\b/,
  ems: /\b(EMS|AMBULANCE|PARAMEDICS?|RESCUE|EMERGENCY MEDICAL|SAMU)\b/,
  school: /\b(SCHOOLS?|COLLEGE|UNIVERSITY|USD|ISD|ACADEMY|SCHOOL DISTRICT)\b/,
  rail: /\b(RAIL|RAILWAY|RAILROAD|RAILWAYS|METROLINK|AMTRAK|BNSF|UNION PACIFIC|CSX|NORFOLK SOUTHERN|CPKC|CANADIAN PACIFIC|CANADIAN NATIONAL|VIA RAIL)\b/,
};
/** Whether an agency matches a category word. */
export function catMatches(cat: FqCat, a: { key: string; kind: AtlasKind; modes: Partial<Record<AtlasMode, number>> }): boolean {
  switch (cat) {
    case 'safety': return a.kind === 'ps';
    case 'gov': return a.kind === 'gov';
    case 'util': return a.kind === 'util';
    case 'trans': return a.kind === 'trans';
    case 'air': return a.kind === 'air';
    case 'biz': return a.kind === 'biz';
    case 'P25': case 'DMR': case 'NXDN': case 'TETRA': case 'analog': return !!a.modes[cat];
    default: { const rx = NAME_RX[cat]; return !!rx && rx.test(a.key); }
  }
}

// ---- agencies ----------------------------------------------------------------------------------------------------

export interface FqAgency {
  key: string; name: string; kind: AtlasKind; src: string;
  /** Every row of it in the area (or on the frequency) searched. */
  rows: FqRow[];
  /** Its distinct frequencies (Hz), low to high. */
  freqs: number[];
  /** How many of its frequencies each mode carries. */
  modes: Partial<Record<AtlasMode, number>>;
  sites: number; calls: string[];
  /** The nearest FIXED site (km). For a license with only mobile rows, the distance to the center of its operating area. */
  km: number;
  /** For a license with only mobile rows, the radius of its operating area (km); 0 for one with a fixed site. */
  areaKm: number;
  /** It has a fixed site in the area; false for a license that only roams here (a mobile operating area). */
  fixed: boolean;
  /** Its name has the place's name in it (City of Pasadena, for Pasadena). */
  nameHit: boolean;
}
const uniqHz = (hzs: number[]) => {
  const out: number[] = [];
  for (const h of [...hzs].sort((a, b) => a - b)) if (!out.length || h - out[out.length - 1] > ATLAS_TOL_HZ) out.push(h);
  return out;
};
/** One agency from its rows, measured from [ref]. */
export function agencyOf(rows: FqRow[], ref: { lat: number; lon: number }, nameWords: string[] = []): FqAgency {
  let kind: AtlasKind = 'biz', km = Infinity, fixed = false;
  const srcs = new Map<string, number>(), siteSet = new Set<string>(), callSet = new Set<string>();
  for (const r of rows) {
    if (KIND_RANK[r.kind] < KIND_RANK[kind]) kind = r.kind;
    srcs.set(r.src, (srcs.get(r.src) ?? 0) + 1);
    if (r.call) callSet.add(r.call);
    const d = kmBetween(ref.lat, ref.lon, r.lat, r.lon);
    if (r.radiusKm === 0) { fixed = true; siteSet.add(`${r.lat},${r.lon}`); if (d < km) km = d; }
  }
  // mobile rows only: their position is the center of an operating area, not a site; the card says the area, not a distance
  let areaKm = 0;
  if (!fixed) for (const r of rows) { const d = kmBetween(ref.lat, ref.lon, r.lat, r.lon); if (d < km) { km = d; areaKm = r.radiusKm; } }
  const freqs = uniqHz(rows.map(r => r.hz));
  const modes: Partial<Record<AtlasMode, number>> = {};
  for (const f of freqs) {
    const m = rows.find(r => Math.abs(r.hz - f) <= ATLAS_TOL_HZ && r.mode !== 'other')?.mode ?? rows.find(r => Math.abs(r.hz - f) <= ATLAS_TOL_HZ)?.mode ?? 'other';
    modes[m] = (modes[m] ?? 0) + 1;
  }
  const key = rows[0]?.key ?? '';
  return {
    key, name: titleName(rows[0]?.name ?? key), kind, src: [...srcs].sort((a, b) => b[1] - a[1])[0]?.[0] ?? '',
    rows, freqs, modes, sites: siteSet.size, calls: [...callSet].sort(), km: Number.isFinite(km) ? km : 0, areaKm, fixed,
    nameHit: nameWords.length > 0 && nameWords.every(w => ` ${key} `.includes(` ${w} `)),
  };
}
/**
 * How far [p] is from an agency's nearest FIXED site (km), or null when it has none (mobile rows only). A detail card
 * measures from the device, while its result card measures from the place searched.
 */
export function nearestFixedKm(a: { rows: FqRow[] }, p: { lat: number; lon: number }): number | null {
  let km = Infinity;
  for (const r of a.rows) if (r.radiusKm === 0) km = Math.min(km, kmBetween(p.lat, p.lon, r.lat, r.lon));
  return Number.isFinite(km) ? km : null;
}
/** Rows grouped into agencies (by agencyKey). */
export function groupAgencies(rows: FqRow[], ref: { lat: number; lon: number }, nameWords: string[] = []): FqAgency[] {
  const by = new Map<string, FqRow[]>();
  for (const r of rows) { let l = by.get(r.key); if (!l) { l = []; by.set(r.key, l); } l.push(r); }
  return [...by.values()].map(l => agencyOf(l, ref, nameWords));
}

/**
 * Everything licensed around [ref] within [km]: fixed sites inside the circle, and mobile licenses whose operating
 * area covers the reference (their rows, all of them, for the roaming fold).
 */
export function areaRows(set: FqSet, ref: { lat: number; lon: number }, km: number): FqRow[] {
  const out: FqRow[] = [];
  const dLat = km / 111.2 + 0.01;
  for (const r of set.rows) {
    if (r.radiusKm === 0) { if (Math.abs(r.lat - ref.lat) > dLat) continue; if (kmBetween(ref.lat, ref.lon, r.lat, r.lon) <= km) out.push(r); }
    else if (kmBetween(ref.lat, ref.lon, r.lat, r.lon) <= r.radiusKm + ATLAS_MOBILE_PAD_KM) out.push(r);
  }
  return out;
}

/** The rows a frequency reading matches where [ref] is: exact within the tolerance, or in the whole MHz. */
export function freqRows(set: FqSet, f: Extract<FqReading, { t: 'freq' }>, ref: { lat: number; lon: number }, km = FQ_FREQ_KM, around = 0): FqRow[] {
  const lo = f.exact ? f.hz - ATLAS_TOL_HZ - around : f.lo, hi = f.exact ? f.hz + ATLAS_TOL_HZ + around : f.hi;
  return set.range(lo, hi).filter(r => {
    const d = kmBetween(ref.lat, ref.lon, r.lat, r.lon);
    return r.radiusKm === 0 ? d <= km : d <= r.radiusKm + ATLAS_MOBILE_PAD_KM;
  });
}
/** Whether a row is on the frequency typed (within the atlas tolerance). */
export const onFreq = (hz: number, target: number) => Math.abs(hz - target) <= ATLAS_TOL_HZ;

/** The rows with a call sign, anywhere in the set. */
export const callRows = (set: FqSet, call: string) => { const c = call.toUpperCase(); return set.rows.filter(r => r.call.toUpperCase() === c); };

/**
 * Whether an agency name matches the text: every word of it starts a word of the name, or (four letters or more) the
 * text with its spaces taken out is inside the name with its spaces taken out ("LARICS", "LA-RICS", "pasadena water").
 */
export function nameMatches(key: string, text: string): boolean {
  const q = agencyKey(text); if (!q) return false;
  const words = ` ${key}`;
  if (q.split(' ').every(w => words.includes(` ${w}`))) return true;
  const cq = q.replace(/ /g, '');
  return cq.length >= 4 && key.replace(/ /g, '').includes(cq);
}
export const nameRows = (set: FqSet, text: string) => {
  const hit = new Map<string, boolean>();
  return set.rows.filter(r => { let h = hit.get(r.key); if (h === undefined) { h = nameMatches(r.key, text); hit.set(r.key, h); } return h; });
};

// ---- sections ----------------------------------------------------------------------------------------------------

export interface FqSection { sec: FqSec; agencies: FqAgency[]; folded: boolean }
export interface FqFilter { sec: FqSec | 'all'; mode: AtlasMode | '' }
/** The section an agency goes in: its kind, or the roaming fold when it has no fixed site in the area. */
export const secOf = (a: FqAgency): FqSec => !a.fixed ? 'roam' : a.kind === 'biz' ? 'biz' : a.kind as FqSec;
/** Within a section: the place's own agencies first, then nearest, then the bigger systems. */
export function rankAgencies(list: FqAgency[]): FqAgency[] {
  return [...list].sort((a, b) => Number(b.nameHit) - Number(a.nameHit) || a.km - b.km || b.freqs.length - a.freqs.length || a.name.localeCompare(b.name));
}
/** Counts per section and per mode (for the filter chips), before any filter. */
export function counts(list: FqAgency[]): { all: number; sec: Partial<Record<FqSec, number>>; mode: Partial<Record<AtlasMode, number>> } {
  const sec: Partial<Record<FqSec, number>> = {}, mode: Partial<Record<AtlasMode, number>> = {};
  for (const a of list) {
    const s = secOf(a); sec[s] = (sec[s] ?? 0) + 1;
    for (const m of Object.keys(a.modes) as AtlasMode[]) mode[m] = (mode[m] ?? 0) + 1;
  }
  return { all: list.length, sec, mode };
}
/**
 * Agencies into sections in SEC_ORDER, ranked inside. Business and roaming stay folded unless the filter asks for
 * them; a filter keeps one section and/or the agencies with a mode.
 */
export function sections(list: FqAgency[], filter: FqFilter = { sec: 'all', mode: '' }): FqSection[] {
  const by = new Map<FqSec, FqAgency[]>();
  for (const a of list) {
    if (filter.mode && !a.modes[filter.mode]) continue;
    const s = secOf(a);
    if (filter.sec !== 'all' && s !== filter.sec) continue;
    let l = by.get(s); if (!l) { l = []; by.set(s, l); } l.push(a);
  }
  return SEC_ORDER.filter(s => by.has(s)).map(s => ({ sec: s, agencies: rankAgencies(by.get(s)!), folded: SEC_FOLDED.has(s) && filter.sec !== s }));
}

// ---- airports ----------------------------------------------------------------------------------------------------

export interface FqAirChan { hz: number; type: string; desc: string }
export interface FqAirport { ident: string; name: string; lat: number; lon: number; km: number; chans: FqAirChan[]; uhf: FqAirChan[] }
/** The airports in a set with VHF voice channels (or military UHF ones), nearest first, channels low to high. */
export function airports(set: FqSet, ref: { lat: number; lon: number }, km = FQ_AIR_KM): FqAirport[] {
  const by = new Map<string, FqAirport>();
  for (const a of set.air) {
    const vhf = airTuneHz(a.hz), isVhf = vhf >= AIR_LO - 5_000 && vhf <= AIR_HI + 5_000 && isVoiceType(a.type), isUhf = a.hz >= MIL_AIR_LO && a.hz <= MIL_AIR_HI;
    if (!isVhf && !isUhf) continue;
    let p = by.get(a.ident);
    if (!p) { p = { ident: a.ident, name: a.name, lat: a.lat, lon: a.lon, km: kmBetween(ref.lat, ref.lon, a.lat, a.lon), chans: [], uhf: [] }; by.set(a.ident, p); }
    const list = isVhf ? p.chans : p.uhf, hz = isVhf ? vhf : a.hz;
    if (!list.some(c => c.hz === hz && c.type === a.type)) list.push({ hz, type: a.type, desc: a.desc });
  }
  return [...by.values()].filter(p => p.km <= km && (p.chans.length || p.uhf.length))
    .map(p => ({ ...p, chans: p.chans.sort((x, y) => x.hz - y.hz), uhf: p.uhf.sort((x, y) => x.hz - y.hz) })).sort((a, b) => a.km - b.km);
}
/** An airport's channel for a type, in the order a card lists them (tower, ground, ATIS first). */
const AIR_TYPE_ORDER = ['TWR', 'GND', 'ATIS', 'CTAF', 'UNIC', 'APP', 'DEP', 'CLD', 'DEL', 'A/D', 'ARR', 'AFIS', 'AWOS', 'ASOS'];
export const airTypeRank = (t: string) => { const i = AIR_TYPE_ORDER.findIndex(x => t.startsWith(x)); return i < 0 ? 99 : i; };
/** The first channel of each type, in card order (TWR 118.700, GND 121.650, ATIS 134.500). */
export function airSummary(a: FqAirport, max = 3): FqAirChan[] {
  const seen = new Set<string>(), out: FqAirChan[] = [];
  for (const c of [...a.chans].sort((x, y) => airTypeRank(x.type) - airTypeRank(y.type) || x.hz - y.hz)) {
    const t = AIR_TYPE_ORDER.find(x => c.type.startsWith(x)) ?? c.type;
    if (seen.has(t)) continue; seen.add(t); out.push(c); if (out.length >= max) break;
  }
  return out;
}
/** The idents a typed ident can be (LAX is KLAX in the US). */
export const identCandidates = (ident: string) => ident.length === 3 && /^[A-Z]{3}$/.test(ident) ? [`K${ident}`, ident] : [ident];

// ---- the band plan -----------------------------------------------------------------------------------------------

export type FqApp = 'fleet' | 'audio' | 'airband' | 'gmrs' | 'cb' | 'hamplus' | 'ham' | 'trains' | 'pager' | 'ais' | 'aprs' | 'adsb' | 'uat' | 'sondes';
export type FqMode = 'NFM' | 'AM' | 'WFM' | 'USB' | 'LSB';
/** Where LISTEN sends a frequency: the app, the frequency, the mode, and for Airband the field. */
export interface FqTarget { app: FqApp; hz: number; mode: FqMode; ident?: string; uhf?: boolean }
/** The color of the app a target opens (CSS custom property): blue Dispatch, green Audio, amber Airband. */
export const APP_COLOR: Record<FqApp, string> = {
  fleet: '--fam-voice', audio: '--fam-ham', airband: '--fam-air', gmrs: '--fam-duplex', cb: '--fam-duplex', hamplus: '--fam-sea', ham: '--fam-sea',
  trains: '--fam-bcast', pager: '--fam-safety', ais: '--fam-sea', aprs: '--fam-sea', adsb: '--fam-air', uat: '--fam-air', sondes: '--fam-space',
};
const near = (a: number, b: number, tol = ATLAS_TOL_HZ) => Math.abs(a - b) <= tol;
export const NOAA: [string, number][] = [['WX1', 162_550_000], ['WX2', 162_400_000], ['WX3', 162_475_000], ['WX4', 162_425_000], ['WX5', 162_450_000], ['WX6', 162_500_000], ['WX7', 162_525_000]];
const TRAINS: [string, number][] = [['EOT', 457_937_500], ['HOT', 452_937_500], ['DPU', 457_925_000]];
/** A VHF marine channel by its ship side frequency (international plan): 1 to 28 from 156.050, 60 to 88 from 156.025. */
export function marineChannel(hz: number): number {
  if (hz < 156_025_000 - 1_250 || hz > 157_425_000 + 1_250) return 0;
  const a = (hz - 156_000_000) / 50_000, b = (hz - 156_025_000) / 50_000;
  if (Math.abs(a - Math.round(a)) * 50_000 <= 1_250 && Math.round(a) >= 1 && Math.round(a) <= 28) return Math.round(a);
  if (Math.abs(b - Math.round(b)) * 50_000 <= 1_250 && Math.round(b) >= 0 && Math.round(b) <= 28) return 60 + Math.round(b);
  return 0;
}
export const marineHz = (ch: number) => ch >= 60 ? 156_025_000 + (ch - 60) * 50_000 : 156_000_000 + ch * 50_000;
/** The channels a marine card lists: distress and calling, bridge to bridge, the working ones, AIS. */
export const MARINE_LIST = [16, 9, 13, 6, 22, 68, 69, 71, 72, 78];

/** What the band plan calls a frequency: the named channel ("CB 19", "GMRS 20", "Marine 16", "WX2"), or the band's segment. */
export function planName(hz: number): string {
  const cb = cbChannel(hz); if (cb) return `CB ${cb}${cbName(cb) ? ' · ' + cbName(cb) : ''}`;
  const g = gmrsChan(hz); if (g) return g.kind === 'murs' ? gmrsTitle(g) : g.kind === 'frs' ? `FRS/GMRS ${g.id}` : g.kind === 'input' ? `GMRS ${g.id}` : `GMRS ${g.id}`;
  const wx = NOAA.find(([, f]) => near(f, hz)); if (wx) return `NOAA ${wx[0]}`;
  if (near(hz, 161_975_000) || near(hz, 162_025_000)) return 'AIS';
  const tr = TRAINS.find(([, f]) => near(f, hz, 700)); if (tr) return tr[0];
  if (near(hz, 144_390_000)) return 'APRS';
  if (near(hz, 121_500_000)) return 'Air guard';
  if (near(hz, 243_000_000)) return 'Military guard';
  if (near(hz, 1_090_000_000, 100_000)) return 'ADS-B';
  if (near(hz, 978_000_000, 100_000)) return 'UAT';
  const m = marineChannel(hz); if (m) return `Marine ${m}`;
  if (hz >= 929_000_000 && hz <= 932_000_000) return 'Pagers';
  if (hz >= 400_000_000 && hz <= 406_000_000) return 'Weather balloons';
  if (hz >= 88_000_000 && hz <= 108_000_000) return 'FM broadcast';
  if (hz >= AIR_LO && hz <= AIR_HI) return 'Airband';
  if (hz >= MIL_AIR_LO && hz < 380_000_000) return 'Military air';
  return segmentOf(hz);
}

/** The band a frequency row is grouped under on a detail card. */
export function bandName(hz: number): string {
  const m = hz / 1e6;
  if (m >= 25 && m < 50) return 'VHF LOW';
  if (m >= 50 && m < 88) return '6 M';
  if (m >= 136 && m < 174) return 'VHF';
  if (m >= 216 && m < 225) return '220';
  if (m >= 225 && m < 380) return 'UHF AIR';
  if (m >= 380 && m < 470) return 'UHF';
  if (m >= 470 && m < 512) return 'T-BAND';
  if (m >= 746 && m < 806) return '700';
  if (m >= 806 && m < 870) return '800';
  if (m >= 896 && m < 941) return '900';
  return `${Math.floor(m)} MHZ`;
}

const DIGITAL = new Set<AtlasMode>(['P25', 'DMR', 'NXDN', 'TETRA']);
/**
 * The app a frequency is heard in: Dispatch for a digital license, the app built for the band where there is one (CB,
 * GMRS, Trains, Pagers, Ships, Ham Map, Flights), Airband for a field, else Audio in the band's mode.
 */
export function targetFor(hz: number, mode: AtlasMode | '' = '', ident = ''): FqTarget {
  if (ident) return { app: 'airband', hz, mode: 'AM', ident, uhf: hz >= MIL_AIR_LO && hz <= MIL_AIR_HI };
  if (mode && DIGITAL.has(mode as AtlasMode)) return { app: 'fleet', hz, mode: 'NFM' };
  if (cbChannel(hz)) return { app: 'cb', hz, mode: 'AM' };
  if (gmrsChan(hz)) return { app: 'gmrs', hz, mode: 'NFM' };
  if (TRAINS.some(([, f]) => near(f, hz, 700))) return { app: 'trains', hz, mode: 'NFM' };
  if (near(hz, 161_975_000) || near(hz, 162_025_000)) return { app: 'ais', hz, mode: 'NFM' };
  if (near(hz, 144_390_000)) return { app: 'aprs', hz, mode: 'NFM' };
  if (near(hz, 1_090_000_000, 100_000)) return { app: 'adsb', hz, mode: 'NFM' };
  if (near(hz, 978_000_000, 100_000)) return { app: 'uat', hz, mode: 'NFM' };
  if (hz >= 929_000_000 && hz <= 932_000_000) return { app: 'pager', hz, mode: 'NFM' };
  if (hz >= 400_000_000 && hz <= 406_000_000) return { app: 'sondes', hz, mode: 'NFM' };
  if ((hz >= 144_000_000 && hz <= 148_000_000) || (hz >= 222_000_000 && hz <= 225_000_000) || (hz >= 420_000_000 && hz <= 450_000_000 && !mode)) return { app: 'hamplus', hz, mode: 'NFM' };
  if (hz < 30_000_000) return { app: 'ham', hz, mode: hz < 10_000_000 ? 'LSB' : 'USB' };
  if (hz >= 88_000_000 && hz <= 108_000_000) return { app: 'audio', hz, mode: 'WFM' };
  if ((hz >= AIR_LO - 5_000 && hz <= AIR_HI + 5_000) || (hz >= MIL_AIR_LO && hz < 380_000_000)) return { app: 'audio', hz: hz <= AIR_HI + 5_000 ? airTuneHz(hz) : hz, mode: 'AM' };
  return { app: 'audio', hz, mode: 'NFM' };
}

export interface FqChan { hz: number; name: string; target: FqTarget }
/** A channel plan category as channels, each with where it is heard. */
export function planChannels(cat: FqCat): FqChan[] {
  const ch = (hz: number, name: string): FqChan => ({ hz, name, target: targetFor(hz) });
  switch (cat) {
    case 'cb': return CB_CHANNELS.map((hz, i) => ch(hz, `CB ${i + 1}${cbName(i + 1) ? ' · ' + cbName(i + 1) : ''}`));
    case 'gmrs': return GMRS_CHANNELS.map(c => ch(c.hz, c.kind === 'frs' ? `FRS/GMRS ${c.id}` : `GMRS ${c.id}`));
    case 'murs': return MURS_CHANNELS.map(c => ch(c.hz, gmrsTitle(c)));
    case 'weather': return NOAA.map(([n, hz]) => ch(hz, `NOAA ${n}`)).sort((a, b) => a.hz - b.hz);
    case 'marine': return [...MARINE_LIST.map(n => ch(marineHz(n), `Marine ${n}`)), ...NOAA.map(([n, hz]) => ch(hz, `NOAA ${n}`)).sort((a, b) => a.hz - b.hz), ch(161_975_000, 'AIS'), ch(162_025_000, 'AIS')];
    case 'ham': return [ch(146_520_000, '2 m simplex'), ch(144_390_000, 'APRS'), ch(223_500_000, '1.25 m simplex'), ch(446_000_000, '70 cm simplex'), ch(52_525_000, '6 m simplex'), ch(29_600_000, '10 m simplex'), ch(145_825_000, 'Satellite APRS')];
    default: return [];
  }
}

// ---- a detail card -----------------------------------------------------------------------------------------------

/** The FCC radio service (fq/x sidecar) an agency's rows are licensed under, spelled out where the code is certain. */
export const SVC_NAME: Record<string, string> = {
  PW: 'Public Safety Pool', YW: 'Public Safety Pool, trunked', IG: 'Industrial/Business Pool', YG: 'Industrial/Business Pool, trunked',
  GE: 'Public Safety 800', YE: 'Public Safety 800, trunked', GF: 'Public Safety 821 to 824', YF: 'Public Safety 821 to 824, trunked',
  SG: 'Public Safety 700', SY: 'Public Safety 700, trunked', GB: 'Business 800', YB: 'Business 800, trunked',
};
export interface FqExtra { svc: string[]; cls: string[] }
/** A fq/x sidecar for [tile], by row index, or null when it was written for another build of the tile. */
export function parseExtras(j: unknown, tile: FqTile): Map<number, FqExtra> | null {
  const o = j as { v?: number; n?: number; h?: number; t?: unknown[]; i?: unknown[] } | null;
  if (!o || o.v !== 1 || o.n !== tile.n || (o.h ?? -1) !== tile.hash || !Array.isArray(o.t) || !Array.isArray(o.i) || o.i.length !== tile.n) return null;
  const table = o.t.map(x => { const [s, c] = String(x ?? '').split('|'); return { svc: s ? s.split(',') : [], cls: c ? c.split(',') : [] }; });
  const out = new Map<number, FqExtra>();
  o.i.forEach((k, i) => { const e = table[Number(k)]; if (e && (e.svc.length || e.cls.length)) out.set(i, e); });
  return out;
}
/** A station class a mobile or control station transmits on: an input, not something a base sends. */
export const isInputClass = (c: string) => /^(MO|FX)/.test(c);

/** Band offsets that make a frequency the input of another the same agency holds: [lo, hi, the output is at hz + delta]. */
const INPUT_PAIRS: [number, number, number][] = [
  [455_000_000, 460_000_000, -5_000_000], [465_000_000, 470_000_000, -5_000_000],
  [473_000_000, 515_000_000, -3_000_000],
  [806_000_000, 824_000_000, 45_000_000],
  [799_000_000, 805_000_000, -30_000_000],
  [896_000_000, 902_000_000, 39_000_000],
];
/** Whether [hz] is an input by the band plan: the agency also holds the output it pairs with. */
export function pairedInput(hz: number, freqs: number[]): boolean {
  for (const [lo, hi, d] of INPUT_PAIRS) if (hz >= lo && hz <= hi && freqs.some(f => near(f, hz + d))) return true;
  return false;
}

export interface FqFreqRow { hz: number; calls: string[]; mode: AtlasMode; input: boolean; target: FqTarget; km: number }
export interface FqGroup { mode: AtlasMode; band: string; rows: FqFreqRow[] }
export const MODE_ORDER: AtlasMode[] = ['P25', 'DMR', 'NXDN', 'TETRA', 'analog', 'other'];
/**
 * An agency's frequencies grouped by mode and band (P25 T-BAND, ANALOG UHF), outputs before inputs and low to high.
 * An input is what the sidecar's station class says (mobile or control station), else what the band offsets say.
 */
export function freqGroups(a: FqAgency, ref: { lat: number; lon: number }, extras?: (r: FqRow) => FqExtra | undefined): FqGroup[] {
  const rows: FqFreqRow[] = [];
  for (const hz of a.freqs) {
    const on = a.rows.filter(r => near(r.hz, hz));
    const mode = on.find(r => r.mode !== 'other')?.mode ?? on[0]?.mode ?? 'other';
    const cls = extras ? on.flatMap(r => extras(r)?.cls ?? []) : [];
    const input = cls.length ? cls.every(isInputClass) : pairedInput(hz, a.freqs);
    const km = Math.min(...on.map(r => kmBetween(ref.lat, ref.lon, r.lat, r.lon)));
    rows.push({ hz, calls: [...new Set(on.map(r => r.call).filter(Boolean))].sort(), mode, input, target: targetFor(hz, mode), km });
  }
  const by = new Map<string, FqGroup>();
  for (const r of rows) {
    const k = `${r.mode}|${bandName(r.hz)}`;
    let g = by.get(k); if (!g) { g = { mode: r.mode, band: bandName(r.hz), rows: [] }; by.set(k, g); }
    g.rows.push(r);
  }
  const groups = [...by.values()];
  for (const g of groups) g.rows.sort((x, y) => Number(x.input) - Number(y.input) || x.hz - y.hz);
  // the modes in their order, then the band with the most outputs first
  return groups.sort((x, y) => MODE_ORDER.indexOf(x.mode) - MODE_ORDER.indexOf(y.mode) || y.rows.filter(r => !r.input).length - x.rows.filter(r => !r.input).length || x.rows[0].hz - y.rows[0].hz);
}
/**
 * What LISTEN opens for an agency: its digital system in Dispatch when it has one (the output nearest the reference,
 * on the mode it has most of), else its nearest analog output in Audio.
 */
export function listenFor(groups: FqGroup[]): FqTarget | null {
  const outs = groups.flatMap(g => g.rows.filter(r => !r.input));
  const pool = outs.length ? outs : groups.flatMap(g => g.rows);
  if (!pool.length) return null;
  const digital = pool.filter(r => DIGITAL.has(r.mode));
  const byMode = new Map<AtlasMode, number>(); for (const r of digital) byMode.set(r.mode, (byMode.get(r.mode) ?? 0) + 1);
  const best = [...byMode].sort((a, b) => b[1] - a[1])[0]?.[0];
  const from = best ? digital.filter(r => r.mode === best) : pool;
  return [...from].sort((a, b) => a.km - b.km || a.hz - b.hz)[0].target;
}
/** The sites of an agency (fixed rows, one per position), nearest first. */
export function sitesOf(a: FqAgency, ref: { lat: number; lon: number }): { lat: number; lon: number; km: number }[] {
  const by = new Map<string, { lat: number; lon: number; km: number }>();
  for (const r of a.rows) if (r.radiusKm === 0) { const k = `${r.lat},${r.lon}`; if (!by.has(k)) by.set(k, { lat: r.lat, lon: r.lon, km: kmBetween(ref.lat, ref.lon, r.lat, r.lon) }); }
  return [...by.values()].sort((x, y) => x.km - y.km);
}
/** The outputs a result card lists (up to [max]), the nearest system's first. */
export function cardFreqs(a: FqAgency, max = 5): number[] {
  const ins = new Set(a.freqs.filter(f => pairedInput(f, a.freqs)));
  // its digital system first (the mode it has most of), then analog, then low to high
  const modeOf = (f: number) => a.rows.find(r => near(r.hz, f) && r.mode !== 'other')?.mode ?? 'other';
  const rank = (m: AtlasMode) => (m === 'other' ? 2e6 : DIGITAL.has(m) ? 0 : 1e6) - (a.modes[m] ?? 0) * 10 + MODE_ORDER.indexOf(m);
  return a.freqs.filter(f => !ins.has(f)).map(f => ({ f, r: rank(modeOf(f)) })).sort((x, y) => x.r - y.r || x.f - y.f).slice(0, max).map(x => x.f);
}

// ---- worldwide name search ---------------------------------------------------------------------------------------
//
// The atlas build (tools/atlas/names.mjs) indexes every licensee and airport of the tiles by each word of its name and
// by its category, with a point per tile it is in, so a name or category typed here finds matches anywhere in the
// world, nearest first, without loading their tiles. fq/index.json says it is there:
//   "w": { v:1, n:licensees, p:airports, s:[split 2 letter prefixes], b:{bucket: entries}, g:{bucket: {d:deg, c:{cell: entries}}} }
//   fq/w/{bucket}.json or fq/w/{bucket}.{cell}.json   { v:1, a:[agency, ...], p:[airport, ...] }
//     agency  [name, kind, flags, modes, rows, freqs, [[lat1e4, lon1e4, rows, r], ...], id?]   r >= 0 fixed (spread km), r < 0 mobile (-r radius km)
//             one per region of a name (tiles at most 2 apart); id, its tile with the most rows, only when the name has several
//     airport [ident, name, lat1e4, lon1e4, chans]
// A word's bucket is its first two characters, or three when that prefix is in s; category buckets start with "_".
// A bucket in g is one file per cell of d degrees ("30_-120": lat 30 to 30+d, lon -120 to -120+d), fetched nearest
// cell first, so the first page of "fire" near LA is one small file.

/** Results per page of a world search. */
export const FQ_WORLD_PAGE = 30;
/** Files one world search call downloads at most (the rest wait for "more"). */
export const FQ_WORLD_FILES = 12;
/** Words the index leaves out (twin of names.mjs NAME_STOP): they still match, they never pick a bucket. */
export const WORLD_STOP = new Set(['of', 'the', 'and', 'de', 'del', 'des', 'du', 'et', 'for', 'at', 'in', 'on', 'by', 'to', 'an', 'inc', 'llc', 'ltd', 'dba', 'da', 'do', 'dos', 'das']);
/** The name flags the index carries (names.mjs NAME_FLAGS, the same words as NAME_RX). */
export const WORLD_FLAG: Partial<Record<FqCat, number>> = { police: 1, fire: 2, ems: 4, school: 8, rail: 16 };
/** The category bucket a category word also searches. */
export const WORLD_CAT_BUCKET: Partial<Record<FqCat, string>> = {
  police: '_police', fire: '_fire', ems: '_ems', school: '_school', rail: '_rail',
  safety: '_ps', gov: '_gov', util: '_util', trans: '_trans', air: '_air',
};
/** Words read as a category in a world search only (as well as the literal word): "so" is a sheriff's office. */
const WORLD_SYN: Record<string, FqCat> = { so: 'police', sheriff: 'police', firefighter: 'fire' };
const WORLD_KIND: Partial<Record<FqCat, AtlasKind>> = { safety: 'ps', gov: 'gov', util: 'util', trans: 'trans', air: 'air', biz: 'biz' };

export interface FqWorldIndex { v: number; n: number; p: number; s: string[]; b: Record<string, number>; g: Record<string, { d: number; c: Record<string, number> }> }
export function parseWorldIndex(j: unknown): FqWorldIndex | null {
  const o = j as Partial<FqWorldIndex> | null;
  if (!o || typeof o !== 'object' || o.v !== 1 || !o.b || typeof o.b !== 'object') return null;
  const b: Record<string, number> = {}, g: FqWorldIndex['g'] = {};
  for (const [k, v] of Object.entries(o.b)) b[k] = Number(v) || 0;
  for (const [k, v] of Object.entries(o.g ?? {})) {
    const d = Number(v?.d);
    if (!(d > 0) || !v?.c || typeof v.c !== 'object') continue;
    const c: Record<string, number> = {};
    for (const [cell, n] of Object.entries(v.c)) c[cell] = Number(n) || 0;
    g[k] = { d, c };
  }
  return { v: 1, n: Number(o.n) || 0, p: Number(o.p) || 0, s: Array.isArray(o.s) ? o.s.map(String) : [], b, g };
}

/** One tile a licensee is in: its point there (fixed: the center of its sites, r their spread; mobile: r < 0). */
export interface FqWorldTile { tile: string; lat: number; lon: number; rows: number; r: number }
export interface FqWorldEntry {
  t: 'agency' | 'airport';
  /** agencyKey(name) for a licensee, the ident for an airport. */
  key: string;
  /** Which region of the name ("" when it has one): the same name far away is another entry. */
  id: string;
  name: string; kind: AtlasKind; flags: number; modes: Partial<Record<AtlasMode, number>>;
  rows: number; freqs: number; tiles: FqWorldTile[];
  /** The folded words of the name (and an airport's ident), what a query matches. */
  words: string[];
}
export const worldTileKey = (lat: number, lon: number) => `${Math.floor(lat)}_${Math.floor(lon)}`;
/** The entries of one fq/w file ([] when it is not one). */
export function parseWorldShard(j: unknown): FqWorldEntry[] {
  const o = j as { v?: number; a?: unknown[]; p?: unknown[] } | null;
  if (!o || o.v !== 1) return [];
  const out: FqWorldEntry[] = [];
  for (const r of (Array.isArray(o.a) ? o.a : []) as unknown[][]) {
    if (!Array.isArray(r) || typeof r[0] !== 'string' || !Array.isArray(r[6])) continue;
    const key = agencyKey(r[0]);
    const tiles: FqWorldTile[] = [];
    for (const t of r[6] as unknown[][]) {
      if (!Array.isArray(t)) continue;
      const lat = Number(t[0]) / 1e4, lon = Number(t[1]) / 1e4;
      if (!Number.isFinite(lat) || !Number.isFinite(lon)) continue;
      tiles.push({ tile: worldTileKey(lat, lon), lat, lon, rows: Number(t[2]) || 0, r: Number(t[3]) || 0 });
    }
    const modes: Partial<Record<AtlasMode, number>> = {};
    if (r[3] && typeof r[3] === 'object') for (const [m, n] of Object.entries(r[3] as Record<string, unknown>)) if (MODES.has(m)) modes[m as AtlasMode] = Number(n) || 0;
    out.push({
      t: 'agency', key, id: typeof r[7] === 'string' ? r[7] : '', name: r[0], kind: (KINDS.has(String(r[1])) ? r[1] : 'other') as AtlasKind, flags: Number(r[2]) || 0, modes,
      rows: Number(r[4]) || 0, freqs: Number(r[5]) || 0, tiles, words: placeFold(key).split(' '),
    });
  }
  for (const r of (Array.isArray(o.p) ? o.p : []) as unknown[][]) {
    if (!Array.isArray(r) || typeof r[0] !== 'string') continue;
    const lat = Number(r[2]) / 1e4, lon = Number(r[3]) / 1e4;
    if (!Number.isFinite(lat) || !Number.isFinite(lon)) continue;
    const ident = r[0].toUpperCase(), name = String(r[1] ?? '');
    out.push({
      t: 'airport', key: ident, id: '', name, kind: 'air', flags: 0, modes: {}, rows: Number(r[4]) || 0, freqs: Number(r[4]) || 0,
      tiles: [{ tile: worldTileKey(lat, lon), lat, lon, rows: Number(r[4]) || 0, r: 0 }], words: [...placeFold(name).split(' '), ident.toLowerCase()],
    });
  }
  return out;
}

/** One word of a world query: the word (a prefix), the category it also means, and the buckets that hold its matches. */
export interface FqWorldTerm {
  word: string; cat: FqCat | null;
  buckets: string[];
  /** Its buckets hold every entry it can match (false for a mode word, "business", a STOP word, one letter). */
  complete: boolean;
}
/** The word buckets a word's matches are in: its two letter prefix, its three letter one when split, all of a split prefix for a two letter word. */
export function worldWordBuckets(word: string, w: FqWorldIndex): string[] {
  if (word.length < 2 || WORLD_STOP.has(word)) return [];
  const p2 = word.slice(0, 2);
  if (!w.s.includes(p2)) return w.b[p2] !== undefined || w.g[p2] ? [p2] : [];
  if (word.length >= 3) { const p3 = word.slice(0, 3); return w.b[p3] !== undefined || w.g[p3] ? [p3] : []; }
  return [...Object.keys(w.b), ...Object.keys(w.g)].filter(k => k.length === 3 && k.startsWith(p2)).sort();
}
/** The words of a query with what each means ("pasadena fd" is the prefix "pasadena" and the prefix "fd" or fire). */
export function worldTerms(text: string, w: FqWorldIndex): FqWorldTerm[] {
  const words = ` ${placeFold(text)} `.replace(/ public safety /g, ' ps ').trim().split(' ').filter(Boolean);
  const out: FqWorldTerm[] = [];
  for (const word of [...new Set(words)]) {
    const cat = CAT_WORDS[word] ?? WORLD_SYN[word] ?? null;
    const lit = worldWordBuckets(word, w);
    const cb = cat ? WORLD_CAT_BUCKET[cat] : undefined;
    const has = (k: string) => w.b[k] !== undefined || !!w.g[k];
    const buckets = [...lit, ...(cb && has(cb) ? [cb] : [])];
    // a category with no bucket of its own (a mode, business, a channel plan) can match entries its words' buckets miss
    const litOk = word.length >= 2 && !WORLD_STOP.has(word);
    const complete = litOk && (!cat || !!cb || PLAN_CATS.includes(cat));
    out.push({ word, cat, buckets, complete });
  }
  return out;
}
/** A cell nearer than this (km) counts in full toward what a term costs to read; a farther one waits for "more". */
export const FQ_WORLD_NEAR_KM = 400;
/**
 * What reading a term's buckets would cost (entries): a whole bucket in full, a bucket served per cell by its cells
 * within FQ_WORLD_NEAR_KM of [ref] in full and the rest at a twentieth (they are read nearest first, as asked for).
 * Without [ref], every entry in full.
 */
export function worldCost(buckets: string[], w: FqWorldIndex, ref?: { lat: number; lon: number }): number {
  let n = 0;
  for (const k of buckets) {
    if (w.b[k] !== undefined) { n += w.b[k]; continue; }
    const g = w.g[k]; if (!g) continue;
    for (const [cell, c] of Object.entries(g.c)) n += !ref || cellMinKm(ref, cell, g.d) <= FQ_WORLD_NEAR_KM ? c : c / 20;
  }
  return n;
}

/** The nearest a point in a cell can be from [ref] (km): 0 inside it, the distance to its nearest edge or corner outside. */
export function cellMinKm(ref: { lat: number; lon: number }, cell: string, d: number): number {
  const [la0, lo0] = cell.split('_').map(Number);
  const la1 = la0 + d, lo1 = lo0 + d;
  const dl = (a: number) => ((a % 360) + 540) % 360 - 180;   // -180..180
  const inLon = dl(ref.lon - lo0) >= 0 && dl(ref.lon - lo0) <= d;
  const clampLat = (x: number) => Math.min(la1, Math.max(la0, x));
  if (inLon) return kmBetween(ref.lat, ref.lon, clampLat(ref.lat), ref.lon);
  // outside its longitudes: the nearest point is on the nearer meridian edge, where tan(lat) = tan(lat ref) / cos(dlon)
  const e0 = Math.abs(dl(ref.lon - lo0)), e1 = Math.abs(dl(ref.lon - lo1));
  const edge = e0 <= e1 ? lo0 : lo1, dLon = Math.min(e0, e1);
  if (dLon >= 90) return Math.min(kmBetween(ref.lat, ref.lon, la0, edge), kmBetween(ref.lat, ref.lon, la1, edge));
  const r = Math.PI / 180;
  const lat = Math.atan(Math.tan(ref.lat * r) / Math.cos(dLon * r)) / r;
  return kmBetween(ref.lat, ref.lon, clampLat(lat), edge);
}

export interface FqWorldFile { name: string; minKm: number }
export interface FqWorldPlan {
  terms: FqWorldTerm[];
  /** The term whose buckets are read; every other term filters. */
  by: FqWorldTerm;
  /** The files to read, nearest cell first (a whole bucket is at 0 km). */
  files: FqWorldFile[];
  /** No term could cover all its matches (a mode or "business" alone): some may be missing. */
  partial: boolean;
}
/**
 * How a query is searched worldwide: the term with the fewest entries to read (one whose buckets cover all its
 * matches when there is one), and its files nearest first. Null when no word can pick a bucket (one letter, a
 * STOP word, a mode alone): the caller searches around the device instead.
 */
export function worldPlan(text: string, w: FqWorldIndex, ref: { lat: number; lon: number }): FqWorldPlan | null {
  const terms = worldTerms(text, w);
  if (!terms.length) return null;
  const pick = (l: FqWorldTerm[]) => l.map(t => ({ t, c: worldCost(t.buckets, w, ref) })).sort((a, b) => a.c - b.c || b.t.word.length - a.t.word.length)[0]?.t;
  const full = terms.filter(t => t.complete);
  const by = full.length ? pick(full) : pick(terms.filter(t => t.buckets.length));
  if (!by) return null;
  const files: FqWorldFile[] = [], seen = new Set<string>();
  for (const k of by.buckets) {
    if (w.b[k] !== undefined) { if (!seen.has(k)) { seen.add(k); files.push({ name: k, minKm: 0 }); } continue; }
    const g = w.g[k]; if (!g) continue;
    for (const cell of Object.keys(g.c)) { const n = `${k}.${cell}`; if (!seen.has(n)) { seen.add(n); files.push({ name: n, minKm: cellMinKm(ref, cell, g.d) }); } }
  }
  files.sort((a, b) => a.minKm - b.minKm || (a.name < b.name ? -1 : 1));
  return { terms, by, files, partial: !full.length };
}

/** Whether an entry matches a term: a word of its name starts with the term, or it is of the term's category. */
export function worldTermMatches(e: FqWorldEntry, t: FqWorldTerm): boolean {
  if (e.words.some(x => x.startsWith(t.word))) return true;
  const c = t.cat; if (!c) return false;
  const flag = WORLD_FLAG[c];
  if (flag) return (e.flags & flag) !== 0;
  const kind = WORLD_KIND[c];
  if (kind) return e.kind === kind;
  if (MODE_CATS.includes(c)) return !!e.modes[c as AtlasMode];
  return false;
}
/** Whether an entry matches every term (AND). */
export const worldMatches = (e: FqWorldEntry, terms: FqWorldTerm[]) => terms.every(t => worldTermMatches(e, t));

/** Entries from several files as one per licensee or airport, the tiles of a licensee split across cells joined. */
export function mergeWorld(lists: FqWorldEntry[][]): FqWorldEntry[] {
  const by = new Map<string, FqWorldEntry>();
  for (const l of lists) for (const e of l) {
    const id = `${e.t}|${e.key}|${e.id}`, have = by.get(id);
    if (!have) { by.set(id, { ...e, tiles: [...e.tiles] }); continue; }
    for (const t of e.tiles) if (!have.tiles.some(x => x.tile === t.tile)) have.tiles.push(t);
  }
  return [...by.values()];
}

export interface FqWorldHit {
  entry: FqWorldEntry;
  /** How far its nearest fixed site tile point is (km); for a licensee with only mobile rows, its nearest area's center. */
  km: number;
  /** The tile that is nearest (the one a detail card loads first). */
  near: FqWorldTile;
  /** It has a fixed site somewhere (false: mobile rows only, the roaming fold). */
  fixed: boolean;
  /** The operating radius of [near] when it is mobile only (km), else 0. */
  areaKm: number;
  sec: FqSec;
  /** Display name (titleName for a licensee, the airport's own name). */
  title: string;
}
/** An entry measured from [ref]. */
export function worldHit(e: FqWorldEntry, ref: { lat: number; lon: number }): FqWorldHit {
  const fixedTiles = e.tiles.filter(t => t.r >= 0), pool = fixedTiles.length ? fixedTiles : e.tiles;
  let near = pool[0], km = Infinity;
  for (const t of pool) { const d = kmBetween(ref.lat, ref.lon, t.lat, t.lon); if (d < km) { km = d; near = t; } }
  const fixed = fixedTiles.length > 0 || e.t === 'airport';
  const sec: FqSec = e.t === 'airport' ? 'air' : !fixed ? 'roam' : e.kind === 'biz' ? 'biz' : e.kind as FqSec;
  return {
    entry: e, km: Number.isFinite(km) ? km : 0, near: near ?? { tile: '', lat: 0, lon: 0, rows: 0, r: 0 }, fixed, areaKm: fixed ? 0 : -(near?.r ?? 0), sec,
    title: e.t === 'airport' ? e.name || e.key : titleName(e.name),
  };
}
/** The entries matching every term, nearest first (then the bigger ones). */
export function worldHits(entries: FqWorldEntry[], terms: FqWorldTerm[], ref: { lat: number; lon: number }): FqWorldHit[] {
  return entries.filter(e => worldMatches(e, terms)).map(e => worldHit(e, ref))
    .sort((a, b) => a.km - b.km || b.entry.rows - a.entry.rows || a.title.localeCompare(b.title));
}
/** How many of the first hits are certain to be in their final order: none of the files not read yet can be nearer. */
export function worldCertain(hits: FqWorldHit[], nextMinKm: number): number {
  let n = 0;
  while (n < hits.length && hits[n].km <= nextMinKm) n++;
  return n;
}

export interface FqWorldSection { sec: FqSec; hits: FqWorldHit[]; folded: boolean }
/** World hits into the sections of SEC_ORDER, nearest first in each; a filter keeps one section and/or a mode. */
export function worldSections(hits: FqWorldHit[], filter: FqFilter = { sec: 'all', mode: '' }): FqWorldSection[] {
  const by = new Map<FqSec, FqWorldHit[]>();
  for (const h of hits) {
    if (filter.mode && !h.entry.modes[filter.mode]) continue;
    if (filter.sec !== 'all' && h.sec !== filter.sec) continue;
    let l = by.get(h.sec); if (!l) { l = []; by.set(h.sec, l); } l.push(h);
  }
  return SEC_ORDER.filter(s => by.has(s)).map(s => ({ sec: s, hits: [...by.get(s)!].sort((a, b) => a.km - b.km || b.entry.rows - a.entry.rows), folded: SEC_FOLDED.has(s) && filter.sec !== s }));
}
/** Counts per section and per mode of world hits (the filter chips). */
export function worldCounts(hits: FqWorldHit[]): { all: number; sec: Partial<Record<FqSec, number>>; mode: Partial<Record<AtlasMode, number>> } {
  const sec: Partial<Record<FqSec, number>> = {}, mode: Partial<Record<AtlasMode, number>> = {};
  for (const h of hits) { sec[h.sec] = (sec[h.sec] ?? 0) + 1; for (const m of Object.keys(h.entry.modes) as AtlasMode[]) mode[m] = (mode[m] ?? 0) + 1; }
  return { all: hits.length, sec, mode };
}
/** The first [pages] pages of a list, and how many are left after them. */
export function worldPage<T>(list: T[], pages = 1, size = FQ_WORLD_PAGE): { shown: T[]; left: number } {
  const n = Math.max(0, pages) * size;
  return { shown: list.slice(0, n), left: Math.max(0, list.length - n) };
}

// ---- recent searches ---------------------------------------------------------------------------------------------

/** The recent searches with [q] put first (no duplicates, case blind), at most [max]. */
export function pushRecent(list: string[], q: string, max = 8): string[] {
  const t = q.trim(); if (!t) return list.slice(0, max);
  return [t, ...list.filter(x => x.toLowerCase() !== t.toLowerCase())].slice(0, max);
}

/** A frequency as FQ prints it: MHz with four decimals (155.4750), kHz below 30 MHz. */
export function fmtHz(hz: number): string {
  if (hz < 30_000_000) return `${(hz / 1e3).toFixed(hz % 1000 ? 1 : 0)} kHz`;
  return (hz / 1e6).toFixed(4);
}
/** A distance given in km as a stat prints it, number and unit apart: ['6.7', 'km'], ['19', 'km'], ['4.2', 'mi']. */
export function distParts(km: number, u: UnitSystem = 'metric'): [string, string] {
  const v = u === 'imperial' ? km / KM_PER_MI : km;
  return [v < 10 ? v.toFixed(1) : String(Math.round(v)), u === 'imperial' ? 'mi' : 'km'];
}
/** A distance given in km as a card prints it: 0.2 km, 6.7 km, 19 km, or 0.1 mi, 4.2 mi, 12 mi. */
export function fmtKm(km: number, u: UnitSystem = 'metric'): string { const [v, w] = distParts(km, u); return `${v} ${w}`; }

// ---- range: how far and how close a search looks ----------------------------------------------------------------

/** The reaches a search can be widened to past its own (km). */
export const FQ_WIDE_KM = [250, 1000];
/**
 * The farthest a frequency search reaches (km). Its tiles are read nearest first, FQ_SCAN_TILES at a time, and only the
 * rows near the frequency are kept; the whole world would be every tile (thousands), so there is no World step.
 */
export const FQ_FREQ_MAX_KM = 1000;
/** The farthest an area search (a place, or around the device) reaches (km): every row in it is kept. */
export const FQ_AREA_MAX_KM = 250;
/** New tiles read per page of a wide search. */
export const FQ_SCAN_TILES = 8;
/** How close a frequency search looks (Hz past the atlas tolerance): exact, then nearby frequencies. */
export const FQ_CLOSE_HZ = [0, 25_000, 100_000];
/** Nearby frequencies are grouped by how far they are off (Hz): within 12.5 kHz, 25 kHz, 50 kHz, 100 kHz. */
export const FQ_NEAR_BANDS = [FQ_NEARBY_HZ, 25_000, 50_000, 100_000];
/** The miles a chip says for a step (the same radius, a round label). */
const MI_STEP: Record<number, number> = { 25: 15, 80: 50, 250: 150, 1000: 600 };

/** The distance steps of a search whose own reach is [defKm]: it first, then the wider ones up to [maxKm]. */
export function distSteps(defKm: number, maxKm: number): number[] {
  return [defKm, ...FQ_WIDE_KM.filter(k => k > defKm && k <= maxKm)];
}
/** A distance chip: '80 km', '1,000 km', or in miles a round value for the same radius ('50 mi', '600 mi'). */
export function distLabel(km: number, u: UnitSystem = 'metric'): string {
  if (u !== 'imperial') return `${Math.round(km).toLocaleString('en-US')} km`;
  const raw = km / KM_PER_MI;
  const mi = MI_STEP[km] ?? (raw < 10 ? Math.max(1, Math.round(raw)) : Math.round(raw / 5) * 5);
  return `${mi.toLocaleString('en-US')} mi`;
}
/** A closeness chip or a nearby group: 'Exact', '±12.5 kHz', '±25 kHz'. */
export const closeLabel = (hz: number) => (hz ? `±${hz / 1e3} kHz` : 'Exact');

export interface FqScanTile { key: string; minKm: number }
/** Every tile the index has within [km] of [ref], nearest first (by the nearest point of the tile). */
export function scanTiles(ref: { lat: number; lon: number }, km: number, have: Set<string>): FqScanTile[] {
  const dLat = km / 111.2, dLon = Math.min(180, km / (111.2 * Math.max(0.05, Math.cos(ref.lat * Math.PI / 180))));
  const y0 = Math.max(-90, Math.floor(ref.lat - dLat)), y1 = Math.min(89, Math.floor(ref.lat + dLat));
  const x0 = Math.floor(ref.lon - dLon), x1 = Math.floor(ref.lon + dLon);
  const out: FqScanTile[] = [], seen = new Set<string>();
  for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) {
    let xx = x; while (xx < -180) xx += 360; while (xx > 179) xx -= 360;
    const key = `${y}_${xx}`;
    if (seen.has(key) || !have.has(key)) continue;
    seen.add(key);
    const minKm = cellMinKm(ref, key, 1);
    if (minKm <= km) out.push({ key, minKm });
  }
  return out.sort((a, b) => a.minKm - b.minKm || (a.key < b.key ? -1 : a.key > b.key ? 1 : 0));
}
/** What a wide frequency search keeps of a tile: the rows and airport channels from [lo] to [hi] (Hz). */
export function freqPart(t: FqTile, lo: number, hi: number): FqTile {
  return { key: t.key, rows: t.rows.filter(r => r.hz >= lo && r.hz <= hi), air: t.air.filter(a => a.hz >= lo && a.hz <= hi), n: 0, hash: 0 };
}
/** What a wide area search keeps of a tile: the rows areaRows() could list within [km] of [ref], and its airports. */
export function areaPart(t: FqTile, ref: { lat: number; lon: number }, km: number): FqTile {
  return { key: t.key, rows: areaRows(new FqSet([t]), ref, km), air: t.air, n: 0, hash: 0 };
}

export interface FqNearBand { hz: number; agencies: FqAgency[] }
/**
 * Agencies next to a frequency grouped by how close they come to [target]: each in the first of FQ_NEAR_BANDS (up to
 * [maxHz]) that its nearest row is within, past the atlas tolerance. Fixed before roaming, then nearest, in each.
 */
export function nearBands(list: FqAgency[], target: number, maxHz: number): FqNearBand[] {
  const bands = FQ_NEAR_BANDS.filter(b => b <= Math.max(FQ_NEARBY_HZ, maxHz));
  const by = new Map<number, FqAgency[]>();
  for (const a of list) {
    let off = Infinity;
    for (const r of a.rows) off = Math.min(off, Math.abs(r.hz - target));
    const b = bands.find(x => off <= x + ATLAS_TOL_HZ);
    if (b === undefined) continue;
    let l = by.get(b); if (!l) { l = []; by.set(b, l); } l.push(a);
  }
  return bands.filter(b => by.has(b)).map(b => ({ hz: b, agencies: [...by.get(b)!].sort((x, y) => Number(y.fixed) - Number(x.fixed) || x.km - y.km) }));
}
/**
 * Where a detail card reads an agency's other rows: around [ref] as far as it is (at least FQ_NEAR_KM, at most
 * FQ_FREQ_KM), or, for one found farther out by a wide search, around its nearest row.
 */
export function detailArea(a: FqAgency, ref: { lat: number; lon: number }): { lat: number; lon: number; km: number; far: boolean } {
  if (a.km + 20 <= FQ_FREQ_KM || !a.rows.length) return { lat: ref.lat, lon: ref.lon, km: Math.max(FQ_NEAR_KM, Math.min(FQ_FREQ_KM, a.km + 20)), far: false };
  let best = a.rows[0], d = Infinity;
  for (const r of a.rows) { const k = kmBetween(ref.lat, ref.lon, r.lat, r.lon) + (r.radiusKm > 0 ? 1e6 : 0); if (k < d) { d = k; best = r; } }
  return { lat: best.lat, lon: best.lon, km: 30, far: true };
}
