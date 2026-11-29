/**
 * 802.11b DSSS receiver at 1 and 2 Mbps (long and short preamble) straight from 20 Msps: one Barker symbol is exactly
 * 20 samples, so the despreader is a 20-tap correlation taken once per symbol, at the sample phase where the
 * preamble correlates best, nudged early or late as the burst goes on. DBPSK/DQPSK differential detection, the
 * self-synchronizing descrambler, the long or short SFD, the PLCP header CRC and the FCS.
 * 5.5 and 11 Mbps (CCK) frames are recognized from their header and counted, not read.
 */
import { fcsOk } from './mac.js';

const BARKER = [1, -1, 1, 1, -1, 1, 1, 1, -1, -1, -1];
/** The Barker sequence sampled at 20 Msps: sample k of a symbol falls in chip floor(11 k / 20). */
export const DSSS_OPT = { track: true, peak: 1.2 };
const L = 20;

/** Self-synchronizing descrambler x^7 + x^4 + 1 (out = in ^ in[-4] ^ in[-7]); state bit 0 = the newest input. */
function descramble(bits: Uint8Array, from: number, n: number, state: number): Uint8Array {
  const out = new Uint8Array(n);
  let reg = state;
  for (let i = 0; i < n; i++) {
    const b = bits[from + i];
    out[i] = b ^ ((reg >> 3) & 1) ^ ((reg >> 6) & 1);
    reg = ((reg << 1) | b) & 0x7F;
  }
  return out;
}
/** The descrambler state after the 7 raw bits ending just before `at`. */
function stateBefore(raw: Uint8Array, at: number): number {
  let reg = 0;
  for (let i = at - 7; i < at; i++) reg = ((reg << 1) | (i >= 0 ? raw[i] : 0)) & 0x7F;
  return reg;
}

function crc16Ccitt(bits: Uint8Array, n: number): number {
  let reg = 0xFFFF;
  for (let i = 0; i < n; i++) {
    const fb = ((reg >> 15) & 1) ^ bits[i];
    reg = (reg << 1) & 0xFFFF;
    if (fb) reg ^= 0x1021;
  }
  return reg ^ 0xFFFF;
}
const field = (bits: Uint8Array, at: number, n: number): number => { let v = 0; for (let i = 0; i < n; i++) v |= bits[at + i] << i; return v >>> 0; };

const SFD_LONG = 0xF3A0, SFD_SHORT = 0x05CF;

export interface DsssFrame {
  preamble: 'long' | 'short';
  /** Mbps from the SIGNAL field */
  rate: number;
  lengthUs: number;
  hdrOk: boolean;
  psdu?: Uint8Array;
  fcsOk?: boolean;
  /** the frame ran past the end of the burst */
  cut?: boolean;
  /** burst-relative sample just after the frame */
  end: number;
}

/** Templates at quarter-sample timing: TPLQ[f][k] is tap k (0..20) for a symbol starting f/4 of a sample after its first tap. */
const FR = 4;
const TPLQ: Float32Array[] = [];
function buildQ(): void {
  TPLQ.length = 0;
  for (let f = 0; f < FR; f++) TPLQ.push(Float32Array.from({ length: L + 1 }, (_, k) => {
    const t = k - f / FR;
    return t < 0 || t >= L ? 0 : BARKER[Math.floor(11 * t / L)] / L;
  }));
}
buildQ();
/** Correlates one symbol at quarter-sample position q into out[2k], out[2k+1]. */
function despread(re: Float32Array, im: Float32Array, q: number, out: Float64Array, k: number): void {
  const n = q >> 2, t = TPLQ[q & 3];
  let a = 0, b = 0;
  for (let j = 0; j <= L; j++) { const w = t[j]; a += re[n + j] * w; b += im[n + j] * w; }
  out[2 * k] = a; out[2 * k + 1] = b;
}

/**
 * Timing, coarse: the whole-sample phase with the most Barker correlation over 40 symbols of the SYNC field, or -1
 * when nothing peaks. A DSSS signal peaks sharply at one phase (the Barker sidelobes are 1/11); OFDM and noise
 * correlate about evenly, and are turned away here for the price of 40 symbols (needs 880 samples).
 */
export function dsssPhase(re: Float32Array, im: Float32Array): number {
  if (re.length < 44 * L + 2) return -1;
  const tmp = new Float64Array(2), eP20 = new Float64Array(L);
  let best = 0, sum = 0;
  for (let p = 0; p < L; p++) {
    let e = 0;
    for (let m = 2; m < 42; m++) { despread(re, im, FR * (p + L * m), tmp, 0); e += Math.hypot(tmp[0], tmp[1]); }
    eP20[p] = e; sum += e;
    if (e > eP20[best]) best = p;
  }
  return eP20[best] < DSSS_OPT.peak * sum / L ? -1 : best;
}

/** Decodes the 802.11b frame at the start of a burst; null when no SFD is found. */
export function dsssDecode(re: Float32Array, im: Float32Array): DsssFrame | null {
  const nsymMax = Math.floor((re.length - L - 2) / L);
  if (nsymMax < 200) return null;
  const tmp = new Float64Array(2);
  const best = dsssPhase(re, im);
  if (best < 0) return null;
  // fine: quarter samples around it over 120 symbols
  let bq = FR * best, bestE = -1;
  const probe = Math.min(122, nsymMax - 1);
  for (let q = FR * best - 3; q <= FR * best + 3; q++) {
    let e = 0;
    for (let m = 2; m < probe; m++) { despread(re, im, q + FR * L * m, tmp, 0); e += Math.hypot(tmp[0], tmp[1]); }
    if (e > bestE) { bestE = e; bq = q; }
  }
  if (bq < 1) bq += FR * L;
  // despread symbol by symbol, nudging the timing a quarter sample early or late every 16 symbols; first only as far
  // as the SFD can be, then (when there is one) the rest
  const sym = new Float64Array(2 * nsymMax);
  let pos = bq, n = 0, eE = 0, eL = 0, eP = 0;
  const run = (to: number): void => {
    for (; n < to; n++) {
      const q = pos + n * FR * L;
      if ((q >> 2) + L + 2 >= re.length || q < 1) { to = n; break; }
      despread(re, im, q, sym, n);
      if (DSSS_OPT.track && (n & 3) === 0) {
        despread(re, im, q - 1, tmp, 0); eE += Math.hypot(tmp[0], tmp[1]);
        despread(re, im, q + 1, tmp, 0); eL += Math.hypot(tmp[0], tmp[1]);
        eP += Math.hypot(sym[2 * n], sym[2 * n + 1]);
        if ((n & 15) === 12) {
          if (eE > eP && eE > eL) pos--; else if (eL > eP && eL > eE) pos++;
          eE = eL = eP = 0;
        }
      }
    }
  };
  const diff = (dRe: Float64Array, dIm: Float64Array, raw: Uint8Array, a: number, b: number): void => {
    for (let i = a; i < b; i++) {
      const ar = sym[2 * i], ai = sym[2 * i + 1], br = sym[2 * i + 2], bi = sym[2 * i + 3];
      dRe[i] = br * ar + bi * ai; dIm[i] = bi * ar - br * ai;
      raw[i] = dRe[i] < 0 ? 1 : 0;
    }
  };
  const head = Math.min(nsymMax, 480);
  run(head);
  const ndHead = n - 1;
  if (ndHead < 100) return null;
  const dRe = new Float64Array(nsymMax), dIm = new Float64Array(nsymMax), raw = new Uint8Array(nsymMax);
  diff(dRe, dIm, raw, 0, ndHead);
  const db = descramble(raw, 0, ndHead, 0);
  for (const [sfd, kind] of [[SFD_LONG, 'long'], [SFD_SHORT, 'short']] as [number, 'long' | 'short'][]) {
    const lim = Math.min(ndHead - 64, 400);
    for (let i = 0; i < lim; i++) {
      let okb = true;
      for (let k = 0; k < 16; k++) if (db[i + k] !== ((sfd >> k) & 1)) { okb = false; break; }
      if (!okb) continue;
      // the header says how long the frame is: despread only that far
      const hdrEnd = i + 16 + (kind === 'long' ? 48 : 24);
      const peek = finish(dRe, dIm, raw, i + 16, kind, bq >> 2, ndHead);
      if (!peek || !peek.hdrOk || (peek.rate !== 1 && peek.rate !== 2)) return peek;
      const need = Math.min(nsymMax, hdrEnd + peek.lengthUs + 2);
      run(need);
      const nd = n - 1;
      diff(dRe, dIm, raw, ndHead, nd);
      return finish(dRe, dIm, raw, i + 16, kind, bq >> 2, nd);
    }
  }
  return null;
}

/** DQPSK dibits: phase change 0 -> 00, +pi/2 -> 01, pi -> 11, -pi/2 -> 10. */
function dqpsk(dRe: Float64Array, dIm: Float64Array, from: number, n: number): Uint8Array {
  const out = new Uint8Array(2 * n);
  for (let i = 0; i < n; i++) {
    const q = ((Math.round(Math.atan2(dIm[from + i], dRe[from + i]) / (Math.PI / 2)) % 4) + 4) % 4;
    out[2 * i] = q === 2 || q === 3 ? 1 : 0;
    out[2 * i + 1] = q === 1 || q === 2 ? 1 : 0;
  }
  return out;
}

function finish(dRe: Float64Array, dIm: Float64Array, raw: Uint8Array, hstart: number, kind: 'long' | 'short', phase: number, nd: number): DsssFrame | null {
  let hdrRaw: Uint8Array, pstart: number;
  if (kind === 'long') {
    if (hstart + 48 > nd) return null;
    hdrRaw = raw.subarray(hstart, hstart + 48); pstart = hstart + 48;
  } else {
    if (hstart + 24 > nd) return null;
    hdrRaw = dqpsk(dRe, dIm, hstart, 24); pstart = hstart + 24;
  }
  const hdr = descramble(hdrRaw, 0, 48, stateBefore(raw, hstart));
  const hdrState = stateBefore(hdrRaw, 48);
  const signal = field(hdr, 0, 8), lengthUs = field(hdr, 16, 16);
  let crcRx = 0;
  for (let i = 0; i < 16; i++) crcRx = (crcRx << 1) | hdr[32 + i];
  const hdrOk = crcRx === crc16Ccitt(hdr, 32);
  const rate = signal === 0x0A ? 1 : signal === 0x14 ? 2 : signal === 0x37 ? 5.5 : signal === 0x6E ? 11 : 0;
  // symbol index -> burst sample: symbol i+1 of the differential stream
  const end = phase + (pstart + 1 + lengthUs) * L;
  const f: DsssFrame = { preamble: kind, rate, lengthUs, hdrOk, end };
  if (!hdrOk || (rate !== 1 && rate !== 2)) return f;
  const nbytes = Math.floor(lengthUs * rate / 8);
  let pr: Uint8Array;
  if (rate === 1) {
    if (pstart + nbytes * 8 > nd) { f.cut = true; return f; }
    pr = raw.subarray(pstart, pstart + nbytes * 8);
  } else {
    if (pstart + nbytes * 4 > nd) { f.cut = true; return f; }
    pr = dqpsk(dRe, dIm, pstart, nbytes * 4);
  }
  const pb = descramble(pr, 0, nbytes * 8, hdrState);
  const psdu = new Uint8Array(nbytes);
  for (let i = 0; i < nbytes * 8; i++) psdu[i >> 3] |= pb[i] << (i & 7);
  f.psdu = psdu; f.fcsOk = fcsOk(psdu);
  return f;
}
