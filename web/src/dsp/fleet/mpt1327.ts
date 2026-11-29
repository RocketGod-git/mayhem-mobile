/**
 * MPT 1327 trunked radio: 1200 bit/s FFSK (1200 Hz a 1, 1800 Hz a 0) on the FM audio of a control channel, and of a
 * traffic channel while it signals. No DOM.
 *
 * Every codeword is 64 bits: 48 information bits, a 15-bit check (the information times x^15 modulo
 * x^15 + x^14 + x^13 + x^11 + x^4 + x^2 + 1, its last bit inverted) and a bit that makes the whole word's parity even.
 * The first information bit says what the word is: 1 an address codeword, 0 a data codeword (or the control channel
 * system codeword, CCSC). A control channel sends slots of two codewords without a break: the CCSC (0, the 15-bit
 * system identity, 16 bits CCS and the 1010 preamble, its check bits the sync 0xC4D7) and an address codeword. A traffic
 * channel's signalling starts with the sync 0xC4D7's complement, SYNT 0x3B28. The layout of the address codewords below
 * (prefix, IDENT1, the 9-bit message type, its parameters) is MPT 1327's; all of it was read back from sigidwiki's
 * recordings: a control channel (CCSC of system 17444, ALOHA and BCAST call maintenance parameters, every slot through
 * its check) and two traffic channels on 423.6 MHz (MAINT and CLEAR naming the channel itself, 288, and the control
 * channel to go back to, 264).
 *
 * A codeword's complement is a codeword too, and FFSK's tones do not turn over with the FM: no polarity is tried.
 */

export const MPT_BAUD = 1200;
export const MPT_SYNC = 0xc4d7, MPT_SYNT = 0x3b28;
const POLY = 0x6815;

/** The 15-bit check of 48 information bits (given as a number below 2^48). */
export function mptCrc(info: number): number {
  let r = 0;
  for (let i = 47; i >= 0; i--) { const b = Math.floor(info / 2 ** i) & 1, fb = b ^ ((r >> 14) & 1); r = (r << 1) & 0x7fff; if (fb) r ^= POLY; }
  return r ^ 1;
}
/** A codeword's 64 bits as sent, from its 48 information bits. */
export function encodeMpt(info: number): Uint8Array {
  const b = new Uint8Array(64);
  for (let i = 0; i < 48; i++) b[i] = Math.floor(info / 2 ** (47 - i)) & 1;
  const c = mptCrc(info); for (let i = 0; i < 15; i++) b[48 + i] = (c >> (14 - i)) & 1;
  let p = 0; for (let i = 0; i < 63; i++) p ^= b[i]; b[63] = p;
  return b;
}
/** The 48 information bits of a 64-bit codeword that passes its check and parity, else -1. */
export function readMpt(b: ArrayLike<number>, from = 0): number {
  let info = 0, c = 0, p = 0;
  for (let i = 0; i < 48; i++) info = info * 2 + (b[from + i] & 1);
  for (let i = 0; i < 15; i++) c = c * 2 + (b[from + 48 + i] & 1);
  for (let i = 0; i < 64; i++) p ^= b[from + i] & 1;
  return p === 0 && mptCrc(info) === c ? info : -1;
}
/** Bits [from, from + n) of 48 information bits, bit 0 first. */
export const mptField = (info: number, from: number, n: number) => Math.floor(info / 2 ** (48 - from - n)) % 2 ** n;

export interface MptWord { info: number; /** The sync this run of codewords followed: 'C' the control channel's, 'T' a traffic channel's. */ sync: 'C' | 'T'; /** A codeword that ended in the sync: the CCSC. */ ccsc: boolean }

/**
 * The FFSK receiver on a channel's discriminator samples at [fs]: the audio mixed down about 1500 Hz and smoothed, its
 * frequency (above 1500 Hz a 0, below a 1) summed over each bit, the clock pulled to the transitions. A sync locks the
 * codeword boundary; while locked every 64 bits is read, and three failures in a row with no sync between let it go.
 */
export class MptRx {
  onWord: (w: MptWord) => void = () => undefined;
  /** Codewords through their check, the codeword slots read while locked, and the good ones in a row since the last sync. */
  good = 0; expected = 0; run = 0;
  /** Codewords that came right after their sync (sync and codeword together: 80 bits that fit). */
  synced = 0;
  private cr = 1; private ci = 0; private readonly dr: number; private readonly di: number; private readonly a: number;
  private r1 = 0; private i1 = 0; private r2 = 0; private i2 = 0; private pr = 0; private pi = 0; private k = 0;
  private readonly sps: number; private ph = 0; private last = 0; private acc = 0; private sm = 0;
  private readonly ring = new Uint8Array(256); private n = 0; private sh = 0;
  private lockAt = -1; private sync: 'C' | 'T' = 'C'; private fails = 0; private lastEnd = -1;
  constructor(readonly fs: number) {
    this.sps = fs / MPT_BAUD;
    const w = -2 * Math.PI * 1500 / fs; this.dr = Math.cos(w); this.di = Math.sin(w);
    this.a = 1 - Math.exp(-2 * Math.PI * 1000 / fs);
  }
  push(disc: ArrayLike<number>, m: number): void {
    const sps = this.sps, half = sps / 2, a = this.a;
    for (let j = 0; j < m; j++) {
      const v = disc[j];
      this.r1 += a * (v * this.cr - this.r1); this.i1 += a * (v * this.ci - this.i1);
      this.r2 += a * (this.r1 - this.r2); this.i2 += a * (this.i1 - this.i2);
      const nr = this.cr * this.dr - this.ci * this.di; this.ci = this.cr * this.di + this.ci * this.dr; this.cr = nr;
      if ((++this.k & 255) === 0) { const g = 1 / Math.hypot(this.cr, this.ci); this.cr *= g; this.ci *= g; }
      // the tone's offset from 1500 Hz: below it (1200 Hz) a 1
      const f = Math.atan2(this.i2 * this.pr - this.r2 * this.pi, this.r2 * this.pr + this.i2 * this.pi); this.pr = this.r2; this.pi = this.i2;
      this.sm += 0.35 * (-f - this.sm);
      const x = this.sm, sg = x > 0 ? 1 : -1;
      if (sg !== this.last) { let e = this.ph; if (e > half) e -= sps; this.ph -= 0.1 * e; this.last = sg; }
      this.acc += x; this.ph += 1;
      if (this.ph >= sps) { this.ph -= sps; this.bit(this.acc > 0 ? 1 : 0); this.acc = 0; }
    }
  }
  private bit(v: number): void {
    const R = this.ring.length; this.ring[this.n % R] = v; this.n++;
    this.sh = ((this.sh << 1) | v) & 0xffff;
    const n = this.n;
    const word = (end: number) => { const b = new Uint8Array(64); for (let i = 0; i < 64; i++) b[i] = this.ring[(end - 64 + i) % R]; return readMpt(b); };
    const emit = (info: number, ccsc: boolean) => { if (this.lastEnd === n) return; this.lastEnd = n; this.good++; this.run++; if (!ccsc && n - this.lockAt === 64) this.synced++; this.onWord({ info, sync: this.sync, ccsc }); };
    const d = (x: number) => { let e = 0; for (let y = x ^ this.sh; y; y &= y - 1) e++; return e; };
    const was = this.lockAt >= 0 && (n - this.lockAt) % 64 === 0;
    // while locked and reading cleanly, a sync off the codeword grid is a pattern inside a codeword
    if (n >= 16 && (d(MPT_SYNC) <= 1 || d(MPT_SYNT) <= 1) && (was || this.lockAt < 0 || this.fails > 0)) {
      this.sync = d(MPT_SYNC) <= 1 ? 'C' : 'T'; this.lockAt = n; this.fails = 0;
      if (!was) this.run = 0;
      // the CCSC ends in the sync: a control channel's slot opens with it
      if (n >= 64) { const w = word(n); if (w >= 0 && mptField(w, 0, 1) === 0) { if (was) this.expected++; emit(w, true); return; } }
      return;
    }
    if (!was) return;
    this.expected++;
    const w = word(n);
    if (w >= 0) { this.fails = 0; emit(w, false); return; }
    this.run = 0;
    if (++this.fails >= 3) this.lockAt = -1;
  }
}

/** Address codeword message types (the 9 bits after prefix and IDENT1), as MPT 1327 names them. */
const TYPES: Record<number, string> = {
  256: 'ALOHA', 257: 'ALOHA (STANDARD DATA EXCLUDED)', 258: 'ALOHA (SIMPLE CALLS EXCLUDED)', 259: 'ALOHA (EMERGENCY ONLY)', 260: 'ALOHA (EMERGENCY OR REGISTRATION)',
  261: 'ALOHA (REGISTRATION EXCLUDED)', 262: 'ALOHA (FALLBACK)', 264: 'ACK', 265: 'ACK (MORE TO FOLLOW)', 266: 'ACK (QUEUED)', 267: 'ACK (REJECTED)', 268: 'ACK (UNAVAILABLE)',
  269: 'ACK (EMERGENCY)', 270: 'ACK (TRY ADDRESS)', 271: 'ACK (CALL BACK)', 272: 'AHOY', 274: 'AHOY (CANCEL)', 277: 'AHOY (PRESENCE CHECK)', 278: 'AHOY (STATUS)',
  279: 'AHOY (SHORT DATA)', 280: 'CONTROL CHANNEL MARKER', 281: 'CALL MAINTENANCE', 282: 'CLEAR DOWN', 283: 'MOVE', 284: 'BROADCAST',
};
const SYSDEF = ['ANNOUNCE CONTROL CHANNEL', 'WITHDRAW CONTROL CHANNEL', 'CALL MAINTENANCE PARAMETERS', 'REGISTRATION PARAMETERS', 'ADJACENT SITE', 'ADJACENT SITE', 'VOTE NOW'];
export const mptTypeName = (t: number) => t < 256 ? 'GO TO CHANNEL' : TYPES[t] ?? (t >= 288 && t <= 303 ? 'SHORT DATA' : t >= 304 && t <= 319 ? 'DATA HEADER' : t >= 320 && t <= 335 ? 'GO TO TRANSACTION' : t >= 416 && t <= 447 ? 'STANDARD DATA' : `TYPE ${t}`);

export type MptEvent =
  | { kind: 'ccsc'; sys: number }
  | { kind: 'aloha'; name: string; pfix: number; ident: number; wait: number; m: number; n: number }
  | { kind: 'grant'; pfix: number; to: number; from: number; ch: number; data: boolean }
  | { kind: 'bcast'; sysdef: number; name: string; sys: number; ch: number; adj: number }
  | { kind: 'clear'; ch: number; cont: number }
  | { kind: 'maint'; pfix: number; ident: number; ch: number; oper: number }
  | { kind: 'move'; pfix: number; ident: number; cont: number }
  | { kind: 'ahoy' | 'ack'; name: string; pfix: number; ident: number; ident2: number }
  | { kind: 'other'; name: string; info: number };

/** A codeword to what it says. Data codewords (other than the CCSC) carry the data of the message before them: 'other'. */
export function mptParse(w: MptWord): MptEvent {
  const x = w.info, f = (from: number, n: number) => mptField(x, from, n);
  if (f(0, 1) === 0) return w.ccsc ? { kind: 'ccsc', sys: f(1, 15) } : { kind: 'other', name: 'DATA CODEWORD', info: x };
  const pfix = f(1, 7), ident = f(8, 13);
  if (f(21, 1) === 0) return { kind: 'grant', pfix, to: ident, from: f(33, 13), ch: f(23, 10), data: f(22, 1) === 1 };
  const t = f(21, 9), name = mptTypeName(t);
  if (t >= 256 && t <= 262) return { kind: 'aloha', name, pfix, ident, wait: f(34, 3), m: f(39, 5), n: f(44, 4) };
  if (t === 284) { const sd = f(1, 5); return { kind: 'bcast', sysdef: sd, name: SYSDEF[sd] ?? `SYSDEF ${sd}`, sys: f(6, 15), ch: f(30, 10), adj: f(40, 4) }; }
  if (t === 282) return { kind: 'clear', ch: f(1, 10), cont: f(11, 10) };
  if (t === 281) return { kind: 'maint', pfix, ident, ch: f(30, 10), oper: f(40, 3) };
  if (t === 283) return { kind: 'move', pfix, ident, cont: f(30, 10) };
  if (t >= 272 && t <= 279) return { kind: 'ahoy', name, pfix, ident, ident2: f(30, 13) };
  if (t >= 264 && t <= 271) return { kind: 'ack', name, pfix, ident, ident2: f(30, 13) };
  return { kind: 'other', name, info: x };
}
/** An MPT 1343 address as the radios show it: prefix and ident (201-2345), the special idents by name. */
export function mptIdText(pfix: number, ident: number): string {
  if (ident === 8191) return 'ALL';
  if (ident === 8190) return 'SYSTEM';
  if (ident === 0) return 'NONE';
  return `${pfix}-${ident}`;
}
/** A talkgroup key for an MPT address (prefix and ident in one number). */
export const mptTg = (pfix: number, ident: number) => pfix * 8192 + ident;
export const mptTgText = (tg: number) => mptIdText(Math.floor(tg / 8192), tg % 8192);
