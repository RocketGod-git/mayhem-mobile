/**
 * 5G NR cell search, receive only: SS/PBCH blocks on the synchronization raster, PSS and SSS (the PCI), the PBCH DMRS
 * (the SSB index), and the MIB through the polar decoder.
 * 38.104 5.4.3 (GSCN), 38.211 7.4.2 (PSS, SSS), 7.4.1.4 (PBCH DMRS), 7.3.3 (PBCH), 7.4.3.1 (SSB grid),
 * 38.212 7.1 (BCH), 38.213 4.1 (SSB cases), 38.331 MIB.
 * A block of samples is searched in one pass: one FFT of the whole block, then for every raster point in the span its
 * bins are cut out and the PSS correlations done in that small spectrum, so each raster point costs a few small
 * inverse FFTs. A hit is demodulated from a wider cut of the same spectrum.
 */
import { fft } from '../../fft.js';
import { crcBits, gold } from './common.js';
import { infoSet, polarDematch, polarScl, polarBits, polarEncode } from './polar.js';

export const CRC24C = [24, 23, 21, 20, 17, 15, 13, 12, 8, 4, 2, 1, 0];

// ---- bands and the synchronization raster ---------------------------------------------------------------------
export interface NrBand { band: number; lo: number; hi: number; scs: 15_000 | 30_000; gscnStep: number; gscnFirst?: number }
/** NR downlink bands a HackRF reaches, with the SSB subcarrier spacing searched (38.104 Table 5.4.3.3-1). */
export const NR_BANDS_AMERICAS: NrBand[] = [
  { band: 71, lo: 617e6, hi: 652e6, scs: 15_000, gscnStep: 1 },
  { band: 5, lo: 869e6, hi: 894e6, scs: 15_000, gscnStep: 1 },
  { band: 25, lo: 1930e6, hi: 1995e6, scs: 15_000, gscnStep: 1 },
  { band: 70, lo: 1995e6, hi: 2020e6, scs: 15_000, gscnStep: 1 },
  { band: 66, lo: 2110e6, hi: 2200e6, scs: 15_000, gscnStep: 1 },
  { band: 41, lo: 2496e6, hi: 2690e6, scs: 30_000, gscnStep: 3, gscnFirst: 6246 },
  { band: 48, lo: 3550e6, hi: 3700e6, scs: 30_000, gscnStep: 1 },
  { band: 77, lo: 3300e6, hi: 4200e6, scs: 30_000, gscnStep: 1 },
];
export const NR_BANDS_INTL: NrBand[] = [
  { band: 28, lo: 758e6, hi: 803e6, scs: 15_000, gscnStep: 1 },
  { band: 20, lo: 791e6, hi: 821e6, scs: 15_000, gscnStep: 1 },
  { band: 8, lo: 925e6, hi: 960e6, scs: 15_000, gscnStep: 1 },
  { band: 3, lo: 1805e6, hi: 1880e6, scs: 15_000, gscnStep: 1 },
  { band: 1, lo: 2110e6, hi: 2170e6, scs: 15_000, gscnStep: 1 },
  { band: 40, lo: 2300e6, hi: 2400e6, scs: 30_000, gscnStep: 1 },
  { band: 38, lo: 2570e6, hi: 2620e6, scs: 30_000, gscnStep: 1 },
  { band: 7, lo: 2620e6, hi: 2690e6, scs: 15_000, gscnStep: 1 },
  { band: 78, lo: 3300e6, hi: 3800e6, scs: 30_000, gscnStep: 1 },
  { band: 77, lo: 3800e6, hi: 4200e6, scs: 30_000, gscnStep: 1 },
];
/** SS_REF of a GSCN: N x 1.2 MHz + M x 50 kHz below 3 GHz (M = 1, 3, 5), 3 GHz + N x 1.44 MHz above. */
export function gscnHz(g: number): number {
  if (g >= 7499) return 3000e6 + (g - 7499) * 1.44e6;
  const N = Math.round(g / 3), M = 2 * (g - 3 * N) + 3;
  return N * 1.2e6 + M * 50e3;
}
export function hzGscn(hz: number): number {
  if (hz >= 3000e6) return 7499 + Math.round((hz - 3000e6) / 1.44e6);
  const N = Math.round((hz - 150e3) / 1.2e6), m = Math.max(-1, Math.min(1, Math.round((hz - 150e3 - N * 1.2e6) / 100e3)));
  return 3 * N + m;
}
export interface NrCandidate { gscn: number; hz: number; scs: number; band: number }
/** Raster points whose whole SSB (240 subcarriers) sits inside the band and inside the middle 94% of the span. */
export function nrCandidates(centerHz: number, fs: number, bands: NrBand[]): NrCandidate[] {
  const out: NrCandidate[] = [];
  for (const b of bands) {
    const half = 120 * b.scs, lo = Math.max(b.lo + half, centerHz - 0.47 * fs + half), hi = Math.min(b.hi - half, centerHz + 0.47 * fs - half);
    if (lo > hi) continue;
    for (let g = hzGscn(lo) - 1; g <= hzGscn(hi) + 1; g++) {
      if (b.gscnFirst !== undefined && (g - b.gscnFirst) % b.gscnStep) continue;
      const hz = gscnHz(g);
      if (hz < lo || hz > hi || out.some(c => c.gscn === g)) continue;
      out.push({ gscn: g, hz, scs: b.scs, band: b.band });
    }
  }
  return out;
}

// ---- sequences ----------------------------------------------------------------------------------------------
const mseq = (init: number[], taps: (x: number[], i: number) => number): Uint8Array => {
  const x = init.slice();
  for (let i = 0; x.length < 127; i++) x.push(taps(x, i));
  return Uint8Array.from(x);
};
const XP = mseq([0, 1, 1, 0, 1, 1, 1], (x, i) => (x[i + 4] + x[i]) & 1);
const X0 = mseq([1, 0, 0, 0, 0, 0, 0], (x, i) => (x[i + 4] + x[i]) & 1);
const X1 = mseq([1, 0, 0, 0, 0, 0, 0], (x, i) => (x[i + 1] + x[i]) & 1);
/** PSS d(n), n = 0..126, on SSB subcarriers 56..182. */
export const pssSeq = (nid2: number): Int8Array => Int8Array.from({ length: 127 }, (_, n) => 1 - 2 * XP[(n + 43 * nid2) % 127]);
/** SSS d(n), n = 0..126, on SSB subcarriers 56..182 of symbol 2. */
export function sssSeq(nid1: number, nid2: number): Int8Array {
  const m0 = 15 * Math.floor(nid1 / 112) + 5 * nid2, m1 = nid1 % 112;
  return Int8Array.from({ length: 127 }, (_, n) => (1 - 2 * X0[(n + m0) % 127]) * (1 - 2 * X1[(n + m1) % 127]));
}
/** PBCH DMRS r(m), m = 0..143, as +-1 pairs (the 1/sqrt 2 left out) for i_SSB-bar (0..7). */
export function dmrsSeq(pci: number, ibar: number): Int8Array {
  const c = gold(2 ** 11 * (ibar + 1) * (Math.floor(pci / 4) + 1) + 2 ** 6 * (ibar + 1) + (pci % 4), 288);
  return Int8Array.from(c, b => 1 - 2 * b);
}
/** SSB grid positions of the PBCH: DMRS and data REs, each as symbol * 240 + k, in mapping order. */
export function pbchRes(pci: number): { dmrs: Int32Array; data: Int32Array } {
  const v = pci % 4, dmrs: number[] = [], data: number[] = [];
  for (const l of [1, 2, 3]) for (let k = 0; k < 240; k++) {
    if (l === 2 && k >= 48 && k < 192) continue;
    ((k % 4) === v ? dmrs : data).push(l * 240 + k);
  }
  return { dmrs: Int32Array.from(dmrs), data: Int32Array.from(data) };
}

// ---- BCH payload (38.212 7.1.1, 7.1.2) ----------------------------------------------------------------------
const G = [16, 23, 18, 17, 8, 30, 10, 6, 24, 7, 0, 5, 3, 2, 1, 4, 9, 11, 12, 13, 14, 15, 19, 20, 21, 22, 25, 26, 27, 28, 29, 31];
/** Where payload bit i (a-bar) goes in the interleaved payload (Lmax 4 or 8). */
const PAYLOAD_MAP = (() => {
  const m = new Int32Array(32); let jS = 0, jO = 14;
  for (let i = 0; i < 32; i++) {
    if ((i >= 1 && i <= 6) || (i >= 24 && i <= 27)) m[i] = G[jS++];
    else if (i === 28) m[i] = G[10];
    else if (i >= 29) m[i] = G[11 + i - 29];   // the SSB index bit slots (kSSB MSB and reserved below Lmax 64)
    else m[i] = G[jO++];
  }
  return m;
})();
/** Payload bits that are not scrambled: SFN 3rd and 2nd LSB and the half-frame bit. */
const UNSCRAMBLED = new Set([PAYLOAD_MAP[25], PAYLOAD_MAP[26], PAYLOAD_MAP[28]]);
const scrambleSeq = (pci: number, v: number): Uint8Array => {
  const M = 29, c = gold(pci, 32 + 3 * M), s = new Uint8Array(32); let j = 0;
  for (let i = 0; i < 32; i++) s[i] = UNSCRAMBLED.has(i) ? 0 : c[j++ + v * M];
  return s;
};
/** The 32-bit payload (MIB with its choice bit, SFN LSBs, half frame, kSSB MSB) to the 56 bits the polar code carries. */
export function bchEncodeBits(abar: ArrayLike<number>, pci: number): Uint8Array {
  const a = new Uint8Array(32);
  for (let i = 0; i < 32; i++) a[PAYLOAD_MAP[i]] = abar[i] & 1;
  const v = 2 * (abar[25] & 1) + (abar[26] & 1), s = scrambleSeq(pci, v);
  for (let i = 0; i < 32; i++) a[i] ^= s[i];
  const c = new Uint8Array(56); c.set(a); c.set(crcBits(a, CRC24C), 32);
  return c;
}
export function bchDecodeBits(c: Uint8Array, pci: number): Uint8Array {
  const a = c.slice(0, 32), v = 2 * a[PAYLOAD_MAP[25]] + a[PAYLOAD_MAP[26]], s = scrambleSeq(pci, v);
  for (let i = 0; i < 32; i++) a[i] ^= s[i];
  return Uint8Array.from({ length: 32 }, (_, i) => a[PAYLOAD_MAP[i]]);
}
const PBCH_INFO = infoSet(512, 56);
/** The 864 PBCH bits (before the PBCH scrambling) for a payload. */
export const pbchEncode = (abar: ArrayLike<number>, pci: number): Uint8Array => polarEncode(bchEncodeBits(abar, pci), 512, 864, true);
/** PBCH scrambling sequence for SSB index bits v (38.211 7.3.3.1). */
const pbchScr = new Map<number, Uint8Array>();
export function pbchScramble(pci: number, v: number): Uint8Array {
  let c = pbchScr.get(pci);
  if (!c) { c = gold(pci, 864 * 8); pbchScr.set(pci, c); if (pbchScr.size > 64) pbchScr.delete(pbchScr.keys().next().value!); }
  return c.subarray(v * 864, v * 864 + 864);
}
/** Decodes 864 descrambled LLRs: the 32-bit payload, or null when no list path passes the CRC. */
export function pbchDecodeLlr(llr: Float32Array, pci: number, L = 8): Uint8Array | null {
  const d = polarDematch(llr, 512, 56);
  for (const u of polarScl(d, PBCH_INFO, L)) {
    const c = polarBits(u, PBCH_INFO, 56, true), p = crcBits(c.subarray(0, 32), CRC24C);
    let ok = true;
    for (let i = 0; i < 24 && ok; i++) ok = p[i] === c[32 + i];
    if (ok) return bchDecodeBits(c, pci);
  }
  return null;
}

export interface NrMib {
  sfn: number; halfFrame: number; scsCommon: number; kSsb: number; dmrsTypeAPos: number;
  coreset0: number; searchSpace0: number; barred: boolean; intraFreqReselection: boolean; sib1: boolean;
}
const bits = (b: Uint8Array, from: number, n: number) => { let v = 0; for (let i = 0; i < n; i++) v = 2 * v + b[from + i]; return v; };
/** The MIB fields from the payload (FR1: subCarrierSpacingCommon 15 or 30 kHz, kSSB up to 23 when SIB1 is there). */
export function parseNrMib(a: Uint8Array, scs: number): NrMib | null {
  if (a[0] !== 0) return null;   // messageClassExtension, not a MIB
  const kSsb = 16 * a[29] + bits(a, 8, 4);
  return {
    sfn: bits(a, 1, 6) * 16 + bits(a, 24, 4), halfFrame: a[28], scsCommon: a[7] ? (scs === 15_000 || scs === 30_000 ? 30 : 120) : 15,
    kSsb, dmrsTypeAPos: a[12] ? 3 : 2, coreset0: bits(a, 13, 4), searchSpace0: bits(a, 17, 4),
    barred: a[21] === 0, intraFreqReselection: a[22] === 0, sib1: kSsb <= 23,
  };
}
/** The payload bits for a MIB (tests). */
export function nrMibBits(m: NrMib, lmax: number, ssbIndex: number): Uint8Array {
  const a = new Uint8Array(32), put = (from: number, n: number, v: number) => { for (let i = 0; i < n; i++) a[from + i] = (v >> (n - 1 - i)) & 1; };
  put(1, 6, m.sfn >> 4); a[7] = m.scsCommon === 15 || m.scsCommon === 60 ? 0 : 1; put(8, 4, m.kSsb & 15); a[12] = m.dmrsTypeAPos === 3 ? 1 : 0;
  put(13, 4, m.coreset0); put(17, 4, m.searchSpace0); a[21] = m.barred ? 0 : 1; a[22] = m.intraFreqReselection ? 0 : 1;
  put(24, 4, m.sfn & 15); a[28] = m.halfFrame; a[29] = (m.kSsb >> 4) & 1;
  if (lmax === 64) put(29, 3, ssbIndex >> 3);
  return a;
}

// ---- search ---------------------------------------------------------------------------------------------------
export interface NrHit {
  gscn: number; hz: number; band: number; scs: number;
  pci: number; ssbIndex: number; lmax: number; metric: number; sssRatio: number; snrDb: number; cfoHz: number;
  /** Seconds from the block start to the PSS. */
  at: number;
  mib: NrMib | null;
}
const nextPow2 = (n: number) => 2 ** Math.ceil(Math.log2(Math.max(2, n)));
function ifft(re: Float32Array, im: Float32Array): void { for (let i = 0; i < im.length; i++) im[i] = -im[i]; fft(re, im); const s = 1 / re.length; for (let i = 0; i < re.length; i++) { re[i] *= s; im[i] = -im[i] * s; } }
/** Bins of the big spectrum around bin b0 (fractional), +-keep Hz, as an M-point spectrum (DC at index 0). */
function cut(SR: Float32Array, SI: Float32Array, b0: number, M: number, keepBins: number, outR: Float32Array, outI: Float32Array): void {
  const P = SR.length, c = Math.round(b0);
  outR.fill(0); outI.fill(0);
  for (let r = -Math.min(keepBins, M / 2 - 1); r <= Math.min(keepBins, M / 2 - 1); r++) {
    const src = ((c + r) % P + P) % P, dst = (r + M) % M;
    outR[dst] = SR[src]; outI[dst] = SI[src];
  }
}
/** PSS replica spectra at rate fs (useful part only), FFT size M. */
const replicaCache = new Map<string, { R: Float32Array[]; I: Float32Array[]; len: number; energy: number }>();
function replicas(fs: number, scs: number, M: number) {
  const key = `${fs}|${scs}|${M}`;
  let r = replicaCache.get(key);
  if (r) return r;
  const len = Math.round(fs / scs), R: Float32Array[] = [], I: Float32Array[] = [];
  let energy = 0;
  for (let nid2 = 0; nid2 < 3; nid2++) {
    const d = pssSeq(nid2), re = new Float32Array(M), im = new Float32Array(M);
    for (let n = 0; n < len; n++) {
      let a = 0, b = 0;
      for (let i = 0; i < 127; i++) { const ph = 2 * Math.PI * (i - 64) * scs * n / fs; a += d[i] * Math.cos(ph); b += d[i] * Math.sin(ph); }
      re[n] = a; im[n] = b;
      if (nid2 === 0) energy += a * a + b * b;
    }
    fft(re, im); R.push(re); I.push(im);
  }
  r = { R, I, len, energy };
  replicaCache.set(key, r);
  if (replicaCache.size > 8) replicaCache.delete(replicaCache.keys().next().value!);
  return r;
}

export interface NrSearchOpts {
  /** Frequency error of the radio (ppm, positive when the radio reads high), from LTE cells already locked. */
  ppm?: number;
  /** PSS metric needed (0..1). */
  threshold?: number;
  /** Only these raster points. */
  only?: number[];
}
/**
 * Searches a block (at least 20 ms for one SSB period) for SS/PBCH blocks at every raster point in the span.
 * Returns one hit per cell (raster point and PCI), strongest SSB, with its MIB when the PBCH decodes.
 */
export function nrSearch(xr: Float32Array, xi: Float32Array, fs: number, centerHz: number, cands: NrCandidate[], opts: NrSearchOpts = {}): NrHit[] {
  if (!cands.length) return [];
  const thr = opts.threshold ?? 0.25, ppm = opts.ppm ?? 0;
  const P = Math.min(nextPow2(Math.min(xr.length, Math.ceil(fs * 0.0215))), 1 << 21), used = Math.min(xr.length, P);
  const SR = new Float32Array(P), SI = new Float32Array(P);
  SR.set(xr.subarray(0, used)); SI.set(xi.subarray(0, used));
  fft(SR, SI);
  const binHz = fs / P, hits: NrHit[] = [];
  for (const c of cands) {
    if (opts.only && !opts.only.includes(c.gscn)) continue;
    const off = c.hz * (1 + ppm * 1e-6) - centerHz;
    // 128 subcarriers of bandwidth hold the PSS (127): 1.92 MS/s for 15 kHz blocks
    const M = nextPow2(P * 128 * c.scs / fs - 1);
    if (M >= P) continue;
    const fo = fs * M / P, rep = replicas(fo, c.scs, M), valid = Math.floor(used * M / P) - rep.len;
    if (valid <= 0) continue;
    const YR = new Float32Array(M), YI = new Float32Array(M);
    cut(SR, SI, off / binHz, M, Math.round(64 * c.scs / binHz), YR, YI);
    // sliding energy of the band-limited signal over one symbol
    const yr = YR.slice(), yi = YI.slice(); ifft(yr, yi);
    const cum = new Float64Array(M + 1);
    for (let n = 0; n < M; n++) cum[n + 1] = cum[n] + yr[n] * yr[n] + yi[n] * yi[n];
    for (let nid2 = 0; nid2 < 3; nid2++) {
      const cr = new Float32Array(M), ci = new Float32Array(M), RR = rep.R[nid2], RI = rep.I[nid2];
      for (let k = 0; k < M; k++) { cr[k] = YR[k] * RR[k] + YI[k] * RI[k]; ci[k] = YI[k] * RR[k] - YR[k] * RI[k]; }
      ifft(cr, ci);
      // the strongest SSB per 5 ms half frame, then the best of those
      let best = -1, bestM = 0;
      for (let t = 0; t < valid; t++) {
        const e = cum[t + rep.len] - cum[t];
        if (e <= 0) continue;
        const m = (cr[t] * cr[t] + ci[t] * ci[t]) / (e * rep.energy);
        if (m > bestM) { bestM = m; best = t; }
      }
      if (best < 0 || bestM < thr) continue;
      const hit = demodSsb(SR, SI, binHz, off, c, best / fo, nid2, bestM);
      if (hit && !hits.some(h => h.gscn === hit.gscn && h.pci === hit.pci)) hits.push(hit);
    }
  }
  return hits;
}

/** One OFDM symbol's 240 SSB subcarriers from y (rate fs) with its useful part starting at t (fractional samples). */
function symbol(yr: Float32Array, yi: Float32Array, fs: number, scs: number, t: number, cpBack: number, outR: Float32Array, outI: Float32Array, at: number): void {
  const N = Math.floor(fs / scs), n0 = Math.round(t - cpBack);
  for (let k = 0; k < 240; k++) {
    const w = -2 * Math.PI * (k - 120) * scs / fs, cw = Math.cos(w), sw = Math.sin(w);
    let pr = 1, pi = 0, ar = 0, ai = 0;
    for (let n = 0; n < N; n++) {
      const j = n0 + n;
      if (j >= 0 && j < yr.length) { ar += yr[j] * pr - yi[j] * pi; ai += yr[j] * pi + yi[j] * pr; }
      const q = pr * cw - pi * sw; pi = pr * sw + pi * cw; pr = q;
    }
    // reference the phase to the symbol's true start
    const ph = 2 * Math.PI * (k - 120) * scs * (t - n0) / fs, c = Math.cos(ph), s = Math.sin(ph);
    outR[at + k] = (ar * c - ai * s) / N; outI[at + k] = (ar * s + ai * c) / N;
  }
}

function demodSsb(SR: Float32Array, SI: Float32Array, binHz: number, off: number, c: NrCandidate, pssAt: number, nid2: number, metric: number): NrHit | null {
  const P = SR.length, fs0 = binHz * P, M = nextPow2(P * 300 * c.scs / fs0);
  if (M >= P) return null;
  const fs = fs0 * M / P, YR = new Float32Array(M), YI = new Float32Array(M);
  cut(SR, SI, off / binHz, M, Math.round(122 * c.scs / binHz), YR, YI);
  ifft(YR, YI);
  // carrier offset from the PSS: the phase step between its two halves
  const pss = pssSeq(nid2), t0 = pssAt * fs, half = Math.floor(fs / c.scs / 2);
  let a1r = 0, a1i = 0, a2r = 0, a2i = 0;
  for (let n = 0; n < 2 * half; n++) {
    let rr = 0, ri = 0;
    for (let i = 0; i < 127; i++) { const ph = 2 * Math.PI * (i - 64) * c.scs * n / fs; rr += pss[i] * Math.cos(ph); ri += pss[i] * Math.sin(ph); }
    const j = Math.round(t0) + n;
    if (j < 0 || j >= M) continue;
    const pr = YR[j] * rr + YI[j] * ri, pi = YI[j] * rr - YR[j] * ri;
    if (n < half) { a1r += pr; a1i += pi; } else { a2r += pr; a2i += pi; }
  }
  const cfo = Math.atan2(a2i * a1r - a2r * a1i, a2r * a1r + a2i * a1i) / (2 * Math.PI * half / fs);
  if (Math.abs(cfo) > 0.6 * c.scs) return null;
  // undo it
  for (let n = 0; n < M; n++) { const ph = -2 * Math.PI * cfo * n / fs, cs = Math.cos(ph), sn = Math.sin(ph), r = YR[n] * cs - YI[n] * sn; YI[n] = YR[n] * sn + YI[n] * cs; YR[n] = r; }
  const sym = fs / c.scs * 2192 / 2048, cpBack = Math.floor(fs / c.scs * 144 / 2048 / 2);
  const gr = new Float32Array(960), gi = new Float32Array(960);
  for (let l = 0; l < 4; l++) symbol(YR, YI, fs, c.scs, t0 + l * sym, cpBack, gr, gi, l * 240);
  // SSS: channel from the PSS on the same subcarriers
  const hr = new Float32Array(127), hi = new Float32Array(127);
  for (let i = 0; i < 127; i++) { hr[i] = gr[56 + i] * pss[i]; hi[i] = gi[56 + i] * pss[i]; }
  let best = -1, bestV = 0, second = 0;
  for (let nid1 = 0; nid1 < 336; nid1++) {
    const s = sssSeq(nid1, nid2);
    let ar = 0, ai = 0;
    for (let i = 0; i < 127; i++) { const yr = gr[480 + 56 + i], yi = gi[480 + 56 + i]; ar += s[i] * (yr * hr[i] + yi * hi[i]); ai += s[i] * (yi * hr[i] - yr * hi[i]); }
    const v = Math.hypot(ar, ai);
    if (v > bestV) { second = bestV; bestV = v; best = nid1; } else if (v > second) second = v;
  }
  if (best < 0 || bestV < 2 * second) return null;
  const pci = 3 * best + nid2, res = pbchRes(pci);
  // SSB index (with the half frame for Lmax 4) from the DMRS
  let ibar = 0, ibarV = -1;
  const dm: Int8Array[] = [];
  for (let b = 0; b < 8; b++) {
    const r = dmrsSeq(pci, b); dm.push(r);
    let v = 0;
    for (let g = 0; g < 144; g += 12) {
      let ar = 0, ai = 0;
      for (let m = g; m < g + 12; m++) { const p = res.dmrs[m], cr = r[2 * m], ci = r[2 * m + 1]; ar += gr[p] * cr + gi[p] * ci; ai += gi[p] * cr - gr[p] * ci; }
      v += Math.hypot(ar, ai);
    }
    if (v > ibarV) { ibarV = v; ibar = b; }
  }
  // channel at the DMRS, smoothed over neighbors, then interpolated per symbol segment
  const r = dm[ibar], H = new Map<number, [number, number]>();
  const raw: [number, number][] = [];
  for (let m = 0; m < 144; m++) { const p = res.dmrs[m], cr = r[2 * m], ci = r[2 * m + 1]; raw.push([(gr[p] * cr + gi[p] * ci) / 2, (gi[p] * cr - gr[p] * ci) / 2]); }
  let sig = 0, err = 0;
  for (let m = 0; m < 144; m++) {
    const p = res.dmrs[m], seg = (q: number) => q >= 0 && q < 144 && Math.floor(res.dmrs[q] / 240) === Math.floor(p / 240) && Math.abs(res.dmrs[q] - p) === 4;
    let sr = raw[m][0] * 2, si = raw[m][1] * 2, w = 2;
    for (const q of [m - 1, m + 1]) if (seg(q)) { sr += raw[q][0]; si += raw[q][1]; w++; }
    H.set(p, [sr / w, si / w]);
    sig += (sr / w) ** 2 + (si / w) ** 2; err += (raw[m][0] - sr / w) ** 2 + (raw[m][1] - si / w) ** 2;
  }
  // the offset left over: the channel's phase turn from symbol 1 to symbol 3
  let tr = 0, ti = 0;
  for (let k = pci % 4; k < 240; k += 4) { const h1 = H.get(240 + k), h3 = H.get(720 + k); if (h1 && h3) { tr += h3[0] * h1[0] + h3[1] * h1[1]; ti += h3[1] * h1[0] - h3[0] * h1[1]; } }
  const cfoAll = cfo + Math.atan2(ti, tr) / (2 * Math.PI * 2 * sym / fs);
  const snrDb = 10 * Math.log10(Math.max(1e-9, sig / Math.max(1e-12, err * 1.5)));
  const chan = (p: number): [number, number] => {
    const l = Math.floor(p / 240), k = p % 240, v = pci % 4;
    const below = k - ((k - v + 400) % 4), above = below + 4;
    const hb = H.get(l * 240 + below), ha = H.get(l * 240 + above);
    if (hb && ha) { const w = (k - below) / 4; return [hb[0] * (1 - w) + ha[0] * w, hb[1] * (1 - w) + ha[1] * w]; }
    return hb ?? ha ?? [0, 0];
  };
  const llr = new Float32Array(864);
  for (let j = 0; j < 432; j++) {
    const p = res.data[j], [cr, ci] = chan(p), xr = gr[p] * cr + gi[p] * ci, xi = gi[p] * cr - gr[p] * ci;
    llr[2 * j] = xr; llr[2 * j + 1] = xi;
  }
  // PBCH scrambling uses the SSB index bits: 3 for Lmax 8, 2 for Lmax 4 (where the 3rd DMRS bit is the half frame)
  // Lmax 4 below 2.4 GHz (and for every 15 kHz band here), else 8; a CRC pass on the other reading settles it
  const guess = c.scs === 15_000 || c.hz < 2.4e9 ? 4 : 8, tries = [guess, guess === 4 ? 8 : 4];
  let mib: NrMib | null = null, lmax = guess;
  for (const lm of tries) {
    const v = lm === 4 ? ibar & 3 : ibar;
    if (lm !== guess && v === (guess === 4 ? ibar & 3 : ibar)) continue;
    const cs = pbchScramble(pci, v), l2 = llr.slice();
    for (let i = 0; i < 864; i++) if (cs[i]) l2[i] = -l2[i];
    const a = pbchDecodeLlr(l2, pci);
    if (a) { mib = parseNrMib(a, c.scs); lmax = lm; break; }
  }
  return {
    gscn: c.gscn, hz: c.hz, band: c.band, scs: c.scs, pci, ssbIndex: lmax === 4 ? ibar & 3 : ibar, lmax, metric, sssRatio: bestV / Math.max(1e-9, second),
    snrDb, cfoHz: cfoAll, at: pssAt, mib,
  };
}
