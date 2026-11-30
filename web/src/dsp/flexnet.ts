/**
 * Sensus FlexNet base stations (the utility network behind many water and electric AMI meters), outbound at
 * 940-941 MHz. Our own decoder, worked out from our own recordings (the 2026-11-20 roof recording and a 3-minute
 * recording of 940.8625 MHz on 2026-11-28) and public facts. An FCC filing for FlexNet equipment lists 940-941 MHz
 * with 4-level FSK emissions; the radio layer is the FLEX family's:
 *
 * - The same frames go out on several carriers at once, at different deviations (measured: 939.81, 940.0756,
 *   940.8625 and 941.12 MHz; outer tone 7.2, 4.5, 2.4 and 4.5 kHz).
 * - Frames of 1.875 s, 128 to a cycle. Sync 1 is sent 2-level at 1600 bps: full-deviation tones, dotting, then an
 *   80-bit sync word (0x163B5939, 0x0000, 0xE9C4A6C6, bits as sent with the higher tone a 1) that no FLEX pager
 *   network uses. The frame information word follows, BCH(31,21) plus parity with FLEX's nibble checksum, and its
 *   cycle and frame numbers count one frame every 1.875 s.
 * - The data runs 4-level at 3200 baud: outer about 2.4 kHz, inner a third of it. After 80 symbols come blocks of
 *   512 symbols; as in FLEX at this speed the even symbols feed phases A and B, the odd ones C and D, 8 words each,
 *   bit-interleaved. A block is 16 slots: slot j of the even symbols (phase A and B word j), then slot j of the odd
 *   ones (C and D word j), j from 0 to 7. The low bit of each symbol (phases B and D) is a BCH(32,21) word: 21 bits
 *   of data a slot, read and checked here. The high bit (phases A and C) carries 32 more bits a slot that are check
 *   bits over that same data: across 287 data words heard more than once on four carriers, each always came with the
 *   same 32 (in one of two forms, the bits as sent or those bits xor the low word, which form set by the kind of
 *   frame). They carry no information the data words do not, and are shown as sent.
 *
 * What the network sends (measured): every frame carries an idle block, the same in every frame and from every
 * transmitter; every eighth frame is long, opening with a header block (frame 0 of the cycle has its own) and then a
 * message block, whose message overwrites the idle block slot by slot from slot 0, high and low bits together, then
 * idle blocks to the end. So the decoder learns the idle block (the commonest block heard) and reports each frame's
 * other blocks: a header, or a message and how many slots it took, with its slots' words.
 */
import { popcount32, type Emit } from './core.js';
import { bchCorrect } from './flex.js';
import { fft } from '../fft.js';
import { ChannelRx, imageOf } from './pagerhunt.js';

const BAUD = 1600;
/** The sync word as three pieces, first-sent bit at the top: 16 + 32 + 32 = 80 bits. */
const SYNC_HI = 0x163B, SYNC_MID = 0x59390000, SYNC_LO = 0xE9C4A6C6;
/** Bit errors the sync word may carry and still be taken. */
const SYNC_ERRS = 6;
/** The data's symbol rate: 4-level at 3200 baud, 6400 bps. */
const DATA_BAUD = 3200;
/** Data symbols between the end of the frame information word and the first block: 25 ms, as FLEX's sync 2. */
const SYNC2_SYMS = 80;
/** A block: 160 ms, 512 symbols, 8 words in each of four phases. */
const BLOCK_SYMS = 512;
/** A block counts as sent when this many of its 16 coded words (phases B and D) pass (noise passes about a quarter of
 *  words, so 10 of 16 by chance is about one in 600). A frame ends at the second block in a row that falls
 *  short, or at [MAX_BLOCKS]; a single short block between good ones is counted as received with errors. */
const BLOCK_MIN_OK = 10;
const MAX_BLOCKS = 16;

const enum St { SEARCH, FIW, SYNC2, DATA }

/** Reverses 32 bits: the frame information word's first-sent bit becomes bit 0, FLEX's field order. */
function rev32(x: number): number {
  x = ((x >>> 1) & 0x55555555) | ((x & 0x55555555) << 1);
  x = ((x >>> 2) & 0x33333333) | ((x & 0x33333333) << 2);
  x = ((x >>> 4) & 0x0F0F0F0F) | ((x & 0x0F0F0F0F) << 4);
  x = ((x >>> 8) & 0x00FF00FF) | ((x & 0x00FF00FF) << 8);
  return ((x >>> 16) | (x << 16)) >>> 0;
}
const nibbleSum = (d: number) => ((d & 0xF) + ((d >>> 4) & 0xF) + ((d >>> 8) & 0xF) + ((d >>> 12) & 0xF) + ((d >>> 16) & 0xF) + ((d >>> 20) & 1)) & 0xF;

/** One slot of a block: its 21 data bits (low bits, BCH checked; null when the check failed) and its 32 high bits as sent. */
export interface FlexnetSlot { lo: number | null; hi: number }
/**
 * A block that is not the idle one: 'header' when (nearly) every slot differs from idle, 'message' when the leading
 * [changed] slots do (the rest are idle), 'block' before the idle block is known. Slot 0 is every block's lead word
 * and is not compared (it differs from block to block even when the rest is idle), but a message's slots start there.
 */
export interface FlexnetBlock {
  kind: 'header' | 'message' | 'block'; changed: number; slots: FlexnetSlot[];
  /** A header: the length its first word gives the message after it (0: none), and whether it opens the cycle. */
  declared?: number; cycleStart?: boolean;
  /** A message, read by its layout (see parseMessage). */
  msg?: FlexnetMessage;
}
/**
 * A message as its words lay out (worked out from our recordings; the meaning of each field is not published):
 * IDs (21-bit words, 18xxxx-1Axxxx in the traffic heard), then a control word whose top byte counts those IDs
 * (0x0B less 4 for each: 0B with none, 07 with one, 03 with two, 1F with three, 1B with four) and whose low byte
 * varies, then data bytes one to a word (00F5xx, 08F4xx, 0806xx), any other words, and a last word that is the same
 * for every message of the same shape (1DB82B after every three-word message heard, 19B929 after five-word ones) and never turns up
 * anywhere else in a message (shown as the route word). Over three hours of traffic the first data byte came from about
 * ten values (shown as the type) and the second never changed for a given ID (shown as the device byte).
 * A message from a short frame (lead word ending 1E) has no control word.
 */
export interface FlexnetMessage {
  words: (number | null)[];
  ids: number[];
  control: { code: number; value: number; idsMatch: boolean } | null;
  bytes: number[];
  extra: (number | null)[];
  last: number | null;
}
/** The tags of the words that carry one data byte in their low 8 bits. */
const BYTE_TAGS = [0x00F5, 0x08F4, 0x0806];
const hex6 = (v: number | null) => v === null ? '------' : v.toString(16).toUpperCase().padStart(6, '0');
const hex2 = (v: number) => v.toString(16).toUpperCase().padStart(2, '0');
/** A frame: where it sits in the cycle, how many blocks it ran, its blocks other than idle, and the check counts. */
export interface FlexnetFrame {
  cycle: number; frame: number; fiw: number; blocks: number; idle: number; content: FlexnetBlock[]; okB: number; total: number;
  /** Each block's lead word (slot 0's data word; null when its check failed), in order. */
  leads: (number | null)[];
}

const hex8 = (v: number) => (v >>> 0).toString(16).toUpperCase().padStart(8, '0');

export class FlexnetDecoder {
  private rate = 0; private sps = 0;
  // symbol clock
  private ph = 0; private acc = 0; private nAcc = 0; private prevS = 0;
  // the FM's offset (the carrier's frequency error), followed while searching, held through a frame
  private dc = 0;
  // sync search
  private hi = 0; private mid = 0; private lo = 0;
  private readonly vals = new Float32Array(80); private vW = 0;
  private st = St.SEARCH; private n = 0; private word = 0;
  private inv = false; private dev = 2400;
  private cycle = 0; private frame = 0; private fiw = 0;
  /** The data symbols of the block being read, as the clock sampled them ([0]) and a quarter, half and three
   *  quarters of a symbol later ([1]-[3]): a block whose timing slipped (a sample drop, a slow clock) is read at
   *  the timing its words check best at. */
  private readonly alt = [0, 1, 2, 3].map(() => new Float32Array(BLOCK_SYMS));
  private readonly altAcc = [0, 0, 0, 0]; private readonly altN = [0, 0, 0, 0]; private readonly altK = [0, 0, 0, 0];
  private mag = 0; private blocks = 0; private content: FlexnetBlock[] = []; private idleN = 0; private leads: (number | null)[] = [];
  private okB = 0; private tot = 0;
  /** A short block held back until the next one shows whether the frame went on. */
  private short: { okB: number; slots: FlexnetSlot[] } | null = null;
  /** The message length the frame's header gave (null: no header seen this frame). */
  private declared: number | null = null;
  /** How often each block (its slots' data words) has been heard: the commonest is the idle block. */
  private readonly seen = new Map<string, { n: number; slots: FlexnetSlot[] }>();
  private idle: FlexnetSlot[] | null = null;
  /** Running counts for the tests and the log: frames, frame words that checked, data words checked per phase. */
  readonly stats = { syncs: 0, frames: 0, fiwBad: 0, wordsB: 0, okB: 0, blocks: 0, idle: 0, headers: 0, messages: 0 };

  constructor(private readonly emit: Emit) {}
  reset(): void { this.rate = 0; this.st = St.SEARCH; }
  /** How far the carrier sits from where the channel was tuned, Hz (the discriminator's offset). */
  get offsetHz(): number { return this.dc; }
  /** The channel was moved [hz] toward the carrier: the offset held is that much less. */
  retuned(hz: number): void { this.dc -= hz; }

  /** FM discriminator samples in radians per sample. */
  onFm(xs: Float32Array, n: number, rate: number): void {
    if (rate !== this.rate) { this.rate = rate; this.sps = rate / BAUD; this.ph = 0; this.st = St.SEARCH; this.dc = 0; }
    const toHz = rate / (2 * Math.PI), a = 1 / (0.2 * rate);
    for (let i = 0; i < n; i++) {
      const v = xs[i] * toHz;
      if (this.st === St.SEARCH) this.dc += (v - this.dc) * a;
      const s = v - this.dc, sps = this.sps;   // the symbol length changes inside a frame
      // a crossing belongs at a symbol edge: pull the clock toward it
      if ((s > 0) !== (this.prevS > 0)) { let e = this.ph; if (e > sps / 2) e -= sps; this.ph -= e * 0.1; }
      this.prevS = s;
      if (this.ph > sps * 0.25 && this.ph < sps * 0.75) { this.acc += s; this.nAcc++; }
      this.ph += 1;
      if (this.st === St.DATA) this.later(s, sps);
      if (this.ph >= sps) { this.ph -= sps; const m = this.nAcc ? this.acc / this.nAcc : 0; this.acc = 0; this.nAcc = 0; this.symbol(m); }
    }
  }

  /** The other three timings of a data symbol: each its own mid-symbol window, [o] quarters of a symbol late. */
  private later(s: number, sps: number): void {
    for (let o = 1; o < 4; o++) {
      let p = this.ph - o * sps / 4; if (p < 0) p += sps;
      if (p > sps * 0.25 && p < sps * 0.75) { this.altAcc[o] += s; this.altN[o]++; }
      else if (this.altN[o] && p >= sps * 0.75 && this.altK[o] < BLOCK_SYMS) {
        this.alt[o][this.altK[o]++] = this.altAcc[o] / this.altN[o]; this.altAcc[o] = 0; this.altN[o] = 0;
      }
    }
  }

  private symbol(v: number): void {
    switch (this.st) {
      case St.SEARCH: {
        const b = v > 0 ? 1 : 0;
        this.hi = ((this.hi << 1) | (this.mid >>> 31)) & 0xFFFF;
        this.mid = ((this.mid << 1) | (this.lo >>> 31)) >>> 0;
        this.lo = ((this.lo << 1) | b) >>> 0;
        this.vals[this.vW] = v; this.vW = (this.vW + 1) % 80;
        const e = popcount32(this.hi ^ SYNC_HI) + popcount32(this.mid ^ SYNC_MID) + popcount32(this.lo ^ SYNC_LO);
        if (e <= SYNC_ERRS || 80 - e <= SYNC_ERRS) { this.inv = e > SYNC_ERRS; this.locked(); }
        break;
      }
      case St.FIW: {
        this.word = ((this.word << 1) | (this.bit2(v))) >>> 0;
        if (++this.n === 32) this.readFiw();
        break;
      }
      case St.SYNC2: {
        if (++this.n === SYNC2_SYMS) { this.n = 0; this.st = St.DATA; }
        break;
      }
      case St.DATA: {
        const s = this.inv ? -v : v;
        this.alt[0][this.n++] = v;
        this.mag += Math.abs(s);
        if (this.n === BLOCK_SYMS) { this.n = 0; const m = this.mag / BLOCK_SYMS; this.mag = 0; this.block(m); this.altK.fill(0); }
        break;
      }
    }
  }
  private bit2(v: number): number { return (v > 0) !== this.inv ? 1 : 0; }


  /**
   * The sync word is in. Its 80 symbols are known, so a straight-line fit of what was heard to what was sent gives
   * the deviation and what is left of the offset, which is then held for the frame (the 4-level slicer needs both).
   */
  private locked(): void {
    let sv = 0, ss = 0, ssv = 0;
    for (let k = 0; k < 80; k++) {
      const v = this.vals[(this.vW + k) % 80], bit = 79 - k;
      const one = bit >= 64 ? (SYNC_HI >>> (bit - 64)) & 1 : bit >= 32 ? (SYNC_MID >>> (bit - 32)) & 1 : (SYNC_LO >>> bit) & 1;
      const sgn = (one === 1) !== this.inv ? 1 : -1;
      sv += v; ss += sgn; ssv += sgn * v;
    }
    const den = 80 - ss * ss / 80;
    const dev = den > 0 ? (ssv - ss * sv / 80) / den : 0, off = (sv - dev * ss) / 80;
    this.dev = Math.max(300, dev); this.dc += off;
    this.st = St.FIW; this.n = 0; this.word = 0; this.hi = this.mid = this.lo = 0;
    this.stats.syncs++;
  }

  private readFiw(): void {
    const c = bchCorrect(this.word | 0);
    const f = c === null ? -1 : rev32(c >>> 0) & 0x1FFFFF;
    if (f < 0 || nibbleSum(f) !== 0xF) { this.stats.fiwBad++; this.st = St.SEARCH; return; }
    this.fiw = f; this.cycle = (f >>> 4) & 0xF; this.frame = (f >>> 8) & 0x7F;
    this.blocks = 0; this.content = []; this.idleN = 0; this.leads = []; this.declared = null; this.okB = 0; this.tot = 0; this.short = null;
    this.stats.frames++;
    this.emit({ type: 'sync', protocol: 'FlexNet', rate: '6400' });
    this.st = St.SYNC2; this.n = 0; this.mag = 0; this.altK.fill(0); this.altN.fill(0); this.altAcc.fill(0);
    // the data runs at twice the sync's speed: the clock goes on from where it is, in the shorter symbol
    this.sps = this.rate / DATA_BAUD; if (this.ph >= this.sps) this.ph -= this.sps;
  }

  /**
   * One block of 512 symbols. Each symbol carries two bits; the even symbols' go to phases A (high bit) and B (low
   * bit), the odd symbols' to C and D, each phase 8 words bit-interleaved as FLEX does. Phases B and D carry
   * BCH(32,21) words; A and C do not follow that code, so they are only counted. [mag] is the mean distance of the
   * symbols from the center: four levels a third of the deviation apart average two thirds of it, and a block well
   * under that is the carrier gone (silence decodes as all-zero words, which a check passes).
   */
  private block(mag: number): void {
    // silence decodes as all-zero words, and noise swings well past the outer level
    if (mag < this.dev * 0.35 || mag > this.dev * 1.3) { this.end(); return; }
    let best: number[][] | null = null, bestOk = -1;
    for (let o = 0; o < 4; o++) {
      if (o && this.altK[o] < BLOCK_SYMS - 1) continue;
      const w = this.phases(this.alt[o], o ? this.altK[o] : BLOCK_SYMS);
      let ok = 0; for (const p of [1, 3]) for (const x of w[p]) if (bchCorrect(x | 0) !== null) ok++;
      if (ok > bestOk) { bestOk = ok; best = w; }
      if (ok === 16) break;
    }
    const w = best!;
    // the 16 slots in order: slot j of the even symbols (phases A, B), then of the odd ones (C, D)
    const slots: FlexnetSlot[] = [];
    let okB = 0;
    for (let j = 0; j < 8; j++) for (const [h, l] of [[0, 1], [2, 3]]) {
      const c = bchCorrect(w[l][j] | 0);
      if (c !== null) okB++;
      slots.push({ lo: c === null ? null : rev32(c >>> 0) & 0x1FFFFF, hi: w[h][j] >>> 0 });
    }
    if (okB < BLOCK_MIN_OK) {
      if (this.short || !this.blocks) { this.end(); return; }
      this.short = { okB, slots };
      return;
    }
    if (this.short) { this.count(this.short.okB, this.short.slots); this.short = null; }
    this.count(okB, slots);
    if (this.blocks >= MAX_BLOCKS) this.end();
  }

  /** A block's symbols ([k] of them; a missing last one reads as the center) sliced and dealt into the four phases. */
  private phases(v: Float32Array, k: number): number[][] {
    const t = this.dev * 2 / 3, sl = (x: number) => { const s = this.inv ? -x : x; return s > t ? 3 : s > 0 ? 2 : s > -t ? 1 : 0; };
    const w = [0, 1, 2, 3].map(() => new Array<number>(8).fill(0));
    for (let c = 0; c < BLOCK_SYMS / 2; c++) {
      const e = sl(2 * c < k ? v[2 * c] : 0), o = sl(2 * c + 1 < k ? v[2 * c + 1] : 0), j = c & 7;
      w[0][j] = ((w[0][j] << 1) | (e >> 1)) >>> 0; w[1][j] = ((w[1][j] << 1) | (e & 1)) >>> 0;
      w[2][j] = ((w[2][j] << 1) | (o >> 1)) >>> 0; w[3][j] = ((w[3][j] << 1) | (o & 1)) >>> 0;
    }
    return w;
  }

  /** A block heard: idle, or kept for the frame with how it differs from idle. */
  private count(okB: number, slots: FlexnetSlot[]): void {
    this.stats.wordsB += 16; this.stats.okB += okB; this.stats.blocks++;
    this.okB += okB; this.tot += 16; this.blocks++; this.leads.push(slots[0].lo);
    // a block whose every word checked is counted toward the idle block (a broken copy of it would split the count)
    if (okB === 16) {
      const key = slots.slice(1).map(x => x.lo).join(',');
      const e = this.seen.get(key) ?? { n: 0, slots };
      e.n++; this.seen.set(key, e);
      if (this.seen.size > 64) for (const [k, v] of this.seen) if (v.n < 2) this.seen.delete(k);
      let best: [string, { n: number; slots: FlexnetSlot[] }] | null = null;
      for (const kv of this.seen) if (!best || kv[1].n > best[1].n) best = kv;
      if (best && best[1].n >= 3) this.idle = best[1].slots;
    }
    // a header announces itself: its first word ends DC (DF at the start of the cycle) and gives the message's length
    const h = FlexnetDecoder.headerWord(slots[0].lo);
    if (h && this.blocks === 1) {
      this.declared = h.length;
      this.content.push({ kind: 'header', changed: 16, slots, declared: h.length, cycleStart: h.cycleStart }); this.stats.headers++;
      return;
    }
    // the block after a header holds the message it announced, slot 0 on; the frame's other blocks are filler
    if (this.declared !== null && this.blocks >= 2) {
      const n = this.declared;
      if (n > 0 && this.blocks === 2) {
        const part = slots.slice(0, n);
        this.content.push({ kind: 'message', changed: n, slots: part, msg: FlexnetDecoder.parseMessage(part.map(x => x.lo)) }); this.stats.messages++;
      } else { this.idleN++; this.stats.idle++; }
      return;
    }
    const idle = this.idle;
    if (idle) {
      // a slot differs when its checked word differs from idle's (a slot that failed its check cannot say)
      const diff = slots.map((x, i) => i > 0 && x.lo !== null && idle[i].lo !== null && x.lo !== idle[i].lo);
      const changed = diff.filter(Boolean).length;
      if (changed === 0) { this.idleN++; this.stats.idle++; return; }
      // the message runs from slot 0 to its last changed slot
      let last = 15; while (last > 0 && !diff[last]) last--;
      if (changed >= 14) { this.content.push({ kind: 'header', changed: 16, slots }); this.stats.headers++; return; }
      // a short frame's block opens with its lead word (ending 1E); one that keeps the idle block's lead is the idle
      // block with bit errors, not a message
      const lead = slots[0].lo;
      // a lead lost to bit errors and only a few slots off idle: the idle block, damaged
      if (lead === null && changed <= 3) { this.idleN++; this.stats.idle++; return; }
      if (lead !== null && (lead & 0xFF) === 0x1E) {
        if (idle[0].lo !== null && lead === idle[0].lo) { this.idleN++; this.stats.idle++; return; }
        const part = slots.slice(0, last + 1);
        this.content.push({ kind: 'message', changed: last + 1, slots: part, msg: FlexnetDecoder.parseMessage(part.slice(1).map(x => x.lo), true) }); this.stats.messages++;
        return;
      }
      const part = slots.slice(0, last + 1);
      this.content.push({ kind: 'message', changed: last + 1, slots: part, msg: FlexnetDecoder.parseMessage(part.map(x => x.lo)) }); this.stats.messages++;
    } else this.content.push({ kind: 'block', changed: 16, slots });
  }

  private end(): void {
    this.st = St.SEARCH; this.n = 0; this.short = null; this.sps = this.rate / BAUD;
    if (!this.blocks) return;
    const fr: FlexnetFrame = { cycle: this.cycle, frame: this.frame, fiw: this.fiw, blocks: this.blocks, idle: this.idleN, content: this.content, okB: this.okB, total: this.tot, leads: this.leads };
    this.emit({ type: 'flexnet', frame: fr, line: FlexnetDecoder.line(fr) });
  }

  /**
   * A header block's first word: low byte DC (DF opening the cycle), bits 15-20 clear; bit 13 set when a message
   * follows, and then its length in words is 17 less bits 8-12 (0x2E: 3 words, 0x2C: 5, 0x2A: 7, 0x28: 9, 0x26: 11,
   * 0x2F: 2). Null for any other word.
   */
  static headerWord(w: number | null): { length: number; cycleStart: boolean } | null {
    if (w === null || (w >>> 15) !== 0) return null;
    const lo = w & 0xFF;
    if (lo !== 0xDC && lo !== 0xDF) return null;
    const f = (w >>> 8) & 0x7F;
    return { length: f & 0x20 ? 17 - (f & 0x1F) : 0, cycleStart: lo === 0xDF };
  }
  /** A message's words laid out as IDs, control word, data bytes, other words and its last word (see FlexnetMessage). */
  static parseMessage(words: (number | null)[], short = false): FlexnetMessage {
    const isByte = (w: number | null) => w !== null && BYTE_TAGS.includes(w >>> 8);
    const isControl = (w: number | null) => w !== null && w < 0x2000 && ((w >>> 8) & 3) === 3;
    const m: FlexnetMessage = { words, ids: [], control: null, bytes: [], extra: [], last: null };
    // a long frame's message closes with an ID; a short frame's runs to its data bytes
    const end = short ? words.length : words.length - 1;
    let i = 0;
    while (i < end && !isControl(words[i]) && !isByte(words[i])) { if (words[i] !== null) m.ids.push(words[i]!); i++; }
    if (i < end && isControl(words[i])) {
      const w = words[i]!, code = (w >>> 8) & 0x1F;
      m.control = { code, value: w & 0xFF, idsMatch: code === ((0x0B - 4 * m.ids.length) & 0x1F) };
      i++;
    }
    while (i < end && isByte(words[i])) { m.bytes.push(words[i]! & 0xFF); i++; }
    for (; i < end; i++) m.extra.push(words[i]);
    m.last = !short && words.length > 1 ? words[words.length - 1] : null;
    return m;
  }
  /** A message's fields for a detail panel: what its layout gives, then every word as received. */
  static messageFields(b: FlexnetBlock): { name: string; value: string }[] {
    const m = b.msg, out: { name: string; value: string }[] = [];
    if (m) {
      if (m.ids.length) out.push({ name: 'IDS', value: m.ids.map(hex6).join(' ') });
      if (m.control) out.push({ name: 'CONTROL', value: `${hex2(m.control.code)}:${hex2(m.control.value)} (code, value)${m.control.idsMatch ? '' : ' · its ID count does not match'}` });
      if (m.bytes.length) out.push({ name: 'TYPE', value: hex2(m.bytes[0]!) });
      if (m.bytes.length > 1) out.push({ name: 'DEVICE BYTE', value: hex2(m.bytes[1]!) });
      if (m.bytes.length > 2) out.push({ name: 'DATA', value: m.bytes.slice(2).map(hex2).join(' ') });
      if (m.extra.length) out.push({ name: 'OTHER WORDS', value: m.extra.map(hex6).join(' ') });
      if (m.last !== null) out.push({ name: 'ROUTE WORD', value: hex6(m.last) });
    }
    out.push({ name: 'WORDS', value: b.slots.map(FlexnetDecoder.slotText).join(' ') });
    return out;
  }
  /** A parsed message in one line. */
  static messageText(m: FlexnetMessage): string {
    const parts: string[] = [];
    if (m.ids.length) parts.push(`IDs ${m.ids.map(hex6).join(' ')}`);
    if (m.control) parts.push(`control ${hex2(m.control.code)}:${hex2(m.control.value)}${m.control.idsMatch ? '' : ' (ID count does not match)'}`);
    if (m.bytes.length) parts.push(`type ${hex2(m.bytes[0]!)}`);
    if (m.bytes.length > 1) parts.push(`device ${hex2(m.bytes[1]!)}`);
    if (m.bytes.length > 2) parts.push(`data ${m.bytes.slice(2).map(hex2).join(' ')}`);
    if (m.extra.length) parts.push(`then ${m.extra.map(hex6).join(' ')}`);
    if (m.last !== null) parts.push(`route ${hex6(m.last)}`);
    return parts.join(' · ');
  }

  static where(f: FlexnetFrame): string { return `C${f.cycle}F${String(f.frame).padStart(3, '0')}`; }
  /** A slot as text: its data word, and its high bits after a slash. */
  static slotText(x: FlexnetSlot): string { return `${x.lo === null ? '------' : x.lo.toString(16).toUpperCase().padStart(6, '0')}/${hex8(x.hi)}`; }
  /** What the frame carried, in a few words: idle, or its header and message. */
  static summary(f: FlexnetFrame): string {
    const lead = f.leads[0] === undefined || f.leads[0] === null ? '------' : f.leads[0].toString(16).toUpperCase().padStart(6, '0');
    if (!f.content.length) return `idle · lead ${lead} · ${f.blocks} block${f.blocks === 1 ? '' : 's'}`;
    return f.content.map(b => b.kind === 'header' ? `header${b.declared !== undefined ? (b.declared ? ` (${b.declared}-word message)` : ' (no message)') : ''}${b.cycleStart ? ', cycle start' : ''}` : b.kind === 'message' ? `message of ${b.changed} word${b.changed === 1 ? '' : 's'}` : 'block').join(' · ')
      + ` · ${f.blocks} blocks`;
  }
  static line(f: FlexnetFrame): string {
    const msg = f.content.filter(b => b.kind !== 'header').map(b => b.msg ? FlexnetDecoder.messageText(b.msg) : b.slots.map(FlexnetDecoder.slotText).join(' ')).join(' | ');
    return `FLEXNET ${FlexnetDecoder.where(f)} ${FlexnetDecoder.summary(f)}${msg ? ' · ' + msg : ''}`;
  }
}

// ---- the base stations: find the carriers in 940-941 MHz and follow up to [FN_SLOTS] of them ----

/**
 * Where the base stations were heard: 940-941 MHz and just below it. The same frames go out on several carriers at
 * once with different deviations (2.4, 4.5 and 7.2 kHz outer tone were measured at 940.8625, 940.0756 / 941.12 and
 * 939.81 MHz).
 */
export const FLEXNET_LO = 939_500_000, FLEXNET_HI = 941_250_000;
/** Spans wider than this skip FlexNet: a narrow receiver at the wide rate costs more than the Meters app can spare. */
export const FLEXNET_MAX_RATE = 5_000_000;
const FN_SLOTS = 3;
/** A carrier gets this long to show a FlexNet sync, and is left alone this long after one that never did. */
const FN_TRIAL_MS = 15_000, FN_RETRY_MS = 90_000;
const FN_SURVEY_DB = 8;

interface FnSlot { hz: number; rx: ChannelRx; since: number; lastSync: number; dec: FlexnetDecoder }

/**
 * The FlexNet hunter: a peak-held spectrum of the span finds the carriers inside 939.5-941.25 MHz, and each of the
 * strongest gets its own narrow channel receiver and FlexNet decoder. A carrier that shows no FlexNet sync in
 * [FN_TRIAL_MS] gives its receiver up (other services share the band), and image copies of a stronger carrier
 * (see pagerhunt's imageOf) are skipped.
 */
export class FlexnetHunter {
  centerHz = 0;
  /** Each frame a base station sent, with its carrier frequency and level over the span's noise. */
  onFrame: ((hz: number, f: FlexnetFrame, db: number) => void) | null = null;
  private center = 0; private rate = 0; private started = 0; private lastManage = 0;
  private peak = new Float32Array(0);
  private slots: FnSlot[] = [];
  private readonly tried = new Map<number, number>();
  private readonly re = new Float32Array(1024); private readonly im = new Float32Array(1024);
  private readonly hann = Float32Array.from({ length: 1024 }, (_, k) => 0.5 - 0.5 * Math.cos(2 * Math.PI * k / 1023));
  private dcI = 0; private dcQ = 0;
  private levels = new Map<number, number>();
  clock: () => number = () => performance.now();

  /** Whether the span holds FlexNet's band at a rate it can follow. */
  static covers(centerHz: number, rate: number): boolean {
    return rate <= FLEXNET_MAX_RATE && centerHz - rate * 0.45 < FLEXNET_HI && centerHz + rate * 0.45 > FLEXNET_LO;
  }

  onIq(iq: Int8Array, rate: number): void {
    const t = this.clock();
    if (this.centerHz !== this.center || rate !== this.rate) {
      this.center = this.centerHz; this.rate = rate; this.started = t; this.slots = []; this.tried.clear(); this.peak = new Float32Array(0);
    }
    if (!FlexnetHunter.covers(this.center, rate)) return;
    const n = iq.length >> 1;
    if (n) { let si = 0, sq = 0; for (let k = 0; k < n; k++) { si += iq[2 * k]; sq += iq[2 * k + 1]; } this.dcI += (si / n - this.dcI) * 0.3; this.dcQ += (sq / n - this.dcQ) * 0.3; }
    this.scan(iq);
    for (const s of this.slots) { s.rx.configure(this.center, rate); s.rx.process(iq, this.dcI, this.dcQ); }
    if (t - this.started > 1500 && t - this.lastManage > 500) { this.lastManage = t; this.manage(t); }
  }

  private scan(iq: Int8Array): void {
    const n = iq.length >> 1, re = this.re, im = this.im, hann = this.hann, dcI = this.dcI, dcQ = this.dcQ;
    if (this.peak.length !== 1024) this.peak = new Float32Array(1024).fill(-200);
    for (let start = 0; start + 1024 <= n; start += 8192) {
      for (let k = 0; k < 1024; k++) { re[k] = (iq[2 * (start + k)] - dcI) * hann[k]; im[k] = (iq[2 * (start + k) + 1] - dcQ) * hann[k]; }
      fft(re, im);
      for (let k = 0; k < 1024; k++) {
        const s = (k + 512) % 1024, db = 10 * Math.log10(re[s] * re[s] + im[s] * im[s] + 1e-9);
        this.peak[k] = db > this.peak[k] ? db : this.peak[k] - 0.02;
      }
    }
  }

  /** The carriers in the band, strongest first, image copies marked. */
  carriers(): { hz: number; db: number; image?: number }[] {
    const peak = this.peak, n = peak.length;
    if (!n) return [];
    const floor = Float32Array.from(peak).sort()[n >> 1], bin = this.rate / n, reach = Math.max(1, Math.floor(10_000 / bin));
    const out: { hz: number; db: number; image?: number }[] = [];
    for (let k = 0; k < n; k++) {
      const hz = this.center + (k - n / 2) * bin, p = peak[k];
      if (hz < FLEXNET_LO || hz > FLEXNET_HI || Math.abs(k - n / 2) < 2 || p < floor + FN_SURVEY_DB) continue;
      let top = true;
      for (let j = Math.max(0, k - reach); j <= Math.min(n - 1, k + reach); j++) if (peak[j] > p || (peak[j] === p && j < k)) { top = false; break; }
      if (!top) continue;
      // the middle of the carrier's band (its edges 15 dB down): a 4-level carrier is two humps, and the stronger one is
      // not its center
      let lo = k, hi = k;
      while (lo > 0 && k - lo < 2 * reach && peak[lo - 1] > p - 15) lo--;
      while (hi < n - 1 && hi - k < 2 * reach && peak[hi + 1] > p - 15) hi++;
      out.push({ hz: Math.round((this.center + ((lo + hi) / 2 - n / 2) * bin) / 625) * 625, db: p - floor });
    }
    out.sort((a, b) => b.db - a.db);
    for (const c of out) c.image = imageOf(c, out, this.rate);
    return out;
  }

  /** The survey's level for the carrier nearest [hz] (within a channel), 0 when none is listed. */
  private levelNear(hz: number): number {
    let best = 0, d = 12_500;
    for (const [f, db] of this.levels) if (Math.abs(f - hz) < d) { d = Math.abs(f - hz); best = db; }
    return best;
  }

  private manage(t: number): void {
    const list = this.carriers();
    this.levels = new Map(list.map(c => [c.hz, c.db]));
    // a receiver that never synced in its trial gives way
    this.slots = this.slots.filter(s => {
      if (s.lastSync === 0 && t - s.since > FN_TRIAL_MS) { this.tried.set(s.hz, t); return false; }
      if (s.lastSync > 0 && t - s.lastSync > FN_RETRY_MS) { this.tried.set(s.hz, t); return false; }
      return true;
    });
    for (const c of list) {
      if (this.slots.length >= FN_SLOTS) break;
      // one 12.5 kHz channel holds one carrier (a 4-level carrier can show two humps)
      if (c.image !== undefined || this.slots.some(s => Math.abs(s.hz - c.hz) < 12_500)) continue;
      const when = this.tried.get(c.hz);
      if (when !== undefined && t - when < FN_RETRY_MS) continue;
      this.slots.push(this.slot(c.hz, t));
    }
  }

  private slot(hz: number, t: number): FnSlot {
    const s = { hz, since: t, lastSync: 0 } as FnSlot;
    s.dec = new FlexnetDecoder(m => {
      if (m.type === 'sync') s.lastSync = this.clock();
      else if (m.type === 'flexnet') {
        this.onFrame?.(Math.round((s.hz + s.dec.offsetHz) / 1250) * 1250, m.frame as FlexnetFrame, this.levelNear(s.hz));
        // the survey's estimate can sit on one of a 4-level carrier's humps: between frames the receiver moves onto the
        // carrier its decoder measured (its filters and decoder carry on, the decoder's offset moved the same)
        const off = s.dec.offsetHz;
        if (Math.abs(off) > 1500) { const to = Math.round((s.hz + off) / 625) * 625; s.dec.retuned(to - s.hz); s.hz = to; s.rx.retune(to); }
      }
    });
    // wide enough for the widest carrier (7.2 kHz outer tone); the decoder measures each carrier's deviation from its sync
    s.rx = new ChannelRx(hz, () => {}, [s.dec], 13_000);
    s.rx.configure(this.center, this.rate);
    return s;
  }
}
