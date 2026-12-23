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

export const ppEncodeVersion = 2;
