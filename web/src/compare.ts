/**
 * Antenna Compare: two or more radios on the same frequency at the same time, each with its own antenna, measured the
 * same way so the antennas can be told apart. Nothing here knows about USB or the page: each radio's spectra come
 * from its own worker (compare-meter.ts), and the screen (compare-ui.ts) reads the results.
 *
 * Two readings per signal:
 * - SNR: the signal over that radio's own noise floor. Needs no calibration, so radios of different makes and gains
 *   compare fairly, as long as each antenna brings in more noise than its radio makes (true below about 1 GHz).
 * - LEVEL: the signal's power in dB full scale. Radios differ by their gain, so LEVEL is only fair after CAL: the
 *   same signal into every radio (one antenna through a splitter, or the antennas swapped), which zeroes the offsets.
 * A radio that does not hear a signal over its noise has no SNR for it: it is left out of every difference and median,
 * never counted at the lowest value.
 */

/** FFT size: 1024 bins, 7.8 kHz apart at 8 Msps and 2 kHz at 2 Msps. */
export const FFT_N = 1024;
/** The middle share of each span a sweep keeps: the band edges roll off in the radios' own filters. */
export const SWEEP_KEEP = 0.75;
/** Bins either side of the center skipped: the DC spike most radios have at their LO. */
export const DC_GUARD = 3;
/** A signal is this far over the floor in at least one radio. */
export const DETECT_DB = 10;
/** Or, averaged over about 25 kHz, this far over: a wide signal spread thin. */
export const DETECT_WIDE_DB = 5;
/** The Hann window's equivalent noise bandwidth, in bins: power summed over bins reads this much high unless divided. */
export const HANN_ENBW = 1.5;
/** Readings closer than this are a tie: repeated readings of one signal on one radio scatter about this much. */
export const TIE_DB = 0.5;
/** The noise floor is found at this percentile of a spectrum's bins, as the sweep app finds it: in a busy band (FM)
 *  more than half the bins can hold signals, so the median would read high. */
export const FLOOR_PCT = 0.3;
/** The floor is the mean of the bins within this much (linear, 3 dB) over that percentile: the percentile alone
 *  reads under the noise's mean, which would make bare noise read as a weak signal. */
const FLOOR_SPAN = 2;
/** A signal is heard when it stands this many standard deviations of bare noise over the floor. Averaged over
 *  [frames] frames and [bins] FFT bins, the noise's relative scatter is about sqrt(HANN_ENBW / (frames x bins)) (the
 *  window's neighbouring bins are not independent): a narrow window or a short look needs a stronger signal. */
const HEARD_SIGMAS = 4;
export const heardAt = (frames: number, bins: number) => Math.max(HEARD_MIN, HEARD_SIGMAS * Math.sqrt(HANN_ENBW / Math.max(1, frames * bins)));
/** And never under this (linear: an SNR of -3 dB, the window 1.8 dB over the floor): a floor read 1 dB off (a radio's
 *  passband tilts across its span) would otherwise make bare noise in a wide window read as a weak signal. */
const HEARD_MIN = 0.5;
/** The most two radios' crystals can disagree, parts per million: one signal sits this far apart in their spectra.
 *  Cheap RTL-SDRs drift tens of ppm before correction; a corrected radio sits within a few. */
export const CRYSTAL_PPM = 20;

export const lin = (db: number) => Math.pow(10, db / 10);
export const dbOf = (p: number) => 10 * Math.log10(Math.max(p, 1e-20));

/** The radio that reads highest, or -1 when another finite reading is within [tie] of it (or fewer than two are
 *  finite). */
export function leader(v: number[], tie = TIE_DB): number {
  let b = -1;
  let n = 0;
  for (let i = 0; i < v.length; i++) if (Number.isFinite(v[i])) { n++; if (b < 0 || v[i] > v[b]) b = i; }
  // one reading alone is not a comparison
  if (n < 2) return -1;
  for (let i = 0; i < v.length; i++) if (i !== b && Number.isFinite(v[i]) && v[b] - v[i] < tie) return -1;
  return b;
}

/** The DC spike's bins filled in from either side, so it reads as neither a signal nor a floor. */
export function patchDc(spec: Float32Array, guard = DC_GUARD): void {
  const c = spec.length >> 1, a = spec[c - guard - 1], z = spec[c + guard + 1];
  for (let i = -guard; i <= guard; i++) spec[c + i] = a + (z - a) * (i + guard + 1) / (2 * guard + 2);
}

/** The noise floor of a spectrum, dB per bin, from its bins inside [keep] of the span (the edges roll off): the mean
 *  power of the bins from the bottom up to [FLOOR_SPAN] over its [FLOOR_PCT] percentile. */
export function floorDb(spec: ArrayLike<number>, keep = SWEEP_KEEP): number {
  const n = spec.length, cut = Math.floor(n * (1 - keep) / 2);
  const v: number[] = [];
  for (let i = cut; i < n - cut; i++) if (Number.isFinite(spec[i])) v.push(spec[i]);
  if (!v.length) return NaN;
  v.sort((a, b) => a - b);
  const top = lin(v[Math.floor(v.length * FLOOR_PCT)]) * FLOOR_SPAN;
  let s = 0, k = 0;
  for (const x of v) { const p = lin(x); if (p > top) break; s += p; k++; }
  return dbOf(s / k);
}

export interface Reading {
  /** Signal plus noise in the window, dBFS. */
  levelDb: number;
  /** Noise floor, dBFS per bin. */
  floorDb: number;
  /** The signal over the noise in the same window, dB; NaN when the radio does not hear it ([heard] false). */
  snrDb: number;
  heard: boolean;
}

export const NO_READING: Reading = { levelDb: NaN, floorDb: NaN, snrDb: NaN, heard: false };

/** A reading from power [p] and noise [noise] over the same bins (linear, per FFT bin summed), heard when the signal
 *  stands over [heard] (see [heardAt]). */
function reading(p: number, noise: number, floor: number, heard: number): Reading {
  if (!(noise > 0)) return { ...NO_READING, floorDb: floor };
  const snr = (p - noise) / noise, h = snr > heard;
  return { levelDb: dbOf(p / HANN_ENBW), floorDb: floor, snrDb: h ? dbOf(snr) : NaN, heard: h };
}

/**
 * One radio's reading of the signal between fractional bin positions [a] and [b] (bin i spans i - 0.5 to i + 0.5; a
 * bin cut by an edge counts for the part inside) of a spectrum averaged over [frames] frames: its power, the radio's
 * floor, and the signal over the noise that bandwidth lets in, (S+N)/N - 1.
 */
export function readWindow(spec: ArrayLike<number>, a: number, b: number, floor: number, frames: number): Reading {
  let p = 0, w = 0;
  for (let i = Math.max(0, Math.floor(a + 0.5)); i <= Math.min(spec.length - 1, Math.ceil(b - 0.5)); i++) {
    const f = Math.min(b, i + 0.5) - Math.max(a, i - 0.5);
    if (f > 0 && Number.isFinite(spec[i])) { p += lin(spec[i]) * f; w += f; }
  }
  if (!w || !Number.isFinite(floor)) return { ...NO_READING, floorDb: floor };
  return reading(p, lin(floor) * w, floor, heardAt(frames, w));
}

/**
 * The plans sweeps of [lo] to [hi] Hz alternate between, every LO inside [mn] to [mx] (what every radio tunes). Plan A
 * steps the kept middle of each span across the band, the last step pulled inward so it ends at [hi]. Plan B is plan
 * A moved a quarter step, with one step more at the low end, so each of A's centers (the DC spike, never stored) is
 * well inside one of B's kept spans and each of B's inside one of A's. A B step that would sit past [mx], or on one of
 * A's centers (where A's last step was pulled in), goes to the other side of its A step; one that still would is left
 * out. With no B step left, plan A alone.
 */
export function sweepPlans(lo: number, hi: number, mn: number, mx: number, rate: number, stepHz = 0): number[][] {
  const width = rate * SWEEP_KEEP, step = Math.max(width, stepHz), d = Math.round(step / 4);
  const clamp = (f: number) => Math.round(Math.max(mn, Math.min(mx, f)));
  let a: number[];
  if (hi - lo <= width) a = [(lo + hi) / 2];
  else if (step > width) {
    // spare space split equally at both ends, so even a single sample is inside the selected band
    const n = Math.ceil((hi - lo) / step), first = lo + (hi - lo - (n - 1) * step) / 2;
    a = Array.from({ length: n }, (_, i) => first + step * i);
  } else {
    const n = Math.ceil((hi - lo - width) / step) + 1;
    a = Array.from({ length: n }, (_, i) => Math.min(lo + width / 2 + step * i, hi - width / 2));
  }
  const uniq = (v: number[]) => [...new Set(v.map(clamp))].sort((x, y) => x - y);
  a = uniq(a);
  // whether [f] sits on one of A's centers: a binary search, as a plan can hold thousands of steps
  const onA = (f: number) => {
    let l = 0, h = a.length - 1;
    while (l < h) { const m = (l + h) >> 1; if (a[m] < f) l = m + 1; else h = m; }
    return Math.abs(a[l] - f) < d / 2 || (l > 0 && Math.abs(a[l - 1] - f) < d / 2);
  };
  const b = [a[0] + d - step, ...a.map(f => f + d)]
    .map(f => (f > mx || onA(f) ? f - 2 * d : f))
    .filter(f => f >= mn && f <= mx && !onA(f) && f + width / 2 > lo && f - width / 2 < hi);
  return b.length ? [a, uniq(b)] : [a];
}

/**
 * Where the steps of a sweep store their spectra, shared by every radio's [Stitch]. Bins are [resHz] wide (coarser
 * than the FFT on a wide band, so a 6 GHz sweep stays a couple of hundred thousand bins). Within one plan every bin
 * belongs to the one step whose LO is nearest, so step edges never count twice; a step stores only the bins it sees
 * whole, clear of its DC spike and inside its filter.
 */
export class Layout {
  readonly bins: number;
  /** Per plan, the step each bin belongs to. */
  private readonly owner: Int32Array[];

  constructor(readonly lo: number, readonly hi: number, readonly resHz: number, readonly plans: number[][], readonly fftBinHz: number) {
    this.bins = Math.max(1, Math.ceil((hi - lo) / resHz));
    this.owner = plans.map(plan => {
      const o = new Int32Array(this.bins);
      let k = 0;
      for (let b = 0; b < this.bins; b++) {
        const hz = this.hzOf(b);
        while (k + 1 < plan.length && Math.abs(plan[k + 1] - hz) < Math.abs(plan[k] - hz)) k++;
        o[b] = k;
      }
      return o;
    });
  }

  binOf(hz: number): number { return Math.floor((hz - this.lo) / this.resHz); }
  /** A stored bin's center. */
  hzOf(bin: number): number { return this.lo + (bin + 0.5) * this.resHz; }
  /** FFT bins in one stored bin, for turning a stored bin's density back into the power it holds. */
  get perBin(): number { return this.resHz / this.fftBinHz; }

  /**
   * Step [step] of plan [plan] with an [n]-bin FFT: [use] gets each stored bin it sees whole, the first and last FFT
   * bin it overlaps, and the share of each it overlaps through [share].
   */
  fold(plan: number, step: number, n: number, use: (b: number, i0: number, i1: number, share: (i: number) => number) => void): void {
    const fBin = this.fftBinHz, res = this.resHz, own = this.owner[plan], lo = this.plans[plan][step];
    const kept = (k: number) => Math.abs(k) > DC_GUARD && Math.abs(k) <= n * 0.45;
    const b0 = Math.max(0, this.binOf(lo - n / 2 * fBin)), b1 = Math.min(this.bins - 1, this.binOf(lo + n / 2 * fBin));
    for (let b = b0; b <= b1; b++) {
      if (own[b] !== step) continue;
      const e0 = this.lo + b * res, e1 = e0 + res;
      // the FFT bins this stored bin spans, by their centers' offsets from the LO
      const k0 = Math.floor((e0 - lo) / fBin + 0.5), k1 = Math.ceil((e1 - lo) / fBin - 0.5);
      let whole = true;
      for (let k = k0; k <= k1 && whole; k++) if (!kept(k)) whole = false;
      if (!whole) continue;
      use(b, k0 + n / 2, k1 + n / 2, i => {
        const f0 = lo + (i - n / 2 - 0.5) * fBin;
        return Math.max(0, Math.min(f0 + fBin, e1) - Math.max(f0, e0)) / fBin;
      });
    }
  }

  /** The share of [from] to [to] Hz the plans store, once each has run. */
  coverage(from: number, to: number, n: number): number {
    const got = new Uint8Array(this.bins);
    this.plans.forEach((plan, p) => plan.forEach((_, i) => this.fold(p, i, n, b => { got[b] = 1; })));
    let c = 0;
    for (let b = 0; b < this.bins; b++) c += got[b];
    return Math.min(1, c * this.resHz / Math.max(1, to - from));
  }
}

/**
 * One radio's spectrum across a whole sweep, stitched from its steps on a shared [Layout]. A step never stores the
 * bins at its own center (the DC spike); sweeps alternate between the plans, so those frequencies are measured on the
 * next sweep by a step that has them well off its center, and stay unmeasured until then. Each FFT bin counts in every
 * stored bin it overlaps, by the share it overlaps, so every stored bin holds the mean power density of exactly its
 * own span, averaged with the sweeps before so a busy band settles.
 */
export class Stitch {
  /** Mean power per FFT bin over each stored bin's span. */
  readonly p: Float32Array;
  /** The floor of the step that measured each bin, power per FFT bin, averaged the same way. */
  readonly fl: Float32Array;
  /** Sweeps folded in, per bin (0: not measured yet). */
  readonly seen: Uint16Array;
  /** Steps folded in: anything drawn from it is stale once this moves. */
  version = 0;

  constructor(readonly at: Layout) {
    this.p = new Float32Array(at.bins);
    this.fl = new Float32Array(at.bins);
    this.seen = new Uint16Array(at.bins);
  }

  get bins(): number { return this.at.bins; }

  /**
   * Step [step] of plan [plan]: its spectrum (dBFS per FFT bin, DC spike not patched) folded into the bins it owns.
   * Each stored bin keeps a running average across sweeps (the newest weighs a third, once three are in).
   */
  add(plan: number, step: number, spec: Float32Array): void {
    const floor = lin(floorDb(spec));
    this.at.fold(plan, step, spec.length, (b, i0, i1, share) => {
      let p = 0, w = 0;
      for (let i = i0; i <= i1; i++) { const f = share(i); p += lin(spec[i]) * f; w += f; }
      const v = p / w, c = this.seen[b], k = 1 / Math.min(c + 1, 3);
      this.p[b] = c === 0 ? v : this.p[b] + (v - this.p[b]) * k;
      this.fl[b] = c === 0 ? floor : this.fl[b] + (floor - this.fl[b]) * k;
      if (c < 65535) this.seen[b] = c + 1;
    });
    this.version++;
  }

  /** The share of [from] to [to] Hz measured so far. */
  measured(from: number, to: number): number {
    let got = 0;
    for (let b = 0; b < this.at.bins; b++) if (this.seen[b]) got++;
    return Math.min(1, got * this.at.resHz / Math.max(1, to - from));
  }
}

export interface Signal {
  hz: number;
  bwHz: number;
  /** Each radio's reading of it, in the session's order. */
  read: Reading[];
}

/**
 * The signals in a sweep. A narrow signal is a run of bins at least [DETECT_DB] over the floor in some radio, gaps
 * narrower than a channel bridged (FM's sidebands, a digital signal's carriers), split where the power between two
 * peaks falls back to the floor (within 3 dB of it, and an eighth of both peaks): two carriers side by side. A piece
 * 10 dB or more under a close neighbour joins it. Width is over the bins within 20 dB of the peak. A wide signal, spread thin, is a run of bins whose 25 kHz average stands
 * [DETECT_WIDE_DB] over the floor, where no bin within that distance passes the narrow test. Each signal's power,
 * width and center come from the bins that passed, and every radio is read over those same bins, from spectra of at
 * least [frames] frames. Only bins every radio in [use] has measured count; a radio not in it has no reading. Strongest
 * first, at most [max].
 */
export function findSignals(st: Stitch[], frames: number, max = MAX_SIGNALS, use: boolean[] = st.map(() => true)): Signal[] {
  if (!st.length) return [];
  const L = st[0].at, B = L.bins;
  const all = new Uint8Array(B);
  for (let i = 0; i < B; i++) all[i] = st.every((s, r) => !use[r] || s.seen[i] > 0) ? 1 : 0;
  // per bin: the most any radio stands over its floor, and which test it passes
  const top = new Float32Array(B), nHot = new Uint8Array(B), wHot = new Uint8Array(B);
  // which radios pass the narrow test in each bin, one bit each (eight radios at most)
  const who = new Uint8Array(B);
  const hw = Math.max(1, Math.round(25_000 / L.resHz)) >> 1;
  const narrow = lin(DETECT_DB), wide = lin(DETECT_WIDE_DB);
  st.forEach((s, r) => {
    if (!use[r]) return;
    const fl = s.fl;
    let acc = 0, cnt = 0;
    for (let i = -hw; i < B; i++) {
      const add = i + hw, drop = i - hw - 1;
      if (add < B && all[add] && fl[add] > 0) { acc += s.p[add] / fl[add]; cnt++; }
      if (drop >= 0 && all[drop] && fl[drop] > 0) { acc -= s.p[drop] / fl[drop]; cnt--; }
      if (i < 0 || !all[i] || !(fl[i] > 0)) continue;
      const v = s.p[i] / fl[i];
      if (v > top[i]) top[i] = v;
      if (v >= narrow) { nHot[i] = 1; who[i] |= 1 << r; }
      if (cnt && acc / cnt >= wide) wHot[i] = 1;
    }
  });
  const pieces: number[][] = [];
  const bridge = Math.max(3, Math.round(15_000 / L.resHz));
  for (let i = 0; i < B;) {
    if (!nHot[i]) { i++; continue; }
    let j = i;
    for (;;) {
      let k = j + 1;
      while (k < B && k - j <= bridge && all[k] && !nHot[k]) k++;
      if (k < B && k - j <= bridge && nHot[k]) j = k; else break;
    }
    let from = i, peak = 0, dip = Infinity, dipAt = -1;
    const cut = (to: number) => { const b: number[] = []; for (let k = from; k <= to; k++) if (nHot[k]) b.push(k); if (b.length) pieces.push(b); };
    for (let k = i; k <= j; k++) {
      const v = top[k];
      if (dipAt < 0) { if (v >= peak) peak = v; else { dip = v; dipAt = k; } continue; }
      if (v < dip) { dip = v; dipAt = k; continue; }
      if (dip <= SPLIT_FLOOR && dip <= peak / 8 && dip <= v / 8) { cut(dipAt - 1); from = dipAt + 1; peak = v; dipAt = -1; dip = Infinity; }
      else if (v > peak) { peak = v; dipAt = -1; dip = Infinity; }
    }
    cut(j);
    i = j + 1;
  }
  const peakOf = (b: number[]) => Math.max(...b.map(k => top[k]));
  const radiosOf = (b: number[]) => b.reduce((m, k) => m | who[k], 0);
  const centerOf = (b: number[]) => L.hzOf((b[0] + b[b.length - 1]) / 2);
  // the centres of the pieces a merged piece was made of: a group is one signal only while all of them sit within drift
  const centres = new Map<number[], number[]>();
  const centresOf = (b: number[]) => centres.get(b) ?? [centerOf(b)];
  const near50 = Math.round(Math.max(50_000, EDGE_FFT_BINS * L.fftBinHz) / L.resHz);
  // pieces read over their whole span (radios that see one signal at different frequencies), not their bins alone
  const spans = new Set<number[]>();
  for (let k = 1; k < pieces.length; k++) {
    const p = pieces[k - 1], q = pieces[k], a = peakOf(p), b = peakOf(q);
    let gapMin = Infinity;
    for (let g = p[p.length - 1] + 1; g < q[0]; g++) gapMin = Math.min(gapMin, top[g]);
    // one signal seen at two frequencies: radios whose crystals disagree, none of them hearing both
    const c = [...centresOf(p), ...centresOf(q)], hiC = Math.max(...c);
    const apart = hiC - Math.min(...c), drift = Math.max(L.resHz, CRYSTAL_PPM * 1e-6 * hiC);
    if (apart <= drift && !(radiosOf(p) & radiosOf(q))) {
      const m = [...p, ...q];
      spans.add(m); centres.set(m, c); pieces.splice(k - 1, 2, m); k--;
      continue;
    }
    // a piece 10 dB or more under a neighbour close by, with no return to the floor between them, is that signal's
    // edge (an FM station's outer sidebands, a strong carrier's window sidelobes); a noise gap keeps two carriers apart
    if (q[0] - p[p.length - 1] <= near50 && Math.max(a, b) >= 10 * Math.min(a, b) && gapMin > SPLIT_FLOOR) { pieces.splice(k - 1, 2, [...p, ...q]); k--; }
  }
  // wide signals only away from every narrow one
  const near = new Uint8Array(B), skirt = Math.max(hw, Math.round(EDGE_FFT_BINS * L.fftBinHz / L.resHz));
  for (let i = 0; i < B; i++) if (nHot[i]) for (let k = Math.max(0, i - skirt); k <= Math.min(B - 1, i + skirt); k++) near[k] = 1;
  for (let i = 0; i < B;) {
    if (!wHot[i] || near[i]) { i++; continue; }
    const b: number[] = [];
    while (i < B && wHot[i] && !near[i]) b.push(i++);
    pieces.push(b);
  }
  const per = L.perBin;
  // only the strongest [max] are read: reading costs a pass over every radio
  const kept = pieces.length > max ? pieces.map(b => [peakOf(b), b] as const).sort((x, y) => y[0] - x[0]).slice(0, max).map(([, b]) => b) : pieces;
  const out = kept.map(piece => {
    const bins = spans.has(piece) ? Array.from({ length: piece[piece.length - 1] - piece[0] + 1 }, (_, k) => piece[0] + k) : piece;
    const read = st.map((s, r) => {
      if (!use[r]) return NO_READING;
      let p = 0, fl = 0;
      for (const k of bins) { p += s.p[k]; fl += s.fl[k]; }
      return reading(p * per, fl * per, dbOf(fl / bins.length), heardAt(frames, bins.length * per));
    });
    // the center by power, in the radio that hears it best
    let best = 0;
    while (!use[best]) best++;
    for (let r = best + 1; r < read.length; r++) if (use[r] && snrOr(read[r]) > snrOr(read[best])) best = r;
    let pw = 0, ph = 0;
    for (const k of bins) { const v = st[best].p[k]; pw += v; ph += v * L.hzOf(k); }
    // its width: the bins within 20 dB of its peak in the radio that hears it best, so a strong carrier's skirt, or
    // another radio's copy of it a few kHz away, does not read as width
    const pk = Math.max(...piece.map(k => st[best].p[k] / st[best].fl[k])), core = piece.filter(k => st[best].p[k] / st[best].fl[k] >= pk / 100);
    return { hz: pw > 0 ? ph / pw : L.hzOf(bins[0]), bwHz: (core[core.length - 1] - core[0] + 1) * L.resHz, read };
  });
  out.sort((a, b) => Math.max(...b.read.map(snrOr)) - Math.max(...a.read.map(snrOr)));
  return out.slice(0, max);
}
/** How far a strong signal's window sidelobes can stand over the floor, in FFT bins. */
const EDGE_FFT_BINS = 24;
/** Two peaks are two signals where the power between them falls to this much over the floor (linear, 3 dB). */
const SPLIT_FLOOR = 2;
/** The most signals a sweep lists: the strongest are kept. */
export const MAX_SIGNALS = 300;
/** A reading's SNR for ranking, the lowest when it is not heard (a heard 0 dB is a real value). */
const snrOr = (r: Reading) => (Number.isFinite(r.snrDb) ? r.snrDb : -99);

/** Median of the finite values, or NaN. */
export function median(v: number[]): number {
  const f = v.filter(Number.isFinite).sort((a, b) => a - b);
  return f.length ? (f.length & 1 ? f[f.length >> 1] : (f[f.length / 2 - 1] + f[f.length / 2]) / 2) : NaN;
}

/** One segment of the band: per radio, the median difference from A over the signals every radio there hears (NaN:
 *  none), how many signals that common set holds, and how many each radio hears at all. A radio not in [use] (no
 *  reading this sweep) is left out of the common set and has none. */
export interface Segment { lo: number; hi: number; d: number[]; common: number; heard: number[]; count: number }

/**
 * The band split into [n] equal segments, and in each every radio against the first over the same signals: those
 * every radio hears there, so any two radios' differences are over one set and can be ranked against each other.
 * [value] is NaN where a radio does not hear a signal.
 */
export function segmentDeltas(sigs: Signal[], lo: number, hi: number, n: number, value: (s: Signal, r: number) => number, radios: number, use: boolean[] = new Array(radios).fill(true)): Segment[] {
  const seg: Segment[] = Array.from({ length: n }, (_, i) => ({ lo: lo + (hi - lo) * i / n, hi: lo + (hi - lo) * (i + 1) / n, d: [], common: 0, heard: new Array(radios).fill(0), count: 0 }));
  const bucket: number[][][] = seg.map(() => Array.from({ length: radios }, () => []));
  for (const s of sigs) {
    const k = Math.min(n - 1, Math.max(0, Math.floor((s.hz - lo) / (hi - lo) * n)));
    const v = Array.from({ length: radios }, (_, r) => value(s, r));
    seg[k].count++;
    v.forEach((x, r) => { if (Number.isFinite(x)) seg[k].heard[r]++; });
    if (!v.every((x, r) => !use[r] || Number.isFinite(x))) continue;
    seg[k].common++;
    for (let r = 0; r < radios; r++) if (use[r]) bucket[k][r].push(v[r] - v[0]);
  }
  for (let k = 0; k < n; k++) seg[k].d = bucket[k].map(median);
  return seg;
}

/** Whether signals fill so much of a spectrum (dB per bin) that its floor reads high: the floor then sits well over
 *  the quietest bins, which are the real noise. SNR there reads low on every radio. */
export function crowded(spec: ArrayLike<number>): boolean {
  const n = spec.length, cut = Math.floor(n * (1 - SWEEP_KEEP) / 2);
  const v = Array.from(spec).slice(cut, n - cut).filter(Number.isFinite).sort((a, b) => a - b);
  return v.length > 20 && floorDb(spec) - v[Math.floor(v.length * 0.05)] > CROWDED_DB;
}
/** The floor this far over the quietest bins (dB) is a band too full to read the noise from. Bare noise averaged over
 *  a few dozen frames spreads about 1 dB between those points. */
const CROWDED_DB = 3;

// ---- gain ------------------------------------------------------------------------------------------------------

/** Where AUTO puts each radio's own noise, dB full scale across the whole span: about four counts of an eight-bit
 *  converter, so the converter's own noise is far under it and strong signals still have 30 dB of room. */
export const AUTO_NOISE_DBFS = -30;
/** AUTO backs the gain off when everything in the span together comes this close to full scale. */
export const AUTO_TOTAL_MAX_DBFS = -8;
/** AUTO leaves the gain alone inside this (a tuner's gain steps are 1.5 to 3.5 dB apart). */
export const AUTO_TOLERANCE_DB = 2;

/**
 * How far to move a radio's gain, dB, from one spectrum of it (dBFS per bin): up until its noise across the span sits
 * at [AUTO_NOISE_DBFS], down when the span's total power is too near full scale. 0 when it is where it should be.
 */
export function gainMove(spec: ArrayLike<number>): number {
  const n = spec.length;
  let total = 0;
  for (let i = 0; i < n; i++) if (Number.isFinite(spec[i])) total += lin(spec[i]);
  const noise = floorDb(spec) + 10 * Math.log10(n / HANN_ENBW);
  const totalDb = dbOf(total / HANN_ENBW);
  const move = Math.min(AUTO_NOISE_DBFS - noise, AUTO_TOTAL_MAX_DBFS - totalDb);
  return Math.abs(move) < AUTO_TOLERANCE_DB ? 0 : move;
}
