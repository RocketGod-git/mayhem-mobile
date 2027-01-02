/**
 * FQ's screens: home (near me, categories, closest safety and airports), results (a place strip, filter chips, grouped
 * sections with business and roaming folded) and a detail card (stats, mode mix, LISTEN, a site map and the
 * frequencies grouped by mode and band). The logic is fq.ts, the downloads fq-data.ts; this file only draws and wires.
 * It opens over the running app and never touches the radio: LISTEN hands a target to the host.
 */
import { kmBetween, type AtlasMode } from './atlas.js';
import {
  APP_COLOR, FQ_AIR_KM, FQ_FREQ_KM, FQ_NEARBY_HZ, FQ_NEAR_KM, MODE_CATS, PLAN_CATS, SEC_COLOR, SEC_LABEL, SEC_ORDER, SVC_NAME,
  agencyOf, airSummary, airTypeRank, airports, areaRows, callRows, cardFreqs, catMatches, counts, findPlaces, findZips, fmtHz, fmtKm,
  freqGroups, freqRows, nearestFixedKm, groupAgencies, identCandidates, listenFor, nameRows, onFreq, parseQuery, placeFold, placeLabel,
  placeRadius, planChannels, planName, pushRecent, secOf, sections, sitesOf, targetFor, FQ_WORLD_PAGE, worldCounts, worldSections,
  type FqAgency, type FqAirport, type FqChan, type FqExtra, type FqFilter, type FqGroup, type FqPlace, type FqReading, type FqRow, type FqSec, type FqTarget,
  type FqWorldHit, type FqSet, type FqTile,
  FQ_AREA_MAX_KM, FQ_CLOSE_HZ, FQ_FREQ_MAX_KM, areaPart, closeLabel, detailArea, distLabel, distParts, distSteps, freqPart, nearBands,
} from './fq.js';
import { ATLAS_TOL_HZ } from './atlas.js';
import { FqData, type FqScan } from './fq-data.js';
import { units } from './units.js';
import { escapeHtml as esc } from './util/html.js';

export interface FqHost {
  /** The device's position (a fix, or the last one kept), or null. */
  pos(): { lat: number; lon: number } | null;
  /** A rough position when there is none (the time zone's), or null. */
  fallback(): { lat: number; lon: number } | null;
  /** Ask for a fresh fix. */
  locate(): void;
  /** Open the app a target names, on its frequency (FQ closes first). */
  listen(t: FqTarget, name: string): void;
  /** Save a bookmark (or remove it when there is one on that frequency); true when it is saved now. */
  star(t: FqTarget, name: string): boolean;
  starred(hz: number): boolean;
  close(): void;
}

const RECENT_KEY = 'mm.fq.recent';
const WIDE = '(min-width: 900px)';

// icons, drawn as the mockup draws them
const I = {
  search: '<svg width="18" height="18" viewBox="0 0 24 24"><g fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/></g></svg>',
  gps: (s = 16) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24"><g fill="none" stroke="currentColor" stroke-width="2.2"><circle cx="12" cy="12" r="4"/><path d="M12 2v3M12 19v3M2 12h3M19 12h3"/></g></svg>`,
  pin: '<svg width="16" height="16" viewBox="0 0 24 24"><g fill="none" stroke="currentColor" stroke-width="2.2"><path d="M12 22s7-6.2 7-12a7 7 0 0 0-14 0c0 5.8 7 12 7 12z"/><circle cx="12" cy="10" r="2.5"/></g></svg>',
  wave: '<svg width="16" height="16" viewBox="0 0 24 24"><path d="M2 12c2.5 0 2.5-6 5-6s2.5 12 5 12 2.5-12 5-12 2.5 6 5 6" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/></svg>',
  chev: '<svg class="chev" width="14" height="14" viewBox="0 0 24 24"><path d="m9 5 7 7-7 7" fill="none" stroke="currentColor" stroke-width="2.4"/></svg>',
  play: (s = 12) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24"><path d="M8 5v14l11-7z" fill="currentColor"/></svg>`,
  back: '<svg width="14" height="14" viewBox="0 0 24 24"><path d="m15 5-7 7 7 7" fill="none" stroke="currentColor" stroke-width="2.6"/></svg>',
  star: (on: boolean) => `<svg width="15" height="15" viewBox="0 0 24 24"><path d="M12 2.5l2.9 6 6.6.9-4.8 4.6 1.2 6.5L12 17.4l-5.9 3.1 1.2-6.5L2.5 9.4l6.6-.9z" fill="${on ? 'currentColor' : 'none'}" stroke="currentColor" stroke-width="2"/></svg>`,
  share: '<svg width="15" height="15" viewBox="0 0 24 24"><path d="M4 12v7a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-7M12 3v12M7 8l5-5 5 5" fill="none" stroke="currentColor" stroke-width="2.2"/></svg>',
  ring: '<svg class="ring" width="11" height="11" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9" fill="none" stroke="currentColor" stroke-width="2.4" stroke-dasharray="4 3"/><circle cx="12" cy="12" r="2.5" fill="currentColor"/></svg>',
  x: '<svg width="12" height="12" viewBox="0 0 24 24"><path d="M6 6l12 12M18 6 6 18" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round"/></svg>',
  safety: '<svg width="16" height="16" viewBox="0 0 24 24"><path d="M12 3 4 6v6c0 5 3.5 8 8 9 4.5-1 8-4 8-9V6z" fill="none" stroke="currentColor" stroke-width="2.2"/></svg>',
  gov: '<svg width="16" height="16" viewBox="0 0 24 24"><path d="M3 21h18M5 21V10l7-5 7 5v11M9 21v-6h6v6" fill="none" stroke="currentColor" stroke-width="2.2"/></svg>',
  air: '<svg width="16" height="16" viewBox="0 0 24 24"><path d="M21 15.5v-2L13.5 9V4a1.5 1.5 0 0 0-3 0v5L3 13.5v2l7.5-2.5V18l-2 1.5V21l3.5-1 3.5 1v-1.5l-2-1.5v-5z" fill="currentColor"/></svg>',
  rail: '<svg width="16" height="16" viewBox="0 0 24 24"><g fill="none" stroke="currentColor" stroke-width="2.2"><rect x="6" y="3" width="12" height="13" rx="3"/><path d="M6 11h12M9 20l-2 2M15 20l2 2M9 16v3M15 16v3"/></g></svg>',
  util: '<svg width="16" height="16" viewBox="0 0 24 24"><path d="M13 2 4 14h7l-1 8 9-12h-7z" fill="currentColor"/></svg>',
  ham: '<svg width="16" height="16" viewBox="0 0 24 24"><path d="M12 21V9M8 21h8M12 9 7 3M12 9l5-6M4.5 8.5a8 8 0 0 0 0 7M19.5 8.5a8 8 0 0 1 0 7" fill="none" stroke="currentColor" stroke-width="2.2"/></svg>',
  sea: '<svg width="16" height="16" viewBox="0 0 24 24"><path d="M12 3v14M7 7h10M5 14a7 7 0 0 0 14 0M2 20c2 0 2-1 4-1s2 1 4 1 2-1 4-1 2 1 4 1 2-1 4-1" fill="none" stroke="currentColor" stroke-width="2.2"/></svg>',
  hand: '<svg width="16" height="16" viewBox="0 0 24 24"><g fill="none" stroke="currentColor" stroke-width="2.2"><rect x="7" y="6" width="10" height="16" rx="2"/><path d="M14 6V2M10 11h4M10 15h4"/></g></svg>',
  biz: '<svg width="16" height="16" viewBox="0 0 24 24"><g fill="none" stroke="currentColor" stroke-width="2.2"><rect x="3" y="7" width="18" height="13" rx="2"/><path d="M8 7V4h8v3"/></g></svg>',
};
const MODE_TAG: Record<AtlasMode, string> = { P25: 'P25', DMR: 'DMR', NXDN: 'NXDN', TETRA: 'TETRA', analog: 'ANALOG', other: 'OTHER' };
const MODE_COLOR: Record<AtlasMode, string> = { P25: '#4c9dff', DMR: '#b28cff', NXDN: '#2fd4c8', TETRA: '#ffb547', analog: '#a9b5ca', other: '#56627a' };
const n = (v: number) => v.toLocaleString('en-US');
const cvar = (name: string) => `var(${name})`;
const secColor = (s: FqSec) => cvar(SEC_COLOR[s]);

/** The home tiles: a category, its icon, color and the search it runs. */
const HOME_CATS: { q: string; label: string; icon: string; color: string; count: (c: HomeCounts) => number | null }[] = [
  { q: 'safety', label: 'Safety', icon: I.safety, color: '--fam-safety', count: c => c.sec.ps ?? 0 },
  { q: 'gov', label: 'Gov', icon: I.gov, color: '--fam-voice', count: c => c.sec.gov ?? 0 },
  { q: 'air', label: 'Air', icon: I.air, color: '--fam-air', count: c => c.airports },
  { q: 'transit', label: 'Transit', icon: I.rail, color: '--fam-bcast', count: c => c.sec.trans ?? 0 },
  { q: 'utility', label: 'Utility', icon: I.util, color: '--fam-util', count: c => c.sec.util ?? 0 },
  { q: 'ham', label: 'Ham', icon: I.ham, color: '--fam-ham', count: () => null },
  { q: 'marine', label: 'Marine', icon: I.sea, color: '--fam-sea', count: () => null },
  { q: 'gmrs', label: 'GMRS', icon: I.hand, color: '--fam-duplex', count: () => null },
  { q: 'business', label: 'Business', icon: I.biz, color: '--fq-biz', count: c => c.sec.biz ?? 0 },
];
interface HomeCounts { all: number; sec: Partial<Record<FqSec, number>>; airports: number }

/** What the results screen shows. */
interface Results {
  q: string;
  /** The place searched around (a city, ZIP, airport) or null for near me. */
  place: FqPlace | null;
  /** The other places the text could be, for the strip. */
  alts: FqPlace[];
  /** A frequency searched: its strip (the plan's name and where it is heard). */
  freq: { hz: number; exact: boolean; name: string; target: FqTarget } | null;
  agencies: FqAgency[];
  nearby: FqAgency[];
  airports: FqAirport[];
  chans: FqChan[];
  ref: { lat: number; lon: number };
  /** A worldwide name or category search (fq/w), nearest to [ref] first; null when the tiles around were searched. */
  world: WorldRes | null;
  /** The range chips (distance, and closeness on a frequency typed with decimals), or null when none apply. */
  reach: Reach | null;
  /** A search wider than its own reach, read a page of tiles at a time as the list scrolls. */
  scan: ScanRes | null;
  /** The place (or name reading) the search was run with, so a range chip runs it again the same way. */
  forced?: FqPlace | 'name';
}
/** The distance steps and the one picked (km), the closeness steps and the one picked (Hz). */
interface Reach { steps: number[]; km: number; close: number[]; hz: number }
/** A wide search: the tiles read so far, what it keeps of each, and how the results are made from what is kept. */
interface ScanRes { sc: FqScan; pick: (t: FqTile) => FqTile; build: (set: FqSet) => void; loading: boolean }
/** A distance in the units picked in Settings. */
const dist = (km: number) => fmtKm(km, units());
/** A world search on screen: the hits read so far, the first [want] shown, more read as the list scrolls. */
interface WorldRes {
  text: string; ref: { lat: number; lon: number };
  hits: FqWorldHit[]; certain: number; left: number; want: number; more: boolean; loading: boolean;
}
type Detail = { t: 'agency'; a: FqAgency; ref: { lat: number; lon: number } } | { t: 'airport'; ap: FqAirport } | { t: 'wait' };
const worldId = (h: FqWorldHit) => `${h.entry.t}|${h.entry.key}|${h.entry.id}`;

export class FqUi {
  private q = '';
  private res: Results | null = null;
  private det: Detail | null = null;
  private filter: FqFilter = { sec: 'all', mode: '' };
  private opened = new Set<string>();
  private altsShown = false;
  private home: { counts: HomeCounts; safety: FqAgency[]; airports: FqAirport[]; ref: { lat: number; lon: number }; me: boolean } | null = null;
  private seq = 0;
  private timer = 0;
  private recent: string[] = [];
  private wide = matchMedia(WIDE);
  private busy = false;
  private locating = 0;
  /** Pages read with no scroll in between (a short list reads the next one by itself, twice at most). */
  private autoLoads = 0;
  private detTok = 0;

  constructor(private readonly root: HTMLElement, private readonly host: FqHost, readonly data = new FqData()) {
    try { const v = JSON.parse(localStorage.getItem(RECENT_KEY) ?? '[]'); if (Array.isArray(v)) this.recent = v.filter(x => typeof x === 'string').slice(0, 8); } catch { /* no storage */ }
    root.addEventListener('click', e => this.onClick(e));
    root.addEventListener('input', e => { const t = e.target as HTMLInputElement; if (t.matches('.fq-q')) this.onInput(t.value); });
    root.addEventListener('keydown', e => {
      const t = e.target as HTMLInputElement;
      if (t.matches('.fq-q') && e.key === 'Enter') { e.preventDefault(); clearTimeout(this.timer); this.remember(t.value); void this.search(t.value); t.blur(); }
    });
    this.wide.addEventListener('change', () => this.draw());
    // the results list reads its next page as it nears the end
    root.addEventListener('scroll', e => { if ((e.target as HTMLElement).classList?.contains('fq-main')) { this.autoLoads = 0; if (this.nearEnd()) void this.loadMore(); } }, true);
  }

  /** Opened: home (or the last results), drawn at once and filled as the tiles arrive. */
  open(): void {
    this.draw();
    if (!this.res) void this.loadHome();
  }
  /** The position may have changed (a fix arrived): home is measured again. */
  refresh(): void { if (!this.res) void this.loadHome(); else this.draw(); }

  private ref(): { ref: { lat: number; lon: number } | null; me: boolean } {
    const p = this.host.pos(); if (p) return { ref: p, me: true };
    return { ref: this.host.fallback(), me: false };
  }
  private remember(q: string): void {
    this.recent = pushRecent(this.recent, q);
    try { localStorage.setItem(RECENT_KEY, JSON.stringify(this.recent)); } catch { /* no storage */ }
  }

  // ---- loading ---------------------------------------------------------------------------------------------------

  private async loadHome(): Promise<void> {
    const { ref, me } = this.ref(); if (!ref) { this.home = null; this.draw(); return; }
    const s = ++this.seq;
    this.busy = true; this.draw();
    const set = await this.data.around(ref.lat, ref.lon, FQ_AIR_KM);
    if (s !== this.seq) return;
    const list = groupAgencies(areaRows(set, ref, FQ_NEAR_KM), ref).filter(a => a.fixed);
    const c = counts(list), aps = airports(set, ref, FQ_AIR_KM);
    const safety = list.filter(a => a.kind === 'ps').sort((a, b) => a.km - b.km || b.freqs.length - a.freqs.length).slice(0, 3);
    this.home = { counts: { all: c.all, sec: c.sec, airports: aps.filter(a => a.chans.length).length }, safety, airports: aps.filter(a => a.chans.length).slice(0, 6), ref, me };
    this.busy = false;
    this.draw();
  }

  private onInput(v: string): void {
    this.q = v;
    clearTimeout(this.timer);
    if (!v.trim()) { this.res = null; this.det = null; this.seq++; this.busy = false; this.draw(); void this.loadHome(); return; }
    this.timer = window.setTimeout(() => void this.search(v), 220);
  }

  /** Runs a search: every reading of the text, the first with data shown, the places it could also be on the strip. */
  async search(text: string, forced?: FqPlace | 'name', range?: { km: number; hz: number }): Promise<void> {
    const q = parseQuery(text); this.q = text;
    const s = ++this.seq;
    const { ref: me } = this.ref();
    const base = me ?? { lat: 39.5, lon: -98.35 };
    this.busy = true; this.filter = { sec: 'all', mode: '' }; this.opened.clear(); this.altsShown = false;
    if (!this.wide.matches) this.det = null;
    this.draw(true);
    const out: Results = { q: text, place: null, alts: [], freq: null, agencies: [], nearby: [], airports: [], chans: [], ref: base, world: null, reach: null, scan: null, forced };
    const done = () => { if (s !== this.seq) return; this.busy = false; this.res = out; this.draw(true); };
    const licCats = q.cats.filter(c => !PLAN_CATS.includes(c));
    const planCats = q.cats.filter(c => PLAN_CATS.includes(c));

    // a frequency: every agency on it around the reference, the plan's name for it, what is licensed next to it
    const f = q.readings.find((r): r is Extract<FqReading, { t: 'freq' }> => r.t === 'freq');
    if (f) {
      const km = range?.km ?? FQ_FREQ_KM, close = f.exact ? range?.hz ?? 0 : 0, wide = f.exact ? Math.max(FQ_NEARBY_HZ, close) : 0;
      out.freq = { hz: f.hz, exact: f.exact, name: planName(f.exact ? f.hz : (f.lo + f.hi) / 2), target: targetFor(f.hz) };
      out.reach = { steps: distSteps(FQ_FREQ_KM, FQ_FREQ_MAX_KM), km, close: f.exact ? FQ_CLOSE_HZ : [], hz: close };
      const build = (set: FqSet) => {
        const rows = freqRows(set, f, base, km, wide);
        const on = f.exact ? rows.filter(r => onFreq(r.hz, f.hz)) : rows;
        out.agencies = groupAgencies(on, base);
        if (!f.exact || !out.freq) return;
        const onKeys = new Set(out.agencies.map(a => a.key));
        out.nearby = groupAgencies(rows.filter(r => !onFreq(r.hz, f.hz) && !onKeys.has(r.key)), base);
        out.airports = airports(set, base, km).filter(a => a.chans.some(c => Math.abs(c.hz - f.hz) <= 5_000) || a.uhf.some(c => onFreq(c.hz, f.hz)));
        const pt = out.agencies.find(a => a.fixed)?.rows.find(r => onFreq(r.hz, f.hz));
        out.freq.target = pt ? targetFor(f.hz, pt.mode) : targetFor(f.hz);
      };
      if (km <= FQ_FREQ_KM) { const set = await this.data.around(base.lat, base.lon, FQ_FREQ_KM); if (s !== this.seq) return; build(set); }
      else {
        const lo = f.exact ? f.hz - ATLAS_TOL_HZ - wide : f.lo, hi = f.exact ? f.hz + ATLAS_TOL_HZ + wide : f.hi;
        out.scan = await this.scanFirst(base, km, t => freqPart(t, lo, hi), build); if (s !== this.seq) return;
      }
      done(); return;
    }

    // channel plans (ham, marine, weather, GMRS, MURS, CB): their channels
    if (planCats.length && !q.rest) {
      for (const c of planCats) out.chans.push(...planChannels(c));
      done(); return;
    }

    // a place to search around: forced from the strip, a postal code, an airport, or a city or county name
    let place: FqPlace | null = forced && forced !== 'name' ? forced : null;
    const alts: FqPlace[] = [];
    const text0 = q.rest;
    if (!place && forced !== 'name' && text0) {
      for (const r of q.readings) {
        if (r.t === 'zip') { const z = findZips(await this.data.zipRows(r.code), r.code, me); if (z.length) { place ??= z[0]; alts.push(...z.slice(1, 4)); } }
        else if (r.t === 'airport') {
          const list = await this.data.airportList();
          for (const id of identCandidates(r.ident)) { const a = list.get(id); if (a) { const p: FqPlace = { name: id, admin: a[2], cc: '', lat: a[0], lon: a[1], size: 0, type: 'a', code: id }; if (!place) place = p; else alts.push(p); break; } }
        } else if (r.t === 'place') { const pl = findPlaces(await this.data.placeRows(r.text), r.text, me); if (pl.length) { if (!place) place = pl[0]; alts.push(...pl.filter(p => p !== place).slice(0, 4)); } }
        if (s !== this.seq) return;
      }
    }
    // a call sign: the rows with it around (a place found for it is not asked for)
    const call = q.readings.find((r): r is Extract<FqReading, { t: 'call' }> => r.t === 'call');
    if (call && !forced) {
      const set = await this.data.around(base.lat, base.lon, FQ_FREQ_KM); if (s !== this.seq) return;
      const rows = callRows(set, call.call);
      if (rows.length) { out.agencies = groupAgencies(rows, base); done(); return; }
    }
    // an airport: its card opens, and the results are what is around it
    if (place?.type === 'a') {
      const set = await this.data.around(place.lat, place.lon, 30); if (s !== this.seq) return;
      const ap = airports(set, place, 30).find(a => a.ident === place!.code);
      // its distance is from the device, as every other distance on the card
      if (ap) { const at = { ...ap, km: me ? kmBetween(me.lat, me.lon, ap.lat, ap.lon) : ap.km }; out.airports = [at]; this.det = { t: 'airport', ap: at }; }
    }

    // names and categories worldwide (fq/w), nearest first: from the place for "place + words" ("pasadena fire"
    // is fire from Pasadena), else from the device. A place alone, an airport and a ZIP alone keep the area search;
    // no world index yet, a mode or "business" alone, or nothing found fall back to it as well.
    if (place ? place.type !== 'a' && licCats.length > 0 : !!text0 || licCats.length > 0) {
      const placeWords = new Set(place ? placeFold(text0).split(' ') : []);
      const wText = place ? placeFold(text).split(' ').filter(w => w && !placeWords.has(w)).join(' ') : text;
      const wRef = place ?? base;
      const r = wText ? await this.data.worldSearch(wText, wRef, FQ_WORLD_PAGE) : null;
      if (s !== this.seq) return;
      if (r && !r.plan.partial && r.hits.length) {
        out.world = { text: wText, ref: wRef, hits: r.hits, certain: r.certain, left: r.left, want: FQ_WORLD_PAGE, more: r.hits.length > FQ_WORLD_PAGE || r.left > 0, loading: false };
        out.ref = wRef; out.place = place; out.alts = alts;
        this.autoLoads = 0;
        done(); return;
      }
    }

    if (place) {
      // around a place: its own agencies first, the category words as a filter
      const at = place, own = placeRadius(at), km = range?.km ?? own, apAt = out.airports;
      out.reach = { steps: distSteps(own, FQ_AREA_MAX_KM), km, close: [], hz: 0 };
      const words = at.type === 'c' || at.type === 'k' ? placeFold(at.name).replace(/ county$/, '').toUpperCase().split(' ').filter(Boolean) : [];
      const build = (set: FqSet) => {
        let list = groupAgencies(areaRows(set, at, km), at, words);
        for (const c of licCats) list = list.filter(a => catMatches(c, a));
        out.agencies = list;
        if (!licCats.length || licCats.includes('air')) out.airports = apAt.length ? apAt : airports(set, at, km + 15).filter(a => a.chans.length).slice(0, 6);
      };
      if (km <= own) { const set = await this.data.around(at.lat, at.lon, km + 5); if (s !== this.seq) return; build(set); }
      else { out.scan = await this.scanFirst(at, km + 5, t => areaPart(t, at, km), build); if (s !== this.seq) return; }
      out.place = at; out.alts = alts; out.ref = at;
      if (planCats.length) for (const c of planCats) out.chans.push(...planChannels(c));
      done(); return;
    }

    // near the device: categories as a filter over what is around, else the agency name
    if (licCats.length && !text0) {
      const km = range?.km ?? FQ_NEAR_KM;
      out.reach = { steps: distSteps(FQ_NEAR_KM, FQ_AREA_MAX_KM), km, close: [], hz: 0 };
      const build = (set: FqSet) => {
        let list = groupAgencies(areaRows(set, base, km), base);
        for (const c of licCats) list = list.filter(a => catMatches(c, a));
        out.agencies = list;
        if (licCats.includes('air')) out.airports = airports(set, base, Math.max(FQ_AIR_KM, km)).filter(a => a.chans.length);
      };
      if (km <= FQ_NEAR_KM) { const set = await this.data.around(base.lat, base.lon, FQ_NEAR_KM + 5); if (s !== this.seq) return; build(set); }
      else { out.scan = await this.scanFirst(base, km + 5, t => areaPart(t, base, km), build); if (s !== this.seq) return; }
      done(); return;
    }
    const set = await this.data.around(base.lat, base.lon, FQ_FREQ_KM); if (s !== this.seq) return;
    let list = groupAgencies(nameRows(set, text0), base);
    for (const c of licCats) list = list.filter(a => catMatches(c, a));
    // a roaming agency with a fixed site out of range is still found by its name: show it as fixed when it has any
    out.agencies = list.map(a => a.fixed ? a : { ...a, fixed: a.rows.some(r => r.radiusKm === 0) });
    out.alts = alts;
    done();
  }

  // ---- events ----------------------------------------------------------------------------------------------------

  private onClick(e: Event): void {
    const el = (e.target as HTMLElement).closest<HTMLElement>('[data-fq]'); if (!el) return;
    const [act, arg = ''] = (el.dataset.fq ?? '').split(':');
    switch (act) {
      case 'gps': this.locateNow(); break;
      case 'close': this.host.close(); break;
      case 'clear': { this.q = ''; this.res = null; this.det = null; this.seq++; this.busy = false; this.draw(); void this.loadHome(); const i = this.root.querySelector<HTMLInputElement>('.fq-q'); i?.focus(); break; }
      case 'q': { const v = decodeURIComponent(arg); this.q = v; this.remember(v); void this.search(v); break; }
      case 'sec': this.filter = { ...this.filter, sec: arg === 'all' ? 'all' : arg as FqSec }; this.draw(); break;
      case 'mode': this.filter = { ...this.filter, mode: this.filter.mode === arg ? '' : arg as AtlasMode }; this.draw(); break;
      case 'dist': this.setReach(Number(arg), null); break;
      case 'hz': this.setReach(null, Number(arg)); break;
      case 'more': void this.loadMore(); break;
      case 'fold': if (this.opened.has(arg)) this.opened.delete(arg); else this.opened.add(arg); this.draw(); break;
      case 'strip': this.altsShown = !this.altsShown; this.draw(); break;
      case 'alt': { const r = this.res; if (!r) break; if (arg === 'name') void this.search(r.q, 'name'); else { const p = r.alts[Number(arg)]; if (p) void this.search(r.q, p); } break; }
      case 'ag': { const a = this.findAgency(decodeURIComponent(arg)); if (a) this.showAgency(a.a, a.ref); break; }
      case 'ap': { const ap = this.findAirport(decodeURIComponent(arg)); if (ap) { this.detTok++; this.det = { t: 'airport', ap }; this.draw(); this.scrollDetail(); } break; }
      case 'wh': void this.openWorld(decodeURIComponent(arg)); break;
      case 'back': this.detTok++; this.det = null; this.draw(); break;
      case 'listen': { const t = this.detailTarget(); if (t) this.host.listen(t, this.detailName()); break; }
      case 'play': { const [app, hz, mode, ident] = arg.split(','); this.host.listen({ app: app as FqTarget['app'], hz: Number(hz), mode: mode as FqTarget['mode'], ident: ident || undefined, uhf: ident ? Number(hz) >= 225e6 : undefined }, this.detailName() || fmtHz(Number(hz))); break; }
      case 'star': { const t = this.starTarget(); if (t) { this.host.star(t, this.detailName()); this.draw(); } break; }
      case 'share': void this.share(); break;
    }
  }
  private locateNow(): void {
    this.host.locate();
    const before = JSON.stringify(this.host.pos());
    clearInterval(this.locating);
    let left = 15;
    this.locating = window.setInterval(() => {
      if (JSON.stringify(this.host.pos()) !== before) { clearInterval(this.locating); this.refresh(); }
      else if (--left <= 0) clearInterval(this.locating);
    }, 1000);
  }
  private findAgency(key: string): { a: FqAgency; ref: { lat: number; lon: number } } | null {
    if (this.res) { const a = [...this.res.agencies, ...this.res.nearby].find(x => x.key === key); if (a) return { a, ref: this.res.ref }; }
    if (this.home) { const a = this.home.safety.find(x => x.key === key); if (a) return { a, ref: this.home.ref }; }
    return null;
  }
  private findAirport(ident: string): FqAirport | null {
    return this.res?.airports.find(a => a.ident === ident) ?? this.home?.airports.find(a => a.ident === ident) ?? null;
  }
  /**
   * An agency's card: the agency as found (its rows on the frequency, or in the area) is widened to all its rows in
   * the tiles around, so the card lists every frequency and site it has there.
   */
  /** The first page of a wide search, its results made. */
  private async scanFirst(ref: { lat: number; lon: number }, km: number, pick: (t: FqTile) => FqTile, build: (set: FqSet) => void): Promise<ScanRes> {
    const sc = await this.data.scanMore(await this.data.scanStart(ref, km), pick);
    build(sc.set);
    return { sc, pick, build, loading: false };
  }
  /** The next page of a wide search: the next tiles, nearest first, and the results made again. */
  private async scanMore(r: Results, x: ScanRes): Promise<void> {
    if (x.loading || !x.sc.left) return;
    const s = this.seq;
    x.loading = true;
    const sc = await this.data.scanMore(x.sc, x.pick);
    if (s !== this.seq || this.res !== r) return;
    x.sc = sc; x.loading = false; x.build(sc.set);
    this.draw();
  }
  /** A range chip: the same search again, out to [km] or [hz] off the frequency (the chip lights at once). */
  private setReach(km: number | null, hz: number | null): void {
    const r = this.res, x = r?.reach; if (!r || !x) return;
    const next = { km: km ?? x.km, hz: hz ?? x.hz };
    if (next.km === x.km && next.hz === x.hz) return;
    x.km = next.km; x.hz = next.hz;
    void this.search(r.q, r.forced, next);
  }

  /** The next page of a world search (what was read already first, then the next files). */
  private async loadMore(): Promise<void> {
    if (this.res?.scan) { void this.scanMore(this.res, this.res.scan); return; }
    const r = this.res, w = r?.world; if (!r || !w || !w.more || w.loading) return;
    const s = this.seq, want = w.want + FQ_WORLD_PAGE;
    if (w.hits.length >= want && w.certain >= want) { w.want = want; w.more = w.hits.length > want || w.left > 0; this.draw(); return; }
    w.loading = true;
    const x = await this.data.worldSearch(w.text, w.ref, want);
    if (s !== this.seq || this.res !== r) return;
    w.loading = false;
    if (!x) w.more = false;
    else Object.assign(w, { hits: x.hits, certain: x.certain, left: x.left, want, more: x.hits.length > want || x.left > 0 });
    this.draw();
  }
  /** Whether the results list is scrolled (or short enough) to its last screen. */
  private nearEnd(): boolean {
    const main = this.root.querySelector<HTMLElement>('.fq-main');
    if (!main || !main.clientHeight || !(this.res?.world?.more || this.res?.scan?.sc.left)) return false;
    return main.scrollHeight - main.scrollTop - main.clientHeight < 500;
  }
  /** A world hit's card: its tiles (or its airport's) are read for it, near or far. */
  private async openWorld(id: string): Promise<void> {
    const w = this.res?.world; if (!w) return;
    const h = w.hits.find(x => worldId(x) === id); if (!h) return;
    const tok = ++this.detTok;
    this.det = { t: 'wait' }; this.draw(); this.scrollDetail();
    if (h.entry.t === 'airport') {
      const ap = await this.data.worldAirport(h, w.ref);
      if (tok !== this.detTok) return;
      const me = this.host.pos();
      this.det = ap ? { t: 'airport', ap: { ...ap, km: me ? kmBetween(me.lat, me.lon, ap.lat, ap.lon) : ap.km } } : null;
      this.draw(); return;
    }
    const a = await this.data.worldAgency(h, w.ref);
    if (tok !== this.detTok) return;
    if (!a) { this.det = null; this.draw(); return; }
    a.fixed = h.fixed;
    void this.showAgency(a, w.ref);
  }
  private async showAgency(a: FqAgency, ref: { lat: number; lon: number }): Promise<void> {
    this.detTok++;
    this.det = { t: 'agency', a, ref }; this.draw(); this.scrollDetail();
    const s = this.seq;
    // one found far out by a wide search is read around its own nearest row
    const at = detailArea(a, ref);
    const set = await this.data.around(at.lat, at.lon, at.km);
    const rows = at.far ? set.rows.filter(r => r.key === a.key)
      : set.rows.filter(r => r.key === a.key && (r.radiusKm > 0 ? kmBetween(ref.lat, ref.lon, r.lat, r.lon) <= r.radiusKm + 20 : kmBetween(ref.lat, ref.lon, r.lat, r.lon) <= Math.max(FQ_FREQ_KM, a.km + 20)));
    const full = rows.length >= a.rows.length ? agencyOf(rows, ref) : a;
    full.nameHit = a.nameHit; full.fixed = a.fixed;
    // the FCC service and station class of its rows, where the sidecar is there
    await Promise.all([...new Set(full.rows.map(r => r.tile))].map(async k => { const t = this.data.loaded(k); if (t && !this.extras.has(k)) this.extras.set(k, await this.data.extrasFor(t)); }));
    if (s !== this.seq && this.det?.t === 'agency' && this.det.a.key !== a.key) return;
    if (this.det?.t === 'agency' && this.det.a.key === a.key) { this.det = { t: 'agency', a: full, ref }; this.draw(); }
  }
  private scrollDetail(): void { const side = this.root.querySelector<HTMLElement>('.fq-side'); if (side) side.scrollTop = 0; }
  /** The sidecar extras read so far, by tile (null: none for that tile). */
  private extras = new Map<string, Map<number, FqExtra> | null>();
  private extrasOf = (r: FqRow) => this.extras.get(r.tile)?.get(r.i);

  private detailGroups(): FqGroup[] {
    const d = this.det; if (!d || d.t !== 'agency') return [];
    return freqGroups(d.a, d.ref, r => this.extrasOf(r));
  }
  private detailTarget(): FqTarget | null {
    const d = this.det; if (!d) return this.res?.freq?.target ?? null;
    if (d.t === 'wait') return null;
    if (d.t === 'airport') { const c = airSummary(d.ap, 1)[0] ?? d.ap.uhf[0]; return c ? targetFor(c.hz, '', d.ap.ident) : null; }
    return listenFor(this.detailGroups());
  }
  private detailName(): string { const d = this.det; return !d ? (this.res?.freq ? `${fmtHz(this.res.freq.hz)} ${this.res.freq.name}`.trim() : '') : d.t === 'wait' ? '' : d.t === 'airport' ? `${d.ap.ident} ${d.ap.name}` : d.a.name; }
  /** A bookmark is a frequency in Dispatch (digital) or Audio, whatever app LISTEN opens. */
  private starTarget(): FqTarget | null {
    const d = this.det; if (!d || d.t === 'wait') return null;
    if (d.t === 'airport') { const c = airSummary(d.ap, 1)[0]; return c ? { app: 'audio', hz: c.hz, mode: 'AM' } : null; }
    const t = this.detailTarget(); if (!t) return null;
    return t.app === 'fleet' ? t : { app: 'audio', hz: t.hz, mode: t.mode };
  }
  private async share(): Promise<void> {
    const d = this.det; if (!d || d.t === 'wait') return;
    const lines = d.t === 'airport'
      ? [`${d.ap.ident} ${d.ap.name}`, ...[...d.ap.chans].sort((a, b) => airTypeRank(a.type) - airTypeRank(b.type) || a.hz - b.hz).map(c => `${c.type} ${(c.hz / 1e6).toFixed(3)}`)]
      : [d.a.name, ...this.detailGroups().flatMap(g => g.rows.filter(r => !r.input).map(r => `${fmtHz(r.hz)} ${MODE_TAG[r.mode]}${r.calls.length ? ' ' + r.calls.join(' ') : ''}`))];
    const text = lines.join('\n');
    try { if (navigator.share) { await navigator.share({ title: lines[0], text }); return; } } catch { return; }
    try { await navigator.clipboard?.writeText(text); } catch { /* no clipboard */ }
  }

  // ---- drawing ---------------------------------------------------------------------------------------------------

  /** Draws everything. The search box is kept (and its caret) when it is already there. */
  draw(keepScroll = false): void {
    const wide = this.wide.matches, showDet = !!this.det;
    let shell = this.root.querySelector<HTMLElement>('.fq');
    if (!shell) {
      this.root.innerHTML = `<div class="fq"><div class="fq-main"><div class="fq-search">${I.search}<input class="fq-q" type="search" inputmode="search" enterkeyhint="search" autocomplete="off" spellcheck="false" placeholder="Frequency, city, ZIP, agency or type" aria-label="Search"><button class="fq-x" data-fq="clear" aria-label="Clear">${I.x}</button><span class="fq-keys"></span></div><div class="fq-content"></div></div><div class="fq-side"></div></div>`;
      shell = this.root.querySelector<HTMLElement>('.fq')!;
    }
    const input = shell.querySelector<HTMLInputElement>('.fq-q')!;
    if (input.value !== this.q) input.value = this.q;
    shell.classList.toggle('det', showDet);
    shell.classList.toggle('wide', wide);
    shell.classList.toggle('has-q', !!this.q);
    shell.querySelector<HTMLElement>('.fq-keys')!.innerHTML = this.res ? '' : this.homeKeys();
    const main = shell.querySelector<HTMLElement>('.fq-main')!, top = main.scrollTop;
    shell.querySelector<HTMLElement>('.fq-content')!.innerHTML = this.res ? this.resultsHtml(this.res) : this.homeHtml();
    shell.querySelector<HTMLElement>('.fq-side')!.innerHTML = this.det ? this.detailHtml(this.det) : '';
    if (!keepScroll) main.scrollTop = top; else if (keepScroll && this.res) main.scrollTop = 0;
    // a short world list reads its next page by itself (twice at most until the list is scrolled)
    if ((this.res?.world?.more && !this.res.world.loading || this.res?.scan?.sc.left && !this.res.scan.loading) && this.autoLoads < 2) requestAnimationFrame(() => { if (this.nearEnd() && this.autoLoads < 2) { this.autoLoads++; void this.loadMore(); } });
  }

  /** Home's keys at the search box's right end: the location key, and (wide) a close key. */
  private homeKeys(): string {
    const on = !!this.host.pos();
    return `<button class="fq-icb gps${on ? ' on' : ''}" data-fq="gps" aria-label="Location">${I.gps()}</button><button class="fq-icb fq-close" data-fq="close" aria-label="Close">${I.x}</button>`;
  }

  private homeHtml(): string {
    const h = this.home;
    const recent = this.recent.length ? `<div class="fq-hs">${this.recent.map(r => `<button class="fq-chip" data-fq="q:${encodeURIComponent(r)}">${esc(r)}</button>`).join('')}</div>` : '';
    const c = h?.counts;
    const bar = c ? (['ps', 'gov', 'util', 'trans', 'air', 'biz'] as FqSec[]).filter(s => (c.sec[s] ?? 0) > 0).map(s => `<span style="flex:${c.sec[s]};background:${s === 'biz' ? 'var(--fq-biz-bar)' : secColor(s)}"></span>`).join('') : '';
    const hero = `<div class="fq-hero${this.busy && !h ? ' loading' : ''}"><div class="top"><div class="big">${c ? n(c.all) : ''}</div><div class="rad">${I.gps(13)}${distLabel(FQ_NEAR_KM, units())}</div></div><div class="fq-bar">${bar}</div></div>`;
    const cats = `<div class="fq-cats">${HOME_CATS.map(k => { const v = c ? k.count(c) : null; return `<button class="fq-cat" style="--c:${cvar(k.color)}" data-fq="q:${k.q}"><span class="g">${k.icon}</span><span class="nm"><b>${k.label}</b>${v !== null && c ? `<small>${n(v)}</small>` : ''}</span></button>`; }).join('')}</div>`;
    const safety = h?.safety.length ? `<button class="fq-sec" style="--c:var(--fam-safety)" data-fq="q:safety"><span class="dot"></span>Safety${I.chev}</button>${h.safety.map(a => this.cardHtml(a, false)).join('')}` : '';
    const air = h?.airports.length ? `<button class="fq-sec" style="--c:var(--fam-air)" data-fq="q:air"><span class="dot"></span>Air${I.chev}</button><div class="fq-aps">${h.airports.slice(0, 3).map(a => this.apCardHtml(a, false)).join('')}</div>` : '';
    return `${recent}${h || this.busy ? hero : ''}${cats}${safety}${air}`;
  }

  private cardHtml(a: FqAgency, freqs = true): string {
    const sec = secOf(a);
    const modes = (Object.keys(a.modes) as AtlasMode[]).filter(m => m !== 'other').sort((x, y) => Number(x === 'analog') - Number(y === 'analog') || (a.modes[y] ?? 0) - (a.modes[x] ?? 0));
    const f = freqs ? cardFreqs(a) : [];
    return `<button class="fq-card" style="--c:${secColor(sec === 'roam' ? (a.kind === 'biz' ? 'biz' : a.kind as FqSec) : sec)}" data-fq="ag:${encodeURIComponent(a.key)}">
      <span class="t"><b>${esc(a.name)}</b><span class="km">${a.fixed ? dist(a.km) : `${I.ring}${dist(a.areaKm)}`}</span></span>
      <span class="m">${modes.map(m => `<span class="fq-tag" style="--c:${MODE_COLOR[m]}">${MODE_TAG[m]}</span>`).join('')}<span class="n">${a.freqs.length}</span></span>
      ${f.length ? `<span class="f">${f.map(fmtHz).join(' <i>·</i> ')}</span>` : ''}</button>`;
  }
  private apCardHtml(a: FqAirport, chans = true): string {
    const s = chans ? airSummary(a) : [];
    return `<button class="fq-apc" data-fq="ap:${encodeURIComponent(a.ident)}"><span class="h"><b>${esc(a.ident)}</b><span>${dist(a.km)}</span></span>${s.length ? `<span class="ch">${s.map(c => `<i>${esc(c.type.split(' ')[0])}</i>${(c.hz / 1e6).toFixed(3)}`).join('')}</span>` : ''}</button>`;
  }

  private resultsHtml(r: Results): string {
    let strip = '';
    if (r.freq) {
      const t = r.freq.target;
      strip = `<div class="fq-place freq"><span class="ic">${I.wave}</span><b>${r.freq.exact ? fmtHz(r.freq.hz) : `${Math.floor(r.freq.hz / 1e6)} MHz`}</b><span>${esc(r.freq.name)}</span>${r.freq.exact ? `<button class="fq-play" style="--c:${cvar(APP_COLOR[t.app])}" data-fq="play:${t.app},${t.hz},${t.mode},${t.ident ?? ''}" aria-label="Listen">${I.play()}</button>` : ''}</div>`;
    } else if (r.place) {
      const alts = r.alts.length || r.agencies.length;
      strip = `<button class="fq-place" data-fq="strip">${I.pin}<b>${esc(placeLabel(r.place))}</b>${r.world ? '' : `<span>${distLabel(r.reach?.km ?? placeRadius(r.place), units())}</span>`}</button>`;
      if (this.altsShown && alts) strip += `<div class="fq-hs">${r.alts.map((p, i) => `<button class="fq-chip" data-fq="alt:${i}">${I.pin}${esc(placeLabel(p))}</button>`).join('')}<button class="fq-chip" data-fq="alt:name">${I.search.replace('width="18" height="18"', 'width="13" height="13"')}${esc(r.q)}</button></div>`;
    } else if (r.alts.length) {
      strip = `<div class="fq-hs">${r.alts.map((p, i) => `<button class="fq-chip" data-fq="alt:${i}">${I.pin}${esc(placeLabel(p))}</button>`).join('')}</div>`;
    }
    const reach = this.reachHtml(r);
    if (this.busy) return `${strip}${reach}<div class="fq-wait"><span></span><span></span><span></span></div>`;
    if (r.world) return strip + this.worldHtml(r.world);
    const c = counts(r.agencies);
    const chips = r.agencies.length ? `<div class="fq-hs">
      <button class="fq-chip${this.filter.sec === 'all' ? ' on' : ''}" data-fq="sec:all">All <b>${n(c.all)}</b></button>
      ${SEC_ORDER.filter(s => c.sec[s]).map(s => `<button class="fq-chip${this.filter.sec === s ? ' on' : ''}" style="--c:${secColor(s)}" data-fq="sec:${s}" aria-label="${SEC_LABEL[s]}"><span class="dot"></span>${n(c.sec[s]!)}</button>`).join('')}
      ${(MODE_CATS as AtlasMode[]).filter(m => c.mode[m]).map(m => `<button class="fq-chip${this.filter.mode === m ? ' on' : ''}" data-fq="mode:${m}">${MODE_TAG[m]}</button>`).join('')}</div>` : '';
    const secs = sections(r.agencies, this.filter);
    const aps = r.airports.length && (this.filter.sec === 'all' || this.filter.sec === 'air') && !this.filter.mode
      ? `<div class="fq-sec" style="--c:var(--fam-air)"><span class="dot"></span>Air<em>${r.airports.length}</em></div><div class="fq-aps">${r.airports.map(a => this.apCardHtml(a)).join('')}</div>` : '';
    let body = '', apsDone = false;
    for (const s of secs) {
      // airports sit with the Air section, or after Safety when there is none
      if (!apsDone && aps && (s.sec === 'air' || SEC_ORDER.indexOf(s.sec) > SEC_ORDER.indexOf('ps'))) { body += aps; apsDone = true; }
      if (s.folded && !this.opened.has(s.sec)) { body += `<button class="fq-fold" style="--c:${secColor(s.sec)}" data-fq="fold:${s.sec}"><span class="dot"></span>${SEC_LABEL[s.sec]}<em>${n(s.agencies.length)}</em>${I.chev}</button>`; continue; }
      const head = s.folded ? `<button class="fq-sec" style="--c:${secColor(s.sec)}" data-fq="fold:${s.sec}"><span class="dot"></span>${SEC_LABEL[s.sec]}<em>${n(s.agencies.length)}</em></button>` : `<div class="fq-sec" style="--c:${secColor(s.sec)}"><span class="dot"></span>${SEC_LABEL[s.sec]}<em>${n(s.agencies.length)}</em></div>`;
      body += head + s.agencies.slice(0, 120).map(a => this.cardHtml(a)).join('');
    }
    if (!apsDone) body += aps;
    if (r.nearby.length && r.freq && this.filter.sec === 'all' && !this.filter.mode) {
      // nearby frequencies by how close they are: folded at Exact, open once a closeness is picked
      const picked = (r.reach?.hz ?? 0) > 0;
      for (const b of nearBands(r.nearby, r.freq.hz, r.reach?.hz ?? 0)) {
        const k = `near${b.hz}`, open = this.opened.has(k) !== picked;
        body += open
          ? `<button class="fq-sec" style="--c:var(--muted)" data-fq="fold:${k}"><span class="dot"></span>${closeLabel(b.hz)}<em>${n(b.agencies.length)}</em></button>${b.agencies.slice(0, 80).map(a => this.cardHtml(a)).join('')}`
          : `<button class="fq-fold" style="--c:var(--muted)" data-fq="fold:${k}"><span class="dot"></span>${closeLabel(b.hz)}<em>${n(b.agencies.length)}</em>${I.chev}</button>`;
      }
    }
    if (r.chans.length) body += `<div class="fq-group">${r.chans.map(ch => this.chanRowHtml(ch.hz, esc(ch.name), ch.target, false)).join('')}</div>`;
    // the next tiles read as the list scrolls; a list too short to scroll reads them on a tap
    if (r.scan?.sc.left) body += '<div class="fq-wait fq-more" data-fq="more" role="button" aria-label="More"><span></span><span></span><span></span></div>';
    else if (!body) body = `<div class="fq-empty">${I.search}<b>0</b></div>`;
    return `${strip}${chips}${reach}${body}<div style="height:12px"></div>`;
  }

  /** The range chips: how far, then (a frequency typed with decimals) how close. */
  private reachHtml(r: Results): string {
    const x = r.reach; if (!x || (x.steps.length < 2 && !x.close.length)) return '';
    const u = units();
    const d = x.steps.map(km => `<button class="fq-chip${x.km === km ? ' on' : ''}" data-fq="dist:${km}">${distLabel(km, u)}</button>`).join('');
    const c = x.close.map(hz => `<button class="fq-chip${x.hz === hz ? ' on' : ''}" data-fq="hz:${hz}">${closeLabel(hz)}</button>`).join('');
    return `<div class="fq-hs fq-reach">${d}${c ? `<span class="fq-sep"></span>${c}` : ''}</div>`;
  }

  /** A world search: the sections of the hits shown so far, nearest first, and a quiet row while the next page reads. */
  private worldHtml(w: WorldRes): string {
    const vis = w.hits.slice(0, w.want), c = worldCounts(vis);
    const chips = `<div class="fq-hs">
      <button class="fq-chip${this.filter.sec === 'all' ? ' on' : ''}" data-fq="sec:all">All <b>${n(c.all)}</b></button>
      ${SEC_ORDER.filter(x => c.sec[x]).map(x => `<button class="fq-chip${this.filter.sec === x ? ' on' : ''}" style="--c:${secColor(x)}" data-fq="sec:${x}" aria-label="${SEC_LABEL[x]}"><span class="dot"></span>${n(c.sec[x]!)}</button>`).join('')}
      ${(MODE_CATS as AtlasMode[]).filter(m => c.mode[m]).map(m => `<button class="fq-chip${this.filter.mode === m ? ' on' : ''}" data-fq="mode:${m}">${MODE_TAG[m]}</button>`).join('')}</div>`;
    let body = '';
    for (const x of worldSections(vis, this.filter)) {
      if (x.folded && !this.opened.has(x.sec)) { body += `<button class="fq-fold" style="--c:${secColor(x.sec)}" data-fq="fold:${x.sec}"><span class="dot"></span>${SEC_LABEL[x.sec]}<em>${n(x.hits.length)}</em>${I.chev}</button>`; continue; }
      const head = x.folded ? `<button class="fq-sec" style="--c:${secColor(x.sec)}" data-fq="fold:${x.sec}"><span class="dot"></span>${SEC_LABEL[x.sec]}<em>${n(x.hits.length)}</em></button>` : `<div class="fq-sec" style="--c:${secColor(x.sec)}"><span class="dot"></span>${SEC_LABEL[x.sec]}<em>${n(x.hits.length)}</em></div>`;
      body += head + x.hits.map(h => this.worldCardHtml(h)).join('');
    }
    if (!body && !w.more) body = `<div class="fq-empty">${I.search}<b>0</b></div>`;
    if (w.more) body += '<div class="fq-wait fq-more"><span></span><span></span><span></span></div>';
    return `${chips}${body}<div style="height:12px"></div>`;
  }
  private worldCardHtml(h: FqWorldHit): string {
    const e = h.entry, id = encodeURIComponent(worldId(h));
    const km = `<span class="km">${h.fixed ? '' : I.ring}${dist(h.km)}</span>`;
    if (e.t === 'airport') return `<button class="fq-card" style="--c:var(--fam-air)" data-fq="wh:${id}"><span class="t"><b>${esc(e.key)} <span class="sub">${esc(e.name)}</span></b>${km}</span><span class="m"><span class="n">${e.freqs}</span></span></button>`;
    const sec = h.sec === 'roam' ? (e.kind === 'biz' ? 'biz' : e.kind as FqSec) : h.sec;
    const modes = (Object.keys(e.modes) as AtlasMode[]).filter(m => m !== 'other').sort((x, y) => Number(x === 'analog') - Number(y === 'analog') || (e.modes[y] ?? 0) - (e.modes[x] ?? 0));
    return `<button class="fq-card" style="--c:${secColor(sec)}" data-fq="wh:${id}"><span class="t"><b>${esc(h.title)}</b>${km}</span><span class="m">${modes.map(m => `<span class="fq-tag" style="--c:${MODE_COLOR[m]}">${MODE_TAG[m]}</span>`).join('')}<span class="n">${e.freqs}</span></span></button>`;
  }

  private chanRowHtml(hz: number, who: string, t: FqTarget, input: boolean): string {
    return `<div class="fq-fr${input ? ' in' : ''}"><div class="hz">${fmtHz(hz)}</div><div class="who">${who}</div><button class="fq-play" style="--c:${cvar(APP_COLOR[t.app])}" data-fq="play:${t.app},${t.hz},${t.mode},${t.ident ?? ''}" aria-label="Listen">${I.play()}</button></div>`;
  }

  private detailHtml(d: Detail): string {
    const starOn = (() => { const t = this.starTarget(); return !!t && this.host.starred(t.hz); })();
    const nav = `<div class="fq-nav"><button class="fq-icb" data-fq="back" aria-label="Back">${I.back}</button><div class="fq-tn"></div><button class="fq-icb" data-fq="share" aria-label="Share">${I.share}</button><button class="fq-icb${starOn ? ' lit' : ''}" data-fq="star" aria-label="Bookmark">${I.star(starOn)}</button></div>`;
    if (d.t === 'wait') return `${nav}<div class="fq-wait"><span></span><span></span><span></span></div>`;
    if (d.t === 'airport') return nav + this.airportDetail(d.ap);
    const a = d.a, sec = secOf(a), color = secColor(sec === 'roam' ? (a.kind === 'biz' ? 'biz' : a.kind as FqSec) : sec);
    const groups = this.detailGroups(), listen = listenFor(groups);
    const svc = [...new Set(a.rows.flatMap(r => this.extrasOf(r)?.svc ?? []))];
    const mix = MODE_ORDER_DRAW.filter(m => a.modes[m]).map(m => `<span style="flex:${a.modes[m]};background:${MODE_COLOR[m]}"></span>`).join('');
    const sites = sitesOf(a, d.ref);
    // the stat is from the device (the card it came from measured from the place searched); an agency with no fixed
    // site shows the radius of its operating area instead of a distance
    const me = this.host.pos() ?? d.ref, fixedKm = nearestFixedKm(a, me);
    const u = units(), kmParts = distParts(fixedKm ?? a.areaKm, u);
    const kmStat = fixedKm !== null ? `<b>${kmParts[0]}</b><small>${kmParts[1]}</small>` : `<b>${kmParts[0]}</b><small>area ${kmParts[1]}</small>`;
    return `${nav}<div class="fq-dhead" style="--c:${color}">
      <div class="chips"><span class="fq-tag" style="--c:${color}">${SEC_LABEL[sec === 'roam' ? (a.kind === 'biz' ? 'biz' : a.kind as FqSec) : sec].toUpperCase()}</span>${a.src ? `<span class="fq-tag" style="--c:var(--muted-hi, var(--muted))">${esc(a.src)}</span>` : ''}${svc.map(s => `<span class="fq-tag" style="--c:var(--muted-hi, var(--muted))" title="${esc(SVC_NAME[s] ?? s)}">${esc(s)}</span>`).join('')}</div>
      <h2>${esc(a.name)}</h2>
      <div class="fq-stats"><div class="stat"><b>${n(a.freqs.length)}</b><small>freqs</small></div><div class="stat"><b>${n(a.sites)}</b><small>sites</small></div><div class="stat"><b>${n(a.calls.length)}</b><small>calls</small></div><div class="stat">${kmStat}</div></div>
      <div class="fq-bar mix">${mix}</div></div>
      ${listen ? `<div class="fq-cta"><button class="fq-btn" style="--accent:${cvar(APP_COLOR[listen.app])}" data-fq="listen">${I.play(16)}LISTEN</button></div>` : ''}
      ${sites.length ? this.mapSvg(sites, d.ref, color) : ''}
      ${groups.map(g => `<div class="fq-group"><div class="fgh"><span class="fq-tag" style="--c:${MODE_COLOR[g.mode]}">${MODE_TAG[g.mode]}</span><span class="fq-tag">${esc(g.band)}</span><em>${g.rows.length}</em></div>${g.rows.map(r => this.chanRowHtml(r.hz, esc(r.calls.join(' · ')), r.target, r.input)).join('')}</div>`).join('')}
      <div style="height:12px"></div>`;
  }
  private airportDetail(ap: FqAirport): string {
    const listen = this.detailTarget();
    const byType = new Map<string, typeof ap.chans>();
    for (const c of [...ap.chans, ...ap.uhf]) { const k = c.type.split(' ')[0] || c.type; let l = byType.get(k); if (!l) { l = []; byType.set(k, l); } l.push(c); }
    const types = [...byType].sort((a, b) => airTypeRank(a[0]) - airTypeRank(b[0]) || a[1][0].hz - b[1][0].hz);
    return `<div class="fq-dhead" style="--c:var(--fam-air)">
      <div class="chips"><span class="fq-tag" style="--c:var(--fam-air)">AIR</span><span class="fq-tag" style="--c:var(--muted-hi, var(--muted))">${esc(ap.ident)}</span></div>
      <h2>${esc(ap.name)}</h2>
      <div class="fq-stats three"><div class="stat"><b>${ap.chans.length}</b><small>vhf</small></div><div class="stat"><b>${ap.uhf.length}</b><small>uhf</small></div><div class="stat"><b>${distParts(ap.km, units())[0]}</b><small>${distParts(ap.km, units())[1]}</small></div></div></div>
      ${listen ? `<div class="fq-cta"><button class="fq-btn" style="--accent:${cvar(APP_COLOR.airband)}" data-fq="listen">${I.play(16)}LISTEN</button></div>` : ''}
      ${types.map(([type, list]) => `<div class="fq-group"><div class="fgh"><span class="fq-tag" style="--c:var(--fam-air)">${esc(type)}</span><em>${list.length}</em></div>${list.map(c => this.chanRowHtml(c.hz, esc(c.desc), targetFor(c.hz), false)).join('')}</div>`).join('')}
      <div style="height:12px"></div>`;
  }

  /** The sites as dots around the reference, the nearest one lit. */
  private mapSvg(sites: { lat: number; lon: number; km: number }[], ref: { lat: number; lon: number }, color: string): string {
    const W = 366, H = 150, P = 16;
    const pts = sites.slice(0, 400);
    const cos = Math.cos(ref.lat * Math.PI / 180);
    const xs = [...pts.map(p => p.lon * cos), ref.lon * cos], ys = [...pts.map(p => p.lat), ref.lat];
    let x0 = Math.min(...xs), x1 = Math.max(...xs), y0 = Math.min(...ys), y1 = Math.max(...ys);
    const span = Math.max(x1 - x0, (y1 - y0) * (W - 2 * P) / (H - 2 * P), 0.01);
    const cx = (x0 + x1) / 2, cy = (y0 + y1) / 2; x0 = cx - span / 2; x1 = cx + span / 2;
    const k = (W - 2 * P) / span;
    const X = (lon: number) => (P + (lon * cos - x0) * k).toFixed(1), Y = (lat: number) => (H / 2 - (lat - cy) * k).toFixed(1);
    const grid = [30, 60, 90, 120].map(y => `M0 ${y}H${W}`).join('') + [61, 122, 183, 244, 305].map(x => `M${x} 0V${H}`).join('');
    const near0 = pts[0];
    return `<div class="fq-map"><svg viewBox="0 0 ${W} ${H}" width="100%" height="${H}" style="display:block;color:${color}">
      <defs><radialGradient id="fqglow"><stop offset="0" stop-color="currentColor" stop-opacity=".55"/><stop offset="1" stop-color="currentColor" stop-opacity="0"/></radialGradient></defs>
      <path d="${grid}" stroke="rgba(160,190,255,.07)"/>
      <circle cx="${X(ref.lon)}" cy="${Y(ref.lat)}" r="5" fill="none" stroke="var(--accent)" stroke-width="2"/>
      <g fill="currentColor">${pts.slice(1).map(p => `<circle cx="${X(p.lon)}" cy="${Y(p.lat)}" r="3.5"/>`).join('')}
      <circle cx="${X(near0.lon)}" cy="${Y(near0.lat)}" r="13" fill="url(#fqglow)"/><circle cx="${X(near0.lon)}" cy="${Y(near0.lat)}" r="4.5" stroke="#fff" stroke-width="1.5"/></g></svg></div>`;
  }
}
const MODE_ORDER_DRAW: AtlasMode[] = ['P25', 'DMR', 'NXDN', 'TETRA', 'analog', 'other'];
/** The nearby fold: nearest first. */
