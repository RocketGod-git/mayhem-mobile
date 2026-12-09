/**
 * The generator: a frame's bits, edited by hand or field by field, sent back out the way the burst was keyed.
 *
 * The bits are line coded with the burst's own coding and timing into marks and gaps (microseconds, positive
 * high, as a Flipper RAW file holds them), repeated as many times as the burst repeated its frame with the gap it
 * left between them. From there they go to a `.sub` file, to I/Q (synthesize), or to Transmit, which asks its
 * own safety question as always. Nothing here predicts or makes up a rolling code: what is sent is what the
 * person typed.
 *
 * Line codes (h = half a bit, `symUs` for the half-bit codes, a whole bit for NRZ):
 *  - NRZ: each bit a level for one symbol; equal neighbors merge.
 *  - Manchester: 1 is high then low, 0 low then high.
 *  - differential Manchester: a change in the middle of every bit; a 0 also changes at its start.
 *  - biphase mark: a change at the start of every bit; a 1 also changes in its middle. Biphase space: the same
 *    with 0 changing in the middle.
 *  - Miller: a 1 changes in its middle; a 0 changes at its start only after another 0.
 *  - PWM: each bit a mark (long for 1, short for 0) then a gap filling the bit's period.
 *  - PPM: each bit a short mark then a gap (long for 1, short for 0), and a closing mark.
 * The line starts low (Miller: high, so the first mark starts a bit), and a leading or trailing gap is dropped.
 *
 * Twin of core/analyzer/Generate.kt and Generate.swift.
 */

import type { Coding } from './demod.js';

export interface GenTiming {
  /** The symbol (NRZ: a bit; the half-bit codes: half a bit), µs. */
  symUs: number;
  /** PWM: the short and long marks and the bit period; PPM: the mark and the short and long gaps. */
  markShort: number; markLong: number; period: number;
  spaceShort: number; spaceLong: number;
  /** Times the frame is sent, and the gap between, µs. */
  repeats: number;
  gapUs: number;
  /**
   * The gap is the burst's own (measured between its frames): sent exactly, so the copies sit as far apart as on the
   * air and read as one burst again. Otherwise (a guess) it is kept at least 21 symbols, so frames never merge.
   */
  gapExact?: boolean;
}

/** The quiet between the frames the generator sends, µs (see GenTiming.gapExact). Twin of Generate.kt. */
export const genGapUs = (t: GenTiming): number => (t.gapExact ? t.gapUs : Math.max(t.gapUs, 21 * Math.max(t.symUs, t.period || 0, t.spaceLong || 0)));

/** The same for 4FSK and phase keying (synthIq), whose symbol is the only timing. */
export const genGapIqUs = (symUs: number, gapUs: number, gapExact = false): number => (gapExact ? gapUs : Math.max(gapUs, 21 * symUs));

/** Levels (true high) of `n` half bits each, from bits. */
function halves(bits: string, coding: Coding): boolean[] {
  const out: boolean[] = [];
  // Miller's two phases read equally well, so its reader takes the first mark as the start of a bit: the line is
  // taken to have been high before it, so the first bit starts high
  let lvl = coding === 'Miller';
  const put = (v: boolean) => { out.push(v); lvl = v; };
  let prev0 = false;
  for (let i = 0; i < bits.length; i++) {
    const one = bits[i] === '1';
    switch (coding) {
      case 'Manchester': put(one); put(!one); break;
      case 'DiffManchester': { const a = one ? lvl : !lvl; put(a); put(!a); break; }
      case 'BiphaseMark': { const a = !lvl; put(a); put(one ? !a : a); break; }
      case 'BiphaseSpace': { const a = !lvl; put(a); put(one ? a : !a); break; }
      case 'Miller': {
        const a = !one && prev0 ? !lvl : lvl;
        put(a); put(one ? !a : a);
        prev0 = !one;
        break;
      }
      default: put(one);
    }
  }
  return out;
}

/** One frame's bits as signed microseconds (positive high), starting on its first mark. */
export function encodeFrame(bits: string, coding: Coding, t: GenTiming): number[] {
  const out: number[] = [];
  const add = (hi: boolean, us: number) => {
    const v = Math.max(1, Math.round(us));
    const last = out[out.length - 1];
    if (last !== undefined && (last > 0) === hi) out[out.length - 1] += hi ? v : -v; else out.push(hi ? v : -v);
  };
  if (coding === 'PWM') {
    for (const b of bits) { const m = b === '1' ? t.markLong : t.markShort; add(true, m); add(false, Math.max(1, t.period - m)); }
  } else if (coding === 'PPM') {
    for (const b of bits) { add(true, t.markShort); add(false, b === '1' ? t.spaceLong : t.spaceShort); }
    add(true, t.markShort);
  } else {
    for (const h of halves(bits, coding)) add(h, t.symUs);
  }
  while (out.length && out[0] < 0) out.shift();
  while (out.length && out[out.length - 1] < 0) out.pop();
  return out;
}

/** The frame sent `repeats` times with genGapUs(t) of quiet between. */
export function encodeBurst(bits: string, coding: Coding, t: GenTiming): number[] {
  const one = encodeFrame(bits, coding, t);
  const gap = genGapUs(t);
  const out: number[] = [];
  for (let r = 0; r < Math.max(1, t.repeats); r++) {
    if (r) out.push(-Math.round(gap));
    out.push(...one);
  }
  return out;
}

/** Bits with `value` (hex, or binary when it is only 0s and 1s and as long as the field) written into [from, to). */
export function setField(bits: string, from: number, to: number, value: string): string | null {
  const w = to - from;
  if (from < 0 || to > bits.length || w <= 0) return null;
  const v = value.trim().replace(/\s+/g, '');
  let b: string;
  if (/^[01]+$/.test(v) && v.length === w) b = v;
  else if (/^(0x)?[0-9a-f]+$/i.test(v)) {
    b = '';
    for (const c of v.replace(/^0x/i, '')) b += parseInt(c, 16).toString(2).padStart(4, '0');
    // a hex value is right-aligned in the field: extra leading digits must be zero, short values padded
    if (b.length > w) { if (/1/.test(b.slice(0, b.length - w))) return null; b = b.slice(b.length - w); }
    b = b.padStart(w, '0');
  } else return null;
  return bits.slice(0, from) + b + bits.slice(to);
}

/** The generator's I/Q sample rate and quiet lead, as `synthesize` makes them. */
export const GEN_RATE = 1_000_000;

/**
 * 4FSK and phase-keyed frames straight to I/Q (signed bytes at 1 Msps): a Flipper `.sub` and Transmit's replay only
 * key a carrier on and off or between two tones, so these go out as I/Q only. 0.1 s of quiet either side, the frame
 * sent `repeats` times with `gapUs` of quiet between, at amplitude 100 over noise of ±1 (four close tones need a
 * cleaner line than `synthesize`'s ±3 under 60), around +100 kHz as `synthesize` does.
 *  - 4FSK: each pair of bits a symbol of `symUs` on one of four tones, 00 01 10 11 low to high, the tones `tonesHz`
 *    from the reading (offsets from the burst's center), centered on +100 kHz.
 *  - BPSK: each bit a symbol of `symUs`, 1 at phase 0 and 0 at phase pi, on a carrier at +100 kHz.
 *  - DBPSK: each bit flips the phase (1) or holds it (0), after a first reference symbol.
 */
export function synthIq(bits: string, mod: '4FSK' | 'BPSK' | 'DBPSK', t: { symUs: number; repeats: number; gapUs: number; tonesHz?: number[]; gapExact?: boolean }): Int8Array {
  const rate = GEN_RATE, sym = Math.max(1, Math.round(t.symUs * rate / 1e6));
  const out: number[] = [];
  let seed = 7, ph = 0;
  const noise = () => { seed = (seed * 1103515245 + 12345) >>> 0; return ((seed >>> 16) % 3) - 1; };
  const put = (amp: number, hz: number, phase: number) => {
    ph += 2 * Math.PI * hz / rate;
    if (ph > Math.PI) ph -= 2 * Math.PI;
    out.push(Math.max(-128, Math.min(127, Math.round(amp * Math.cos(ph + phase)) + noise())), Math.max(-128, Math.min(127, Math.round(amp * Math.sin(ph + phase)) + noise())));
  };
  const quiet = (us: number) => { for (let i = 0; i < Math.round(us * rate / 1e6); i++) put(0, 0, 0); };
  const tones = t.tonesHz && t.tonesHz.length === 4 ? t.tonesHz : [-45_000, -15_000, 15_000, 45_000];
  const mid = (tones[0] + tones[3]) / 2;
  quiet(100_000);
  for (let r = 0; r < Math.max(1, t.repeats); r++) {
    if (r) quiet(genGapIqUs(t.symUs, t.gapUs, t.gapExact));
    if (mod === '4FSK') {
      for (let i = 0; i + 1 < bits.length; i += 2) { const f = 100_000 + tones[parseInt(bits.slice(i, i + 2), 2)] - mid; for (let k = 0; k < sym; k++) put(100, f, 0); }
    } else {
      let s = 1;
      const syms = mod === 'BPSK' ? bits : '1' + [...bits].map(b => (s ^= b === '1' ? 1 : 0, s ? '1' : '0')).join('');
      for (const c of syms) for (let k = 0; k < sym; k++) put(100, 100_000, c === '1' ? 0 : Math.PI);
    }
  }
  quiet(100_000);
  return Int8Array.from(out);
}
