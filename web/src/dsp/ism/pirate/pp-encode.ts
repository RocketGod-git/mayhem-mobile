/**
 * Encoders for ProtoPirate's EMULATE: the inverse of the receive decoders, built from the published algorithms, so
 * the next press of a remote can be transmitted with its counter stepped on. Each encoder returns a pulse train in
 * the Flipper `.sub` convention (signed microseconds, positive = carrier on / tone high, negative = off / tone low),
 * which `toSub` writes to a file and `KeyDecoders.feedPulses` reads straight back - so every encoder round-trips
 * through the very decoder that heard the fob. Pure functions, no DOM, no radio: the caller (tx.ts path) turns the
 * pulses into IQ, and the app's TX gate and safety modal decide whether a single one ever reaches the air.
 *
 * KeeLoq re-encrypts with the manufacturer key; Security+ re-obfuscates with its published encoding; fixed-code
 * remotes (Princeton and the like) are sent as heard. A protocol with no encoder here has its EMULATE button
 * disabled with the reason shown, never hidden.
 */
import { KeeLoq, MASK64, M32, PPMath, PPKeys } from './pp-base.js';
import { kiaV5MixerEncode, kiaV5Crc } from './kia-v5.js';
import { kiaV6EncryptPayload } from './kia-v6.js';
import { renaultV0BuildKey } from './renault-v0.js';
import { fiatV1Authenticator, knownKeys as fiatV1KnownKeys } from './fiat-v1.js';
import { PPAut64, type PPAut64Key } from './aut64.js';
import { PPVag } from './vag.js';

// ---------------------------------------------------------------------------
// A LevelDuration list, the form ProtoPirate's C encoders build their upload in (protocols_common.c pp_emit /
// pp_emit_merge): pp_emit appends a pulse, pp_emit_merge folds it into the previous one when the level matches.
// `ldToPulses` writes the list out as the signed microseconds a Flipper `.sub` carries.
// ---------------------------------------------------------------------------
interface LD { level: boolean; us: number }
/** pp_emit: append a pulse, never merging. */
function ldEmit(up: LD[], level: boolean, us: number): void { up.push({ level, us }); }
/** pp_emit_merge: fold into the previous pulse when its level matches, else append. */
function ldMerge(up: LD[], level: boolean, us: number): void {
  const last = up[up.length - 1];
  if (last && last.level === level) last.us += us; else up.push({ level, us });
}
/** pp_emit_short_pairs: (high te)(low te) repeated. */
function ldShortPairs(up: LD[], te: number, pairs: number): void { for (let p = 0; p < pairs; p++) { ldEmit(up, true, te); ldEmit(up, false, te); } }
/** The signed-microsecond pulse train (positive high, negative low) for a built LevelDuration list. */
function ldToPulses(up: LD[]): number[] { return up.map(x => (x.level ? x.us : -x.us)); }

/** CRC-8 with the Kia poly 0x7F (lib/subghz/blocks/math.c crc8). */
const crc8poly = (bytes: number[]): number => PPMath.crc8(bytes, 0x7F, 0x00);

/** A ready-to-send transmission: the pulse train, whether it is frequency- or on-off-keyed, where, and the fields a
 *  Flipper `.sub` key file would carry for it. */
export interface PPTx {
  pulses: number[];
  fsk: boolean;
  /** FSK deviation (Hz); 0 for OOK. Picks the Flipper preset in `toSub`. */
  shiftHz: number;
  /** The key-file fields (Protocol, Bit, Key, Sn, Btn, Cnt, Preset) a decoded `.sub` would hold, for export. */
  fields: Record<string, string>;
}

const u64 = (v: bigint): bigint => v & MASK64;
const hex16 = (v: bigint): string => u64(v).toString(16).toUpperCase().padStart(16, '0');

/** Transmit a value most-significant bit first through a per-bit pulse maker. */
function bitsMsb(data: bigint, n: number, one: () => void, zero: () => void): void {
  for (let i = n - 1; i >= 0; i--) ((data >> BigInt(i)) & 1n ? one : zero)();
}

// ---------------------------------------------------------------------------
// Princeton PT2262 and the EV1527-style fixed-code remotes (ism SPrinceton)
// ---------------------------------------------------------------------------

/**
 * A 24-bit fixed code: 20-bit serial (the DIP address) and a 4-bit button, sent as heard. te 390/1170 us, bit 1 =
 * long-high short-low, bit 0 = short-high long-low, closed with the long sync gap the next frame reuses.
 * Round-trips through SPrinceton -> parseRemote (serial = data>>4, btn = data&0xF).
 */
export function princetonEncode(serial: number, button: number, teShort = 390, repeats = 4): PPTx {
  const teLong = teShort * 3;
  const data = ((serial & 0xFFFFF) << 4) | (button & 0xF);
  const pulses: number[] = [];
  const frame = () => {
    bitsMsb(BigInt(data >>> 0), 24, () => pulses.push(teLong, -teShort), () => pulses.push(teShort, -teLong));
    pulses.push(teShort, -teShort * 31);   // one closing mark then the long sync gap (also the next frame's sync)
  };
  for (let r = 0; r < Math.max(1, repeats); r++) frame();
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Princeton', Bit: '24', Key: hex16(BigInt(data >>> 0)), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), TE: String(teShort), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// KeeLoq HCS2xx/3xx rolling code (ism SKeeloq)
// ---------------------------------------------------------------------------

/** The manufacturer-key learning the keystore scan applies, so a chosen key encrypts the way its receiver decrypts. */
export type KeeloqLearn = 'simple' | 'normal';

/** The hopping word for one press: {button, 2-bit OVR=0, 10-bit serial check, 16-bit counter}, encrypted. */
export function keeloqHop(serial: number, button: number, counter: number, learnedKey: bigint): bigint {
  const disc = serial & 0x3FF;
  const plain = ((BigInt(button & 0xF) << 28n) | (BigInt(disc) << 16n) | BigInt(counter & 0xFFFF)) & M32;
  return KeeLoq.encrypt(plain, learnedKey) & M32;
}

/** The learned key for a manufacturer key and its learning type (mirrors keeloqScan). */
export function keeloqLearnedKey(fix: bigint, mkey: bigint, learn: KeeloqLearn): bigint {
  return learn === 'normal' ? KeeLoq.normalLearning(fix, mkey) : mkey;
}

/**
 * One KeeLoq press: fixed = {button(4) | serial(28)}, hop = encrypt(press, learned key). On the wire the 64 bits are
 * sent LSB first (so stored reversed), te 400/800 us, after a run-in of short pairs and a header gap. Round-trips
 * through SKeeloq -> parseRemote keeloqScan (which recovers button, the 10-bit serial check and the counter).
 */
export function keeloqEncode(serial: number, button: number, counter: number, learnedKey: bigint, teShort = 400, repeats = 3): PPTx {
  const fix = ((BigInt(button & 0xF) << 28n) | BigInt(serial & 0x0FFFFFFF)) & M32;
  const hop = keeloqHop(serial, button, counter, learnedKey);
  const rev = ((fix << 32n) | hop) & MASK64;          // button | serial | encrypted (the value SKeeloq reverses on air)
  const data = PPMath.reverseKey(rev, 64);            // what SKeeloq collects into decodeData (LSB first on air)
  const teLong = teShort * 2;
  const pulses: number[] = [];
  const frame = () => {
    for (let i = 0; i < 11; i++) pulses.push(teShort, -teShort);   // preamble pairs
    pulses.push(teShort, -teShort * 10);                            // header gap
    bitsMsb(data, 64, () => pulses.push(teShort, -teLong), () => pulses.push(teLong, -teShort));
    pulses.push(teShort, -teShort * 10);                            // close the frame (end of TX gap)
  };
  for (let r = 0; r < Math.max(1, repeats); r++) frame();
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'KeeLoq', Bit: '64', Key: hex16(data), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Security+ 1.0 (ism SSecplusV1): two base-three packets, run-length on the wire
// ---------------------------------------------------------------------------

/** One Security+ 1.0 base-three digit on the air: a (low, high) pair whose widths name the digit. te 500 us. */
function secV1Digit(d: number, pulses: number[], te = 500): void {
  // digit 0: low 3te, high 1te ; digit 1: low 2te, high 2te ; digit 2: low 1te, high 3te
  if (d === 0) pulses.push(-te * 3, te);
  else if (d === 1) pulses.push(-te * 2, te * 2);
  else pulses.push(-te, te * 3);
}

/**
 * Build the trinary digits a Security+ 1.0 remote sends for a fixed code and rolling counter (twenty digits each,
 * split across two halves of ten). The counter and fixed code are interleaved; the fixed code is obscured by the
 * running total, undone by the decoder.
 */
export function secplusV1Digits(rolling: number[], fixed: number[]): { packet1: number[]; packet2: number[] } {
  // The decoder folds each half with its own running total (acc resets at the half boundary), so the encoder must too.
  const packet = (off: number): number[] => {
    const out: number[] = [];
    let acc = 0;
    for (let i = 0; i < 10; i++) {
      const a = rolling[off + i]; out.push(a); acc += a;
      // decoder recovers b = (60 + sent - acc) % 3, then adds that recovered digit to its own running total
      const b = (fixed[off + i] + acc) % 3; out.push(b); acc += fixed[off + i];
    }
    return out;
  };
  return { packet1: packet(0), packet2: packet(10) };
}

/**
 * Security+ 1.0 as OOK pulses: header gap, a start mark naming the packet, then twenty-one symbols, for both halves.
 * Round-trips through SSecplusV1 (fires once both halves are in). te 500 us.
 */
export function secplusV1Encode(rolling: number[], fixed: number[], te = 500, repeats = 1): PPTx {
  const { packet1, packet2 } = secplusV1Digits(rolling, fixed);
  const pulses: number[] = [];
  const half = (startHigh: number, digits: number[]) => {
    pulses.push(startHigh);                        // the start mark (short = packet 1, long = packet 2)
    for (const d of digits) secV1Digit(d, pulses); // each digit is a (low, high) pair
    pulses.push(-te * 120);                        // the long gap that ends this packet and heads the next
  };
  for (let r = 0; r < Math.max(1, repeats); r++) {
    half(te, packet1);          // packet 1 start bit is a short high; the leading quiet heads it
    half(te * 3, packet2);      // packet 2 start bit is a long high
  }
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Secplus_v1', Bit: '42', Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

/** The rolling counter as its twenty base-three digits, most significant first (the form the decoder folds in). */
export function toBase3(value: number, digits: number): number[] {
  const out = new Array<number>(digits).fill(0);
  let v = value >>> 0;
  for (let i = digits - 1; i >= 0; i--) { out[i] = v % 3; v = Math.floor(v / 3); }
  return out;
}

// ---------------------------------------------------------------------------
// Kia / Suzuki / Honda family car keys (ProtoPirate protocols/kia_v0.c, kia_v1.c, kia_v2.c)
//
// These fobs carry the counter and button in plain fields, guarded only by a checksum the decoder recomputes, so
// the next press is built by setting the counter to the one heard plus one and recomputing the checksum - no
// manufacturer key is involved. Each builder reproduces the C encoder's LevelDuration upload exactly, so the pulse
// train round-trips through the very decoder (PPKiaV0 / PPKiaV1 / PPKiaV2) that heard the fob.
// ---------------------------------------------------------------------------

/** One Manchester data bit the way the Kia V1/V2 C encoders lay it on the wire: (bit, te) then (!bit, te). */
function manchesterPairs(pulses: number[], data: bigint, bits: number, te: number): void {
  for (let i = bits; i > 1; i--) {
    const bit = Number((data >> BigInt(i - 2)) & 1n);
    pulses.push(bit ? te : -te, bit ? -te : te);
  }
}

/** One PWM data bit the way the Kia V0 C encoder lays it (FM): a high then a low, each long for a 1, short for a 0. */
function pwmPairs(pulses: number[], data: bigint, bits: number, teShort: number, teLong: number): void {
  for (let i = bits - 1; i >= 0; i--) { const d = ((data >> BigInt(i)) & 1n) ? teLong : teShort; pulses.push(d, -d); }
}

/** short pairs: (te)(-te) repeated (pp_emit_short_pairs). */
function shortPairs(pulses: number[], te: number, count: number): void { for (let i = 0; i < count; i++) pulses.push(te, -te); }

/** The Kia V0 "Kia" 61-bit word: 0x0F marker, 16-bit counter, 28-bit serial, 4-bit button, 8-bit CRC (poly 0x7F). */
function kiaV0Raw(serial: number, button: number, counter: number, crc: number): bigint {
  const high = (0x0F000000 | ((counter & 0xFFFF) << 8) | ((serial >>> 20) & 0xFF)) >>> 0;
  const low = (((serial & 0x000FFFFF) << 12) | ((button & 0x0F) << 8) | (crc & 0xFF)) >>> 0;
  return ((BigInt(high) << 32n) | BigInt(low)) & MASK64;
}
const kiaV0Crc = (data: bigint): number => crc8poly([48, 40, 32, 24, 16, 8].map(s => Number((data >> BigInt(s)) & 0xFFn)));

/**
 * Kia V0 (Kia type): FM, PWM at 250 / 500 us. A 750 us sync pair, a long preamble of short pairs, the 61-bit word,
 * a 1500 us pair, a short tail preamble, the word again, and a closing mark. Round-trips through PPKiaV0.
 */
export function kiaV0Encode(serial: number, button: number, counter: number): PPTx {
  const data = kiaV0Raw(serial, button, counter, kiaV0Crc(kiaV0Raw(serial, button, counter, 0)));
  const te = 250, teLong = 500, pulses: number[] = [];
  pulses.push(750, -750);
  shortPairs(pulses, te, 0x13F);
  pwmPairs(pulses, data, 61, te, teLong);
  pulses.push(1500, -1500);
  shortPairs(pulses, te, 0x0F);
  pwmPairs(pulses, data, 61, te, teLong);
  pulses.push(1000);
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: 'Kia V0', Bit: '61', Key: hex16(data), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

/** crc4 nibble fold, add offset (kia_v1_crc4 / kia_v2 crc). */
const kiaCrc4 = (bytes: number[], offset: number): number => ((bytes.reduce((c, b) => c ^ ((b & 0x0F) ^ (b >>> 4)), 0)) + offset) & 0x0F;

/**
 * Kia V1: AM, Manchester at 800 / 1600 us after a long-pair header. 57-bit word: 32-bit serial, 8-bit button,
 * 12-bit counter, 4-bit CRC. Round-trips through PPKiaV1.
 */
export function kiaV1Encode(serial: number, button: number, counter: number, bursts = 3): PPTx {
  const s = serial >>> 0, cnt = counter & 0xFFF, cntHigh = (cnt >> 8) & 0xF;
  const crc = kiaCrc4([(s >>> 24) & 0xFF, (s >>> 16) & 0xFF, (s >>> 8) & 0xFF, s & 0xFF, button & 0xFF, cnt & 0xFF, cntHigh], 1);
  const data = ((BigInt(s) << 24n) | (BigInt(button & 0xFF) << 16n) | (BigInt(cnt & 0xFF) << 8n) | (BigInt(cntHigh) << 4n) | BigInt(crc)) & MASK64;
  const teShort = 800, teLong = 1600, pulses: number[] = [];
  for (let b = 0; b < Math.max(1, bursts); b++) {
    if (b > 0) pulses.push(-25_000);
    for (let i = 0; i < 90; i++) pulses.push(-teLong, teLong);
    pulses.push(-teShort);
    manchesterPairs(pulses, data, 57, teShort);
  }
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Kia V1', Bit: '57', Key: data.toString(16).toUpperCase().padStart(15, '0'), Serial: String(s), Btn: (button & 0xFF).toString(16).toUpperCase(), Cnt: cnt.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

/**
 * Kia V2: AM, Manchester at 500 / 1000 us after a long header. 53-bit word: serial, 4-bit button, a 12-bit counter
 * stored nibble-swapped, 4-bit CRC. Round-trips through PPKiaV2.
 */
export function kiaV2Encode(serial: number, button: number, counter: number, bursts = 2): PPTx {
  const s = serial >>> 0, cnt = counter & 0xFFF;
  const rawCnt = ((cnt << 4) | (cnt >> 8)) & 0xFFF;   // the nibble-swap the decoder undoes
  let data = ((BigInt(s) << 20n) | (BigInt(button & 0x0F) << 16n) | (BigInt(rawCnt) << 4n)) & MASK64;
  // CRC nibble over the 6 bytes of (data >> 4), + 1
  const dwc = data >> 4n;
  const crc = (([0, 8, 16, 24, 32, 40].reduce((c, sh) => { const bt = Number((dwc >> BigInt(sh)) & 0xFFn); return c ^ ((bt & 0x0F) ^ (bt >>> 4)); }, 0)) + 1) & 0x0F;
  data = (data & ~0x0Fn) | BigInt(crc);
  const teShort = 500, teLong = 1000, pulses: number[] = [];
  for (let b = 0; b < Math.max(1, bursts); b++) {
    for (let i = 0; i < 252; i++) pulses.push(-teLong, teLong);
    pulses.push(-teShort);
    manchesterPairs(pulses, data, 55, teShort);   // 54 symbols: the decoder's start trigger consumes the first half-bit
  }
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Kia V2', Bit: '53', Key: data.toString(16).toUpperCase().padStart(14, '0'), Serial: String(s), Btn: (button & 0x0F).toString(16).toUpperCase(), Cnt: cnt.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Chamberlain Security+ 2.0 (inverse of r433 devices/secplus.ts secplusV2)
//
// A press is two halves. Each half carries twenty of the forty fixed bits and nine base-three counter digits, with
// three ten-bit groups interleaved, inverted and reordered by an eight-bit indicator - and that indicator is itself
// four of the counter digits, so the obfuscation is keyed by the counter, not by any manufacturer secret. This is
// the exact inverse of our decoder, so a built press decodes back to the same fixed code and the counter stepped on.
// ---------------------------------------------------------------------------

const reverse8e = (v: number): number => { let r = 0; for (let i = 0; i < 8; i++) r = (r << 1) | ((v >>> i) & 1); return r; };
/** Reverse all 32 bits (the transform the Security+ decoders apply to the rolling counter); its own inverse. */
export const reverse32 = (x: number): number => ((reverse8e(x & 0xff) << 24) | (reverse8e((x >>> 8) & 0xff) << 16) | (reverse8e((x >>> 16) & 0xff) << 8) | reverse8e((x >>> 24) & 0xff)) >>> 0;
const reverse32e = reverse32;

const V2_INVERT_E: Record<number, [boolean, boolean, boolean]> = {
  0x0: [true, true, false], 0x1: [false, true, false], 0x2: [false, false, true], 0x4: [true, true, true],
  0x5: [true, false, true], 0x6: [false, true, true], 0x8: [true, false, false], 0x9: [false, false, false], 0xa: [true, false, true],
};
const V2_ORDER_E: Record<number, [number, number, number]> = {
  0x0: [0, 2, 1], 0x1: [2, 0, 1], 0x2: [0, 1, 2], 0x4: [1, 2, 0], 0x5: [1, 0, 2], 0x6: [2, 1, 0], 0x8: [1, 2, 0], 0x9: [2, 1, 0], 0xa: [0, 1, 2],
};

/** Build one half's 42 packet bits (MSB-first array) from its 20 fixed bits, 9 counter digits, and half index. */
function secplusV2Half(fixed20: number, roll: number[], isHalf2: boolean): number[] {
  const head = ((roll[0] & 3) << 6) | ((roll[1] & 3) << 4) | ((roll[2] & 3) << 2) | (roll[3] & 3);
  const inv = V2_INVERT_E[head & 0x0f], ord = V2_ORDER_E[head >> 4];
  const fp0 = (fixed20 >> 10) & 0x3ff, fp1 = fixed20 & 0x3ff;
  const fp2 = ((roll[4] & 3) << 8) | ((roll[5] & 3) << 6) | ((roll[6] & 3) << 4) | ((roll[7] & 3) << 2) | (roll[8] & 3);
  const final = [fp0, fp1, fp2];
  // invert the decoder's reorder: invApplied[k] = final[ord[k]]
  const invApplied = [final[ord[0]], final[ord[1]], final[ord[2]]];
  const raw = invApplied.map((v, k) => (inv[k] ? ~v & 0x3ff : v));
  // interleave LSB-first: x30 bit (3i)=raw2.i, (3i+1)=raw1.i, (3i+2)=raw0.i
  let x30 = 0;
  for (let i = 0; i < 10; i++) {
    x30 |= ((raw[2] >> i) & 1) << (3 * i);
    x30 |= ((raw[1] >> i) & 1) << (3 * i + 1);
    x30 |= ((raw[0] >> i) & 1) << (3 * i + 2);
  }
  const bits = new Array<number>(42).fill(0);
  bits[1] = isHalf2 ? 1 : 0;
  for (let i = 0; i < 8; i++) bits[4 + i] = (head >> (7 - i)) & 1;      // indicator byte, MSB first
  for (let i = 0; i < 30; i++) bits[12 + i] = (x30 >> (29 - i)) & 1;    // 30 data bits, MSB first (x30 MSB = packet bit12)
  return bits;
}

/**
 * The two Security+ 2.0 packets (MSB-first bit arrays of 42) for a 40-bit fixed code and 28-bit rolling counter.
 * fixed is split top-20 / low-20 across the halves; the counter's eighteen base-three digits are dealt out the way
 * the decoder reads them back.
 */
export function secplusV2Packets(fixed: bigint, rolling: number): { half1: number[]; half2: number[] } {
  const rollingTemp = reverse32e(((rolling & 0x0FFFFFFF) << 4) >>> 0);
  const d = toBase3(rollingTemp, 18);     // MSB-first, the order the decoder folds them
  const h1 = new Array<number>(9).fill(0), h2 = new Array<number>(9).fill(0);
  h2[8] = d[0]; h1[8] = d[1];
  for (let i = 0; i < 4; i++) { h2[4 + i] = d[2 + i]; h1[4 + i] = d[6 + i]; }
  for (let i = 0; i < 4; i++) { h2[i] = d[10 + i]; h1[i] = d[14 + i]; }
  const fixTop = Number((fixed >> 20n) & 0xFFFFFn), fixLow = Number(fixed & 0xFFFFFn);
  return { half1: secplusV2Half(fixTop, h1, false), half2: secplusV2Half(fixLow, h2, true) };
}

/** The 28-bit preamble the decoder searches for (0xAA 0xAA 0x95 0x60), as 28 MSB-first bits. */
const V2_PREAMBLE_BITS = (() => { const b: number[] = []; for (const by of [0xaa, 0xaa, 0x95, 0x60]) for (let i = 7; i >= 0; i--) b.push((by >> i) & 1); return b.slice(0, 28); })();

/** One half as a demodulated wire row the decoder reads: preamble, then Manchester chips for packet bits 1..41. */
export function secplusV2WireRow(packet: number[]): number[] {
  const row = V2_PREAMBLE_BITS.slice();   // bits 0..27; the (1,0) pair at 26,27 decodes to packet bit 0 (always 0)
  for (let i = 1; i < 42; i++) { const b = packet[i]; row.push(b ? 0 : 1, b ? 1 : 0); }   // Manchester: chip pair (!b, b)
  return row;
}

/**
 * Security+ 2.0 as OOK pulses (PCM at 250 us): both halves, each a preamble and Manchester chips, a gap between.
 * Round-trips through the rtl_433 secplusV2 receiver that recovers the fixed code and rolling counter.
 */
export function secplusV2Encode(fixed: bigint, rolling: number, te = 250): PPTx {
  const { half1, half2 } = secplusV2Packets(fixed, rolling);
  const pulses: number[] = [];
  const rowPulses = (row: number[]) => { for (const b of row) pulses.push(b ? te : -te); pulses.push(-te * 40); };
  rowPulses(secplusV2WireRow(half1));
  rowPulses(secplusV2WireRow(half2));
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Security+ 2.0', Bit: '40', Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Kia V3/V4, V5, V6, V7 (keyed rolling codes, protocols/kia_v3_v4.c, kia_v5.c, kia_v6.c, kia_v7.c)
//
// These re-encrypt the next press with the manufacturer key the keystore installs into PPKeys, then lay the exact
// LevelDuration upload the C encoder builds (feedPulses merges adjacent same-level pulses, as the radio would). Each
// round-trips through its own decoder: encode then decode with the same key gives the counter stepped on. On-air
// validity depends on the key-to-protocol mapping, which is unverified against real captures.
// ---------------------------------------------------------------------------

/**
 * Kia V3/V4: FM, PWM at 400 / 800 us. A KeeLoq hop of {btn, serial[9:0], counter} re-encrypted with the manufacturer
 * key, a 28-bit serial and button appended, all bit-reversed per byte. V4 (default) sends a high sync; V3 inverts
 * every level and the stored bytes. Round-trips through PPKiaV3V4.
 */
export function kiaV3V4Encode(serial: number, button: number, counter: number, v3 = false, repeats = 3): PPTx {
  const plain = (BigInt(counter & 0xFFFF) | (BigInt(serial & 0x3FF) << 16n) | (BigInt(button & 0x0F) << 28n)) & M32;
  const encrypted = KeeLoq.encrypt(plain, PPKeys.kiaMf ?? 0n) & M32;
  const serialBtn = (BigInt(serial & 0x0FFFFFFF) | (BigInt(button & 0x0F) << 28n)) & M32;
  const txKey = PPMath.reverseKey((serialBtn << 32n) | encrypted, 64);
  const rb = [
    PPMath.reverseBits8(Number(encrypted & 0xFFn)), PPMath.reverseBits8(Number((encrypted >> 8n) & 0xFFn)),
    PPMath.reverseBits8(Number((encrypted >> 16n) & 0xFFn)), PPMath.reverseBits8(Number((encrypted >> 24n) & 0xFFn)),
    PPMath.reverseBits8(Number(serialBtn & 0xFFn)), PPMath.reverseBits8(Number((serialBtn >> 8n) & 0xFFn)),
    PPMath.reverseBits8(Number((serialBtn >> 16n) & 0xFFn)), PPMath.reverseBits8(Number((serialBtn >> 24n) & 0xFFn)),
  ];
  const data = PPMath.bytesToU64BE(rb);
  const teShort = 400, teLong = 800, SYNC = 1200, END = 800, pulses: number[] = [];
  // one PWM bit: V4 lays (low first)(high second), V3 lays (high first)(low second); first=short|long by the bit
  const emitBit = (bit: number) => { const first = bit ? teShort : teLong, second = bit ? teLong : teShort; pulses.push(v3 ? first : -first, v3 ? -second : second); };
  for (let r = 0; r < Math.max(1, repeats); r++) {
    for (let i = 0; i < 12; i++) pulses.push(v3 ? teShort : -teShort, v3 ? -teShort : teShort);
    pulses.push(v3 ? teShort : -teShort, v3 ? -SYNC : SYNC);
    for (let i = 63; i >= 0; i--) emitBit(Number((txKey >> BigInt(i)) & 1n));
    for (let b = 3; b >= 0; b--) emitBit(0);   // crc_iter starts 0; the decoder does not check the CRC nibble
    pulses.push(v3 ? END : -END, v3 ? -END : END);
  }
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: v3 ? 'Kia V3' : 'Kia V4', Bit: '68', Key: hex16(data), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

/**
 * Kia V5: FM, Manchester at 400 us (short pulses that merge on the wire) after a long short-pair preamble and a
 * long sync. 64 key bits (bit-reversed, holding button, serial and a keyed-mixer counter) plus a 3-bit CRC.
 * Round-trips through PPKiaV5.
 */
export function kiaV5Encode(serial: number, button: number, counter: number, repeats = 2): PPTx {
  const mixer = kiaV5MixerEncode(serial & 0x0FFFFFFF, counter & 0xFFFF, button & 0x0F) >>> 0;
  const yekNew = (BigInt(button & 0x0F) << 60n) | (BigInt(serial & 0x0FFFFFFF) << 32n) | BigInt(mixer);
  let data = 0n;
  for (let i = 0; i < 8; i++) { const b = Number((yekNew >> BigInt(i * 8)) & 0xFFn); data |= BigInt(PPMath.reverseBits8(b)) << BigInt((7 - i) * 8); }
  data &= MASK64;
  const crc = kiaV5Crc(data);
  const te = 400, teLong = 800, pulses: number[] = [];
  const manBit = (bit: number) => pulses.push(bit ? -te : te, bit ? te : -te);   // kia_v5_emit_manchester_bit
  for (let r = 0; r < Math.max(1, repeats); r++) {
    for (let p = 0; p < 200; p++) pulses.push(te, -te);       // preamble pairs (high, low)
    pulses.push(-te, teLong, -te, te);                        // sync: low short, high long, low short, high short
    for (let b = 63; b >= 0; b--) manBit(Number((data >> BigInt(b)) & 1n));
    manBit(0); manBit((crc >> 1) & 1); manBit(crc & 1);
    pulses.push(-te, te);
  }
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: 'Kia V5', Bit: '64', Key: hex16(data), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

/**
 * Kia V6: FM, Manchester at 200 us after a 640-pair preamble and a long sync. 144 bits (inverted on the wire): a
 * header nibble then AES-128 ciphertext of {serial, button, 32-bit counter, CRC}, keyed by two manufacturer
 * keystores. Round-trips through PPKiaV6. Counter is 32-bit.
 */
export function kiaV6Encode(serial: number, button: number, counter: number, fxField = 0): PPTx {
  const parts = kiaV6EncryptPayload(fxField, serial >>> 0, button & 0x0F, counter >>> 0);
  const te = 200, teLong = 400, pulses: number[] = [];
  const manBit = (bit: number) => pulses.push(bit ? -te : te, bit ? te : -te);   // kia_v6_encode_manchester_bit
  const message = (preamblePairs: number) => {
    for (let i = 0; i < preamblePairs; i++) pulses.push(te, -te);
    pulses.push(-te, teLong, -te);                              // low short, high long, low short
    for (let b = 60; b >= 0; b--) { const word = b >= 32 ? parts.p1High : parts.p1Low; const sh = b >= 32 ? b - 32 : b; manBit(((~word) >>> sh) & 1); }
    for (let b = 63; b >= 0; b--) { const word = b >= 32 ? parts.p2High : parts.p2Low; const sh = b >= 32 ? b - 32 : b; manBit(((~word) >>> sh) & 1); }
    for (let b = 15; b >= 0; b--) manBit(((~parts.p3) >>> b) & 1);
  };
  message(640); pulses.push(-teLong); message(38); pulses.push(-teLong);
  const key = hex16((BigInt(parts.p1High >>> 0) << 32n) | BigInt(parts.p1Low >>> 0));
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: 'Kia V6', Bit: '144', Key: key, Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter >>> 0).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

/**
 * Kia V7: FM, Manchester at 250 us after a short-pair preamble. 64 bits: a 0x4C header, 16-bit counter, 28-bit
 * serial, button nibble and a CRC-8 (poly 0x7F, init 0x4C). No manufacturer key. Round-trips through PPKiaV7.
 */
export function kiaV7Encode(serial: number, button: number, counter: number, repeats = 3): PPTx {
  const s = serial & 0x0FFFFFFF, btn = button & 0x0F, cnt = counter & 0xFFFF;
  const bytes = [0x4C, (cnt >> 8) & 0xFF, cnt & 0xFF, (s >>> 20) & 0xFF, (s >>> 12) & 0xFF, (s >>> 4) & 0xFF, ((s & 0x0F) << 4) | btn, 0];
  bytes[7] = PPMath.crc8(bytes.slice(0, 7), 0x7F, 0x4C);
  const data = PPMath.bytesToU64BE(bytes);
  const te = 250, tail = 0x7D0, pulses: number[] = [];
  const frame = (pairs: number) => {
    for (let i = 0; i < pairs; i++) pulses.push(te, -te);      // preamble (high short, low short)
    pulses.push(te);                                           // lone high short (merges into the sync)
    for (let bit = 63; bit >= 0; bit--) { const v = Number((data >> BigInt(bit)) & 1n); pulses.push(v ? te : -te, v ? -te : te); }
    pulses.push(te, -tail);                                    // high short, low tail gap
  };
  for (let r = 0; r < Math.max(1, repeats); r++) { frame(0x13F); frame(0x0F); }
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: 'Kia V7', Bit: '64', Key: hex16(data), Serial: String(serial >>> 0), Btn: btn.toString(16).toUpperCase(), Cnt: cnt.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

// ---------------------------------------------------------------------------
// Subaru (protocols/subaru.c): AM, PWM at 800 / 1600 us. 64-bit key with a keyed counter scramble.
// ---------------------------------------------------------------------------

/** subaru_encode_count: fold the 16-bit counter into KB[4..7] with the serial-driven rotation (inverse of the decoder). */
function subaruEncodeCount(KB: number[], count: number): void {
  const lo = count & 0xFF, hi = (count >> 8) & 0xFF;
  KB[4] &= ~0xC0 & 0xFF; KB[5] &= ~0xC3 & 0xFF; KB[6] &= ~0x03 & 0xFF;
  if ((lo & 0x01) === 0) KB[4] |= 0x40;
  if ((lo & 0x02) === 0) KB[4] |= 0x80;
  if ((lo & 0x04) === 0) KB[5] |= 0x01;
  if ((lo & 0x08) === 0) KB[5] |= 0x02;
  if ((lo & 0x10) === 0) KB[6] |= 0x01;
  if ((lo & 0x20) === 0) KB[6] |= 0x02;
  if ((lo & 0x40) === 0) KB[5] |= 0x40;
  if ((lo & 0x80) === 0) KB[5] |= 0x80;
  let SER0 = KB[3], SER1 = KB[1], SER2 = KB[2];
  const totalRot = (4 + lo) & 0xFF;
  for (let i = 0; i < totalRot; i++) {
    const tBit = (SER0 >> 7) & 1;
    SER0 = ((SER0 << 1) & 0xFE) | ((SER1 >> 7) & 1);
    SER1 = ((SER1 << 1) & 0xFE) | ((SER2 >> 7) & 1);
    SER2 = ((SER2 << 1) & 0xFE) | tBit;
  }
  const rel = (SER0 ^ KB[0]) & 0xFF;
  KB[4] = (KB[4] & 0xC0) | ((rel >> 2) & 0x3F);
  KB[5] = (KB[5] & 0xCF) | ((rel << 4) & 0x30);
  let T1 = 0xFF, T2 = 0xFF;
  if (hi & 0x04) T1 &= ~0x10 & 0xFF;
  if (hi & 0x08) T1 &= ~0x20 & 0xFF;
  if (hi & 0x02) T2 &= ~0x80 & 0xFF;
  if (hi & 0x01) T2 &= ~0x40 & 0xFF;
  if (hi & 0x40) T1 &= ~0x01 & 0xFF;
  if (hi & 0x80) T1 &= ~0x02 & 0xFF;
  if (hi & 0x20) T2 &= ~0x08 & 0xFF;
  if (hi & 0x10) T2 &= ~0x04 & 0xFF;
  const newSh1 = T1 ^ SER1, newSh2 = T2 ^ SER2;   // T1/T2 XOR the rotated serial registers
  KB[5] &= ~0x0C & 0xFF; KB[6] &= ~0xC0 & 0xFF;
  KB[7] = (KB[7] & 0xF0) | ((newSh1 >> 4) & 0x0F);
  if (newSh1 & 0x04) KB[5] |= 0x04;
  if (newSh1 & 0x08) KB[5] |= 0x08;
  if (newSh1 & 0x02) KB[6] |= 0x80;
  if (newSh1 & 0x01) KB[6] |= 0x40;
  KB[6] = (KB[6] & 0xC3) | ((newSh2 >> 2) & 0x3C);
  KB[7] = (KB[7] & 0x0F) | ((newSh2 << 4) & 0xF0);
}

/** Subaru: AM PWM 800 / 1600 us, 64 bits, with a long-pair preamble and gap/sync around the data. Round-trips through PPSubaru. */
export function subaruEncode(serial: number, button: number, counter: number, repeats = 2): PPTx {
  const b = new Array<number>(8).fill(0);
  b[0] = button & 0x0F; b[1] = (serial >> 16) & 0xFF; b[2] = (serial >> 8) & 0xFF; b[3] = serial & 0xFF;
  subaruEncodeCount(b, counter & 0xFFFF);
  const key = PPMath.bytesToU64BE(b);
  const te = 800, teLong = 1600, GAP = 2800, SYNC = 2800, pulses: number[] = [];
  for (let r = 0; r < Math.max(1, repeats); r++) {
    for (let i = 0; i < 75; i++) pulses.push(-teLong, teLong);
    pulses.push(-GAP, SYNC);
    for (let i = 63; i >= 0; i--) { const bit = Number((key >> BigInt(i)) & 1n); if (bit) pulses.push(-teLong, te); else pulses.push(-te, teLong); }
    pulses.push(-GAP, SYNC);
  }
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Subaru', Bit: '64', Key: hex16(key), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Mazda V0 (protocols/mazda_v0.c): FM, Manchester byte stream at 250 us.
// ---------------------------------------------------------------------------

const mazdaV0Checksum = (serial: number, button: number, counter: number): number => {
  const c = counter & 0xFFFFF;
  return (((serial >>> 24) & 0xFF) + ((serial >>> 16) & 0xFF) + ((serial >>> 8) & 0xFF) + (serial & 0xFF) +
    ((c >> 8) & 0xFF) + (c & 0xFF) + ((((c >> 16) & 0x0F) | ((button & 0x0F) << 4)) & 0xFF)) & 0xFF;
};

/** mazda_v0_encode_key: pack serial/button/counter/checksum then apply the parity-selected forward XOR obfuscation. */
function mazdaV0EncodeKey(serial: number, button: number, counter: number): bigint {
  const c = counter & 0xFFFFF, data = new Array<number>(8).fill(0);
  data[0] = (serial >>> 24) & 0xFF; data[1] = (serial >>> 16) & 0xFF; data[2] = (serial >>> 8) & 0xFF; data[3] = serial & 0xFF;
  data[4] = ((button & 0x0F) << 4) | ((c >> 16) & 0x0F); data[5] = (c >> 8) & 0xFF; data[6] = c & 0xFF;
  data[7] = mazdaV0Checksum(serial, button, c);
  const stored5 = (data[6] & 0x55) | (data[5] & 0xAA), stored6 = (data[6] & 0xAA) | (data[5] & 0x55);
  const xorMask = stored5 ^ stored6, replaceSecond = PPMath.parity(BigInt(data[7]), 8) === 0;
  const forwardMask = replaceSecond ? stored5 : stored6;
  data[5] = replaceSecond ? stored5 : xorMask; data[6] = replaceSecond ? xorMask : stored6;
  for (let i = 0; i < 5; i++) data[i] ^= forwardMask;
  return PPMath.bytesToU64BE(data);
}

/** Mazda V0: FM Manchester 250 us. Round-trips through PPMazdaV0. */
export function mazdaV0Encode(serial: number, button: number, counter: number, repeats = 2): PPTx {
  const key = mazdaV0EncodeKey(serial, button, counter);
  const te = 250, GAP = 0xCB20, SYNC_BYTE = 0xD7, TAIL = 0x5A, pulses: number[] = [];
  const manByte = (value: number) => { for (let bit = 7; bit >= 0; bit--) { const v = (value >> bit) & 1; pulses.push(v ? te : -te, v ? -te : te); } };
  for (let r = 0; r < Math.max(1, repeats); r++) {
    for (let i = 0; i < 12; i++) manByte(0xFF);
    pulses.push(-GAP);
    manByte(0xFF); manByte(0xFF); manByte(SYNC_BYTE);
    for (let bi = 0; bi < 8; bi++) manByte((~Number((key >> BigInt(56 - bi * 8)) & 0xFFn)) & 0xFF);
    manByte(TAIL);
    pulses.push(-GAP);
  }
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: 'Mazda V0', Bit: '64', Key: hex16(key), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

// ---------------------------------------------------------------------------
// A shared differential run-length emitter (Ford V0 and Fiat V0 lay their bits the same way): the first bit sets the
// level, then each following bit is one of four (level, run) patterns by the previous and current bit.
// ---------------------------------------------------------------------------
function diffBits(pulses: number[], value: bigint, hiBit: number, nbits: number, teShort: number, teLong: number, startPrev?: boolean): boolean {
  let prev: boolean, startI = 0;
  if (startPrev === undefined) {
    const first = ((value >> BigInt(hiBit)) & 1n) === 1n;
    if (first) pulses.push(teLong); else pulses.push(teShort, -teLong);
    prev = first; startI = 1;
  } else prev = startPrev;
  for (let i = startI; i < nbits; i++) {
    const curr = ((value >> BigInt(hiBit - i)) & 1n) === 1n;
    if (!prev && !curr) pulses.push(teShort, -teShort);
    else if (!prev && curr) pulses.push(teLong);
    else if (prev && !curr) pulses.push(-teLong);
    else pulses.push(-teShort, teShort);
    prev = curr;
  }
  return prev;
}

// ---------------------------------------------------------------------------
// Ford V0 (protocols/ford_v0.c): AM, differential run-length at 250 / 500 us. 64-bit key + a 16-bit key2
// (checksum byte and a matrix CRC). Round-trips through PPFordV0 with CRC OK.
// ---------------------------------------------------------------------------
const FORD_V0_CRC_MATRIX = [
  0xDA, 0xB5, 0x55, 0x6A, 0xAA, 0xAA, 0xAA, 0xD5, 0xB6, 0x6C, 0xCC, 0xD9, 0x99, 0x99, 0x99, 0xB3,
  0x71, 0xE3, 0xC3, 0xC7, 0x87, 0x87, 0x87, 0x8F, 0x0F, 0xE0, 0x3F, 0xC0, 0x7F, 0x80, 0x7F, 0x80,
  0x00, 0x1F, 0xFF, 0xC0, 0x00, 0x7F, 0xFF, 0x80, 0x00, 0x00, 0x00, 0x3F, 0xFF, 0xFF, 0xFF, 0x80,
  0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x7F, 0x23, 0x12, 0x94, 0x84, 0x35, 0xF4, 0x55, 0x84,
];
const fordV0MatrixCrc = (buf: number[]): number => {
  let crc = 0;
  for (let row = 0; row < 8; row++) {
    let xorSum = 0;
    for (let col = 0; col < 8; col++) xorSum ^= FORD_V0_CRC_MATRIX[row * 8 + col] & buf[col + 1];
    if (PPMath.parity(BigInt(xorSum), 8)) crc |= 1 << row;
  }
  return crc;
};
const fordV0Checksum = (serial: number, count: number, button: number): number =>
  (((count >>> 24) & 0xFF) + ((count >>> 16) & 0xFF) + ((count >>> 8) & 0xFF) + (count & 0xFF) +
    ((serial >>> 24) & 0xFF) + ((serial >>> 16) & 0xFF) + ((serial >>> 8) & 0xFF) + (serial & 0xFF) + ((button & 0xFF) << 3)) & 0xFF;

/** encode_ford_v0: pack header/serial/button/count, then the parity-selected XOR obfuscation into the 8-byte key1. */
function fordV0EncodeKey(header: number, serial: number, button: number, count: number, checksum: number): bigint {
  const buf = new Array<number>(8).fill(0);
  buf[0] = header & 0xFF;
  buf[1] = (serial >>> 24) & 0xFF; buf[2] = (serial >>> 16) & 0xFF; buf[3] = (serial >>> 8) & 0xFF; buf[4] = serial & 0xFF;
  buf[5] = ((button & 0x0F) << 3) | ((count >>> 16) & 0x0F);
  const countMid = (count >>> 8) & 0xFF, countLow = count & 0xFF;
  const postXor6 = (countMid & 0xAA) | (countLow & 0x55), postXor7 = (countLow & 0xAA) | (countMid & 0x55);
  const parityBit = checksum !== 0 ? PPMath.parity(BigInt(checksum), 8) === 1 : false;
  if (parityBit) {
    const xb = postXor7;
    buf[1] ^= xb; buf[2] ^= xb; buf[3] ^= xb; buf[4] ^= xb; buf[5] ^= xb; buf[6] = postXor6 ^ xb; buf[7] = postXor7;
  } else {
    const xb = postXor6;
    buf[1] ^= xb; buf[2] ^= xb; buf[3] ^= xb; buf[4] ^= xb; buf[5] ^= xb; buf[6] = postXor6; buf[7] = postXor7 ^ xb;
  }
  return PPMath.bytesToU64BE(buf);
}

/** Ford V0: AM differential 250 / 500 us, 6 bursts. Round-trips through PPFordV0. */
export function fordV0Encode(serial: number, button: number, counter: number): PPTx {
  const count = counter >>> 0;
  const checksum = fordV0Checksum(serial, count, button);
  const key1 = fordV0EncodeKey(0, serial, button, count, checksum);
  const crcBuf = PPMath.u64ToBytesBE(key1); crcBuf[8] = checksum;
  const crcTx = fordV0MatrixCrc(crcBuf) ^ 0x80;
  const key2 = ((checksum << 8) | crcTx) & 0xFFFF;
  const txKey1 = (~key1) & MASK64, txKey2 = (~key2) & 0xFFFF;
  const te = 250, teLong = 500, GAP = 3500, pulses: number[] = [];
  const BURSTS = 6;
  for (let burst = 0; burst < BURSTS; burst++) {
    pulses.push(te, -teLong);                                  // (high short)(low long)
    for (let i = 0; i < 4; i++) pulses.push(teLong, -teLong);  // preamble pairs
    pulses.push(te, -GAP);                                     // (high short)(low gap)
    const prev = diffBits(pulses, txKey1, 63, 64, te, teLong);
    diffBits(pulses, BigInt(txKey2), 15, 16, te, teLong, prev);
    if (burst < BURSTS - 1) pulses.push(-teLong * 100);
  }
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Ford V0', Bit: '64', Key: hex16(key1), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (count & 0xFFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Fiat V0 (protocols/fiat_v0.c): AM, differential run-length at 200 / 400 us. A 64-bit {hop, fix} word and a 6-bit
// end byte (end byte sent is the stored value >> 1). Round-trips through PPFiatV0.
// ---------------------------------------------------------------------------
/** Fiat V0: AM differential 200 / 400 us, 3 bursts. The decoder reports the end byte as (endbyte >> 1) & 0x3F. */
export function fiatV0Encode(fix: number, endbyte: number, hop: number): PPTx {
  const data = ((BigInt(hop >>> 0) << 32n) | BigInt(fix >>> 0)) & MASK64;
  const endSend = (endbyte & 0x7F) >> 1;
  const te = 200, teLong = 400, GAP = 800, INTER = 25000, pulses: number[] = [];
  const BURSTS = 3;
  for (let burst = 0; burst < BURSTS; burst++) {
    if (burst > 0) pulses.push(-INTER);
    for (let i = 0; i < 150; i++) pulses.push(te, -te);        // preamble pairs
    pulses[pulses.length - 1] = -GAP;                          // the C overwrites the last low with the gap
    const prev = diffBits(pulses, data, 63, 64, te, teLong);
    const prev2 = diffBits(pulses, BigInt(endSend), 5, 6, te, teLong, prev);
    if (prev2) pulses.push(-te);
    pulses.push(-te * 8);
  }
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Fiat V0', Bit: '71', Key: hex16(data), Serial: String(fix >>> 0), Btn: (endbyte & 0x3F).toString(16).toUpperCase(), Cnt: (hop >>> 0).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Honda Static (protocols/honda_static.c): FM, Manchester-ish at 63 us. 64 bits: button, serial, counter, XOR check.
// ---------------------------------------------------------------------------
function hondaStaticSetBits(packet: number[], start: number, len: number, value: number): void {
  for (let i = 0; i < len; i++) { const v = Math.floor(value / Math.pow(2, len - 1 - i)) & 1; if (v) { const p = start + i; packet[p >> 3] |= 1 << (7 - (p & 7)); } }
}

/** Honda Static: FM, 700 us sync, 160-element preamble, 64 data bits (each !v then v), tail. Round-trips through PPHondaStatic. */
export function hondaStaticEncode(serial: number, button: number, counter: number, repeats = 2): PPTx {
  const packet = new Array<number>(8).fill(0);
  hondaStaticSetBits(packet, 0, 4, button & 0x0F);
  hondaStaticSetBits(packet, 4, 28, serial >>> 0);
  hondaStaticSetBits(packet, 32, 24, counter & 0xFFFFFF);
  let chk = 0; for (let i = 0; i < 7; i++) chk ^= packet[i];
  hondaStaticSetBits(packet, 56, 8, chk);
  const SYNC = 700, EL = 63, pulses: number[] = [];
  for (let r = 0; r < Math.max(1, repeats); r++) {
    pulses.push(SYNC);                                          // high sync
    for (let i = 0; i < 160; i++) pulses.push((i & 1) ? EL : -EL);
    for (let bit = 0; bit < 64; bit++) { const v = (packet[bit >> 3] >> ((~bit) & 7)) & 1; pulses.push(v ? -EL : EL, v ? EL : -EL); }
    const lastBit = packet[7] & 1; pulses.push(lastBit ? -SYNC : SYNC);
  }
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: 'Honda Static', Bit: '64', Key: hex16(PPMath.bytesToU64BE(packet)), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

// ---------------------------------------------------------------------------
// Honda V1 (protocols/honda_v1.c): AM, 1000 / 2000 us Manchester. The button picks a 24-bit code from a table, laid
// into the key; two frames per CRC nibble (the two accepted checksum values), each a merged Manchester burst with the
// first two symbols dropped and a short tail. Round-trips through PPHondaV1.
// ---------------------------------------------------------------------------
const HV1_TE = 1000, HV1_GAP = 5000;
const HONDA_V1_BUTTON_CODES: Record<number, number> = { 0: 0x00080808, 8: 0x00088888, 9: 0x00099190, 10: 0x000FA7A0 };
const hondaV1ButtonValid = (b: number): boolean => b <= 10 && ((0x701 >>> b) & 1) !== 0;
const hondaV1ButtonCode = (b: number): number => (hondaV1ButtonValid(b) ? HONDA_V1_BUTTON_CODES[b] : 0x00088888);
function hondaV1BuildKey(serial: number, button: number, counter: number): bigint {
  const table = hondaV1ButtonCode(button);
  const low = ((((table & 0xFFFF) << 16) >>> 0) | (counter & 0xFFFF)) >>> 0;
  const high = ((((serial & 0x0FFFFFFF) << 4) >>> 0) | (table >>> 16)) >>> 0;
  return ((BigInt(high) << 32n) | BigInt(low)) & MASK64;
}
function hondaV1CrcFold(v: number): number {
  const lo = v & 0x0F, hi = v >>> 4;
  const s = (hi & 1) !== 0 ? lo : -lo;
  let out = (s - hi) & 7;
  out |= ((v >>> 3) & 1) << 3;
  if (((v >>> 1) & 1) !== 0 && (((v >>> 4) ^ (v >>> 5)) & 1) !== 0) out ^= 0x04;
  return out & 0x0F;
}
function hondaV1WireOrder(data: bigint): [number, number] {
  const c = (hondaV1CrcFold(Number(data & 0xFFFFn)) ^ hondaV1CrcFold(Number((data >> 40n) & 0xFFn)) ^ 1) & 0x0F;
  let mask = 0x09; if ((c & 1) === 0) mask = (c & 2) !== 0 ? 0x0B : 0x0F;
  const o = (c ^ mask) & 0x0F;
  return (c & 0x08) !== 0 ? [o, c] : [c, o];
}
function hondaV1AppendFrame(up: LD[], frame: number[]): void {
  const gen: LD[] = [];
  for (let bi = 0; bi < 80; bi++) {
    let bit: number;
    if (bi >= 12) { const di = (bi - 12) >> 3; const shift = (11 - bi) & 7; bit = (frame[di] >> shift) & 1; }
    else bit = (~bi) & 1;
    ldMerge(gen, bit !== 0, HV1_TE);
    ldMerge(gen, bit === 0, HV1_TE);
  }
  for (const ld of gen.slice(2)) up.push({ level: ld.level, us: ld.us });   // FRAME_SYNC_DROP = 2
  const tailLevel = !up[up.length - 1].level;
  ldEmit(up, tailLevel, HV1_TE);
  if (!tailLevel) ldEmit(up, true, HV1_TE);
  ldEmit(up, false, HV1_GAP);
}

/** Honda V1: AM Manchester 1000 / 2000 us, two CRC frames per burst. Round-trips through PPHondaV1. */
export function hondaV1Encode(serial: number, button: number, counter: number): PPTx {
  const data = hondaV1BuildKey(serial, button, counter);
  const frame = PPMath.u64ToBytesBE(data); frame.push(0);
  const [first, second] = hondaV1WireOrder(data);
  const up: LD[] = [];
  ldShortPairs(up, HV1_TE, 90);
  up[179] = { level: false, us: HV1_GAP };
  for (const crc of [first, second]) {
    frame[8] = (crc << 4) & 0xFF;
    for (let r = 0; r < 2; r++) hondaV1AppendFrame(up, frame);
  }
  return { pulses: ldToPulses(up), fsk: false, shiftHz: 0, fields: { Protocol: 'Honda V1', Bit: '68', Key: hex16(data), Serial: String(serial >>> 0), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Honda V2 (protocols/honda_v2.c): FM, 250 / 500 us differential pulse code after a 319-pair short preamble and a
// 750 us sync pair. The button chooses a 24-bit command signature; the counter is 9-bit with a 3-bit check and a
// 16-bit tail. Round-trips through PPHondaV2. Land Rover (ProtoPirate's "Land Rover V0") emulates as Honda V2.
// ---------------------------------------------------------------------------
const HV2_SIG_UNLOCK = 0xA285E3, HV2_SIG_LOCK = 0xC20363, HV2_BTN_LOCK = 0x02, HV2_BTN_UNLOCK = 0x04;
const hondaV2Check = (c: number): number => {
  const c0 = ((c >>> 1) ^ (c >>> 2) ^ (c >>> 3) ^ (c >>> 4) ^ (c >>> 6)) & 1;
  const c1 = ((c >>> 0) ^ (c >>> 2) ^ (c >>> 3) ^ (c >>> 4) ^ (c >>> 5) ^ (c >>> 6) ^ 1) & 1;
  const c2 = ((c >>> 1) ^ (c >>> 3) ^ (c >>> 4) ^ (c >>> 5) ^ (c >>> 6)) & 1;
  return c0 | (c1 << 1) | (c2 << 2);
};
const hondaV2Tail = (c: number): number => ((((c >>> 0) ^ (c >>> 2) ^ (c >>> 4) ^ (c >>> 5)) & 1) !== 0 ? 0xFFFF : 0x7FFF);
function hondaV2BuildKey(signature: number, serial: number, count: number): bigint {
  const kb = new Array<number>(8).fill(0);
  kb[0] = (signature >> 16) & 0xFF; kb[1] = (signature >> 8) & 0xFF; kb[2] = signature & 0xFF;
  kb[3] = (serial >> 16) & 0xFF; kb[4] = (serial >> 8) & 0xFF; kb[5] = serial & 0xFF;
  kb[6] = (count >> 1) & 0xFF;
  kb[7] = ((count & 1) ? 0x80 : 0x00) | hondaV2Check(count);
  return PPMath.bytesToU64BE(kb);
}
function hondaV2AddBit(up: LD[], prev: { b: boolean }, bit: boolean): void {
  const te = 250, tl = 500;
  if (!prev.b && !bit) { ldEmit(up, true, te); ldEmit(up, false, te); }
  else if (!prev.b && bit) ldEmit(up, true, tl);
  else if (prev.b && !bit) ldEmit(up, false, tl);
  else { ldEmit(up, false, te); ldEmit(up, true, te); }
  prev.b = bit;
}

/** Honda V2: FM differential 250 / 500 us. The button must be Lock (0x02) or Unlock (0x04). Round-trips through PPHondaV2. */
export function hondaV2Encode(serial: number, button: number, counter: number): PPTx {
  const sig = (button & 0xFF) === HV2_BTN_LOCK ? HV2_SIG_LOCK : (button & 0xFF) === HV2_BTN_UNLOCK ? HV2_SIG_UNLOCK : HV2_SIG_LOCK;
  const serial24 = serial & 0xFFFFFF, count = counter & 0x1FF;
  const key = hondaV2BuildKey(sig, serial24, count);
  const kb = PPMath.u64ToBytesBE(key);
  const up: LD[] = [];
  for (let i = 0; i < 319; i++) { ldEmit(up, true, 250); ldEmit(up, false, 250); }
  ldEmit(up, true, 750); ldEmit(up, false, 750); ldEmit(up, true, 250);
  const prev = { b: true };
  hondaV2AddBit(up, prev, false);
  for (let bi = 2; bi < 64; bi++) hondaV2AddBit(up, prev, ((kb[bi >> 3] >> (7 - (bi & 7))) & 1) !== 0);
  const tail = hondaV2Tail(count);
  for (let bi = 0; bi < 16; bi++) hondaV2AddBit(up, prev, ((tail >> (15 - bi)) & 1) !== 0);
  hondaV2AddBit(up, prev, true);
  ldEmit(up, false, 50_000);
  return { pulses: ldToPulses(up), fsk: true, shiftHz: 23_800, fields: { Protocol: 'Honda V2', Bit: '81', Key: hex16(key), Serial: String(serial24), Btn: (button & 0xFF).toString(16).toUpperCase(), Cnt: count.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

// ---------------------------------------------------------------------------
// Renault V0 (protocols/renault_v0.c): AM, 125 / 250 us Manchester, 3 bursts. The 64-bit data (24-bit serial, button
// byte, counter byte, 24 parity bits) and an 18-bit Key2 come from the 42-row parity matrix (renaultV0BuildKey, the
// inverse of the decoder's integrity rebuild). The wire bits run through a 2-state Manchester emitter. Round-trips
// through PPRenaultV0 (C1/C2/IC all OK).
// ---------------------------------------------------------------------------
const RV0_TE_SHORT = 0x7D, RV0_TE_LONG = 0xFA, RV0_SYNC_HIGH = 1000, RV0_PREAMBLE_PAIRS = 16;
const RV0_BURST_COUNT = 3, RV0_INTER_BURST = 0x61A8, RV0_FINAL_LOW = 250, RV0_MIN_BITS = 0x52;
function renaultV0EmitDecodedBit(up: LD[], state: { s: number }, bit: boolean): void {
  if (state.s === 1) {
    if (bit) { ldMerge(up, false, RV0_TE_SHORT); ldMerge(up, true, RV0_TE_SHORT); return; }
    state.s = 2; ldMerge(up, false, RV0_TE_LONG); return;
  }
  if (bit) { state.s = 1; ldMerge(up, true, RV0_TE_LONG); return; }
  ldMerge(up, true, RV0_TE_SHORT); ldMerge(up, false, RV0_TE_SHORT);
}
const renaultV0GetBit = (data: bigint, key2: bigint, i: number): boolean =>
  i <= 0x3F ? ((data >> BigInt(63 - i)) & 1n) !== 0n : ((key2 >> BigInt(0x51 - i)) & 1n) !== 0n;

/** Renault V0: AM Manchester 125 / 250 us, 3 bursts. Button is Lock (0x06), Unlock (0x0A) or Trunk (0x05). Round-trips through PPRenaultV0. */
export function renaultV0Encode(serial: number, button: number, counter: number): PPTx {
  const [data, key2] = renaultV0BuildKey(BigInt(serial >>> 0) & 0xFFFFFFn, button & 0xFF, counter & 0xFF);
  const up: LD[] = [];
  for (let burst = 0; burst < RV0_BURST_COUNT; burst++) {
    ldMerge(up, true, RV0_SYNC_HIGH);
    const state = { s: 1 };
    for (let p = 0; p < RV0_PREAMBLE_PAIRS; p++) renaultV0EmitDecodedBit(up, state, true);
    for (let bi = 0; bi < RV0_MIN_BITS; bi++) renaultV0EmitDecodedBit(up, state, renaultV0GetBit(data, key2, bi));
    if (state.s === 2) ldMerge(up, true, RV0_TE_SHORT);
    ldMerge(up, false, burst + 1 < RV0_BURST_COUNT ? RV0_INTER_BURST : RV0_FINAL_LOW);
  }
  return { pulses: ldToPulses(up), fsk: false, shiftHz: 0, fields: { Protocol: 'Renault V0', Bit: '82', Key: hex16(data), Serial: String(serial >>> 0), Btn: (button & 0xFF).toString(16).toUpperCase(), Cnt: (counter & 0xFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Fiat V1 (protocols/fiat_v1.c): AM, Manchester (variant B: 100 / 200 us). A BCM Hitag2 authenticator over
// {UID, button, control counter} re-encrypts the next press; the key is one of ProtoPirate's built-in Hitag2 known
// keys (epoch 0), resolved from the captured authenticator. 13 wire bytes: 00, 01, UID, button, 10-bit control,
// 32-bit auth, tail, XOR. Round-trips through PPFiatV1 (KEY:OK).
// ---------------------------------------------------------------------------
const FIAT_V1_BUTTONS = [0x1, 0x2, 0x4, 0x8];
/** The known Hitag2 key whose authenticator matches a captured hop (any button), or null. */
function fiatV1ResolveKey(uid: number, button: number, control: number, hop: number): number[] | null {
  for (const k of fiatV1KnownKeys) {
    if (fiatV1Authenticator(uid, button, control, k, 0) === hop) return k;
    for (const b of FIAT_V1_BUTTONS) if (fiatV1Authenticator(uid, b, control, k, 0) === hop) return k;
  }
  return null;
}
function fiatV1BuildRaw(uid: number, button: number, control: number, auth: number, tail: number): number[] {
  const raw = new Array<number>(13).fill(0);
  raw[1] = 0x01;
  raw[2] = (uid >>> 24) & 0xFF; raw[3] = (uid >>> 16) & 0xFF; raw[4] = (uid >>> 8) & 0xFF; raw[5] = uid & 0xFF;
  raw[6] = ((button & 0x0F) << 4) | ((control >>> 6) & 0x0F);
  raw[7] = ((control & 0x3F) << 2) | ((auth >>> 30) & 0x03);
  raw[8] = (auth >>> 22) & 0xFF; raw[9] = (auth >>> 14) & 0xFF; raw[10] = (auth >>> 6) & 0xFF;
  raw[11] = (((auth << 2) & 0xFF) | (tail & 0x03)) & 0xFF;
  let x = 0x01; for (let i = 0; i < 12; i++) x ^= raw[i];
  raw[12] = x & 0xFF;
  return raw;
}

/**
 * Fiat V1: BCM Hitag2 re-encrypt with a known key. uid/button/control are the serial/button/counter; `hop` is the
 * captured authenticator used to pick the fob's key (the first known key is used when it is not supplied, which is
 * enough for the round-trip). Round-trips through PPFiatV1.
 */
export function fiatV1Encode(uid: number, button: number, control: number, hop?: number): PPTx {
  const u = uid >>> 0, btn = button & 0x0F, ctrl = control & 0x03FF;
  const key = (hop !== undefined ? fiatV1ResolveKey(u, btn, ctrl, hop >>> 0) : null) ?? fiatV1KnownKeys[0];
  const auth = fiatV1Authenticator(u, btn, ctrl, key, 0) >>> 0;
  const raw = fiatV1BuildRaw(u, btn, ctrl, auth, 2);
  const te = 100, lead = 850, gap = 1230, up: LD[] = [];
  ldMerge(up, true, lead);
  for (let bi = 0; bi < 104; bi++) {
    const bit = ((raw[bi >> 3] >> (7 - (bi & 7))) & 1) !== 0;
    ldMerge(up, bit, te); ldMerge(up, !bit, te);
  }
  ldMerge(up, false, gap);
  return { pulses: ldToPulses(up), fsk: false, shiftHz: 0, fields: { Protocol: 'Fiat V1', Bit: '102', Serial: String(u), Btn: btn.toString(16).toUpperCase(), Cnt: ctrl.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Star Line (protocols/star_line.c): AM, 250 / 500 us PWM after a 1000 us preamble of 6 pairs. 64 bits sent LSB
// first: a 32-bit fix (button byte + 24-bit serial) and a 32-bit KeeLoq hop, re-encrypted with the manufacturer key
// found during decode (the caller supplies the learned key, as the generic KeeLoq branch does). Round-trips through
// PPStarLine (MF names the manufacturer, counter recovered).
// ---------------------------------------------------------------------------
export function starLineEncode(serial: number, button: number, counter: number, learnedKey: bigint): PPTx {
  const fix = (((button & 0xFF) << 24) | (serial & 0x00FFFFFF)) >>> 0;
  const decrypt = (((button & 0xFF) << 24) | ((serial & 0xFF) << 16) | (counter & 0xFFFF)) >>> 0;
  const hop = KeeLoq.encrypt(BigInt(decrypt), learnedKey) & M32;
  const yek = ((BigInt(fix) << 32n) | hop) & MASK64;
  const data = PPMath.reverseKey(yek, 64);
  const teShort = 250, teLong = 500, up: LD[] = [];
  // The C encoder builds one frame and relies on the radio's repeat; here we emit it twice so the second frame's
  // preamble is the long-high terminator that closes (and so commits) the first in the decoder.
  for (let r = 0; r < 2; r++) {
    for (let i = 0; i < 6; i++) { ldEmit(up, true, 1000); ldEmit(up, false, 1000); }
    for (let i = 64; i > 0; i--) { const te = ((data >> BigInt(i - 1)) & 1n) ? teLong : teShort; ldEmit(up, true, te); ldEmit(up, false, te); }
  }
  return { pulses: ldToPulses(up), fsk: false, shiftHz: 0, fields: { Protocol: 'Star Line', Bit: '64', Key: hex16(data), Serial: String(serial >>> 0), Btn: (button & 0xFF).toString(16).toUpperCase(), Cnt: (counter & 0xFFFF).toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Renault V1 (protocols/renault_v1.c): AM, inverted Manchester at 125 us after a 1500 us low / 1000 us high sync.
// A Hitag2 authenticator over {UID, button, 10-bit counter} fills the hop; the key is resolved from the captured
// authenticator against the built-in known-key list (the same approach as Fiat V1). 11 frame bytes: UID, button,
// counter, 32-bit hop, tail, XOR. The decoder never validates the hop (always KEY:??), so the frame round-trips on
// its header and XOR. Round-trips through PPRenaultV1.
// ---------------------------------------------------------------------------
const MASK48 = (1n << 48n) - 1n;
const rv1I4 = (x: bigint, a: number, b: number, c: number, d: number): number =>
  Number((((x >> BigInt(a)) & 1n) << 3n) | (((x >> BigInt(b)) & 1n) << 2n) | (((x >> BigInt(c)) & 1n) << 1n) | ((x >> BigInt(d)) & 1n));
function rv1F20(s: bigint): number {
  const s0 = (0x3C65 >> rv1I4(s, 2, 3, 5, 6)) & 1;
  const s1 = (0x0EE5 >> rv1I4(s, 8, 12, 14, 15)) & 1;
  const s2 = (0x0EE5 >> rv1I4(s, 17, 21, 23, 26)) & 1;
  const s3 = (0x0EE5 >> rv1I4(s, 28, 29, 31, 33)) & 1;
  const s4 = (0x3C65 >> rv1I4(s, 34, 43, 44, 46)) & 1;
  return (0x0DD3929B >> ((s0 << 4) | (s1 << 3) | (s2 << 2) | (s3 << 1) | s4)) & 1;
}
function rv1Lfsr(s: bigint): bigint {
  const fb = (s ^ (s >> 2n) ^ (s >> 3n) ^ (s >> 6n) ^ (s >> 7n) ^ (s >> 8n) ^ (s >> 16n) ^ (s >> 22n) ^ (s >> 23n) ^ (s >> 26n) ^ (s >> 30n) ^ (s >> 41n) ^ (s >> 42n) ^ (s >> 43n) ^ (s >> 46n) ^ (s >> 47n)) & 1n;
  return ((s >> 1n) | (fb << 47n)) & MASK48;
}
/** renault_v1.c hitag2_authenticator: a 32-bit hop from the UID, button and counter under a 6-byte Hitag2 key. */
export function renaultV1Authenticator(uid: number, button: number, counter: number, key: number[]): number {
  let key64 = 0n; for (let i = 0; i < 6; i++) key64 = (key64 << 8n) | BigInt(key[i] & 0xFF);
  const nonce = (((counter & 0x3FF) << 4) | (button & 0x0F)) >>> 0;
  let state = 0n;
  for (let i = 32; i < 48; i++) state = ((state << 1n) | ((key64 >> BigInt(i)) & 1n)) & MASK48;
  for (let i = 0; i < 32; i++) state = ((state << 1n) | BigInt((uid >>> i) & 1)) & MASK48;
  for (let i = 0; i < 32; i++) {
    const nonceBit = BigInt(rv1F20(state)) ^ BigInt((nonce >>> (31 - i)) & 1);
    state = ((state >> 1n) | (((nonceBit ^ ((key64 >> BigInt(31 - i)) & 1n)) & 1n) << 47n)) & MASK48;
  }
  let hop = 0;
  for (let i = 0; i < 32; i++) { hop = ((hop << 1) | rv1F20(state)) >>> 0; state = rv1Lfsr(state); }
  return hop >>> 0;
}
function renaultV1ResolveKey(uid: number, button: number, counter: number, hop: number): number[] | null {
  for (const k of fiatV1KnownKeys) {
    if (renaultV1Authenticator(uid, button, counter, k) === hop) return k;
    for (const b of [0x1, 0x2, 0x4, 0x8]) if (renaultV1Authenticator(uid, b, counter, k) === hop) return k;
  }
  return null;
}
function renaultV1AddBits(up: LD[], value: bigint, nbits: number): void {
  const te = 125;
  for (let i = nbits; i > 0; i--) {
    if ((value >> BigInt(i - 1)) & 1n) { ldEmit(up, true, te); ldEmit(up, false, te); }
    else { ldEmit(up, false, te); ldEmit(up, true, te); }
  }
}

/**
 * Renault V1: Hitag2 re-encrypt. uid/button/counter are the serial/button/10-bit counter; `hop` is the captured
 * authenticator used to pick the fob's key (the first known key when it is not supplied). Round-trips through
 * PPRenaultV1 (serial, button, counter; the decoder never checks the key).
 */
export function renaultV1Encode(uid: number, button: number, counter: number, hop?: number): PPTx {
  const u = uid >>> 0, btn = button & 0x0F, cnt10 = counter & 0x3FF, tail = 0;
  const key = (hop !== undefined ? renaultV1ResolveKey(u, btn, cnt10, hop >>> 0) : null) ?? fiatV1KnownKeys[0];
  const auth = renaultV1Authenticator(u, btn, cnt10, key) >>> 0;
  const raw = new Array<number>(11).fill(0);
  raw[0] = (u >>> 24) & 0xFF; raw[1] = (u >>> 16) & 0xFF; raw[2] = (u >>> 8) & 0xFF; raw[3] = u & 0xFF;
  raw[4] = ((btn & 0x0F) << 4) | ((cnt10 >> 6) & 0x0F);
  raw[5] = ((cnt10 & 0x3F) << 2) | ((auth >>> 30) & 0x03);
  raw[6] = (auth >>> 22) & 0xFF; raw[7] = (auth >>> 14) & 0xFF; raw[8] = (auth >>> 6) & 0xFF;
  raw[9] = (((auth << 2) & 0xFC) | (tail & 0x03)) & 0xFF;
  let x = 0; for (let i = 0; i < 10; i++) x ^= raw[i]; raw[10] = x & 0xFF;
  const data = PPMath.bytesToU64BE(raw.slice(0, 8));
  const key2 = ((raw[8] << 16) | (raw[9] << 8) | raw[10]) >>> 0;
  const te = 125, up: LD[] = [];
  for (let i = 0; i < 250; i++) { ldEmit(up, true, te); ldEmit(up, false, te); }
  for (let frame = 0; frame < 3; frame++) {
    ldEmit(up, false, 1500); ldEmit(up, true, 1000);
    renaultV1AddBits(up, 1n, 16);
    renaultV1AddBits(up, data, 64);
    renaultV1AddBits(up, BigInt(key2), 24);
  }
  return { pulses: ldToPulses(up), fsk: false, shiftHz: 0, fields: { Protocol: 'Renault V1', Bit: '88', Key: hex16(data), Serial: String(u), Btn: btn.toString(16).toUpperCase(), Cnt: cnt10.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Chrysler V0 (protocols/chrysler_v0.c): AM, PWM. Two 80-bit blocks per press (serial block A and serial block B)
// and a 6-bit seed that is the "counter"; no plain counter field. A 4-bit XOR mask keyed by the seed and button
// masks each block. The encoder builds valid plain blocks the way the C does (transform_block / build_payload /
// build_upload), so each block decodes through PPChryslerV0 with Chk OK. Button is Lock (1) or Unlock (2).
// ---------------------------------------------------------------------------
const CV0_XOR = [0x0F, 0x02, 0x40, 0x0C, 0x30, 0x0E, 0x70, 0x08, 0x10, 0x0A, 0x50, 0xF4, 0x2F, 0xF6, 0x6F, 0xF0];
const cv0Reverse6 = (v0: number): number => { let out = 0, v = v0; for (let i = 0; i < 6; i++) { out = ((out << 1) | (v & 1)) & 0xFF; v >>>= 1; } return out; };
/** chrysler_v0_transform_block: XOR each byte with the seed/button-keyed mask (its own inverse). */
function cv0Transform(input: number[], key: number, button: number): number[] {
  let mask = CV0_XOR[key & 0x0F];
  if (button === 1) mask ^= (key & 1) ? 0xF0 : 0x0F;
  return input.map(b => (b ^ mask) & 0xFF);
}
/** chrysler_v0_build_payload: out[0] = (reverse6(counter) << 2) | header, out[1..9] = transform(plain). */
function cv0BuildPayload(plain9: number[], counter: number, button: number, header2: number): number[] {
  const t = cv0Transform(plain9, counter, button);
  return [((cv0Reverse6(counter) << 2) | (header2 & 3)) & 0xFF, ...t];
}
/** The 9-byte plain block A for a serial and button (bytes the decoder reads back as SnA / Cnt / Chk OK). */
function cv0PlainA(serialA: number, button: number): number[] {
  const p = new Array<number>(9).fill(0);
  p[0] = (serialA >>> 24) & 0xFF; p[1] = (serialA >>> 16) & 0xFF; p[2] = (serialA >>> 8) & 0xFF; p[3] = serialA & 0xFF;
  p[4] = p[0] ^ 0xC3;                                   // decoder gate: (key1 ^ 0xC3) == key5
  p[5] = p[0] ^ (button === 2 ? 0x08 : 0x04);           // b1^b6 = 0x08 -> Unlock, 0x04 -> Lock
  return p;
}
/** The 9-byte plain block B for a serial and button (decoder reads back SnB from bytes 0,1,2,7). */
function cv0PlainB(serialB: number, button: number): number[] {
  const p = new Array<number>(9).fill(0);
  p[0] = (serialB >>> 24) & 0xFF; p[1] = (serialB >>> 16) & 0xFF; p[2] = (serialB >>> 8) & 0xFF; p[7] = serialB & 0xFF;
  p[4] = p[0];                                          // decoder gate: key1 == key5
  p[5] = p[0] ^ 0x62;                                   // b1^b6 == 0x62
  p[8] = button === 2 ? 0x10 : 0x00; p[3] = 0;          // (key2low ^ key4) == 0x10 -> Unlock
  return p;
}

/**
 * Chrysler V0: AM PWM. One transmission carries block A (even seed) then block B (odd seed), each 80 bits, with a
 * 16+ short/long preamble and 15600 us frame gaps. Round-trips through PPChryslerV0: block A decodes with SnA and
 * seed = counterA, block B with SnB and seed = counterA - 1, both Chk OK.
 */
export function chryslerV0Encode(serialA: number, serialB: number, button: number, counter: number): PPTx {
  const btn = button === 2 ? 2 : 1;
  let counterA = counter & 0x3F; if (counterA & 1) counterA = (counterA - 1) & 0x3F;
  const counterB = counterA === 0 ? 0x3F : (counterA - 1) & 0x3F;
  const payloadA = cv0BuildPayload(cv0PlainA(serialA >>> 0, btn), counterA, btn, 0);
  const payloadB = cv0BuildPayload(cv0PlainB(serialB >>> 0, btn), counterB, btn, 0);
  const SHORT = 0x12C, ONE = 0x258, LA = 0xD48, LB = 0xE74, GAP = 0x3CF0, PAIRS = 24;
  const pulses: number[] = [];
  const payloadBits = (p: number[]) => {
    for (let bit = 0; bit < 80; bit++) { const v = (p[bit >> 3] >> (7 - (bit & 7))) & 1; pulses.push(v ? ONE : SHORT, v ? -LA : -LB); }
  };
  const preamble = () => { for (let i = 0; i < PAIRS; i++) pulses.push(SHORT, -LB); };
  preamble(); pulses.push(SHORT, -GAP);
  payloadBits(payloadA); pulses.push(SHORT, -GAP);
  preamble(); pulses.push(SHORT, -GAP);
  payloadBits(payloadB); pulses.push(SHORT, -GAP);
  const keyA = PPMath.bytesToU64BE(payloadA.slice(0, 8));
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'Chrysler V0', Bit: '80', Key: hex16(keyA), Serial: String(serialA >>> 0), Btn: btn.toString(16).toUpperCase(), Cnt: counterA.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// PSA (protocols/psa.c + psa_crypto.c): AM, Manchester at 250 / 500 us. Mode 0x23 packs serial, counter, CRC and
// button, applies the inverse second-stage XOR, and brute-forces the Key2 validation byte so the decoder's checksum
// gate passes; bytes 0..1 of the buffer are preserved from the captured Key1 (low nibble 0xA, or PPPsa never commits
// the frame). Round-trips through PPPsa (decrypted, Type 0x23). The TEA mode 0x36 path is built too for completeness.
// ---------------------------------------------------------------------------
function psaSecondStageXorEncrypt(b: number[]): void {
  const E6 = b[8], E7 = b[9];
  const P = [b[2], b[3], b[4], b[5], b[6], b[7]];
  const E5 = P[5] ^ E7 ^ E6, E0 = P[2] ^ E5, E2 = P[4] ^ E0, E4 = P[3] ^ E2, E3 = P[0] ^ E5, E1 = P[1] ^ E3;
  b[2] = E0 & 0xFF; b[3] = E1 & 0xFF; b[4] = E2 & 0xFF; b[5] = E3 & 0xFF; b[6] = E4 & 0xFF; b[7] = E5 & 0xFF;
}
function psaCalcChecksum(b: number[]): void {
  let s = 0; for (let i = 2; i < 8; i++) s += (b[i] & 0xF) + ((b[i] >>> 4) & 0xF);
  b[11] = (s * 0x10) & 0xFF;
}

/**
 * PSA (Peugeot / Citroen), mode 0x23. serial (24-bit), button (4-bit), counter (16-bit) and crc (8-bit). key1High
 * seeds buffer bytes 0..1 (its byte 1 low nibble must be 0xA so the decoder commits); key2Low, when non-zero, pins
 * the preserved validation byte. Round-trips through PPPsa.
 */
export function psaEncode(serial: number, button: number, counter: number, crc: number, key1High = 0x000A0000, key2Low = 0): PPTx {
  const b = new Array<number>(48).fill(0);
  const ser = serial & 0xFFFFFF, cnt = counter & 0xFFFF;
  const init = [(ser >> 16) & 0xFF, (ser >> 8) & 0xFF, ser & 0xFF, (cnt >> 8) & 0xFF, cnt & 0xFF, crc & 0xFF];
  const initButton = button & 0xF;
  const hasKey2 = (key2Low & 0xFFFF) !== 0;
  // Prefer an odd validation byte when choosing one freely: the Key2 LSB is the last Manchester bit sent, and an odd
  // byte ends it low so the 1000 us end mark stays a clean high (an even byte would merge with it and the decoder,
  // whose end gate is +/-199 us, would not commit). A captured Key2 is used as-is.
  const b9list = hasKey2 ? [key2Low & 0xFF] : [...Array(128).keys()].map(i => i * 2 + 1).concat([...Array(128).keys()].map(i => i * 2));
  let found = false;
  for (const b9 of b9list) {
    if (found) break;
    for (let bh = 0; bh < 16 && !found; bh++) {
      b[2] = init[0]; b[3] = init[1]; b[4] = init[2]; b[5] = init[3]; b[6] = init[4]; b[7] = init[5];
      b[8] = (initButton | (bh << 4)) & 0xFF; b[9] = b9 & 0xFF;
      psaSecondStageXorEncrypt(b); psaCalcChecksum(b);
      if ((((b[11] ^ b[8]) & 0xF0)) === 0) { b[8] = (b[8] & 0x0F) | (b[11] & 0xF0); b[13] = b[9] ^ b[8]; found = true; }
    }
  }
  if (!found) {
    b[2] = init[0]; b[3] = init[1]; b[4] = init[2]; b[5] = init[3]; b[6] = init[4]; b[7] = init[5];
    b[8] = initButton; b[9] = hasKey2 ? (key2Low & 0xFF) : 0x23;
    psaSecondStageXorEncrypt(b); psaCalcChecksum(b); b[8] = (b[8] & 0x0F) | (b[11] & 0xF0); b[13] = b[9] ^ b[8];
  }
  b[0] = (key1High >>> 24) & 0xFF; b[1] = (key1High >>> 16) & 0xFF;
  const key1High2 = ((b[0] << 24) | (b[1] << 16) | (b[2] << 8) | b[3]) >>> 0;
  const key1Low = ((b[4] << 24) | (b[5] << 16) | (b[6] << 8) | b[7]) >>> 0;
  const validation = ((b[8] << 8) | b[9]) & 0xFFFF;
  const te = 250, teLong = 500, pulses: number[] = [];
  for (let i = 0; i < 80; i++) pulses.push(te, -te);
  pulses.push(-te, teLong, -te);
  const key1 = (BigInt(key1High2) << 32n) | BigInt(key1Low);
  for (let bit = 63; bit >= 0; bit--) { const v = Number((key1 >> BigInt(bit)) & 1n); pulses.push(v ? te : -te, v ? -te : te); }
  for (let bit = 15; bit >= 0; bit--) { const v = (validation >> bit) & 1; pulses.push(v ? te : -te, v ? -te : te); }
  pulses.push(1000, -1000);
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'PSA', Bit: '128', Key: hex16(key1), Serial: String(ser), Btn: (button & 0xF).toString(16).toUpperCase(), Cnt: cnt.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

// ---------------------------------------------------------------------------
// Ford V1 (protocols/ford_v1.c): FM, Manchester at 65 / 130 us after a long preamble and a short sync. 17 bytes
// (136 bits) with a CRC-16/XMODEM over bytes 3..14. Bytes 6..14 carry the XOR-scrambled serial, button and 20-bit
// counter; the encoder builds a self-consistent plain block so the strict descramble recovers the fields, and the
// header bytes satisfy the decoder's plain[3]==raw[5] / plain[4]==raw[6] gate. Round-trips through PPFordV1 (CRC OK).
// ---------------------------------------------------------------------------
const fordV1Crc16 = (b: number[], from: number, to: number): number => PPMath.crc16(b.slice(from, to), 0x1021, 0x0000);
/**
 * The air-scrambled 9 bytes whose flag-0 descramble (ford_v1_decode_with_flag) gives the plain block, so the
 * decoder's strict branch recovers the fields. The analytic inverse of decode_with_flag(flag 0): x is read back
 * from the nibble-swapped bytes 6/7, then bytes 1..5 and 7 are re-masked with it.
 */
function fordV1AirFromPlain(plain: number[]): number[] {
  const x = (plain[6] & 0xAA) | (plain[7] & 0x55);
  const b7 = (plain[7] & 0xAA) | (plain[6] & 0x55);
  const air = new Array<number>(9).fill(0);
  air[0] = plain[0]; air[8] = plain[8]; air[6] = x; air[7] = (b7 ^ x) & 0xFF;
  for (let i = 1; i <= 5; i++) air[i] = (plain[i] ^ x) & 0xFF;
  return air;
}

/** Ford V1: FM Manchester 65 / 130 us. Serial 32-bit, button (1/2/4/8), counter 20-bit. Round-trips through PPFordV1. */
export function fordV1Encode(serial: number, button: number, counter: number): PPTx {
  const s = serial >>> 0, btn = button & 0x0F, cnt = counter & 0xFFFFF;
  const plain = new Array<number>(9).fill(0);
  plain[0] = s & 0xFF; plain[1] = (s >>> 24) & 0xFF; plain[2] = (s >>> 16) & 0xFF; plain[3] = (s >>> 8) & 0xFF;
  plain[4] = s & 0xFF;                                  // strict gate: decoded[4] == raw[6] (= plain[0])
  plain[5] = ((btn & 0x0F) << 4) | ((cnt >>> 16) & 0x0F);
  plain[6] = (cnt >>> 8) & 0xFF; plain[7] = cnt & 0xFF;
  plain[8] = (plain[5] + plain[6] + plain[7]) & 0xFF;
  const air9 = fordV1AirFromPlain(plain);
  const raw = new Array<number>(17).fill(0);
  raw[0] = 0x80;                                        // first bit high, so the sync short stays distinct (no merge)
  raw[4] = 0x08; raw[5] = (s >>> 8) & 0xFF;             // strict gate: decoded[3] == raw[5]
  for (let i = 0; i < 9; i++) raw[6 + i] = air9[i];
  const crc = fordV1Crc16(raw, 3, 15);
  raw[15] = (crc >>> 8) & 0xFF; raw[16] = crc & 0xFF;
  const te = 65, teLong = 130, pulses: number[] = [];
  for (let i = 0; i < 400; i++) pulses.push(teLong, -teLong);
  pulses.push(teLong, -te);
  for (let by = 0; by < 17; by++) for (let bit = 7; bit >= 0; bit--) { const v = (raw[by] >> bit) & 1; pulses.push(v ? te : -te, v ? -te : te); }
  pulses.push(-260);
  let key1 = 0n; for (let i = 0; i < 7; i++) key1 = (key1 << 8n) | BigInt(raw[i]);
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: 'Ford V1', Bit: '136', Key: hex16(key1), Serial: String(s), Btn: btn.toString(16).toUpperCase(), Cnt: cnt.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

// ---------------------------------------------------------------------------
// Ford V2 (protocols/ford_v2.c): FM, Manchester at 240 us after a 70-pair preamble and a 476 us sync. 13 bytes
// (104 bits): the inverted 16-bit sync 7F A7, serial, button, a 16-bit counter spread over bytes 7..9, and a tail.
// No encryption; the counter bits and the button parity bit are placed so the decoder's structure check passes.
// Round-trips through PPFordV2 (Struct OK). Button is one of Lock/Unlock/Trunk/Panic/RemoteStart.
// ---------------------------------------------------------------------------
/** Ford V2: FM Manchester 240 us. Serial 32-bit, button (0x10/0x11/0x13/0x14/0x15), counter 16-bit. Round-trips through PPFordV2. */
export function fordV2Encode(serial: number, button: number, counter: number, bursts = 3): PPTx {
  const s = serial >>> 0, btn = button & 0xFF, cnt = counter & 0xFFFF;
  const raw = new Array<number>(13).fill(0);
  raw[0] = 0x7F; raw[1] = 0xA7; raw[2] = (s >>> 24) & 0xFF; raw[3] = (s >>> 16) & 0xFF; raw[4] = (s >>> 8) & 0xFF; raw[5] = s & 0xFF;
  raw[6] = btn;
  raw[7] = ((cnt >>> 9) & 0x7F) | ((PPMath.parity8(btn) & 1) << 7);
  raw[8] = (cnt >>> 1) & 0xFF;
  raw[9] = (cnt & 1) << 7;                              // tail bits (raw[9]&0x7F) and raw[10..12] left 0
  const te = 240, syncLo = 476, pulses: number[] = [];
  const burst = () => {
    for (let i = 0; i < 70; i++) pulses.push(-te, te);
    pulses.push(-syncLo, te);
    for (let bitPos = 1; bitPos < 104; bitPos++) {
      const v = (raw[bitPos >> 3] >> (7 - (bitPos & 7))) & 1;
      pulses.push(v ? te : -te, v ? -te : te);
    }
  };
  for (let b = 0; b < Math.max(1, bursts); b++) { burst(); if (b + 1 < Math.max(1, bursts)) pulses.push(16_000); }
  const key = PPMath.bytesToU64BE(raw.slice(0, 8));
  return { pulses, fsk: true, shiftHz: 23_800, fields: { Protocol: 'Ford V2', Bit: '104', Key: hex16(key), Serial: String(s), Btn: btn.toString(16).toUpperCase(), Cnt: cnt.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPreset2FSKDev238Async' } };
}

// ---------------------------------------------------------------------------
// VAG (protocols/vag.c + aut64.c): AM, Manchester. Types 1 and 2 at 300 us (inverted payload, 15-bit frame prefix),
// types 3 and 4 at 500 us (three 750 us sync pairs, two repeats). The payload is AUT64 over {serial, counter, button}
// for types 1/3/4, or a fixed-key TEA for type 2. The real AUT64 keys are not in the keystore, so the app keeps VAG
// EMULATE disabled; the encoder takes the keys as an argument and is round-trip-tested with a made-up key only.
// ---------------------------------------------------------------------------
const VAG_TEA_DELTA = -0x61C88647, VAG_TEA_ROUNDS = 32;
const vagTeaKeySchedule = [0x0B46502D, 0x5E253718, 0x2BF93A19, 0x622C1206];
function vagTeaEncrypt(v: number[]): void {
  let v0 = v[0] | 0, v1 = v[1] | 0, sum = 0;
  for (let i = 0; i < VAG_TEA_ROUNDS; i++) {
    v0 = (v0 + (((((v1 << 4) ^ (v1 >>> 5)) + v1) | 0) ^ ((sum + vagTeaKeySchedule[sum & 3]) | 0))) | 0;
    sum = (sum + VAG_TEA_DELTA) | 0;
    v1 = (v1 + (((((v0 << 4) ^ (v0 >>> 5)) + v0) | 0) ^ ((sum + vagTeaKeySchedule[(sum >>> 11) & 3]) | 0))) | 0;
  }
  v[0] = v0 >>> 0; v[1] = v1 >>> 0;
}
const vagBtnToByte = (btn: number, type: number): number => {
  if (type === 1) return btn & 0xFF;
  return btn === 0x1 ? 0x10 : btn === 0x2 ? 0x20 : btn === 0x4 ? 0x40 : (btn & 0xFF);
};
const vagDispatchByte = (btnByte: number, type: number): number => {
  if (type === 1 || type === 2) return (btnByte === 0x20 || btnByte === 2) ? 0x2A : (btnByte === 0x40 || btnByte === 4) ? 0x46 : (btnByte === 0x10 || btnByte === 1) ? 0x1C : 0x2A;
  return (btnByte === 0x20 || btnByte === 2) ? 0x2B : (btnByte === 0x40 || btnByte === 4) ? 0x47 : (btnByte === 0x10 || btnByte === 1) ? 0x1D : 0x2B;
};
const vagManBit = (pulses: number[], bit: number, te: number): void => { pulses.push(bit ? te : -te, bit ? -te : te); };

/**
 * VAG (VW / Audi / Seat / Skoda): AM Manchester. serial 32-bit, button, counter 24-bit, and the frame type (1/2/3/4).
 * `keys` are the AUT64 keys (slot index byte = slot + 1), needed for types 1/3/4; type 2 uses the built-in TEA key.
 * Round-trips through PPVag; EMULATE in the app stays disabled until the real keys are in the keystore.
 */
export function vagEncode(serial: number, button: number, counter: number, type = 2, keys: PPAut64Key[] = PPVag.aut64Keys): PPTx {
  const ser = serial >>> 0, cnt = counter & 0xFFFFFF;
  const typeByte = 0xC0;                                // VW; never 0x00 (the C would convert type 1 -> type 2)
  const btnByte = vagBtnToByte(button, type);
  const dispatch = vagDispatchByte(btnByte, type);
  const block = [(ser >>> 24) & 0xFF, (ser >>> 16) & 0xFF, (ser >>> 8) & 0xFF, ser & 0xFF, cnt & 0xFF, (cnt >>> 8) & 0xFF, (cnt >>> 16) & 0xFF, btnByte & 0xFF];
  if (type === 2) {
    const v = [((block[0] << 24) | (block[1] << 16) | (block[2] << 8) | block[3]) >>> 0, ((block[4] << 24) | (block[5] << 16) | (block[6] << 8) | block[7]) >>> 0];
    vagTeaEncrypt(v);
    block[0] = (v[0] >>> 24) & 0xFF; block[1] = (v[0] >>> 16) & 0xFF; block[2] = (v[0] >>> 8) & 0xFF; block[3] = v[0] & 0xFF;
    block[4] = (v[1] >>> 24) & 0xFF; block[5] = (v[1] >>> 16) & 0xFF; block[6] = (v[1] >>> 8) & 0xFF; block[7] = v[1] & 0xFF;
  } else {
    const keyIdx = type === 4 ? 2 : type === 3 ? 1 : 0;
    const key = keys.find(k => k.index === keyIdx + 1);
    if (!key) throw new Error('VAG AUT64 key not loaded');
    PPAut64.encrypt(key, block);
  }
  const key1High = ((typeByte << 24) | (block[0] << 16) | (block[1] << 8) | block[2]) >>> 0;
  const key1Low = ((block[3] << 24) | (block[4] << 16) | (block[5] << 8) | block[6]) >>> 0;
  const key2Low = (((block[7] & 0xFF) << 8) | (dispatch & 0xFF)) & 0xFFFF;
  const key1 = (BigInt(key1High) << 32n) | BigInt(key1Low);
  const pulses: number[] = [];
  if (type === 1 || type === 2) {
    const te = 300;
    for (let i = 0; i < 220; i++) pulses.push(te, -te);
    pulses.push(-te, te);
    const prefix = type === 1 ? 0xAF3F : 0xAF1C;
    for (let i = 15; i >= 0; i--) vagManBit(pulses, (prefix >> i) & 1, te);
    const key1Inv = (~key1) & MASK64;
    for (let i = 63; i >= 0; i--) vagManBit(pulses, Number((key1Inv >> BigInt(i)) & 1n), te);
    const key2Inv = (~key2Low) & 0xFFFF;
    for (let i = 15; i >= 0; i--) vagManBit(pulses, (key2Inv >> i) & 1, te);
    pulses.push(-6000);
  } else {
    const te = 500;
    for (let r = 0; r < 2; r++) {
      for (let i = 0; i < 45; i++) pulses.push(te, -te);
      pulses.push(1000, -te);
      for (let i = 0; i < 3; i++) pulses.push(750, -750);
      for (let i = 63; i >= 0; i--) vagManBit(pulses, Number((key1 >> BigInt(i)) & 1n), te);
      for (let i = 15; i >= 0; i--) vagManBit(pulses, (key2Low >> i) & 1, te);
      pulses.push(-10_000);
    }
  }
  return { pulses, fsk: false, shiftHz: 0, fields: { Protocol: 'VAG', Bit: '80', Key: hex16(key1), Serial: String(ser), Btn: btnByte.toString(16).toUpperCase(), Cnt: cnt.toString(16).toUpperCase(), Preset: 'FuriHalSubGhzPresetOok650Async' } };
}

export const ppEncodeVersion = 7;
