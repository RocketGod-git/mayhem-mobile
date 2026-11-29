/**
 * IEEE 802.15.4 2.4 GHz O-QPSK receiver (Zigbee, Thread, Matter) for every 802.15.4 channel inside a 20 Msps capture.
 *
 * Each channel is mixed down and decimated by 5 to 4 Msps (2 samples a chip) in one step: a 9-tap triangular filter
 * (two cascaded 5-sample boxcars, nulls right on the frequencies that fold onto the channel) whose taps already carry
 * the mixer, so a channel costs 9 complex multiplies per 5 input samples. The preamble (symbol 0 eight times) is
 * found by correlating with symbol 0 on every other sample while the channel holds a signal; only then are symbols decided
 * noncoherently against the 16 chip sequences (at whole and half sample offsets, with early/late timing tracking),
 * the SFD found, the frame read and its FCS (CRC-16/KERMIT) checked.
 */

const C0 = '11011001110000110101001000101110';
/** chip sequences of symbols 0..15 */
export const CHIPS: number[][] = [];
for (let s = 0; s < 8; s++) { const c = [...C0].map(Number); CHIPS.push(s ? [...c.slice(32 - 4 * s), ...c.slice(0, 32 - 4 * s)] : c); }
for (let s = 0; s < 8; s++) CHIPS.push(CHIPS[s].map((c, i) => c ^ (i & 1)));

export const ZB_RATE = 4e6;
export const ZB_OPT = { gate: 2.5, thr: 0.36, pre: 0.2, fail: 2 };
const SPC = 2; // samples per chip at 4 Msps
const SYM = 32 * SPC; // 64 samples per symbol

/** The baseband of a chip sequence: half-sine pulses two chips long, even chips on I and odd chips on Q (delayed one chip). */
export function zbWave(chips: number[], spc: number, frac: number): [Float32Array, Float32Array] {
  const n = chips.length * spc, I = new Float32Array(n), Q = new Float32Array(n);
  for (let m = 0; m < n; m++) {
    const t = (m + frac) / spc; // in chips
    for (let k = Math.max(0, Math.floor(t) - 1); k <= Math.min(chips.length - 1, Math.floor(t)); k++) {
      const tau = t - k;
      if (tau < 0 || tau >= 2) continue;
      const v = (chips[k] ? 1 : -1) * Math.sin(Math.PI * tau / 2);
      if (k & 1) Q[m] += v; else I[m] += v;
    }
  }
  return [I, Q];
}
// templates at whole-sample (0) and half-sample (1) timing, normalized
const T_RE: Float32Array[][] = [[], []], T_IM: Float32Array[][] = [[], []];
for (let ph = 0; ph < 2; ph++) for (let s = 0; s < 16; s++) {
  const [I, Q] = zbWave(CHIPS[s], SPC, ph / 2);
  let e = 0; for (let k = 0; k < SYM; k++) e += I[k] * I[k] + Q[k] * Q[k];
  const g = 1 / Math.sqrt(e);
  T_RE[ph].push(I.map(v => v * g)); T_IM[ph].push(Q.map(v => v * g));
}

export function crc16Kermit(b: Uint8Array, end = b.length): number {
  let crc = 0;
  for (let i = 0; i < end; i++) { crc ^= b[i]; for (let k = 0; k < 8; k++) crc = crc & 1 ? (crc >>> 1) ^ 0x8408 : crc >>> 1; }
  return crc;
}

export interface ZbFrame {
  /** 802.15.4 channel 11..26 */
  ch: number;
  psdu: Uint8Array;
  fcsOk: boolean;
  /** channel power over the noise, dB */
  snrDb: number;
  /** 4 Msps sample index of the preamble (channel-local) */
  at: number;
}

/** |correlation| of symbol s at half-sample position p (p >> 1 whole samples, p & 1 a half) in re/im. */
function corr(re: Float32Array, im: Float32Array, p: number, s: number): number {
  const b = p >> 1, tr = T_RE[p & 1][s], ti = T_IM[p & 1][s];
  let a = 0, c = 0;
  for (let k = 0; k < SYM; k++) { const xr = re[b + k], xi = im[b + k], yr = tr[k], yi = ti[k]; a += xr * yr + xi * yi; c += xi * yr - xr * yi; }
  return a * a + c * c;
}
function decide(re: Float32Array, im: Float32Array, p: number): [number, number] {
  let best = 0, bv = -1;
  for (let s = 0; s < 16; s++) { const v = corr(re, im, p, s); if (v > bv) { bv = v; best = s; } }
  return [best, bv];
}

/**
 * Symbol 0 against the samples at half-sample position p, in 8 segments of 8 samples summed noncoherently: a
 * carrier offset turns the phase across a 16 µs symbol (100 kHz is 10 radians) but barely within 2 µs. Squared, so
 * it compares with corr().
 */
function corrSeg(re: Float32Array, im: Float32Array, p: number): number {
  const b = p >> 1, tr = T_RE[p & 1][0], ti = T_IM[p & 1][0];
  let tot = 0;
  for (let g = 0; g < SYM; g += 8) {
    let a = 0, c = 0;
    for (let k = g; k < g + 8; k++) { const xr = re[b + k], xi = im[b + k], yr = tr[k], yi = ti[k]; a += xr * yr + xi * yi; c += xi * yr - xr * yi; }
    tot += Math.sqrt(a * a + c * c);
  }
  return tot * tot;
}

/**
 * The carrier offset (radians a sample) from three preamble symbols at half-sample position p: the samples times the
 * conjugate of symbol 0 leave a phasor turning at the offset, measured over 8 samples (unambiguous to ±250 kHz).
 */
function cfoAt(re: Float32Array, im: Float32Array, p: number): number {
  const b = p >> 1, tr = T_RE[p & 1][0], ti = T_IM[p & 1][0];
  let ar = 0, ai = 0;
  for (let s = 0; s < 3; s++) {
    const o = b + s * SYM;
    for (let k = 0; k + 8 < SYM; k++) {
      // z[k] = x[k] conj(t[k])
      const zr = re[o + k] * tr[k] + im[o + k] * ti[k], zi = im[o + k] * tr[k] - re[o + k] * ti[k];
      const wr = re[o + k + 8] * tr[k + 8] + im[o + k + 8] * ti[k + 8], wi = im[o + k + 8] * tr[k + 8] - re[o + k + 8] * ti[k + 8];
      ar += wr * zr + wi * zi; ai += wi * zr - wr * zi;
    }
  }
  return Math.atan2(ai, ar) / 8;
}

/**
 * Decodes the frame whose preamble starts near sample `from` of a linear 4 Msps segment: finds the symbol timing on the
 * preamble, reads symbols to the SFD, then the length and the PSDU. Returns the PSDU and the sample after it, or how
 * many samples the segment must hold for the whole frame once the length is known.
 */
export function zbDecodeAt(re: Float32Array, im: Float32Array, from: number): { psdu: Uint8Array; end: number } | { need: number } | null {
  const lim = 2 * (re.length - SYM - 2);
  // timing: the half-sample position over one symbol with the most symbol-0 correlation on three preamble symbols
  let pos = -1, pv = -1;
  for (let p = 2 * from; p < 2 * from + 2 * SYM; p++) {
    if (p + 2 * 4 * SYM >= lim) return null;
    const v = corrSeg(re, im, p + 2 * SYM) + corrSeg(re, im, p + 4 * SYM) + corrSeg(re, im, p + 6 * SYM);
    if (v > pv) { pv = v; pos = p; }
  }
  // take the carrier offset out (in place: the segment is the caller's copy), then the timing again, coherently
  const w = cfoAt(re, im, pos + 2 * SYM);
  if (Math.abs(w) > 1e-4) {
    const b0 = pos >> 1, sr = Math.cos(-w), si = Math.sin(-w);
    let cr = Math.cos(w * b0), ci = Math.sin(w * b0);
    for (let n = 0; n < re.length; n++) {
      const a = re[n], c = im[n];
      re[n] = a * cr - c * ci; im[n] = a * ci + c * cr;
      const t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t;
    }
    const c0 = pos;
    pv = -1;
    for (let p = c0 - 3; p <= c0 + 3; p++) {
      if (p < 0) continue;
      const v = corr(re, im, p + 2 * SYM, 0) + corr(re, im, p + 4 * SYM, 0) + corr(re, im, p + 6 * SYM, 0);
      if (v > pv) { pv = v; pos = p; }
    }
  }
  // symbols up to the SFD (0xA7: symbol 7 then 10)
  let prev = -1, n = 0, found = false;
  for (; n < 16 && pos < lim; n++, pos += 2 * SYM) {
    const [s] = decide(re, im, pos);
    if (prev === 7 && s === 10) { found = true; pos += 2 * SYM; break; }
    prev = s;
  }
  if (!found) return null;
  let eE = 0, eL = 0, eP = 0, k = 0;
  const sym = (): number => {
    if (pos + 2 >= lim || pos < 2) return -1;
    const [s, v] = decide(re, im, pos);
    eP += v; eE += corr(re, im, pos - 1, s); eL += corr(re, im, pos + 1, s);
    if ((++k & 3) === 0) { if (eE > eP && eE > eL) pos--; else if (eL > eP && eL > eE) pos++; eE = eL = eP = 0; }
    pos += 2 * SYM;
    return s;
  };
  const byte = (): number => { const lo = sym(), hi = sym(); return lo < 0 || hi < 0 ? -1 : lo | hi << 4; };
  const phr = byte();
  if (phr < 0) return null;
  const len = phr & 0x7F;
  if (len < 5) return null;
  const need = (pos >> 1) + 2 * len * SYM + SYM + 8;
  if (need > re.length) return { need };
  const psdu = new Uint8Array(len);
  for (let i = 0; i < len; i++) { const b = byte(); if (b < 0) return null; psdu[i] = b; }
  return { psdu, end: pos >> 1 };
}

/** 802.15.4 channels (11..26) whose center lies within maxOff of the tuned center. */
export function zbChannelsIn(centerHz: number, maxOff = 7.5e6): { ch: number; offHz: number }[] {
  const out: { ch: number; offHz: number }[] = [];
  for (let ch = 11; ch <= 26; ch++) { const off = (2405 + 5 * (ch - 11)) * 1e6 - centerHz; if (Math.abs(off) <= maxOff) out.push({ ch, offHz: off }); }
  return out;
}

const TRI = [1, 2, 3, 4, 5, 4, 3, 2, 1].map(v => v / 25);

const RING = 1 << 16, MASK = RING - 1;
/** samples after a preamble start before a first try: the timing search, up to 16 symbols to the SFD and the PHR */
const FIRST = 1_400;

/** One 802.15.4 channel inside the 20 Msps stream. */
export class ZbChannel {
  /** taps with the mixer folded in (the offset must be whole MHz, so the mixer repeats every 20 samples), by output phase (m mod 4): [phase][9] */
  private readonly w = new Float32Array(4 * 18);
  private readonly ringRe = new Float32Array(RING);
  private readonly ringIm = new Float32Array(RING);
  private readonly pwr = new Float32Array(RING);
  /** decimated samples produced */
  private m = 0;
  /** power over the last 64 samples */
  private rb = 0;
  private pending = -1;
  private pendingNeed = 0;
  private skipTo = 0;
  private floor = 0;
  frames = 0;
  triggers = 0;
  constructor(readonly ch: number, readonly offHz: number, private readonly onFrame: (f: ZbFrame) => void, readonly fs = 20e6) {
    const f = offHz / fs;
    for (let p = 0; p < 4; p++) for (let j = 0; j < 9; j++) {
      const n = 5 * p - 8 + j, a = -2 * Math.PI * f * n;
      this.w[p * 18 + 2 * j] = TRI[j] * Math.cos(a); this.w[p * 18 + 2 * j + 1] = TRI[j] * Math.sin(a);
    }
  }
  reset(): void { this.m = 0; this.g = 0; this.hist.fill(0); this.rb = 0; this.pending = -1; this.skipTo = 0; this.floor = 0; this.ringRe.fill(0); this.ringIm.fill(0); this.pwr.fill(0); }

  /** Feeds int8 I,Q at 20 Msps (tests and single-channel use: keeps its own history). */
  push(iq: Int8Array): void {
    const n = iq.length >> 1, xf = new Float32Array(2 * (8 + n));
    xf.set(this.hist);
    for (let j = 0; j < 2 * n; j++) xf[16 + j] = iq[j];
    this.feed(xf, this.g, n);
    this.hist.set(xf.subarray(2 * n, 2 * n + 16));
    this.g += n;
  }
  private readonly hist = new Float32Array(16);
  private g = 0;

  /**
   * Feeds float I,Q at 20 Msps: xf holds 8 samples of history and then n new ones, the first new one being sample g0
   * of the stream (several channels share one buffer). Output m is the filter's value at input 5m.
   */
  feed(xf: Float32Array, g0: number, n: number): void {
    const ringRe = this.ringRe, ringIm = this.ringIm, pwr = this.pwr, W = this.w;
    const m0 = this.m, end = g0 + n;
    let m = m0;
    // the filter, in a loop of its own (no branches: it is most of the cost)
    for (; 5 * m < end; m++) {
      // taps: inputs 5m-8 .. 5m, at local index 2 * (5m - 8 - g0 + 8)
      let q = 2 * (5 * m - g0);
      if (q < 0) q = 0; // (only before the stream's first 8 samples)
      let o = (m & 3) * 18, a = 0, b = 0;
      for (let j = 0; j < 9; j++, q += 2, o += 2) { const x = xf[q], y = xf[q + 1], u = W[o], v = W[o + 1]; a += x * u - y * v; b += x * v + y * u; }
      const k = m & MASK;
      ringRe[k] = a; ringIm[k] = b; pwr[k] = a * a + b * b;
    }
    // then the power, the floor and the trigger over the new samples
    let rb = this.rb, floor = this.floor;
    const gate = ZB_OPT.gate * 64;
    for (let t = m0; t < m; t++) {
      rb += pwr[t & MASK] - pwr[(t - 64) & MASK];
      if ((t & 15) === 0) {
        if ((t & 4095) === 0) { rb = 0; for (let j = t - 63; j <= t; j++) rb += pwr[j & MASK]; }
        // the noise floor: down fast, up only slowly (frames come and go, the floor stays)
        const wp = rb / 64;
        if (floor <= 0) floor = Math.max(wp, 1e-3);
        else if (wp < floor) floor = Math.max(1e-3, floor + 0.3 * (wp - floor)); else floor += 3e-4 * (wp - floor);
      }
      if (this.pending >= 0) {
        if (t + 1 >= this.pendingNeed) { this.m = t + 1; this.rb = rb; this.floor = floor; this.decode(); }
      } else if (!(t & 1) && t >= 128 && t >= this.skipTo && rb > gate * floor) {
        this.m = t + 1; this.rb = rb; this.floor = floor;
        this.look(t);
      }
    }
    this.m = m; this.rb = rb; this.floor = floor;
  }

  /**
   * The preamble trigger at sample m: the normalized correlation of the last 64 samples with symbol 0 (the preamble
   * symbol). Over 0.6 it is a preamble: random signals (noise, Wi-Fi) almost never correlate that well with a
   * 32-chip sequence.
   */
  looks = 0;
  private look(m: number): void {
    this.looks++;
    const re = this.ringRe, im = this.ringIm, tr = T_RE[0][0], ti = T_IM[0][0];
    const s0 = m - 63, w = s0 & MASK;
    if (w + 64 > RING) return; // (once every 16 ms: the window wraps the ring)
    // in 8-sample segments summed noncoherently (a carrier offset turns the phase across the symbol); the first half
    // first, then (rarely) the whole: half the work on the Wi-Fi that fills the channel
    let tot = 0, e = 0;
    for (let g = 0; g < 64; g += 8) {
      let a = 0, c = 0;
      for (let j = g, q = w + g; j < g + 8; j++, q++) { const ur = re[q], ui = im[q]; a += ur * tr[j] + ui * ti[j]; c += ui * tr[j] - ur * ti[j]; if (g < 32) e += ur * ur + ui * ui; }
      tot += Math.sqrt(a * a + c * c);
      if (g === 24 && tot * tot < ZB_OPT.pre * 0.5 * e) return;
    }
    if (tot * tot > ZB_OPT.thr * this.rb && this.notTone(m)) {
      this.pending = s0 - 2; this.pendingNeed = s0 + FIRST; this.triggers++;
    }
  }
  /** A preamble is periodic at 64 samples but not at 32; a carrier is periodic at both. */
  private notTone(m: number): boolean {
    let ar = 0, ai = 0, e = 0;
    for (let j = m - 95; j <= m; j++) {
      const a = j & MASK, b = (j - 32) & MASK;
      ar += this.ringRe[a] * this.ringRe[b] + this.ringIm[a] * this.ringIm[b];
      ai += this.ringIm[a] * this.ringRe[b] - this.ringRe[a] * this.ringIm[b];
      e += this.ringRe[a] ** 2 + this.ringIm[a] ** 2;
    }
    return Math.hypot(ar, ai) < 0.6 * e;
  }
  private decode(): void {
    const t0 = this.pending;
    const from = Math.max(t0 - 64, this.m - RING + 1);
    const n = this.m - from;
    const re = new Float32Array(n), im = new Float32Array(n);
    for (let j = 0; j < n; j++) { const k = (from + j) & MASK; re[j] = this.ringRe[k]; im[j] = this.ringIm[k]; }
    const r = zbDecodeAt(re, im, t0 - from);
    if (r && 'need' in r) { this.pendingNeed = from + r.need; return; }
    this.pending = -1;
    if (!r) { this.skipTo = t0 + ZB_OPT.fail * SYM; return; }
    const psdu = r.psdu, ok = crc16Kermit(psdu, psdu.length - 2) === (psdu[psdu.length - 2] | psdu[psdu.length - 1] << 8);
    let p = 0;
    const endAbs = from + r.end;
    for (let j = t0 + 2 * SYM; j < endAbs; j++) p += this.pwr[j & MASK];
    p /= Math.max(1, endAbs - t0 - 2 * SYM);
    const snrDb = Math.round(10 * Math.log10(Math.max(1e-9, p / Math.max(1e-9, this.floor) - 1)) * 10) / 10;
    this.skipTo = ok ? endAbs : t0 + ZB_OPT.fail * SYM;
    if (ok) this.frames++;
    this.onFrame({ ch: this.ch, psdu, fcsOk: ok, snrDb, at: t0 });
  }
}

// ---- the MAC header

export interface ZbMac {
  /** beacon, data, ack, command, multipurpose, fragment, extended */
  type: string;
  ft: number;
  seq?: number;
  dstPan?: number;
  srcPan?: number;
  /** short (4 hex digits) or extended (16 hex digits, most significant first) */
  dst?: string;
  src?: string;
  security: boolean;
  ackReq: boolean;
  pending: boolean;
  version: number;
  payload: Uint8Array;
  /** the MAC command id (command frames) */
  cmd?: number;
}
const FT_NAMES = ['beacon', 'data', 'ack', 'command', 'reserved', 'multipurpose', 'fragment', 'extended'];
const addrHex = (b: Uint8Array, i: number, n: number): string => { let s = ''; for (let k = n - 1; k >= 0; k--) s += b[i + k].toString(16).padStart(2, '0'); return s; };

/** Reads the MAC header of a frame with a good FCS (the FCS still on the end). */
export function zbParseMac(p: Uint8Array): ZbMac | null {
  if (p.length < 5) return null;
  const end = p.length - 2;
  const ft = p[0] & 7;
  if (ft === 5) return parseMultipurpose(p, end);
  // frame type 4 is reserved: some products put their own MAC on the 802.15.4 radio
  if (ft === 4) return { type: 'proprietary', ft, security: false, ackReq: false, pending: false, version: -1, payload: p.subarray(0, end) };
  const fc = p[0] | p[1] << 8;
  const security = !!(fc & 8), pending = !!(fc & 16), ackReq = !!(fc & 32), panComp = !!(fc & 64), seqSup = !!(fc & 0x100);
  const dam = (fc >> 10) & 3, version = (fc >> 12) & 3, sam = (fc >> 14) & 3;
  const r: ZbMac = { type: FT_NAMES[ft], ft, security, ackReq, pending, version, payload: new Uint8Array(0) };
  let i = 2;
  if (!(version === 2 && seqSup)) r.seq = p[i++];
  // PAN ID presence: 2003/2006 frames (version 0, 1) carry the source PAN unless PAN ID compression is set
  let dstPan = dam !== 0, srcPan = sam !== 0 && !panComp;
  if (version === 2) {
    // 802.15.4-2015 table 7-2
    if (dam && sam) { dstPan = !panComp; srcPan = false; if (dam === 3 && sam === 3) dstPan = !panComp; else if (!panComp) srcPan = false; }
    else if (dam && !sam) { dstPan = !panComp; srcPan = false; }
    else if (!dam && sam) { dstPan = false; srcPan = !panComp; }
    else { dstPan = panComp; srcPan = false; }
  }
  const need = (n: number): boolean => i + n <= end;
  if (dstPan) { if (!need(2)) return r; r.dstPan = p[i] | p[i + 1] << 8; i += 2; }
  if (dam === 2 || dam === 3) { const n = dam === 2 ? 2 : 8; if (!need(n)) return r; r.dst = addrHex(p, i, n); i += n; }
  if (srcPan) { if (!need(2)) return r; r.srcPan = p[i] | p[i + 1] << 8; i += 2; }
  else if (sam && r.dstPan !== undefined && version < 2) r.srcPan = r.dstPan;
  if (sam === 2 || sam === 3) { const n = sam === 2 ? 2 : 8; if (!need(n)) return r; r.src = addrHex(p, i, n); i += n; }
  if (security) {
    // auxiliary security header: control, frame counter, key identifier
    if (!need(5)) return r;
    const sc = p[i], kim = (sc >> 3) & 3, counterSup = version === 2 && !!(sc & 0x20);
    i += 1 + (counterSup ? 0 : 4) + [0, 1, 5, 9][kim];
  }
  if (ft === 3 && !security && i < end) r.cmd = p[i];
  r.payload = p.subarray(Math.min(i, end), end);
  return r;
}

/** 802.15.4-2015 multipurpose frames (frame type 5): a one-byte frame control unless the long-FC bit is set. */
function parseMultipurpose(p: Uint8Array, end: number): ZbMac {
  const longFc = !!(p[0] & 8);
  const fc = longFc ? p[0] | p[1] << 8 : p[0];
  const dam = (fc >> 4) & 3, sam = (fc >> 6) & 3;
  const panPresent = longFc && !!(fc & 0x100), security = longFc && !!(fc & 0x200), seqSup = longFc && !!(fc & 0x400);
  const r: ZbMac = { type: 'multipurpose', ft: 5, security, ackReq: longFc && !!(fc & 0x4000), pending: longFc && !!(fc & 0x800), version: longFc ? (fc >> 12) & 3 : 2, payload: new Uint8Array(0) };
  let i = longFc ? 2 : 1;
  if (!seqSup) r.seq = p[i++];
  if (panPresent && i + 2 <= end) { r.dstPan = p[i] | p[i + 1] << 8; i += 2; }
  if (dam >= 2) { const n = dam === 2 ? 2 : 8; if (i + n <= end) { r.dst = addrHex(p, i, n); i += n; } }
  if (sam >= 2) { const n = sam === 2 ? 2 : 8; if (i + n <= end) { r.src = addrHex(p, i, n); i += n; } }
  r.payload = p.subarray(Math.min(i, end), end);
  return r;
}

/** What the payload says above the MAC: Zigbee NWK (frame control, addresses, security), 6LoWPAN (Thread/Matter). */
export function zbUpper(m: ZbMac): string {
  const p = m.payload;
  if (m.security) return 'MAC-encrypted';
  if (m.ft === 0) {
    // beacon payload: superframe spec(2) GTS(1) pending(1) then the Zigbee beacon payload (protocol id 0)
    if (p.length >= 4 + 15 && p[4] === 0) return 'Zigbee beacon';
    if (p.length >= 4 + 4 && p[4] === 3) return 'Thread beacon';
    return 'beacon';
  }
  if (m.ft !== 1 || !p.length) return '';
  const d = p[0];
  if ((d & 0xE0) === 0x60 || d === 0x41 || (d & 0xC0) === 0x80 || (d & 0xF8) === 0xC0 || (d & 0xF8) === 0xE0) return '6LoWPAN (Thread/Matter)';
  if (p.length >= 8) {
    const nfc = p[0] | p[1] << 8, ntype = nfc & 3, proto = (nfc >> 2) & 15;
    if ((proto === 2 || proto === 3) && ntype <= 1) return (nfc & 0x200 ? 'Zigbee NWK, encrypted' : 'Zigbee NWK') + (ntype === 1 ? ' command' : '');
  }
  return '';
}
