/**
 * 802.11a/g legacy OFDM receiver (20 MHz channel, 20 Msps): the preamble detector (the short training field repeats
 * every 16 samples), timing from the end of the long training field's 64-lag coherence plateau, CFO from both
 * training fields, the channel from the two long symbols, L-SIG, the K=7 Viterbi with puncturing, the deinterleaver
 * and the descrambler seeded from SERVICE. Data at 6 to 54 Mbps is read in full; 802.11n frames are recognized by
 * their QBPSK HT-SIG and only their MCS, width and length are read.
 *
 * Samples come as separate real and imaginary Float32Arrays holding one burst.
 */
import { fcsOk } from './mac.js';

// ---- the long training field in frequency (bins -26..26)
const LTF_L = [1, 1, -1, -1, 1, 1, -1, 1, -1, 1, 1, 1, 1, 1, 1, -1, -1, 1, 1, -1, 1, -1, 1, 1, 1, 1, 0,
  1, -1, -1, 1, 1, -1, 1, -1, 1, -1, -1, -1, -1, -1, 1, 1, -1, -1, 1, -1, 1, -1, 1, 1, 1, 1];
export const LTF_F = new Float32Array(64);
for (let i = 0; i < 53; i++) LTF_F[(i - 26 + 64) % 64] = LTF_L[i];

export const PILOT_K = [-21, -7, 7, 21];
export const DATA_K: number[] = [];
for (let k = -26; k <= 26; k++) if (k !== 0 && !PILOT_K.includes(k)) DATA_K.push(k);
const DATA_BIN = DATA_K.map(k => (k + 64) % 64), PILOT_BIN = PILOT_K.map(k => (k + 64) % 64);

/** The 802.11 scrambler sequence x^7 + x^4 + 1 from a seed (bit 0 = x1). */
export function scramblerSeq(seed: number, n: number): Uint8Array {
  let reg = seed & 0x7F;
  const out = new Uint8Array(n);
  for (let i = 0; i < n; i++) {
    const b = ((reg >> 3) ^ (reg >> 6)) & 1;
    out[i] = b;
    reg = ((reg << 1) | b) & 0x7F;
  }
  return out;
}
/** Pilot polarity p0..p126. */
export const POLARITY = Int8Array.from(scramblerSeq(0x7F, 127), b => 1 - 2 * b);

/** rate bits -> [Mbps, bits per subcarrier, puncture (0 = 1/2, 1 = 3/4, 2 = 2/3), data bits per symbol] */
export const RATES: Record<number, [number, number, number, number]> = {
  0b1101: [6, 1, 0, 24], 0b1111: [9, 1, 1, 36], 0b0101: [12, 2, 0, 48], 0b0111: [18, 2, 1, 72],
  0b1001: [24, 4, 0, 96], 0b1011: [36, 4, 1, 144], 0b0001: [48, 6, 2, 192], 0b0011: [54, 6, 1, 216],
};

// ---- convolutional code K=7, g0=133, g1=171 (octal)
const G0 = 0o133, G1 = 0o171;
const parity = (v: number): number => { v ^= v >> 4; v ^= v >> 2; v ^= v >> 1; return v & 1; };
/** encoder output for (state, bit): bit 0 = g0, bit 1 = g1 */
export const CONV_OUT = new Uint8Array(128);
for (let st = 0; st < 64; st++) for (let b = 0; b < 2; b++) { const reg = b << 6 | st; CONV_OUT[st << 1 | b] = parity(reg & G0) | parity(reg & G1) << 1; }
export const convNext = (st: number, b: number): number => (b << 6 | st) >> 1;

// predecessor tables: state s has predecessors p0 = (s & 31) << 1 and p0 | 1, both by input bit s >> 5
const VA0 = new Float32Array(64), VB0 = new Float32Array(64), VA1 = new Float32Array(64), VB1 = new Float32Array(64);
for (let s = 0; s < 64; s++) {
  const b = s >> 5, p0 = (s & 31) << 1, p1 = p0 | 1;
  const o0 = CONV_OUT[p0 << 1 | b], o1 = CONV_OUT[p1 << 1 | b];
  VA0[s] = 2 * (o0 & 1) - 1; VB0[s] = 2 * (o0 >> 1) - 1; VA1[s] = 2 * (o1 & 1) - 1; VB1[s] = 2 * (o1 >> 1) - 1;
}
let vChoice = new Uint8Array(64 * 4096);
let vMetric = new Float64Array(64), vNext = new Float64Array(64);
/** Soft-decision Viterbi (positive soft value = 1), n decoded bits from n pairs. */
export function viterbi(la: Float32Array, lb: Float32Array, n: number): Uint8Array {
  if (vChoice.length < n * 64) vChoice = new Uint8Array(n * 64 * 2);
  let m = vMetric, nx = vNext;
  m.fill(-1e9); m[0] = 0;
  for (let t = 0; t < n; t++) {
    const a = la[t], b = lb[t], base = t * 64;
    for (let s = 0; s < 64; s++) {
      const p0 = (s & 31) << 1;
      const m0 = m[p0] + VA0[s] * a + VB0[s] * b, m1 = m[p0 | 1] + VA1[s] * a + VB1[s] * b;
      if (m1 > m0) { nx[s] = m1; vChoice[base + s] = 1; } else { nx[s] = m0; vChoice[base + s] = 0; }
    }
    const tmp = m; m = nx; nx = tmp;
  }
  vMetric = m; vNext = nx;
  let s = 0, best = -Infinity;
  for (let k = 0; k < 64; k++) if (m[k] > best) { best = m[k]; s = k; }
  const bits = new Uint8Array(n);
  for (let t = n - 1; t >= 0; t--) {
    bits[t] = s >> 5;
    s = ((s & 31) << 1) | vChoice[t * 64 + s];
  }
  return bits;
}

const permCache = new Map<number, Int32Array>();
/** perm[k] = where coded bit k (before interleaving) sits in the received symbol. */
export function interleavePerm(ncbps: number, nbpsc: number): Int32Array {
  const key = ncbps * 8 + nbpsc;
  let p = permCache.get(key);
  if (p) return p;
  p = new Int32Array(ncbps);
  const s = Math.max(nbpsc >> 1, 1);
  for (let k = 0; k < ncbps; k++) {
    const i = (ncbps / 16) * (k % 16) + Math.floor(k / 16);
    p[k] = s * Math.floor(i / s) + (i + ncbps - Math.floor(16 * i / ncbps)) % s;
  }
  permCache.set(key, p);
  return p;
}

// ---- 64-point FFT
const FFT_N = 64;
const REV = new Uint8Array(FFT_N);
for (let i = 0; i < FFT_N; i++) { let r = 0; for (let b = 0; b < 6; b++) r |= ((i >> b) & 1) << (5 - b); REV[i] = r; }
const TW_RE = new Float64Array(32), TW_IM = new Float64Array(32);
for (let i = 0; i < 32; i++) { TW_RE[i] = Math.cos(-2 * Math.PI * i / 64); TW_IM[i] = Math.sin(-2 * Math.PI * i / 64); }
/** In-place forward FFT of 64 points. */
export function fft64(re: Float64Array, im: Float64Array): void {
  for (let i = 0; i < FFT_N; i++) { const j = REV[i]; if (j > i) { let t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; } }
  for (let size = 2; size <= FFT_N; size <<= 1) {
    const half = size >> 1, step = FFT_N / size;
    for (let st = 0; st < FFT_N; st += size) {
      for (let k = 0; k < half; k++) {
        const wr = TW_RE[k * step], wi = TW_IM[k * step], a = st + k, b = a + half;
        const xr = re[b] * wr - im[b] * wi, xi = re[b] * wi + im[b] * wr;
        re[b] = re[a] - xr; im[b] = im[a] - xi; re[a] += xr; im[a] += xi;
      }
    }
  }
}

export interface OfdmFrame {
  /** burst-relative start of the preamble */
  start: number;
  lsigOk: boolean;
  snrDb: number;
  rate?: number;
  length?: number;
  ht?: boolean;
  mcs?: number;
  bw40?: boolean;
  htLength?: number;
  psdu?: Uint8Array;
  fcsOk?: boolean;
  /** CFO in Hz at 20 Msps */
  cfoHz?: number;
  /** burst-relative sample just after the frame */
  end: number;
}

/**
 * OFDM preambles in re/im between from and to: runs of the lag-16 autocorrelation over 48 samples above 0.75 for more
 * than 90 samples, at a power above minPower (mean |x|^2 over 64 samples).
 */
export function ofdmDetect(re: Float32Array, im: Float32Array, from: number, to: number, minPower: number): number[] {
  const L = 48, out: number[] = [];
  to = Math.min(to, re.length - 16 - L);
  if (to <= from) return out;
  let pr = 0, pi = 0, r = 0, pw = 0;
  // windows start at n: P = sum x[n+16+k] conj(x[n+k]), R = sum |x[n+16+k]|^2, power = mean |x|^2 over n-32..n+32 (as 'same')
  for (let k = 0; k < L; k++) {
    const n = from + k;
    pr += re[n + 16] * re[n] + im[n + 16] * im[n]; pi += im[n + 16] * re[n] - re[n + 16] * im[n]; r += re[n + 16] * re[n + 16] + im[n + 16] * im[n + 16];
  }
  const pwAt = (n: number): number => { const a = re[n], b = im[n]; return a * a + b * b; };
  const p0 = Math.max(0, from - 32);
  for (let n = p0; n < Math.min(re.length, from + 32); n++) pw += pwAt(n);
  let run = 0, runStart = 0, skipTo = -1;
  const thr2 = 0.75 * 0.75, minSum = minPower * 64;
  for (let n = from; n < to; n++) {
    if (n >= skipTo) {
      const good = (pr * pr + pi * pi) > thr2 * r * r && pw > minSum;
      if (good) { if (!run) runStart = n; run++; }
      else if (run) {
        if (run > 90) out.push(runStart);
        skipTo = n + 400; run = 0;
      }
    }
    // slide the windows by one
    const a = n, b = n + L;
    pr += re[b + 16] * re[b] + im[b + 16] * im[b] - (re[a + 16] * re[a] + im[a + 16] * im[a]);
    pi += im[b + 16] * re[b] - re[b + 16] * im[b] - (im[a + 16] * re[a] - re[a + 16] * im[a]);
    r += re[b + 16] * re[b + 16] + im[b + 16] * im[b + 16] - (re[a + 16] * re[a + 16] + im[a + 16] * im[a + 16]);
    if (n + 32 < re.length) pw += pwAt(n + 32);
    if (n - 32 >= 0) pw -= pwAt(n - 32);
  }
  if (run > 90) out.push(runStart);
  return out;
}

const SYM_RE = new Float64Array(64), SYM_IM = new Float64Array(64);

/** One OFDM receiver pass over a burst. */
export class OfdmRx {
  private hRe = new Float64Array(64);
  private hIm = new Float64Array(64);
  private cfo = 0;
  /** data subcarriers of the last symbol, equalized and pilot-corrected */
  readonly dRe = new Float32Array(48);
  readonly dIm = new Float32Array(48);
  constructor(private readonly re: Float32Array, private readonly im: Float32Array) {}

  /** Demodulates the symbol whose guard interval starts at `start`; false when it runs off the burst. */
  private symbol(start: number, pidx: number): boolean {
    const re = this.re, im = this.im;
    if (start + 80 > re.length) return false;
    const n0 = start + 16;
    let cr = Math.cos(-this.cfo * n0), ci = Math.sin(-this.cfo * n0);
    const sr = Math.cos(-this.cfo), si = Math.sin(-this.cfo);
    for (let k = 0; k < 64; k++) {
      const a = re[n0 + k], b = im[n0 + k];
      SYM_RE[k] = a * cr - b * ci; SYM_IM[k] = a * ci + b * cr;
      const t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t;
    }
    fft64(SYM_RE, SYM_IM);
    // equalize, then remove the common phase the pilots show
    const pol = POLARITY[pidx % 127];
    let accR = 0, accI = 0;
    for (let p = 0; p < 4; p++) {
      const bin = PILOT_BIN[p], e = (p === 3 ? -1 : 1) * pol;
      const [yr, yi] = this.eq(bin);
      accR += yr * e; accI += yi * e;
    }
    const mag = Math.hypot(accR, accI) || 1, pr = accR / mag, pi = -accI / mag;
    for (let d = 0; d < 48; d++) {
      const [yr, yi] = this.eq(DATA_BIN[d]);
      this.dRe[d] = yr * pr - yi * pi; this.dIm[d] = yr * pi + yi * pr;
    }
    return true;
  }
  private eq(bin: number): [number, number] {
    const hr = this.hRe[bin], hi = this.hIm[bin], d = hr * hr + hi * hi || 1e-12;
    const yr = SYM_RE[bin], yi = SYM_IM[bin];
    return [(yr * hr + yi * hi) / d, (yi * hr - yr * hi) / d];
  }

  frame(s: number): OfdmFrame | null {
    const re = this.re, im = this.im;
    if (s + 700 > re.length) return null;
    // coarse CFO from the short training field (lag 16)
    let ar = 0, ai = 0;
    for (let n = s + 32; n < s + 144; n++) { ar += re[n] * re[n - 16] + im[n] * im[n - 16]; ai += im[n] * re[n - 16] - re[n] * im[n - 16]; }
    let cfo = Math.atan2(ai, ar) / 16;
    // timing: coherence between x[i..i+64] and x[i+64..i+128]; the plateau's end is the first long symbol
    const cs = new Float32Array(360);
    let top = 0;
    for (let i = 0; i < 360; i++) {
      const o = s + 60 + i;
      let vr = 0, vi = 0, ea = 0, eb = 0;
      for (let k = 0; k < 64; k++) {
        const xr = re[o + k], xi = im[o + k], yr = re[o + 64 + k], yi = im[o + 64 + k];
        vr += xr * yr + xi * yi; vi += xr * yi - xi * yr; ea += xr * xr + xi * xi; eb += yr * yr + yi * yi;
      }
      const c = Math.hypot(vr, vi) / (Math.sqrt(ea * eb) + 1e-9);
      cs[i] = c; if (c > top) top = c;
    }
    let last = 0;
    for (let i = 0; i < 360; i++) if (cs[i] > 0.97 * top) last = i;
    const l1 = s + 60 + last - 4;
    if (l1 + 128 + 80 > re.length) return null;
    // fine CFO from the two long symbols
    ar = 0; ai = 0;
    for (let k = 0; k < 64; k++) { const a = l1 + k, b = a + 64; ar += re[b] * re[a] + im[b] * im[a]; ai += im[b] * re[a] - re[b] * im[a]; }
    const c64 = Math.cos(-cfo * 64), s64 = Math.sin(-cfo * 64);
    cfo += Math.atan2(ar * s64 + ai * c64, ar * c64 - ai * s64) / 64;
    this.cfo = cfo;
    // channel estimate: the mean of both long symbols over the known LTF
    const tR = new Float64Array(64), tI = new Float64Array(64), uR = new Float64Array(64), uI = new Float64Array(64);
    for (let k = 0; k < 64; k++) {
      for (const [n, R, I] of [[l1 + k, tR, tI], [l1 + 64 + k, uR, uI]] as [number, Float64Array, Float64Array][]) {
        const c = Math.cos(-cfo * n), sn = Math.sin(-cfo * n);
        R[k] = re[n] * c - im[n] * sn; I[k] = re[n] * sn + im[n] * c;
      }
    }
    fft64(tR, tI); fft64(uR, uI);
    for (let k = 0; k < 64; k++) {
      const l = LTF_F[k];
      if (l === 0) { this.hRe[k] = 1; this.hIm[k] = 0; continue; }
      this.hRe[k] = (tR[k] + uR[k]) / 2 / l; this.hIm[k] = (tI[k] + uI[k]) / 2 / l;
    }
    const sig = l1 + 128;
    if (!this.symbol(sig, 0)) return null;
    // SNR from the BPSK SIGNAL symbol
    let ps = 0, pe = 0;
    for (let d = 0; d < 48; d++) { const r = this.dRe[d], q = this.dIm[d]; ps += r * r + q * q; pe += (Math.abs(r) - 1) ** 2 + q * q; }
    const snrDb = Math.round(10 * Math.log10(ps / Math.max(1e-9, pe)) * 10) / 10;
    const perm48 = interleavePerm(48, 1);
    const la = new Float32Array(24), lb = new Float32Array(24);
    for (let k = 0; k < 24; k++) { la[k] = this.dRe[perm48[2 * k]]; lb[k] = this.dRe[perm48[2 * k + 1]]; }
    const bits = viterbi(la, lb, 24);
    const rateBits = bits[0] << 3 | bits[1] << 2 | bits[2] << 1 | bits[3];
    let length = 0, par = 0;
    for (let i = 0; i < 12; i++) length |= bits[5 + i] << i;
    for (let i = 0; i < 18; i++) par ^= bits[i];
    const cfoHz = cfo * 20e6 / (2 * Math.PI);
    const info: OfdmFrame = { start: s, lsigOk: par === 0 && rateBits in RATES, snrDb, cfoHz, end: sig + 80 };
    if (!info.lsigOk) return info;
    const [mbps, nbpsc, punct, ndbps] = RATES[rateBits];
    info.rate = mbps; info.length = length;
    // the next symbol: QBPSK (energy on Q) means an HT-SIG follows
    if (this.symbol(sig + 80, 1)) {
      let sq = 0, si = 0;
      for (let d = 0; d < 48; d++) { si += Math.abs(this.dRe[d]); sq += Math.abs(this.dIm[d]); }
      info.ht = sq > 1.5 * si;
    }
    // legacy L-SIG length covers the whole HT frame: either way the frame ends here
    info.end = sig + 80 * (1 + Math.ceil((16 + 8 * length + 6) / ndbps));
    if (info.ht) {
      const ha = new Float32Array(48), hb = new Float32Array(48);
      for (let i = 0; i < 2; i++) {
        if (!this.symbol(sig + 80 * (1 + i), 1 + i)) return info;
        for (let k = 0; k < 24; k++) { ha[24 * i + k] = this.dIm[perm48[2 * k]]; hb[24 * i + k] = this.dIm[perm48[2 * k + 1]]; }
      }
      const h = viterbi(ha, hb, 48);
      let mcs = 0, htLen = 0;
      for (let i = 0; i < 7; i++) mcs |= h[i] << i;
      for (let i = 0; i < 16; i++) htLen |= h[8 + i] << i;
      info.mcs = mcs; info.bw40 = !!h[7]; info.htLength = htLen;
      return info;
    }
    if (length < 14 || length > 2400) return info;
    const ncbps = 48 * nbpsc;
    const nsym = Math.ceil((16 + 8 * length + 6) / ndbps);
    const perm = interleavePerm(ncbps, nbpsc);
    const soft = new Float32Array(nsym * ncbps);
    const sb = new Float32Array(ncbps);
    for (let k = 0; k < nsym; k++) {
      if (!this.symbol(sig + 80 * (k + 1), k + 1)) return info;
      demap(this.dRe, this.dIm, nbpsc, sb);
      const o = k * ncbps;
      for (let j = 0; j < ncbps; j++) soft[o + j] = sb[perm[j]];
    }
    const nbits = nsym * ndbps;
    const [da, db] = depuncture(soft, punct, nbits);
    const dec = viterbi(da, db, nbits);
    // descramble, seeded from the first 7 SERVICE bits (zeros before scrambling)
    let reg = 0;
    for (let i = 0; i < 7; i++) reg |= dec[i] << (6 - i); // reg bit 0 = the most recent bit
    // reg here holds x1..x7 as bits 0..6, with x1 the newest: dec[6] at bit 0
    const psdu = new Uint8Array(length);
    for (let i = 7; i < 16 + 8 * length; i++) {
      const sbit = ((reg >> 3) ^ (reg >> 6)) & 1;
      const v = dec[i] ^ sbit;
      reg = ((reg << 1) | sbit) & 0x7F;
      if (i >= 16) { const j = i - 16; psdu[j >> 3] |= v << (j & 7); }
    }
    info.psdu = psdu;
    info.fcsOk = fcsOk(psdu);
    return info;
  }
}

/** Soft bits (positive = 1), b0..b(n-1) per subcarrier. */
function demap(I: Float32Array, Q: Float32Array, nbpsc: number, out: Float32Array): void {
  for (let d = 0; d < 48; d++) {
    const i = I[d], q = Q[d];
    if (nbpsc === 1) out[d] = i;
    else if (nbpsc === 2) { out[2 * d] = i * Math.SQRT2; out[2 * d + 1] = q * Math.SQRT2; }
    else if (nbpsc === 4) {
      const a = i * 3.1622776601683795, b = q * 3.1622776601683795, o = 4 * d;
      out[o] = a; out[o + 1] = 2 - Math.abs(a); out[o + 2] = b; out[o + 3] = 2 - Math.abs(b);
    } else {
      const a = i * 6.48074069840786, b = q * 6.48074069840786, o = 6 * d;
      out[o] = a; out[o + 1] = 4 - Math.abs(a); out[o + 2] = 2 - Math.abs(Math.abs(a) - 4);
      out[o + 3] = b; out[o + 4] = 4 - Math.abs(b); out[o + 5] = 2 - Math.abs(Math.abs(b) - 4);
    }
  }
}

const KEEP = [[1, 1], [1, 1, 1, 0, 0, 1], [1, 1, 1, 0]];
/** The two soft streams of the mother code; the punctured positions get 0. */
function depuncture(soft: Float32Array, punct: number, nbits: number): [Float32Array, Float32Array] {
  const keep = KEEP[punct];
  const a = new Float32Array(nbits), b = new Float32Array(nbits);
  let j = 0;
  for (let i = 0; i < 2 * nbits; i++) {
    const v = keep[i % keep.length] ? (j < soft.length ? soft[j++] : 0) : 0;
    if (i & 1) b[i >> 1] = v; else a[i >> 1] = v;
  }
  return [a, b];
}
