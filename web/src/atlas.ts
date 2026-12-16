/**
 * The Agency Atlas: who holds the license for a frequency near you, and the airports with their voice channels.
 *
 * Built offline from public license data (FCC ULS, ISED TAFL, ACMA RRL) and OurAirports, served as one-degree tiles
 * (tools/atlas). The app downloads only the 3x3 tiles around its position, keeps them 7 days and reads them offline.
 *
 * Tile format (v1), the same on every platform:
 *   index.json  { "v":1, "built":"YYYY-MM-DD", "tiles":["34_-119", ...], "credits":["...", ...] }
 *   {key}.json  { "v":1, "names":[...], "lic":[[freqHz, nameIdx, kind, mode, lat1e4, lon1e4, radiusKm, "CALLSIGN"], ...],
 *                 "air":[[freqHz, "KLAX", "LOS ANGELES INTL", "TWR", "TWR SOUTH", lat1e4, lon1e4], ...] }
 * A tile missing from the index is no data there, never an error. The parts below the loader have no DOM and no
 * network, so the tests and the other apps read the same logic.
 */
import { ATLAS_CACHE } from './util/cache-names.js';

/** Where the tiles are served. The one place the address lives. */
export const ATLAS_BASE = 'https://rocketgod.dev/mayhem-mobile/atlas/v1/';
/** How long a downloaded tile or index is used before it is fetched again (it is still used offline after that). */
export const ATLAS_MAX_AGE = 7 * 86_400_000;
/** A frequency matches a license within this (Hz). */
export const ATLAS_TOL_HZ = 1_250;
/** Fixed sites count within this distance (km), or the wider one when nothing nearer matched. */
export const ATLAS_FIXED_KM = 40, ATLAS_FIXED_WIDE_KM = 80;
/** A mobile license counts while the listener is within its operating radius plus this (km). */
export const ATLAS_MOBILE_PAD_KM = 20;
/** After a load that found nothing (offline, nothing kept), the same tile is tried again after this (ms). */
export const ATLAS_RETRY_MS = 60_000;
/** Airports listed in the Airband picker within this distance (km). */
export const AIRPORT_PICK_KM = 150;

export type AtlasKind = 'ps' | 'gov' | 'util' | 'trans' | 'biz' | 'air' | 'other';
export type AtlasMode = 'P25' | 'DMR' | 'NXDN' | 'TETRA' | 'analog' | 'other';
export type AtlasSource = string;
/** The kind chip a system card shows ('' shows none). */
export const KIND_LABEL: Record<string, string> = { ps: 'PUBLIC SAFETY', gov: 'GOV', util: 'UTILITY', trans: 'TRANSPORT', biz: 'BUSINESS', air: 'AVIATION' };
/** The kind as a detail card spells it out. */
export const KIND_TEXT: Record<string, string> = { ps: 'public safety', gov: 'government', util: 'utility', trans: 'transport', biz: 'business', air: 'aviation', other: 'other' };

export interface AtlasIndex { v: number; built: string; tiles: string[]; credits: string[] }
export interface AtlasTile {
  v: number; names: string[];
  lic: [number, number, string, string, number, number, number, string, string?][];
  air: [number, string, string, string, string, number, number][];
}
/** One license row, read. */
export interface AtlasLic { hz: number; name: string; key: string; kind: AtlasKind; mode: AtlasMode; lat: number; lon: number; radiusKm: number; call: string; src: AtlasSource }
/** A candidate agency for a frequency: the row that matched best, how far it is, and whether it is a fixed site. */
export interface AtlasHit { name: string; key: string; kind: AtlasKind; mode: AtlasMode; call: string; src: AtlasSource; hz: number; km: number; fixed: boolean }
/** A candidate agency for a whole system: how many of its frequencies matched, and the score. */
export interface AtlasMatch extends AtlasHit { score: number; matched: number; hzs: number[] }
export interface AirChan { hz: number; type: string; desc: string }
export interface Airport { ident: string; name: string; lat: number; lon: number; km: number; chans: AirChan[] }

/** The tile a position is in: '34_-119' for Los Angeles. */
export function tileKey(lat: number, lon: number): string { return `${Math.floor(lat)}_${Math.floor(lon)}`; }
/** The 3x3 tiles around a position, the center first (longitude wraps at the date line, latitude stops at the poles). */
export function tilesAround(lat: number, lon: number): string[] {
  const la = Math.floor(lat), lo = Math.floor(lon), out: string[] = [];
  for (const dy of [0, -1, 1]) for (const dx of [0, -1, 1]) {
    const y = la + dy; if (y < -90 || y > 89) continue;
    let x = lo + dx; if (x < -180) x += 360; if (x > 179) x -= 360;
    const k = `${y}_${x}`; if (!out.includes(k)) out.push(k);
  }
  return out;
}

/** Great-circle distance (km). */
export function kmBetween(lat1: number, lon1: number, lat2: number, lon2: number): number {
  const r = Math.PI / 180, dLat = (lat2 - lat1) * r, dLon = (lon2 - lon1) * r;
  const a = Math.sin(dLat / 2) ** 2 + Math.cos(lat1 * r) * Math.cos(lat2 * r) * Math.sin(dLon / 2) ** 2;
  return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0, 1 - a)));
}

/**
 * The agency key a licensee is grouped by: uppercase, the punctuation gone, spaces collapsed, and a name written
 * `LOS ANGELES, CITY OF` turned into `CITY OF LOS ANGELES`.
 */
export function agencyKey(name: string): string {
  let s = name.toUpperCase().replace(/\s+/g, ' ').trim();
  const m = /^(.+?)\s*,\s*([A-Z][A-Z ]*? OF)\.?$/.exec(s);
  if (m) s = `${m[2]} ${m[1]}`;
  return s.replace(/[^\p{L}\p{N} ]+/gu, ' ').replace(/\s+/g, ' ').trim();
}
const SMALL = new Set(['OF', 'AND', 'THE', 'FOR', 'AT', 'IN', 'ON', 'BY', 'TO', 'DE', 'DU', 'DES', 'LA', 'LE', 'ET']);
const ACRONYMS = new Set(['USA', 'US', 'FBI', 'DEA', 'ATF', 'NASA', 'NOAA', 'MTA', 'BART', 'DOT', 'EMS', 'LLC', 'ISD', 'USD', 'TV', 'FM', 'AM', 'II', 'III', 'IV', 'RCMP', 'OPP', 'NSW', 'QLD', 'NYC', 'BC', 'QC', 'PEI', 'NWT', 'UPS', 'ATT', 'RTD', 'CTA', 'SEPTA', 'WMATA', 'MBTA', 'BNSF', 'CSX', 'NJ', 'PA']);
/** A normalized name for the screen: `City of Los Angeles`. Short acronyms and words with no vowel stay capitals. */
export function titleName(key: string): string {
  return agencyKey(key).split(' ').map((w, i) => {
    if (!w) return w;
    if (ACRONYMS.has(w)) return w;
    if (i > 0 && SMALL.has(w)) return w.toLowerCase();
    if (/\d/.test(w) || !/[AEIOUY]/.test(w)) return w;
    return w[0] + w.slice(1).toLowerCase();
  }).join(' ');
}

/**
 * Where a license row came from. The tile may name it (a ninth column); otherwise the southern hemisphere is ACMA in
 * v1, an FCC call sign (K, W or N and a digit) is the FCC, and the rest is ISED.
 */
export function licSource(call: string, lat: number, given?: string): AtlasSource {
  if (given && /^[A-Z][A-Z0-9-]{1,11}$/.test(given)) return given;
  if (lat < 0) return 'ACMA';
  return /^[KWN][A-Z]{0,3}\d/.test(call.toUpperCase()) ? 'FCC' : 'ISED';
}
const KINDS = new Set(['ps', 'gov', 'util', 'trans', 'biz', 'air', 'other']);
const MODES = new Set(['P25', 'DMR', 'NXDN', 'TETRA', 'analog', 'other']);

/** The mode a Dispatch protocol is licensed as, for the match bonus ('' gets none). */
export function modeOfProto(proto: string): AtlasMode | '' {
  return proto === 'P25' ? 'P25' : proto === 'DMR' ? 'DMR' : proto === 'NXDN' ? 'NXDN' : proto === 'TETRA' ? 'TETRA' : proto === 'ANALOG' || proto === 'FM' ? 'analog' : '';
}

/** The airport voice channels Airband opens on: tower, ground, approach, departure, ATIS, clearance, CTAF, UNICOM. */
const VOICE = /^(TWR|GND|APP|DEP|ATIS|CLD|CTAF|UNIC|A\/D|ARR|DEL|AFIS|AWOS|ASOS)/;
export const isVoiceType = (type: string) => VOICE.test(type.toUpperCase().trim());
/** The VHF airband voice range (Hz). */
export const AIR_LO = 118_000_000, AIR_HI = 136_975_000;

/**
 * The frequency a published channel name is tuned to. An 8.33 kHz channel is published by its name (132.005 is
 * 132.000 MHz on the 8.33 kHz grid, 132.010 is 132.00833): names ending 05, 10, 15 (and 30, 35, 40 and so on) in a
 * 25 kHz block are the three 8.33 kHz channels of that block. 25 kHz channels tune where they are named.
 */
export function airTuneHz(hz: number): number {
  const off = ((hz % 25_000) + 25_000) % 25_000;
  if (off === 5_000 || off === 10_000 || off === 15_000) return Math.round(hz - off + (off / 5_000 - 1) * 25_000 / 3);
  return hz;
}

export class Atlas {
  /** Every license row, by frequency. */
  readonly lics: AtlasLic[];
  private readonly air: { hz: number; ident: string; name: string; type: string; desc: string; lat: number; lon: number }[] = [];
  constructor(tiles: AtlasTile[], readonly credits: string[] = []) {
    const lics: AtlasLic[] = [];
    for (const t of tiles) {
      if (!t || !Array.isArray(t.lic)) continue;
      for (const r of t.lic) {
        const name = t.names?.[r[1]]; if (typeof name !== 'string' || !Number.isFinite(r[0])) continue;
        const lat = r[4] / 1e4, lon = r[5] / 1e4;
        lics.push({ hz: r[0], name, key: agencyKey(name), kind: (KINDS.has(r[2]) ? r[2] : 'other') as AtlasKind, mode: (MODES.has(r[3]) ? r[3] : 'other') as AtlasMode,
          lat, lon, radiusKm: Math.max(0, Number(r[6]) || 0), call: String(r[7] ?? ''), src: licSource(String(r[7] ?? ''), lat, r[8]) });
      }
      for (const a of t.air ?? []) if (Number.isFinite(a[0])) this.air.push({ hz: a[0], ident: String(a[1]), name: String(a[2]), type: String(a[3]).toUpperCase(), desc: String(a[4] ?? ''), lat: a[5] / 1e4, lon: a[6] / 1e4 });
    }
    this.lics = lics.sort((a, b) => a.hz - b.hz);
  }
  get empty(): boolean { return !this.lics.length && !this.air.length; }

  /** The rows within [ATLAS_TOL_HZ] of [hz] (binary search on the sorted list). */
  private near(hz: number): AtlasLic[] {
    const l = this.lics; let lo = 0, hi = l.length;
    while (lo < hi) { const m = (lo + hi) >> 1; if (l[m].hz < hz - ATLAS_TOL_HZ) lo = m + 1; else hi = m; }
    const out: AtlasLic[] = [];
    for (let i = lo; i < l.length && l[i].hz <= hz + ATLAS_TOL_HZ; i++) out.push(l[i]);
    return out;
  }
  /** Every row that counts for [hz] where the listener is, one per agency (its best row), ranked fixed first, then nearer. */
  private hits(hz: number, lat: number, lon: number): AtlasHit[] {
    const rows = this.near(hz).map(r => ({ r, km: kmBetween(lat, lon, r.lat, r.lon) }));
    const mobile = rows.filter(x => x.r.radiusKm > 0 && x.km <= x.r.radiusKm + ATLAS_MOBILE_PAD_KM);
    let fixed = rows.filter(x => x.r.radiusKm === 0 && x.km <= ATLAS_FIXED_KM);
    if (fixed.length + mobile.length < 1) fixed = rows.filter(x => x.r.radiusKm === 0 && x.km <= ATLAS_FIXED_WIDE_KM);
    const all = [...fixed, ...mobile].map(({ r, km }) => ({ name: titleName(r.name), key: r.key, kind: r.kind, mode: r.mode, call: r.call, src: r.src, hz: r.hz, km, fixed: r.radiusKm === 0 }));
    all.sort((a, b) => Number(b.fixed) - Number(a.fixed) || a.km - b.km);
    const seen = new Set<string>();
    return all.filter(h => !seen.has(h.key) && !!seen.add(h.key));
  }
  /** Up to 3 agencies licensed on [hz] that the listener at [lat], [lon] can be hearing. */
  at(hz: number, lat: number, lon: number): AtlasHit[] { return this.hits(hz, lat, lon).slice(0, 3); }

  /**
   * The agencies behind a system heard on [freqs] (control, voice and site channels): a point for every frequency an
   * agency is licensed on, one more when its license mode is the protocol decoded, ties to the nearer. Top 3.
   */
  forSystem(freqs: number[], mode: AtlasMode | '', lat: number, lon: number): AtlasMatch[] {
    const uniq: number[] = [];
    for (const f of [...freqs].sort((a, b) => a - b)) if (f > 0 && !uniq.some(u => Math.abs(u - f) <= ATLAS_TOL_HZ)) uniq.push(f);
    const by = new Map<string, AtlasMatch & { modeHit: boolean }>();
    for (const f of uniq) for (const h of this.hits(f, lat, lon)) {
      const m = by.get(h.key);
      const modeHit = !!mode && this.near(f).some(r => r.key === h.key && r.mode === mode);
      if (!m) { by.set(h.key, { ...h, score: 0, matched: 1, hzs: [f], modeHit }); continue; }
      m.matched++; m.hzs.push(f); m.modeHit ||= modeHit;
      // the agency's nearest row stands for it (a fixed one before a mobile one)
      if (Number(h.fixed) > Number(m.fixed) || (h.fixed === m.fixed && h.km < m.km)) Object.assign(m, { name: h.name, kind: h.kind, mode: h.mode, call: h.call, src: h.src, hz: h.hz, km: h.km, fixed: h.fixed });
    }
    const out = [...by.values()].map(({ modeHit, ...m }) => ({ ...m, score: m.matched + (modeHit ? 1 : 0) }));
    out.sort((a, b) => b.score - a.score || a.km - b.km);
    return out.slice(0, 3);
  }

  /** The airports within [km] that have VHF voice channels, nearest first, their channels in frequency order. */
  airports(lat: number, lon: number, km = AIRPORT_PICK_KM): Airport[] {
    const by = new Map<string, Airport>();
    for (const a of this.air) {
      const hz = airTuneHz(a.hz);
      if (hz < AIR_LO - 5_000 || hz > AIR_HI + 5_000 || !isVoiceType(a.type)) continue;
      let p = by.get(a.ident);
      if (!p) { p = { ident: a.ident, name: a.name, lat: a.lat, lon: a.lon, km: kmBetween(lat, lon, a.lat, a.lon), chans: [] }; by.set(a.ident, p); }
      if (!p.chans.some(c => c.hz === hz && c.type === a.type)) p.chans.push({ hz, type: a.type, desc: a.desc });
    }
    return [...by.values()].filter(p => p.km <= km && p.chans.length).map(p => ({ ...p, chans: p.chans.sort((x, y) => x.hz - y.hz) })).sort((a, b) => a.km - b.km);
  }
  /**
   * The airfields within [km] that publish military UHF channels (225 to 400 MHz), nearest first, every row in the band
   * whatever its type (military fields name them TWR, GND, APP, OPS, PMSV, RDO and more).
   */
  uhfAirports(lat: number, lon: number, km = AIRPORT_PICK_KM): Airport[] {
    const by = new Map<string, Airport>();
    for (const a of this.air) {
      if (a.hz < MIL_AIR_LO || a.hz > MIL_AIR_HI) continue;
      let p = by.get(a.ident);
      if (!p) { p = { ident: a.ident, name: a.name, lat: a.lat, lon: a.lon, km: kmBetween(lat, lon, a.lat, a.lon), chans: [] }; by.set(a.ident, p); }
      if (!p.chans.some(c => c.hz === a.hz && c.type === a.type)) p.chans.push({ hz: a.hz, type: a.type, desc: a.desc });
    }
    return [...by.values()].filter(p => p.km <= km && p.chans.length).map(p => ({ ...p, chans: p.chans.sort((x, y) => x.hz - y.hz) })).sort((a, b) => a.km - b.km);
  }
}
/** The military aviation UHF range (Hz). */
export const MIL_AIR_LO = 225_000_000, MIL_AIR_HI = 400_000_000;

/** A grouping decision for Dispatch's systems list: confident enough to put a system under an agency header. */
export function confident(m: AtlasMatch | undefined): boolean {
  return !!m && (m.score >= 2 || (m.matched === 1 && m.fixed && m.km <= ATLAS_FIXED_KM));
}

/** The credit lines every build shows, whatever the index says. The en dash is the official Canadian wording. */
export const ATLAS_CREDITS_BASE = [
  'FCC Universal Licensing System (public domain)',
  'Contains information licensed under the Open Government Licence – Canada.',
  'Based on Australian Communications and Media Authority information.',
  'OurAirports (public domain)',
];
/** The Data sources list: the index's credits, and any of the required lines it did not carry. */
export function atlasCredits(index: string[] | null | undefined): string[] {
  const out = (index ?? []).filter(x => typeof x === 'string' && x.trim()).map(x => x.trim());
  const has = (s: string) => out.some(x => x.toLowerCase().includes(s.toLowerCase()));
  if (!has('FCC')) out.push(ATLAS_CREDITS_BASE[0]);
  if (!out.includes(ATLAS_CREDITS_BASE[1])) out.push(ATLAS_CREDITS_BASE[1]);
  if (!out.includes(ATLAS_CREDITS_BASE[2])) out.push(ATLAS_CREDITS_BASE[2]);
  if (!has('OurAirports')) out.push(ATLAS_CREDITS_BASE[3]);
  return out;
}

// ---- the loader: index and tiles, cached 7 days, refreshed when the center tile changes --------------------------

/** Where downloads are kept. The page uses the browser's cache storage; the tests a map. */
export interface AtlasStore { get(url: string): Promise<{ at: number; text: string } | null>; put(url: string, text: string): Promise<void> }
export type FetchText = (url: string) => Promise<string | null>;

/** The browser's cache storage ('atlas'), or nothing when the page may not use it. */
export function cacheStore(name = ATLAS_CACHE): AtlasStore {
  const open = async () => { try { return await caches.open(name); } catch { return null; } };
  return {
    async get(url) { const c = await open(); const r = c ? await c.match(url).catch(() => undefined) : undefined; return r ? { at: Number(r.headers.get('x-atlas-at') ?? 0), text: await r.text() } : null; },
    async put(url, text) { const c = await open(); if (c) await c.put(url, new Response(text, { headers: { 'x-atlas-at': String(Date.now()), 'content-type': 'application/json' } })).catch(() => undefined); },
  };
}
/** A plain fetch: the body, or null for a missing file (404) or no network. */
export const fetchText: FetchText = async url => {
  const ctl = new AbortController(), t = setTimeout(() => ctl.abort(), 20_000);
  try { const r = await fetch(url, { signal: ctl.signal }); return r.ok ? await r.text() : null; } catch { return null; } finally { clearTimeout(t); }
};

export class AtlasLoader {
  atlas: Atlas | null = null;
  index: AtlasIndex | null = null;
  center = '';
  private busy: Promise<Atlas | null> | null = null;
  private failedAt = 0;
  constructor(readonly base = ATLAS_BASE, private readonly fetchFn: FetchText = fetchText, private readonly store: AtlasStore = cacheStore(), private readonly now: () => number = () => Date.now()) {}

  /** A file: the kept copy while younger than 7 days, else a fresh one, else the kept copy however old. */
  private async file(name: string): Promise<string | null> {
    const url = this.base + name, kept = await this.store.get(url).catch(() => null);
    if (kept && this.now() - kept.at < ATLAS_MAX_AGE) return kept.text;
    const t = await this.fetchFn(url);
    if (t !== null) { await this.store.put(url, t).catch(() => undefined); return t; }
    return kept?.text ?? null;
  }
  /**
   * The atlas around a position: loaded once per center tile (moving to a new one loads again). Null when there is no
   * index (never downloaded and offline) or no tile around has data.
   */
  async around(lat: number, lon: number): Promise<Atlas | null> {
    if (!Number.isFinite(lat) || !Number.isFinite(lon)) return null;
    const c = tileKey(lat, lon);
    if (c === this.center && (this.atlas || (!this.busy && this.now() - this.failedAt < ATLAS_RETRY_MS))) return this.atlas;
    if (c === this.center && this.busy) return this.busy;
    this.center = c;
    const run = (async () => {
      let idx: AtlasIndex | null = null;
      try { const t = await this.file('index.json'); idx = t ? JSON.parse(t) : null; } catch { idx = null; }
      if (!idx || !Array.isArray(idx.tiles)) return null;
      this.index = idx;
      const have = new Set(idx.tiles), keys = tilesAround(lat, lon).filter(k => have.has(k));
      const tiles: AtlasTile[] = [];
      for (const k of keys) { try { const t = await this.file(`${k}.json`); if (t) tiles.push(JSON.parse(t)); } catch { /* a bad tile is no data there */ } }
      const a = new Atlas(tiles, Array.isArray(idx.credits) ? idx.credits : []);
      return a.empty && !tiles.length ? null : a;
    })();
    this.busy = run;
    const a = await run;
    if (this.center === c) { this.atlas = a; this.busy = null; this.failedAt = a ? 0 : this.now(); }
    return a;
  }
  /** The credits of the index, when one was ever read (from the cache too). */
  async credits(): Promise<string[]> {
    if (this.index) return this.index.credits ?? [];
    const kept = await this.store.get(this.base + 'index.json').catch(() => null);
    try { return kept ? (JSON.parse(kept.text).credits ?? []) : []; } catch { return []; }
  }
}
