/**
 * LTR (E.F. Johnson Logic Trunked Radio) and LTR Passport: the low-speed data every repeater of the system sends under
 * its voice while it is keyed, 300 bits a second of plain NRZ below the voice band. There is no control channel: each
 * repeater says what it carries. No DOM.
 *
 * LTR Standard, outbound (sdrtrunk's LTRStandardMessage, CRCLTR): 40 bits, the sync 101011000, then area (1), the
 * channel the call is on (5), the talkgroup's home repeater (5), its group (8), the free repeater (5) and a 7-bit check
 * (the XOR of a column for every set bit of the 24 data bits). The talkgroup is area-home-group (0-05-004). Channel 31
 * is the turn-off word that ends a call; group 255 on a word whose channel is its free channel is idle. Confirmed on
 * sigidwiki's "Ltrtx" recording (a call to 0-05-004 on repeater 5, the free repeater stepping 3, 1, 2, then turn-off).
 *
 * LTR Passport (sdrtrunk's PassportMessage, CRCPassport): 68 bits, the same sync, then the digital color code (2), the
 * channel (11), the site (7), the group (16), the type (4), the free channel (11) and an 8-bit check over bits 9 to 59.
 * The radio ID is site and group together (23 bits) on the messages that carry one. Passport channels are 12.5 kHz
 * steps from the base of a band the idle message names. No Passport recording was at hand: it is proved on synthetic
 * words only.
 *
 * Both run on the channel's discriminator: a moving average half a bit long and a one-pole low-pass keep only what is
 * under the voice, the DC is tracked out, the bit clock is pulled to the zero crossings, and every bit position is tried
 * for the sync (either polarity: an inverted sync is the inbound word, or the receiver's own spectrum turned over).
 */

export const LTR_BAUD = 300;
export const LTR_SYNC = 0b101011000;
/** The check column of each data bit (area, channel 4..0, home 4..0, group 7..0, free 4..0). */
const LTR_COLS = [0x38, 0x1c, 0x0e, 0x46, 0x23, 0x51, 0x68, 0x75, 0x7a, 0x3d, 0x1f, 0x4f, 0x26, 0x52, 0x29, 0x15, 0x0b, 0x45, 0x62, 0x31, 0x19, 0x0d, 0x07, 0x43];
/** Passport's check columns for bits 9 to 59 (color code 1..0, channel 10..0, site 6..0, group 15..0, type 3..0, free 10..0). */
const PP_COLS = [0x6e, 0xbf, 0xd6, 0xe3, 0xf8, 0x7c, 0x3e, 0x97, 0xc2, 0xe9, 0x75, 0x3b, 0x94, 0x4a, 0xad, 0x57, 0xa2, 0xd9, 0x6d, 0x37, 0x92, 0xc1, 0x61, 0x31, 0x19, 0x0d,
  0x07, 0x8a, 0xcd, 0x67, 0xba, 0xd5, 0x6b, 0xbc, 0x5e, 0xa7, 0xda, 0xe5, 0x73, 0xb0, 0x58, 0x2c, 0x16, 0x83, 0xc8, 0x64, 0x32, 0x91, 0x49, 0x25, 0x13];

export interface LtrWord { area: number; ch: number; home: number; group: number; free: number; inbound: boolean }
export interface PassportWord { dcc: number; ch: number; site: number; group: number; type: number; free: number; radio: number; inbound: boolean }

const val = (b: ArrayLike<number>, from: number, n: number) => { let v = 0; for (let i = 0; i < n; i++) v = v * 2 + (b[from + i] & 1); return v; };
/** The LTR check of a 40-bit word's data bits (9 to 32). */
export function ltrCheck(b: ArrayLike<number>): number { let c = 0; for (let k = 9; k < 33; k++) if (b[k]) c ^= LTR_COLS[k - 9]; return c; }
/** The Passport check residual of a 68-bit word: 0 when it passes. */
export function passportResidual(b: ArrayLike<number>): number { let c = 0; for (let k = 9; k <= 59; k++) if (b[k]) c ^= PP_COLS[k - 9]; return (c ^ val(b, 60, 8)) & 0xff; }

/** An LTR word as sent (40 bits, sync first), for the tests' transmitter. */
export function encodeLtr(w: Omit<LtrWord, 'inbound'>): Uint8Array {
  const b = new Uint8Array(40), put = (from: number, n: number, v: number) => { for (let i = 0; i < n; i++) b[from + i] = (v >> (n - 1 - i)) & 1; };
  put(0, 9, LTR_SYNC); put(9, 1, w.area); put(10, 5, w.ch); put(15, 5, w.home); put(20, 8, w.group); put(28, 5, w.free); put(33, 7, ltrCheck(b));
  return b;
}
/** A Passport word as sent (68 bits), for the tests. */
export function encodePassport(w: Omit<PassportWord, 'inbound' | 'radio'>): Uint8Array {
  const b = new Uint8Array(68), put = (from: number, n: number, v: number) => { for (let i = 0; i < n; i++) b[from + i] = (v >> (n - 1 - i)) & 1; };
  put(0, 9, LTR_SYNC); put(9, 2, w.dcc); put(11, 11, w.ch); put(22, 7, w.site); put(29, 16, w.group); put(45, 4, w.type); put(49, 11, w.free);
  let c = 0; for (let k = 9; k <= 59; k++) if (b[k]) c ^= PP_COLS[k - 9];
  put(60, 8, c);
  return b;
}
/** An LTR word from its 40 bits (polarity applied), or null when its check fails or a field is out of range. */
export function readLtr(b: ArrayLike<number>, inbound = false): LtrWord | null {
  if (val(b, 0, 9) !== LTR_SYNC) return null;
  const c = ltrCheck(b), t = val(b, 33, 7);
  if (c !== t && !(inbound && (c ^ 0x7f) === t)) return null;
  const w = { area: b[9] & 1, ch: val(b, 10, 5), home: val(b, 15, 5), group: val(b, 20, 8), free: val(b, 28, 5), inbound };
  // repeaters are numbered 1 to 20; 31 is the turn-off word
  if (!((w.ch >= 1 && w.ch <= 20) || w.ch === 31) || w.home < 1 || w.home > 20 || w.free > 20) return null;
  return w;
}
export function readPassport(b: ArrayLike<number>, inbound = false): PassportWord | null {
  if (val(b, 0, 9) !== LTR_SYNC || passportResidual(b) !== 0) return null;
  return { dcc: val(b, 9, 2), ch: val(b, 11, 11), site: val(b, 22, 7), group: val(b, 29, 16), type: val(b, 45, 4), free: val(b, 49, 11), radio: val(b, 22, 23), inbound };
}

/** The 300 bps receiver on a channel's discriminator samples (radians a sample) at [fs]. */
export class LtrRx {
  onLtr: (w: LtrWord) => void = () => undefined;
  onPassport: (w: PassportWord) => void = () => undefined;
  /** Words that passed their check. */
  good = 0;
  private readonly sps: number; private readonly hist: Float32Array; private hp = 0; private hs = 0;
  private lp = 0; private dc = 0; private hi = 0; private lo = 0; private ph = 0; private last = 0; private acc = 0; private accN = 0;
  private readonly ring = new Uint8Array(128); private n = 0; private hold = 0;
  constructor(readonly fs: number) {
    this.sps = fs / LTR_BAUD;
    this.hist = new Float32Array(Math.max(2, Math.round(this.sps * 0.5)));
  }
  push(disc: ArrayLike<number>, m: number): void {
    const L = this.hist.length, sps = this.sps, half = sps / 2, a = 2 * Math.PI * 160 / this.fs;
    for (let k = 0; k < m; k++) {
      const f = disc[k];
      this.hs += f - this.hist[this.hp]; this.hist[this.hp] = f; if (++this.hp >= L) this.hp = 0;
      this.lp += a * (this.hs / L - this.lp);
      // the slow DC (the radio's frequency error), then a slicer between the levels the ones and the zeros come at
      // (words with long runs of one level would pull a DC tracker fast enough to follow the error off the middle)
      this.dc += (this.lp - this.dc) / (sps * 200);
      const x = this.lp - this.dc - (this.hi + this.lo) / 2, sg = x > 0 ? 1 : -1;
      if (sg !== this.last) { let e = this.ph; if (e > half) e -= sps; this.ph -= 0.05 * e; this.last = sg; }
      // the middle half of the bit is what is summed
      if (this.ph > sps * 0.25 && this.ph < sps * 0.75) { this.acc += x; this.accN++; }
      this.ph += 1;
      if (this.ph >= sps) {
        this.ph -= sps;
        const v = this.accN ? this.acc / this.accN + (this.hi + this.lo) / 2 : 0, one = this.acc > 0;
        if (one) this.hi += 0.05 * (v - this.hi); else this.lo += 0.05 * (v - this.lo);
        this.bit(one ? 1 : 0); this.acc = 0; this.accN = 0;
      }
    }
  }
  private bit(v: number): void {
    const R = this.ring.length; this.ring[this.n % R] = v; this.n++;
    if (this.n < 40 || this.n < this.hold) return;
    const at = (len: number) => this.n - len, get = (s: number, i: number) => this.ring[(s + i) % R];
    // a whole LTR word just ended, or a whole Passport word
    for (const len of [40, 68]) {
      if (this.n < len) continue;
      const s0 = at(len); let sync = 0; for (let i = 0; i < 9; i++) sync = (sync << 1) | get(s0, i);
      const inv = sync === (~LTR_SYNC & 0x1ff); if (sync !== LTR_SYNC && !inv) continue;
      const b = new Uint8Array(len); for (let i = 0; i < len; i++) b[i] = get(s0, i) ^ (inv ? 1 : 0);
      const w = len === 40 ? readLtr(b, inv) : readPassport(b, inv);
      if (!w) continue;
      this.hold = this.n + len - 1;
      // a repeater sends its words back to back: one counts when the word before it ended where it starts (the
      // first of a run is handed on with the second), so a chance pass in the voice (a 16- or 17-bit check) does not
      const run = this.end === s0 && this.endLen === len;
      const first = this.pend; this.pend = run ? null : { len, w }; this.end = this.n; this.endLen = len;
      if (!run) return;
      if (first) this.give(first.len, first.w);
      this.give(len, w);
      return;
    }
  }
  private end = -1; private endLen = 0; private pend: { len: number; w: LtrWord | PassportWord } | null = null;
  private give(len: number, w: LtrWord | PassportWord): void {
    this.good++;
    if (len === 40) this.onLtr(w as LtrWord); else this.onPassport(w as PassportWord);
  }
}

/** A talkgroup as LTR radios show it: area, home repeater, group (0-05-004). */
export const ltrTg = (area: number, home: number, group: number) => (area << 13) | (home << 8) | group;
export const ltrTgText = (tg: number) => `${(tg >> 13) & 1}-${String((tg >> 8) & 31).padStart(2, '0')}-${String(tg & 255).padStart(3, '0')}`;
/** Passport: a call start (types 0, 2, and 1 below channel 1792), idle (type 1 on 1792 or 1793), call end (type 1 on 2047). */
export type PassportKind = 'call' | 'idle' | 'end' | 'page' | 'radio' | 'data' | 'register' | 'tgas' | 'other';
export function passportKind(w: PassportWord): PassportKind {
  switch (w.type) {
    case 0: case 2: return 'call';
    case 1: return w.free === 2042 ? 'tgas' : w.ch < 1792 ? 'call' : w.ch === 1792 || w.ch === 1793 ? 'idle' : w.ch === 2047 ? 'end' : 'other';
    case 5: return 'page';
    case 6: return 'radio';
    case 9: return 'data';
    case 11: return 'register';
    default: return 'other';
  }
}
/** Passport band bases (Hz) by the 4-bit band code its idle message carries; 0 where the band has no fixed base. */
export const PASSPORT_BANDS = [800e6, 900e6, 400e6, 420e6, 440e6, 450e6, 460e6, 470e6, 480e6, 490e6, 0, 0, 0, 216e6, 0, 700e6];
export const passportHz = (band: number, ch: number) => { const b = PASSPORT_BANDS[band] ?? 0; return b ? b + ch * 12_500 : 0; };
