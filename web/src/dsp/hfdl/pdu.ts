/**
 * HFDL frames above the physical layer: what a burst's octets carry, read and (for tests and tools) built.
 *
 * - An SPDU (first octet's low bit 0) is a ground station's squitter: 66 octets with its ID, the TDMA frame, the
 *   system table version and, for itself and two other stations, which of their frequencies are in use (a 20-bit mask
 *   over the system table's order). Its frame check covers the first 64 octets.
 * - An MPDU (low bit 1) is data: a header (downlink: the aircraft's ID and the ground station's; uplink: the station and
 *   each aircraft it addresses) with its own frame check, then LPDUs, each with its own check. An LPDU is a logon
 *   (carrying the aircraft's ICAO address), or unnumbered data holding an HFNPDU: ACARS (FF FF, SOH, the ACARS
 *   block), performance data or frequency data (both with the flight and the aircraft's position), or others.
 * Frame checks are the X.25 CRC (phy.ts); nothing that fails one is believed.
 */
import { fcsOk, hfdlFcs } from './phy.js';

export interface HfdlSquitter {
  kind: 'spdu'; gs: number; utcSync: boolean; version: number; change: number; frame: number; slotOffset: number; tableVersion: number;
  /** The sender first, then the two other stations it reports on. */
  stations: { id: number; utcSync: boolean; mask: number }[];
}
export interface HfdlPos { lat: number; lon: number }
export interface HfdlNet {
  type: number; name: string;
  flight?: string; pos?: HfdlPos; utcS?: number;
  /** Performance data: the station and frequency (index in its table) the aircraft is logged on to. */
  gs?: number; freqIdx?: number;
  /** Frequency data: per station, the frequencies (masks) the aircraft hears. */
  prop?: { gs: number; heard: number; tuned: number }[];
  /** ACARS: the octets after SOH (mode, registration, ... ETX). */
  acars?: number[];
}
export interface HfdlLpdu { ac: number; type: number; name: string; icao?: string; acId?: number; reason?: number; net?: HfdlNet; ok: boolean }
export interface HfdlMpdu { kind: 'mpdu'; down: boolean; gs: number; ac: number[]; lpdus: HfdlLpdu[]; badLpdus: number }
export type HfdlPdu = HfdlSquitter | HfdlMpdu;

const LPDU_NAMES: Record<number, string> = {
  0x0D: 'unnumbered data', 0x1D: "unnumbered ack'ed data", 0x2F: 'logon denied', 0x3F: 'logoff request', 0x4F: 'logon resume',
  0x5F: 'logon resume confirm', 0x8F: 'logon request', 0x9F: 'logon confirm', 0xBF: 'logon request (DLS)',
};
const NET_NAMES: Record<number, string> = { 0xD0: 'system table', 0xD1: 'performance data', 0xD2: 'system table request', 0xD5: 'frequency data', 0xDE: 'delayed echo', 0xFF: 'ACARS' };
export const lpduName = (t: number) => LPDU_NAMES[t] ?? `LPDU ${t.toString(16).toUpperCase().padStart(2, '0')}`;

const rev8 = (b: number) => { let r = 0; for (let i = 0; i < 8; i++) r |= ((b >> i) & 1) << (7 - i); return r; };
/** An ICAO address as an LPDU carries it (three octets, each bit reversed). */
const icaoOf = (b: ArrayLike<number>, at: number) => ((rev8(b[at]) << 16) | (rev8(b[at + 1]) << 8) | rev8(b[at + 2])).toString(16).toUpperCase().padStart(6, '0');
/** A 20-bit signed coordinate in units of 180 / 0x7FFFF degrees. */
const coord = (v: number) => ((v & 0x80000 ? v - 0x100000 : v) * 180) / 0x7FFFF;
const ascii = (b: ArrayLike<number>, at: number, n: number) => { let s = ''; for (let i = 0; i < n; i++) { const c = b[at + i] & 0x7F; s += c >= 0x20 && c < 0x7F ? String.fromCharCode(c) : ' '; } return s.trim(); };

function parseNet(b: number[]): HfdlNet | undefined {
  if (b.length < 2 || b[0] !== 0xFF) return undefined;
  const type = b[1], out: HfdlNet = { type, name: NET_NAMES[type] ?? `HFNPDU ${type.toString(16).toUpperCase()}` };
  if ((type === 0xD1 && b.length >= 47) || (type === 0xD5 && b.length >= 15)) {
    out.flight = ascii(b, 2, 6);
    const lat = coord(b[8] | (b[9] << 8) | ((b[10] & 0xF) << 16)), lon = coord((b[10] >> 4) | (b[11] << 4) | (b[12] << 12));
    if (Math.abs(lat) <= 90 && Math.abs(lon) <= 180 && !(lat === 0 && lon === 0)) out.pos = { lat, lon };
    out.utcS = 2 * (b[13] | (b[14] << 8));
    if (type === 0xD1) { out.gs = b[17] & 0x7F; out.freqIdx = b[18]; }
    else {
      out.prop = [];
      for (let p = 15; p + 6 <= b.length && out.prop.length < 6; p += 6)
        out.prop.push({ gs: b[p] & 0x7F, heard: b[p + 1] | (b[p + 2] << 8) | ((b[p + 3] & 0xF) << 16), tuned: (b[p + 3] >> 4) | (b[p + 4] << 4) | (b[p + 5] << 12) });
    }
  }
  if (type === 0xFF && b.length > 3 && b[2] === 0x01) out.acars = b.slice(3);
  return out;
}

function parseLpdu(b: number[], ac: number): HfdlLpdu {
  const type = b[0], name = lpduName(type);
  if (b.length < 3 || !fcsOk(b, 0, b.length - 2)) return { ac, type, name, ok: false };
  const body = b.slice(0, b.length - 2), out: HfdlLpdu = { ac, type, name, ok: true };
  if ((type === 0x8F || type === 0xBF || type === 0x4F) && body.length >= 4) out.icao = icaoOf(body, 1);
  else if ((type === 0x9F || type === 0x5F) && body.length >= 5) { out.icao = icaoOf(body, 1); out.acId = body[4]; }
  else if ((type === 0x2F || type === 0x3F) && body.length >= 5) { out.icao = icaoOf(body, 1); out.reason = body[4]; }
  else if (type === 0x0D || type === 0x1D) out.net = parseNet(body.slice(1));
  return out;
}

/** One burst's octets as the frame it holds; null when its header fails its check. */
export function parseHfdlPdu(b: ArrayLike<number>): HfdlPdu | null {
  if (!b.length) return null;
  if (!(b[0] & 1)) {
    if (b.length < 66 || !fcsOk(b, 0, 64)) return null;
    return {
      kind: 'spdu', gs: b[1] & 0x7F, utcSync: !!(b[1] & 0x80), version: (b[0] >> 2) & 3, change: b[0] >> 6,
      frame: b[2] | ((b[3] & 0xF) << 8), slotOffset: b[3] >> 4, tableVersion: b[53] | ((b[54] & 0xF) << 8),
      stations: [
        { id: b[1] & 0x7F, utcSync: !!(b[1] & 0x80), mask: (b[54] >> 4) | (b[55] << 4) | (b[56] << 12) },
        { id: b[57] & 0x7F, utcSync: !!(b[57] & 0x80), mask: b[58] | (b[59] << 8) | ((b[60] & 0xF) << 16) },
        { id: (b[60] >> 4) | ((b[61] & 7) << 4), utcSync: !!(b[61] & 8), mask: (b[61] >> 4) | (b[62] << 4) | (b[63] << 12) },
      ].filter(s => s.id !== 0),
    };
  }
  const down = !!(b[0] & 2);
  // the header: per aircraft (one on a downlink), its LPDUs' lengths
  const dsts: { ac: number; lens: number[] }[] = [];
  let hdr: number, gs: number;
  if (down) {
    const n = (b[0] >> 2) & 0xF; hdr = 6 + n;
    if (b.length < hdr + 2) return null;
    gs = b[1] & 0x7F;
    dsts.push({ ac: b[2], lens: Array.from({ length: n }, (_, i) => b[6 + i] + 1) });
  } else {
    const nAc = ((b[0] >> 4) & 7) + 1; hdr = 2; gs = b[1] & 0x7F;
    for (let i = 0; i < nAc; i++) {
      if (b.length < hdr + 2) return null;
      const ac = b[hdr], n = b[hdr + 1] >> 4;
      if (b.length < hdr + 2 + n) return null;
      dsts.push({ ac, lens: Array.from({ length: n }, (_, k) => b[hdr + 2 + k] + 1) });
      hdr += 2 + n;
    }
    if (b.length < hdr + 2) return null;
  }
  if (!fcsOk(b, 0, hdr)) return null;
  const lpdus: HfdlLpdu[] = [];
  let p = hdr + 2, bad = 0;
  for (const d of dsts) for (const len of d.lens) {
    if (p + len > b.length) { bad++; break; }
    const l = parseLpdu(Array.from({ length: len }, (_, i) => b[p + i]), d.ac);
    if (l.ok) lpdus.push(l); else bad++;
    p += len;
  }
  return { kind: 'mpdu', down, gs, ac: dsts.map(d => d.ac), lpdus, badLpdus: bad };
}

const DEL = 0x7F, STX = 0x02, ETX = 0x03, ETB = 0x17;
/**
 * An ACARS block (mode, registration, ack, label, block ID, then STX and the text) as the ACARS app's message line,
 * with HFDL and the frequency in front: the same line the VDL2 receiver gives, so the same cards read it.
 */
export function hfdlAcarsLine(mhz: string, down: boolean, raw: number[]): string | null {
  const B = raw.map(x => x & 0x7F), n = B.length;
  if (n < 12) return null;
  const ch = (i: number) => String.fromCharCode(B[i]);
  const mode = ch(0);
  let reg = ''; for (let i = 1; i <= 7; i++) reg += ch(i); reg = reg.replace(/^[. ]+|[. ]+$/g, '');
  const ack = B[8] === 0x15 ? 'NAK' : ch(8);
  const label = ch(9) + (B[10] === DEL ? 'd' : ch(10));
  const blk = ch(11);
  let p = 12, msn = '', flight = '';
  if (B[p] === STX) {
    p++;
    if (down && n - p >= 11) { for (let i = 0; i < 4; i++) msn += ch(p + i); for (let i = 4; i < 10; i++) flight += ch(p + i); flight = flight.trim(); p += 10; }
  }
  let text = '';
  while (p < n) { const c = B[p++]; if (c === ETX || c === ETB) break; text += (c >= 0x20 && c <= 0x7e) ? String.fromCharCode(c) : (c === 0x0a || c === 0x0d) ? ' ' : '·'; }
  const head = `HFDL ${mhz} ${down ? '↓' : '↑'} ${reg}  ${label}  blk ${blk}  ack ${ack}${msn ? `  #${msn} ${flight}` : ''}${mode !== '2' ? `  mode ${mode}` : ''}`;
  const body = text.trim();
  return body ? `${head}\n${body}` : head;
}

// ---- building frames (tests and tools) ----
const withFcs = (b: number[]) => { const c = hfdlFcs(b, 0, b.length); return [...b, c & 0xFF, c >> 8]; };

/** A squitter from [gs] for itself and up to two more stations (masks over each one's table order). */
export function buildSquitter(gs: number, frame: number, tableVersion: number, stations: { id: number; mask: number; utcSync?: boolean }[]): Uint8Array {
  const b = new Array<number>(64).fill(0);
  const [s0, s1, s2] = [stations[0], stations[1] ?? { id: 0, mask: 0 }, stations[2] ?? { id: 0, mask: 0 }];
  b[0] = 0 | (1 << 2); b[1] = (gs & 0x7F) | (s0.utcSync === false ? 0 : 0x80);
  b[2] = frame & 0xFF; b[3] = (frame >> 8) & 0xF;
  b[53] = tableVersion & 0xFF; b[54] = ((tableVersion >> 8) & 0xF) | ((s0.mask & 0xF) << 4); b[55] = (s0.mask >> 4) & 0xFF; b[56] = (s0.mask >> 12) & 0xFF;
  b[57] = (s1.id & 0x7F) | (s1.utcSync === false || !s1.id ? 0 : 0x80); b[58] = s1.mask & 0xFF; b[59] = (s1.mask >> 8) & 0xFF;
  b[60] = ((s1.mask >> 16) & 0xF) | ((s2.id & 0xF) << 4); b[61] = ((s2.id >> 4) & 7) | (s2.utcSync === false || !s2.id ? 0 : 8) | ((s2.mask & 0xF) << 4);
  b[62] = (s2.mask >> 4) & 0xFF; b[63] = (s2.mask >> 12) & 0xFF;
  return Uint8Array.from(withFcs(b));
}
/** An LPDU: its type, body and frame check. */
export const buildLpdu = (type: number, body: number[]) => withFcs([type, ...body]);
/** A downlink MPDU from aircraft [ac] to station [gs]. */
export function buildDownlink(gs: number, ac: number, lpdus: number[][]): Uint8Array {
  const h = withFcs([1 | 2 | (lpdus.length << 2), gs & 0x7F, ac, 0, 0, 0, ...lpdus.map(l => l.length - 1)]);
  return Uint8Array.from([...h, ...lpdus.flat()]);
}
/** An uplink MPDU from station [gs] to each aircraft with its LPDUs. */
export function buildUplink(gs: number, dsts: { ac: number; lpdus: number[][] }[]): Uint8Array {
  const h = [((dsts.length - 1) << 4) | 1, gs & 0x7F];
  for (const d of dsts) h.push(d.ac, d.lpdus.length << 4, ...d.lpdus.map(l => l.length - 1));
  return Uint8Array.from([...withFcs(h), ...dsts.flatMap(d => d.lpdus.flat())]);
}
/** Seven-bit text with the odd parity bit ACARS sends. */
const odd = (c: number) => { let p = c, x = 1; while (p) { x ^= p & 1; p >>= 1; } return c | (x << 7); };
/** ACARS in unnumbered data: FF FF, SOH, mode, registration, ack, label, block, STX (MSN and flight down), text, ETX. */
export function buildAcarsNet(a: { mode?: string; reg: string; ack?: string; label: string; blk: string; down: boolean; msn?: string; flight?: string; text: string }): number[] {
  const s = (a.mode ?? '2') + a.reg.padStart(7, '.') + (a.ack ?? String.fromCharCode(0x15)) + a.label + a.blk;
  const t = (a.down ? (a.msn ?? 'M01A') + (a.flight ?? '').padEnd(6, ' ') : '') + a.text;
  const body = [...s].map(c => c.charCodeAt(0)).concat([STX], [...t].map(c => c.charCodeAt(0)), [ETX]).map(odd);
  // a block check (CRC-16, reflected 0x1021 from 0, as VHF ACARS sends it) and DEL; the receiver does not read them
  let c = 0; for (const x of body) { c ^= x; for (let k = 0; k < 8; k++) c = c & 1 ? (c >>> 1) ^ 0x8408 : c >>> 1; }
  return [0xFF, 0xFF, 0x01, ...body, c & 0xFF, c >> 8, DEL];
}
/** Performance data: the flight, the position and the station and frequency logged on to. */
export function buildPerfData(flight: string, lat: number, lon: number, utcS: number, gs: number, freqIdx: number): number[] {
  const b = new Array<number>(47).fill(0);
  b[0] = 0xFF; b[1] = 0xD1;
  for (let i = 0; i < 6; i++) b[2 + i] = (flight.padEnd(6, ' ').charCodeAt(i)) & 0x7F;
  const la = Math.round(lat * 0x7FFFF / 180) & 0xFFFFF, lo = Math.round(lon * 0x7FFFF / 180) & 0xFFFFF;
  b[8] = la & 0xFF; b[9] = (la >> 8) & 0xFF; b[10] = ((la >> 16) & 0xF) | ((lo & 0xF) << 4); b[11] = (lo >> 4) & 0xFF; b[12] = (lo >> 12) & 0xFF;
  const t = Math.floor(utcS / 2); b[13] = t & 0xFF; b[14] = t >> 8;
  b[15] = 1; b[17] = gs & 0x7F; b[18] = freqIdx;
  return b;
}
/** A logon request from an aircraft (its ICAO address, hex). */
export function buildLogonRequest(icao: string): number[] {
  const v = parseInt(icao, 16);
  return buildLpdu(0x8F, [rev8((v >> 16) & 0xFF), rev8((v >> 8) & 0xFF), rev8(v & 0xFF)]);
}
