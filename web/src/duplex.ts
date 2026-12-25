import { fft } from './fft.js';
import { blockedBand } from './tx-bands.js';

/**
 * The network analyzer a full-duplex radio makes possible: the transmitter puts out one tone, both LOs step across a
 * band together, and the receiver measures that same tone at every step. What sits between TX and RX is what gets
 * measured:
 * - THRU: a cable, filter, attenuator or amplifier from TX to RX. The trace is its gain (S21), after a CAL with a
 *   plain cable in its place.
 * - REFLECT: a return-loss bridge (or a directional coupler) between the ports and an antenna. The trace is the
 *   return loss, and from it the SWR, after a CAL with the bridge's test port open.
 * - LOOP: the chip's own digital loopback, nothing on the air: proves the path end to end, flat by construction.
 *
 * The tone is a CW carrier [TONE_OFFSET] above both LOs, so it stays clear of the DC leak, and the transmitter and
 * receiver share one sample clock, so it lands exactly in one Goertzel bin.
 */

export type DuplexMode = 'thru' | 'reflect' | 'loop' | 'motion';

/** Where the tone sits above the LOs (the transmit generators' digital offset). */
export const TONE_OFFSET = 100_000;
/** The receive rate a sweep runs at: above the AD936x's 2.083 Msps floor, so no decimation, and light enough on
 *  USB 2.0 that transmit and receive both flow whole. */
export const SWEEP_RATE = 2_500_000;

export interface SweepPoint { hz: number; db: number }

/** What the radio offers a sweep (a PlutoSdr). */
export interface SweepRadio {
  readonly blocksOut: number;
  tuneBoth(hz: number): Promise<number>;
}

/**
 * Tone power in dB full scale over [n] complex samples of a signed eight-bit I/Q block, at [hz] off center: a
 * Goertzel on I and Q together (one complex bin), so a tone above center and its image below read apart.
 */
export function tonePowerDb(b: Int8Array, rate: number, hz: number, n = b.length >> 1): number {
  const w = -2 * Math.PI * hz / rate;
  let re = 0, im = 0, cr = 1, ci = 0;
  const sr = Math.cos(w), si = Math.sin(w);
  const N = Math.min(n, b.length >> 1);
  for (let k = 0; k < N; k++) {
    const x = b[2 * k], y = b[2 * k + 1];
    re += x * cr - y * ci; im += x * ci + y * cr;
    const t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t;
    if ((k & 1023) === 1023) { const m = Math.hypot(cr, ci); cr /= m; ci /= m; }   // keep the rotor on the unit circle
  }
  const a = Math.hypot(re, im) / (N * 127);
  return 20 * Math.log10(Math.max(a, 1e-9));
}

/** Points [start] to [stop] Hz inclusive. */
export function sweepFreqs(start: number, stop: number, points: number): number[] {
  const n = Math.max(2, Math.round(points));
  return Array.from({ length: n }, (_, i) => Math.round(start + (stop - start) * i / (n - 1)));
}

/** A test for the steps a sweep leaves out: those whose tone lands in a protected band, unless they are allowed. */
export function sweepSkip(allowProtected: () => boolean): (hz: number) => boolean {
  return (hz) => !allowProtected() && blockedBand(hz + TONE_OFFSET) !== null;
}

/** Where a sweep starts its tone: the first step it does not leave out, or null when it leaves out every step. */
export function sweepStart(freqs: number[], skip: (hz: number) => boolean): number | null {
  return freqs.find(f => !skip(f)) ?? null;
}

/** The line that says which steps a sweep leaves out, by the protected bands their tones land in ('' for none). */
export function leftOutNote(left: number[]): string {
  if (!left.length) return '';
  const names = [...new Set(left.map(hz => blockedBand(hz + TONE_OFFSET)?.name ?? ''))].filter(Boolean);
  const named = names.length > 3 ? `${names.slice(0, 3).join(', ')} and ${names.length - 3} more` : names.join(', ');
  return `${left.length === 1 ? '1 step in a protected band' : `${left.length} steps in protected bands`} left out (${named}). Allow protected bands in Settings to include them.`;
}

/** Return loss (positive dB) to SWR. */
export function swrFromRl(rlDb: number): number {
  const g = Math.pow(10, -Math.abs(rlDb) / 20);
  return g >= 0.999 ? Infinity : (1 + g) / (1 - g);
}

/**
 * Runs one sweep: for each frequency, both LOs there, then the tone measured over a block sampled wholly after the
 * move. [feed] is called by the page with every receive block.
 */
export class NetSweep {
  points: SweepPoint[] = [];
  /** The indexes the last run left out. */
  skipped: number[] = [];
  running = false;
  private stopFlag = false;
  private waitFor = 0;
  private got: ((db: number) => void) | null = null;
  private acc: number[] = [];

  constructor(private radio: SweepRadio, private rate: number, private settleBlocks = 3, private average = 2) {}

  /** Every receive block, from the page's IQ tap. */
  feed(b: Int8Array): void {
    if (!this.got || this.radio.blocksOut <= this.waitFor) return;
    this.acc.push(tonePowerDb(b, this.rate, TONE_OFFSET, Math.min(b.length >> 1, 16_384)));
    if (this.acc.length >= this.average) {
      const lin = this.acc.reduce((s, d) => s + Math.pow(10, d / 10), 0) / this.acc.length;
      const g = this.got; this.got = null; this.acc = [];
      g(10 * Math.log10(lin));
    }
  }

  stop(): void { this.stopFlag = true; const g = this.got; this.got = null; g?.(NaN); }

  /** [skip]: steps not to tune or measure. Each still gets a point with no value, so a whole sweep has one per step. */
  async run(freqs: number[], onPoint: (p: SweepPoint, i: number) => void, skip?: (hz: number) => boolean): Promise<SweepPoint[]> {
    this.running = true; this.stopFlag = false; this.points = []; this.skipped = [];
    let tuned = 0;
    try {
      for (let i = 0; i < freqs.length && !this.stopFlag; i++) {
        if (skip?.(freqs[i])) {
          const p = { hz: freqs[i], db: NaN };
          this.points.push(p); this.skipped.push(i);
          onPoint(p, i);
          continue;
        }
        const mark = await this.radio.tuneBoth(freqs[i]);
        // the first step also waits out the transmitter starting (its buffers on their way, about 0.2 s)
        this.waitFor = mark + this.settleBlocks + (tuned++ === 0 ? 10 : 0);
        this.acc = [];
        const db = await new Promise<number>((res) => {
          this.got = res;
          setTimeout(() => { if (this.got === res) { this.got = null; res(NaN); } }, 3000);
        });
        if (this.stopFlag) break;
        const p = { hz: freqs[i], db };
        this.points.push(p);
        onPoint(p, i);
      }
    } finally { this.running = false; }
    return this.points;
  }
}

/**
 * MOTION: a CW Doppler radar. The transmitter holds one tone; the receiver hears it straight across the board (the
 * leak) plus every echo off what is in front of the antennas. Both LOs lock to one reference, so the leak and the
 * echoes off still things sit still in phase; anything moving turns its echo's phase, at its Doppler frequency
 * (2 v / wavelength). The tone is mixed to zero and averaged down to [OUT_RATE] complex samples a second; the still
 * part (a slow average) is taken out, and what is left is motion: its trail is the orb, its spectrum the micro-Doppler.
 */
export class DopplerRadar {
  static readonly OUT_RATE = 1000;
  /** The Doppler window: 512 samples at 1 kHz, about 2 Hz apart resolved (0.27 mph at 2450 MHz). */
  static readonly WIN = 512;
  /** The spectrum's length: the window zero-padded to 2048, so the lines are drawn smooth at about 0.5 Hz a bin. */
  static readonly N = 2048;
  /** The motion samples kept for the orb's trail (1.5 s). */
  static readonly TRAIL = 1500;
  private M: number;
  private cr = 1; private ci = 0; private sr: number; private si: number; private rn = 0;
  private ar = 0; private ai = 0; private n = 0;
  private mr = 0; private mi = 0; private primed = 0;
  private ringR = new Float32Array(DopplerRadar.WIN);
  private ringI = new Float32Array(DopplerRadar.WIN);
  private w = 0;
  private since = 0;
  private win: Float32Array;
  private fr = new Float32Array(DopplerRadar.N);
  private fi = new Float32Array(DopplerRadar.N);
  /** The orb: motion samples (I, Q interleaved), oldest first from [trailAt]. */
  readonly trail = new Float32Array(DopplerRadar.TRAIL * 2);
  trailAt = 0;
  /** The level of what is still (the leak plus still echoes), dB full scale. */
  stillDb = -120;

  constructor(rate: number, toneHz: number, private onFrame: (specDb: Float32Array) => void, private hop = 50) {
    this.M = Math.max(1, Math.round(rate / DopplerRadar.OUT_RATE));
    const w = -2 * Math.PI * toneHz / rate;
    this.sr = Math.cos(w); this.si = Math.sin(w);
    const L = DopplerRadar.WIN;
    this.win = new Float32Array(L);
    for (let i = 0; i < L; i++) this.win[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (L - 1));
  }

  feed(b: Int8Array): void {
    const n = b.length >> 1, M = this.M;
    let cr = this.cr, ci = this.ci, ar = this.ar, ai = this.ai, k = this.n;
    const sr = this.sr, si = this.si;
    for (let j = 0; j < n; j++) {
      const x = b[2 * j], y = b[2 * j + 1];
      ar += x * cr - y * ci; ai += x * ci + y * cr;
      const t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t;
      if (++k === M) {
        this.cr = cr; this.ci = ci;
        this.emit(ar / (M * 127), ai / (M * 127));
        ar = 0; ai = 0; k = 0;
        if (++this.rn >= 64) { this.rn = 0; const m = Math.hypot(cr, ci); cr /= m; ci /= m; }
      }
    }
    this.cr = cr; this.ci = ci; this.ar = ar; this.ai = ai; this.n = k;
  }

  /**
   * The transmitter's and the receiver's LOs are two synthesizers: locked to one reference, but landing a few hertz
   * apart, so even the still echo turns slowly and would read as a steady speed. The strongest thing heard is still
   * (the leak across the board), so its turn is measured and taken off everything: what is left turning is motion.
   */
  private pr = 0; private pi = 0; private wr = 0; private wi = 0; private rr = 1; private ri = 0;
  /** The TX to RX LO offset taken out, Hz. */
  get offsetHz(): number { return Math.atan2(this.wi, this.wr) * DopplerRadar.OUT_RATE / (2 * Math.PI); }

  /** Samples still to come before the Doppler window is whole again after a gap (0: whole). */
  private holdoff = 0;
  private skipTurn = false;
  /**
   * The radio dropped samples. A gap breaks the echo's phase, which would splash across every Doppler bin and read
   * as something fast: the window is let refill with whole samples before another spectrum is taken.
   */
  gap(): void {
    this.holdoff = DopplerRadar.WIN; this.skipTurn = true;
    // the gap is told after the block that follows it, so a frame may already span it: forget its reading
    this.recent = []; this.excess.fill(0);
    this.onBreak?.();
  }

  private sr2 = 0; private si2 = 0;
  private lastOut: Float32Array | null = null;
  /** Told on every break, so a frame already drawn across it can be taken back off the screen. */
  onBreak: (() => void) | null = null;
  /** Breaks seen in the echo itself (the tone dipped: a transmit buffer late, say), each handled as a gap. */
  breaks = 0;

  private emit(re0: number, im0: number): void {
    // A late transmit buffer drops the tone to almost nothing, and the chop would splash across every Doppler bin.
    // A hand at the antennas can dim or cancel the still echo too, but not to near zero: only that is a break.
    if (this.primed > 300 && Math.hypot(re0, im0) < 0.15 * Math.hypot(this.mr, this.mi)) {
      if (this.holdoff === 0) this.breaks++;
      this.gap();
      return;
    }
    // the turn from the last sample, averaged over a few seconds (the leak dominates it); not across a gap
    const dr = re0 * this.pr + im0 * this.pi, di = im0 * this.pr - re0 * this.pi;
    this.pr = re0; this.pi = im0;
    const b = this.skipTurn ? 0 : this.primed < 200 ? 0.05 : this.primed < 1000 ? 0.003 : 0.0003;
    this.skipTurn = false;
    this.wr += b * (dr - this.wr); this.wi += b * (di - this.wi);
    // turn back by the running total of that offset
    const m = Math.hypot(this.wr, this.wi);
    if (m > 0) {
      const ur = this.wr / m, ui = this.wi / m;
      const t = this.rr * ur + this.ri * ui; this.ri = this.ri * ur - this.rr * ui; this.rr = t;
      const n = Math.hypot(this.rr, this.ri); this.rr /= n; this.ri /= n;
    }
    const re = re0 * this.rr - im0 * this.ri, im = re0 * this.ri + im0 * this.rr;
    // the still part: a half-second average, primed fast so the first second is not all "motion"
    const a = this.primed < 200 ? 0.05 : 0.002;
    this.primed++;
    this.mr += a * (re - this.mr); this.mi += a * (im - this.mi);
    this.stillDb = 20 * Math.log10(Math.max(1e-9, Math.hypot(this.mr, this.mi)));
    const zr = re - this.mr, zi = im - this.mi;
    const L = DopplerRadar.WIN;
    this.ringR[this.w] = zr; this.ringI[this.w] = zi; this.w = (this.w + 1) % L;
    const t = this.trailAt;
    // the orb's trail is smoothed to what bodies do (under about 50 Hz); the spectrum keeps every sample
    this.sr2 += 0.15 * (zr - this.sr2); this.si2 += 0.15 * (zi - this.si2);
    this.trail[2 * t] = this.sr2; this.trail[2 * t + 1] = this.si2; this.trailAt = (t + 1) % DopplerRadar.TRAIL;
    if (this.holdoff > 0) {
      // the window refills after a gap: the last clean frame is shown again meanwhile, so the waterfall keeps moving
      this.holdoff--;
      if (++this.since >= this.hop) { this.since = 0; if (this.lastOut) this.onFrame(this.lastOut); }
      return;
    }
    if (++this.since >= this.hop && this.primed > L) { this.since = 0; this.spectrum(); }
  }

  /** The Doppler spectrum of the last N motion samples, dB, zero Doppler in the middle (receding left, toward right). */
  private spectrum(): void {
    const N = DopplerRadar.N, L = DopplerRadar.WIN, fr = this.fr, fi = this.fi;
    for (let i = 0; i < L; i++) { const j = (this.w + i) % L; fr[i] = this.ringR[j] * this.win[i]; fi[i] = this.ringI[j] * this.win[i]; }
    fr.fill(0, L); fi.fill(0, L);
    fft(fr, fi);
    const out = new Float32Array(N);
    for (let i = 0; i < N; i++) {
      const j = (i + N / 2) % N;
      out[i] = 10 * Math.log10(Math.max(1e-20, (fr[j] * fr[j] + fi[j] * fi[j]) / (L * L)));
    }
    // what is usual in each Doppler bin (the still echo's skirt of phase noise, any steady hum), learned over a few
    // seconds; motion is what rises over it
    const lin = new Float32Array(N);
    for (let i = 0; i < N; i++) lin[i] = Math.pow(10, out[i] / 10);
    this.recent.push(lin); if (this.recent.length > 3) this.recent.shift();
    if (!this.bg) this.bg = Float32Array.from(lin);
    // learned fast for the first two seconds, then slowly (about five seconds)
    const settling = this.frames < 40;
    this.frames++;
    const ex = new Float32Array(N);
    for (let i = 0; i < N; i++) {
      let m = 0;
      for (const r of this.recent) m += r[i];
      m /= this.recent.length;
      ex[i] = 10 * Math.log10(m / Math.max(1e-30, this.bg[i]));
      // the usual is the average, learned slowly; a bin holding something over it (motion) does not learn it
      const a = settling ? 0.1 : ex[i] > 6 ? 0 : 0.01;
      this.bg[i] += a * (lin[i] - this.bg[i]);
    }
    this.excess = ex;
    this.lastOut = out;
    this.onFrame(out);
  }

  private bg: Float32Array | null = null;
  private recent: Float32Array[] = [];
  private frames = 0;
  /** The last frames' Doppler over the learned background, dB per bin (zero Doppler in the middle). */
  excess: Float32Array = new Float32Array(DopplerRadar.N);
  /** Whether the background has been learned (about two seconds), before which nothing reads as motion. */
  get settled(): boolean { return this.frames > 40; }

  /** The strongest motion: the Doppler bin furthest over its background, Hz signed (positive: toward), and by how much. */
  motion(over = 11): { hz: number; overDb: number } {
    const N = DopplerRadar.N, mid = N / 2, ex = this.excess, p = this.recent[this.recent.length - 1];
    const lobe = 2 * N / DopplerRadar.WIN;
    // the furthest over its usual says whether anything moves; the strongest of the bins over [over] says how fast
    // (a line's shoulder can stand further over its usual than the line itself)
    let top = mid, tv = -Infinity, best = -1, bp = -Infinity;
    for (let i = 0; i < N; i++) {
      if (Math.abs(i - mid) <= lobe) continue;   // the still echo's own line (its window's main lobe, ±2 Hz)
      if (ex[i] > tv) { tv = ex[i]; top = i; }
      if (p && ex[i] >= over && p[i] > bp) { bp = p[i]; best = i; }
    }
    if (best < 0) best = top;
    return { hz: (best - mid) * DopplerRadar.OUT_RATE / N, overDb: this.settled ? ex[best] : 0 };
  }
}

/** The strongest Doppler line of a spectrum (bins around zero left out: what is still, and a slow drift), Hz signed
 *  (positive: coming toward the antennas), and how far it stands above the spectrum's median, dB. */
export function dopplerPeak(spec: Float32Array, outRate = DopplerRadar.OUT_RATE): { hz: number; overDb: number } {
  const N = spec.length, mid = N / 2;
  const sorted = Float32Array.from(spec).sort();
  const med = sorted[N >> 1];
  let best = -1, bv = -Infinity;
  for (let i = 0; i < N; i++) { if (Math.abs(i - mid) <= 1) continue; if (spec[i] > bv) { bv = spec[i]; best = i; } }
  return { hz: (best - mid) * outRate / N, overDb: bv - med };
}

/** A point of a sweep as the plot reads it (dB, or dB against the reference). */
export interface SweepValue { hz: number; v: number }

/** Where a level crosses [lvl] between two points, by straight-line interpolation. */
function cross(a: SweepValue, b: SweepValue, lvl: number): number {
  if (a.v === b.v) return (a.hz + b.hz) / 2;
  return a.hz + (lvl - a.v) / (b.v - a.v) * (b.hz - a.hz);
}

/**
 * THRU: the passband around the strongest point, to where it falls [drop] dB (3 by default). An edge the band runs out
 * before is null: the passband is wider than what was swept on that side.
 */
export function passband(pts: SweepValue[], drop = 3): { peakHz: number; peakDb: number; loHz: number | null; hiHz: number | null } | null {
  const v = pts.filter(p => Number.isFinite(p.v));
  if (v.length < 3) return null;
  let k = 0;
  for (let i = 1; i < v.length; i++) if (v[i].v > v[k].v) k = i;
  const lvl = v[k].v - drop;
  let loHz: number | null = null, hiHz: number | null = null;
  for (let i = k; i > 0; i--) if (v[i - 1].v < lvl) { loHz = cross(v[i - 1], v[i], lvl); break; }
  for (let i = k; i < v.length - 1; i++) if (v[i + 1].v < lvl) { hiHz = cross(v[i], v[i + 1], lvl); break; }
  return { peakHz: v[k].hz, peakDb: v[k].v, loHz, hiHz };
}

/**
 * REFLECT (against an open-port reference): the antenna's best match and the span around it where SWR stays at or
 * under [limit] (2 by default). Return loss is the reflection's level below the reference, so lower is a better match.
 */
export function antennaMatch(pts: SweepValue[], limit = 2): { bestHz: number; bestSwr: number; loHz: number | null; hiHz: number | null; inBand: boolean } | null {
  const v = pts.filter(p => Number.isFinite(p.v));
  if (v.length < 3) return null;
  let k = 0;
  for (let i = 1; i < v.length; i++) if (v[i].v < v[k].v) k = i;
  const bestSwr = swrFromRl(-v[k].v);
  // SWR [limit] as return loss, then as the plot's level (a negative dB against the reference)
  const g = (limit - 1) / (limit + 1), lvl = 20 * Math.log10(g);
  if (v[k].v > lvl) return { bestHz: v[k].hz, bestSwr, loHz: null, hiHz: null, inBand: false };
  let loHz: number | null = null, hiHz: number | null = null;
  for (let i = k; i > 0; i--) if (v[i - 1].v > lvl) { loHz = cross(v[i - 1], v[i], lvl); break; }
  for (let i = k; i < v.length - 1; i++) if (v[i + 1].v > lvl) { hiHz = cross(v[i], v[i + 1], lvl); break; }
  return { bestHz: v[k].hz, bestSwr, loHz, hiHz, inBand: true };
}
