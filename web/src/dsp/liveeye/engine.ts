/**
 * Live Eye: a continuous eye diagram of the tuned signal, with its I/Q beside it.
 *
 * The Analyzer draws an eye from one captured burst after the fact. This one runs on the stream: the channel's I/Q
 * (about 250 kHz, unrounded) goes into a history ring, is narrowed to the signal (see 1), and its envelope and
 * discriminator (the same two streams the Analyzer reads, made the way the Baseband makes them) go into rings
 * beside it. From there:
 *
 *  1. Narrow. A busy band (pagers 25 kHz apart) puts the neighbors inside 250 kHz, and the demodulator then reads
 *     them too. So each search first measures the channel's spectrum over the window it reads: the strongest signal
 *     near the tuned frequency, how far it spreads above the noise (gaps of a few kHz inside it bridged, an FSK's two
 *     tones either side of the dial joined), and a second filter (a mix to its middle and an 8th order Butterworth
 *     low-pass a little wider than it) narrows the channel to it. The window is filtered again at once, so the
 *     reading that follows is of the narrowed signal. While a lock holds the channel stays as it is.
 *  2. Acquire. Every quarter second the last 0.4 s are read by the Analyzer's own demodulator (`analyze`): which
 *     modulation it is (OOK and ASK read the envelope, FSK and 4FSK the discriminator), the two (or four) levels,
 *     where to slice, and the symbol length fitted over every run. A reading is taken only when its runs agree on
 *     one symbol length (`frameFit`), a symbol spans a few samples, the rate fits through the narrowed channel, and
 *     a very fast one reads the same twice. A live stream has no quiet look-back before the signal, so the noise
 *     level is measured here (see `noiseOf`) and handed to the demodulator.
 *  3. Track. A clock runs at the fitted symbol length and every edge of the sliced line pulls it: the edge's time
 *     (interpolated between the two samples either side of the cut) against the nearest symbol boundary is the timing
 *     error, which moves the phase (proportional) and the period (integral, held within 3% of the fit; a rate set by
 *     hand holds its period and only the phase moves). The clock starts at the front of the window just read and
 *     runs over it at once, so a burst that ended before the reading landed is still drawn.
 *  4. Fold. At every boundary the two symbols around it (from half a symbol before to a symbol and a half after,
 *     resampled to the clock so a trace lines up to a fraction of a sample) are kept, newest last, for the screen to
 *     draw with the older ones fading. The I/Q samples on the carrier, and the one at each symbol's middle, are
 *     kept the same way, as floats.
 *
 * LOCKED is a clock whose edges land on it (on average within 15% of a symbol, kept until 20%); HOLDING is a lock
 * whose signal has paused (between bursts), kept for 5 s, and only after it was LOCKED; SEARCHING is everything else,
 * with the measured reason. While locked the acquisition keeps reading: the same signal at the same rate or twice or half it
 * (a pager's 2FSK sync, then its 4FSK data) is taken at once and the clock keeps its phase. A lock is let go for a
 * different signal only when its edges stop landing: what came since is then read straight away rather than at the
 * next check (a clock that never settled also gives way to a different reading heard twice in a row). A 2-level FSK
 * lock whose symbol middles land on four evenly spaced tones (a pager's 4-level data read as two) takes the four.
 *
 * Twin of the Android core/liveeye/LiveEye.kt and the Apple Sources/MayhemCore/LiveEye/LiveEye.swift.
 */

import { analyze, HALF_BIT_CODINGS, type Analysis, type Overrides } from '../analyzer/demod.js';
import { fft, hann } from '../../fft.js';

export type EyeDemod = 'AUTO' | 'OOK' | 'ASK' | 'FSK';
export const EYE_DEMODS: EyeDemod[] = ['AUTO', 'OOK', 'ASK', 'FSK'];
export type EyeState = 'searching' | 'locked' | 'holding';

/** The channel rate the eye is read at: the Analyzer's channel rate, wide enough for the ISM band's data signals. */
export const EYE_RATE = 250_000;
/** Points across one trace (two symbols). */
export const EYE_POINTS = 96;
/** Traces kept for the persistence display. */
export const EYE_TRACES = 256;
/** I/Q samples kept for the scatter, and symbol-center samples. */
export const EYE_IQ = 2048;
export const EYE_SYMS = 512;

/** History, samples (about half a second at 250 kHz): an acquisition window and the longest trace fit in it. */
const HIST = 1 << 17;
/** The window each acquisition reads, seconds. */
const ACQ_S = 0.4;
/** How often to acquire while searching, and to check the lock while locked, seconds. */
const ACQ_EVERY_S = 0.25;
const CHECK_EVERY_S = 0.5;
/** Edges off the clock this long (seconds) are read again at once, from where they went off. */
const RELOOK_S = 0.1;
/** A lock whose signal has paused is kept this long, seconds. */
const HOLD_S = 5;
/**
 * The symbol must span this many samples or more (fewer leaves the clock and the fit guessing), and fit a trace in
 * the ring. Under `TWICE_U` samples a reading must come out the same twice in a row before it is taken.
 */
const MIN_U = 5;
const TWICE_U = 10;
const MAX_U = 8000;
/** A reading is taken when this many whole-symbol runs agree on one length within this spread (percent). */
const FIT_MIN_RUNS = 12;
const FIT_MAX_PCT = 15;
/** The clock's period may move this far from the fitted symbol. */
const PULL = 0.03;
/** Loop gains: phase (pull-in for the first edges, then tracking) and period. */
const KP_ACQ = 0.5, KP = 0.15, KI = 0.01;
const PULL_IN_EDGES = 16;
/** Average edge error (share of a symbol) to call it locked, and to let a lock go. */
const LOCK_ERR = 0.15, LOSE_ERR = 0.28;
/** Once LOCKED, it reads LOCKED until the average edge error passes this. */
const KEEP_ERR = 0.2;
/** A level held this share of a symbol has settled (the edge into it is then timed). */
const SETTLE = 0.4;
/** Edges before a lock can be called. */
const LOCK_EDGES = 8;
/** A different reading heard this many checks in a row re-locks. */
const CHANGE_CHECKS = 2;
/** Same symbol within this share. */
const SAME_U = 0.06;
/** Carrier threshold over the noise (10 dB), as the Analyzer's carrier detector rises. */
const ON_K = 3.2;
/** The channel's spectrum: FFT size (about 1 kHz a bin at 250 kHz). */
const SPEC_FFT = 256;
/**
 * The Baseband envelope of complex noise with E|z|^2 = 1 (int8 units) sits at about this level: the envelope is 128
 * times the magnitude, smoothed toward its mean, and the mean magnitude of complex Gaussian noise is sqrt(pi)/2 of
 * its RMS. Checked in the live-eye test against the envelope of real generated noise.
 */
const NOISE_K = 128 * Math.sqrt(Math.PI) / 2;
/**
 * Narrowing: a signal is looked for this far either side of the dial (Hz), must stand this far over the noise in
 * the spectrum (power ratio, 10 dB) at its peak, and spreads while it stays this far over (6 dB), across gaps up to
 * `NARROW_GAP` Hz. The filter's edge sits this share of its width (at least `NARROW_PAD` Hz) outside it, never
 * closer than `NARROW_MIN` Hz to its middle; a signal reaching past `NARROW_MAX` of the channel rate is left wide.
 */
const NARROW_SEARCH = 15_000, NARROW_PEAK = 10, NARROW_OVER = 4, NARROW_GAP = 3_000;
const NARROW_PAD_K = 0.15, NARROW_PAD = 2_000, NARROW_MIN = 4_000, NARROW_MAX = 0.3;
/** Narrowed, a shift between tones this large (Hz) reads as FSK (the Analyzer's own least is about 4.6 kHz). */
const NARROW_FSK_HZ = 1500;
/** When nothing is read, the strongest signal alone is tried: this far (dB) under its peak counts as no carrier. */
const DOMINANT_DB = 8;
/** Butterworth sections (two poles each). */
const BW_SECTIONS = 4;
/** A symbol rate more than this many times the narrowed channel's width does not fit through it. */
const RATE_PER_BW = 1.5;
/** One-pole smoothing of the envelope and the discriminator, as the Baseband's (see r433/baseband.ts). */
const ENV_A1 = 0.85408, ENV_B0 = 0.07296;
const FM_A1 = 0.50953, FM_B0 = 0.24524;
const FM_SCALE = 10430.378;
/** Symbol middles kept to count an FSK lock's levels, and how many before they are counted (see `fourAtMiddles`). */
const MIDS = 256, MIDS_MIN = 96;
/** The levels are counted again every this many middles. */
const MIDS_EVERY = 32;

export interface EyeSettings {
  demod: EyeDemod;
  /** Symbols a second, 0 to fit it. */
  symRate: number;
}

/** What a lock reads: the stream, its levels and cuts, and the clock it started from. */
interface Lock {
  mod: string; fm: boolean; u: number;
  levels: number[]; cuts: number[]; lo: number; hi: number;
  coding: string; shiftHz: number; why: string;
  /**
   * Bits each symbol carries after the coding: 1 for 2-level NRZ, 2 for four levels, a half for Manchester and its
   * kin, a pulse code's measured share. Bits a second are this times the clock's symbols a second, nothing else.
   */
  bits: number;
  /** Envelope level the carrier is up at (FSK edges count only there). */
  onLevel: number;
  snrDb: number;
  /** Where the signal starts in the window read (absolute sample): the clock starts there. */
  from: number;
}

export interface EyeSnap {
  state: EyeState;
  /** Why it reads this way, or why there is no lock. */
  why: string;
  mod: string; coding: string;
  /** Symbols a second (the clock now), bits a second after the coding, the FSK shift. */
  symRate: number; baud: number; shiftHz: number;
  /** RMS of the edges' distance from the clock, percent of a symbol. */
  jitterPct: number;
  snrDb: number;
  /** The levels and cuts, on the traces' scale (the lowest level 0, the highest 1). */
  levels: number[]; cuts: number[];
  /** Traces, oldest first: `count` of them, `points` values each. */
  points: number; count: number; traces: Float32Array;
  /** I/Q on the carrier, oldest first, as pairs scaled to the largest (-1..1); and each symbol's middle the same way. */
  iqCount: number; iq: Float32Array;
  symCount: number; sym: Float32Array;
  rate: number;
  /** Whether the settings were picked by hand, and whether the rate was (its period then held, only the phase tracked). */
  manual: boolean; manualRate: boolean;
  /** How wide the channel read is, Hz, once narrowed to the signal (0: the whole channel). */
  chanHz: number;
}

/**
 * How well the symbol length fits the frames the demodulator read: the symbol each run inside a frame implies (its
 * length over its whole number of symbols, the frame's first and last runs and rests over 16 symbols left out) and
 * how much those disagree, as a share of the symbol; their mean is the symbol the clock runs at (a preamble's
 * long runs can steer the demodulator's own estimate a few percent off). The runs between frames are left out: noise, or another
 * transmitter's image, slices there into pieces that fit nothing.
 */
export function frameFit(a: Analysis, rate: number): { symUs: number; errPct: number; runs: number } {
  const usPer = 1e6 / rate, u = a.symUs;
  if (!u) return { symUs: 0, errPct: 0, runs: 0 };
  const est: number[] = [];
  for (const f of a.frames) {
    // the frame's runs, in order: the first and the last (cut by the frame's edges) are not counted
    const inside: number[] = [];
    let p = a.from;
    for (const r of a.runs) { if (p >= f.start && p + r.n <= f.end) inside.push(r.n); p += r.n; }
    for (const n of inside.slice(1, -1)) { const k = Math.round(n * usPer / u); if (k >= 1 && k <= 16) est.push(n * usPer / k); }
  }
  if (!est.length) return { symUs: u, errPct: 0, runs: 0 };
  const m = est.reduce((x, y) => x + y, 0) / est.length;
  let ss = 0; for (const x of est) ss += (x - m) * (x - m);
  return { symUs: m, errPct: Math.sqrt(ss / est.length) / m * 100, runs: est.length };
}

/**
 * The Analyzer's account of a reading, in the terms of the demodulation in use: with one held by hand that AUTO would
 * not have picked, the account AUTO gives for that one (an FSK held reads as two tones, never as a carrier keyed on
 * and off).
 */
export function whyOf(a: Analysis, held: boolean): string {
  if (!held || a.mod === a.modAuto || !a.runs.length) return a.why;
  if (a.mod === 'FSK') return `two tones ${(a.shiftHz / 1e3).toFixed(1)} kHz apart`;
  if (a.mod === 'ASK') return `two levels, the lower ${Math.round(a.lo / (a.hi || 1) * 100)}% of the upper`;
  let off = 0, all = 0;
  for (const r of a.runs) { all += r.n; if (!r.hi) off += r.n; }
  return `carrier keyed on and off (${Math.round(off / Math.max(1, all) * 100)}% off)`;
}

/** "1 whole symbol", "12 whole symbols". */
export const symbolsWord = (n: number): string => `${n} whole symbol${n === 1 ? '' : 's'}`;

/**
 * Four levels in the symbol middles of a 2-level lock: four-means from the 12.5/37.5/62.5/87.5 percentiles, each
 * holding 8% of the middles or more, evenly spaced (each gap 0.8 to 1.25 times the mean gap: a pager's sync read at
 * its data's middles lands unevenly) and every gap 3 times the widest cluster's spread or more. Two levels split in four fail the spacing (two close pairs), as do a Gaussian
 * 2-level signal's short peaks. The four levels, low to high, or null.
 */
export function fourAtMiddles(v: ArrayLike<number>): number[] | null {
  const n = v.length;
  if (n < MIDS_MIN) return null;
  const s = Float64Array.from(v as ArrayLike<number>).sort();
  let c = [0.125, 0.375, 0.625, 0.875].map(q => s[Math.floor(n * q)]);
  const near = (x: number) => { let k = 0; for (let j = 1; j < 4; j++) if (Math.abs(x - c[j]) < Math.abs(x - c[k])) k = j; return k; };
  for (let it = 0; it < 16; it++) {
    const sum = [0, 0, 0, 0], cnt = [0, 0, 0, 0];
    for (let i = 0; i < n; i++) { const k = near(s[i]); sum[k] += s[i]; cnt[k]++; }
    const c2 = c.map((x, k) => (cnt[k] ? sum[k] / cnt[k] : x));
    if (c2.every((x, k) => x === c[k])) break;
    c = c2;
  }
  c.sort((a, b) => a - b);
  const cnt = [0, 0, 0, 0], ss = [0, 0, 0, 0];
  for (let i = 0; i < n; i++) { const k = near(s[i]); cnt[k]++; ss[k] += (s[i] - c[k]) ** 2; }
  if (cnt.some(x => x < n * 0.08)) return null;
  const sd = Math.max(...ss.map((x, k) => Math.sqrt(x / cnt[k])));
  const gaps = [c[1] - c[0], c[2] - c[1], c[3] - c[2]], mg = (c[3] - c[0]) / 3;
  if (gaps.some(g => g < 0.8 * mg || g > 1.25 * mg || g < 3 * sd)) return null;
  return c;
}

/** The channel narrowed to: its middle from the dial and its filter's edge from the middle, Hz (half 0: not narrowed). */
interface Chan { fo: number; half: number }

export class LiveEye {
  /** The channel as it came, I/Q pairs. */
  private readonly wide = new Float32Array(2 * HIST);
  /** The channel narrowed: envelope, discriminator and I/Q. */
  private readonly env = new Int16Array(HIST);
  private readonly fm = new Int16Array(HIST);
  private readonly iq = new Float32Array(2 * HIST);
  /** Samples pushed so far: the next sample's absolute index. */
  private t = 0;
  /** The first sample an acquisition may read (the last restart, or where the last lock's edges went off). */
  private from = 0;
  private settings: EyeSettings = { demod: 'AUTO', symRate: 0 };
  private lock: Lock | null = null;
  private why = 'listening';
  /** The noise level the last acquisition measured, envelope units (0 before the first). */
  private noise = 0;
  private nextAcq = 0;
  private change = 0;
  /** A very fast reading waiting to be heard again. */
  private twice: Lock | null = null;
  private holdFrom = -1;
  /** Whether this lock has been LOCKED (HOLDING needs it), where its edges went off, and whether that was read again. */
  private wasLocked = false;
  private badFrom = -1;
  private relooked = false;
  /** The clock running over the window just read (no reading inside it). */
  private replaying = false;
  // the clock
  private T = 0; private tb = 0; private lastB = -Infinity;
  private edges = 0; private errAvg = 0.5; private lastEdge = -Infinity;
  /** The sliced line: the region now, the last settled one, and the one it moved to (when, and with the carrier up). */
  private region = 0; private settled = 0; private cand = 0; private candAt = 0; private candOn = false;
  private readonly jit = new Float32Array(64); private jitN = 0;
  /** Boundaries waiting for the samples after them. */
  private pend: number[] = []; private pendT: number[] = [];
  // persistence (each trace's start kept, so the ones past a burst's last edge can go when it pauses)
  private readonly traces = new Float32Array(EYE_TRACES * EYE_POINTS); private tN = 0; private tHead = 0;
  private readonly traceAt = new Float64Array(EYE_TRACES);
  private readonly iqRing = new Float32Array(2 * EYE_IQ); private iqN = 0; private iqHead = 0; private iqSkip = 0;
  private readonly symRing = new Float32Array(2 * EYE_SYMS); private symN = 0; private symHead = 0;
  /** An FSK lock's symbol middles on the discriminator, for counting its levels. */
  private readonly mids = new Float32Array(MIDS); private midN = 0; private midHead = 0;
  /** Middles kept since they were last counted, and whether a count is due (made between samples, not inside a fold). */
  private midSince = 0; private midDue = false;
  // the narrowing filter: the mix to the signal's middle, the sections' coefficients and memory (I and Q), and the
  // envelope's and discriminator's smoothing as the Baseband carries them
  private chan: Chan = { fo: 0, half: 0 };
  private mr = 1; private mi = 0; private dr = 1; private di = 0;
  private readonly coef = new Float64Array(5 * BW_SECTIONS);
  private readonly zi = new Float64Array(2 * BW_SECTIONS); private readonly zq = new Float64Array(2 * BW_SECTIONS);
  private envX = 0; private envY = 0; private xr = 0; private xi = 0; private xf = 0; private yf = 0;
  // acquisition scratch
  private readonly aEnv: Int16Array; private readonly aFm: Int16Array;

  constructor(readonly rate: number) {
    const n = Math.min(HIST, Math.round(ACQ_S * rate));
    this.aEnv = new Int16Array(n); this.aFm = new Int16Array(n);
  }

  /** Demodulation and symbol rate, by hand or fitted: either change starts the search again. */
  set(s: EyeSettings): void {
    if (s.demod === this.settings.demod && s.symRate === this.settings.symRate) return;
    this.settings = { ...s };
    this.restart('listening');
  }

  get current(): EyeSettings { return { ...this.settings }; }

  /** Drop the lock and everything drawn: the signal changed under it (a retune). The channel opens up again. */
  restart(why = 'listening'): void {
    // what came before belongs to the last signal (or the last settings): the next reading starts from here
    this.from = this.t;
    this.lock = null; this.why = why; this.change = 0; this.twice = null; this.holdFrom = -1;
    this.nextAcq = this.t + Math.round(0.1 * this.rate);
    this.setChan({ fo: 0, half: 0 });
    this.clear();
  }

  /** Forget the traces and points drawn so far. */
  clear(): void { this.tN = 0; this.tHead = 0; this.iqN = 0; this.iqHead = 0; this.symN = 0; this.symHead = 0; this.midN = 0; this.midHead = 0; this.midSince = 0; this.midDue = false; this.pend = []; this.pendT = []; }

  /** New samples: the channel's I/Q as pairs, unrounded, `n` of them. */
  push(iq: Float32Array, n: number): void {
    for (let k = 0; k < n; k++) {
      const i = this.t, p = i & (HIST - 1);
      this.wide[2 * p] = iq[2 * k]; this.wide[2 * p + 1] = iq[2 * k + 1];
      this.narrow(i);
      this.t++;
      if (this.lock) this.step(i);
      else this.scatter(i);
      if (i >= this.nextAcq) this.check(i);
    }
  }

  // ---- the narrowing filter --------------------------------------------------------------------------------------

  /** Set the channel: the mix, and the Butterworth sections (low-pass biquads at the Butterworth Qs). */
  private setChan(c: Chan): void {
    this.chan = { ...c };
    const w = -2 * Math.PI * c.fo / this.rate;
    this.dr = Math.cos(w); this.di = Math.sin(w); this.mr = 1; this.mi = 0;
    if (c.half > 0) {
      const w0 = 2 * Math.PI * c.half / this.rate, cw = Math.cos(w0), sw = Math.sin(w0);
      for (let s = 0; s < BW_SECTIONS; s++) {
        const q = 1 / (2 * Math.sin(Math.PI * (2 * s + 1) / (4 * BW_SECTIONS)));
        const al = sw / (2 * q), a0 = 1 + al;
        this.coef[5 * s] = (1 - cw) / 2 / a0; this.coef[5 * s + 1] = (1 - cw) / a0; this.coef[5 * s + 2] = (1 - cw) / 2 / a0;
        this.coef[5 * s + 3] = -2 * cw / a0; this.coef[5 * s + 4] = (1 - al) / a0;
      }
    }
    this.zi.fill(0); this.zq.fill(0);
  }

  /** Sample `i` of the wide ring through the channel filter, into the narrowed rings. */
  private narrow(i: number): void {
    const p = i & (HIST - 1);
    let x = this.wide[2 * p], y = this.wide[2 * p + 1];
    const c = this.chan;
    if (c.fo !== 0) {
      const r = x * this.mr - y * this.mi, q = x * this.mi + y * this.mr;
      x = r; y = q;
      const nr = this.mr * this.dr - this.mi * this.di; this.mi = this.mr * this.di + this.mi * this.dr; this.mr = nr;
      // held to unit length, so rounding never lets the phasor grow or shrink over a long run
      if ((i & 1023) === 0) { const m = Math.hypot(this.mr, this.mi) || 1; this.mr /= m; this.mi /= m; }
    }
    if (c.half > 0) {
      const k = this.coef, zi = this.zi, zq = this.zq;
      for (let s = 0; s < BW_SECTIONS; s++) {
        const b0 = k[5 * s], b1 = k[5 * s + 1], b2 = k[5 * s + 2], a1 = k[5 * s + 3], a2 = k[5 * s + 4];
        const oi = b0 * x + zi[2 * s]; zi[2 * s] = b1 * x - a1 * oi + zi[2 * s + 1]; zi[2 * s + 1] = b2 * x - a2 * oi; x = oi;
        const oq = b0 * y + zq[2 * s]; zq[2 * s] = b1 * y - a1 * oq + zq[2 * s + 1]; zq[2 * s + 1] = b2 * y - a2 * oq; y = oq;
      }
    }
    this.iq[2 * p] = x; this.iq[2 * p + 1] = y;
    // the envelope and the discriminator, made as the Baseband makes them
    const ax = Math.abs(x), ay = Math.abs(y);
    const mag = ax > ay ? 122 * ax + 51 * ay : 122 * ay + 51 * ax;
    this.envY = ENV_A1 * this.envY + ENV_B0 * (mag + this.envX); this.envX = mag;
    this.env[p] = this.envY > 32767 ? 32767 : this.envY;
    const pr = x * this.xr + y * this.xi, pi = y * this.xr - x * this.xi;
    const x0f = Math.atan2(pi, pr) * FM_SCALE;
    this.yf = FM_A1 * this.yf + FM_B0 * (x0f + this.xf); this.xf = x0f;
    this.xr = x; this.xi = y;
    this.fm[p] = this.yf > 32767 ? 32767 : this.yf < -32768 ? -32768 : this.yf;
  }

  // ---- acquisition ---------------------------------------------------------------------------------------------

  /**
   * The channel's spectrum over the last `n` samples of the wide ring: the noise floor (`pw`, noise power a sample)
   * and the signal near the dial, when one stands out (see `NARROW_*`; half 0 when it is too wide to narrow).
   */
  private spectrum(n: number): { pw: number; chan: Chan | null } {
    const N = SPEC_FFT, w = hann(N), re = new Float32Array(N), im = new Float32Array(N);
    let ww = 0; for (let k = 0; k < N; k++) ww += w[k] * w[k];
    const frames = Math.floor(n / N);
    if (frames < 2) return { pw: Infinity, chan: null };
    const pf = new Float32Array(frames * N), tot = new Float64Array(frames), s0 = this.t - n;
    for (let f = 0; f < frames; f++) {
      for (let k = 0; k < N; k++) { const p = (s0 + f * N + k) & (HIST - 1); re[k] = this.wide[2 * p] * w[k]; im[k] = this.wide[2 * p + 1] * w[k]; }
      fft(re, im);
      let s = 0;
      for (let k = 0; k < N; k++) { const v = re[k] * re[k] + im[k] * im[k]; pf[f * N + k] = v; s += v; }
      tot[f] = s;
    }
    // every frame for the floor; the louder half for the signal (a burst fills only part of the window)
    const med = Array.from(tot).sort((a, b) => a - b)[frames >> 1];
    const all = new Float64Array(N), on = new Float64Array(N);
    let nOn = 0;
    for (let f = 0; f < frames; f++) {
      const loud = tot[f] >= med;
      if (loud) nOn++;
      for (let k = 0; k < N; k++) { all[k] += pf[f * N + k]; if (loud) on[k] += pf[f * N + k]; }
    }
    // the bin at the center holds any DC left by the radio: its neighbors stand in for it
    all[0] = (all[1] + all[N - 1]) / 2; on[0] = (on[1] + on[N - 1]) / 2;
    const floor = Array.from(all).sort((a, b) => a - b)[N >> 1] / frames;
    const pw = floor / ww;
    // in frequency order (the dial at N/2), smoothed over three bins, over the floor
    const sp = new Float64Array(N), mid = N / 2;
    const at = (j: number) => on[(j + mid + 2 * N) % N] / Math.max(1, nOn);
    for (let j = 0; j < N; j++) sp[j] = (at(j - 1) + at(j) + at(j + 1)) / 3 / Math.max(floor, 1e-12);
    const hz = this.rate / N;
    const gap = Math.max(1, Math.round(NARROW_GAP / hz));
    /** The strongest bin from `lo` to `hi` if it stands out, spread over the bins near it that stand over the noise. */
    const region = (lo: number, hi: number): [number, number, number] | null => {
      let best = -1;
      for (let j = Math.max(1, lo); j <= Math.min(N - 2, hi); j++) if (best < 0 || sp[j] > sp[best]) best = j;
      if (best < 0 || sp[best] < NARROW_PEAK) return null;
      let a = best, b = best;
      for (let j = best - 1, g = 0; j >= 1 && g <= gap; j--) { if (sp[j] >= NARROW_OVER) { a = j; g = 0; } else g++; }
      for (let j = best + 1, g = 0; j <= N - 2 && g <= gap; j++) { if (sp[j] >= NARROW_OVER) { b = j; g = 0; } else g++; }
      return [a, b, sp[best]];
    };
    const reach = Math.round(NARROW_SEARCH / hz);
    let r = region(mid - reach, mid + reach);
    if (!r) return { pw, chan: null };
    // an FSK's two tones either side of the dial: the other one, if it is within 10 dB, joins it
    if (r[0] > mid || r[1] < mid) {
      const o = region(2 * mid - r[1], 2 * mid - r[0]);
      if (o && o[2] * 10 >= r[2]) r = [Math.min(r[0], o[0]), Math.max(r[1], o[1]), r[2]];
    }
    const width = (r[1] - r[0] + 1) * hz;
    const fo = ((r[0] + r[1]) / 2 - mid) * hz;
    const half = Math.max(NARROW_MIN, width / 2 + Math.max(NARROW_PAD, NARROW_PAD_K * width));
    if (half + Math.abs(fo) > NARROW_MAX * this.rate) return { pw, chan: { fo: 0, half: 0 } };
    return { pw, chan: { fo, half } };
  }

  /**
   * The noise level in envelope units over the last `n` samples: the lower of the spectrum's floor (`pw`, as much of
   * it as the narrowed channel lets through) and the quietest 2 ms of the envelope.
   */
  private noiseOf(n: number, pw = this.spectrum(n).pw): number {
    // 1. the channel's spectrum: the median bin is noise as long as the signals fill under half the channel (a
    //    continuous signal, which never lets the envelope fall back to the noise)
    const share = this.chan.half > 0 ? Math.min(1, 2 * this.chan.half / this.rate) : 1;
    const fromFft = Number.isFinite(pw) ? NOISE_K * Math.sqrt(Math.max(pw * share, 1e-6)) : Infinity;
    // 2. the quietest 2 ms of the envelope: a bursty signal's gaps are the noise itself
    const blk = Math.max(64, Math.round(0.002 * this.rate));
    let fromEnv = Infinity;
    const v = new Int16Array(blk);
    for (let s = this.t - n; s + blk <= this.t; s += blk) {
      for (let k = 0; k < blk; k++) v[k] = this.env[(s + k) & (HIST - 1)];
      v.sort();
      fromEnv = Math.min(fromEnv, v[blk >> 1]);
    }
    // each is high only where the other is right (a wide continuous signal, a continuous one): the lower is the noise
    return Math.max(1, Math.min(fromFft, fromEnv));
  }

  /**
   * Read the samples from `start` (absolute) to now with the Analyzer's demodulator: a lock, or why not. While
   * searching (`narrowing`) the channel is measured and narrowed first, and the window filtered again through it.
   */
  private acquire(start: number, narrowing: boolean): { lock: Lock | null; why: string } {
    const n = Math.min(this.t - start, this.aEnv.length);
    const s0 = this.t - n;
    const sp = this.spectrum(n);
    if (narrowing && sp.chan) {
      const c = sp.chan, o = this.chan;
      const moved = (c.half === 0) !== (o.half === 0) || Math.abs(c.fo - o.fo) > 0.25 * Math.max(o.half, c.half) ||
        c.half > 1.33 * o.half || c.half < 0.75 * o.half;
      if (moved) {
        this.setChan(c);
        // the window again through the new filter, from a little before it so the filter has settled
        const warm = Math.max(0, Math.min(2000, HIST - n - 1));
        for (let i = s0 - warm; i < this.t; i++) this.narrow(i);
      }
    }
    for (let k = 0; k < n; k++) { const p = (s0 + k) & (HIST - 1); this.aEnv[k] = this.env[p]; this.aFm[k] = this.fm[p]; }
    const noise = this.noiseOf(n, sp.pw);
    this.noise = noise;
    const top = this.topOf(n), strong = top * Math.pow(10, -DOMINANT_DB / 20);
    const first = this.read(n, s0, noise, Math.max(noise * ON_K, top * 0.08), strong);
    if (first.lock) return first;
    // nothing read: the strongest signal alone, anything more than DOMINANT_DB under it (another transmitter, a hop's
    // image from the far side of the radio's center) taken as no carrier rather than more of the signal
    if (strong < 1.5 * noise * ON_K) return first;
    const second = this.read(n, s0, strong / ON_K, strong, strong, noise);
    return second.lock ? second : first;
  }

  /** The envelope's peak over the window read (its 99.5th percentile, so a spike does not set it). */
  private topOf(n: number): number {
    const srt = this.aEnv.slice(0, n).sort();
    return srt[Math.min(n - 1, Math.floor(n * 0.995))];
  }

  /**
   * One reading of the window in `aEnv` and `aFm` (`n` samples from absolute `s0`): the demodulator told the carrier
   * stands over `floor` (the noise, or more), the lock's carrier taken as up over `onLevel` (an FSK lock's over
   * `fskOn` too: a steady carrier sits near its peak, and the discriminator of anything weaker is not its), its SNR
   * against `noise`.
   */
  private read(n: number, s0: number, floor: number, onLevel: number, fskOn: number, noise = floor): { lock: Lock | null; why: string } {
    // narrowed to the signal, the discriminator is quiet enough to read a smaller shift as FSK
    const o: Overrides = { noise: floor };
    if (this.chan.half > 0) o.fskMin = NARROW_FSK_HZ * 2 * Math.PI * FM_SCALE / this.rate;
    if (this.settings.demod !== 'AUTO') o.mod = this.settings.demod;
    if (this.settings.symRate > 0) o.symUs = 1e6 / this.settings.symRate;
    const a = analyze(this.aEnv, this.aFm, n, this.rate, o);
    // the Analyzer's account of the demodulation in use, in the app's words (commas, not colons)
    const why = whyOf(a, !!o.mod).replace(/: /g, ', ');
    if (!a.runs.length || !a.symUs || !a.frames.length) return { lock: null, why };
    if (!o.mod && why.startsWith('a plain carrier')) return { lock: null, why };
    // FSK held by hand still needs what AUTO reads FSK on: two tones, apart and each held (noise sliced on the
    // discriminator fits a clock now and then, and draws a messy eye)
    if (o.mod === 'FSK' && !a.fskLike) return { lock: null, why: 'FSK, but the frequency does not settle on two tones' };
    const fit = frameFit(a, this.rate);
    const symUs = this.settings.symRate > 0 ? a.symUs : fit.symUs;
    const u = symUs * this.rate / 1e6;
    const rateK = (1e6 / symUs / 1e3).toFixed(1);
    if (fit.runs < FIT_MIN_RUNS) return { lock: null, why: `${a.mod}, ${why}, only ${symbolsWord(fit.runs)} heard so far` };
    if (fit.errPct > FIT_MAX_PCT) return { lock: null, why: `${a.mod}, ${why}, but its runs do not share one symbol length (${fit.errPct.toFixed(0)}% spread)` };
    if (u < MIN_U) return { lock: null, why: `${a.mod} at ${rateK}k symbols a second, too fast for a clock at ${(this.rate / 1e3).toFixed(0)} kHz` };
    if (u > MAX_U) return { lock: null, why: `${a.mod} with ${(symUs / 1e3).toFixed(1)} ms symbols, longer than Live Eye holds` };
    if (this.chan.half > 0 && 1e6 / symUs > RATE_PER_BW * 2 * this.chan.half) {
      return { lock: null, why: `${a.mod} at ${rateK}k symbols a second, faster than the ${(2 * this.chan.half / 1e3).toFixed(0)} kHz signal carries` };
    }
    const fm = a.mod === 'FSK' || a.mod === '4FSK';
    const levels = a.mod === '4FSK' && a.levels4 ? a.levels4.slice().sort((x, y) => x - y) : [a.lo, a.hi];
    const cuts = levels.length === 2 ? [a.cut] : levels.slice(1).map((v, k) => (v + levels[k]) / 2);
    const bits = levels.length === 4 ? 2 : a.coding === 'NRZ' ? 1 : HALF_BIT_CODINGS.includes(a.coding) ? 0.5 : a.baud * a.symUs / 1e6;
    // how strong: the carrier's mean envelope over the noise
    let sum = 0, cnt = 0;
    for (let k = a.from; k < a.to; k++) if (this.aEnv[k] > onLevel) { sum += this.aEnv[k]; cnt++; }
    const snrDb = cnt ? 20 * Math.log10(sum / cnt / noise) : 0;
    return {
      lock: { mod: a.mod, fm, u, levels, cuts, lo: levels[0], hi: levels[levels.length - 1], coding: a.coding, bits, shiftHz: a.shiftHz, why, onLevel: fm ? Math.max(onLevel, fskOn) : onLevel, snrDb, from: s0 + a.from },
      why,
    };
  }

  /** Two readings of one signal: the same stream, modulation and symbol. */
  private static same(a: Lock, b: Lock): boolean { return a.fm === b.fm && a.mod === b.mod && Math.abs(a.u / b.u - 1) < SAME_U; }

  /** How a new reading's symbol stands to the lock's: 1, 2 or 1/2 when it is that within `SAME_U`, else 0. */
  private static ratio(c: Lock, L: Lock): number {
    for (const r of [1, 2, 0.5]) if (Math.abs(c.u / (L.u * r) - 1) < SAME_U) return r;
    return 0;
  }

  /** Acquire while searching; while locked, check the lock still reads the same and follow a change. */
  private check(i: number): void {
    const searching = !this.lock;
    this.nextAcq = i + Math.round((searching ? ACQ_EVERY_S : CHECK_EVERY_S) * this.rate);
    if (this.t - this.from < 0.1 * this.rate) return;
    const r = this.acquire(this.from, searching);
    if (!this.lock) {
      if (!r.lock) { this.why = r.why; this.twice = null; return; }
      // a very fast reading is taken only when it reads the same twice in a row
      if (r.lock.u < TWICE_U && !(this.twice && LiveEye.same(this.twice, r.lock))) {
        this.twice = r.lock;
        this.why = `${r.lock.mod} at ${(this.rate / r.lock.u / 1e3).toFixed(1)}k symbols a second, reading it again to be sure`;
        return;
      }
      this.twice = null;
      this.start(r.lock, i);
      return;
    }
    if (!r.lock) { this.change = 0; return; }
    this.follow(r.lock, i, this.badFrom >= 0);
  }

  /**
   * A 2-level FSK lock whose symbol middles sit on four evenly spaced tones is 4-level data read as two (the
   * Analyzer's look at the window as a whole can miss the middle tones that the clock's middles show plainly): it takes
   * the four, at the same rate, the clock keeping its phase.
   */
  private levelsFollow(i: number): boolean {
    const L = this.lock;
    if (!L || !L.fm || L.levels.length !== 2 || this.state !== 'locked' || this.midN < MIDS_MIN) return false;
    const v = new Float32Array(this.midN);
    for (let k = 0; k < this.midN; k++) v[k] = this.mids[(this.midHead - this.midN + k + MIDS) % MIDS];
    const lv = fourAtMiddles(v);
    if (!lv) return false;
    const hz = (x: number) => x / FM_SCALE * this.rate / (2 * Math.PI);
    this.adopt({
      ...L, mod: '4FSK', levels: lv, cuts: lv.slice(1).map((x, k) => (x + lv[k]) / 2), lo: lv[0], hi: lv[3], coding: 'NRZ', bits: 2,
      shiftHz: hz(lv[3] - lv[0]), why: `four tones ${lv.map(x => (hz(x) / 1e3).toFixed(1)).join(' / ')} kHz at the symbol middles`,
    }, 1, i);
    return true;
  }

  /**
   * A reading while locked. The same signal keeps the clock (its levels follow); one at the same rate with more
   * levels, or at twice or half the rate, is taken at once and the clock keeps its phase. Any other reading replaces
   * a lock only when the clock is `struggling` (its edges went off) or never settled (then once heard twice): a lock
   * that holds, or holds between bursts, is not torn up for a window that read a preamble or a pause differently.
   * Whether the reading was taken.
   */
  private follow(c: Lock, i: number, struggling: boolean): boolean {
    const L = this.lock!;
    if (LiveEye.same(c, L) && c.levels.length === L.levels.length) {
      // the same signal: its levels follow it (a fading or nearer transmitter), the clock keeps running
      this.lock = { ...c, u: L.u };
      this.change = 0;
      return true;
    }
    // paused between bursts, nothing but the same signal is taken: the clock's own edges tell when it is back
    if (this.holdFrom >= 0) { this.change = 0; return false; }
    const r = c.fm === L.fm ? LiveEye.ratio(c, L) : 0;
    if (r === 1 && c.levels.length <= L.levels.length && !struggling) { this.change = 0; return true; }
    if (r) { this.adopt(c, r, i); return true; }
    if (struggling) { this.start(c, i); return true; }
    if (this.wasLocked) { this.change = 0; return false; }
    if (++this.change >= CHANGE_CHECKS) { this.start(c, i); return true; }
    return false;
  }

  /** Lock onto a reading: a fresh clock at its symbol, run over the window just read, the last one's drawing let go. */
  private start(L: Lock, i: number): void {
    this.lock = L; this.why = L.why; this.change = 0; this.holdFrom = -1;
    this.wasLocked = false; this.badFrom = -1; this.relooked = false;
    this.T = L.u; this.lastB = -Infinity;
    this.edges = 0; this.errAvg = 0.5; this.jitN = 0;
    this.clear();
    // the clock starts a symbol before the signal did, and runs over everything heard since (a pause is timed from
    // there until the first edge)
    const s = Math.max(L.from - Math.ceil(L.u), this.t - HIST + Math.ceil(4 * L.u) + 4, this.from);
    this.tb = s + L.u; this.lastEdge = s;
    this.region = this.settled = this.cand = this.regionOf(this.sig(s));
    this.replaying = true;
    for (let j = s; j <= i && this.lock === L; j++) this.step(j);
    this.replaying = false;
  }

  /**
   * The same signal with other levels at the same rate, or at twice or half it (a pager's sync, then its data): the
   * clock keeps its phase and its period follows, the levels are the new reading's.
   */
  private adopt(c: Lock, r: number, i: number): void {
    const L = this.lock!;
    this.lock = { ...c, u: L.u * r };
    this.T = Math.max(this.lock.u * (1 - PULL), Math.min(this.lock.u * (1 + PULL), this.T * r));
    this.why = c.why; this.change = 0; this.badFrom = -1; this.relooked = false; this.holdFrom = -1;
    this.edges = 0; this.errAvg = 0.5; this.jitN = 0;
    this.region = this.settled = this.cand = this.regionOf(this.sig(i));
    this.clear();
  }

  // ---- the clock -----------------------------------------------------------------------------------------------

  private sig(i: number): number { const p = i & (HIST - 1); return this.lock!.fm ? this.fm[p] : this.env[p]; }
  /** The value of the locked stream at a fractional sample. */
  private sigAt(x: number): number { const i = Math.floor(x), f = x - i; const a = this.sig(i), b = this.sig(i + 1); return a + (b - a) * f; }

  private regionOf(x: number): number { const c = this.lock!.cuts; let r = 0; while (r < c.length && x > c[r]) r++; return r; }

  /** One new sample while locked: an edge pulls the clock, a boundary passed queues a trace, a queued one is folded. */
  private step(i: number): void {
    const L = this.lock!, x = this.sig(i);
    const p = i & (HIST - 1);
    const on = this.env[p] > L.onLevel;
    this.scatterOn(i, on);
    // the sliced line, with a little hysteresis (a tenth of the step between levels)
    const raw = this.regionOf(x);
    if (raw !== this.region) {
      const h = (L.hi - L.lo) / (L.levels.length - 1) * 0.1;
      const past = raw > this.region ? x > L.cuts[raw - 1] + h : x < L.cuts[raw] - h;
      if (past) {
        this.region = raw;
        // FSK: the discriminator off the carrier is noise, and as a burst fades out it wanders, so its edges count
        // with the carrier up now and a symbol back
        if (raw !== this.cand) { this.cand = raw; this.candAt = i; this.candOn = !L.fm || (on && this.env[(i - Math.ceil(this.T)) & (HIST - 1)] > L.onLevel); }
      }
    }
    // a level held for 40% of a symbol has settled: the edge is where the line crossed halfway from the last settled
    // level to it (a jump across several levels of 4FSK passes every cut between, and only that crossing is on the
    // symbol boundary)
    if (this.cand !== this.settled && i - this.candAt >= Math.max(1, SETTLE * this.T)) {
      if (this.candOn) this.edge(i, (L.levels[this.settled] + L.levels[this.cand]) / 2, this.cand > this.settled, i - this.candAt + Math.ceil(1.5 * this.T));
      this.settled = this.cand;
    }
    // boundaries passed: each queues the trace around it (a boundary pulled back onto one just passed is not a second)
    while (i >= this.tb) {
      if (this.tb - this.lastB >= 0.5 * this.T) { this.pend.push(this.tb); this.pendT.push(this.T); this.lastB = this.tb; }
      this.tb += this.T;
    }
    while (this.pend.length && i >= this.pend[0] + 1.5 * this.pendT[0] + 1) this.fold(this.pend.shift()!, this.pendT.shift()!);
    // the levels counted on the middles folded (not while the clock replays the window just read: it runs to its end)
    if (this.midDue && !this.replaying) { this.midDue = false; if (this.levelsFollow(i)) return; }
    if (this.edges >= LOCK_EDGES && this.errAvg < LOCK_ERR) this.wasLocked = true;
    // a pause: HOLDING for a lock that was LOCKED (the traces past its last edge let go), otherwise the search goes on
    const gap = Math.max(64 * this.T, 0.05 * this.rate);
    if (i - this.lastEdge > gap) {
      if (!this.wasLocked) {
        this.why = this.edges ? `${L.mod} stopped before the clock settled, its edges ${Math.round(this.errAvg * 100)}% of a symbol off on average` : `${L.mod} stopped before an edge was heard`;
        this.lock = null; this.clear();
        return;
      }
      // the burst's ragged last edges are not the clock going off
      if (this.holdFrom < 0) { this.holdFrom = i; this.dropAfter(this.lastEdge); this.badFrom = -1; this.relooked = false; }
      else if (i - this.holdFrom > HOLD_S * this.rate) { this.lock = null; this.why = 'the signal stopped'; this.clear(); return; }
    } else this.holdFrom = -1;
    // edges going off the clock: what came since is read straight away (a change of mode), and the lock goes when
    // that finds nothing it can follow
    if (this.holdFrom >= 0) { /* paused: no edges to judge by */ }
    else if (this.edges >= LOCK_EDGES && this.errAvg > LOCK_ERR) { if (this.badFrom < 0) this.badFrom = i; }
    else { this.badFrom = -1; this.relooked = false; }
    if (this.badFrom >= 0 && !this.relooked && !this.replaying && i - this.badFrom >= RELOOK_S * this.rate) {
      this.relooked = true;
      const r = this.acquire(this.badFrom, false);
      // a related reading is followed now; another replaces the lock only once its edges are truly lost (a
      // preamble's few long runs push the error up for a moment, then the data pulls it back)
      if (r.lock && this.follow(r.lock, i, this.errAvg > LOSE_ERR)) return;
    }
    if (this.edges >= 32 && this.errAvg > LOSE_ERR && (this.relooked || this.replaying || this.badFrom < 0)) {
      this.why = `the clock would not hold, edges ${Math.round(this.errAvg * 100)}% of a symbol off on average`;
      // the next reading starts where the edges went off: what came before was the signal the clock held
      if (this.badFrom >= 0) this.from = Math.max(this.from, this.badFrom);
      this.nextAcq = Math.min(this.nextAcq, Math.max(i + 1, this.from + Math.round(0.1 * this.rate)));
      this.lock = null; this.clear();
    }
  }

  /**
   * An edge through the level `c`, found within `back` samples before sample `i`: its time between the samples either
   * side, and the clock pulled to it.
   */
  private edge(i: number, c: number, up: boolean, back = Math.ceil(this.T)): void {
    let tc = i;
    const lim = Math.max(2, back);
    for (let j = i - 1; j >= i - lim && j >= this.t - HIST + 1; j--) {
      const a = this.sig(j), b = this.sig(j + 1);
      if (up ? a <= c && b > c : a >= c && b < c) { tc = j + (c - a) / (b - a || 1); break; }
    }
    const T = this.T;
    let e = tc - this.tb;
    e -= Math.round(e / T) * T;
    const kp = this.edges < PULL_IN_EDGES ? KP_ACQ : KP;
    this.tb += kp * e;
    // a rate set by hand holds its period: only the phase follows the edges
    if (this.settings.symRate <= 0) this.T = Math.max(this.lock!.u * (1 - PULL), Math.min(this.lock!.u * (1 + PULL), T + KI * e));
    const r = Math.abs(e) / T;
    this.errAvg += (r - this.errAvg) * (this.edges < PULL_IN_EDGES ? 0.25 : 0.08);
    this.jit[this.jitN++ % this.jit.length] = e / T;
    this.edges++; this.lastEdge = i;
  }

  /** Keep the two symbols around boundary `b` as a trace, when an edge is near enough that it is the signal's. */
  private fold(b: number, T: number): void {
    const L = this.lock;
    if (!L) return;
    const s = b - T / 2;
    if (this.lastEdge < s - 6 * T || s < this.t - HIST + 2) return;
    const mid = b + T / 2;
    // FSK off the carrier is noise: the carrier is up across the whole trace (its two ends and the middle)
    if (L.fm && [s, mid, s + 2 * T].some(x => this.env[Math.round(x) & (HIST - 1)] <= L.onLevel)) return;
    const P = EYE_POINTS, span = L.hi - L.lo || 1, o = this.tHead * P;
    for (let k = 0; k < P; k++) this.traces[o + k] = (this.sigAt(s + k * 2 * T / (P - 1)) - L.lo) / span;
    this.traceAt[this.tHead] = s;
    this.tHead = (this.tHead + 1) % EYE_TRACES; this.tN = Math.min(EYE_TRACES, this.tN + 1);
    // the symbol's middle, for the I/Q view
    const mi = Math.floor(mid), f = mid - mi, p0 = mi & (HIST - 1), p1 = (mi + 1) & (HIST - 1);
    this.symRing[2 * this.symHead] = this.iq[2 * p0] + (this.iq[2 * p1] - this.iq[2 * p0]) * f;
    this.symRing[2 * this.symHead + 1] = this.iq[2 * p0 + 1] + (this.iq[2 * p1 + 1] - this.iq[2 * p0 + 1]) * f;
    this.symHead = (this.symHead + 1) % EYE_SYMS; this.symN = Math.min(EYE_SYMS, this.symN + 1);
    if (L.fm) {
      this.mids[this.midHead] = this.sigAt(mid); this.midHead = (this.midHead + 1) % MIDS; this.midN = Math.min(MIDS, this.midN + 1);
      if (++this.midSince >= MIDS_EVERY && this.midN >= MIDS_MIN) { this.midSince = 0; this.midDue = true; }
    }
  }

  /** Let go of the newest traces that start after sample `s` (the ones folded past a burst's last edge). */
  private dropAfter(s: number): void {
    while (this.tN > 0) {
      const h = (this.tHead - 1 + EYE_TRACES) % EYE_TRACES;
      if (this.traceAt[h] <= s) break;
      this.tHead = h; this.tN--;
    }
  }

  /** The I/Q scatter while searching: samples over the carrier threshold of the last noise measured. */
  private scatter(i: number): void {
    const p = i & (HIST - 1);
    if (this.noise <= 0 || this.env[p] <= this.noise * ON_K || ++this.iqSkip < 4) return;
    this.iqSkip = 0;
    this.iqRing[2 * this.iqHead] = this.iq[2 * p]; this.iqRing[2 * this.iqHead + 1] = this.iq[2 * p + 1];
    this.iqHead = (this.iqHead + 1) % EYE_IQ; this.iqN = Math.min(EYE_IQ, this.iqN + 1);
  }

  /** The I/Q scatter while locked: samples on the carrier, a few a symbol so it spans many symbols. */
  private scatterOn(i: number, on: boolean): void {
    if (!on) return;
    const every = Math.max(1, Math.floor(this.T / 8));
    if (++this.iqSkip < every) return;
    this.iqSkip = 0;
    const p = i & (HIST - 1);
    this.iqRing[2 * this.iqHead] = this.iq[2 * p]; this.iqRing[2 * this.iqHead + 1] = this.iq[2 * p + 1];
    this.iqHead = (this.iqHead + 1) % EYE_IQ; this.iqN = Math.min(EYE_IQ, this.iqN + 1);
  }

  // ---- what the screen reads -----------------------------------------------------------------------------------

  get state(): EyeState {
    if (!this.lock) return 'searching';
    if (this.holdFrom >= 0) return this.wasLocked ? 'holding' : 'searching';
    // LOCKED from under LOCK_ERR, and kept until KEEP_ERR: a few rough edges do not flicker it
    return this.edges >= LOCK_EDGES && this.errAvg < (this.wasLocked ? KEEP_ERR : LOCK_ERR) ? 'locked' : 'searching';
  }

  snapshot(): EyeSnap {
    const L = this.lock, st = this.state, P = EYE_POINTS;
    const traces = new Float32Array(this.tN * P);
    for (let k = 0; k < this.tN; k++) {
      const src = ((this.tHead - this.tN + k + EYE_TRACES) % EYE_TRACES) * P;
      traces.set(this.traces.subarray(src, src + P), k * P);
    }
    // both point sets on one scale (the largest of either), so the symbols' middles sit among the samples
    let m = 1e-9;
    for (let k = 0; k < 2 * this.iqN; k++) m = Math.max(m, Math.abs(this.iqRing[k]));
    for (let k = 0; k < 2 * this.symN; k++) m = Math.max(m, Math.abs(this.symRing[k]));
    const ring = (r: Float32Array, n: number, head: number, size: number) => {
      const out = new Float32Array(2 * n);
      for (let k = 0; k < n; k++) { const s = (head - n + k + size) % size; out[2 * k] = r[2 * s] / m; out[2 * k + 1] = r[2 * s + 1] / m; }
      return out;
    };
    let jr = 0;
    const jn = Math.min(this.jitN, this.jit.length);
    for (let k = 0; k < jn; k++) jr += this.jit[k] * this.jit[k];
    const span = L ? L.hi - L.lo || 1 : 1;
    const pulling = L && st === 'searching';
    const symRate = L && this.T ? this.rate / this.T : 0;
    return {
      state: st,
      why: pulling ? `${L!.why}, pulling in the clock` : st === 'holding' ? `${L!.why}, locked on the last burst, waiting for the signal` : this.lock ? L!.why : this.why,
      mod: L?.mod ?? '', coding: L?.coding ?? '',
      symRate, baud: L ? L.bits * symRate : 0, shiftHz: L?.shiftHz ?? 0,
      jitterPct: jn ? Math.sqrt(jr / jn) * 100 : 0, snrDb: L?.snrDb ?? 0,
      levels: L ? L.levels.map(v => (v - L.lo) / span) : [], cuts: L ? L.cuts.map(v => (v - L.lo) / span) : [],
      points: P, count: this.tN, traces,
      iqCount: this.iqN, iq: ring(this.iqRing, this.iqN, this.iqHead, EYE_IQ),
      symCount: this.symN, sym: ring(this.symRing, this.symN, this.symHead, EYE_SYMS),
      rate: this.rate,
      manual: this.settings.demod !== 'AUTO' || this.settings.symRate > 0, manualRate: this.settings.symRate > 0,
      chanHz: this.chan.half > 0 ? 2 * this.chan.half : 0,
    };
  }
}
