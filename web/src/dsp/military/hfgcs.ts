/**
 * HFGCS voice: the US Air Force High Frequency Global Communications System, heard worldwide on upper sideband. Its
 * published voice frequencies (dial, kHz): 4724, 6739, 8992, 11175, 13200 and 15016, with 6712 listed by monitors as
 * well. 8992 and 11175 are on day and night; the lower ones carry more at night and the higher ones by day.
 *
 * The receiver is CB's (VoiceWatch): every picked frequency inside the span at once, each opening on a voice against
 * its own noise floor and closing when it goes, demodulated as USB, and every transmission kept in the time machine to
 * play back. A radio whose span cannot hold every picked frequency watches the set that fits best: the most of them,
 * and among equals the ones heard round the clock first.
 */
import type { Emit } from '../core.js';
import type { WatchPlan } from '../hamplus/engine.js';
import { chanKey } from '../hamplus/tracker.js';
import { VoiceWatch } from '../cb/engine.js';
import { airSpanHalf } from '../airband/plan.js';

/** HFGCS USB voice frequencies (Hz, the dial), lowest first. */
export const HFGCS_FREQS = [4_724_000, 6_712_000, 6_739_000, 8_992_000, 11_175_000, 13_200_000, 15_016_000];
/** Which to watch first when a span cannot hold them all: the two on day and night, then the rest by use. */
export const HFGCS_PREF = [8_992_000, 11_175_000, 6_739_000, 13_200_000, 4_724_000, 15_016_000, 6_712_000];
/** The top of HF: the HF windows of the Military app stay below this (Hz). */
export const HF_TOP_HZ = 30_000_000;
/** The voice of a USB channel sits from 300 Hz to 3 kHz above its dial: the receiver's DC keeps this far off it (Hz). */
export const HF_DC_HZ = 8_000;

/** 8992 kHz. */
export const khz = (hz: number) => `${(hz / 1e3).toFixed(hz % 1_000 ? 1 : 0)}`;

export interface HfFit { rate: number; centerHz: number; covered: number[]; missing: number[] }
/**
 * The span for the picked frequencies: the smallest rate whose span holds them all, else the largest placed on the
 * set that fits best (the most, then the most preferred). [rate] fixed: that rate only. The center sits between them,
 * off every channel's voice.
 */
export function hfgcsFit(picked: number[], rates: number[]): HfFit {
  const list = [...new Set(picked)].sort((a, b) => a - b), rs = [...rates].sort((a, b) => a - b);
  if (!list.length || !rs.length) return { rate: rs[rs.length - 1] ?? 0, centerHz: 0, covered: [], missing: list };
  const rank = (hz: number) => { const i = HFGCS_PREF.indexOf(hz); return i < 0 ? 99 : i; };
  // a channel needs its voice (up to 3 kHz above the dial) inside the span, and room for the center to move
  const pad = 4_000 + 20_000;
  let best: { rate: number; set: number[] } | null = null;
  for (const rate of rs) {
    const w = 2 * (airSpanHalf(rate) - pad);
    if (w < 0) continue;
    let top: number[] = [];
    for (let i = 0; i < list.length; i++) {
      const set = list.filter(h => h >= list[i] && h - list[i] <= w);
      const better = set.length > top.length || (set.length === top.length && Math.min(...set.map(rank)) < Math.min(...top.map(rank)));
      if (better) top = set;
    }
    if (!best || top.length > best.set.length) best = { rate, set: top };
    if (top.length === list.length) break;
  }
  if (!best) return { rate: rs[rs.length - 1], centerHz: list[0], covered: [], missing: list };
  const covered = best.set, mid = (covered[0] + covered[covered.length - 1] + 3_000) / 2, half = airSpanHalf(best.rate) - 4_000;
  let centerHz = Math.round(mid);
  for (const d of [0, 10_000, -10_000, 20_000, -20_000]) {
    const c = Math.round(mid + d);
    if (covered.every(h => Math.abs(h + 1_650 - c) >= HF_DC_HZ && h - c >= -half && h + 3_000 - c <= half)) { centerHz = c; break; }
  }
  return { rate: best.rate, centerHz, covered, missing: list.filter(h => !covered.includes(h)) };
}
/** The picked frequencies a span holds (their voice inside it, off its DC). */
export const hfInSpan = (list: number[], centerHz: number, rate: number) => {
  const half = airSpanHalf(rate) - 4_000;
  return list.filter(h => h - centerHz >= -half && h + 3_000 - centerHz <= half && Math.abs(h + 1_650 - centerHz) >= HF_DC_HZ);
};

/** HFGCS voice: the watcher on the picked frequencies in the span, USB, each transmission kept. */
export class HfgcsEngine extends VoiceWatch {
  constructor(emit: Emit, sink: (chunk: Float32Array) => void, clock: () => number = () => Date.now(), perf: () => number = () => performance.now()) {
    const plan: WatchPlan = {
      name: 'HFGCS', type: 'hfgcs', raster: 1_000, inPlan: () => true,
      nfft: rate => 1 << Math.max(12, Math.min(14, Math.ceil(Math.log2(rate / 250)))), spanHalf: airSpanHalf,
      peakSteps: 0, clearSteps: 1, snap: false,
    };
    super(plan, { list: [], halfHz: 4_000, splatterHz: 3_000, tracker: { info: hz => ({ label: `HFGCS ${khz(hz)}`, use: '', offsets: [] }), heatRow: hz => chanKey(hz) } }, emit, sink, clock, perf);
    this.fixedMode = 'USB';
    this.params.mode = 'mix';
    this.centerHz = 9_870_000;
  }
  /** The frequencies to watch (those outside the span are listed, not heard). */
  setChannels(hzs: number[]): void {
    this.setList([...new Set(hzs.map(Math.round))].sort((a, b) => a - b));
    if (this.rate) this.layout();
  }
  /** A short list measures its noise on idle points of the span too (every 25 kHz, clear of the channels and the DC). */
  protected override layout(): void {
    super.layout();
    const half = this.plan.spanHalf(this.rate) - 25_000, step = 25_000, refs: number[] = [];
    for (let hz = Math.ceil((this.centerHz - half) / step) * step; hz <= this.centerHz + half; hz += step)
      if (!this.list.some(c => Math.abs(c - hz) < 15_000) && Math.abs(hz - this.centerHz) > 15_000) refs.push(hz);
    const keep = Math.max(1, Math.ceil(refs.length / 240));
    this.noiseRefs = refs.filter((_, i) => i % keep === 0);
  }
  /** The span came back (or moved): what was open closes, the measurements start over. */
  restart(): void { this.closeAll(); if (this.rate) this.layout(); }
  /** `HFGCS 8992` */
  label(hz: number): string { return `HFGCS ${khz(hz)}`; }
  override snapshot(now = this.nowMs()) {
    const s = super.snapshot(now);
    return { ...s, chans: s.chans.map(c => ({ ...c, label: this.label(c.hz), name: 'HFGCS' })) };
  }
}
export type HfgcsSnap = ReturnType<HfgcsEngine['snapshot']>;
