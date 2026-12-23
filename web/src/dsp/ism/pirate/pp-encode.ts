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
import { KeeLoq, MASK64, M32, PPMath } from './pp-base.js';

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

export const ppEncodeVersion = 4;
