/**
 * Motorola P25 talker alias: the name a radio sends for itself, carried under Motorola's manufacturer ID (0x90).
 *
 * Phase 1 sends it in voice link control words: a header (opcode 0x15) naming the talkgroup, how many data blocks
 * follow and a 4-bit sequence number, then data blocks (opcode 0x17) of 44 bits each. Phase 2 sends it as MAC
 * messages: a header (0x91, 17 octets) that already carries the first 64 bits, then data blocks (0x95, 17 octets)
 * of 100 bits each. Put together, the bits are
 *
 *    WACN (20) · system (12) · unit (24) · encoded text (16 per character) · CRC-16 (16) · zero padding
 *
 * The CRC is CRC-16/GSM (polynomial 0x1021, start 0, result inverted) over the octets before it. The text is
 * obscured octet by octet with a running 16-bit state, a fixed substitution table and a multiply by an odd number;
 * undone it is UTF-16 big endian. The layout and the table were published by the SDRTrunk, DSD-FME and OP25 projects
 * (they agree on every value); the code here is our own. No DOM.
 */

/** The substitution table, indexed by the encoded octet (a permutation of 0 to 255). */
const SBOX = Uint8Array.from(('d2f6d42b6349945ea75c7069f708b17d38cfccd8518fd5936af3ef7efb64f435' +
  '2707311487987634ca92331b4f8c094032367712d3c301ab728195c9c0e96552' +
  '24301cdb88e8979d58260439ac2a9eaa25d7ceeb96f50e8ddca92fdd1fea91b7' +
  'd6898bd1b099137ae79ab586ff4685b273dabfd071cb4d801567161a208e453e' +
  'f22e6690748a6f78bb53031168cd4417285f1e8475796e9b2cbe622df17cb883' +
  'd94e6d02613da806b9f89c373a23c150ed9faf3bbd82baa0dfc24722f0eea1fe' +
  'a2105b4857a305607b0df96cb3564cbc29a40fecb6a5a63c7f6bb421adaec4c8' +
  'c55ddee01d194bc60c3f5ac7e15955544a4342e2e3fa00e4e518410b0ae6fcfd').match(/../g)!.map(x => parseInt(x, 16)));
const SBOX_INV = (() => { const v = new Uint8Array(256); SBOX.forEach((s, i) => { v[s] = i; }); return v; })();
export const MOTO_ALIAS_SBOX: Readonly<Uint8Array> = SBOX;

/** The inverse of an odd number modulo 256 (Newton's iteration doubles the correct low bits each round). */
const inv256 = (a: number) => { let x = a; for (let i = 0; i < 3; i++) x = (x * (2 - a * x)) & 255; return x & 255; };

/** CRC-16/GSM: polynomial 0x1021, start 0, no reflection, result inverted. */
export function crc16Gsm(b: ArrayLike<number>, n = b.length): number {
  let r = 0;
  for (let i = 0; i < n; i++) { r ^= (b[i] & 255) << 8; for (let k = 0; k < 8; k++) r = r & 0x8000 ? ((r << 1) ^ 0x1021) & 0xffff : (r << 1) & 0xffff; }
  return r ^ 0xffff;
}

/**
 * The octets of the alias text from their encoded form. The state starts at the number of octets and grows by every
 * encoded octet plus one; each octet is (table(e) minus the state's high octet) times the inverse of its low octet
 * made odd.
 */
export function motoAliasUnscramble(enc: ArrayLike<number>): Uint8Array {
  const out = new Uint8Array(enc.length);
  let acc = enc.length & 0xffff;
  for (let i = 0; i < enc.length; i++) {
    const k = (acc * 293 + 0x72e9) & 0xffff;
    out[i] = ((SBOX[enc[i] & 255] - (k >> 8)) * inv256((k & 255) | 1)) & 255;
    acc = (acc + (enc[i] & 255) + 1) & 0xffff;
  }
  return out;
}
/** The reverse (for the tests: what a radio would send). */
export function motoAliasScramble(plain: ArrayLike<number>): Uint8Array {
  const out = new Uint8Array(plain.length);
  let acc = plain.length & 0xffff;
  for (let i = 0; i < plain.length; i++) {
    const k = (acc * 293 + 0x72e9) & 0xffff;
    out[i] = SBOX_INV[((plain[i] & 255) * ((k & 255) | 1) + (k >> 8)) & 255];
    acc = (acc + out[i] + 1) & 0xffff;
  }
  return out;
}

export interface MotoAlias { text: string; wacn: number; sysId: number; unit: number; tg: number; seq: number }

/**
 * The alias out of the whole bit string (SUID, text, CRC, padding). The end is the last 16-bit chunk that is not
 * zero; when that fails the check, the CRC itself may be 0x0000 and the next chunk is tried. Null when no length checks.
 */
export function motoAliasFromBits(bits: ArrayLike<number>, tg = 0, seq = 0): MotoAlias | null {
  const oct = (from: number, n: number) => { const o = new Uint8Array(n); for (let i = 0; i < n; i++) { let v = 0; for (let k = 0; k < 8; k++) v = v * 2 + (bits[from + 8 * i + k] ?? 0); o[i] = v; } return o; };
  const chunks = Math.floor((bits.length - 56) / 16);
  if (chunks < 2) return null;
  const all = oct(0, 7 + 2 * chunks);
  let last = 0; for (let c = 0; c < chunks; c++) if (all[7 + 2 * c] || all[8 + 2 * c]) last = c + 1;
  for (const n of [last, last + 1]) {
    if (n < 2 || n > chunks) continue;                     // at least one character and the CRC
    const len = 7 + 2 * (n - 1);
    if (crc16Gsm(all, len) !== ((all[len] << 8) | all[len + 1])) continue;
    const plain = motoAliasUnscramble(all.subarray(7, len));
    let text = ''; for (let i = 0; i + 1 < plain.length; i += 2) text += String.fromCharCode((plain[i] << 8) | plain[i + 1]);
    text = text.replace(/[\u0000-\u001f\u007f-\u009f￾￿]/g, '').trim();
    if (!text) return null;
    return { text, wacn: (all[0] << 12) | (all[1] << 4) | (all[2] >> 4), sysId: ((all[2] & 15) << 8) | all[3], unit: (all[4] << 16) | (all[5] << 8) | all[6], tg, seq };
  }
  return null;
}

const bitsOf = (b: ArrayLike<number>, from: number, to: number) => { const o: number[] = []; for (let i = from; i < to; i++) o.push((b[i >> 3] >> (7 - (i & 7))) & 1); return o; };

/** One received piece of an alias. */
export type MotoAliasPart = { kind: 'header'; tg: number; blocks: number; seq: number; bits: number[] } | { kind: 'block'; n: number; seq: number; bits: number[] };

/** A Phase 1 link control word (9 octets, already checked): a Motorola alias header or data block, else null. */
export function motoAliasLcw(lc: ArrayLike<number>): MotoAliasPart | null {
  if (lc.length < 9 || lc[1] !== 0x90) return null;
  const lco = lc[0] & 0x3f;
  if (lco === 0x15) return { kind: 'header', tg: (lc[2] << 8) | lc[3], blocks: lc[4], seq: lc[7] >> 4, bits: [] };
  if (lco === 0x17) return { kind: 'block', n: lc[2], seq: lc[3] >> 4, bits: bitsOf(lc, 28, 72) };
  return null;
}
/** A Phase 2 MAC message (opcode octet, MFID, length, ...): a Motorola alias header or data block, else null. */
export function motoAliasMac(m: ArrayLike<number>): MotoAliasPart | null {
  if (m.length < 17 || m[1] !== 0x90) return null;
  if (m[0] === 0x91) return { kind: 'header', tg: (m[3] << 8) | m[4], blocks: m[5], seq: m[8] >> 4, bits: bitsOf(m, 72, 136) };
  if (m[0] === 0x95) return { kind: 'block', n: m[3], seq: m[4] >> 4, bits: bitsOf(m, 36, 136) };
  return null;
}

/**
 * Puts one alias together from its header and data blocks, in any order. A piece with another sequence number starts
 * over. The alias comes out once the header and every block it counts are in and the CRC checks.
 */
export class MotoAliasAssembler {
  private seq = -1; private head: Extract<MotoAliasPart, { kind: 'header' }> | null = null; private blocks = new Map<number, number[]>();
  push(p: MotoAliasPart | null): MotoAlias | null {
    if (!p) return null;
    if (p.seq !== this.seq) { this.seq = p.seq; this.head = null; this.blocks.clear(); }
    if (p.kind === 'header') this.head = p; else if (p.n >= 1 && p.n <= 32) this.blocks.set(p.n, p.bits);
    const h = this.head;
    if (!h || h.blocks < 1) return null;
    const bits = [...h.bits];
    for (let n = 1; n <= h.blocks; n++) { const b = this.blocks.get(n); if (!b) return null; bits.push(...b); }
    const out = motoAliasFromBits(bits, h.tg, h.seq);
    this.reset();
    return out;
  }
  reset(): void { this.seq = -1; this.head = null; this.blocks.clear(); }
}

// ------------------------------------------------------------------------------------------------ for the tests
/** The whole payload for a name: SUID, scrambled UTF-16 text, CRC. */
export function motoAliasPayload(text: string, wacn: number, sysId: number, unit: number): Uint8Array {
  const plain: number[] = []; for (const ch of text) { const c = ch.charCodeAt(0); plain.push(c >> 8, c & 255); }
  const enc = motoAliasScramble(plain);
  const o = [wacn >> 12 & 255, wacn >> 4 & 255, ((wacn & 15) << 4) | (sysId >> 8 & 15), sysId & 255, unit >> 16 & 255, unit >> 8 & 255, unit & 255, ...enc];
  const c = crc16Gsm(o); o.push(c >> 8, c & 255);
  return Uint8Array.from(o);
}
const putBits = (dst: Uint8Array, at: number, bits: ArrayLike<number>) => { for (let i = 0; i < bits.length; i++) if (bits[i]) dst[(at + i) >> 3] |= 0x80 >> ((at + i) & 7); };
/** The Phase 1 link control words (header first) that carry [payload]. */
export function motoAliasLcws(payload: Uint8Array, tg: number, seq: number): Uint8Array[] {
  const bits = bitsOf(payload, 0, payload.length * 8), n = Math.ceil(bits.length / 44), out: Uint8Array[] = [];
  out.push(Uint8Array.from([0x15, 0x90, tg >> 8, tg & 255, n, 1, 0, (seq & 15) << 4, 0]));
  for (let k = 1; k <= n; k++) { const w = Uint8Array.from([0x17, 0x90, k, (seq & 15) << 4, 0, 0, 0, 0, 0]); putBits(w, 28, bits.slice((k - 1) * 44, k * 44)); out.push(w); }
  return out;
}
/** The Phase 2 MAC messages (header first) that carry [payload]. */
export function motoAliasMacs(payload: Uint8Array, tg: number, seq: number): Uint8Array[] {
  const bits = bitsOf(payload, 0, payload.length * 8), n = Math.max(1, Math.ceil((bits.length - 64) / 100)), out: Uint8Array[] = [];
  const h = new Uint8Array(17); h.set([0x91, 0x90, 17, tg >> 8, tg & 255, n, 1, 0, (seq & 15) << 4]); putBits(h, 72, bits.slice(0, 64)); out.push(h);
  for (let k = 1; k <= n; k++) { const w = new Uint8Array(17); w.set([0x95, 0x90, 17, k, (seq & 15) << 4]); putBits(w, 36, bits.slice(64 + (k - 1) * 100, 64 + k * 100)); out.push(w); }
  return out;
}
