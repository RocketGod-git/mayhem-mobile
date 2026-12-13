/**
 * Live Eye: a continuous eye diagram of the tuned signal, with its I/Q beside it.
 *
 * The Analyzer draws an eye from one captured burst after the fact. This one runs on the stream: the channel's
 * envelope and discriminator (the same two streams the Analyzer reads, from the same Baseband) go into a history
 * ring, and from there:
 *
 *  1. Acquire. Every quarter second the last 0.4 s are read by the Analyzer's own demodulator (`analyze`): which
 *     modulation it is (OOK and ASK read the envelope, FSK and 4FSK the discriminator), the two (or four) levels,
 *     where to slice, and the symbol length fitted over every run. A reading is taken only when its runs agree on
 *     one symbol length (`symbolFit`). A live stream has no quiet look-back before the signal, so the noise level is
 *     measured here (see `noiseOf`) and handed to the demodulator.
 *  2. Track. A clock runs at the fitted symbol length and every edge of the sliced line pulls it: the edge's time
 *     (interpolated between the two samples either side of the cut) against the nearest symbol boundary is the timing
 *     error, which moves the phase (proportional) and the period (integral, held within 3% of the fit). A
 *     zero-crossing clock suits these signals: OOK and FSK bursts have edges on the symbol grid and long rests where
 *     the clock simply runs on.
 *  3. Fold. At every boundary the two symbols around it (from half a symbol before to a symbol and a half after,
 *     resampled to the clock so a trace lines up to a fraction of a sample) are kept, newest last, for the screen to
 *     draw with the older ones fading. The I/Q samples on the carrier, and the one at each symbol's middle, are
 *     kept the same way.
 *
 * LOCKED is a clock whose edges land on it (on average within 15% of a symbol); HOLDING is a lock whose signal has
 * paused (between bursts), kept for 5 s; SEARCHING is everything else, with the measured reason. While locked the
 * acquisition keeps reading: a different modulation or symbol length heard twice in a row re-locks onto it.
 *
 * Twin of the Android core/liveeye/LiveEye.kt and the Apple Sources/MayhemCore/LiveEye/LiveEye.swift.
 */

import { analyze, type Overrides } from '../analyzer/demod.js';
import { symbolFit } from '../analyzer/measure.js';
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
/** A lock whose signal has paused is kept this long, seconds. */
const HOLD_S = 5;
/** The symbol must span this many samples or more (a clock needs a few samples a symbol), and fit a trace in the ring. */
const MIN_U = 3;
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
/** Edges before a lock can be called. */
const LOCK_EDGES = 8;
/** A different reading heard this many checks in a row re-locks. */
const CHANGE_CHECKS = 2;
/** Same symbol within this share. */
const SAME_U = 0.06;
/** Carrier threshold over the noise (10 dB), as the Analyzer's carrier detector rises. */
const ON_K = 3.2;
/** Noise from the channel's spectrum: averaged FFT frames, and the envelope level of noise of unit power per sample. */
const NOISE_FFT = 256, NOISE_FRAMES = 16;
/**
 * The Baseband envelope of complex noise with E|z|^2 = 1 (int8 units) sits at about this level: the envelope is 128
 * times the magnitude, smoothed toward its mean, and the mean magnitude of complex Gaussian noise is sqrt(pi)/2 of
 * its RMS. Checked in the live-eye test against the envelope of real generated noise.
 */
const NOISE_K = 128 * Math.sqrt(Math.PI) / 2;

export interface EyeSettings {
  demod: EyeDemod;
  /** Symbols a second, 0 to fit it. */
  symRate: number;
}

/** What a lock reads: the stream, its levels and cuts, and the clock it started from. */
interface Lock {
  mod: string; fm: boolean; u: number;
  levels: number[]; cuts: number[]; lo: number; hi: number;
  coding: string; baud: number; shiftHz: number; why: string;
  /** Envelope level the carrier is up at (FSK edges count only there). */
  onLevel: number;
  snrDb: number;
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
  /** Whether the settings were picked by hand. */
  manual: boolean;
}

export class LiveEye {
  private readonly env = new Int16Array(HIST);
  private readonly fm = new Int16Array(HIST);
  private readonly iq = new Int8Array(2 * HIST);
  /** Samples pushed so far: the next sample's absolute index. */
  private t = 0;
  /** The first sample an acquisition may read (the last restart). */
  private from = 0;
  private settings: EyeSettings = { demod: 'AUTO', symRate: 0 };
  private lock: Lock | null = null;
  private why = 'listening';
  /** The noise level the last acquisition measured, envelope units (0 before the first). */
  private noise = 0;
  private nextAcq = 0;
  private change = 0;
  private holdFrom = -1;
  // the clock
  private T = 0; private tb = 0; private lastB = -Infinity;
  private edges = 0; private errAvg = 0.5; private lastEdge = -Infinity;
  private region = 0;
  private readonly jit = new Float32Array(64); private jitN = 0;
  /** Boundaries waiting for the samples after them. */
  private pend: number[] = []; private pendT: number[] = [];
  // persistence
  private readonly traces = new Float32Array(EYE_TRACES * EYE_POINTS); private tN = 0; private tHead = 0;
  private readonly iqRing = new Float32Array(2 * EYE_IQ); private iqN = 0; private iqHead = 0; private iqSkip = 0;
  private readonly symRing = new Float32Array(2 * EYE_SYMS); private symN = 0; private symHead = 0;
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

  /** Drop the lock and everything drawn: the signal changed under it (a retune). */
  restart(why = 'listening'): void {
    // what came before belongs to the last signal (or the last settings): the next reading starts from here
    this.from = this.t;
    this.lock = null; this.why = why; this.change = 0; this.holdFrom = -1;
    this.nextAcq = this.t + Math.round(0.1 * this.rate);
    this.clear();
  }

  /** Forget the traces and points drawn so far. */
  clear(): void { this.tN = 0; this.tHead = 0; this.iqN = 0; this.iqHead = 0; this.symN = 0; this.symHead = 0; this.pend = []; this.pendT = []; }

  /** New samples: the envelope, the discriminator and the I/Q (pairs), `n` of each. */
  push(env: Int16Array, fm: Int16Array, iq: Int8Array, n: number): void {
    for (let k = 0; k < n; k++) {
      const i = this.t, p = i & (HIST - 1);
      this.env[p] = env[k]; this.fm[p] = fm[k]; this.iq[2 * p] = iq[2 * k]; this.iq[2 * p + 1] = iq[2 * k + 1];
      this.t++;
      if (this.lock) this.step(i);
      else this.scatter(i);
      if (i >= this.nextAcq) this.check(i);
    }
  }

  // ---- acquisition ---------------------------------------------------------------------------------------------

  /** The noise level in envelope units over the last `n` samples (see `NOISE_K` and the two estimates below). */
  private noiseOf(n: number): number {
    // 1. the channel's spectrum: averaged frames, the median bin is noise as long as the signal fills under half the
    //    channel (a continuous signal, which never lets the envelope fall back to the noise)
    const re = new Float32Array(NOISE_FFT), im = new Float32Array(NOISE_FFT), acc = new Float32Array(NOISE_FFT), w = hann(NOISE_FFT);
    let ww = 0; for (let k = 0; k < NOISE_FFT; k++) ww += w[k] * w[k];
    const frames = Math.min(NOISE_FRAMES, Math.floor(n / NOISE_FFT));
    let fromFft = Infinity;
    if (frames >= 2) {
      const step = Math.floor(n / frames), s0 = this.t - n;
      for (let f = 0; f < frames; f++) {
        for (let k = 0; k < NOISE_FFT; k++) { const p = (s0 + f * step + k) & (HIST - 1); re[k] = this.iq[2 * p] * w[k]; im[k] = this.iq[2 * p + 1] * w[k]; }
        fft(re, im);
        for (let k = 0; k < NOISE_FFT; k++) acc[k] += re[k] * re[k] + im[k] * im[k];
      }
      // the bin at the center holds any DC left by the radio: left out
      const bins = Array.from(acc).filter((_, k) => k !== 0).sort((a, b) => a - b);
      const pw = bins[bins.length >> 1] / frames / ww;
      fromFft = NOISE_K * Math.sqrt(Math.max(pw, 1e-6));
    }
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

  /** Read the last window with the Analyzer's demodulator: a lock, or why not. */
  private acquire(): { lock: Lock | null; why: string } {
    const n = Math.min(this.t - this.from, this.aEnv.length);
    const s0 = this.t - n;
    for (let k = 0; k < n; k++) { const p = (s0 + k) & (HIST - 1); this.aEnv[k] = this.env[p]; this.aFm[k] = this.fm[p]; }
    const noise = this.noiseOf(n);
    this.noise = noise;
    const o: Overrides = { noise };
    if (this.settings.demod !== 'AUTO') o.mod = this.settings.demod;
    if (this.settings.symRate > 0) o.symUs = 1e6 / this.settings.symRate;
    const a = analyze(this.aEnv, this.aFm, n, this.rate, o);
    // the Analyzer's account, in the app's words (commas, not colons)
    const why = a.why.replace(/: /g, ', ');
    if (!a.runs.length || !a.symUs || !a.frames.length) return { lock: null, why };
    if (!o.mod && why.startsWith('a plain carrier')) return { lock: null, why };
    const fit = symbolFit(a, this.rate);
    const u = a.symUs * this.rate / 1e6;
    if (fit.runs < FIT_MIN_RUNS) return { lock: null, why: `${a.mod}, ${why}, only ${fit.runs} whole symbols heard so far` };
    if (fit.errPct > FIT_MAX_PCT) return { lock: null, why: `${a.mod}, ${why}, but its runs do not share one symbol length (${fit.errPct.toFixed(0)}% spread)` };
    if (u < MIN_U) return { lock: null, why: `${a.mod} at ${(1e6 / a.symUs / 1e3).toFixed(1)}k symbols a second, too fast for a clock at ${(this.rate / 1e3).toFixed(0)} kHz` };
    if (u > MAX_U) return { lock: null, why: `${a.mod} with ${(a.symUs / 1e3).toFixed(1)} ms symbols, longer than Live Eye holds` };
    const fm = a.mod === 'FSK' || a.mod === '4FSK';
    const levels = a.mod === '4FSK' && a.levels4 ? a.levels4.slice().sort((x, y) => x - y) : [a.lo, a.hi];
    const cuts = levels.length === 2 ? [a.cut] : levels.slice(1).map((v, k) => (v + levels[k]) / 2);
    // how strong: the carrier's mean envelope over the noise
    let sum = 0, cnt = 0, peak = 0;
    for (let k = a.from; k < a.to; k++) if (this.aEnv[k] > peak) peak = this.aEnv[k];
    const onLevel = Math.max(noise * ON_K, peak * 0.08);
    for (let k = a.from; k < a.to; k++) if (this.aEnv[k] > onLevel) { sum += this.aEnv[k]; cnt++; }
    const snrDb = cnt ? 20 * Math.log10(sum / cnt / noise) : 0;
    return {
      lock: { mod: a.mod, fm, u, levels, cuts, lo: levels[0], hi: levels[levels.length - 1], coding: a.coding, baud: a.baud, shiftHz: a.shiftHz, why, onLevel, snrDb },
      why,
    };
  }

  /** Acquire while searching; while locked, check the lock still reads the same and follow a change. */
  private check(i: number): void {
    const searching = !this.lock;
    this.nextAcq = i + Math.round((searching ? ACQ_EVERY_S : CHECK_EVERY_S) * this.rate);
    if (this.t - this.from < 0.1 * this.rate) return;
    const r = this.acquire();
    if (!this.lock) {
      if (r.lock) this.start(r.lock, i); else this.why = r.why;
      return;
    }
    if (!r.lock) { this.change = 0; return; }
    const L = this.lock, c = r.lock;
    const same = c.fm === L.fm && c.mod === L.mod && Math.abs(c.u / L.u - 1) < SAME_U;
    if (same) {
      // the same signal: its levels follow it (a fading or nearer transmitter), the clock keeps running
      this.lock = { ...c, u: L.u };
      this.change = 0;
    } else if (++this.change >= CHANGE_CHECKS) this.start(c, i);
  }

  /** Lock onto a reading: a fresh clock at its symbol, everything drawn for the last one let go. */
  private start(L: Lock, i: number): void {
    this.lock = L; this.why = L.why; this.change = 0; this.holdFrom = -1;
    this.T = L.u; this.tb = i + L.u; this.lastB = -Infinity;
    this.edges = 0; this.errAvg = 0.5; this.lastEdge = -Infinity; this.jitN = 0;
    this.region = this.regionOf(this.sig(i));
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
        // FSK: the discriminator off the carrier is noise, its edges mean nothing
        if (!L.fm || on) this.edge(i, (L.levels[this.region] + L.levels[raw]) / 2, raw > this.region);
        this.region = raw;
      }
    }
    // boundaries passed: each queues the trace around it (a boundary pulled back onto one just passed is not a second)
    while (i >= this.tb) {
      if (this.tb - this.lastB >= 0.5 * this.T) { this.pend.push(this.tb); this.pendT.push(this.T); this.lastB = this.tb; }
      this.tb += this.T;
    }
    while (this.pend.length && i >= this.pend[0] + 1.5 * this.pendT[0] + 1) this.fold(this.pend.shift()!, this.pendT.shift()!);
    // state
    const gap = Math.max(64 * this.T, 0.05 * this.rate);
    if (i - this.lastEdge > gap) {
      if (this.holdFrom < 0) this.holdFrom = i;
      else if (i - this.holdFrom > HOLD_S * this.rate) { this.lock = null; this.why = 'the signal stopped'; this.clear(); }
    } else this.holdFrom = -1;
    if (this.lock && this.edges >= 32 && this.errAvg > LOSE_ERR) {
      this.why = `the clock would not hold, edges ${Math.round(this.errAvg * 100)}% of a symbol off on average`;
      this.lock = null; this.clear();
    }
  }

  /** An edge at sample `i` through the cut `c`: its time between the samples either side, and the clock pulled to it. */
  private edge(i: number, c: number, up: boolean): void {
    let tc = i;
    const lim = Math.max(2, Math.ceil(this.T));
    for (let j = i - 1; j >= i - lim && j >= this.t - HIST + 1; j--) {
      const a = this.sig(j), b = this.sig(j + 1);
      if (up ? a <= c && b > c : a >= c && b < c) { tc = j + (c - a) / (b - a || 1); break; }
    }
    const T = this.T;
    let e = tc - this.tb;
    e -= Math.round(e / T) * T;
    const kp = this.edges < PULL_IN_EDGES ? KP_ACQ : KP;
    this.tb += kp * e;
    this.T = Math.max(this.lock!.u * (1 - PULL), Math.min(this.lock!.u * (1 + PULL), T + KI * e));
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
    if (L.fm && this.env[Math.round(mid) & (HIST - 1)] <= L.onLevel) return;
    const P = EYE_POINTS, span = L.hi - L.lo || 1, o = this.tHead * P;
    for (let k = 0; k < P; k++) this.traces[o + k] = (this.sigAt(s + k * 2 * T / (P - 1)) - L.lo) / span;
    this.tHead = (this.tHead + 1) % EYE_TRACES; this.tN = Math.min(EYE_TRACES, this.tN + 1);
    // the symbol's middle, for the I/Q view
    const mi = Math.floor(mid), f = mid - mi, p0 = mi & (HIST - 1), p1 = (mi + 1) & (HIST - 1);
    this.symRing[2 * this.symHead] = this.iq[2 * p0] + (this.iq[2 * p1] - this.iq[2 * p0]) * f;
    this.symRing[2 * this.symHead + 1] = this.iq[2 * p0 + 1] + (this.iq[2 * p1 + 1] - this.iq[2 * p0 + 1]) * f;
    this.symHead = (this.symHead + 1) % EYE_SYMS; this.symN = Math.min(EYE_SYMS, this.symN + 1);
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
    if (this.holdFrom >= 0) return 'holding';
    return this.edges >= LOCK_EDGES && this.errAvg < LOCK_ERR ? 'locked' : 'searching';
  }

  snapshot(): EyeSnap {
    const L = this.lock, st = this.state, P = EYE_POINTS;
    const traces = new Float32Array(this.tN * P);
    for (let k = 0; k < this.tN; k++) {
      const src = ((this.tHead - this.tN + k + EYE_TRACES) % EYE_TRACES) * P;
      traces.set(this.traces.subarray(src, src + P), k * P);
    }
    // both point sets on one scale (the largest of either), so the symbols' middles sit among the samples
    let m = 1;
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
    return {
      state: st,
      why: pulling ? `${L!.why}, pulling in the clock` : st === 'holding' ? `${L!.why}, waiting for the signal` : this.lock ? L!.why : this.why,
      mod: L?.mod ?? '', coding: L?.coding ?? '',
      symRate: L && this.T ? this.rate / this.T : 0, baud: L ? L.baud * L.u / this.T : 0, shiftHz: L?.shiftHz ?? 0,
      jitterPct: jn ? Math.sqrt(jr / jn) * 100 : 0, snrDb: L?.snrDb ?? 0,
      levels: L ? L.levels.map(v => (v - L.lo) / span) : [], cuts: L ? L.cuts.map(v => (v - L.lo) / span) : [],
      points: P, count: this.tN, traces,
      iqCount: this.iqN, iq: ring(this.iqRing, this.iqN, this.iqHead, EYE_IQ),
      symCount: this.symN, sym: ring(this.symRing, this.symN, this.symHead, EYE_SYMS),
      rate: this.rate,
      manual: this.settings.demod !== 'AUTO' || this.settings.symRate > 0,
    };
  }
}
