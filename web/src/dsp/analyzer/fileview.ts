/**
 * The file view's pictures: a spectrogram of any stretch of a recording (time across, frequency up), and under it
 * the amplitude and the instantaneous frequency, column by column, drawn as each column's lowest and highest.
 *
 * The frequency of a column counts only its samples at half its loudest or more (so a quiet stretch shows the signal's
 * tones, not the noise's). A window of up to 4M samples is read whole and every column is exact. A longer one is drawn in two passes, so
 * a long file shows at once and then fills in: first one FFT at the middle of each column, then up to 16 spread
 * across each column, the loudest of them kept (a short burst inside a wide column still shows). The waveform of
 * such a column comes from the samples those FFTs read.
 *
 * The FFT length follows the zoom: the geometric mean of the length that gives one bin per row of the visible band
 * and four times the samples per column, as a power of two from 64 to 16384. A band picked by the person (`band`)
 * is turned down to zero and averaged over rate / bandwidth samples before the waveform is measured, so the
 * amplitude and frequency are that signal's alone.
 *
 * Twin of core/analyzer/FileView.kt and FileView.swift.
 */

import { fft, hann } from '../../fft.js';

export interface ViewReq {
  /** Samples [t0, t1) of the file, the visible band [f0, f1) Hz from its center, and the picture's size. */
  t0: number; t1: number; f0: number; f1: number; cols: number; rows: number;
  /** The band whose waveform is drawn, Hz from center; none: the whole file. */
  band?: [number, number] | null;
}

export interface ViewTile {
  pass: number;
  c0: number; c1: number;
  /** Power, dB, (c1 - c0) columns of `rows` values each, top row (f1) first. */
  db: Float32Array;
  /** Per column: lowest and highest amplitude (full scale 1.0), and lowest and highest frequency (Hz). */
  amp: Float32Array;
  fq: Float32Array;
  fftN: number;
}

/** Over the noise by this much (amplitude, about 3.5 dB) a column's frequency is drawn. */
export const TRACE_OVER_NOISE = 1.5;

/**
 * The amplitude a column's loudest sample must reach for its frequency to be drawn: 1.5 times the noise (the 20th
 * percentile of the columns' loudest samples, columns not yet drawn left out), and never more than a quarter of the
 * loudest column, so a window that is all signal still shows it. `amp` holds each column's lowest and highest.
 */
export function traceLevel(amp: Float32Array, cols: number): number {
  const tops: number[] = [];
  let top = 0;
  for (let c = 0; c < cols; c++) { const v = amp[2 * c + 1]; if (v > 0) { tops.push(v); if (v > top) top = v; } }
  if (!tops.length) return 0;
  tops.sort((a, b) => a - b);
  const floor = tops[Math.floor(0.2 * (tops.length - 1))];
  return Math.min(0.25 * top, TRACE_OVER_NOISE * floor);
}

/** The FFT length for a view (see the top). */
export function fftLength(q: ViewReq, rate: number): number {
  const w = Math.max(1, q.f1 - q.f0), colSpan = Math.max(1, (q.t1 - q.t0) / q.cols);
  const nf = q.rows * rate / w, nt = 4 * colSpan;
  let n = 64;
  const want = Math.sqrt(nf * nt);
  while (n < want && n < 16384) n *= 2;
  return n;
}

/** A column's power spectrum (dB per row) from `buf` (interleaved floats) at sample `at`, max-held into `out`. */
function spectrum(buf: Float32Array, at: number, N: number, win: Float32Array, re: Float32Array, im: Float32Array, rate: number, q: ViewReq, out: Float32Array, o: number): void {
  const n = buf.length >> 1;
  for (let k = 0; k < N; k++) { const i = at - N / 2 + k; const ok = i >= 0 && i < n; re[k] = ok ? buf[2 * i] * win[k] : 0; im[k] = ok ? buf[2 * i + 1] * win[k] : 0; }
  fft(re, im);
  const w = (q.f1 - q.f0) / q.rows, norm = 1 / (N * N * 0.25);
  for (let r = 0; r < q.rows; r++) {
    const hi = q.f1 - r * w, lo = hi - w;
    let b0 = Math.round(lo / rate * N), b1 = Math.round(hi / rate * N);
    if (b1 <= b0) b1 = b0 + 1;
    let p = 0;
    for (let b = b0; b < b1; b++) { const k = ((b % N) + N) % N; const v = re[k] * re[k] + im[k] * im[k]; if (v > p) p = v; }
    const db = 10 * Math.log10(p * norm + 1e-20);
    if (db > out[o + r]) out[o + r] = db;
  }
}

/** The amplitude and frequency extremes of samples [a, b) of `buf` (turned down by `mix` Hz and averaged over `avg`). */
function wave(buf: Float32Array, a: number, b: number, rate: number, mix: number, avg: number, amp: Float32Array, fq: Float32Array, c: number): void {
  const n = buf.length >> 1;
  let lo = Infinity, hi = -Infinity, flo = Infinity, fhi = -Infinity;
  let sr = 0, si = 0, pr = 0, pi = 0, cnt = 0;
  const step = -2 * Math.PI * mix / rate;
  const ring = new Float32Array(2 * avg);
  const mags: number[] = [], freqs: number[] = [];
  let filled = 0, at = 0;
  for (let i = Math.max(0, a - avg - 1); i < Math.min(n, b); i++) {
    const ph = step * i, cs = Math.cos(ph), sn = Math.sin(ph);
    const x = buf[2 * i] * cs - buf[2 * i + 1] * sn, y = buf[2 * i] * sn + buf[2 * i + 1] * cs;
    if (filled === avg) { sr -= ring[2 * at]; si -= ring[2 * at + 1]; } else filled++;
    ring[2 * at] = x; ring[2 * at + 1] = y; at = (at + 1) % avg;
    sr += x; si += y;
    const zr = sr / filled, zi = si / filled;
    // the samples before the column count only toward the average and the phase step into its first sample
    if (i < a) { pr = zr; pi = zi; cnt++; continue; }
    const m = Math.hypot(zr, zi);
    if (m < lo) lo = m; if (m > hi) hi = m;
    mags.push(m);
    if (cnt++) freqs.push(Math.atan2(zi * pr - zr * pi, zr * pr + zi * pi) * rate / (2 * Math.PI) + mix); else freqs.push(NaN);
    pr = zr; pi = zi;
  }
  // the frequency only where the signal stands: samples at half the column's loudest or more
  for (let k = 0; k < mags.length; k++) { const f = freqs[k]; if (!Number.isNaN(f) && mags[k] >= 0.5 * hi && mags[k] > 1e-6) { if (f < flo) flo = f; if (f > fhi) fhi = f; } }
  amp[2 * c] = lo === Infinity ? 0 : lo; amp[2 * c + 1] = hi === -Infinity ? 0 : hi;
  fq[2 * c] = flo === Infinity ? NaN : flo; fq[2 * c + 1] = fhi === -Infinity ? NaN : fhi;
}

/**
 * Draw a view of a recording read through `read` (interleaved floats for samples [start, start + count)), one tile
 * of columns at a time; `stop` ends it (a newer view asked for).
 */
export async function renderView(read: (start: number, count: number) => Promise<Float32Array>, rate: number, q: ViewReq, emit: (t: ViewTile) => void, stop: () => boolean): Promise<void> {
  const N = fftLength(q, rate), win = hann(N), re = new Float32Array(N), im = new Float32Array(N);
  const span = q.t1 - q.t0, colSpan = span / q.cols;
  const mix = q.band ? (q.band[0] + q.band[1]) / 2 : 0;
  const avg = q.band ? Math.max(1, Math.round(rate / Math.max(1, Math.abs(q.band[1] - q.band[0])))) : 1;
  const TILE = 64;
  const tile = (pass: number, c0: number, c1: number) => ({ pass, c0, c1, db: new Float32Array((c1 - c0) * q.rows).fill(-200), amp: new Float32Array(2 * (c1 - c0)), fq: new Float32Array(2 * (c1 - c0)), fftN: N });
  if (span + N <= 4 << 20) {
    const pad = N, buf = await read(q.t0 - pad, span + 2 * pad);
    for (let c0 = 0; c0 < q.cols; c0 += TILE) {
      if (stop()) return;
      const c1 = Math.min(q.cols, c0 + TILE), t = tile(1, c0, c1);
      for (let c = c0; c < c1; c++) {
        const a = Math.floor(c * colSpan), b = Math.max(a + 1, Math.floor((c + 1) * colSpan));
        const k = Math.max(1, Math.min(16, Math.floor((b - a) / N)));
        for (let j = 0; j < k; j++) spectrum(buf, pad + Math.round(a + (j + 0.5) * (b - a) / k), N, win, re, im, rate, q, t.db, (c - c0) * q.rows);
        wave(buf, pad + a, pad + b, rate, mix, avg, t.amp, t.fq, c - c0);
      }
      emit(t);
      await new Promise(r => setTimeout(r, 0));
    }
    return;
  }
  for (const pass of [1, 2]) {
    for (let c0 = 0; c0 < q.cols; c0 += TILE) {
      if (stop()) return;
      const c1 = Math.min(q.cols, c0 + TILE), t = tile(pass, c0, c1);
      for (let c = c0; c < c1; c++) {
        const a = q.t0 + c * colSpan, k = pass === 1 ? 1 : Math.max(1, Math.min(16, Math.floor(colSpan / N)));
        let lo = Infinity, hi = -Infinity, flo = Infinity, fhi = -Infinity;
        const amp = new Float32Array(2), fq = new Float32Array(2);
        for (let j = 0; j < k; j++) {
          const at = Math.round(a + (j + 0.5) * colSpan / k);
          const buf = await read(at - N / 2, N);
          spectrum(buf, N / 2, N, win, re, im, rate, q, t.db, (c - c0) * q.rows);
          wave(buf, 0, N, rate, mix, avg, amp, fq, 0);
          lo = Math.min(lo, amp[0]); hi = Math.max(hi, amp[1]);
          if (!Number.isNaN(fq[0])) { flo = Math.min(flo, fq[0]); fhi = Math.max(fhi, fq[1]); }
        }
        t.amp[2 * (c - c0)] = lo; t.amp[2 * (c - c0) + 1] = hi;
        t.fq[2 * (c - c0)] = flo === Infinity ? NaN : flo; t.fq[2 * (c - c0) + 1] = fhi === -Infinity ? NaN : fhi;
      }
      emit(t);
      await new Promise(r => setTimeout(r, 0));
    }
    if (colSpan <= N) return;
  }
}

/**
 * The file view's help line: touch wording on a touch screen (pinch, two fingers), the mouse's (wheel, Alt and Shift)
 * otherwise. Android and iPhone/iPad always take the touch one; the web and the Mac ask the pointer. Twin of FileView.kt.
 */
export function fileViewHelp(touch: boolean): string {
  const head = 'SELECT, drag a box over a signal, then ANALYZE reads it as a burst · MEASURE, tap for cursor A, again for B · GRID, drag across one symbol, then drag a line to fit · ';
  return head + (touch
    ? '+ and − zoom time, F+ and F− frequency, or pinch with two fingers · PAN, drag, or move two fingers together'
    : '+ and − zoom time, F+ and F− frequency (or the wheel, Alt+wheel, Shift+wheel to pan) · PAN, drag');
}
