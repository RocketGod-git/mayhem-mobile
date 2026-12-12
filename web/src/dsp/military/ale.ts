/**
 * 2G ALE (MIL-STD-188-141, Appendix A): the words, their coding, and calls put together from them. Our own
 * implementation from the published format, no DOM and no DSP.
 *
 * Air format. Eight tones, 750 to 2500 Hz in 250 Hz steps, one every 8 ms (125 baud), three bits a tone, Gray coded
 * (750 Hz 000, 1000 001, 1250 011, 1500 010, 1750 110, 2000 111, 2250 101, 2500 100). A word is 24 bits: a 3-bit
 * preamble (DATA 0, THRU 1, TO 2, TWAS 3, FROM 4, TIS 5, CMD 6, REP 7) and three 7-bit characters. Each 12-bit half is
 * coded with the extended Golay (24,12) code (generator 0xAE3, the overall parity in the lowest bit); the second
 * half's 12 check bits are sent inverted. The two codewords are interleaved bit by bit (A first, most significant bit
 * first), a stuff bit follows (49 bits), and the 49 bits are sent three times running: 147 bits, 49 tones, 392 ms.
 * The receiver votes each bit over its three copies and corrects up to three errors in each half.
 *
 * Calls. An address is one word (TO, TIS, TWAS, FROM, THRU) and up to four more continuing it (DATA, REP, DATA...), three
 * characters each, '@' filling the last. A scanning call repeats `TO <them>` for seconds; the call ends with
 * `TIS <me>` (accepting calls) or `TWAS <me>` (not). A sounding is TIS or TWAS alone. CMD starts a command or, in
 * printable characters, a short text message (AMD) continued in DATA and REP words. Words protected (link protection)
 * or damaged beyond repair are kept and counted as unreadable, never dropped silently.
 */

export const ALE_BAUD = 125;
/** The tones (Hz above the suppressed carrier), lowest first. */
export const ALE_TONES = [750, 1000, 1250, 1500, 1750, 2000, 2250, 2500];
/** The tribit each tone carries (Gray coded), and the tone for each tribit. */
export const ALE_TONE_BITS = [0, 1, 3, 2, 6, 7, 5, 4];
export const ALE_BITS_TONE = ALE_TONE_BITS.reduce((a, b, i) => { a[b] = i; return a; }, [0, 0, 0, 0, 0, 0, 0, 0]);
/** The middle of the tones above the carrier: a USB channel's ALE energy is centered here (Hz). */
export const ALE_MID_HZ = 1_625;
/** Bits in one copy of a coded word (48 and the stuff bit), symbols in a whole word (three copies). */
export const ALE_COPY_BITS = 49, ALE_WORD_SYMS = 49;
/** One word on the air (ms): 49 tones of 8 ms. A word's time is when it ended. */
export const ALE_WORD_MS = 392;

export type AlePre = 'DATA' | 'THRU' | 'TO' | 'TWAS' | 'FROM' | 'TIS' | 'CMD' | 'REP';
export const ALE_PRE: AlePre[] = ['DATA', 'THRU', 'TO', 'TWAS', 'FROM', 'TIS', 'CMD', 'REP'];
export const alePreCode = (p: AlePre) => ALE_PRE.indexOf(p);

// ---- Golay (24,12)
const GOLAY_G = 0xAE3;
const popcount = (x: number) => { let n = 0; while (x) { n += x & 1; x >>>= 1; } return n; };
/** The 12 check bits of a 12-bit word: the (23,12) remainder and the overall parity. */
function checkBits(d: number): number {
  let r = d << 11;
  for (let i = 22; i >= 11; i--) if ((r >> i) & 1) r ^= GOLAY_G << (i - 11);
  const c = r & 0x7ff;
  return (c << 1) | ((popcount(d) + popcount(c)) & 1);
}
const CHECK = new Uint16Array(4096);
for (let d = 0; d < 4096; d++) CHECK[d] = checkBits(d);
/** Syndrome to error pattern (weight 0 to 3), -1 for a syndrome no such pattern makes (four errors: detected). */
const SYN = new Int32Array(4096).fill(-1);
{
  const syn = (e: number) => (e & 0xfff) ^ CHECK[e >>> 12];
  SYN[0] = 0;
  for (let a = 0; a < 24; a++) {
    SYN[syn(1 << a)] = 1 << a;
    for (let b = a + 1; b < 24; b++) {
      SYN[syn((1 << a) | (1 << b))] = (1 << a) | (1 << b);
      for (let c = b + 1; c < 24; c++) { const e = (1 << a) | (1 << b) | (1 << c); SYN[syn(e)] = e; }
    }
  }
}
/** A 12-bit word coded: data in the top 12 bits, check bits below. */
export const golayEncode = (d: number) => ((d & 0xfff) << 12) | CHECK[d & 0xfff];
/** A 24-bit codeword corrected: the data and how many bits were wrong (4: too many to correct, data as received). */
export function golayDecode(c: number): { data: number; errors: number } {
  const e = SYN[(c & 0xfff) ^ CHECK[(c >>> 12) & 0xfff]];
  if (e < 0) return { data: (c >>> 12) & 0xfff, errors: 4 };
  return { data: ((c ^ e) >>> 12) & 0xfff, errors: popcount(e) };
}

// ---- words
/** A word from its preamble and three characters (7-bit codes). */
export function aleWord(pre: AlePre, text: string): number {
  const c = (i: number) => (text.charCodeAt(i) || 0x40) & 0x7f;
  return ((alePreCode(pre) << 21) | (c(0) << 14) | (c(1) << 7) | c(2)) >>> 0;
}
/** One copy of a word on the air: the two codewords interleaved, A first, and the stuff bit (49 bits). */
export function aleCopyBits(word: number, stuff = 0): number[] {
  const a = golayEncode(word >>> 12), b = golayEncode(word & 0xfff) ^ 0xfff, out: number[] = [];
  for (let i = 23; i >= 0; i--) out.push((a >>> i) & 1, (b >>> i) & 1);
  out.push(stuff & 1);
  return out;
}
/** A word's 49 tones (indexes into [ALE_TONES]): three copies, three bits a tone, first bit most significant. */
export function aleWordTones(word: number): number[] {
  const one = aleCopyBits(word), bits = [...one, ...one, ...one], out: number[] = [];
  for (let i = 0; i < bits.length; i += 3) out.push(ALE_BITS_TONE[(bits[i] << 2) | (bits[i + 1] << 1) | bits[i + 2]]);
  return out;
}

/** A word read back: the 24 bits, the copies that disagreed (of 48) and the bits corrected (the worse half). */
export interface AleRead { word: number; bad: number; errors: number }
/** The last 147 bits (three copies, oldest first) voted and corrected. [bits] is read from [at] on, wrapping at its length. */
export function aleReadBits(bits: Uint8Array, at = 0): AleRead {
  const L = bits.length, g = (i: number) => bits[(at + i) % L];
  let a = 0, b = 0, bad = 0;
  for (let i = 0; i < 48; i++) {
    const s = g(i) + g(i + ALE_COPY_BITS) + g(i + 2 * ALE_COPY_BITS);
    if (s === 1 || s === 2) bad++;
    const v = s >= 2 ? 1 : 0;
    if (i & 1) b = (b << 1) | v; else a = (a << 1) | v;
  }
  const da = golayDecode(a), db = golayDecode(b ^ 0xfff);
  return { word: ((da.data << 12) | db.data) >>> 0, bad, errors: Math.max(da.errors, db.errors) };
}

/** The preamble and the three characters of a word. */
export function aleFields(word: number): { pre: AlePre; codes: number[]; text: string } {
  const codes = [(word >>> 14) & 0x7f, (word >>> 7) & 0x7f, word & 0x7f];
  return { pre: ALE_PRE[(word >>> 21) & 7], codes, text: String.fromCharCode(...codes) };
}
/** The address characters (the basic 38: A to Z, 0 to 9, @ and ?). */
export const aleBasic = (c: number) => (c >= 0x41 && c <= 0x5a) || (c >= 0x30 && c <= 0x39) || c === 0x40 || c === 0x3f;
/** The message characters (the expanded 64: space to underscore). */
export const aleExpanded = (c: number) => c >= 0x20 && c <= 0x5f;
/** Whether a word's characters are what its preamble carries: an address in the basic 38, DATA and REP in the
 *  expanded 64, a CMD anything (commands are binary). */
export function aleReadable(word: number): boolean {
  const f = aleFields(word);
  if (f.pre === 'CMD') return true;
  if (f.pre === 'DATA' || f.pre === 'REP') return f.codes.every(aleExpanded);
  return f.codes.every(aleBasic);
}

/** The words of an address after its first word's preamble: TO ABC, DATA DEF, REP GHI... ('@' fills the end). */
export function aleAddressWords(first: AlePre, addr: string): number[] {
  const s = addr.toUpperCase(), n = Math.max(1, Math.ceil(s.length / 3)), out: number[] = [];
  for (let i = 0; i < n; i++) out.push(aleWord(i === 0 ? first : i % 2 ? 'DATA' : 'REP', s.slice(3 * i, 3 * i + 3).padEnd(3, '@')));
  return out;
}

// ---- calls
/** A word as the receiver hands it on: when, on what dial frequency, and whether it read clean. */
export interface AleWordIn { ms: number; word: number; ok: boolean; bad?: number; errors?: number }
export interface AleCall {
  id: number; hz: number; startMs: number; endMs: number; live: boolean;
  /** The stations called (TO), the calling station (TIS or TWAS, or FROM) and how it signed. */
  to: string[]; from: string; sign: '' | 'TIS' | 'TWAS' | 'FROM';
  /** A net or relay named in THRU. */
  thru: string;
  /** Text messages (AMD) and other commands (their codes in hex, as nothing more is known of them here). */
  msgs: string[]; cmds: string[];
  /** Words read clean, and words that were protected or too damaged to read. */
  words: number; unreadable: number;
}
/** What a call was: a call to someone, a sounding (a station announcing itself), or only unreadable words. */
export function aleKind(c: Pick<AleCall, 'to' | 'from' | 'words' | 'unreadable' | 'msgs'>): 'CALL' | 'SOUNDING' | 'MESSAGE' | 'UNREADABLE' {
  if (c.to.length) return 'CALL';
  if (c.from) return 'SOUNDING';
  if (c.msgs.length) return 'MESSAGE';
  return 'UNREADABLE';
}
const trimFill = (s: string) => s.replace(/@+$/, '').replace(/^@+/, '');
const printable = (codes: number[]) => codes.every(aleExpanded);
const hex = (codes: number[]) => codes.map(c => c.toString(16).padStart(2, '0')).join('').toUpperCase();

/**
 * Puts one channel's words together into calls. Words come in order; [end] closes the call (the burst is over).
 * A new call starts when a TO follows a TIS or TWAS (the next station's call on the same channel).
 */
export class AleAssembler {
  call: AleCall | null = null;
  private sec: { pre: AlePre; text: string; codes: number[] } | null = null;
  constructor(public hz: number, private readonly done: (c: AleCall) => void, private nextId: () => number) {}

  push(w: AleWordIn): void {
    if (!w.ok) { this.open(w.ms).unreadable++; this.close(); this.call!.endMs = w.ms; return; }
    const f = aleFields(w.word);
    // a TO after the caller signed (TIS or TWAS) is the next call on the channel
    if (f.pre === 'TO' && this.call && ((this.call.sign && this.call.sign !== 'FROM') || this.sec?.pre === 'TIS' || this.sec?.pre === 'TWAS')) this.end(w.ms);
    const c = this.open(w.ms);
    c.words++; c.endMs = w.ms;
    if (f.pre === 'DATA' || f.pre === 'REP') {
      if (this.sec) { this.sec.text += f.text; this.sec.codes.push(...f.codes); }
      else if (printable(f.codes)) this.sec = { pre: 'CMD', text: f.text, codes: [...f.codes] };
      else c.unreadable++;
      return;
    }
    this.close();
    this.sec = { pre: f.pre, text: f.text, codes: [...f.codes] };
  }
  /** The address or message being read now goes into the call. */
  private close(): void {
    const s = this.sec, c = this.call; this.sec = null;
    if (!s || !c) return;
    const a = trimFill(s.text);
    switch (s.pre) {
      case 'TO': if (a && !c.to.includes(a)) c.to.push(a); break;
      case 'TIS': case 'TWAS': c.from = a; c.sign = s.pre; break;
      case 'FROM': if (!c.from) { c.from = a; c.sign = 'FROM'; } break;
      case 'THRU': c.thru = a; break;
      case 'CMD': {
        if (printable(s.codes)) { const t = s.text.trimEnd(); if (t && !c.msgs.includes(t)) c.msgs.push(t); }
        else { const h = hex(s.codes); if (!c.cmds.includes(h)) c.cmds.push(h); }
        break;
      }
      default: break;
    }
  }
  private open(ms: number): AleCall {
    return this.call ??= { id: this.nextId(), hz: this.hz, startMs: ms - ALE_WORD_MS, endMs: ms, live: true, to: [], from: '', sign: '', thru: '', msgs: [], cmds: [], words: 0, unreadable: 0 };
  }
  /** The burst ended: the call is finished. */
  end(ms?: number): void {
    this.close();
    const c = this.call; this.call = null;
    if (!c) return;
    c.live = false; if (ms !== undefined && ms > c.endMs && !c.words && !c.unreadable) c.endMs = ms;
    this.done(c);
  }
  /** The call being read now, its address so far included (for the live list). */
  peek(): AleCall | null {
    if (!this.call) return null;
    const c: AleCall = { ...this.call, to: [...this.call.to], msgs: [...this.call.msgs], cmds: [...this.call.cmds] };
    const s = this.sec;
    if (s) { const a = trimFill(s.text); if (s.pre === 'TO' && a && !c.to.includes(a)) c.to.push(a); else if ((s.pre === 'TIS' || s.pre === 'TWAS') && a) { c.from = a; c.sign = s.pre; } }
    return c;
  }
}
