/**
 * A burst as an rtl_433 flex decoder line: `-X "n=name,m=OOK_PWM,s=…,l=…,r=…,g=…,t=…"`, ready to paste after
 * `rtl_433` so the same device decodes there from then on.
 *
 * Written from the flex option meanings rtl_433 documents (all times in microseconds):
 *  - m: the modulation and coding. OOK_PCM / FSK_PCM a level per bit (NRZ), OOK_PWM / FSK_PWM the width of each
 *    pulse, OOK_PPM the width of each gap, OOK_MC_ZEROBIT / FSK_MC_ZEROBIT Manchester, OOK_DMC differential
 *    Manchester;
 *  - s, l: the short and the long element (PWM the two pulse widths, PPM the two gap widths, PCM the bit for both,
 *    Manchester the half bit and the bit, differential Manchester the same);
 *  - g: the gap limit, a gap longer than this ends a row (one repeat), so it sits above every gap inside a frame;
 *  - r: the reset limit, a gap longer than this ends the whole message, so it sits above the gap between repeats;
 *  - t: the tolerance on s and l.
 * ASK is read by rtl_433 from the envelope as on-off keying, so it gets the OOK names. Miller, biphase, 4-FSK and
 * PSK have no flex equivalent: no line for those.
 *
 * Twin of core/analyzer/Flex.kt and Flex.swift.
 */

import type { Analysis } from './demod.js';
import { pulseTable } from './measure.js';

/** The timings of a burst, µs, measured edge to edge. */
export interface Timing {
  symUs: number;
  markShort: number; markLong: number;
  spaceShort: number; spaceLong: number;
  /** The longest gap inside a frame, and the shortest gap between two frames (0 with one frame). */
  inGapMax: number;
  frameGap: number;
  frames: number;
}

/** The timings flex and the generator need, from a reading. */
export function timingOf(a: Analysis, rate: number, env: Int16Array | null = null): Timing {
  const t = pulseTable(a, rate, env);
  const ms = t.marks, ss = t.spaces;
  const usPer = 1e6 / rate;
  const markShort = ms.length ? ms[0].mean : a.symUs, markLong = ms.length ? ms[ms.length - 1].mean : a.symUs;
  const spaceShort = ss.length ? ss[0].mean : a.symUs, spaceLong = ss.length ? ss[ss.length - 1].mean : a.symUs;
  let inGapMax = 0;
  for (const p of t.pulses) if (!p.hi) inGapMax = Math.max(inGapMax, p.us);
  let frameGap = 0;
  for (let i = 1; i < a.frames.length; i++) {
    const g = (a.frames[i].start - a.frames[i - 1].end) * usPer;
    if (g > 0 && (!frameGap || g < frameGap)) frameGap = g;
  }
  return { symUs: a.symUs, markShort, markLong, spaceShort, spaceLong, inGapMax, frameGap, frames: a.frames.length };
}

/** The flex modulation name for a reading, or null when flex has none. */
export function flexMod(a: Analysis): string | null {
  const fsk = a.mod === 'FSK';
  if (a.mod !== 'OOK' && a.mod !== 'ASK' && !fsk) return null;
  switch (a.coding) {
    case 'NRZ': return fsk ? 'FSK_PCM' : 'OOK_PCM';
    case 'PWM': return fsk ? 'FSK_PWM' : 'OOK_PWM';
    case 'PPM': return fsk ? null : 'OOK_PPM';
    case 'Manchester': return fsk ? 'FSK_MC_ZEROBIT' : 'OOK_MC_ZEROBIT';
    case 'DiffManchester': return fsk ? null : 'OOK_DMC';
    default: return null;
  }
}

/**
 * The flex line, or null. s and l per the modulation (above); g is 1.5 times the longest gap inside a frame, kept
 * under the gap between repeats when there are repeats; r is 1.5 times the gap between repeats, or with one frame
 * 4 times the longest gap inside it (at least twice g); t is a fifth of s. Every value is whole microseconds.
 */
export function flexSpec(a: Analysis, rate: number, name = 'analyzer', env: Int16Array | null = null): string | null {
  const m = flexMod(a);
  if (!m || !a.frames.length || !(a.symUs > 0)) return null;
  const tm = timingOf(a, rate, env);
  let s: number, l: number;
  if (a.coding === 'PWM') { s = tm.markShort; l = tm.markLong; }
  else if (a.coding === 'PPM') { s = tm.spaceShort; l = tm.spaceLong; }
  else if (a.coding === 'NRZ') { s = l = a.symUs; }
  else { s = a.symUs; l = 2 * a.symUs; }
  const inGap = Math.max(tm.inGapMax, a.coding === 'NRZ' ? a.symUs : l);
  let g = inGap * 1.5;
  if (tm.frameGap) g = Math.min(g, (inGap + tm.frameGap) / 2);
  const r = tm.frameGap ? Math.max(tm.frameGap * 1.5, g * 2) : Math.max(inGap * 4, g * 2);
  const t = Math.max(1, s * 0.2);
  const n = name.replace(/[^A-Za-z0-9_-]+/g, '_').replace(/^_+|_+$/g, '') || 'analyzer';
  const v = (x: number) => Math.max(1, Math.round(x));
  return `-X "n=${n},m=${m},s=${v(s)},l=${v(l)},r=${v(r)},g=${v(g)},t=${v(t)}"`;
}
