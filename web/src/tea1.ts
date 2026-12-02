/**
 * TEA1 key stream generator (TETRA air interface encryption, TEA set A), receive/research only. No DOM.
 *
 * TEA1 is the export-grade TETRA cipher. Its 80-bit cipher key is passed through a key-register
 * initialization that collapses it to a 32-bit register before any keystream is produced (see
 * tea1InitKeyRegister). That compression is the deliberate weakening behind CVE-2022-24402
 * (Midnight Blue, TETRA:BURST, USENIX Security 2023): the keystream depends on the key only through
 * those 32 bits, so the effective key space is 2^32 and can be searched exhaustively. TEA2 and TEA3
 * do not have this reduction and are NOT broken this way.
 *
 * The algorithm is public. TEA set A was released by ETSI in February 2025; a reverse-engineered
 * reference (Midnight Blue, "TETRA_crypto", Apache-2.0; also documented at cryptomuseum.com) predates
 * it. This is a clean-room TypeScript reimplementation written against that public description. It is
 * verified against the two published TEA1 test vectors (see tea1.test at the bottom of the harness).
 *
 * The register math is done in two 32-bit halves rather than with BigInt so the brute-force search can
 * run at a useful rate; tea1Inner is the hot path.
 */

/* S-box and the two 8-entry lookup tables of the state-word mixer (public TEA1 constants). */
const SBOX = new Uint8Array([
  0x9B, 0xF8, 0x3B, 0x72, 0x75, 0x62, 0x88, 0x22, 0xFF, 0xA6, 0x10, 0x4D, 0xA9, 0x97, 0xC3, 0x7B,
  0x9F, 0x78, 0xF3, 0xB6, 0xA0, 0xCC, 0x17, 0xAB, 0x4A, 0x41, 0x8D, 0x89, 0x25, 0x87, 0xD3, 0xE3,
  0xCE, 0x47, 0x35, 0x2C, 0x6D, 0xFC, 0xE7, 0x6A, 0xB8, 0xB7, 0xFA, 0x8B, 0xCD, 0x74, 0xEE, 0x11,
  0x23, 0xDE, 0x39, 0x6C, 0x1E, 0x8E, 0xED, 0x30, 0x73, 0xBE, 0xBB, 0x91, 0xCA, 0x69, 0x60, 0x49,
  0x5F, 0xB9, 0xC0, 0x06, 0x34, 0x2A, 0x63, 0x4B, 0x90, 0x28, 0xAC, 0x50, 0xE4, 0x6F, 0x36, 0xB0,
  0xA4, 0xD2, 0xD4, 0x96, 0xD5, 0xC9, 0x66, 0x45, 0xC5, 0x55, 0xDD, 0xB2, 0xA1, 0xA8, 0xBF, 0x37,
  0x32, 0x2B, 0x3E, 0xB5, 0x5C, 0x54, 0x67, 0x92, 0x56, 0x4C, 0x20, 0x6B, 0x42, 0x9D, 0xA7, 0x58,
  0x0E, 0x52, 0x68, 0x95, 0x09, 0x7F, 0x59, 0x9C, 0x65, 0xB1, 0x64, 0x5E, 0x4F, 0xBA, 0x81, 0x1C,
  0xC2, 0x0C, 0x02, 0xB4, 0x31, 0x5B, 0xFD, 0x1D, 0x0A, 0xC8, 0x19, 0x8F, 0x83, 0x8A, 0xCF, 0x33,
  0x9E, 0x3A, 0x80, 0xF2, 0xF9, 0x76, 0x26, 0x44, 0xF1, 0xE2, 0xC4, 0xF5, 0xD6, 0x51, 0x46, 0x07,
  0x14, 0x61, 0xF4, 0xC1, 0x24, 0x7A, 0x94, 0x27, 0x00, 0xFB, 0x04, 0xDF, 0x1F, 0x93, 0x71, 0x53,
  0xEA, 0xD8, 0xBD, 0x3D, 0xD0, 0x79, 0xE6, 0x7E, 0x4E, 0x9A, 0xD7, 0x98, 0x1B, 0x05, 0xAE, 0x03,
  0xC7, 0xBC, 0x86, 0xDB, 0x84, 0xE8, 0xD1, 0xF7, 0x16, 0x21, 0x6E, 0xE5, 0xCB, 0xA3, 0x1A, 0xEC,
  0xA2, 0x7D, 0x18, 0x85, 0x48, 0xDA, 0xAA, 0xF0, 0x08, 0xC6, 0x40, 0xAD, 0x57, 0x0D, 0x29, 0x82,
  0x7C, 0xE9, 0x8C, 0xFE, 0xDC, 0x0F, 0x2D, 0x3C, 0x2E, 0xF6, 0x15, 0x2F, 0xAF, 0xE1, 0xEB, 0x3F,
  0x99, 0x43, 0x13, 0x0B, 0xE0, 0xA5, 0x12, 0x77, 0x5D, 0xB3, 0x38, 0xD9, 0xEF, 0x5A, 0x01, 0x70,
]);
const LUT_A = [0xDA86, 0x85E9, 0x29B5, 0x2BC6, 0x8C6B, 0x974C, 0xC671, 0x93E2];
const LUT_B = [0x85D6, 0x791A, 0xE985, 0xC671, 0x2B9C, 0xEC92, 0xC62B, 0x9C47];

/** A state 16-bit word to a derived byte, one bit at a time (taps on bits 7,0 of the low byte and 1,2 of the high). */
function stateWordToByte(w: number, lut: number[]): number {
  let s0 = w & 0xff, s1 = (w >> 8) & 0xff, out = 0;
  for (let i = 0; i < 8; i++) {
    const dist = ((s0 >> 7) & 1) | ((s0 << 1) & 2) | ((s1 << 1) & 12);
    if (lut[i] & (1 << dist)) out |= 1 << i;
    s0 = ((s0 >> 1) | (s0 << 7)) & 0xff;
    s1 = ((s1 >> 1) | (s1 << 7)) & 0xff;
  }
  return out;
}
/** A fixed bit re-ordering of one state byte. */
function reorderByte(b: number): number {
  let o = 0;
  o |= (b << 6) & 0x40; o |= (b << 1) & 0x20; o |= (b << 2) & 0x08; o |= (b >> 3) & 0x14;
  o |= (b >> 2) & 0x01; o |= (b >> 5) & 0x02; o |= (b << 4) & 0x80;
  return o & 0xff;
}

/* Precomputed tables for the hot path: the two word mixers over all 2^16 inputs, and the byte reorder. */
const NEWBYTE_A = new Uint8Array(0x10000);
const NEWBYTE_B = new Uint8Array(0x10000);
const REORDER = new Uint8Array(0x100);
for (let w = 0; w < 0x10000; w++) { NEWBYTE_A[w] = stateWordToByte(w, LUT_A); NEWBYTE_B[w] = stateWordToByte(w, LUT_B); }
for (let b = 0; b < 0x100; b++) REORDER[b] = reorderByte(b);

/**
 * Expand the 32-bit short IV (the TETRA frame numbers, see tetraBuildIv) into the 64-bit IV register.
 * Returned as [hi32, lo32]. Done once per burst, so BigInt is fine here.
 */
export function tea1ExpandIv(shortIv: number): [number, number] {
  const s = BigInt(shortIv >>> 0);
  let x = s ^ 0x96724FA1n;
  x = ((x << 8n) | (x >> 24n)) & 0xFFFFFFFFn;        // rotate left 8 (32-bit)
  let iv = (s << 32n) | x;                            // 64-bit
  iv = ((iv >> 8n) | (iv << 56n)) & 0xFFFFFFFFFFFFFFFFn; // rotate right 8 (64-bit)
  return [Number(iv >> 32n) >>> 0, Number(iv & 0xFFFFFFFFn) >>> 0];
}

/**
 * Initialize the 32-bit key register from the 80-bit (10-byte) cipher key. This is the entropy-reducing
 * step: the 80-bit key only ever reaches the keystream through these 32 bits.
 */
export function tea1InitKeyRegister(key: ArrayLike<number>): number {
  let r = 0;
  for (let i = 0; i < 10; i++) r = (((r << 8) >>> 0) | SBOX[(((r >>> 24) ^ key[i] ^ r) & 0xff)]) >>> 0;
  return r >>> 0;
}

/**
 * The TEA1 core. [ivHi]/[ivLo] are the 64-bit IV register (from tea1ExpandIv); [keyReg] is the 32-bit
 * key register (from tea1InitKeyRegister, or a brute-force candidate). Writes [n] keystream bytes to [out].
 * 54 warm-up rounds before the first output byte, 19 between each byte after (per the public reference).
 */
export function tea1Inner(ivHi: number, ivLo: number, keyReg: number, n: number, out: Uint8Array): void {
  let hi = ivHi >>> 0, lo = ivLo >>> 0, kr = keyReg >>> 0;
  let skip = 54;
  for (let i = 0; i < n; i++) {
    for (let j = 0; j < skip; j++) {
      const sb = SBOX[((kr >>> 24) ^ kr) & 0xff];          // key-register non-linear feedback
      kr = (((kr << 8) >>> 0) | sb) >>> 0;
      const mix = NEWBYTE_A[(lo >>> 8) & 0xffff];           // bits 8..23 of the IV register
      const d56 = NEWBYTE_B[(hi >>> 8) & 0xffff];           // bits 40..55
      const re4 = REORDER[hi & 0xff];                        // bits 32..39
      const nb = (d56 ^ (hi >>> 24) ^ re4 ^ sb) & 0xff;     // new low byte, bits 56..63 mixed in
      const newHi = ((((hi << 8) >>> 0) | (lo >>> 24)) ^ mix) >>> 0; // reg<<8, mix xored at bit 32
      const newLo = (((lo << 8) >>> 0) | nb) >>> 0;          // new byte at bit 0
      hi = newHi; lo = newLo;
    }
    out[i] = (hi >>> 24) & 0xff;
    skip = 19;
  }
}

/** Full TEA1: from the 32-bit short IV and the 10-byte key to [n] keystream bytes. */
export function tea1(shortIv: number, key: ArrayLike<number>, n: number): Uint8Array {
  const [hi, lo] = tea1ExpandIv(shortIv);
  const out = new Uint8Array(n);
  tea1Inner(hi, lo, tea1InitKeyRegister(key), n, out);
  return out;
}

/** The TETRA frame numbers that form the short IV. */
export interface TetraFrameNumbers { hn: number; mn: number; fn: number; tn: number; dir: number }
/**
 * Build the 32-bit short IV from the TETRA frame numbers (hyperframe, multiframe 1..60, frame 1..18,
 * timeslot 1..4, direction 0 downlink / 1 uplink). All of these are observable by a passive receiver.
 */
export function tetraBuildIv(f: TetraFrameNumbers): number {
  return (((f.tn - 1) | (f.fn << 2) | (f.mn << 7) | ((f.hn & 0x7fff) << 13) | (f.dir << 28)) >>> 0);
}

/**
 * XOR [n] bits of TEA1 keystream (bytes, most-significant bit first) onto [bits] starting at [from].
 * TETRA air interface encryption XORs the keystream segment onto the plaintext of the logical channel;
 * this applies it over a run of unpacked bits (one bit per array element), which is how our MAC decoder
 * carries a block. Encryption and decryption are the same operation.
 */
export function tea1XorBits(bits: Uint8Array | number[], from: number, n: number, ks: Uint8Array): void {
  for (let i = 0; i < n; i++) {
    const kb = (ks[i >> 3] >> (7 - (i & 7))) & 1;
    bits[from + i] = (bits[from + i] ^ kb) & 1;
  }
}
