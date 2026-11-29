/**
 * EDACS (GE / Ericsson / Harris Enhanced Digital Access Communications System) control channels: two-level FSK at
 * 9600 bit/s (4800 on narrow systems), sent without a break. No DOM.
 *
 * Each outbound frame is the 48-bit sync 0x555557125555, then two messages, each sent three times with the middle copy
 * inverted. A message is 40 bits: 28 data bits and a 12-bit BCH check (the data times x^12 modulo
 * x^12 + x^10 + x^8 + x^5 + x^4 + x^3 + 1, the shortened (63,51) code of GF(64) on x^6 + x + 1). The copies are voted bit
 * by bit before the check. Frame, vote and check were confirmed on sigidwiki's 9600 bit/s recordings ("EDACS96 Sound":
 * 693 frames, "EDACS 96": 284, every one through its check).
 *
 * Messages are read as DSD-FME's edacs-fme.c reads them (after TSB 69.3, the Standard and Networked layout, and the
 * Extended Addressing layout of US patent 7,546,135). The two layouts share their opcode bits and cannot be told apart
 * from one message: a system starts as Standard (both recordings are: their dynamic regroup plan bitmaps and site
 * broadcasts read as Standard), and is taken as Extended Addressing once several frames carry an Extended Addressing
 * system information message (opcode 1F/8 with a bare control channel LCN as its second message), which a Standard
 * system never sends. Digital voice on EDACS is ProVoice: such calls are shown as ProVoice and not decoded.
 */

export const EDACS_SYNC_HI = 0x5555, EDACS_SYNC_LO = 0x57125555;
const SYNC_BITS = (() => { const b = new Uint8Array(48); for (let i = 0; i < 16; i++) b[i] = (EDACS_SYNC_HI >> (15 - i)) & 1; for (let i = 0; i < 32; i++) b[16 + i] = (EDACS_SYNC_LO >>> (31 - i)) & 1; return b; })();
const G = 0x1539;

/** The 12-bit BCH check of 28 data bits. */
export function edacsBch(m: number): number {
  let rem = 0;
  for (let i = 27; i >= 0; i--) { const fb = ((m >> i) & 1) ^ ((rem >> 11) & 1); rem = (rem << 1) & 0xfff; if (fb) rem ^= G & 0xfff; }
  return rem;
}
/** A message's 40 bits as sent, data first. */
export function edacsWord(m: number): Uint8Array {
  const b = new Uint8Array(40), c = edacsBch(m);
  for (let i = 0; i < 28; i++) b[i] = (m >> (27 - i)) & 1;
  for (let i = 0; i < 12; i++) b[28 + i] = (c >> (11 - i)) & 1;
  return b;
}
/** A whole outbound frame as sent (288 bits): sync, then each message three times, the middle copy inverted. */
export function edacsFrame(m1: number, m2: number): Uint8Array {
  const out = new Uint8Array(288); out.set(SYNC_BITS, 0);
  const put = (at: number, w: Uint8Array, inv: boolean) => { for (let i = 0; i < 40; i++) out[at + i] = w[i] ^ (inv ? 1 : 0); };
  const a = edacsWord(m1), b = edacsWord(m2);
  put(48, a, false); put(88, a, true); put(128, a, false); put(168, b, false); put(208, b, true); put(248, b, false);
  return out;
}
/** Three copies of a message (the middle one as sent, inverted) voted to one; its data, or -1 when the check fails. */
export function edacsVote(bits: ArrayLike<number>, at: number): number {
  let m = 0, c = 0;
  for (let i = 0; i < 40; i++) {
    const s = (bits[at + i] & 1) + (1 - (bits[at + 40 + i] & 1)) + (bits[at + 80 + i] & 1), v = s > 1 ? 1 : 0;
    if (i < 28) m = m * 2 + v; else c = c * 2 + v;
  }
  return edacsBch(m) === c ? m : -1;
}

export interface EdacsFrame { m1: number; m2: number; baud: number }

/**
 * The control channel receiver on a channel's complex baseband at [fs] (48 kS/s or more: a 9600 bit/s channel is
 * wider than the narrow channels' filter), for one bit rate: the FM discriminator, a moving average a bit long, the
 * clock pulled to the zero crossings, the sync searched at every bit (three errors at most, either polarity), then the
 * frame's 240 bits.
 */
export class EdacsRx {
  onFrame: (f: EdacsFrame) => void = () => undefined;
  /** Frames whose two messages passed their checks, and syncs seen. */
  good = 0; syncs = 0;
  private pi = 0; private pq = 0; private dc = 0; private ph = 0; private last = 0; private center = 0;
  private readonly sps: number; private readonly hist: Float32Array; private hp = 0; private hs = 0;
  private readonly ring = new Uint8Array(512); private n = 0; private hi = 0; private lo = 0; private take = -1; private inv = 0;
  constructor(readonly fs: number, readonly baud: 9600 | 4800) {
    this.sps = fs / baud;
    this.hist = new Float32Array(Math.max(1, Math.round(this.sps * 0.7)));
  }
  private disc = new Float32Array(0);
  /** Complex baseband: its discriminator, then [pushDisc]. */
  push(zi: Float32Array, zq: Float32Array, m: number): void {
    if (this.disc.length < m) this.disc = new Float32Array(m);
    for (let k = 0; k < m; k++) { const i = zi[k], q = zq[k]; this.disc[k] = Math.atan2(q * this.pi - i * this.pq, i * this.pi + q * this.pq); this.pi = i; this.pq = q; }
    this.pushDisc(this.disc, m);
  }
  /** Discriminator samples (radians a sample) at [fs]. */
  pushDisc(disc: ArrayLike<number>, m: number): void {
    const L = this.hist.length, sps = this.sps, half = sps / 2;
    for (let k = 0; k < m; k++) {
      const f = disc[k];
      this.hs += f - this.hist[this.hp]; this.hist[this.hp] = f; if (++this.hp >= L) this.hp = 0;
      const v = this.hs / L; this.dc += (v - this.dc) / (sps * 300); const x = v - this.dc;
      const sg = x > 0 ? 1 : -1;
      if (sg !== this.last) { let e = this.ph; if (e > half) e -= sps; this.ph -= 0.1 * e; this.last = sg; }
      const was = this.ph; this.ph += 1;
      if (was < half && this.ph >= half) this.center = x;
      if (this.ph >= sps) { this.ph -= sps; this.bit(this.center > 0 ? 1 : 0); }
    }
  }
  private bit(v: number): void {
    const R = this.ring.length; this.ring[this.n % R] = v; this.n++;
    this.hi = ((this.hi << 1) | (this.lo >>> 31)) & 0xffff; this.lo = ((this.lo << 1) | v) >>> 0;
    if (this.take >= 0) {
      if (this.n < this.take) return;
      const b = new Uint8Array(240); for (let i = 0; i < 240; i++) b[i] = this.ring[(this.n - 240 + i) % R] ^ this.inv;
      this.take = -1;
      const m1 = edacsVote(b, 0), m2 = edacsVote(b, 120);
      if (m1 >= 0 && m2 >= 0) { this.good++; this.onFrame({ m1, m2, baud: this.baud }); }
      return;
    }
    if (this.n < 48) return;
    const e = (h: number, l: number) => { let c = 0; for (let x = h & 0xffff; x; x &= x - 1) c++; for (let x = l >>> 0; x; x &= x - 1) c++; return c; };
    const d = e(this.hi ^ EDACS_SYNC_HI, this.lo ^ EDACS_SYNC_LO), di = e(this.hi ^ ~EDACS_SYNC_HI, this.lo ^ ~EDACS_SYNC_LO);
    if (d > 3 && di > 3) return;
    this.syncs++; this.inv = d <= 3 ? 0 : 1; this.take = this.n + 240;
  }
}

export type EdacsCall = 'voice' | 'data' | 'allcall' | 'interconnect' | 'test';
export type EdacsEvent =
  | { kind: 'site'; site: number; ccLcn: number; priority: number; failsoft: boolean; aux: boolean; scat: boolean }
  | { kind: 'sysinfo'; sysId: number; ccLcn: number }
  | { kind: 'easite'; site: number; area: number }
  | { kind: 'adjacent'; site: number; lcn: number; index: number }
  | { kind: 'grant'; call: EdacsCall; group: boolean; tg: number; src: number; lcn: number; digital: boolean; emergency: boolean; update: boolean }
  | { kind: 'login'; tg: number; src: number }
  | { kind: 'other'; name: string };

/**
 * A frame's two messages to what they say, for the [ea] layout or the Standard one. LCNs above 25 are status values
 * (busy, queued, denied), not channels: a grant to one is no grant.
 */
export function edacsParse(f: EdacsFrame, ea: boolean): EdacsEvent[] {
  const m1 = f.m1, m2 = f.m2;
  if (ea) {
    const mt1 = (m1 >> 23) & 0x1f, mt2 = (m1 >> 19) & 0xf;
    if (mt1 === 0x1f) {
      if (mt2 === 0x1) { const site = m1 & 0xff; return site ? [{ kind: 'adjacent', site, lcn: (m1 >> 12) & 0x1f, index: (m1 >> 8) & 0xf }] : [{ kind: 'other', name: 'ADJACENT SITE TABLE' }]; }
      if (mt2 === 0x8) return [{ kind: 'sysinfo', sysId: m1 & 0xffff, ccLcn: m2 & 0x1f }];
      if (mt2 === 0xa) return [{ kind: 'easite', site: (((m1 >> 12) & 7) << 5) | (m1 & 0x1f), area: (m1 >> 5) & 0x7f }];
      if (mt2 === 0x4) return [{ kind: 'other', name: 'STATUS' }];
      return [{ kind: 'other', name: `EA 1F/${mt2.toString(16).toUpperCase()}` }];
    }
    if (mt1 === 0x1 || mt1 === 0x2 || mt1 === 0x3 || mt1 === 0x6) {
      const lcn = (m1 >> 17) & 0x1f;
      const digital = mt1 === 0x1 || mt1 === 0x3, data = mt1 === 0x2;
      return [{ kind: 'grant', call: data ? 'data' : 'voice', group: true, tg: m1 & 0xffff, src: m2 & 0xfffff, lcn, digital, emergency: mt1 === 0x3 || mt1 === 0x6 ? ((m2 >> 20) & 1) === 1 : false, update: mt1 === 0x3 || mt1 === 0x6 ? ((m1 >> 16) & 1) === 1 : false }];
    }
    if (mt1 === 0x10) {
      const lcn = (m2 >> 20) & 0x1f, target = m1 & 0xfffff, src = m2 & 0xfffff;
      return [{ kind: 'grant', call: target === 0 && src === 0 ? 'test' : 'voice', group: false, tg: target, src, lcn, digital: ((m1 >> 21) & 1) === 1, emergency: false, update: ((m1 >> 20) & 1) === 1 }];
    }
    if (mt1 === 0x16) return [{ kind: 'grant', call: 'allcall', group: true, tg: 0, src: m2 & 0xfffff, lcn: (m1 >> 17) & 0x1f, digital: ((m1 >> 16) & 1) === 1, emergency: false, update: ((m1 >> 15) & 1) === 1 }];
    if (mt1 === 0x19) return [{ kind: 'login', tg: m1 & 0xffff, src: m2 & 0xfffff }];
    return [{ kind: 'other', name: `EA ${mt1.toString(16).toUpperCase()}` }];
  }
  // Standard / Networked: each message on its own, except the group assignment whose LID runs into the second
  const out: EdacsEvent[] = [];
  const one = (m: number, next: number, second: boolean): boolean => {
    const a = (m >> 25) & 7, b = (m >> 22) & 7, d = (m >> 17) & 0x1f;
    if (a <= 3) {
      if (second) return false;
      const lid = (((m >> 18) & 0x7f) << 7) | ((next >> 17) & 0x7f);
      out.push({ kind: 'grant', call: 'voice', group: true, tg: m & 0x7ff, src: lid, lcn: (m >> 12) & 0x1f, digital: a >= 2, emergency: a === 1 || a === 3, update: false });
      return true;
    }
    if (a === 5) {
      const lcn = (m >> 15) & 0x1f, indiv = ((m >> 14) & 1) === 1;
      out.push({ kind: 'grant', call: 'data', group: !indiv, tg: indiv ? m & 0x3fff : m & 0x7ff, src: 0, lcn, digital: true, emergency: false, update: false });
      return false;
    }
    if (a === 6) { out.push({ kind: 'login', tg: (m >> 14) & 0x7ff, src: m & 0x3fff }); return false; }
    if (a !== 7) { out.push({ kind: 'other', name: `MT-A ${a}` }); return false; }
    if (b === 1) {
      const c = (m >> 20) & 3, lcn = (m >> 15) & 0x1f, indiv = ((m >> 14) & 1) === 1;
      out.push({ kind: 'grant', call: 'interconnect', group: !indiv, tg: indiv ? m & 0x3fff : m & 0x7ff, src: 0, lcn, digital: c >= 2, emergency: false, update: false });
      return false;
    }
    if (b === 3) {
      const c = (m >> 20) & 3, lcn = (m >> 15) & 0x1f, indiv = ((m >> 14) & 1) === 1;
      out.push({ kind: 'grant', call: 'voice', group: !indiv, tg: indiv ? m & 0x3fff : m & 0x7ff, src: indiv && !second ? next & 0x3fff : 0, lcn, digital: c === 1 || c === 3, emergency: false, update: true });
      return false;
    }
    if (b === 5) {
      const lcn = (m >> 15) & 0x1f, target = m & 0x3fff, src = second ? 0 : next & 0x3fff;
      out.push({ kind: 'grant', call: target === src ? 'test' : 'voice', group: false, tg: target, src, lcn, digital: ((m >> 14) & 1) === 1, emergency: false, update: false });
      return !second;
    }
    if (b === 7) {
      if (d === 0x01) { out.push({ kind: 'adjacent', site: (m >> 4) & 0x1f, lcn: (m >> 12) & 0x1f, index: (m >> 9) & 7 }); return false; }
      if (d >= 0x08 && d <= 0x0b) { out.push({ kind: 'site', site: m & 0x1f, ccLcn: (m >> 12) & 0x1f, priority: (m >> 9) & 7, scat: ((m >> 7) & 1) === 1, failsoft: ((m >> 6) & 1) === 1, aux: ((m >> 5) & 1) === 1 }); return false; }
      if (d === 0x0f) {
        out.push({ kind: 'grant', call: 'allcall', group: true, tg: 0, src: (m & 0x7f) | (second ? 0 : ((next & 0xfe) << 6)), lcn: (m >> 12) & 0x1f, digital: ((m >> 11) & 1) === 1, emergency: false, update: ((m >> 10) & 1) === 1 });
        return !second;
      }
      const names: Record<number, string> = { 0x00: 'CANCEL DYNAMIC REGROUP', 0x02: 'EXTENDED SITE OPTIONS', 0x04: 'DYNAMIC REGROUP PLAN BITMAP', 0x05: 'AUXILIARY CONTROL CHANNEL', 0x06: 'TEST CALL', 0x07: 'UNIT ENABLE OR DISABLE', 0x10: 'DYNAMIC REGROUP' };
      out.push({ kind: 'other', name: names[d] ?? `MT-D ${d.toString(16).toUpperCase()}` });
      return d === 0x10 && !second;
    }
    const names: Record<number, string> = { 0: 'STATUS', 2: 'CHANNEL UPDATE', 4: 'SYSTEM ASSIGNED ID', 6: 'CONSOLE' };
    out.push({ kind: 'other', name: names[b] ?? `MT-B ${b}` });
    return false;
  };
  if (!one(m1, m2, false)) one(m2, 0, true);
  return out;
}
/** An Extended Addressing system information frame: opcode 1F/8 first, a bare control channel LCN second. */
export const edacsEaHint = (f: EdacsFrame) => ((f.m1 >> 19) & 0x1ff) === 0x1f8 && f.m2 > 0 && f.m2 < 0x20;
/** A Standard site message (MT-A 7, MT-B 7, MT-D 8 to B) with a full second message: Standard systems send it. */
export const edacsStdHint = (f: EdacsFrame) => ((f.m1 >> 22) & 0x3f) === 0x3f && ((f.m1 >> 17) & 0x1f) >= 8 && ((f.m1 >> 17) & 0x1f) <= 0xb && f.m2 >= 0x20;
/** Agency, fleet and subfleet of an 11-bit Standard group (the usual 4:4:3 split), as the radios show it: 05-123. */
export function edacsAfs(g: number): string { return `${String((g >> 7) & 15).padStart(2, '0')}-${String((g >> 3) & 15).padStart(2, '0')}${g & 7}`; }
