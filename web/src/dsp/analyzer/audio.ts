/**
 * Sound and I/Q, both ways.
 *
 * In: a sound recording (a sound card on a receiver's speaker or line output, a phone's recorder) is a real signal.
 * Its analytic signal, the real samples as I and their Hilbert transform as Q, is a complex signal with the same
 * tones at the same (positive) frequencies, so its magnitude is the keyed tone's envelope and its phase steps give
 * the tone's frequency: an OOK tone keyed on and off, or the two tones of AFSK, then read exactly as an I/Q burst
 * does. The Hilbert transform is a 255-tap FIR (2 / (pi k) at odd offsets k from the middle, 0 at even ones,
 * Hamming windowed); I is the input delayed by the filter's 127 samples so the two line up.
 *
 * Out: a burst (or a whole recording) made audible: the AM envelope (for on-off and amplitude keying) or the FM
 * discriminator (for frequency keying), with its average taken out, peak-normalized, and brought to 48 kHz.
 *
 * Twin of core/analyzer/Audio.kt and Audio.swift.
 */

/** The Hilbert filter's length (odd), and its delay. */
export const HILBERT_TAPS = 255;
export const HILBERT_DELAY = (HILBERT_TAPS - 1) / 2;

let taps: Float32Array | null = null;
/** The Hilbert FIR: h[k] = 2 / (pi k) for odd k, 0 for even k, k = -127..127, times a Hamming window. */
export function hilbertTaps(): Float32Array {
  if (taps) return taps;
  const n = HILBERT_TAPS, m = HILBERT_DELAY, h = new Float32Array(n);
  for (let i = 0; i < n; i++) {
    const k = i - m;
    const w = 0.54 - 0.46 * Math.cos(2 * Math.PI * i / (n - 1));
    h[i] = k % 2 !== 0 ? (2 / (Math.PI * k)) * w : 0;
  }
  taps = h;
  return h;
}

/**
 * The analytic signal of `real[from .. from + count)`: interleaved I, Q floats, `count` samples. Samples outside the
 * array count as zero, so a caller reading a window out of a longer recording passes the whole array (or a slice
 * with `HILBERT_DELAY` samples of margin either side) and gets the same values wherever it cuts.
 */
export function analytic(real: Float32Array, from = 0, count = real.length - from): Float32Array {
  const h = hilbertTaps(), m = HILBERT_DELAY, n = real.length, out = new Float32Array(2 * count);
  for (let j = 0; j < count; j++) {
    const c = from + j;
    out[2 * j] = c >= 0 && c < n ? real[c] : 0;
    let q = 0;
    // h is odd-symmetric and zero at even offsets: Q = sum over odd k of h[m + k] (x[c - k] - x[c + k])
    for (let k = 1; k <= m; k += 2) {
      const a = c - k, b = c + k;
      q += h[m + k] * ((a >= 0 && a < n ? real[a] : 0) - (b >= 0 && b < n ? real[b] : 0));
    }
    out[2 * j + 1] = q;
  }
  return out;
}

/** Stereo to mono for analysis: the left channel. (A receiver's two channels are the same audio; left is what it plays.) */
export function leftOf(interleaved: Float32Array, channels: number): Float32Array {
  if (channels <= 1) return interleaved;
  const n = Math.floor(interleaved.length / channels), out = new Float32Array(n);
  for (let i = 0; i < n; i++) out[i] = interleaved[i * channels];
  return out;
}

/** The rate audio is written at. */
export const AUDIO_RATE = 48_000;

/**
 * Demodulate interleaved I/Q floats at `rate` to sound: 'am' the magnitude, 'fm' the phase step between samples
 * (radians). The mean is removed and the result scaled so its peak is 0.9, then brought to `outRate` (see
 * `resample`).
 */
export function demodToAudio(iq: Float32Array, rate: number, mode: 'am' | 'fm', outRate = AUDIO_RATE): Float32Array {
  const n = iq.length >> 1, x = new Float32Array(n);
  let pr = 0, pi = 0;
  for (let i = 0; i < n; i++) {
    const r = iq[2 * i], q = iq[2 * i + 1];
    if (mode === 'am') x[i] = Math.hypot(r, q);
    else { x[i] = i ? Math.atan2(q * pr - r * pi, r * pr + q * pi) : 0; pr = r; pi = q; }
  }
  let mean = 0;
  for (let i = 0; i < n; i++) mean += x[i];
  mean /= Math.max(1, n);
  let peak = 1e-9;
  for (let i = 0; i < n; i++) { x[i] -= mean; const a = Math.abs(x[i]); if (a > peak) peak = a; }
  for (let i = 0; i < n; i++) x[i] *= 0.9 / peak;
  return resample(x, rate, outRate);
}

/**
 * Change a real signal's rate: averaged over the input samples each output sample stands for (a boxcar, which
 * keeps the loudest aliasing out when slowing down), then read off by linear interpolation.
 */
export function resample(x: Float32Array, rate: number, outRate: number): Float32Array {
  if (Math.abs(rate - outRate) < 1e-6) return x;
  const ratio = rate / outRate, w = Math.max(1, Math.round(ratio));
  let y = x;
  if (w > 1) {
    y = new Float32Array(x.length);
    let s = 0;
    for (let i = 0; i < x.length; i++) { s += x[i]; if (i >= w) s -= x[i - w]; y[i] = s / Math.min(i + 1, w); }
  }
  const m = Math.max(1, Math.floor(x.length / ratio)), out = new Float32Array(m);
  const lag = (w - 1) / 2;
  for (let j = 0; j < m; j++) {
    const t = Math.min(x.length - 1, j * ratio + lag), i = Math.floor(t), f = t - i;
    out[j] = y[i] * (1 - f) + (i + 1 < y.length ? y[i + 1] : y[i]) * f;
  }
  return out;
}

/** The rate sound is brought up to for the capture, whose finder needs about 250 kHz to see a burst (see channels.ts). */
export const CAPTURE_RATE = 250_000;
/** How many times a sound recording at `rate` is upsampled for the capture: the whole number nearest 250 kHz / rate. */
export const upFactor = (rate: number): number => Math.max(1, Math.round(CAPTURE_RATE / rate));
/** The interpolator's reach either side, input samples. */
export const INTERP_HALF = 8;

/**
 * Interleaved I/Q floats `x` (input sample `x0` first) upsampled `k` times: output samples [start, start + count),
 * each the sum over the 16 nearest inputs of x[m] sinc(t/k - m) times a Hann window over ±8 inputs. Inputs outside
 * `x` count as zero, so the caller reads `INTERP_HALF` samples of margin either side.
 */
export function upsample(x: Float32Array, x0: number, k: number, start: number, count: number): Float32Array {
  const out = new Float32Array(2 * count), n = x.length >> 1, H = INTERP_HALF;
  if (k === 1) { for (let j = 0; j < count; j++) { const m = start + j - x0; if (m >= 0 && m < n) { out[2 * j] = x[2 * m]; out[2 * j + 1] = x[2 * m + 1]; } } return out; }
  for (let j = 0; j < count; j++) {
    const u = (start + j) / k, m0 = Math.floor(u);
    let re = 0, im = 0;
    for (let m = m0 - H + 1; m <= m0 + H; m++) {
      const i = m - x0;
      if (i < 0 || i >= n) continue;
      const d = u - m;
      const s = d === 0 ? 1 : Math.sin(Math.PI * d) / (Math.PI * d);
      const w = 0.5 + 0.5 * Math.cos(Math.PI * d / H);
      re += x[2 * i] * s * w; im += x[2 * i + 1] * s * w;
    }
    out[2 * j] = re; out[2 * j + 1] = im;
  }
  return out;
}

/**
 * Demodulation to sound for a whole recording, a block at a time, so any length streams: 'am' the magnitude times
 * `gain`, 'fm' the phase step over pi; then a DC blocker (a one-pole high-pass at about 20 Hz) and the same boxcar
 * and linear interpolation as `resample`, carried across blocks.
 */
export class AudioDemod {
  private pr = 0; private pi = 0; private first = true;
  private dcX = 0; private dcY = 0;
  private box: Float32Array; private boxAt = 0; private boxSum = 0; private boxN = 0;
  private t = 0; private n = 0; private last = 0;
  private readonly ratio: number; private readonly w: number; private readonly r: number;
  constructor(rate: number, private readonly mode: 'am' | 'fm', private readonly gain = 1, outRate = AUDIO_RATE) {
    this.ratio = rate / outRate; this.w = Math.max(1, Math.round(this.ratio)); this.box = new Float32Array(this.w);
    this.r = Math.exp(-2 * Math.PI * 20 / rate);
  }
  push(iq: Float32Array): Float32Array {
    const out: number[] = [];
    for (let i = 0; i < iq.length; i += 2) {
      const re = iq[i], im = iq[i + 1];
      let x: number;
      if (this.mode === 'am') x = Math.hypot(re, im) * this.gain;
      else { x = this.first ? 0 : Math.atan2(im * this.pr - re * this.pi, re * this.pr + im * this.pi) / Math.PI; this.pr = re; this.pi = im; this.first = false; }
      // DC blocker
      const y = x - this.dcX + this.r * this.dcY; this.dcX = x; this.dcY = y;
      // boxcar
      if (this.boxN === this.w) this.boxSum -= this.box[this.boxAt]; else this.boxN++;
      this.box[this.boxAt] = y; this.boxSum += y; this.boxAt = (this.boxAt + 1) % this.w;
      const v = this.boxSum / this.boxN;
      // linear interpolation between input samples n-1 and n
      while (this.t <= this.n) { const f = this.t - (this.n - 1); out.push(this.n ? this.last * (1 - f) + v * f : v); this.t += this.ratio; }
      this.last = v; this.n++;
    }
    return Float32Array.from(out, v => (v > 1 ? 1 : v < -1 ? -1 : v));
  }
}
