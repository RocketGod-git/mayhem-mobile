/**
 * HFDL receiver: every HFDL channel inside the span decoded at once.
 *
 * The channels are cut out in two steps: channels close together share a group (one oscillator and decimator at the
 * radio's rate for the group), then each channel is mixed down to its carrier (1440 Hz above the assigned frequency),
 * decimated, resampled to 7200 samples a second (4 a symbol) and matched filtered.
 *
 * Each channel watches for the preamble's A sequence sent twice, by the phase steps from symbol to symbol (blind to a
 * carrier off by a few hundred hertz, which a radio's crystal easily is at HF). A burst found is taken whole and worked
 * on as a block: the carrier offset from the steps, then from the two A's in parts and as wholes; the timing; then an
 * adaptive equalizer (half-symbol taps, trained on every known symbol: both A's, M1 once read, M2 and every probe;
 * following the data by its decisions in between, with a phase loop) that undoes the multipath HF brings. M1 says the
 * rate and the slot count; the data symbols become soft bits, then octets (phy.ts), then frames (pdu.ts). A frame
 * whose checks fail is counted and dropped.
 */
import { type Emit, type IqProcessor } from '../core.js';
import { ChannelDecimator, ComplexFirDecimator, lowpassTaps } from '../ham/filters.js';
import {
  A_BITS, A_LEN, CONSTELLATION, PREKEY_LEN, DATA_LEN, HFDL_CARRIER_HZ, HFDL_MODES, HFDL_SYMBOL_RATE, M1_BITS, M2_LEN, M_LEN, PRE_T_CNT,
  SCRAMBLER, T_BITS, T_LEN, bpsk, burstSymbols, hfdlDecodeSoft, type HfdlMode,
} from './phy.js';
import { hfdlAcarsLine, parseHfdlPdu, type HfdlPdu } from './pdu.js';
import { HFDL_TABLE_VERSION, hfdlStationName, maskKhz } from './stations.js';

/** The channel rate the receiver works at: 4 samples a symbol. */
export const HFDL_FS = 7200;
const SPS = 4;
/** Carriers within this of each other share a group (Hz). */
const GROUP_SPAN_HZ = 150_000;
/** Every group works at the radio's rate: at most this many group-samples a second (8 groups at 10 MS/s, 5 at 20). */
const GROUP_BUDGET = 100_000_000, MAX_GROUPS = 8;
/** The preamble watch: how alike the steps must be to the two A's (0 to 1). */
export const HFDL_DETECT = 0.3;

/** Root raised cosine taps (roll-off 0.35, 8 symbols) at SPS, unit energy. */
function rrcTaps(sps: number, span: number, a: number): Float32Array {
  const n = sps * span + 1, h = new Float32Array(n), m = (n - 1) / 2;
  let e = 0;
  for (let i = 0; i < n; i++) {
    const t = (i - m) / sps;
    let v: number;
    if (Math.abs(t) < 1e-9) v = 1 - a + 4 * a / Math.PI;
    else if (Math.abs(Math.abs(t) - 1 / (4 * a)) < 1e-9) v = (a / Math.SQRT2) * ((1 + 2 / Math.PI) * Math.sin(Math.PI / (4 * a)) + (1 - 2 / Math.PI) * Math.cos(Math.PI / (4 * a)));
    else v = (Math.sin(Math.PI * t * (1 - a)) + 4 * a * t * Math.cos(Math.PI * t * (1 + a))) / (Math.PI * t * (1 - (4 * a * t) ** 2));
    h[i] = v; e += v * v;
  }
  const g = 1 / Math.sqrt(e);
  for (let i = 0; i < n; i++) h[i] *= g;
  return h;
}
export const HFDL_RRC = rrcTaps(SPS, 8, 0.35);

/** The A sequence's steps: A[k]·A[k−1], k = 1..126. */
const A_STEP = Float32Array.from({ length: A_LEN - 1 }, (_, i) => bpsk(A_BITS[i + 1]) * bpsk(A_BITS[i]));
const A_SYM = Float32Array.from(A_BITS, bpsk);

/** One burst taken apart. */
export interface HfdlBurst {
  mode: HfdlMode; octets: Uint8Array; snrDb: number; freqErrHz: number;
  /** Probe symbols the equalizer got wrong (of all probes in the burst). */
  probeErrors: number; probes: number;
}

/**
 * A burst from its samples (7200 a second, interleaved re/im): [s0] the sample where A1 starts (to a sample or two),
 * [fHz] the carrier offset known so far. Null when M1 cannot be read or the burst is cut short.
 */
export function demodBurst(y: Float32Array, nSamp: number, s0: number, fHz: number): HfdlBurst | null;
export function demodBurst(y: Float32Array, nSamp: number, s0: number, fHz: number, modeOnly: true): HfdlMode | null;
export function demodBurst(y: Float32Array, nSamp: number, s0: number, fHz: number, modeOnly = false): HfdlBurst | HfdlMode | null {
  const fs = HFDL_FS;
  // the samples derotated by the offset known so far
  const at = (pos: number, f: number): [number, number] => {
    const i = Math.round(pos);
    if (i < 0 || i >= nSamp) return [0, 0];
    const w = -2 * Math.PI * f * i / fs, c = Math.cos(w), s = Math.sin(w);
    return [y[2 * i] * c - y[2 * i + 1] * s, y[2 * i] * s + y[2 * i + 1] * c];
  };
  const corr = (start: number, f: number, from: number, to: number): [number, number] => {
    let r = 0, q = 0;
    for (let k = from; k < to; k++) { const [a, b] = at(start + SPS * k, f); const c = A_SYM[k % A_LEN]; r += a * c; q += b * c; }
    return [r, q];
  };
  // the timing: the sample (of five around s0) where both A's correlate best
  let best = -1, off = s0;
  for (let d = -3; d <= 3; d++) {
    const [r1, q1] = corr(s0 + d, fHz, 0, A_LEN), [r2, q2] = corr(s0 + d, fHz, A_LEN, 2 * A_LEN);
    const v = Math.hypot(r1, q1) + Math.hypot(r2, q2);
    if (v > best) { best = v; off = s0 + d; }
  }
  // the carrier: from the A's in eight parts (the phase from part to part), then from A1 to A2
  let f = fHz;
  {
    const P = 8, L = Math.floor(2 * A_LEN / P), parts: [number, number][] = [];
    for (let p = 0; p < P; p++) parts.push(corr(off, f, p * L, (p + 1) * L));
    let r = 0, q = 0;
    for (let p = 1; p < P; p++) { const [a, b] = parts[p], [c, d] = parts[p - 1]; r += a * c + b * d; q += b * c - a * d; }
    f += Math.atan2(q, r) / (2 * Math.PI * L / HFDL_SYMBOL_RATE);
    const [r1, q1] = corr(off, f, 0, A_LEN), [r2, q2] = corr(off, f, A_LEN, 2 * A_LEN);
    f += Math.atan2(q2 * r1 - r2 * q1, r2 * r1 + q2 * q1) / (2 * Math.PI * A_LEN / HFDL_SYMBOL_RATE);
  }
  const [cr, ci] = corr(off, f, 0, 2 * A_LEN);
  const g2 = (cr * cr + ci * ci) / (2 * A_LEN) ** 2;
  if (!(g2 > 0)) return null;
  // the half-symbol samples from A1's start on
  const NT = 8, TAPS = 2 * NT + 1;
  const half = (m: number): [number, number] => at(off + 2 * m, f);
  const nHalfAvail = Math.floor((nSamp - 1 - off) / 2);
  const w = new Float64Array(2 * TAPS);
  w[2 * NT] = cr / (2 * A_LEN) / g2; w[2 * NT + 1] = -ci / (2 * A_LEN) / g2;
  const ur = new Float64Array(TAPS), ui = new Float64Array(TAPS);
  let theta = 0, nu = 0, errSum = 0, errN = 0;
  const load = (k: number): number => {
    let p = 0;
    for (let i = 0; i < TAPS; i++) { const [a, b] = half(2 * k - NT + i); ur[i] = a; ui[i] = b; p += a * a + b * b; }
    return p;
  };
  /** The equalizer's output for symbol k, turned by the phase loop. */
  const out = (k: number): [number, number, number] => {
    const p = load(k);
    let zr = 0, zi = 0;
    for (let i = 0; i < TAPS; i++) { const a = w[2 * i], b = w[2 * i + 1]; zr += a * ur[i] - b * ui[i]; zi += a * ui[i] + b * ur[i]; }
    const c = Math.cos(theta), s = Math.sin(theta);
    return [zr * c + zi * s, zi * c - zr * s, p];
  };
  /** Learn from symbol k against the reference (rr, ri): the taps (NLMS) and the phase loop. */
  const learn = (zr: number, zi: number, p: number, rr: number, ri: number, mu: number, track: boolean) => {
    const er = rr - zr, ei = ri - zi, c = Math.cos(theta), s = Math.sin(theta);
    const Er = er * c - ei * s, Ei = er * s + ei * c, g = mu / (p + 1e-9);
    for (let i = 0; i < TAPS; i++) { w[2 * i] += g * (Er * ur[i] + Ei * ui[i]); w[2 * i + 1] += g * (Ei * ur[i] - Er * ui[i]); }
    if (track) {
      const e = Math.atan2(zi * rr - zr * ri, zr * rr + zi * ri);
      nu += 0.0005 * e; theta += 0.03 * e;
    }
    theta += nu;
  };
  const train = (k: number, b: number, mu: number, count = true, track = true) => {
    const [zr, zi, p] = out(k), r = bpsk(b);
    if (count) { errSum += (r - zr) ** 2 + zi * zi; errN++; }
    learn(zr, zi, p, r, 0, mu, track);
    return zr * r < 0;
  };
  // A1 and A2, three times over (no phase loop yet): the equalizer settles on the channel. When it cannot follow the
  // A's even then, this was no burst.
  let aErr = 0;
  for (let pass = 0; pass < 3; pass++) for (let k = 0; k < 2 * A_LEN; k++) {
    if (pass === 2) { const [zr, zi] = out(k), r = bpsk(A_BITS[k % A_LEN]); aErr += (r - zr) ** 2 + zi * zi; }
    train(k, A_BITS[k % A_LEN], pass ? 0.02 : 0.05, false, false);
  }
  if (aErr / (2 * A_LEN) > 0.5) return null;
  let k0 = 2 * A_LEN;
  // M1: which of the eight shifts
  if ((k0 + M_LEN + M2_LEN) * 2 + NT >= nHalfAvail) return null;
  const m1 = new Float64Array(M_LEN);
  { const keep = w.slice(); for (let k = 0; k < M_LEN; k++) m1[k] = out(k0 + k)[0]; w.set(keep); }
  let mi = -1, mv = 0, m2 = 0;
  for (let i = 0; i < 8; i++) { let v = 0; for (let k = 0; k < M_LEN; k++) v += m1[k] * bpsk(M1_BITS[i][k]); if (v > mv) { m2 = mv; mv = v; mi = i; } else if (v > m2) m2 = v; }
  // M1 must be clearly one of the eight
  if (mi < 0 || mv < 0.5 * M_LEN || m2 > 0.6 * mv) return null;
  const mode = HFDL_MODES[mi];
  if (modeOnly) return mode;
  if ((burstSymbols(mode)) * 2 + NT >= nHalfAvail) return null;
  for (let k = 0; k < M_LEN; k++) train(k0 + k, M1_BITS[mi][k], 0.02);
  k0 += M_LEN;
  for (let k = 0; k < M2_LEN; k++) train(k0 + k, M1_BITS[mi][k], 0.02);
  k0 += M2_LEN;
  for (let t = 0; t < PRE_T_CNT; t++) for (let k = 0; k < T_LEN; k++) train(k0 + t * T_LEN + k, T_BITS[k], 0.02);
  k0 += PRE_T_CNT * T_LEN;
  // the data, segment by segment, each followed by a probe
  const M = 1 << mode.arity, pts = CONSTELLATION[mode.arity];
  const nData = mode.segs * DATA_LEN;
  const zr = new Float32Array(nData), zi = new Float32Array(nData);
  let probeErrors = 0, probes = 0, d = 0;
  for (let s = 0; s < mode.segs; s++) {
    for (let k = 0; k < DATA_LEN; k++, d++) {
      const [a, b, p] = out(k0 + k), sg = SCRAMBLER[d % 120] ? -1 : 1;
      const xr = a * sg, xi = b * sg;
      let bi = 0, bd = Infinity;
      for (let v = 0; v < M; v++) { const e = (xr - pts[v][0]) ** 2 + (xi - pts[v][1]) ** 2; if (e < bd) { bd = e; bi = v; } }
      zr[d] = xr; zi[d] = xi;
      learn(a, b, p, pts[bi][0] * sg, pts[bi][1] * sg, 0.03, true);
    }
    k0 += DATA_LEN;
    for (let k = 0; k < T_LEN; k++) { probes++; if (train(k0 + k, T_BITS[k], 0.06)) probeErrors++; }
    k0 += T_LEN;
  }
  const sigma2 = Math.max(1e-3, errSum / Math.max(1, errN));
  // soft bits: max-log per bit, > 0 meaning 0
  const soft = new Float32Array(nData * mode.arity);
  for (let i = 0; i < nData; i++) {
    for (let q = 0; q < mode.arity; q++) {
      let d0 = Infinity, d1 = Infinity;
      const bit = mode.arity - 1 - q;
      for (let v = 0; v < M; v++) {
        const e = (zr[i] - pts[v][0]) ** 2 + (zi[i] - pts[v][1]) ** 2;
        if ((v >> bit) & 1) { if (e < d1) d1 = e; } else if (e < d0) d0 = e;
      }
      soft[i * mode.arity + q] = (d1 - d0) / sigma2;
    }
  }
  return { mode, octets: hfdlDecodeSoft(soft, mode), snrDb: Math.round(10 * Math.log10(1 / sigma2)), freqErrHz: f, probeErrors, probes };
}

/**
 * One channel's burst watch over 7200-a-second samples: finds each preamble, waits for the whole burst, hands it to
 * demodBurst. Used by HfdlChannel; tests feed it directly.
 */
export class HfdlReceiver {
  private y = new Float32Array(2 * 65536);
  private amp = new Float32Array(65536);
  private dRe = new Float32Array(65536); private dIm = new Float32Array(65536);
  private mRe = new Float32Array(65536); private mIm = new Float32Array(65536); private mAbs = new Float32Array(65536);
  private psum = new Float64Array(65536);
  private n = 0;
  /** Samples dropped off the front (absolute index of y[0]). */
  private base = 0;
  private peak = { at: -1, v: 0, re: 0, im: 0, first: -1 };
  private pending: { s0: number; f: number; need: number; mode: HfdlMode | null } | null = null;
  /** Bursts found (preambles), and those M1 could be read in. */
  found = 0; read = 0;
  constructor(private readonly onBurst: (b: HfdlBurst | null, atSample: number) => void) {}

  private grow(): void {
    const c = this.amp.length * 2;
    const g = <T extends Float32Array | Float64Array>(a: T, k = 1): T => { const b = new (a.constructor as { new(n: number): T })(c * k); b.set(a); return b; };
    this.y = g(this.y, 2); this.amp = g(this.amp); this.dRe = g(this.dRe); this.dIm = g(this.dIm);
    this.mRe = g(this.mRe); this.mIm = g(this.mIm); this.mAbs = g(this.mAbs); this.psum = g(this.psum);
  }
  /** Keeps the last [keep] samples, dropping the rest. */
  private compact(keep: number): void {
    const drop = this.n - keep; if (drop <= 0) return;
    for (const a of [this.amp, this.dRe, this.dIm, this.mRe, this.mIm, this.mAbs, this.psum]) a.copyWithin(0, drop, this.n);
    this.y.copyWithin(0, 2 * drop, 2 * this.n);
    this.n = keep; this.base += drop;
    if (this.peak.at >= 0) { this.peak.at -= drop; this.peak.first -= drop; }
    if (this.pending) this.pending.s0 -= drop;
  }

  /** Matched-filter samples in (interleaved re/im, [count] of them). */
  push(x: Float32Array, count: number): void {
    const STEP = SPS, L = A_LEN - 1, SPAN = SPS * L, GAP = SPS * A_LEN, HOLD = SPS * (PREKEY_LEN + 2 * A_LEN);
    for (let j = 0; j < count; j++) {
      if (this.n >= this.amp.length) {
        if (!this.pending && this.n > 4 * SPAN + 2 * GAP) this.compact(SPAN + 2 * GAP + 16); else this.grow();
      }
      const n = this.n, re = x[2 * j], im = x[2 * j + 1];
      this.y[2 * n] = re; this.y[2 * n + 1] = im; this.amp[n] = Math.hypot(re, im);
      if (n >= STEP) {
        const pr = this.y[2 * (n - STEP)], pi = this.y[2 * (n - STEP) + 1];
        this.dRe[n] = re * pr + im * pi; this.dIm[n] = im * pr - re * pi;
        this.psum[n] = (n >= 2 * STEP ? this.psum[n - STEP] : 0) + this.amp[n] * this.amp[n - STEP];
      }
      this.n++;
      if (n < SPAN + STEP) continue;
      if (this.pending) this.check();
      // inside a burst nothing else is watched for; while only its M1 is awaited the watch goes on (it may be no burst)
      if (this.pending?.mode) { this.mRe[n] = this.mIm[n] = this.mAbs[n] = 0; continue; }
      // the watch runs on every other sample (half a symbol apart is close enough: the burst's own timing search
      // covers the sample between)
      if (n & 1) continue;
      // the steps of one A ending here
      let r = 0, q = 0;
      for (let k = 0; k < L; k++) { const i = n - SPS * (L - 1 - k), c = A_STEP[k]; r += c * this.dRe[i]; q += c * this.dIm[i]; }
      this.mRe[n] = r; this.mIm[n] = q; this.mAbs[n] = this.psum[n] - this.psum[n - SPAN];
      if (n < SPAN + GAP + STEP) continue;
      // both A's: this one and the one a whole A earlier
      const R = r + this.mRe[n - GAP], Q = q + this.mIm[n - GAP], S = this.mAbs[n] + this.mAbs[n - GAP];
      const v = S > 0 ? Math.hypot(R, Q) / S : 0;
      // each A on its own must look like one too (else the end of A1 alone, half the sum, would do)
      const v2 = this.mAbs[n] > 0 ? Math.hypot(r, q) / this.mAbs[n] : 0, v1 = this.mAbs[n - GAP] > 0 ? Math.hypot(this.mRe[n - GAP], this.mIm[n - GAP]) / this.mAbs[n - GAP] : 0;
      // and A1 and A2 come in at the same power (a burst's first symbols alone can look like anything)
      const pr = this.mAbs[n] / (this.mAbs[n - GAP] + 1e-20);
      if (v > HFDL_DETECT && v1 > 0.7 * HFDL_DETECT && v2 > 0.7 * HFDL_DETECT && pr > 1 / 3 && pr < 3 && v > this.peak.v) this.peak = { at: n, v, re: R, im: Q, first: this.peak.first >= 0 ? this.peak.first : n };
      // a clear peak goes at once; a faint one waits out a prekey and both A's in case the real one is still coming
      // (a prekey's own pattern can look a little like the A's)
      else if (!this.pending && this.peak.at >= 0 && n - this.peak.at > 4 * SPS && (this.peak.v > 0.75 || n - this.peak.first > HOLD)) {
        // the peak is the last sample of A2's last symbol: A1 starts 253 symbols before it
        const f = Math.atan2(this.peak.im, this.peak.re) * HFDL_SYMBOL_RATE / (2 * Math.PI);
        this.found++;
        const s0 = this.peak.at - SPS * (2 * A_LEN - 1);
        this.pending = { s0, f, need: s0 + SPS * (2 * A_LEN + M_LEN + M2_LEN + 12), mode: null };
        this.peak = { at: -1, v: 0, re: 0, im: 0, first: -1 };
      }
    }
  }

  private check(): void {
    const p = this.pending!;
    if (this.n < p.need) return;
    if (!p.mode) {
      // enough for M1: read it to know how long the burst is
      const m = demodBurst(this.y, this.n, p.s0, p.f, true);
      if (!m) { this.pending = null; this.onBurst(null, this.base + p.s0); return; }
      p.mode = m; p.need = p.s0 + SPS * burstSymbols(m) + 64;
      this.peak = { at: -1, v: 0, re: 0, im: 0, first: -1 };
      return;
    }
    const b = demodBurst(this.y, this.n, p.s0, p.f);
    this.pending = null;
    if (b) this.read++;
    this.onBurst(b, this.base + p.s0);
  }
}

/**
 * Mixer and decimator in one pass (the group and channel rates): an oscillator, a third-order CIC in 32-bit integers
 * (the samples scaled and truncated in, wrapping exactly) and a FIR for the last factor of 3 to 6, split as the shared
 * ChannelDecimator splits it. Kept here so the receivers other apps use stay exactly as they are.
 */
class MixDecimator {
  readonly total: number; private readonly cicD: number;
  private readonly fir: ComplexFirDecimator | null;
  private cr = 1; private ci = 0; private readonly dr: number; private readonly di: number;
  private i1r = 0; private i1i = 0; private i2r = 0; private i2i = 0; private i3r = 0; private i3i = 0;
  private c1r = 0; private c1i = 0; private c2r = 0; private c2i = 0; private c3r = 0; private c3i = 0; private ph = 0;
  private readonly scale: number; private readonly gain: number;
  private mid = new Float32Array(0);
  /** [peak]: the largest input magnitude expected. */
  constructor(want: number, offsetHz: number, fsIn: number, peak: number) {
    const [cicD, firD] = ChannelDecimator.split(Math.floor(want));
    this.cicD = cicD; this.total = cicD * firD;
    this.fir = firD > 1 ? new ComplexFirDecimator(lowpassTaps(0.5 / firD, 24 * firD + 1), firD) : null;
    const w = -2 * Math.PI * offsetHz / fsIn; this.dr = Math.cos(w); this.di = Math.sin(w);
    this.scale = Math.max(1e-6, 2 ** 30 / (peak * 1.5 * cicD ** 3));
    this.gain = 1 / (this.scale * cicD ** 3);
  }
  /** Interleaved I/Q in, [n] samples; the decimated samples out (a view, valid until the next call). */
  process(inp: Float32Array, n: number): { out: Float32Array; n: number } {
    const nMid = Math.floor(n / this.cicD) + 2;
    if (this.mid.length < 2 * nMid) this.mid = new Float32Array(2 * nMid);
    const mid = this.mid, D = this.cicD, sc = this.scale, g = this.gain, dr = this.dr, di = this.di;
    let r = this.cr, q = this.ci;
    let i1r = this.i1r, i1i = this.i1i, i2r = this.i2r, i2i = this.i2i, i3r = this.i3r, i3i = this.i3i, ph = this.ph, o = 0;
    for (let k = 0; k < n; k++) {
      const xi = inp[2 * k], xq = inp[2 * k + 1];
      i1r = (i1r + ((xi * r - xq * q) * sc | 0)) | 0; i1i = (i1i + ((xi * q + xq * r) * sc | 0)) | 0;
      const t = r * dr - q * di; q = r * di + q * dr; r = t;
      i2r = (i2r + i1r) | 0; i2i = (i2i + i1i) | 0;
      i3r = (i3r + i2r) | 0; i3i = (i3i + i2i) | 0;
      if (++ph >= D) {
        ph = 0;
        const y1r = (i3r - this.c1r) | 0, y1i = (i3i - this.c1i) | 0; this.c1r = i3r; this.c1i = i3i;
        const y2r = (y1r - this.c2r) | 0, y2i = (y1i - this.c2i) | 0; this.c2r = y1r; this.c2i = y1i;
        const y3r = (y2r - this.c3r) | 0, y3i = (y2i - this.c3i) | 0; this.c3r = y2r; this.c3i = y2i;
        mid[2 * o] = y3r * g; mid[2 * o + 1] = y3i * g; o++;
        // the oscillator kept on the unit circle
        const m = 1.5 - 0.5 * (r * r + q * q); r *= m; q *= m;
      }
    }
    this.cr = r; this.ci = q;
    this.i1r = i1r; this.i1i = i1i; this.i2r = i2r; this.i2i = i2i; this.i3r = i3r; this.i3i = i3i; this.ph = ph;
    if (!this.fir) return { out: mid, n: o };
    return { out: mid, n: this.fir.process(mid, o, mid) };
  }
}

/** One channel: down to its carrier, decimated, resampled to 7200, matched filtered, watched. */
class HfdlChannel {
  private readonly dec: MixDecimator;
  private readonly step: number; private t = 0;
  private hist = new Float32Array(8); private hn = 0;
  private readonly mf = HFDL_RRC; private mfBuf = new Float32Array(2 * HFDL_RRC.length); private mfPos = 0;
  private rs = new Float32Array(0); private mfo = new Float32Array(0);
  readonly rx: HfdlReceiver;
  bursts = 0; frames = 0; bad = 0; squitters = 0; lastMs = 0; snr: number | null = null; gs = -1;

  constructor(readonly khz: number, offsetHz: number, fsIn: number, onBurst: (c: HfdlChannel, b: HfdlBurst | null) => void) {
    this.dec = new MixDecimator(Math.max(1, Math.floor(fsIn / 9600)), offsetHz, fsIn, 182);
    this.step = (fsIn / this.dec.total) / HFDL_FS;
    this.rx = new HfdlReceiver(b => onBurst(this, b));
  }

  push(x: Float32Array, n: number): void {
    const d = this.dec.process(x, n);
    // to 7200 a second: cubic interpolation between the decimated samples
    const cap = Math.ceil(d.n / this.step) + 4;
    if (this.rs.length < 2 * cap) { this.rs = new Float32Array(2 * cap); this.mfo = new Float32Array(2 * cap); }
    let o = 0;
    const h = this.hist;
    for (let k = 0; k < d.n; k++) {
      // the last four input samples, oldest first
      h.copyWithin(0, 2); h[6] = d.out[2 * k]; h[7] = d.out[2 * k + 1]; this.hn++;
      if (this.hn < 4) continue;
      // interpolate at t in [1, 2) between h1 and h2 (one sample behind the newest)
      while (this.t < 1) {
        const u = this.t, c0 = -u * (u - 1) * (u - 2) / 6, c1 = (u + 1) * (u - 1) * (u - 2) / 2, c2 = -(u + 1) * u * (u - 2) / 2, c3 = (u + 1) * u * (u - 1) / 6;
        this.rs[2 * o] = c0 * h[0] + c1 * h[2] + c2 * h[4] + c3 * h[6];
        this.rs[2 * o + 1] = c0 * h[1] + c1 * h[3] + c2 * h[5] + c3 * h[7];
        o++; this.t += this.step;
      }
      this.t -= 1;
    }
    // matched filter
    const mf = this.mf, L = mf.length, buf = this.mfBuf;
    for (let k = 0; k < o; k++) {
      buf[2 * this.mfPos] = this.rs[2 * k]; buf[2 * this.mfPos + 1] = this.rs[2 * k + 1];
      let a = 0, b = 0, p = this.mfPos;
      for (let i = 0; i < L; i++) { a += mf[i] * buf[2 * p]; b += mf[i] * buf[2 * p + 1]; if (--p < 0) p = L - 1; }
      if (++this.mfPos >= L) this.mfPos = 0;
      this.mfo[2 * k] = a; this.mfo[2 * k + 1] = b;
    }
    this.rx.push(this.mfo, o);
  }
}

/** The group oscillator's table: a group sits on a multiple of rate / OSC_LEN (the channels take up the rest). */
const OSC_LEN = 1024, OSC_SCALE = 1 << 13;
const OSC_COS = Int16Array.from({ length: OSC_LEN }, (_, i) => Math.round(Math.cos(2 * Math.PI * i / OSC_LEN) * OSC_SCALE));
const OSC_SIN = Int16Array.from({ length: OSC_LEN }, (_, i) => Math.round(Math.sin(2 * Math.PI * i / OSC_LEN) * OSC_SCALE));
/** The first decimation, in integers at the radio's rate: a third-order CIC by 8. */
const CIC1 = 8;

/**
 * Channels near each other: one oscillator and decimator at the radio's rate, then each channel at the group's rate.
 * The radio's rate is the costly part (every group sees every sample), so it is all integer work: the oscillator a
 * table, the first decimation by 8 a CIC in 32-bit integers (exact, wrapping), the rest in floating point.
 */
class HfdlGroup {
  /** Where the group really sits (Hz from the radio's center): the nearest table step to where it was asked. */
  readonly offsetHz: number;
  private readonly step: number; private ph = 0; private readonly pre: boolean;
  private i1r = 0; private i1i = 0; private i2r = 0; private i2i = 0; private i3r = 0; private i3i = 0;
  private c1r = 0; private c1i = 0; private c2r = 0; private c2i = 0; private c3r = 0; private c3i = 0; private cnt = 0;
  private readonly dec: MixDecimator;
  private mixed = new Float32Array(0);
  readonly chans: HfdlChannel[];
  constructor(offsetHz: number, rate: number, halfHz: number, build: (fs1: number, groupOffHz: number) => HfdlChannel[]) {
    const k = Math.round(offsetHz / rate * OSC_LEN);
    this.step = ((k % OSC_LEN) + OSC_LEN) % OSC_LEN; this.offsetHz = k * rate / OSC_LEN;
    const fs1min = Math.max(24_000, 3 * (halfHz + Math.abs(offsetHz - this.offsetHz) + 2_000));
    this.pre = rate / fs1min >= 4 * CIC1;
    const r1 = this.pre ? rate / CIC1 : rate;
    this.dec = new MixDecimator(Math.max(1, Math.floor(r1 / fs1min)), 0, r1, 182);
    this.chans = build(r1 / this.dec.total, this.offsetHz);
  }
  process(iq: Int8Array): void {
    const n = iq.length >> 1;
    if (this.mixed.length < 2 * n) this.mixed = new Float32Array(2 * n);
    const m = this.mixed, st = this.step, mask = OSC_LEN - 1;
    let ph = this.ph, o = 0;
    if (!this.pre) {
      const g = 1 / OSC_SCALE;
      for (let k = 0; k < n; k++) {
        const xi = iq[2 * k], xq = iq[2 * k + 1], c = OSC_COS[ph], s = OSC_SIN[ph];
        m[2 * k] = (xi * c + xq * s) * g; m[2 * k + 1] = (xq * c - xi * s) * g;
        ph = (ph + st) & mask;
      }
      o = n;
    } else {
      let i1r = this.i1r, i1i = this.i1i, i2r = this.i2r, i2i = this.i2i, i3r = this.i3r, i3i = this.i3i, cnt = this.cnt;
      const g = 1 / (OSC_SCALE * CIC1 * CIC1 * CIC1);
      for (let k = 0; k < n; k++) {
        const xi = iq[2 * k], xq = iq[2 * k + 1], c = OSC_COS[ph], s = OSC_SIN[ph];
        // times e^(-j phase): the group comes down to 0 Hz
        i1r = (i1r + xi * c + xq * s) | 0; i1i = (i1i + xq * c - xi * s) | 0;
        i2r = (i2r + i1r) | 0; i2i = (i2i + i1i) | 0;
        i3r = (i3r + i2r) | 0; i3i = (i3i + i2i) | 0;
        ph = (ph + st) & mask;
        if (++cnt === CIC1) {
          cnt = 0;
          const y1r = (i3r - this.c1r) | 0, y1i = (i3i - this.c1i) | 0; this.c1r = i3r; this.c1i = i3i;
          const y2r = (y1r - this.c2r) | 0, y2i = (y1i - this.c2i) | 0; this.c2r = y1r; this.c2i = y1i;
          const y3r = (y2r - this.c3r) | 0, y3i = (y2i - this.c3i) | 0; this.c3r = y2r; this.c3i = y2i;
          m[2 * o] = y3r * g; m[2 * o + 1] = y3i * g; o++;
        }
      }
      this.i1r = i1r; this.i1i = i1i; this.i2r = i2r; this.i2i = i2i; this.i3r = i3r; this.i3i = i3i; this.cnt = cnt;
    }
    this.ph = ph;
    const d = this.dec.process(m, o);
    for (const c of this.chans) c.push(d.out, d.n);
  }
}

/** A channel's state for the page. */
export interface HfdlChanStat { khz: number; bursts: number; frames: number; bad: number; squitters: number; lastMs: number; snr: number | null; gs: number }

/** Every HFDL channel in the span at once. */
export class HfdlDecoder implements IqProcessor {
  centerHz = 0;
  now: () => number = () => Date.now();
  /** Every burst read and its frame (tests and tools). */
  onPdu: ((khz: number, b: HfdlBurst, pdu: HfdlPdu | null) => void) | null = null;
  private want: number[] = [];
  private key = '';
  private groups: HfdlGroup[] = [];
  private chans: HfdlChannel[] = [];
  /** Aircraft IDs to ICAO addresses, per channel (from logon confirms). */
  private icao = new Map<string, string>();
  private statAt = 0; private samples = 0;
  constructor(private readonly emit: Emit) {}
  /** The frequencies (kHz) to decode, best first (the plan's list); those inside the span are decoded. */
  setChannels(khz: number[]): void { this.want = [...new Set(khz)]; this.key = ''; }
  reset(_rate: number): void { this.key = ''; this.groups = []; this.chans = []; this.icao.clear(); }
  channels(): number[] { return this.chans.map(c => c.khz); }
  stats(): HfdlChanStat[] { return this.chans.map(c => ({ khz: c.khz, bursts: c.bursts, frames: c.frames, bad: c.bad, squitters: c.squitters, lastMs: c.lastMs, snr: c.snr, gs: c.gs })); }

  onIq(iq: Int8Array, rate: number): void {
    const key = `${this.centerHz}|${rate}|${this.want.join(',')}`;
    if (key !== this.key) this.layout(key, rate);
    for (const g of this.groups) g.process(iq);
    this.samples += iq.length >> 1;
    if (this.samples - this.statAt >= rate) { this.statAt = this.samples; this.emit({ type: 'hfdlstat', chans: this.stats(), centerHz: this.centerHz, rate }); }
  }

  private layout(key: string, rate: number): void {
    this.key = key;
    const half = rate * 0.45;
    // carrier offsets of the channels inside the span, clear of the DC
    const list = this.want.map(k => ({ khz: k, off: k * 1000 + HFDL_CARRIER_HZ - this.centerHz }))
      .filter(c => Math.abs(c.off) + 1_500 < half && Math.abs(c.off) > 1_500 + 500).sort((a, b) => a.off - b.off);
    const groups: { off: number[]; khz: number[] }[] = [];
    for (const c of list) {
      const g = groups[groups.length - 1];
      if (g && c.off - g.off[0] <= GROUP_SPAN_HZ) { g.off.push(c.off); g.khz.push(c.khz); } else groups.push({ off: [c.off], khz: [c.khz] });
    }
    // the groups holding the best channels first (the plan's list is best first), as many as the budget allows
    const rank = (g: { khz: number[] }) => Math.min(...g.khz.map(k => this.want.indexOf(k)));
    groups.sort((a, b) => rank(a) - rank(b)).splice(Math.max(2, Math.min(MAX_GROUPS, Math.floor(GROUP_BUDGET / rate))));
    this.chans = []; this.groups = [];
    for (const g of groups) {
      const mid = (g.off[0] + g.off[g.off.length - 1]) / 2, hw = (g.off[g.off.length - 1] - g.off[0]) / 2 + 1_500;
      this.groups.push(new HfdlGroup(mid, rate, hw, (fs1, at) => g.khz.map((k, i) => new HfdlChannel(k, g.off[i] - at, fs1, (c, b) => this.burst(c, b)))));
    }
    this.chans = this.groups.flatMap(g => g.chans).sort((a, b) => a.khz - b.khz);
    this.emit({ type: 'log', line: this.chans.length ? `HFDL: decoding ${this.chans.map(c => (c.khz / 1000).toFixed(3)).join(', ')} MHz` : 'HFDL: no HFDL channel inside this span' });
  }

  private burst(c: HfdlChannel, b: HfdlBurst | null): void {
    const mhz = (c.khz / 1000).toFixed(3);
    c.bursts++;
    if (!b) return;
    const pdu = parseHfdlPdu(b.octets);
    this.onPdu?.(c.khz, b, pdu);
    if (!pdu) { c.bad++; this.emit({ type: 'log', line: `HFDL ${mhz}: a ${b.mode.bps} bps burst failed its frame check (${b.probeErrors}/${b.probes} probe symbols wrong, ${b.snrDb} dB)` }); return; }
    c.frames++; c.lastMs = this.now(); c.snr = b.snrDb;
    const snr = `${b.snrDb >= 0 ? '+' : ''}${b.snrDb} dB`;
    if (pdu.kind === 'spdu') {
      c.squitters++; c.gs = pdu.gs;
      const st = pdu.stations.map(s => ({ id: s.id, mask: s.mask, khz: pdu.tableVersion === HFDL_TABLE_VERSION ? maskKhz(s.id, s.mask) : [] }));
      this.emit({ type: 'hfdlsq', gs: pdu.gs, khz: c.khz, tableVersion: pdu.tableVersion, stations: st, ms: c.lastMs });
      const own = st[0]?.khz ?? [];
      this.emit({ type: 'log', line: `HFDL ${mhz}: squitter from ${hfdlStationName(pdu.gs)}${own.length ? `, in use ${own.map(k => (k / 1000).toFixed(3)).join(' ')}` : ''} · ${snr}` });
      return;
    }
    if (!pdu.down) c.gs = pdu.gs;
    for (const l of pdu.lpdus) {
      const key = `${c.khz}|${l.ac}`;
      if (l.acId !== undefined && l.icao) this.icao.set(`${c.khz}|${l.acId}`, l.icao);
      const icao = l.icao ?? this.icao.get(key) ?? '';
      const who = `${pdu.down ? `aircraft ${l.ac}${icao ? ` (${icao})` : ''} → ${hfdlStationName(pdu.gs)}` : `${hfdlStationName(pdu.gs)} → aircraft ${l.ac}${icao ? ` (${icao})` : ''}`}`;
      const n = l.net;
      if (n?.acars) {
        const line = hfdlAcarsLine(mhz, pdu.down, n.acars);
        if (line) { this.emit({ type: 'packet', line }); this.emit({ type: 'log', line: `HFDL ${mhz}: ${who} · ACARS · ${b.mode.bps} bps · ${snr}` }); continue; }
      }
      if (n?.pos || n?.flight) this.emit({ type: 'hfdlpos', khz: c.khz, flight: n.flight ?? '', icao, lat: n.pos?.lat ?? null, lon: n.pos?.lon ?? null, ms: c.lastMs, gs: pdu.gs });
      const what = n ? `${n.name}${n.flight ? ` ${n.flight}` : ''}${n.pos ? ` at ${n.pos.lat.toFixed(2)}, ${n.pos.lon.toFixed(2)}` : ''}` : `${l.name}${l.icao ? ` ${l.icao}` : ''}`;
      this.emit({ type: 'log', line: `HFDL ${mhz} ${pdu.down ? '↓' : '↑'} ${who} · ${what} · ${b.mode.bps} bps · ${snr}` });
    }
    if (pdu.badLpdus) this.emit({ type: 'log', line: `HFDL ${mhz}: ${pdu.badLpdus} LPDU${pdu.badLpdus === 1 ? '' : 's'} failed the frame check` });
  }
}
