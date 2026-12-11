/**
 * The ALE receiver: finds 2G ALE bursts anywhere in an HF span and reads them.
 *
 * Finding. The span's spectrum (about 300 Hz a bin) is averaged over the last second or so. An ALE burst fills a
 * band 1.75 kHz wide (its eight tones) on whatever USB channel it is on, so any 2 kHz stretch standing 6 dB over the
 * span's noise and not one steady line gets a reader, wherever it is: no fixed channel list.
 *
 * Reading ([AleDemod]). The stretch is brought down to 8 kHz complex baseband. The tone comb's exact place is found on
 * a fine spectrum (2 Hz a bin), the eight tones are measured with sliding DFTs one symbol long, and sixteen symbol
 * clocks a sixteenth of a symbol apart each read a tone at their instant. Every clock tries the last 147 bits as a word
 * (vote, Golay); the first to read a clean word sets the timing, and from then on a word is read every 49 symbols.
 * A reader that reads nothing for a few seconds is let go, and that frequency is left alone a while.
 */
import type { Emit, IqProcessor } from '../core.js';
import { fft, hann } from '../../fft.js';
import { Ddc } from '../trains.js';
import { quietQuarter } from '../hamplus/engine.js';
import { ALE_BAUD, ALE_MID_HZ, ALE_TONES, ALE_TONE_BITS, ALE_WORD_SYMS, AleAssembler, aleReadBits, aleReadable, type AleCall, type AleRead } from './ale.js';

/** The reader's sample rate (Hz). */
export const ALE_FS = 8_000;
/** A word opens a reader's lock with at most this many split votes (of 48) and bits corrected a half; a clean
 *  word's characters must also be what its preamble carries. A word with no more split votes than [ALE_LOCK_BAD_RAW]
 *  locks whatever its characters (link protection scrambles them). */
export const ALE_LOCK_BAD = 12, ALE_LOCK_ERR = 3, ALE_LOCK_BAD_RAW = 5;
/** Locked, a word reads with up to this many split votes; two in a row past it end the burst. */
export const ALE_KEEP_BAD = 22;
/** A reader that has read nothing for this long is let go, and its frequency left alone this long. */
export const ALE_IDLE_MS = 4_000, ALE_HOLD_MS = 15_000;
/** How far either side of the guess the tone comb is looked for (Hz). */
export const ALE_SEARCH_HZ = 700;
/** A stretch this many times the noise (6 dB) is a candidate. */
export const ALE_DETECT = 4;
/** Readers at once, at most and to start with; the measured cost moves it between 1 and the top. */
export const ALE_CAP_MAX = 8;
/** Time budget for the readers, ms of processing a second of signal. */
const ALE_BUDGET_MS = 300;
const PHASES = 16, FINE_N = 4096;

/** One word as read, with where and when. */
export interface AleWordRec { ms: number; hz: number; word: number; ok: boolean; bad: number; errors: number }

/** Reads ALE from 8 kHz complex baseband whose middle is near the tones' middle. */
export class AleDemod {
  /** The tone comb's offset from the baseband's middle (Hz), NaN until found. */
  combHz = NaN;
  private readonly L: number; private readonly T: number;
  private n = 0;
  // fine spectrum ring
  private readonly ri = new Float32Array(FINE_N); private readonly rq = new Float32Array(FINE_N); private rp = 0; private filled = 0;
  private lastEst = -1e9;
  // tone DFTs
  private wr = new Float64Array(8); private wi = new Float64Array(8); private pr = new Float64Array(8); private pi = new Float64Array(8);
  private readonly yr: Float64Array[]; private readonly yi: Float64Array[]; private sr = new Float64Array(8); private si = new Float64Array(8); private yp = 0;
  private sinceFull = 0;
  // the symbol clocks: each one's next instant, bits so far
  private readonly next = new Float64Array(PHASES);
  private readonly bits: Uint8Array[] = []; private readonly bitN = new Int32Array(PHASES);
  /** The clock that holds the lock (-1 none), symbols until its next word, and words that failed running. */
  lock = -1; private due = 0; private fails = 0;
  /** When the last word was read (reader ms), -1 never. */
  lastWordMs = -1;
  words = 0;
  constructor(readonly fs: number, private readonly onWord: (r: AleRead & { ok: boolean; ms: number }) => void, private readonly onLost: (ms: number) => void = () => undefined) {
    this.L = Math.max(8, Math.round(fs / ALE_BAUD)); this.T = fs / ALE_BAUD;
    this.yr = Array.from({ length: 8 }, () => new Float64Array(this.L)); this.yi = Array.from({ length: 8 }, () => new Float64Array(this.L));
    for (let p = 0; p < PHASES; p++) { this.next[p] = this.L + p * this.T / PHASES; this.bits.push(new Uint8Array(147)); }
    for (let k = 0; k < 8; k++) { this.pr[k] = 1; this.pi[k] = 0; }
  }
  /** Reader time (ms since it started). */
  get ms(): number { return this.n * 1000 / this.fs; }

  /** The tone comb on the fine spectrum: the offset whose eight tone places hold the most power and the places just
   *  outside them the least (a comb one tone off still lines up seven). */
  estimate(): number {
    const N = FINE_N, re = new Float32Array(N), im = new Float32Array(N), w = hann(N);
    for (let i = 0; i < N; i++) { const j = (this.rp + i) % N; re[i] = this.ri[j] * w[i]; im[i] = this.rq[j] * w[i]; }
    fft(re, im);
    const bin = this.fs / N, P = new Float64Array(N + 1);
    for (let k = 0; k < N; k++) { const kk = (k + N / 2) % N; P[kk + 1] = re[k] * re[k] + im[k] * im[k]; }
    for (let k = 1; k <= N; k++) P[k] += P[k - 1];
    // power within ±25 Hz of a frequency (Hz from the middle)
    const near = (hz: number) => { const c = Math.round(hz / bin) + N / 2, h = Math.max(1, Math.round(10 / bin)); const a = Math.max(0, c - h), b = Math.min(N, c + h + 1); return b > a ? P[b] - P[a] : 0; };
    let best = 0, bestS = -Infinity;
    for (let o = -ALE_SEARCH_HZ; o <= ALE_SEARCH_HZ; o += bin) {
      let s = 0; for (const t of ALE_TONES) s += near(o + t - ALE_MID_HZ);
      s -= near(o + ALE_TONES[0] - 250 - ALE_MID_HZ) + near(o + ALE_TONES[7] + 250 - ALE_MID_HZ);
      if (s > bestS) { bestS = s; best = o; }
    }
    return best;
  }
  private setComb(hz: number): void {
    // the first time: the symbol clocks start now, with the sums one symbol in
    if (Number.isNaN(this.combHz)) for (let p = 0; p < PHASES; p++) { this.next[p] = this.n + this.L + p * this.T / PHASES; this.bitN[p] = 0; }
    this.combHz = hz;
    for (let k = 0; k < 8; k++) { const a = -2 * Math.PI * (hz + ALE_TONES[k] - ALE_MID_HZ) / this.fs; this.wr[k] = Math.cos(a); this.wi[k] = Math.sin(a); }
  }

  push(xi: Float32Array, xq: Float32Array, n: number): void {
    const L = this.L;
    for (let i = 0; i < n; i++) {
      const a = xi[i], b = xq[i];
      this.ri[this.rp] = a; this.rq[this.rp] = b; this.rp = (this.rp + 1) % FINE_N; if (this.filled < FINE_N) this.filled++;
      this.n++;
      // the comb: found once a fine spectrum is full, and looked for again every second while nothing is locked
      if (this.filled >= FINE_N && this.lock < 0 && this.n - this.lastEst >= this.fs) { this.lastEst = this.n; this.setComb(this.estimate()); }
      if (Number.isNaN(this.combHz)) continue;
      // the eight sliding DFTs, one symbol long
      const yp = this.yp;
      for (let k = 0; k < 8; k++) {
        const cr = this.pr[k], ci = this.pi[k];
        const vr = a * cr - b * ci, vi = a * ci + b * cr;
        this.sr[k] += vr - this.yr[k][yp]; this.si[k] += vi - this.yi[k][yp];
        this.yr[k][yp] = vr; this.yi[k][yp] = vi;
        const nr = cr * this.wr[k] - ci * this.wi[k]; this.pi[k] = cr * this.wi[k] + ci * this.wr[k]; this.pr[k] = nr;
      }
      this.yp = (yp + 1) % L;
      // now and then the sums are taken again from scratch, and the phasors set back to unit length
      if (++this.sinceFull >= 4096) {
        this.sinceFull = 0;
        for (let k = 0; k < 8; k++) {
          let r = 0, q = 0; for (let j = 0; j < L; j++) { r += this.yr[k][j]; q += this.yi[k][j]; }
          this.sr[k] = r; this.si[k] = q; const m = 1 / Math.hypot(this.pr[k], this.pi[k]); this.pr[k] *= m; this.pi[k] *= m;
        }
      }
      // the symbol clocks whose instant this is
      for (let p = 0; p < PHASES; p++) {
        if (this.n < this.next[p]) continue;
        this.next[p] += this.T;
        if (this.lock >= 0 && p !== this.lock) continue;
        this.symbol(p);
      }
    }
  }
  /** The tone now, as three bits onto clock [p]; then a word tried (searching) or read (locked). */
  private symbol(p: number): void {
    let best = 0, bv = -1;
    for (let k = 0; k < 8; k++) { const v = this.sr[k] * this.sr[k] + this.si[k] * this.si[k]; if (v > bv) { bv = v; best = k; } }
    const t = ALE_TONE_BITS[best], bits = this.bits[p];
    let at = this.bitN[p];
    bits[at % 147] = (t >> 2) & 1; bits[(at + 1) % 147] = (t >> 1) & 1; bits[(at + 2) % 147] = t & 1;
    at += 3; this.bitN[p] = at;
    if (at < 147) return;
    const ms = this.ms, sym = at / 3;
    if (this.lock < 0) {
      const r = aleReadBits(bits, at % 147), ok = aleReadable(r.word);
      // a candidate: clean enough, and for a word whose characters do not read (protected), no bit corrected at all
      if (r.errors <= ALE_LOCK_ERR && ((r.bad <= ALE_LOCK_BAD && ok) || (r.bad <= ALE_LOCK_BAD_RAW && r.errors === 0))) {
        const score = r.errors * 6 + r.bad + (ok ? 0 : 10);
        if (!this.cand) this.cand = { p, sym, score, r: { ...r, ok, ms }, from: p, end: sym + ALE_WORD_SYMS - 1 };
        else if (score < this.cand.score) this.cand = { ...this.cand, p, sym, score, r: { ...r, ok, ms } };
      }
      // a run of the same word repeated reads clean at more than one place in it: the best place over a whole word wins
      const c = this.cand;
      if (c && p === c.from && sym >= c.end) {
        this.cand = null;
        this.lock = c.p; this.fails = 0; this.lastWordMs = c.r.ms; this.words++;
        const k = (this.bitN[c.p] / 3) - c.sym;
        this.due = Math.max(1, ALE_WORD_SYMS - k);
        this.onWord(c.r);
      }
      return;
    }
    if (--this.due > 0) return;
    this.due = ALE_WORD_SYMS;
    const r = aleReadBits(bits, at % 147);
    if (r.bad <= ALE_KEEP_BAD && r.errors <= ALE_LOCK_ERR) {
      this.fails = 0; this.lastWordMs = ms; this.words++;
      this.onWord({ ...r, ok: aleReadable(r.word), ms });
      return;
    }
    if (++this.fails >= 2) { this.lock = -1; this.fails = 0; this.cand = null; this.bitN.fill(0); this.onLost(ms - 2 * ALE_WORD_SYMS * 1000 / ALE_BAUD); }
  }
  private cand: { p: number; sym: number; score: number; r: AleRead & { ok: boolean; ms: number }; from: number; end: number } | null = null;
}

/** A reader at work on a stretch of the span. */
interface Reader { offHz: number; ddc: Ddc; demod: AleDemod; asm: AleAssembler; startMs: number; oi: Float32Array; oq: Float32Array; dialHz: number }

/**
 * The span's ALE: candidates found on the averaged spectrum, a reader on each (as many as the device keeps up with),
 * words put together into calls, and the calls kept for the screen.
 */
export class AleScanner implements IqProcessor {
  centerHz = 10_000_000;
  /** Calls finished, newest first (the screen's log), and every word read, newest first. */
  readonly calls: AleCall[] = []; readonly words: AleWordRec[] = [];
  cap = ALE_CAP_MAX; fixedCap = 0; costMs = 0;
  private rate = 0; private nfft = 4096; private avg = new Float32Array(0); private frames = 0;
  private fi = new Float32Array(0); private fq = new Float32Array(0);
  private samples = 0; private baseMs = 0; private lastCenter = NaN; private lastFrame = -1e9; private lastPost = 0;
  private readers: Reader[] = [];
  private readonly hold = new Map<number, number>();
  private ids = 1;
  followClock = true;
  constructor(private readonly emit: Emit, private readonly clock: () => number = () => Date.now(), private readonly perf: () => number = () => performance.now()) {}
  nowMs(): number { return this.baseMs + this.samples * 1000 / Math.max(1, this.rate); }

  reset(rate: number): void {
    this.rate = rate; this.samples = 0; this.baseMs = this.clock();
    this.nfft = 1 << Math.max(12, Math.min(16, Math.ceil(Math.log2(rate / 300))));
    this.avg = new Float32Array(this.nfft); this.frames = 0; this.endAll(); this.hold.clear();
  }
  private endAll(): void { const now = this.nowMs(); for (const r of this.readers) r.asm.end(now); this.readers = []; }
  clear(): void { this.calls.length = 0; this.words.length = 0; }
  /** The span came back (or moved): the readers end and the average starts over. */
  restart(): void { this.endAll(); this.avg.fill(0); this.frames = 0; this.hold.clear(); this.lastCenter = this.centerHz; }

  onIq(iq: Int8Array, rate: number): void {
    if (rate !== this.rate) this.reset(rate);
    if (this.centerHz !== this.lastCenter) { this.lastCenter = this.centerHz; this.endAll(); this.avg.fill(0); this.frames = 0; this.hold.clear(); }
    const n = iq.length >> 1;
    if (this.fi.length < n) { this.fi = new Float32Array(n); this.fq = new Float32Array(n); }
    for (let k = 0; k < n; k++) { this.fi[k] = iq[2 * k] + 0.5; this.fq[k] = iq[2 * k + 1] + 0.5; }
    const t0 = this.perf();
    if (this.followClock && Math.abs(this.nowMs() - this.clock()) > 3_000) this.baseMs = this.clock() - this.samples * 1000 / this.rate;
    // a spectrum frame every 50 ms of signal (a frame is shorter than a tone: the average over many shows the burst)
    const N = this.nfft, startMs = this.nowMs();
    for (let off = 0; off + N <= n; off += N) {
      const ms = startMs + off * 1000 / rate;
      if (ms - this.lastFrame < 50) continue;
      this.lastFrame = ms; this.frame(off, ms);
    }
    for (const r of this.readers) {
      const m = r.ddc.maxOut(n);
      if (r.oi.length < m) { r.oi = new Float32Array(m); r.oq = new Float32Array(m); }
      const k = r.ddc.push(this.fi, this.fq, n, r.oi, r.oq);
      r.demod.push(r.oi, r.oq, k);
    }
    this.samples += n;
    const now = this.nowMs();
    // readers that read nothing are let go
    this.readers = this.readers.filter(r => {
      const idle = r.demod.lastWordMs < 0 ? now - r.startMs : r.demod.lock >= 0 ? 0 : now - (r.startMs + r.demod.lastWordMs);
      if (idle < ALE_IDLE_MS) return true;
      r.asm.end(now);
      this.hold.set(Math.round(r.offHz / 500), now + (r.demod.words ? 2_000 : ALE_HOLD_MS));
      return false;
    });
    // what the readers cost: the cap follows it
    const spent = this.perf() - t0, sec = n / rate;
    if (this.readers.length && sec > 0) {
      this.costMs = 0.9 * this.costMs + 0.1 * (spent / sec / this.readers.length);
      if (!this.fixedCap && this.costMs > 0) this.cap = Math.max(1, Math.min(ALE_CAP_MAX, Math.floor(ALE_BUDGET_MS / this.costMs)));
    }
    if (now - this.lastPost >= 500) { this.lastPost = now; this.emit({ type: 'ale', ...this.snapshot(now) }); }
  }

  /** One spectrum frame into the average, and new candidates from it. */
  private frame(off: number, ms: number): void {
    const N = this.nfft, re = new Float32Array(N), im = new Float32Array(N);
    for (let k = 0; k < N; k++) { const w = 0.5 - 0.5 * Math.cos(2 * Math.PI * k / N); re[k] = this.fi[off + k] * w; im[k] = this.fq[off + k] * w; }
    fft(re, im);
    const a = this.frames < 10 ? 1 / (this.frames + 1) : 0.1;
    for (let k = 0; k < N; k++) { const kk = (k + N / 2) % N; this.avg[kk] += a * (re[k] * re[k] + im[k] * im[k] - this.avg[kk]); }
    this.frames++;
    if (this.frames < 12) return;
    this.detect(ms);
  }
  private detect(ms: number): void {
    const N = this.nfft, bin = this.rate / N, P = this.avg;
    const W = Math.max(3, Math.round(1_750 / bin)), half = this.rate * 0.44;
    const lo = Math.max(1, Math.ceil(N / 2 - half / bin)), hi = Math.min(N - W - 1, Math.floor(N / 2 + half / bin) - W);
    const noise = quietQuarter(P.subarray(lo, hi), hi - lo) || 1e-12;
    // the running mean of W bins, and its strongest stretches 3 kHz apart
    const cand: { k: number; v: number }[] = [];
    let s = 0; for (let k = lo; k < lo + W; k++) s += P[k];
    const means = new Float32Array(N);
    for (let k = lo; k < hi; k++) { means[k] = s / W; s += P[k + W] - P[k]; }
    const sep = Math.max(1, Math.round(3_000 / bin));
    for (let k = lo + 1; k < hi - 1; k++) {
      const v = means[k];
      if (v < ALE_DETECT * noise || v < means[k - 1] || v < means[k + 1]) continue;
      // one steady line is not a burst: no bin holds most of the stretch's power
      let mx = 0; for (let j = k; j < k + W; j++) mx = Math.max(mx, P[j]);
      if (mx > 0.6 * v * W) continue;
      const c = cand.find(x => Math.abs(x.k - k) < sep);
      if (c) { if (v > c.v) { c.k = k; c.v = v; } } else cand.push({ k, v });
    }
    cand.sort((x, y) => y.v - x.v);
    for (const c of cand) {
      if (this.readers.length >= this.cap) break;
      // the stretch's middle: the centroid of its power over the noise, a little wider than the window
      let sw = 0, sk = 0;
      for (let j = Math.max(lo, c.k - (W >> 1)); j < Math.min(hi + W, c.k + W + (W >> 1)); j++) { const v = Math.max(0, P[j] - 2 * noise); sw += v; sk += v * j; }
      const offHz = ((sw > 0 ? sk / sw : c.k + W / 2) + 0.5 - N / 2) * bin;
      if (Math.abs(offHz) < 3_000) continue; // the receiver's own DC
      if (this.readers.some(r => Math.abs(r.offHz + r.demod.combHz - offHz) < 2_000 || Math.abs(r.offHz - offHz) < 2_000)) continue;
      const hk = Math.round(offHz / 500), until = this.hold.get(hk) ?? 0;
      if (ms < until) continue;
      this.start(offHz, ms);
    }
    for (const [k, t] of this.hold) if (t < ms) this.hold.delete(k);
  }
  /** A reader on a stretch [offHz] from the center (its middle). */
  start(offHz: number, ms: number): void {
    const ddc = new Ddc(1_400, ALE_FS, 63); ddc.reset(this.rate); ddc.offsetHz = offHz;
    const r = {} as Reader;
    r.offHz = offHz; r.ddc = ddc; r.startMs = ms; r.oi = new Float32Array(0); r.oq = new Float32Array(0); r.dialHz = 0;
    const dial = () => Math.round(this.centerHz + offHz + (Number.isNaN(r.demod.combHz) ? 0 : r.demod.combHz) - ALE_MID_HZ);
    r.asm = new AleAssembler(0, c => this.finished(c, dial()), () => this.ids++);
    r.demod = new AleDemod(ddc.outRate, w => {
      r.dialHz = dial();
      r.asm.hz = r.dialHz;
      const at = r.startMs + w.ms;
      this.words.unshift({ ms: at, hz: r.dialHz, word: w.word, ok: w.ok, bad: w.bad, errors: w.errors });
      if (this.words.length > 500) this.words.length = 500;
      r.asm.push({ ms: at, word: w.word, ok: w.ok, bad: w.bad, errors: w.errors });
    }, lost => r.asm.end(r.startMs + lost));
    this.readers.push(r);
  }
  private finished(c: AleCall, hz: number): void {
    c.hz = hz;
    this.calls.unshift(c); if (this.calls.length > 300) this.calls.length = 300;
  }

  snapshot(now = this.nowMs()) {
    const live = this.readers.map(r => r.asm.peek()).filter((c): c is AleCall => !!c).map(c => ({ ...c, hz: c.hz || 0 }));
    const half = this.rate * 0.44;
    return {
      now, centerHz: this.centerHz, rate: this.rate, spanLo: this.centerHz - half, spanHi: this.centerHz + half,
      live, calls: this.calls.slice(0, 200), words: this.words.slice(0, 200),
      readers: this.readers.map(r => ({ hz: r.dialHz || Math.round(this.centerHz + r.offHz - ALE_MID_HZ), locked: r.demod.lock >= 0, words: r.demod.words })),
      stats: { readers: this.readers.length, cap: this.cap, costMs: Math.round(this.costMs * 10) / 10 },
    };
  }
}
export type AleSnap = ReturnType<AleScanner['snapshot']>;
