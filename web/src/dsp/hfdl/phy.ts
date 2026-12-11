/**
 * HFDL (HF Data Link, ARINC 635 / ICAO Annex 10 Vol III) physical layer: our own implementation of the burst format.
 *
 * A burst is 1800 symbols a second of PSK on a carrier 1440 Hz above the assigned (USB) frequency:
 * - a prekey of 448 symbols (the receiver does not use its contents), then the preamble: the 127-symbol sequence A twice
 *   (A1, A2), M1 (127 symbols, one of eight cyclic shifts of a second m-sequence; the shift says the data rate and the
 *   interleaver: single or double slot), M2 (the first 15 symbols of the same shift) and nine 15-symbol probes T;
 * - then data segments of 30 symbols, each followed by a probe T: 72 segments in a single slot, 168 in a double slot.
 * Every preamble and probe symbol is BPSK (bit 0 = +1). Data is BPSK (300 and 600 bps), 4-PSK (1200) or 8-PSK (1800),
 * Gray mapped (bits most significant first), each data symbol turned by π when a 15-stage scrambler (x^15 + x + 1
 * taps 14 and 0, start 0x6959, restarted every 120 data symbols) gives a 1. Under that, a K = 7 rate 1/2 convolutional
 * code (0x6D, 0x4F, newest bit least significant), at 300 bps each coded bit sent twice, and a 40-row block
 * interleaver (written down the rows with the column stepping back 17 or 23 each bit, read with the row stepping 9).
 * The bits inside the code are octets sent least significant bit first.
 *
 * These details follow the published format as dumphfdl reads it (we read that project to learn the format, the code
 * here is our own). They are verified here by exact round trips on synthetic bursts only: no on-air HFDL recording
 * has been checked against this file yet.
 */

export const HFDL_SYMBOL_RATE = 1800;
/** The carrier sits this far above the assigned frequency (the channel is upper sideband). */
export const HFDL_CARRIER_HZ = 1440;
export const PREKEY_LEN = 448, A_LEN = 127, M_LEN = 127, M2_LEN = 15, T_LEN = 15, PRE_T_CNT = 9, DATA_LEN = 30;
export const SEGS_SINGLE = 72, SEGS_DOUBLE = 168;
/** Symbols before the first data segment, from the start of A1. */
export const PREAMBLE_LEN = 2 * A_LEN + M_LEN + M2_LEN + PRE_T_CNT * T_LEN;

/** The eight burst kinds M1 names, in order: bits a symbol (1 BPSK, 2 4-PSK, 3 8-PSK), repeats of each coded bit,
 *  data segments, the interleaver's column step, and the user data rate (bps). */
export interface HfdlMode { idx: number; arity: 1 | 2 | 3; rep: 1 | 2; segs: number; shift: number; bps: number; slots: 1 | 2 }
export const HFDL_MODES: HfdlMode[] = [
  { idx: 0, arity: 1, rep: 2, segs: SEGS_SINGLE, shift: 17, bps: 300, slots: 1 },
  { idx: 1, arity: 1, rep: 1, segs: SEGS_SINGLE, shift: 17, bps: 600, slots: 1 },
  { idx: 2, arity: 2, rep: 1, segs: SEGS_SINGLE, shift: 17, bps: 1200, slots: 1 },
  { idx: 3, arity: 3, rep: 1, segs: SEGS_SINGLE, shift: 17, bps: 1800, slots: 1 },
  { idx: 4, arity: 1, rep: 2, segs: SEGS_DOUBLE, shift: 23, bps: 300, slots: 2 },
  { idx: 5, arity: 1, rep: 1, segs: SEGS_DOUBLE, shift: 23, bps: 600, slots: 2 },
  { idx: 6, arity: 2, rep: 1, segs: SEGS_DOUBLE, shift: 23, bps: 1200, slots: 2 },
  { idx: 7, arity: 3, rep: 1, segs: SEGS_DOUBLE, shift: 23, bps: 1800, slots: 2 },
];
/** Symbols in a whole burst of this mode, from the start of A1 (the prekey not counted). */
export const burstSymbols = (m: HfdlMode) => PREAMBLE_LEN + m.segs * (DATA_LEN + T_LEN);
/** Coded bits a burst carries (repeats counted), and the user bits under the code. */
export const codedBits = (m: HfdlMode) => m.segs * DATA_LEN * m.arity;
export const infoBits = (m: HfdlMode) => codedBits(m) / (2 * m.rep);
/** The most octets a burst can carry with the code's six tail bits left zero. */
export const payloadOctets = (m: HfdlMode) => Math.floor((infoBits(m) - 6) / 8);

// ---- the known sequences (bits; 0 is sent as +1, 1 as -1) ----
const bitsOf = (octets: number[], n: number) => { const o: number[] = []; for (const b of octets) for (let i = 7; i >= 0; i--) o.push((b >> i) & 1); return o.slice(0, n); };
/** A (sent twice): a 127-bit m-sequence. */
export const A_BITS = bitsOf([0x5B, 0xBC, 0x74, 0x57, 0x03, 0xD9, 0x89, 0x39, 0xF2, 0x08, 0xD5, 0x36, 0x94, 0x2C, 0x32, 0xFE], A_LEN);
/** The sequence M1 and M2 are shifts of. */
const M_BASE = bitsOf([0x76, 0xF4, 0x59, 0x7C, 0x40, 0xCD, 0x8E, 0x75, 0xC2, 0x60, 0xAB, 0x49, 0x4F, 0x23, 0x50, 0xFE], M_LEN);
const M_SHIFTS = [72, 82, 113, 123, 61, 103, 93, 9];
/** M1 for each mode (127 bits). */
export const M1_BITS: number[][] = M_SHIFTS.map(s => Array.from({ length: M_LEN }, (_, j) => M_BASE[(s + j) % M_LEN]));
/** The probe T. */
export const T_BITS = [0, 0, 0, 1, 0, 0, 1, 1, 0, 1, 0, 1, 1, 1, 1];
export const bpsk = (b: number) => (b ? -1 : 1);

// ---- the scrambler ----
/** The scrambler's 120 bits (it restarts every 120 data symbols). */
export const SCRAMBLER: Uint8Array = (() => {
  const o = new Uint8Array(120);
  let v = 0x6959;
  for (let i = 0; i < 120; i++) { const b = ((v >> 14) ^ v) & 1; v = ((v << 1) | b) & 0x7FFF; o[i] = b; }
  return o;
})();

// ---- the interleaver ----
const ROWS = 40, POP_ROW_STEP = 9;
const permCache = new Map<number, { push: Int32Array; pop: Int32Array }>();
/**
 * The interleaver as two orders over its table (row * columns + column): `push[j]` is where the j-th bit sent goes,
 * `pop[i]` where the i-th bit into the decoder comes from.
 */
export function interleaver(m: HfdlMode): { push: Int32Array; pop: Int32Array } {
  const hit = permCache.get(m.idx); if (hit) return hit;
  const n = codedBits(m), cols = n / ROWS;
  const push = new Int32Array(n), pop = new Int32Array(n);
  let r = 0, c = 0;
  for (let j = 0; j < n; j++) {
    push[j] = r * cols + c;
    r++; if (r === ROWS) { r = 0; c++; }
    c -= m.shift; if (c < 0) c += cols;
  }
  r = 0; c = 0;
  for (let i = 0; i < n; i++) { pop[i] = r * cols + c; r = (r + POP_ROW_STEP) % ROWS; if (r === 0) c++; }
  const out = { push, pop };
  permCache.set(m.idx, out);
  return out;
}

// ---- the convolutional code ----
const POLY_A = 0x6D, POLY_B = 0x4F;
const par7 = (x: number) => { x &= 0x7F; x ^= x >> 4; x ^= x >> 2; x ^= x >> 1; return x & 1; };
/** The two code bits for each register value (7 bits, newest least significant). */
const OUT_A = new Uint8Array(128), OUT_B = new Uint8Array(128);
for (let r = 0; r < 128; r++) { OUT_A[r] = par7(r & POLY_A); OUT_B[r] = par7(r & POLY_B); }

export function convEncode(bits: ArrayLike<number>): Uint8Array {
  const o = new Uint8Array(2 * bits.length);
  let reg = 0;
  for (let i = 0; i < bits.length; i++) { reg = ((reg << 1) | bits[i]) & 0x7F; o[2 * i] = OUT_A[reg]; o[2 * i + 1] = OUT_B[reg]; }
  return o;
}

/**
 * Soft Viterbi decoding of the rate 1/2 code from state 0: `soft[k]` > 0 means coded bit k looks like 0. Ends on the
 * best state (a burst padded with zeros ends on state 0 anyway).
 */
export function viterbi(soft: ArrayLike<number>, nBits: number): Uint8Array {
  const NEG = -1e30;
  let pm = new Float64Array(64).fill(NEG), nm = new Float64Array(64);
  pm[0] = 0;
  const dec = new Uint8Array(nBits * 64);
  for (let t = 0; t < nBits; t++) {
    const s0 = soft[2 * t], s1 = soft[2 * t + 1];
    for (let s = 0; s < 64; s++) {
      // s = ((p << 1) | b) & 63: the predecessors are p = s >> 1 and p + 32, the input bit b = s & 1
      const p0 = s >> 1, p1 = p0 | 32;
      const r0 = ((p0 << 1) | (s & 1)) & 0x7F, r1 = ((p1 << 1) | (s & 1)) & 0x7F;
      const m0 = pm[p0] + (OUT_A[r0] ? -s0 : s0) + (OUT_B[r0] ? -s1 : s1);
      const m1 = pm[p1] + (OUT_A[r1] ? -s0 : s0) + (OUT_B[r1] ? -s1 : s1);
      if (m1 > m0) { nm[s] = m1; dec[t * 64 + s] = 1; } else { nm[s] = m0; dec[t * 64 + s] = 0; }
    }
    const tmp = pm; pm = nm; nm = tmp;
  }
  let s = 0; for (let k = 1; k < 64; k++) if (pm[k] > pm[s]) s = k;
  const out = new Uint8Array(nBits);
  for (let t = nBits - 1; t >= 0; t--) { out[t] = s & 1; s = (s >> 1) | (dec[t * 64 + s] << 5); }
  return out;
}

// ---- symbols ----
/** Gray mapping: the phase index (of 2^arity) for each bit group (most significant bit first). */
const grayDecode = (g: number) => { let n = g; while (g >>= 1) n ^= g; return n; };
const PHASE_OF: number[][] = [[], [0, 1], [0, 1, 3, 2].map((_, v) => grayDecode(v)), [0, 1, 2, 3, 4, 5, 6, 7].map(v => grayDecode(v))];
/** The constellation of each arity as [re, im] points, index = bit group. */
export const CONSTELLATION: [number, number][][] = [1, 2, 3].reduce((acc, a) => {
  const M = 1 << a;
  acc[a] = Array.from({ length: M }, (_, v) => { const k = PHASE_OF[a][v]; return [Math.cos(2 * Math.PI * k / M), Math.sin(2 * Math.PI * k / M)] as [number, number]; });
  return acc;
}, [[]] as [number, number][][]);

/**
 * A whole burst as complex symbols (interleaved re, im), from the start of the prekey: `payload` padded with zeros to
 * the mode's capacity. For tests and tools: the transmit side of everything the receiver undoes.
 */
export function hfdlBurstSymbols(payload: ArrayLike<number>, m: HfdlMode, prekey = true): Float32Array {
  const nInfo = infoBits(m);
  if (payload.length > payloadOctets(m)) throw new Error(`HFDL: ${payload.length} octets do not fit a ${m.bps} bps burst`);
  const u = new Uint8Array(nInfo);
  for (let i = 0; i < payload.length; i++) for (let k = 0; k < 8; k++) u[8 * i + k] = (payload[i] >> k) & 1;
  const coded = convEncode(u);
  const seq = m.rep === 2 ? Uint8Array.from({ length: 2 * coded.length }, (_, i) => coded[i >> 1]) : coded;
  const { push, pop } = interleaver(m);
  const table = new Uint8Array(seq.length);
  for (let i = 0; i < seq.length; i++) table[pop[i]] = seq[i];
  const sent = new Uint8Array(seq.length);
  for (let j = 0; j < seq.length; j++) sent[j] = table[push[j]];
  const out: number[] = [];
  const b1 = (b: number) => out.push(bpsk(b), 0);
  if (prekey) for (let i = 0; i < PREKEY_LEN; i++) b1(T_BITS[i % T_LEN]);
  A_BITS.forEach(b1); A_BITS.forEach(b1); M1_BITS[m.idx].forEach(b1); M1_BITS[m.idx].slice(0, M2_LEN).forEach(b1);
  for (let t = 0; t < PRE_T_CNT; t++) T_BITS.forEach(b1);
  let j = 0, d = 0;
  for (let s = 0; s < m.segs; s++) {
    for (let k = 0; k < DATA_LEN; k++, d++) {
      let v = 0; for (let q = 0; q < m.arity; q++) v = (v << 1) | sent[j++];
      const [re, im] = CONSTELLATION[m.arity][v], f = SCRAMBLER[d % 120] ? -1 : 1;
      out.push(re * f, im * f);
    }
    T_BITS.forEach(b1);
  }
  return new Float32Array(out);
}

/**
 * The receiver's last step: soft values for each data symbol's bits (in the order sent, > 0 meaning 0) back to the
 * octets under the code. `soft` holds codedBits(m) values.
 */
export function hfdlDecodeSoft(soft: Float32Array, m: HfdlMode): Uint8Array {
  const { push, pop } = interleaver(m);
  const n = soft.length, table = new Float32Array(n);
  for (let j = 0; j < n; j++) table[push[j]] = soft[j];
  const nIn = n / m.rep, vin = new Float32Array(nIn);
  for (let i = 0; i < nIn; i++) vin[i] = m.rep === 2 ? table[pop[2 * i]] + table[pop[2 * i + 1]] : table[pop[i]];
  const bits = viterbi(vin, nIn / 2);
  const out = new Uint8Array(Math.ceil(bits.length / 8));
  for (let i = 0; i < bits.length; i++) out[i >> 3] |= bits[i] << (i & 7);
  return out;
}

/** CRC-16 as HFDL frames carry it (the X.25 one: reflected 0x1021, start and final XOR 0xFFFF, low octet first). */
export function hfdlFcs(b: ArrayLike<number>, from: number, to: number): number {
  let c = 0xFFFF;
  for (let i = from; i < to; i++) { c ^= b[i]; for (let k = 0; k < 8; k++) c = c & 1 ? (c >>> 1) ^ 0x8408 : c >>> 1; }
  return c ^ 0xFFFF;
}
/** Whether the two octets after [from, to) are that range's frame check. */
export const fcsOk = (b: ArrayLike<number>, from: number, to: number) => to + 2 <= b.length && (b[to] | (b[to + 1] << 8)) === hfdlFcs(b, from, to);
