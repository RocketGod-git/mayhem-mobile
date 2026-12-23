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

export const ppEncodeVersion = 5;
