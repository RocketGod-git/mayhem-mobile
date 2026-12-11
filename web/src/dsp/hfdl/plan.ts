/**
 * Which HFDL frequencies to watch from where you are, now, and the span that holds them.
 *
 * Each frequency is scored by how likely it is to be heard here: every station using it counts by its distance (out
 * to about 16 000 km, the far side of the world, weaker the further) and by how well the frequency suits the path at
 * this hour (HF goes up in the day and down at night, and further paths want higher frequencies). It is a rough
 * propagation rule, not a forecast: once the stations' squitters are heard, what they say is in use wins (a frequency a
 * station lists counts double, one of a heard station's frequencies it does not list drops away).
 *
 * The span then holds the best window of frequencies a sample rate gives, the smallest HackRF rate that holds nearly
 * all a wider one would, or what an RTL-SDR's 2.4 MS/s holds, with the radio's own DC kept off every channel.
 */
import { HFDL_ALL_KHZ, HFDL_STATIONS, maskKhz } from './stations.js';

export interface LatLon { lat: number; lon: number }
/** Sample rates the plan picks from: a HackRF, and an RTL-SDR (clean edge to edge at 2.4 MS/s). */
export const HFDL_HACKRF_RATES = [2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20].map(m => m * 1_000_000);
export const HFDL_RTL_RATES = [2_400_000];
/** At most this many channels are decoded at once. */
export const HFDL_MAX_CHANNELS = 32;
/** Half the span a rate gives that a channel may use (Hz). */
export const hfdlSpanHalf = (rate: number) => rate * 0.44 - 6_250;
/** A channel's signal sits from its assigned frequency to 3 kHz above it; the radio's center stays this far clear. */
export const HFDL_CHAN_HI_HZ = 3_000, HFDL_DC_GUARD_HZ = 2_000;
/** A rate is taken when it holds this share of what the widest one would. */
const RATE_SHARE = 0.85;

export function distKm(a: LatLon, b: LatLon): number {
  const r = Math.PI / 180, dLat = (b.lat - a.lat) * r, dLon = (b.lon - a.lon) * r;
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(a.lat * r) * Math.cos(b.lat * r) * Math.sin(dLon / 2) ** 2;
  return 2 * 6371 * Math.asin(Math.min(1, Math.sqrt(h)));
}
/** The middle of the great circle between two places. */
export function midpoint(a: LatLon, b: LatLon): LatLon {
  const r = Math.PI / 180, la1 = a.lat * r, la2 = b.lat * r, dl = (b.lon - a.lon) * r;
  const bx = Math.cos(la2) * Math.cos(dl), by = Math.cos(la2) * Math.sin(dl);
  const lat = Math.atan2(Math.sin(la1) + Math.sin(la2), Math.sqrt((Math.cos(la1) + bx) ** 2 + by ** 2));
  const lon = a.lon * r + Math.atan2(by, Math.cos(la1) + bx);
  return { lat: lat / r, lon: ((lon / r + 540) % 360) - 180 };
}
/** How much of the day it is at a longitude (1 at local early afternoon, 0 after midnight). */
export function dayFactor(utcMs: number, lon: number): number {
  const h = ((utcMs / 3_600_000 + lon / 15) % 24 + 24) % 24;
  return 0.5 + 0.5 * Math.cos(2 * Math.PI * (h - 13) / 24);
}
/** The frequency (MHz) a path of this length suits best at this much daylight. */
export const bestMhz = (km: number, day: number) => (4.5 + 6.5 * day) * (1 + 0.6 * Math.min(1, km / 5000));
/** How much a station this far away counts. */
export function reach(km: number): number {
  if (km <= 6000) return 1;
  if (km <= 12000) return 1 - 0.8 * (km - 6000) / 6000;
  return Math.max(0, 0.2 * (16000 - km) / 4000);
}

/** What the squitters say: per station ID, the frequencies (kHz) it lists in use. */
export type HfdlActive = Map<number, number[]>;

/**
 * Every HFDL frequency's score for here and now (kHz → score). With no location every station counts the same, as if
 * 4000 km away at the user's own time of day (the device's clock, by UTC and its time zone's longitude estimate).
 */
export function hfdlScores(home: LatLon | null, utcMs: number, active: HfdlActive | null = null, tzLon = 0): Map<number, number> {
  const out = new Map<number, number>();
  for (const s of HFDL_STATIONS) {
    const km = home ? distKm(home, s) : 4000, w = reach(km);
    if (w <= 0) continue;
    const day = dayFactor(utcMs, home ? midpoint(home, s).lon : tzLon), want = bestMhz(km, day);
    const listed = active?.get(s.id) ?? null;
    for (const khz of s.khz) {
      const x = Math.log((khz / 1000) / want);
      let v = w * Math.exp(-(x * x) / (2 * 0.4 * 0.4));
      if (listed) v *= listed.includes(khz) ? 2 : 0.1;
      out.set(khz, (out.get(khz) ?? 0) + v);
    }
  }
  return out;
}
/** The squitter mask as the frequencies it names (see stations.ts), into the active map. */
export function noteSquitter(active: HfdlActive, id: number, mask: number): void { active.set(id, maskKhz(id, mask)); }

export interface HfdlFit {
  rate: number; centerHz: number;
  /** The frequencies (kHz) decoded, best first: every known one in the span, up to HFDL_MAX_CHANNELS. */
  khz: number[];
  score: number;
}

/** Whether a span at [rate] around [centerHz] holds a channel (its whole 3 kHz), clear of the DC. */
export function inSpan(khz: number, centerHz: number, rate: number): boolean {
  const lo = khz * 1000 - centerHz, hi = lo + HFDL_CHAN_HI_HZ, half = hfdlSpanHalf(rate);
  return lo >= -half && hi <= half && !nearDc(khz, centerHz);
}

/**
 * The span for these scores: for each rate the window holding the most score, then the smallest rate holding
 * RATE_SHARE of the best. [minHz, maxHz]: what the radio tunes (channels outside are left out).
 */
export function hfdlFit(scores: Map<number, number>, rates: number[], minHz = 0, maxHz = Infinity): HfdlFit {
  const list = HFDL_ALL_KHZ.filter(k => k * 1000 >= minHz && k * 1000 + HFDL_CHAN_HI_HZ <= maxHz);
  const rs = [...rates].sort((a, b) => a - b);
  const sc = (k: number) => scores.get(k) ?? 0;
  const per: HfdlFit[] = [];
  for (const rate of rs) {
    const half = hfdlSpanHalf(rate), w = 2 * half - HFDL_CHAN_HI_HZ - 2 * HFDL_DC_GUARD_HZ - 10_000;
    if (w <= 0 || !list.length) continue;
    // the window holding the most score
    let lo = 0, sum = 0, top = { lo: 0, hi: -1, score: -1 };
    for (let hi = 0; hi < list.length; hi++) {
      sum += sc(list[hi]);
      while ((list[hi] - list[lo]) * 1000 > w) { sum -= sc(list[lo]); lo++; }
      if (sum > top.score + 1e-9) top = { lo, hi, score: sum };
    }
    const win = list.slice(top.lo, top.hi + 1);
    // the center between them, kept above 0 Hz with the whole span, then moved off every channel's DC
    const mid = Math.max(((win[0] + win[win.length - 1]) * 1000 + HFDL_CHAN_HI_HZ) / 2, half + 1_000);
    let centerHz = Math.round(mid);
    for (let d = 0; d <= 40_000; d += 500) {
      const c = [mid + d, mid - d].map(Math.round).find(c => c - half > 0 && list.every(k => !nearDc(k, c)));
      if (c !== undefined) { centerHz = c; break; }
    }
    const khz = list.filter(k => inSpan(k, centerHz, rate)).sort((a, b) => sc(b) - sc(a) || a - b).slice(0, HFDL_MAX_CHANNELS);
    per.push({ rate, centerHz, khz, score: khz.reduce((s, k) => s + sc(k), 0) });
  }
  if (!per.length) return { rate: rs[0] ?? 0, centerHz: 0, khz: [], score: 0 };
  const best = Math.max(...per.map(p => p.score));
  return per.find(p => p.score >= RATE_SHARE * best - 1e-9) ?? per[per.length - 1];
}
/** Whether the radio's center would sit on a channel (its 3 kHz and the guard either side). */
const nearDc = (khz: number, centerHz: number) => { const lo = khz * 1000 - centerHz; return lo - HFDL_DC_GUARD_HZ < 0 && lo + HFDL_CHAN_HI_HZ + HFDL_DC_GUARD_HZ > 0; };

/** The plan for here and now on a radio: scores, then the fit. */
export function hfdlPlan(home: LatLon | null, utcMs: number, rates: number[], active: HfdlActive | null = null, minHz = 0, maxHz = Infinity, tzLon = 0): HfdlFit {
  return hfdlFit(hfdlScores(home, utcMs, active, tzLon), rates, minHz, maxHz);
}

/** Whether a new plan is worth a retune: it holds clearly more (a quarter more score), or the current one holds
 *  nothing the squitters list. */
export function worthRetune(cur: HfdlFit, next: HfdlFit, scores: Map<number, number>, active: HfdlActive): boolean {
  if (next.centerHz === cur.centerHz && next.rate === cur.rate) return false;
  const listed = new Set([...active.values()].flat());
  if (listed.size && !cur.khz.some(k => listed.has(k)) && next.khz.some(k => listed.has(k))) return true;
  const now = cur.khz.reduce((s, k) => s + (scores.get(k) ?? 0), 0);
  return next.score > now * 1.25 + 0.05;
}
