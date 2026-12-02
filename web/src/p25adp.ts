/**
 * P25 ADP (Motorola Advanced Digital Privacy), receive/research only. No DOM.
 *
 * ADP is Motorola's proprietary P25 encryption option, algorithm ID 0xAA. It is plain RC4 (ARC4) keyed with a 40-bit
 * (5-byte) user key concatenated with the per-call 72-bit (9-byte) Message Indicator, with the first 256 keystream
 * bytes discarded, and the remaining keystream XORed onto the IMBE voice bits of each LDU. The MI is sent in clear in
 * the P25 header (HDU) and in every LDU2 encryption sync, Reed-Solomon protected, so a passive receiver reads it off
 * the air with our shipping P25 decoder (dsp/ham/p25.ts, P25EncSync.mi / algId / keyId). The only secret is the 40-bit
 * key, and 2^40 is brute-forceable: an exhaustive search is feasible on commodity hardware (hours on a many-core CPU,
 * minutes on a GPU/FPGA), and much less with a known-plaintext crib on the voice frames.
 *
 * Clean-room: the RC4 core is verified bit-exact against the published RFC 6229 test vectors (see p25replay.ts
 * modeVerify). The ADP key construction (key || MI, drop 256) is the construction documented by the public OP25 /
 * DSD reference implementations and matches Motorola's ADP as reverse-engineered there; there is no official TIA
 * test vector for the ADP-specific framing, so the exact mapping of keystream bytes onto the IMBE codeword inside a
 * real LDU is the one open item needing an over-the-air known-key capture to pin (see the caveats in p25replay.ts).
 */

/** RC4 (ARC4) state: the key-scheduled permutation plus the two stream indices. */
export interface Rc4 { s: Uint8Array; i: number; j: number }

/** RC4 key schedule (KSA): build the 256-byte permutation from [key]. */
export function rc4Init(key: ArrayLike<number>): Rc4 {
  const s = new Uint8Array(256);
  for (let i = 0; i < 256; i++) s[i] = i;
  let j = 0;
  const klen = key.length;
  for (let i = 0; i < 256; i++) {
    j = (j + s[i] + (key[i % klen] & 0xff)) & 0xff;
    const t = s[i]; s[i] = s[j]; s[j] = t;
  }
  return { s, i: 0, j: 0 };
}

/** RC4 PRGA: pull [n] keystream bytes, advancing the state. */
export function rc4Keystream(r: Rc4, n: number): Uint8Array {
  const out = new Uint8Array(n), s = r.s;
  let i = r.i, j = r.j;
  for (let k = 0; k < n; k++) {
    i = (i + 1) & 0xff;
    j = (j + s[i]) & 0xff;
    const t = s[i]; s[i] = s[j]; s[j] = t;
    out[k] = s[(s[i] + s[j]) & 0xff];
  }
  r.i = i; r.j = j;
  return out;
}

/** Discard [n] keystream bytes (the ADP warm-up skips 256). */
export function rc4Discard(r: Rc4, n: number): void {
  const s = r.s;
  let i = r.i, j = r.j;
  for (let k = 0; k < n; k++) {
    i = (i + 1) & 0xff;
    j = (j + s[i]) & 0xff;
    const t = s[i]; s[i] = s[j]; s[j] = t;
  }
  r.i = i; r.j = j;
}

/** How many keystream bytes ADP throws away before use. */
export const ADP_DROP = 256;
/** ADP's algorithm ID in the P25 encryption sync. */
export const ADP_ALGID = 0xAA;

/**
 * Build the ADP RC4 key: the 5-byte (40-bit) ADP key followed by the Message Indicator. P25's MI is 9 bytes (72
 * bits); the public ADP implementations key RC4 with the 5 key bytes plus the first 8 MI bytes (a 13-byte RC4 key).
 * [key5] is the 40-bit key (5 bytes), [mi] the MI (>= 8 bytes).
 */
export function adpRc4Key(key5: ArrayLike<number>, mi: ArrayLike<number>): Uint8Array {
  const k = new Uint8Array(13);
  for (let i = 0; i < 5; i++) k[i] = key5[i] & 0xff;
  for (let i = 0; i < 8; i++) k[5 + i] = mi[i] & 0xff;
  return k;
}

/**
 * The ADP keystream for one call: RC4 over (key5 || MI), the first ADP_DROP (256) bytes discarded, then [n] bytes
 * returned. Those bytes are XORed onto the IMBE voice payload of the call's LDUs.
 */
export function adpKeystream(key5: ArrayLike<number>, mi: ArrayLike<number>, n: number): Uint8Array {
  const r = rc4Init(adpRc4Key(key5, mi));
  rc4Discard(r, ADP_DROP);
  return rc4Keystream(r, n);
}

/** XOR [data] with the ADP keystream (key5 || MI, drop 256). Returns a new array; encryption and decryption are one call. */
export function adpXor(data: ArrayLike<number>, key5: ArrayLike<number>, mi: ArrayLike<number>): Uint8Array {
  const ks = adpKeystream(key5, mi, data.length);
  const out = new Uint8Array(data.length);
  for (let i = 0; i < data.length; i++) out[i] = (data[i] ^ ks[i]) & 0xff;
  return out;
}

/** A 40-bit key number (0..2^40-1) to its 5 big-endian bytes, for the brute-force search. */
export function key40ToBytes(k: number): Uint8Array {
  return Uint8Array.of((k / 0x100000000) & 0xff, (k >>> 24) & 0xff, (k >>> 16) & 0xff, (k >>> 8) & 0xff, k & 0xff);
}
