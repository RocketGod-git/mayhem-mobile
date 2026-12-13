/**
 * The Analyzer's demodulator: one captured burst in, bits out, the way a person does it in Universal Radio Hacker.
 *
 * A burst arrives as the same two streams every Devices decoder reads (the envelope and the FM discriminator at the
 * channel rate, see `r433/baseband.ts`). From those this works out, in order:
 *
 *  1. where the burst is: the samples the carrier stands clear of the noise heard before it began;
 *  2. how it is modulated: on-off (OOK), two amplitude levels (ASK) or two frequencies (FSK);
 *  3. where to slice it: the middle between its two levels, as a fraction of the range between them;
 *  4. the length of one symbol: the shortest element, refined over every run that is a whole number of them;
 *  5. the line coding: NRZ (a level per bit), Manchester (a transition per bit), PWM (the width of each mark) or
 *     PPM (the width of each gap);
 *  6. the bits of each frame, frames being split wherever the line rests far longer than any symbol.
 *
 * Every step can be overridden, and the later ones are worked out again from the override. Nothing here keeps
 * state, so the same burst always reads the same way. Twin of core/analyzer/Demod.kt and Demod.swift.
 */

import { costas, differential, pskDetect } from './psk.js';
import { dewhiten, whitenStart, type Whitening } from './whiten.js';

/**
 * OOK, ASK and FSK are worked out as before; 4FSK (four tones, two bits a symbol) only where an FSK burst's tones
 * fall in four even clusters; BPSK only where nothing else is keyed and the burst's square shows a carrier line
 * (see psk.ts); DBPSK is never worked out (it looks just like BPSK) but can be picked.
 */
export type Mod = 'OOK' | 'ASK' | 'FSK' | '4FSK' | 'BPSK' | 'DBPSK';
/**
 * NRZ, Manchester, PWM and PPM are worked out as before. Differential Manchester, Miller and the two biphase codes
 * are picked by hand: on the air they make the same one- and two-half-bit runs as Manchester, so the waveform
 * alone cannot tell them apart.
 */
export type Coding = 'NRZ' | 'Manchester' | 'PWM' | 'PPM' | 'DiffManchester' | 'Miller' | 'BiphaseMark' | 'BiphaseSpace';
export const MODS: Mod[] = ['OOK', 'ASK', 'FSK', '4FSK', 'BPSK', 'DBPSK'];
export const CODINGS: Coding[] = ['NRZ', 'Manchester', 'PWM', 'PPM', 'DiffManchester', 'Miller', 'BiphaseMark', 'BiphaseSpace'];
/** Codings read from half-bit symbols in pairs. */
export const HALF_BIT_CODINGS: Coding[] = ['Manchester', 'DiffManchester', 'Miller', 'BiphaseMark', 'BiphaseSpace'];
/** Whether a modulation is read from the discriminator. */
export const isFm = (m: Mod): boolean => m === 'FSK' || m === '4FSK';

/** One run of the sliced line: high or low, for `n` samples. */
export interface Run { hi: boolean; n: number }

/** One frame: where it lies in the burst (samples) and its bits as a string of 0 and 1. */
export interface Frame {
  start: number; end: number; bits: string;
  /** Where each bit lies in the burst: samples [spans[2i], spans[2i+1]) carry bit i. For the trace and its link to the text. */
  spans: Int32Array;
}

/** What the person has set by hand. Anything left out is worked out. */
export interface Overrides {
  mod?: Mod;
  /** The symbol length, in microseconds (for Manchester, the half bit). */
  symUs?: number;
  /** Where to slice, as a fraction of the way from the low level to the high one. */
  thr?: number;
  coding?: Coding;
  /** Read every bit the other way up. */
  invert?: boolean;
  /** Only this part of the burst, in samples. */
  from?: number;
  to?: number;
  /** Dewhiten each frame from bit `whitenFrom` (or, unset, from after its training run and a 16-bit sync word). */
  whiten?: Whitening;
  whitenFrom?: number;
  /**
   * The noise level in envelope units, when the caller measured it: a live stream (Live Eye) has no quiet look-back
   * before the signal to take it from.
   */
  noise?: number;
  /**
   * The least shift between two tones that reads as FSK, discriminator units (default `MIN_FSK_SPREAD`). A caller
   * that has already narrowed the channel to the signal (Live Eye) has a quieter discriminator and can go lower.
   */
  fskMin?: number;
}

export interface Analysis {
  mod: Mod; modAuto: Mod;
  /** The symbol length in microseconds, and what was measured. */
  symUs: number; symAuto: number;
  thr: number; thrAuto: number;
  coding: Coding; codingAuto: Coding;
  invert: boolean;
  /** The two levels sliced between, in the units of the stream sliced (envelope or discriminator). */
  lo: number; hi: number;
  /** The level the line is cut at, in the same units. */
  cut: number;
  /** The part of the burst read, in samples. */
  from: number; to: number;
  /** The sliced line from `from`, run by run. */
  runs: Run[];
  frames: Frame[];
  /** Bits a second, after the coding. */
  baud: number;
  /** The frequency shift between the two tones in hertz (FSK), or 0. */
  shiftHz: number;
  /** A short account of why it was read this way, for the panel. */
  why: string;
  /** FSK whose tone changes are Gaussian-shaped (GFSK): the shift takes a good part of a symbol. A label only. */
  gauss: boolean;
  /** 4FSK: the four tones, discriminator units, low to high. */
  levels4?: number[];
  /**
   * Whether the discriminator showed two tones the way AUTO needs to call it FSK (far enough apart, each well clear of
   * the other's spread, each held a tenth of the time or more), whatever was picked.
   */
  fskLike?: boolean;
  /** BPSK / DBPSK: the line sliced (the Costas loop's I arm), and the carrier offset it locked from (Hz). */
  line?: Int16Array;
  carrierHz?: number;
}

/** Discriminator units are radians times this (see Baseband). */
export const FM_SCALE = 10430.378;
/** Above the noise by this much is a carrier (10 dB), and it lets go below 7 dB, as the key slicer does. */
const ON_K = 3.2, OFF_K = 2.2;
/** Less shift than this between the tones (about 4.6 kHz at 250 kHz) is not FSK. */
const MIN_FSK_SPREAD = 1200;
/** A rest this many symbols long ends a frame. */
const GAP_SYMBOLS = 20;
/** Samples either side a carrier must hold for the discriminator there to count (32 µs at 250 kHz): clear of the keying spikes. */
const INNER = 8;
/** Frames shorter than this are fragments, not frames. */
const MIN_FRAME_BITS = 8;
/**
 * How far a run may be from a whole number k of symbols and still fit: 0.25 + 0.03 k of a symbol, never more than
 * this. Uncapped it passed half a symbol from k = 9 on, so every long run fit any tiny symbol.
 */
export const FIT_TOL_MAX = 0.45;
/** The fit tolerance for a run of about k symbols (see FIT_TOL_MAX). */
export const fitTol = (k: number): number => Math.min(0.25 + 0.03 * k, FIT_TOL_MAX);
/** The tolerance before fix round 2, uncapped: kept for `regularity` only (see symbolOf). */
const legacyTol = (k: number): number => 0.25 + 0.03 * k;

/** The level of the noise in the look-back before the burst: the median of its first 6 ms, past the filter's start. */
export function noiseOf(env: Int16Array, n: number, rate: number): number {
  const a = Math.min(20, n), b = Math.min(n, a + Math.max(16, Math.round(rate * 0.006)));
  if (b <= a) return 1;
  const v = Array.from(env.subarray(a, b)).sort((x, y) => x - y);
  return Math.max(1, v[v.length >> 1]);
}

/**
 * Where the carrier is up, sample by sample, with the key slicer's hysteresis: 10 dB over the noise to rise and
 * 7 dB to fall. Never less than 22 dB under the burst's own peak, so a strong neighbor leaking into the channel
 * through the decimator's skirts does not read as this burst carrying on.
 */
export function carrierOf(env: Int16Array, n: number, noise: number): Uint8Array {
  let peak = 0;
  for (let i = 0; i < n; i++) if (env[i] > peak) peak = env[i];
  const rise = Math.max(noise * ON_K, peak * 0.08), fall = Math.max(noise * OFF_K, peak * 0.055);
  const on = new Uint8Array(n);
  let up = false;
  for (let i = 0; i < n; i++) {
    const e = env[i];
    if (!up && e > rise) up = true; else if (up && e < fall) up = false;
    on[i] = up ? 1 : 0;
  }
  return on;
}

/**
 * The level of an on-off burst's marks: the mean of the carrier's samples in the upper half between the noise and
 * that mean, refined twice, so the edges' rise and fall do not pull it down.
 */
export function markLevel(envOn: ArrayLike<number>, noise: number): number {
  if (!envOn.length) return noise * ON_K;
  let hi = 0;
  for (let i = 0; i < envOn.length; i++) hi += envOn[i];
  hi /= envOn.length;
  for (let it = 0; it < 2; it++) {
    const t = (noise + hi) / 2;
    let s = 0, c = 0;
    for (let i = 0; i < envOn.length; i++) if (envOn[i] >= t) { s += envOn[i]; c++; }
    if (c) hi = s / c;
  }
  return hi;
}

/** Two-means on a set of values: the two centers, the share in the upper one, and the spread within them. */
export function twoMeans(v: ArrayLike<number>, count = v.length): { a: number; b: number; share: number; sd: number } {
  if (!count) return { a: 0, b: 0, share: 0, sd: 0 };
  // started from the 5th and 95th percentiles: from the extremes, one stray spike can claim a center to itself
  const sorted = Float64Array.from({ length: count }, (_, i) => v[i]).sort();
  let a = sorted[Math.floor(count * 0.05)], b = sorted[Math.min(count - 1, Math.floor(count * 0.95))];
  for (let it = 0; it < 12; it++) {
    const t = (a + b) / 2;
    let sa = 0, na = 0, sb = 0, nb = 0;
    for (let i = 0; i < count; i++) { const x = v[i]; if (x > t) { sb += x; nb++; } else { sa += x; na++; } }
    const a2 = na ? sa / na : a, b2 = nb ? sb / nb : b;
    if (a2 === a && b2 === b) break;
    a = a2; b = b2;
  }
  const t = (a + b) / 2;
  let ss = 0, nb = 0;
  for (let i = 0; i < count; i++) { const x = v[i]; const c = x > t ? b : a; if (x > t) nb++; ss += (x - c) * (x - c); }
  return { a, b, share: nb / count, sd: Math.sqrt(ss / count) };
}

/** Less than this share of a burst over the carrier threshold, with its gaps held up, is a steady carrier (see below). */
export const STEADY_ON_SHARE = 0.5;
/** Gaps whose median stands this far over the look-back's noise (amplitude, 3.5 dB) never fell back to it. */
export const STEADY_GAP_OVER = 1.5;

/**
 * A steady, unkeyed carrier a little over the noise (7 dB, under the 10 dB carrier threshold): its envelope only
 * flickers over the threshold, so sliced as on-off keying its noise reads as a fast NRZ code. Told by all three of:
 * less than half of [from, to) over the threshold; the rest (the "gaps") never falling back to the noise, their
 * median 1.5 times the look-back's or more (an on-off burst's gaps are the noise); and one level, not two (the
 * envelope's two-means centers less than 3 spreads apart, the test ASK uses for two levels).
 */
export function steadyCarrier(env: ArrayLike<number>, on: Uint8Array, from: number, to: number, noise: number): boolean {
  const span = to - from;
  if (span < 8) return false;
  const all: number[] = [], gaps: number[] = [];
  for (let i = from; i < to; i++) { all.push(env[i]); if (!on[i]) gaps.push(env[i]); }
  if ((span - gaps.length) / span >= STEADY_ON_SHARE || !gaps.length) return false;
  gaps.sort((a, b) => a - b);
  if (gaps[gaps.length >> 1] < STEADY_GAP_OVER * noise) return false;
  const t = twoMeans(all);
  return t.b - t.a < 3 * t.sd;
}

/** Runs of one level shorter than `min` samples are glitches: they are folded into the runs around them. */
export function deglitch(runs: Run[], min: number): Run[] {
  const out: Run[] = [];
  for (const r of runs) {
    if (r.n < min && out.length) { out[out.length - 1].n += r.n; continue; }
    if (out.length && out[out.length - 1].hi === r.hi) out[out.length - 1].n += r.n;
    else out.push({ hi: r.hi, n: r.n });
  }
  return out;
}

/** The line cut at `cut` with a little hysteresis, as runs. Where the carrier is down (FSK), the line is low. */
export function sliceRuns(sig: ArrayLike<number>, from: number, to: number, cut: number, hyst: number, gate: Uint8Array | null): Run[] {
  const runs: Run[] = [];
  let lvl = false, n = 0;
  for (let i = from; i < to; i++) {
    const x = sig[i];
    let l: boolean = lvl;
    if (gate && !gate[i]) l = false;
    else if (x > cut + hyst) l = true;
    else if (x < cut - hyst) l = false;
    if (l === lvl) n++;
    else { if (n) runs.push({ hi: lvl, n }); lvl = l; n = 1; }
  }
  if (n) runs.push({ hi: lvl, n });
  return runs;
}

/**
 * The symbol length in samples: the mean of the shortest runs, then refined over every run that is a whole number
 * of symbols (up to 16), so a hundred runs vote rather than the one shortest. `legacy` measures as before fix round 2
 * (rests skipped inside a stretch, the fit tolerance uncapped): `regularity` uses it, so which modulation a burst
 * reads as is unchanged.
 */
export function symbolOf(runs: Run[], legacy = false): number {
  const tol = legacy ? legacyTol : fitTol;
  const inner = runs.slice(1, -1).map(r => r.n).filter(n => n > 0);
  if (!inner.length) return runs.length ? runs[0].n : 1;
  const s = inner.slice().sort((x, y) => x - y);
  // the lengths that recur: runs within 20% of each other, each group at least 5% of all of them; the symbol is one
  // of these or a half or third of one
  const cands: number[] = [], centers: number[] = [];
  for (let i = 0; i < s.length;) {
    let j = i, sum = 0;
    while (j < s.length && s[j] <= s[i] * 1.2) { sum += s[j]; j++; }
    if (j - i >= Math.max(2, s.length * 0.05)) { const c = sum / (j - i); centers.push(c); cands.push(c, c / 2, c / 3); }
    i = j;
  }
  // a transmitter that holds its marks a little long and its gaps a little short splits one length into two
  // (100 and 140 µs for a 120 µs symbol): the middle of each neighboring pair is a candidate too
  for (let i = 0; i + 1 < centers.length; i++) if (centers[i + 1] < centers[i] * 1.6) { const c = (centers[i] + centers[i + 1]) / 2; cands.push(c, c / 2); }
  if (!cands.length) cands.push(s[s.length >> 1]);
  // The longest symbol that the frame is a whole number of (any shorter one would fit it too). Measured as the
  // longest unbroken stretch of runs that fit, so noise before the preamble, which fits nothing for long, has no say.
  const fits = cands.map(c => (c >= 1 ? stretchOf(inner, c, legacy) : 0));
  const most = Math.max(...fits);
  let u = 0;
  for (let i = 0; i < cands.length; i++) if (fits[i] >= most * 0.8 && cands[i] > u) u = cands[i];
  return refineSymbol(inner, u, tol);
}

/** A symbol `u` refined three times over every run that is a whole number (1..16) of it, within `tol`. */
function refineSymbol(inner: number[], u: number, tol: (k: number) => number = fitTol): number {
  for (let it = 0; it < 3; it++) {
    let sr = 0, sk = 0;
    for (const n of inner) { const x = n / u, k = Math.round(x); if (k >= 1 && k <= 16 && Math.abs(x - k) < tol(k)) { sr += n; sk += k; } }
    if (sk) u = sr / sk;
  }
  return u;
}

/**
 * How regular a sliced line is: the share of its runs (rests and the two ends left out) that are close to a whole
 * number of its own symbol, divided by how many symbols those runs average. A shorter symbol always "fits" more runs
 * (a third of any symbol fits whatever the symbol fits), so on its own the share would reward slicing noise finely;
 * dividing by the run length in symbols makes a code that runs one or two symbols at a time beat that. Nothing for
 * fewer than 8 runs.
 */
export function regularity(runs: Run[], usPer: number): number {
  const inner = runs.slice(1, -1).map(r => r.n);
  if (inner.length < 8) return 0;
  // measured as before fix round 2, so the modulation picked does not change (see symbolOf)
  const u = symbolOf(runs, true);
  let ok = 0, all = 0, ks = 0;
  for (const n of inner) { const x = n / u, k = Math.round(x); if (k > GAP_SYMBOLS) continue; all++; if (k >= 1 && Math.abs(x - k) < legacyTol(k)) { ok++; ks += k; } }
  void usPer;
  return all && ok ? (ok / all) / (ks / ok) : 0;
}

/**
 * The longest unbroken stretch of runs that are close to a whole number (1..16) of symbols `u`. A rest (a run of
 * more than 16 symbols) ends the stretch: skipped, it let a short symbol chain the frames on either side of it
 * while one odd run (a frame's long lead mark) broke the true symbol's stretch inside one frame.
 */
function stretchOf(runs: number[], u: number, legacy = false): number {
  let best = 0, cur = 0;
  const tol = legacy ? legacyTol : fitTol;
  for (const n of runs) {
    const x = n / u, k = Math.round(x);
    if (k > 16) { if (!legacy) cur = 0; continue; }
    if (k >= 1 && Math.abs(x - k) < tol(k)) { cur++; if (cur > best) best = cur; } else cur = 0;
  }
  return best;
}

/** Split the runs into frames wherever the line rests `gap` samples or more. Each frame starts on a high run. */
export function framesOf(runs: Run[], gap: number): { start: number; runs: Run[] }[] {
  const out: { start: number; runs: Run[] }[] = [];
  let cur: Run[] = [], at = 0, start = 0;
  for (const r of runs) {
    if (r.n >= gap) { if (cur.length) out.push({ start, runs: cur }); cur = []; at += r.n; continue; }
    if (!cur.length) { if (!r.hi) { at += r.n; continue; } start = at; }
    cur.push(r); at += r.n;
  }
  if (cur.length) out.push({ start, runs: cur });
  // a frame ends on its last mark: a short low after it is the carrier dying away, not a symbol
  for (const f of out) while (f.runs.length && !f.runs[f.runs.length - 1].hi) f.runs.pop();
  return out;
}

/** A frame whose runs are this share or more whole numbers of the symbol reads in whole symbols (see fitFrames). */
export const FIT_FRAME = 0.8;

/**
 * The frames that read in whole symbols `u`: FIT_FRAME of their runs (rests of more than 16 symbols aside) within
 * fitTol of a whole number. A fragment of fewer than 8 runs is too short to judge and stays. All of them when none
 * fits.
 */
export function fitFrames<F extends { runs: Run[] }>(frames: F[], u: number): F[] {
  const fit = frames.filter(f => {
    if (f.runs.length < MIN_FRAME_BITS) return true;
    let ok = 0, all = 0;
    for (const r of f.runs) { const x = r.n / u, k = Math.round(x); if (k > 16) continue; all++; if (k >= 1 && Math.abs(x - k) < fitTol(k)) ok++; }
    return all > 0 && ok >= FIT_FRAME * all;
  });
  return fit.length ? fit : frames;
}

/** A pulse code's repeats part on a rest this many times its long gap or more. */
export const REST_GAPS = 2;

/**
 * A pulse code's long gap: the longest length that recurs among its gaps (gaps within 20% of each other, a group
 * holding at least 10% of them). The few rests between repeats recur too seldom to count. 0 when none does.
 */
export function longGap(spaces: number[]): number {
  if (spaces.length < 4) return 0;
  const s = spaces.slice().sort((x, y) => x - y);
  let best = 0;
  for (let i = 0; i < s.length;) {
    let j = i, sum = 0;
    while (j < s.length && s[j] <= s[i] * 1.2) { sum += s[j]; j++; }
    if (j - i >= s.length * 0.1) best = sum / (j - i);
    i = j;
  }
  return best;
}

/** How each mark and the gap after it measure, for telling the pulse codings apart. */
function pairStats(frames: { runs: Run[] }[]): { marks: number[]; spaces: number[]; periods: number[] } {
  const marks: number[] = [], spaces: number[] = [], periods: number[] = [];
  for (const f of frames) {
    const r = f.runs;
    for (let i = 0; i < r.length; i++) {
      if (!r[i].hi) continue;
      marks.push(r[i].n);
      if (i + 1 < r.length) { spaces.push(r[i + 1].n); periods.push(r[i].n + r[i + 1].n); }
    }
  }
  return { marks, spaces, periods };
}

const cv = (v: number[]) => { if (v.length < 2) return 1; const m = v.reduce((a, b) => a + b, 0) / v.length; let s = 0; for (const x of v) s += (x - m) * (x - m); return Math.sqrt(s / v.length) / m; };
/**
 * Whether most of a set of periods are one length: 85% of them within 15% of the median. Robust to the few long gaps
 * (a frame's sync) that a plain spread measure would let swamp a steady pulse-width code.
 */
const steady = (v: number[]) => {
  if (v.length < 4) return false;
  const m = [...v].sort((a, b) => a - b)[v.length >> 1];
  return v.filter(x => Math.abs(x - m) <= 0.15 * m).length >= 0.85 * v.length;
};
/** Two widths, each at least 15% of the whole, the longer at least 1.5 times the shorter. */
const twoWidths = (v: number[]) => { if (v.length < 4) return false; const t = twoMeans(v); return t.b >= t.a * 1.5 && t.share >= 0.15 && t.share <= 0.85; };

/** Which line coding fits the runs, measured against symbol `u` (samples). */
export function codingOf(frames: { runs: Run[] }[], u: number): Coding {
  const { marks, spaces, periods } = pairStats(frames);
  if (twoWidths(marks) && steady(periods)) return 'PWM';
  let one = 0, two = 0, all = 0;
  for (const f of frames) for (const r of f.runs) { const k = Math.round(r.n / u); all++; if (k <= 1) one++; else if (k === 2) two++; }
  // (a frame that is mostly preamble is nearly all double runs: a couple of single ones are enough)
  if (all >= 8 && (one + two) / all >= 0.95 && two / all >= 0.08 && one >= 2) return 'Manchester';
  if (marks.length >= 4 && cv(marks) < 0.2 && twoWidths(spaces)) return 'PPM';
  return 'NRZ';
}

/** The bits of one frame. */
export function decodeFrame(runs: Run[], coding: Coding, u: number, marks: { a: number; b: number }, spaces: { a: number; b: number }): string {
  return decodeSpans(runs, 0, coding, u, marks, spaces).bits;
}

/**
 * The bits of one frame and where each one lies: the frame's first run starts at sample `at`. NRZ splits each run
 * into its whole symbols; a Manchester bit is its two halves; a pulse-width or pulse-position bit runs from its
 * mark to the start of the next.
 */
export function decodeSpans(runs: Run[], at: number, coding: Coding, u: number, marks: { a: number; b: number }, spaces: { a: number; b: number }): { bits: string; spans: number[] } {
  let bits = '';
  const spans: number[] = [];
  if (coding === 'NRZ' || HALF_BIT_CODINGS.includes(coding)) {
    let half = '';
    const hs: number[] = [];
    let pos = at;
    for (const r of runs) {
      const k = Math.max(1, Math.round(r.n / u));
      for (let j = 0; j < k; j++) { half += r.hi ? '1' : '0'; hs.push(Math.round(pos + j * r.n / k), Math.round(pos + (j + 1) * r.n / k)); }
      pos += r.n;
    }
    if (coding === 'NRZ') return { bits: half, spans: hs };
    if (coding !== 'Manchester') return pairDecode(half, hs, coding);
    // Pairs of half bits: high then low is 1, low then high is 0. Which half bit a pair starts on (the phase) is the
    // one that makes more of the frame's pairs valid: a run of equal bits reads validly on both phases, and read on
    // the wrong one it comes out inverted, so picking it from the start (as a greedy reader does) can get a whole
    // copy wrong. A pair that is neither is skipped; the phase only moves when the other phase reads cleanly for
    // the next four pairs and this one does not, a real half-bit slip.
    const ok = (i: number) => i + 1 < half.length && half[i] !== half[i + 1];
    let v0 = 0, v1 = 0;
    for (let i = 0; i + 1 < half.length; i += 2) { if (ok(i)) v0++; if (ok(i + 1)) v1++; }
    const clean = (i: number) => { let n = 0; for (let k = 0; k < 4; k++) if (ok(i + 2 * k)) n++; return n; };
    for (let i = v1 > v0 ? 1 : 0; i + 1 < half.length;) {
      if (ok(i)) { bits += half[i] === '1' ? '1' : '0'; spans.push(hs[2 * i], hs[2 * i + 3]); i += 2; continue; }
      if (clean(i + 1) === 4 && clean(i) < 3) i += 1; else i += 2;
    }
    return { bits, spans };
  }
  const starts: number[] = [];
  let pos = at;
  for (const r of runs) { starts.push(pos); pos += r.n; }
  if (coding === 'PWM') {
    const mid = (marks.a + marks.b) / 2;
    for (let i = 0; i < runs.length; i++) {
      if (!runs[i].hi) continue;
      bits += runs[i].n > mid ? '1' : '0';
      spans.push(starts[i], i + 1 < runs.length ? starts[i + 1] + runs[i + 1].n : starts[i] + runs[i].n);
    }
    return { bits, spans };
  }
  // PPM: the gap after each mark, the last mark ending the frame
  const mid = (spaces.a + spaces.b) / 2;
  for (let i = 0; i + 1 < runs.length; i++) {
    if (!runs[i].hi) continue;
    bits += runs[i + 1].n > mid ? '1' : '0';
    spans.push(starts[i], starts[i + 1] + runs[i + 1].n);
  }
  return { bits, spans };
}

/**
 * The codings read from half bits in pairs, other than Manchester (which keeps its own reader, above). The phase
 * (which half bit a pair starts on) is the one that breaks the code's rule least often:
 *  - differential Manchester: every bit changes level in its middle; a 0 also changes at its start, a 1 does not;
 *  - biphase mark (FM1): every bit changes level at its start; a 1 also changes in its middle;
 *  - biphase space (FM0): every bit changes level at its start; a 0 also changes in its middle;
 *  - Miller (delay modulation): a 1 changes level in its middle; a 0 does not, but two 0s in a row change between
 *    them. Read on the wrong phase it is still valid Miller, so its phase is not guessed: the frame's first mark
 *    starts a bit.
 * Before the first bit the line is taken to have been low (a frame starts on a mark).
 */
function pairDecode(half: string, hs: number[], coding: Coding): { bits: string; spans: number[] } {
  const n = half.length;
  const at = (i: number) => (i < 0 ? '0' : half[i]);
  const mid = (i: number) => i + 1 < n && half[i] !== half[i + 1];
  const edge = (i: number) => at(i - 1) !== half[i];
  const bad = (p: number) => {
    let v = 0;
    for (let i = p; i + 1 < n; i += 2) {
      if (coding === 'DiffManchester' && !mid(i)) v++;
      else if ((coding === 'BiphaseMark' || coding === 'BiphaseSpace') && i > 0 && !edge(i)) v++;
      else if (coding === 'Miller' && i > 0 && edge(i) && (mid(i) || (i >= 2 && mid(i - 2)))) v++;
    }
    return v;
  };
  // Miller reads as well on either phase: the frame's first mark starts a bit
  const p = coding !== 'Miller' && bad(1) < bad(0) ? 1 : 0;
  let bits = '';
  const spans: number[] = [];
  for (let i = p; i + 1 < n; i += 2) {
    const m = mid(i);
    bits += coding === 'DiffManchester' ? (edge(i) ? '0' : '1') : coding === 'BiphaseSpace' ? (m ? '0' : '1') : m ? '1' : '0';
    spans.push(hs[2 * i], hs[2 * i + 3]);
  }
  return { bits, spans };
}

/**
 * How many leading bits to drop so a frame's sync word starts on a byte boundary: when the frame opens with a
 * training run (1010…, at least 16 bits, starting in its first 8), the sync is taken to start at the bit that breaks
 * the run (…10101 1101…: the Land Rover's D3 starts at the repeated 1, as align() reads it), and the bits before it are trimmed
 * to a whole number of bytes. Frames without one are left alone.
 */
export function syncTrim(bits: string): number {
  for (let s = 0; s < 8 && s < bits.length; s++) {
    let e = s + 1;
    while (e < bits.length && bits[e] !== bits[e - 1]) e++;
    if (e - s < 16 || e >= bits.length) continue;
    return e % 8;
  }
  return 0;
}

/** Bits as hex, four to a digit, the last digit padded with zeros on the right. */
export function bitsToHex(bits: string): string {
  let out = '';
  for (let i = 0; i < bits.length; i += 4) out += parseInt(bits.slice(i, i + 4).padEnd(4, '0'), 2).toString(16).toUpperCase();
  return out;
}
/** Bits as text, eight to a character; anything unprintable shows as a dot. */
export function bitsToAscii(bits: string): string {
  let out = '';
  for (let i = 0; i + 8 <= bits.length; i += 8) { const c = parseInt(bits.slice(i, i + 8), 2); out += c >= 0x20 && c < 0x7f ? String.fromCharCode(c) : '.'; }
  return out;
}

/** The burst's signal to read for a modulation: the envelope, or the discriminator. */
export const signalOf = (mod: Mod, env: Int16Array, fm: Int16Array, line?: Int16Array): Int16Array => (isFm(mod) ? fm : (mod === 'BPSK' || mod === 'DBPSK') && line ? line : env);

/**
 * Read one burst. `rate` is the stream's sample rate; `n` how many samples it holds. `iq`, the burst's own samples,
 * is only needed to tell and read phase keying (BPSK, DBPSK); without it those are never worked out.
 */
export function analyze(env: Int16Array, fm: Int16Array, n: number, rate: number, o: Overrides = {}, iq?: Int8Array): Analysis {
  const usPer = 1e6 / rate;
  const noise = o.noise ?? noiseOf(env, n, rate);
  const on = carrierOf(env, n, noise);
  let from = 0, to = n;
  while (from < n && !on[from]) from++;
  while (to > from && !on[to - 1]) to--;
  if (o.from !== undefined) from = Math.max(0, Math.min(n, Math.round(o.from)));
  if (o.to !== undefined) to = Math.max(from, Math.min(n, Math.round(o.to)));
  const empty: Analysis = {
    mod: o.mod ?? 'OOK', modAuto: 'OOK', symUs: o.symUs ?? 0, symAuto: 0, thr: o.thr ?? 0.5, thrAuto: 0.5,
    coding: o.coding ?? 'NRZ', codingAuto: 'NRZ', invert: !!o.invert, lo: 0, hi: 0, cut: 0, from, to, runs: [], frames: [], baud: 0, shiftHz: 0,
    why: 'no carrier above the noise', gauss: false,
  };
  if (to - from < 8) return empty;
  // a steady carrier that only flickers over the carrier threshold reads as nothing keyed (see steadyCarrier)
  if (!o.mod && steadyCarrier(env, on, from, to, noise)) return { ...empty, why: 'a steady carrier, nothing keyed' };

  // the envelope and the discriminator, measured where the carrier is up; the discriminator away from the edges of
  // each mark, where it swings in from the noise
  const envOn: number[] = [], fmOn: number[] = [];
  const innerAt = new Uint8Array(n);
  let offN = 0, edges = 0;
  for (let i = from; i < to; i++) {
    if (!on[i]) { offN++; continue; }
    envOn.push(env[i]);
    if (i > 0 && !on[i - 1]) edges++;
    let inner = true;
    for (let d = -INNER; d <= INNER && inner; d++) { const j = i + d; if (j < from || j >= to || !on[j]) inner = false; }
    if (inner) innerAt[i] = 1;
    if (inner) fmOn.push(fm[i]);
  }
  const span = to - from;
  const offFrac = offN / span;
  const envT = twoMeans(envOn), fmT = twoMeans(fmOn);
  const fmSpread = fmT.b - fmT.a;
  const fskLike = fmOn.length >= 32 && fmSpread > (o.fskMin ?? MIN_FSK_SPREAD) && fmSpread > 2 * fmT.sd && fmT.share > 0.1 && fmT.share < 0.9;
  const askLike = envOn.length >= 32 && envT.a > 0 && envT.a / envT.b > 0.15 && envT.a / envT.b < 0.75 && (envT.b - envT.a) > 3 * envT.sd && envT.share > 0.1 && envT.share < 0.9;
  const ookLike = offFrac >= 0.1 && edges >= 3;
  // FSK switches tones far more often than the carrier stops; an OOK burst does the opposite
  // Tone changes counted only well inside the carrier, with the slicer's hysteresis: an on-off keyed transmitter
  // pulls its frequency as each mark keys up, and those spikes at the edges are not a second tone. FSK changes tone
  // many times inside each stretch of carrier; OOK hardly ever does.
  let fmEdges = 0;
  if (fskLike) {
    const t = (fmT.a + fmT.b) / 2, h = fmSpread * 0.15;
    let l = 0;
    for (let i = from; i < to; i++) {
      if (!innerAt[i]) continue;
      const x = fm[i] > t + h ? 1 : fm[i] < t - h ? -1 : 0;
      if (x && x !== l) { if (l) fmEdges++; l = x; }
    }
  }
  // BPSK: only looked for when nothing else is keyed, so every on-off and two-tone burst reads as it always has
  let psk: { freq: number } | null = null;
  const pskOf = () => {
    if (psk || !iq) return psk;
    const d = pskDetect(iq, from, to);
    psk = { freq: d.freq };
    return psk;
  };
  let line: Int16Array | undefined;
  const lineOf = () => { if (!line) line = costas(iq!, n, from, to, pskOf()!.freq); return line; };
  // the line sliced as a given modulation: the two levels, where to cut, and the runs
  const minRun = Math.max(2, Math.round(12 / usPer));
  const sliceAs = (m: Mod, thrO?: number) => {
    let lo: number, hi: number;
    let sig: ArrayLike<number> = signalOf(m, env, fm);
    if (m === 'FSK' || m === '4FSK') { lo = fmT.a; hi = fmT.b; }
    else if (m === 'ASK') { lo = envT.a; hi = envT.b; }
    else if ((m === 'BPSK' || m === 'DBPSK') && iq) {
      sig = lineOf();
      const v: number[] = []; for (let i = from; i < to; i++) if (innerAt[i]) v.push(sig[i]);
      const t2 = twoMeans(v); lo = t2.a; hi = t2.b;
    }
    else { lo = noise; hi = markLevel(envOn, noise); if (envT.share < 0.9 && askLike) hi = envT.b; }
    if (hi <= lo) hi = lo + 1;
    // halfway between the levels: the smoothed envelope rises and falls through it at the same delay, so widths
    // come out true however strong the burst
    const thrAuto = 0.5;
    const thr = thrO ?? thrAuto;
    const cut = lo + thr * (hi - lo);
    // FSK noise rides around the middle of the two tones, so it gets the key slicer's wider band; an OOK cut sits
    // near the noise, and a band that wide would reach below it
    const fmLike = m === 'FSK' || m === '4FSK' || m === 'BPSK' || m === 'DBPSK';
    const hyst = (hi - lo) * (fmLike ? 0.12 : 0.08);
    const runs = deglitch(sliceRuns(sig, from, to, cut, hyst, fmLike ? on : null), minRun);
    return { lo, hi, thrAuto, thr, cut, runs };
  };
  // When more than one reading is plausible, each is sliced and the one whose pulses come out regular (whole numbers
  // of one symbol) wins: noise sliced as a second "tone" gives a scatter of tiny runs, a real code does not. This is
  // what keeps a weak on-off sensor, whose discriminator wanders a few kHz, from reading as FSK at a 6 µs symbol.
  const cands: Mod[] = [];
  if (fskLike && fmEdges >= Math.max(8, 2 * edges)) cands.push('FSK');
  if (ookLike) cands.push('OOK');
  if (askLike) cands.push('ASK');
  if (!cands.length && fskLike) cands.push('FSK');
  let modAuto: Mod = cands[0] ?? 'OOK';
  if (cands.length > 1) {
    let best = -1;
    for (const m of cands) { const sc = regularity(sliceAs(m).runs, usPer); if (sc > best + 0.02) { best = sc; modAuto = m; } }
  }
  // four tones where two were expected: 4FSK
  const four = modAuto === 'FSK' ? fourLevels(fmOn) : null;
  if (four) modAuto = '4FSK';
  if (!cands.length && iq && pskDetectOk(iq, from, to)) modAuto = 'BPSK';
  const hz = (v: number) => (v / FM_SCALE) * rate / (2 * Math.PI);
  const why = modAuto === 'BPSK' ? `a steady carrier whose square shows a line, phase keyed, carrier ${(hz(FM_SCALE * 2 * Math.PI * pskOf()!.freq) / 1e3).toFixed(1)} kHz`
    : !cands.length ? 'a plain carrier: nothing keyed'
    : modAuto === '4FSK' ? `four tones ${four!.map(v => (hz(v) / 1e3).toFixed(1)).join(' / ')} kHz`
    : modAuto === 'FSK' ? `two tones ${(hz(fmSpread) / 1e3).toFixed(1)} kHz apart`
    : modAuto === 'OOK' ? `carrier keyed on and off (${Math.round(offFrac * 100)}% off)`
    : `two levels, the lower ${Math.round(envT.a / envT.b * 100)}% of the upper`;
  let mod = o.mod ?? modAuto;
  if ((mod === 'BPSK' || mod === 'DBPSK') && !iq) mod = 'OOK';

  if (mod === '4FSK') return { ...read4(o, { env, fm, n, rate, from, to, on, innerAt, fmOn, modAuto, why }), fskLike };

  const { lo, hi, thrAuto, thr, cut, runs } = sliceAs(mod, o.thr);

  // symbol, frames and coding
  const gapOf = (x: number) => Math.max(x * GAP_SYMBOLS, 12);
  let uAuto = symbolOf(runs);
  let frames0 = framesOf(runs, gapOf(o.symUs ? o.symUs / usPer : uAuto));
  // refined on the frames that read in whole symbols: a receiver's weak image of another hop caught in the same
  // burst (16 dB down) slices to noise, which pulls the refinement off; a weak copy of the data still counts
  const fit0 = fitFrames(frames0, uAuto);
  if (fit0.length < frames0.length) {
    uAuto = refineSymbol(fit0.flatMap(f => f.runs.slice(1).map(r => r.n)), uAuto);
    if (!o.symUs) frames0 = framesOf(runs, gapOf(uAuto));
  }
  const symAuto = uAuto * usPer;
  const u = o.symUs ? o.symUs / usPer : uAuto;
  // the coding from the frames that read in whole symbols (a weak copy of the data counts, the image's noise does not)
  const codingAuto = mod === 'BPSK' || mod === 'DBPSK' ? 'NRZ' : frames0.length ? codingOf(fitFrames(frames0, u), u) : 'NRZ';
  const coding = o.coding ?? codingAuto;
  // a pulse code's repeats part on a rest over twice its long gap, even one under 20 symbols (an Acurite's 9 ms
  // rest between copies of its word is 19 of its 488 us marks)
  if (coding === 'PPM' || coding === 'PWM') {
    const lg = longGap(pairStats(frames0).spaces);
    if (lg > 0 && REST_GAPS * lg < gapOf(u)) frames0 = framesOf(runs, Math.max(REST_GAPS * lg, 12));
  }
  const ps = pairStats(frames0);
  const mk = twoMeans(ps.marks), sp = twoMeans(ps.spaces);
  const frames: Frame[] = [];
  for (const f of frames0) {
    const d = decodeSpans(f.runs, from + f.start, coding, u, mk, sp);
    let bits = d.bits;
    let spansAll = d.spans;
    // DBPSK: the bits are the phase changes between symbols
    if (mod === 'DBPSK') { bits = differential(bits); spansAll = spansAll.slice(2); }
    if (o.invert) bits = bits.replace(/[01]/g, c => (c === '0' ? '1' : '0'));
    // copies of one frame often carry a few more or fewer training bits; trimmed so the sync starts on a byte,
    // every copy reads as the same hex
    const cut = syncTrim(bits);
    bits = bits.slice(cut);
    if (bits.length < MIN_FRAME_BITS) continue;
    if (o.whiten) bits = dewhiten(bits, o.whiten, o.whitenFrom ?? whitenStart(bits));
    const len = f.runs.reduce((a, r) => a + r.n, 0);
    const spans = Int32Array.from(spansAll.slice(2 * cut));
    frames.push({ start: spans.length ? spans[0] : from + f.start, end: from + f.start + len, bits, spans });
  }
  const period = ps.periods.length ? ps.periods.slice().sort((a, b) => a - b)[ps.periods.length >> 1] : 2 * u;
  const baud = HALF_BIT_CODINGS.includes(coding) ? rate / (2 * u) : coding === 'NRZ' ? rate / u : rate / period;
  const shiftHz = mod === 'FSK' ? Math.abs(hi - lo) / FM_SCALE * rate / (2 * Math.PI) : 0;
  const gauss = mod === 'FSK' && gaussian(fm, innerAt, from, to, lo, hi, u);
  const out: Analysis = { mod, modAuto, symUs: u * usPer, symAuto, thr, thrAuto, coding, codingAuto, invert: !!o.invert, lo, hi, cut, from, to, runs, frames, baud, shiftHz, why, gauss, fskLike };
  if ((mod === 'BPSK' || mod === 'DBPSK') && line) { out.line = line; out.carrierHz = hz(FM_SCALE * 2 * Math.PI * pskOf()!.freq); }
  return out;
}

/** Whether samples [from, to) are BPSK (see psk.ts). */
function pskDetectOk(iq: Int8Array, from: number, to: number): boolean { return pskDetect(iq, from, to).psk; }

/**
 * Four tones: the discriminator's values in four clusters (four-means from the 12.5/37.5/62.5/87.5 percentiles),
 * each holding at least 8% of the values, evenly spaced (each gap within 0.6 to 1.6 times the mean gap), every gap
 * at least 3 times the widest cluster's spread, and two clusters plainly not enough (the two-means spread over a
 * quarter of the range), and the middle two dwelt on: the median run (of 3 samples or more) at each middle tone at
 * least 0.4 of the longer of the outer two tones' median run.
 * Null when not.
 */
export function fourLevels(v: ArrayLike<number>): number[] | null {
  const n = v.length;
  if (n < 64) return null;
  const s = Float64Array.from(v as ArrayLike<number>).sort();
  let c = [0.125, 0.375, 0.625, 0.875].map(q => s[Math.floor(n * q)]);
  const assign = (x: number) => { let k = 0; for (let j = 1; j < 4; j++) if (Math.abs(x - c[j]) < Math.abs(x - c[k])) k = j; return k; };
  for (let it = 0; it < 16; it++) {
    const sum = [0, 0, 0, 0], cnt = [0, 0, 0, 0];
    for (let i = 0; i < n; i++) { const k = assign(s[i]); sum[k] += s[i]; cnt[k]++; }
    const c2 = c.map((x, k) => (cnt[k] ? sum[k] / cnt[k] : x));
    if (c2.every((x, k) => x === c[k])) break;
    c = c2;
  }
  c.sort((a, b) => a - b);
  const cnt = [0, 0, 0, 0], ss = [0, 0, 0, 0];
  for (let i = 0; i < n; i++) { const k = assign(s[i]); cnt[k]++; ss[k] += (s[i] - c[k]) ** 2; }
  if (cnt.some(x => x < n * 0.08)) return null;
  const sd = Math.max(...ss.map((x, k) => Math.sqrt(x / cnt[k])));
  const gaps = [c[1] - c[0], c[2] - c[1], c[3] - c[2]], mg = (c[3] - c[0]) / 3;
  if (gaps.some(g => g < 0.6 * mg || g > 1.6 * mg || g < 3 * sd)) return null;
  const t2 = twoMeans(v);
  if (t2.sd < 0.25 * (c[3] - c[0]) / 2) return null;
  // the middle tones must be dwelt on, as the outer ones are: a Gaussian-filtered two-tone signal passes through the
  // middle on every change but never rests there
  const dwell: number[][] = [[], [], [], []];
  let k0 = -1, run = 0;
  for (let i = 0; i < n; i++) {
    const k = assign(v[i]);
    if (k === k0) run++; else { if (k0 >= 0) dwell[k0].push(run); k0 = k; run = 1; }
  }
  if (k0 >= 0) dwell[k0].push(run);
  // the median run at each middle tone at least 0.4 of the outer tones' (runs under 3 samples left out: passing
  // through on the way between the outer tones leaves only those). A Gaussian-filtered two-tone signal rests in the
  // middle only briefly, at the top of an isolated bit.
  const med = (a: number[]) => { const b = a.filter(r => r >= 3).sort((x, y) => x - y); return b.length ? b[b.length >> 1] : 0; };
  if (Math.min(med(dwell[1]), med(dwell[2])) < 0.4 * Math.max(med(dwell[0]), med(dwell[3]))) return null;
  return c;
}

/**
 * GFSK: the samples inside the carrier caught between the tones (25% to 75% of the way across), per tone change,
 * number at least 0.15 of a symbol and 4 samples. Hard-keyed FSK crosses in a few samples (the channel filter's
 * own settling); a Gaussian filter spreads each change over a good part of a symbol.
 */
function gaussian(fm: Int16Array, inner: Uint8Array, from: number, to: number, lo: number, hi: number, u: number): boolean {
  const a = lo + 0.25 * (hi - lo), b = lo + 0.75 * (hi - lo), t = (lo + hi) / 2, h = (hi - lo) * 0.15;
  let mid = 0, changes = 0, l = 0;
  for (let i = from; i < to; i++) {
    if (!inner[i]) continue;
    const x = fm[i];
    if (x > a && x < b) mid++;
    const s = x > t + h ? 1 : x < t - h ? -1 : 0;
    if (s && s !== l) { if (l) changes++; l = s; }
  }
  if (changes < 8) return false;
  const per = mid / changes;
  return per >= Math.max(4, 0.15 * u);
}

/**
 * 4FSK, read as NRZ symbols of two bits each: every inner sample goes to its nearest tone, runs of one tone are
 * whole numbers of symbols (the symbol as for two tones, see symbolOf), and the tones low to high are 00 01 10 11.
 * Frames split where the carrier rests 20 symbols or more.
 */
function read4(o: Overrides, c: { env: Int16Array; fm: Int16Array; n: number; rate: number; from: number; to: number; on: Uint8Array; innerAt: Uint8Array; fmOn: number[]; modAuto: Mod; why: string }): Analysis {
  const { fm, rate, from, to, on } = c, usPer = 1e6 / rate;
  const lv = fourLevels(c.fmOn) ?? (() => { const t = twoMeans(c.fmOn); const d = (t.b - t.a) / 3; return [t.a, t.a + d, t.a + 2 * d, t.b]; })();
  const near = (x: number) => { let k = 0; for (let j = 1; j < 4; j++) if (Math.abs(x - lv[j]) < Math.abs(x - lv[k])) k = j; return k; };
  // runs of one tone (or of no carrier, -1), glitches under 12 µs folded into the run before
  const minRun = Math.max(2, Math.round(12 / usPer));
  const raw: { k: number; n: number }[] = [];
  for (let i = from; i < to; i++) {
    const k = on[i] ? near(fm[i]) : -1;
    const last = raw[raw.length - 1];
    if (last && last.k === k) last.n++; else raw.push({ k, n: 1 });
  }
  const r4: { k: number; n: number }[] = [];
  for (const r of raw) {
    if (r.n < minRun && r4.length) { r4[r4.length - 1].n += r.n; continue; }
    const last = r4[r4.length - 1];
    if (last && last.k === r.k) last.n += r.n; else r4.push({ ...r });
  }
  const runs: Run[] = r4.map(r => ({ hi: r.k >= 2, n: r.n }));
  const uAuto = symbolOf(runs.map((r, i) => ({ hi: i % 2 === 0, n: r.n })));
  const u = o.symUs ? o.symUs / usPer : uAuto;
  const frames: Frame[] = [];
  let bits = '', spans: number[] = [], pos = from, start = -1, end = from;
  const close = () => {
    if (bits.length >= MIN_FRAME_BITS) {
      let b = o.invert ? bits.replace(/[01]/g, ch => (ch === '0' ? '1' : '0')) : bits;
      if (o.whiten) b = dewhiten(b, o.whiten, o.whitenFrom ?? whitenStart(b));
      frames.push({ start, end, bits: b, spans: Int32Array.from(spans) });
    }
    bits = ''; spans = []; start = -1;
  };
  for (const r of r4) {
    if (r.k < 0) { if (r.n >= u * GAP_SYMBOLS) close(); pos += r.n; continue; }
    const k = Math.max(1, Math.round(r.n / u));
    if (start < 0) start = pos;
    for (let j = 0; j < k; j++) {
      const a = Math.round(pos + j * r.n / k), b = Math.round(pos + (j + 1) * r.n / k), mid = Math.round((a + b) / 2);
      bits += ['00', '01', '10', '11'][r.k];
      spans.push(a, mid, mid, b);
    }
    pos += r.n; end = pos;
  }
  close();
  const symUs = u * usPer;
  return {
    mod: '4FSK', modAuto: c.modAuto, symUs, symAuto: uAuto * usPer, thr: 0.5, thrAuto: 0.5, coding: 'NRZ', codingAuto: 'NRZ', invert: !!o.invert,
    lo: lv[0], hi: lv[3], cut: (lv[1] + lv[2]) / 2, from, to, runs, frames, baud: rate / u * 2,
    shiftHz: Math.abs(lv[3] - lv[0]) / FM_SCALE * rate / (2 * Math.PI), why: c.why, gauss: false, levels4: lv,
  };
}

/**
 * The burst as levels and durations in microseconds, signed the way a Flipper RAW file is (positive high), from
 * the first mark to the last.
 */
export function pulsesUs(a: Analysis, rate: number): number[] {
  const usPer = 1e6 / rate, out: number[] = [];
  let started = false;
  for (const r of a.runs) {
    if (!started && !r.hi) continue;
    started = true;
    const us = Math.max(1, Math.round(r.n * usPer));
    out.push(r.hi ? us : -us);
  }
  while (out.length && out[out.length - 1] < 0) out.pop();
  return out;
}

/**
 * How long the marks and the gaps last, as URH draws it: run lengths in microseconds, binned. Bins are `binUs`
 * wide up to `maxUs`; anything longer goes in the last. The frame-ending rests are left out.
 */
export function histogram(a: Analysis, rate: number, bins = 48): { binUs: number; marks: number[]; spaces: number[] } {
  const usPer = 1e6 / rate;
  const inner = a.runs.slice(1, -1).filter(r => r.n * usPer < a.symUs * GAP_SYMBOLS);
  const maxUs = Math.max(a.symUs * 6, ...inner.map(r => r.n * usPer)) * 1.02;
  const binUs = maxUs / bins;
  const marks = new Array<number>(bins).fill(0), spaces = new Array<number>(bins).fill(0);
  for (const r of inner) { const i = Math.min(bins - 1, Math.floor(r.n * usPer / binUs)); (r.hi ? marks : spaces)[i]++; }
  return { binUs, marks, spaces };
}
