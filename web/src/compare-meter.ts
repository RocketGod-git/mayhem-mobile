/**
 * One Compare radio's measuring, off the page's thread, in a small worker of its own (compare.worker.ts): it averages
 * the radio's spectrum.
 *
 * To the worker: `iq` (a block, where its first sample is and how many it holds, and whether samples were lost or
 * skipped just before it), `spec` (start spectrum [seq]: [frames] frames, [per] at most from each block; 0 frames:
 * until `take`), `take`. From it: `spec` (once when the frames are in, or answering a `take`, with how many frames it
 * averages, the samples of the blocks it took them from, and whether samples went missing inside them), and `done`
 * every [ACK_EVERY] blocks taken, so the page never queues many more. An answer carries the [q] it was asked with.
 */

import { accumulatePower, fft, hann, loadIqAt } from './fft.js';
import { FFT_N, dbOf } from './compare.js';

/**
 * The averaged power spectrum of one radio: Hann-windowed FFT frames taken from its blocks, summed until [take]. Bins
 * run low to high frequency (shifted, so bin N/2 is the LO), in dB full scale (a full-scale tone reads 0).
 */
export class SpecAvg {
  private re: Float32Array; private im: Float32Array;
  private win: Float32Array;
  private acc: Float32Array;
  private scale: number;
  frames = 0;

  constructor(readonly n = FFT_N) {
    this.re = new Float32Array(n); this.im = new Float32Array(n);
    this.win = hann(n);
    let s = 0;
    for (let k = 0; k < n; k++) s += this.win[k];
    this.acc = new Float32Array(n);
    this.scale = 1 / (s * 127) ** 2;
  }

  /** Up to [maxFrames] frames from one signed eight-bit I/Q block, spread across it. */
  feed(b: Int8Array, maxFrames = 4): void {
    const n = this.n, fit = Math.floor((b.length >> 1) / n);
    if (fit < 1 || maxFrames < 1) return;
    const take = Math.min(maxFrames, fit), stride = Math.floor(fit / take) * n;
    for (let f = 0; f < take; f++) {
      loadIqAt(b, f * stride, this.re, this.im, this.win);
      fft(this.re, this.im);
      accumulatePower(this.re, this.im, this.acc);
      this.frames++;
    }
  }

  /** The average since the last take, in dBFS per bin, and a fresh start; null before any frame. */
  take(): Float32Array | null {
    if (!this.frames) return null;
    const out = new Float32Array(this.n), k = this.scale / this.frames;
    for (let i = 0; i < this.n; i++) out[i] = dbOf(this.acc[i] * k);
    this.reset();
    return out;
  }

  reset(): void { this.acc.fill(0); this.frames = 0; }
}

/** The worker says how many blocks it has taken every this many. */
export const ACK_EVERY = 4;

export function startMeterWorker(): void {
  const post = (self as unknown as { postMessage: (m: unknown, t?: Transferable[]) => void }).postMessage.bind(self);
  const avg = new SpecAvg();
  let seq = 0, want = 0, per = 0, taken = 0, gap = false;
  // the blocks the spectrum under way was made from: first sample, past the last, and how many
  let from = NaN, to = NaN, samples = 0;
  const send = (q?: number) => {
    const frames = avg.frames, s = avg.take();
    post({ type: 'spec', seq, q, frames, gap, spec: s, from, to, samples }, s ? [s.buffer] : []);
    gap = false; from = NaN; to = NaN; samples = 0;
  };
  self.onmessage = (e: MessageEvent) => {
    const m = e.data;
    switch (m.type) {
      case 'iq': {
        if (++taken % ACK_EVERY === 0) post({ type: 'done', n: taken });
        if (!per) break;
        // samples missing inside a measurement: it no longer covers one stretch of time
        if (m.broke && avg.frames) gap = true;
        avg.feed(new Int8Array(m.buf as ArrayBuffer), want ? Math.min(per, want - avg.frames) : per);
        if (!Number.isFinite(from)) from = m.at;
        to = m.at + m.n; samples += m.n;
        // a spectrum of a set length is answered once: nothing more is gathered until the next is asked for
        if (want && avg.frames >= want) { send(); per = 0; }
        break;
      }
      case 'spec': seq = m.seq; want = m.frames; per = m.per; gap = false; from = NaN; to = NaN; samples = 0; avg.reset(); break;
      case 'take': if (m.seq === seq) send(m.q); else post({ type: 'spec', seq: m.seq, q: m.q, frames: 0, spec: null }); break;
    }
  };
}
