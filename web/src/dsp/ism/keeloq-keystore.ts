/**
 * Manufacturer-key keystore for the KeeLoq / car-key decoders. The keys are embedded at build time as one
 * obfuscated base64 blob in the gitignored, generated pp-keys.gen.ts (written by tools/pp_keys_gen.py); none
 * appear as plaintext in the bundle. This module deobfuscates the blob in memory at load, fills the KIA keys
 * used by the ProtoPirate decoders, and offers the manufacturer-scan used by Star Line and the generic KeeLoq
 * remotes. When no key source was available at build time the blob is empty and every decoder behaves as before.
 *
 * The scan mirrors Flipper's keeloq_common.c learning types and the per-protocol discriminator (keeloq.c uses a
 * 4-bit button and a 10-bit serial check; star_line.c uses an 8-bit button and an 8-bit serial check), accepting
 * a key only when the decrypted discriminator matches the serial, and reporting the manufacturer name.
 */
import { PP_KEYS_B64 } from '../pp-keys.gen.js';
import { KeeLoq, PPKeys, M32 } from './pirate/pp-base.js';

const MASK64 = (1n << 64n) - 1n;

// ---- deobfuscation (twin of tools/pp_keys_gen.py; SplitMix64 keystream XOR) --------------------------------
const SM64_GAMMA = 0x9E3779B97F4A7C15n, SM64_MIX1 = 0xBF58476D1CE4E5B9n, SM64_MIX2 = 0x94D049BB133111EBn;
const rotl64 = (x: bigint, r: number): bigint => ((x << BigInt(r)) | (x >> BigInt(64 - r))) & MASK64;
const SEED = (0x4D41594845524655n ^ rotl64(0x50504B4559533031n, 17) ^ rotl64(0x9E3779B97F4A7C15n, 41)) & MASK64;

function keystream(n: number): Uint8Array {
  const out = new Uint8Array(n);
  let state = SEED, i = 0;
  while (i < n) {
    state = (state + SM64_GAMMA) & MASK64;
    let z = state;
    z = ((z ^ (z >> 30n)) * SM64_MIX1) & MASK64;
    z = ((z ^ (z >> 27n)) * SM64_MIX2) & MASK64;
    z = z ^ (z >> 31n);
    for (let j = 0; j < 8 && i < n; j++, i++) out[i] = Number((z >> BigInt(56 - 8 * j)) & 0xFFn);
  }
  return out;
}

function b64ToBytes(s: string): Uint8Array {
  if (!s) return new Uint8Array(0);
  const bin = atob(s);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export interface MfCode { name: string; type: number; key: bigint }

function loadKeystore(): MfCode[] {
  const raw = b64ToBytes(PP_KEYS_B64);
  if (raw.length < 2) return [];
  const ks = keystream(raw.length);
  const p = new Uint8Array(raw.length);
  for (let i = 0; i < raw.length; i++) p[i] = raw[i] ^ ks[i];
  const count = (p[0] << 8) | p[1];
  const out: MfCode[] = [];
  let i = 2;
  for (let n = 0; n < count && i + 10 <= p.length; n++) {
    const type = p[i++];
    let key = 0n;
    for (let j = 0; j < 8; j++) key = (key << 8n) | BigInt(p[i++]);
    const len = p[i++];
    if (i + len > p.length) break;
    let name = '';
    for (let j = 0; j < len; j++) name += String.fromCharCode(p[i++]);
    name = decodeURIComponent(escape(name));   // UTF-8 bytes -> string
    out.push({ name, type, key });
  }
  return out;
}

export const mfcodes: MfCode[] = loadKeystore();
const byName = new Map<string, MfCode>();
for (const m of mfcodes) byName.set(m.name, m);

/** Owner-specified name mapping for the ProtoPirate KIA decoders. */
function installKiaKeys(): void {
  PPKeys.kiaMf = byName.get('KIA_Hyundai_V3&4')?.key ?? PPKeys.kiaMf;
  PPKeys.kiaV5 = byName.get('KIA_Hyundai_V5')?.key ?? PPKeys.kiaV5;
  PPKeys.kiaV6A = byName.get('KH6_a')?.key ?? PPKeys.kiaV6A;
  PPKeys.kiaV6B = byName.get('KH6_b')?.key ?? PPKeys.kiaV6B;
}
installKiaKeys();

/** Whether any manufacturer keys were embedded (false in a dev/fork build without the secret). */
export const hasKeys = mfcodes.length > 0;

// ---- learning types (keeloq_common.c) ---------------------------------------------------------------------
const SIMPLE = 1, NORMAL = 2, UNKNOWN = 0, MAGIC_XOR_1 = 4, MAGIC_SERIAL_1 = 6, MAGIC_SERIAL_2 = 7, MAGIC_SERIAL_3 = 8;

const u32 = (v: bigint): bigint => v & M32;
const mirror = (key: bigint): bigint => {
  let r = 0n;
  for (let i = 0; i < 64; i += 8) r |= ((key >> BigInt(i)) & 0xFFn) << BigInt(56 - i);
  return r & MASK64;
};
const magicXor1 = (serial: bigint, xor: bigint): bigint => (((serial & 0x0FFFFFFFn) << 32n) | (serial & 0x0FFFFFFFn)) ^ xor;
const magicSerial1 = (serial: bigint, man: bigint): bigint => {
  const s = serial & 0x0FFFFFFFn;
  return ((man & M32) | (s << 40n) | ((((s & 0xFFn) + ((s >> 8n) & 0xFFn)) & 0xFFn) << 32n)) & MASK64;
};
const magicSerial2 = (data: bigint, man: bigint): bigint => {
  const p = [Number(data & 0xFFn), Number((data >> 8n) & 0xFFn), Number((data >> 16n) & 0xFFn), Number((data >> 24n) & 0xFFn)];
  let m = man;
  const set = (byteIdx: number, val: number): void => {
    const sh = BigInt(byteIdx * 8);
    m = (m & ~(0xFFn << sh) & MASK64) | (BigInt(val & 0xFF) << sh);
  };
  set(7, p[0]); set(6, p[1]); set(5, p[2]); set(4, p[3]);
  return m & MASK64;
};
const magicSerial3 = (data: bigint, man: bigint): bigint => (man & 0xFFFFFFFFFF000000n) | (data & 0xFFFFFFn);

/** Result of a successful manufacturer scan. */
export interface KeeloqMatch { name: string; decrypt: bigint; cnt: bigint }

/**
 * keeloq.c manufacturer scan: 4-bit button, 28-bit serial, 10-bit serial discriminator. KIA keys (type >= 9) are
 * their own protocols and are skipped here. Returns the first manufacturer whose decrypted frame matches.
 */
export function keeloqScan(fix: bigint, hop: bigint): KeeloqMatch | null {
  const btn = (fix >> 28n) & 0xFn;
  const serial = fix & 0x0FFFFFFFn;
  const disc = serial & 0x3FFn;
  const check = (dec: bigint): boolean => ((dec >> 28n) & 0xFn) === btn && ((dec >> 16n) & 0x3FFn) === disc;
  for (const m of mfcodes) {
    if (m.type >= 9) continue;
    const tries: bigint[] = [];
    switch (m.type) {
      case SIMPLE: tries.push(KeeLoq.decrypt(hop, m.key)); break;
      case NORMAL: tries.push(KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, m.key))); break;
      case UNKNOWN:
        tries.push(KeeLoq.decrypt(hop, m.key), KeeLoq.decrypt(hop, mirror(m.key)),
          KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, m.key)), KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, mirror(m.key))));
        break;
      case MAGIC_XOR_1: tries.push(KeeLoq.decrypt(hop, magicXor1(serial, m.key))); break;
      case MAGIC_SERIAL_1: tries.push(KeeLoq.decrypt(hop, magicSerial1(serial, m.key))); break;
      case MAGIC_SERIAL_2: tries.push(KeeLoq.decrypt(hop, magicSerial2(u32(fix), m.key))); break;
      case MAGIC_SERIAL_3: tries.push(KeeLoq.decrypt(hop, magicSerial3(u32(fix), m.key))); break;
      default: break;                                   // secure (BFT) and FAAC need a seed not present here
    }
    for (const dec of tries) if (check(dec)) return { name: m.name, decrypt: dec, cnt: dec & 0xFFFFn };
  }
  return null;
}

/**
 * star_line.c selector: 8-bit button, 8-bit serial discriminator, learning types simple / normal / unknown only.
 */
export function starLineScan(fix: bigint, hop: bigint): KeeloqMatch | null {
  const endSerial = fix & 0xFFn;
  const btn = (fix >> 24n) & 0xFFn;
  const check = (dec: bigint): boolean => ((dec >> 24n) & 0xFFn) === btn && ((dec >> 16n) & 0xFFn) === endSerial;
  for (const m of mfcodes) {
    if (m.type >= 9) continue;
    const tries: bigint[] = [];
    if (m.type === SIMPLE) tries.push(KeeLoq.decrypt(hop, m.key));
    else if (m.type === NORMAL) tries.push(KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, m.key)));
    else if (m.type === UNKNOWN)
      tries.push(KeeLoq.decrypt(hop, m.key), KeeLoq.decrypt(hop, mirror(m.key)),
        KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, m.key)), KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, mirror(m.key))));
    for (const dec of tries) if (check(dec)) return { name: m.name, decrypt: dec, cnt: dec & 0xFFFFn };
  }
  return null;
}
