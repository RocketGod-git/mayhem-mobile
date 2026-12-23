/**
 * Port of ProtoPirate protocols/aut64.c (decrypt and unpack; GPL-3.0). Twin of pirate/PPAut64.kt. AUT64, 12 rounds,
 * 8-byte block (Garcia et al., USENIX Security 2016). Encrypt is encoder-only and does not ship.
 */
export class PPAut64Key {
  index = 0;
  readonly key = new Array<number>(8).fill(0);
  readonly pbox = new Array<number>(8).fill(0);
  readonly sbox = new Array<number>(16).fill(0);
}

const NUM_ROUNDS = 12, BLOCK_SIZE = 8;

const tableLn = [
  [4, 5, 6, 7, 0, 1, 2, 3], [5, 4, 7, 6, 1, 0, 3, 2], [6, 7, 4, 5, 2, 3, 0, 1], [7, 6, 5, 4, 3, 2, 1, 0],
  [0, 1, 2, 3, 4, 5, 6, 7], [1, 0, 3, 2, 5, 4, 7, 6], [2, 3, 0, 1, 6, 7, 4, 5], [3, 2, 1, 0, 7, 6, 5, 4],
  [5, 4, 7, 6, 1, 0, 3, 2], [4, 5, 6, 7, 0, 1, 2, 3], [7, 6, 5, 4, 3, 2, 1, 0], [6, 7, 4, 5, 2, 3, 0, 1],
];
const tableUn = [
  [1, 0, 3, 2, 5, 4, 7, 6], [0, 1, 2, 3, 4, 5, 6, 7], [3, 2, 1, 0, 7, 6, 5, 4], [2, 3, 0, 1, 6, 7, 4, 5],
  [5, 4, 7, 6, 1, 0, 3, 2], [4, 5, 6, 7, 0, 1, 2, 3], [7, 6, 5, 4, 3, 2, 1, 0], [6, 7, 4, 5, 2, 3, 0, 1],
  [3, 2, 1, 0, 7, 6, 5, 4], [2, 3, 0, 1, 6, 7, 4, 5], [1, 0, 3, 2, 5, 4, 7, 6], [0, 1, 2, 3, 4, 5, 6, 7],
];
const tableOffset = [0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0, 0x0,
  0x0, 0x1, 0x2, 0x3, 0x4, 0x5, 0x6, 0x7, 0x8, 0x9, 0xA, 0xB, 0xC, 0xD, 0xE, 0xF,
  0x0, 0x2, 0x4, 0x6, 0x8, 0xA, 0xC, 0xE, 0x3, 0x1, 0x7, 0x5, 0xB, 0x9, 0xF, 0xD,
  0x0, 0x3, 0x6, 0x5, 0xC, 0xF, 0xA, 0x9, 0xB, 0x8, 0xD, 0xE, 0x7, 0x4, 0x1, 0x2,
  0x0, 0x4, 0x8, 0xC, 0x3, 0x7, 0xB, 0xF, 0x6, 0x2, 0xE, 0xA, 0x5, 0x1, 0xD, 0x9,
  0x0, 0x5, 0xA, 0xF, 0x7, 0x2, 0xD, 0x8, 0xE, 0xB, 0x4, 0x1, 0x9, 0xC, 0x3, 0x6,
  0x0, 0x6, 0xC, 0xA, 0xB, 0xD, 0x7, 0x1, 0x5, 0x3, 0x9, 0xF, 0xE, 0x8, 0x2, 0x4,
  0x0, 0x7, 0xE, 0x9, 0xF, 0x8, 0x1, 0x6, 0xD, 0xA, 0x3, 0x4, 0x2, 0x5, 0xC, 0xB,
  0x0, 0x8, 0x3, 0xB, 0x6, 0xE, 0x5, 0xD, 0xC, 0x4, 0xF, 0x7, 0xA, 0x2, 0x9, 0x1,
  0x0, 0x9, 0x1, 0x8, 0x2, 0xB, 0x3, 0xA, 0x4, 0xD, 0x5, 0xC, 0x6, 0xF, 0x7, 0xE,
  0x0, 0xA, 0x7, 0xD, 0xE, 0x4, 0x9, 0x3, 0xF, 0x5, 0x8, 0x2, 0x1, 0xB, 0x6, 0xC,
  0x0, 0xB, 0x5, 0xE, 0xA, 0x1, 0xF, 0x4, 0x7, 0xC, 0x2, 0x9, 0xD, 0x6, 0x8, 0x3,
  0x0, 0xC, 0xB, 0x7, 0x5, 0x9, 0xE, 0x2, 0xA, 0x6, 0x1, 0xD, 0xF, 0x3, 0x4, 0x8,
  0x0, 0xD, 0x9, 0x4, 0x1, 0xC, 0x8, 0x5, 0x2, 0xF, 0xB, 0x6, 0x3, 0xE, 0xA, 0x7,
  0x0, 0xE, 0xF, 0x1, 0xD, 0x3, 0x2, 0xC, 0x9, 0x7, 0x6, 0x8, 0x4, 0xA, 0xB, 0x5,
  0x0, 0xF, 0xD, 0x2, 0x9, 0x6, 0x4, 0xB, 0x1, 0xE, 0xC, 0x3, 0x8, 0x7, 0x5, 0xA];
const tableSub = [0x0, 0x1, 0x9, 0xE, 0xD, 0xB, 0x7, 0x6, 0xF, 0x2, 0xC, 0x5, 0xA, 0x4, 0x3, 0x8];

// Key nibbles are masked to 0..15 where C indexes tables with them: the C has no bounds check (validations off),
// but every key unpacked from nibbles is already in range, so the mask never changes a result.
const keyNibble = (k: PPAut64Key, nibble: number, table: number[], iteration: number): number =>
  tableOffset[((k.key[table[iteration]] << 4) & 0xFF) | nibble];

function roundKey(k: PPAut64Key, state: number[], r: number): number {
  let hi = 0, lo = 0;
  for (let i = 0; i < BLOCK_SIZE - 1; i++) {
    hi ^= keyNibble(k, state[i] >>> 4, tableUn[r], i);
    lo ^= keyNibble(k, state[i] & 0x0F, tableLn[r], i);
  }
  return ((hi << 4) | lo) & 0xFF;
}

const finalByteNibble = (k: PPAut64Key, table: number[]): number => (tableSub[k.key[table[BLOCK_SIZE - 1]] & 0x0F] << 4) & 0xFF;

const decryptFinalByteNibble = (k: PPAut64Key, nibble: number, table: number[], result: number): number =>
  tableOffset[((result ^ nibble) + finalByteNibble(k, table)) & 0xFF];

function decryptCompress(k: PPAut64Key, state: number[], r: number): number {
  const rk = roundKey(k, state, r);
  const hi = decryptFinalByteNibble(k, state[BLOCK_SIZE - 1] >>> 4, tableUn[r], rk >>> 4);
  const lo = decryptFinalByteNibble(k, state[BLOCK_SIZE - 1] & 0x0F, tableLn[r], rk & 0x0F);
  return ((hi << 4) | lo) & 0xFF;
}

const substitute = (k: PPAut64Key, b: number): number => ((k.sbox[b >>> 4] << 4) & 0xFF) | k.sbox[b & 0x0F];

function permuteBytes(k: PPAut64Key, state: number[]): void {
  const result = new Array<number>(8).fill(0);
  for (let i = 0; i < 8; i++) result[k.pbox[i] & 7] = state[i];
  for (let i = 0; i < 8; i++) state[i] = result[i];
}

function permuteBits(k: PPAut64Key, b: number): number {
  let result = 0;
  for (let i = 0; i < 8; i++) if (b & (1 << i)) result |= 1 << (k.pbox[i] & 7);
  return result;
}

/** reverse_box: the inverse of a permutation box (pbox 8, sbox 16). */
function reverseBox(box: number[], len: number): number[] {
  const out = new Array<number>(len).fill(0);
  for (let i = 0; i < len; i++) out[box[i] & (len - 1)] = i;
  return out;
}

/** aut64.c encrypt_final_byte_nibble: the i whose table_offset[offset + i] equals the given nibble (0 if none). */
function encryptFinalByteNibble(k: PPAut64Key, nibble: number, table: number[]): number {
  const offset = finalByteNibble(k, table);
  for (let i = 0; i < 16; i++) if (tableOffset[(offset + i) & 0xFF] === nibble) return i;
  return 0;
}

/** aut64.c encrypt_compress: the new last byte for one encryption round. */
function encryptCompress(k: PPAut64Key, state: number[], r: number): number {
  const rk = roundKey(k, state, r);
  let hi = (rk >>> 4) & 0x0F, lo = rk & 0x0F;
  hi ^= encryptFinalByteNibble(k, state[BLOCK_SIZE - 1] >>> 4, tableUn[r]);
  lo ^= encryptFinalByteNibble(k, state[BLOCK_SIZE - 1] & 0x0F, tableLn[r]);
  return ((hi << 4) | lo) & 0xFF;
}

export const PPAut64 = {
  NUM_ROUNDS, BLOCK_SIZE, PACKED_KEY_SIZE: 16,

  /** aut64_encrypt: one 8-byte block in place, the inverse of decrypt (builds the reversed-box key as the C does). */
  encrypt(k: PPAut64Key, message: number[]): void {
    const rk = new PPAut64Key();
    rk.index = k.index;
    for (let i = 0; i < 8; i++) rk.key[i] = k.key[i];
    const rp = reverseBox(k.pbox, PPAut64.BLOCK_SIZE), rs = reverseBox(k.sbox, 16);
    for (let i = 0; i < 8; i++) rk.pbox[i] = rp[i];
    for (let i = 0; i < 16; i++) rk.sbox[i] = rs[i];
    for (let i = 0; i < NUM_ROUNDS; i++) {
      permuteBytes(rk, message);
      message[BLOCK_SIZE - 1] = encryptCompress(rk, message, i);
      message[BLOCK_SIZE - 1] = substitute(rk, message[BLOCK_SIZE - 1]);
      message[BLOCK_SIZE - 1] = permuteBits(rk, message[BLOCK_SIZE - 1]);
      message[BLOCK_SIZE - 1] = substitute(rk, message[BLOCK_SIZE - 1]);
    }
  },

  /** aut64_decrypt: one 8-byte block in place (message[0..7]). */
  decrypt(k: PPAut64Key, message: number[]): void {
    for (let i = NUM_ROUNDS - 1; i >= 0; i--) {
      message[BLOCK_SIZE - 1] = substitute(k, message[BLOCK_SIZE - 1]);
      message[BLOCK_SIZE - 1] = permuteBits(k, message[BLOCK_SIZE - 1]);
      message[BLOCK_SIZE - 1] = substitute(k, message[BLOCK_SIZE - 1]);
      message[BLOCK_SIZE - 1] = decryptCompress(k, message, i);
      permuteBytes(k, message);
    }
  },

  /** aut64_unpack: a 16-byte packed key (index, 8 key nibbles, 8 x 3-bit pbox, 16 sbox nibbles). */
  unpack(src: number[]): PPAut64Key {
    const d = new PPAut64Key();
    d.index = src[0];
    for (let i = 0; i < 4; i++) { d.key[i * 2] = src[i + 1] >>> 4; d.key[i * 2 + 1] = src[i + 1] & 0xF; }
    let pbox = (src[5] << 16) | (src[6] << 8) | src[7];
    for (let i = 7; i >= 0; i--) { d.pbox[i] = pbox & 0x7; pbox >>>= 3; }
    for (let i = 0; i < 8; i++) { d.sbox[i * 2] = src[i + 8] >>> 4; d.sbox[i * 2 + 1] = src[i + 8] & 0xF; }
    return d;
  },
};
