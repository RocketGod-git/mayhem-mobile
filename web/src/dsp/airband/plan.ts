/**
 * Airband's channels and span: the VHF aviation voice band (118.000 to 136.975 MHz) on its 25 kHz grid, with the 8.33 kHz
 * channels between where the region uses them (Europe), and the span a radio's sample rate gives. An airport's voice
 * channels are fitted into the smallest span that holds them all (or as many as one span can), with the receiver's
 * own DC kept off every channel.
 */
import { chanKey } from '../hamplus/tracker.js';
import type { TrackerPlan } from '../hamplus/tracker.js';

export const AIR_LO = 118_000_000, AIR_HI = 136_975_000;
export const AIR_STEP = 25_000;
/** The 8.33 kHz grid: three channels in every 25 kHz. */
export const AIR_STEP_833 = 25_000 / 3;
/** Half the span heard at a sample rate (Hz): the same share of the rate every channel watcher uses. */
export const airSpanHalf = (rate: number) => rate * 0.44 - 6_250;
/** A channel this near the receiver's center would sit on its DC: the center moves off it (Hz). */
export const AIR_DC_HZ = 8_000;
/** The default center for SCAN BAND on a narrow radio: 119.46 to 121.56 MHz at 2.4 MS/s, tower channels and 121.5. */
export const AIR_SCAN_NARROW = 120_512_500;
/** HackRF sample rates Airband picks from (Hz), smallest first; an RTL-SDR runs at 2.4 MS/s. */
export const HACKRF_AIR_RATES = [2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20].map(m => m * 1_000_000);
export const RTL_AIR_RATES = [2_400_000];

/** Whether the region uses the 8.33 kHz channels: Europe, by the device's time zone (the band plans go by it too). */
export const uses833 = (tz: string) => /^Europe\//.test(tz);

/** Every channel of the band: the 25 kHz grid, and with [eu] the two 8.33 kHz channels inside each 25 kHz step. */
export function airScanList(eu: boolean): number[] {
  const out: number[] = [];
  for (let hz = AIR_LO; hz <= AIR_HI; hz += AIR_STEP) {
    out.push(hz);
    if (eu && hz < AIR_HI) out.push(Math.round(hz + AIR_STEP_833), Math.round(hz + 2 * AIR_STEP_833));
  }
  return out;
}
/** Whether a channel is off the 25 kHz grid (an 8.33 kHz one). */
export const is833 = (hz: number) => Math.round(hz) % AIR_STEP !== 0;

export interface AirFit { rate: number; centerHz: number; covered: number[]; missing: number[] }

/**
 * The span for a set of channels: the smallest rate whose span holds them all; when none does, the largest, placed to
 * hold the most. The center sits between them, moved off any channel's DC by a half or a quarter step.
 */
export function airFit(chans: number[], rates: number[]): AirFit {
  const list = [...new Set(chans.map(Math.round))].sort((a, b) => a - b);
  const rs = [...rates].sort((a, b) => a - b);
  if (!list.length || !rs.length) return { rate: rs[0] ?? 0, centerHz: AIR_SCAN_NARROW, covered: [], missing: list };
  // a channel needs its own half-channel either side inside the span, and the center may move up to 18.75 kHz
  const pad = 12_500 + 18_750;
  let best: { rate: number; lo: number; hi: number; n: number } | null = null;
  for (const rate of rs) {
    const w = 2 * (airSpanHalf(rate) - pad);
    if (w < 0) continue;
    // the window holding the most channels
    let lo = 0, top = { lo: 0, hi: 0, n: 0 };
    for (let hi = 0; hi < list.length; hi++) { while (list[hi] - list[lo] > w) lo++; if (hi - lo + 1 > top.n) top = { lo, hi, n: hi - lo + 1 }; }
    if (!best || top.n > best.n) best = { rate, ...top };
    if (top.n === list.length) break;
  }
  if (!best) return { rate: rs[rs.length - 1], centerHz: list[0], covered: [], missing: list };
  const covered = list.slice(best.lo, best.hi + 1), mid = (covered[0] + covered[covered.length - 1]) / 2, half = airSpanHalf(best.rate) - 12_500;
  let centerHz = Math.round(mid);
  for (const d of [0, 12_500, -12_500, 6_250, -6_250, 18_750, -18_750, 4_166, -4_166]) {
    const c = Math.round(mid + d);
    if (covered.every(h => Math.abs(h - c) >= AIR_DC_HZ && Math.abs(h - c) <= half)) { centerHz = c; break; }
  }
  return { rate: best.rate, centerHz, covered, missing: list.filter(h => !covered.includes(h)) };
}

/** Whether a radio's widest span covers most (three quarters) of the band: it opens on SCAN BAND, not one airport. */
export const airWide = (rates: number[]) => rates.length > 0 && 2 * airSpanHalf(Math.max(...rates)) >= 0.75 * (AIR_HI - AIR_LO + AIR_STEP);

/** An airport channel type as a row names it: A/D (approach and departure) is APP/DEP, else its first word. */
export const airTypeName = (type: string) => type === 'A/D' ? 'APP/DEP' : type.split(' ')[0];

/**
 * SCAN BAND's labels: each frequency named for the nearest airport that uses it (`KBUR TWR`), from the airports
 * within reach nearest first. A frequency no airport uses has no label (the row shows the frequency alone).
 */
export function airScanLabels(aps: { ident: string; chans: { hz: number; type: string }[] }[]): Map<number, string> {
  const out = new Map<number, string>();
  for (const a of aps) for (const c of a.chans) { const hz = Math.round(c.hz); if (!out.has(hz)) out.set(hz, `${a.ident} ${airTypeName(c.type)}`); }
  return out;
}

/** The channels of [list] a span at [rate] around [centerHz] hears. */
export const airInSpan = (list: number[], centerHz: number, rate: number) => list.filter(h => Math.abs(h - centerHz) <= airSpanHalf(rate) - 4_000);

/** 133.900 or 118.008 (an 8.33 kHz channel shows its published name: 118.010). */
export function airMhz(hz: number): string {
  const h = Math.round(hz), off = ((h % AIR_STEP) + AIR_STEP) % AIR_STEP;
  if (Math.abs(off - AIR_STEP_833) < 2) return ((h - off + 10_000) / 1e6).toFixed(3);
  if (Math.abs(off - 2 * AIR_STEP_833) < 2) return ((h - off + 15_000) / 1e6).toFixed(3);
  return (h / 1e6).toFixed(3);
}

/** The tracker on Airband: no repeaters, a channel's label is what the airport calls it, and a row a channel. */
export function airTrackerPlan(label: (hz: number) => string): TrackerPlan {
  return { info: hz => ({ label: label(hz), use: '', offsets: [] }), heatRow: hz => chanKey(hz) };
}
