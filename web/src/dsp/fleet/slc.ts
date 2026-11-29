/**
 * DMR Short Link Control: what a base station puts in the CACH of every burst between the access type bits (ETSI TS
 * 102 361-1 7.1.4 and 9.3.6, TS 102 361-2 7.1.3). No DOM.
 *
 * Each CACH carries 7 TACT bits (access type, slot, LCSS, Hamming(7,4)) and 17 payload bits. Four payloads, first
 * (LCSS 1), two continuations (3) and last (2), make 68 bits; bit i of the block is bit (4 i) mod 67 of what was sent
 * (bit 67 stays). The block is three rows of Hamming(17,12,3) and a column parity row; the rows' 36 data bits are a
 * 28-bit Short LC and its CRC-8 (x^8 + x^2 + x + 1).
 *
 * Opcodes read (the ETSI ones and the vendor ones as DSD-FME's dmr_flco.c reads them; none of the vendor ones is
 * documented by its maker):
 *  - 1 activity update (what each slot carries, and the hash of its address); 2 and 3 system parameters on a control
 *    and on a payload channel (the 14-bit system identity code: model, network, site);
 *  - 9 and A: Motorola Connect Plus, a traffic and a control channel, its network and site;
 *  - E: Motorola Capacity Max activity update (the target being served);
 *  - F: Motorola Capacity Plus, its site (Linked Capacity Plus numbers its sites) and the rest channel;
 *  - 8: Hytera XPT, the free repeater, and the priority repeater with its talkgroup hash.
 */
import { tactEncode } from './codes.js';

/** The TACT bits' places in the 24-bit CACH; the payload bits are the 17 others, in order. */
const TACT_POS = [0, 4, 8, 12, 14, 18, 22];
const PAYLOAD_POS = Array.from({ length: 24 }, (_, i) => i).filter(i => !TACT_POS.includes(i));

/** Hamming(17,12,3) parity of a row's 12 data bits, as the five bits 12..16 (TS 102 361-1 B.3.2). */
function h17(d: ArrayLike<number>): number[] {
  return [d[0] ^ d[1] ^ d[2] ^ d[3] ^ d[6] ^ d[7] ^ d[9], d[0] ^ d[1] ^ d[2] ^ d[3] ^ d[4] ^ d[7] ^ d[8] ^ d[10], d[1] ^ d[2] ^ d[3] ^ d[4] ^ d[5] ^ d[8] ^ d[9] ^ d[11],
    d[0] ^ d[1] ^ d[4] ^ d[5] ^ d[7] ^ d[10], d[0] ^ d[1] ^ d[2] ^ d[5] ^ d[6] ^ d[8] ^ d[11]];
}
const syn = (r: ArrayLike<number>) => { const p = h17(r); let s = 0; for (let i = 0; i < 5; i++) if (p[i] !== (r[12 + i] & 1)) s |= 1 << i; return s; };
/** The syndrome of a one-bit error at each of the 17 places. */
const SYN_AT = (() => { const t = new Map<number, number>(); for (let i = 0; i < 17; i++) { const r = new Uint8Array(17); r[i] = 1; t.set(syn(r), i); } return t; })();
/** A row checked and a single error corrected in place; false when it cannot be. */
function fixRow(r: Uint8Array): boolean { const s = syn(r); if (!s) return true; const at = SYN_AT.get(s); if (at === undefined) return false; r[at] ^= 1; return true; }

export function crc8(bits: ArrayLike<number>, n: number): number {
  let c = 0;
  for (let i = 0; i < n; i++) { const fb = (bits[i] & 1) ^ ((c >> 7) & 1); c = (c << 1) & 0xff; if (fb) c ^= 0x07; }
  return c;
}

export interface Slc {
  op: number; name: string; bits: Uint8Array; text: string;
  /** System parameters: model, network and site (site counted from 1), registration, the common slot counter. */
  model?: string; net?: number; site?: number; sysCode?: number;
  /** The vendor systems: 'CONNECT PLUS', 'CAPACITY MAX', 'CAPACITY PLUS', 'XPT', and what they carry. */
  vendor?: string; rest?: number; free?: number; target?: number; control?: boolean;
  /** Activity update: per slot, what it carries ('' idle) and the 8-bit hash of its address. */
  act?: { what: string; hash: number }[];
}
const MODELS = ['TINY', 'SMALL', 'LARGE', 'HUGE'], NET_BITS = [9, 7, 4, 2];
const ACT: Record<number, string> = { 0: '', 2: 'group CSBK', 3: 'individual CSBK', 8: 'group voice', 9: 'individual voice', 10: 'individual data', 11: 'group data', 12: 'group emergency', 13: 'individual emergency' };

/** A Short LC's 28 bits to what they say. */
export function parseSlc(bits: Uint8Array): Slc {
  const f = (from: number, n: number) => { let v = 0; for (let i = 0; i < n; i++) v = v * 2 + (bits[from + i] & 1); return v; };
  const op = f(0, 4), s: Slc = { op, name: `SHORT LC ${op.toString(16).toUpperCase()}`, bits, text: '' };
  if (op === 0) { s.name = 'NULL'; return s; }
  if (op === 1) {
    s.name = 'ACTIVITY UPDATE';
    s.act = [{ what: ACT[f(4, 4)] ?? `type ${f(4, 4)}`, hash: f(12, 8) }, { what: ACT[f(8, 4)] ?? `type ${f(8, 4)}`, hash: f(20, 8) }];
    s.text = s.act.map((a, i) => `TS${i + 1} ${a.what || 'idle'}${a.what ? ` (hash ${a.hash})` : ''}`).join(' · ');
    return s;
  }
  if (op === 2 || op === 3) {
    const m = f(4, 2), nb = NET_BITS[m], sb = 12 - nb;
    s.name = op === 2 ? 'SYSTEM PARAMETERS (CONTROL)' : 'SYSTEM PARAMETERS (PAYLOAD)';
    s.model = MODELS[m]; s.net = f(6, nb); s.site = f(6 + nb, sb) + 1; s.sysCode = f(4, 14);
    s.text = `${s.model} network ${s.net} site ${s.site}${op === 2 ? ` · registration ${f(18, 1) ? 'required' : 'not required'} · slot counter ${f(19, 9)}` : ''}`;
    return s;
  }
  if (op === 9 || op === 10) {
    s.vendor = 'CONNECT PLUS'; s.control = op === 10; s.net = f(8, 8); s.site = f(16, 8);
    s.name = op === 10 ? 'CONNECT PLUS CONTROL CHANNEL' : 'CONNECT PLUS TRAFFIC CHANNEL'; s.text = `network ${s.net} site ${s.site}`;
    return s;
  }
  if (op === 14) { s.vendor = 'CAPACITY MAX'; s.target = f(4, 24); s.name = 'CAPACITY MAX ACTIVITY'; s.text = `target ${s.target}`; return s; }
  if (op === 15) { s.vendor = 'CAPACITY PLUS'; s.rest = f(16, 4); s.site = f(22, 3); s.name = 'CAPACITY PLUS SITE'; s.text = `site ${s.site} · rest channel ${s.rest}`; return s; }
  if (op === 8) { s.vendor = 'XPT'; s.free = f(12, 4); s.rest = f(16, 4); s.name = 'XPT FREE REPEATER'; s.text = `free repeater ${s.free}${s.rest ? ` · priority repeater ${s.rest} (hash ${f(20, 8)})` : ''}`; return s; }
  return s;
}

/** A Short LC as sent, for the tests' transmitter: the four 17-bit CACH payloads (LCSS 1, 3, 3, 2). */
export function encodeSlc(data28: ArrayLike<number>): Uint8Array[] {
  const d = new Uint8Array(36); for (let i = 0; i < 28; i++) d[i] = data28[i] & 1;
  const c = crc8(d, 28); for (let i = 0; i < 8; i++) d[28 + i] = (c >> (7 - i)) & 1;
  const blk = new Uint8Array(68);
  for (let r = 0; r < 3; r++) { const row = d.subarray(r * 12, r * 12 + 12), p = h17(row); for (let i = 0; i < 12; i++) blk[r * 17 + i] = row[i]; for (let i = 0; i < 5; i++) blk[r * 17 + 12 + i] = p[i]; }
  for (let i = 0; i < 17; i++) blk[51 + i] = blk[i] ^ blk[17 + i] ^ blk[34 + i];
  const raw = new Uint8Array(68); for (let i = 0; i < 67; i++) raw[(i * 4) % 67] = blk[i]; raw[67] = blk[67];
  return [0, 1, 2, 3].map(j => raw.slice(j * 17, j * 17 + 17));
}
/** A whole 24-bit CACH from its TACT fields and a 17-bit payload. */
export function cachOf(at: number, slot: number, lcss: number, payload: ArrayLike<number>): Uint8Array {
  const c = new Uint8Array(24), t = tactEncode(at, slot, lcss);
  TACT_POS.forEach((p, i) => { c[p] = t[i]; });
  PAYLOAD_POS.forEach((p, i) => { c[p] = payload[i] & 1; });
  return c;
}

/** Short LCs put together from a base station's CACHs, one burst at a time. */
export class SlcAssembler {
  onSlc: (s: Slc) => void = () => undefined;
  /** Short LCs through their checks. */
  good = 0;
  private parts: Uint8Array[] = [];
  push(cach: ArrayLike<number>): void {
    const t = TACT_POS.map(p => cach[p] & 1), lcss = (t[2] << 1) | t[3];
    const e = tactEncode(t[0], t[1], lcss);
    if (e.some((v, i) => v !== t[i])) { this.parts = []; return; }
    const pay = Uint8Array.from(PAYLOAD_POS.map(p => cach[p] & 1));
    if (lcss === 0) return;
    if (lcss === 1) { this.parts = [pay]; return; }
    if (!this.parts.length) return;
    this.parts.push(pay);
    if (lcss === 3) { if (this.parts.length > 3) this.parts = []; return; }
    const got = this.parts; this.parts = [];
    if (got.length !== 4) return;
    const raw = new Uint8Array(68); got.forEach((p, j) => raw.set(p, j * 17));
    const blk = new Uint8Array(68); for (let i = 0; i < 67; i++) blk[i] = raw[(i * 4) % 67]; blk[67] = raw[67];
    const rows = [0, 1, 2].map(r => blk.slice(r * 17, r * 17 + 17));
    if (!rows.every(fixRow)) return;
    const d = new Uint8Array(36); rows.forEach((r, k) => d.set(r.subarray(0, 12), k * 12));
    let c = 0; for (let i = 0; i < 8; i++) c = c * 2 + d[28 + i];
    if (crc8(d, 28) !== c) return;
    const s = parseSlc(d.slice(0, 28));
    if (s.op === 0) return;
    this.good++; this.onSlc(s);
  }
}
