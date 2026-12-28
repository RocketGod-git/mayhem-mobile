/**
 * Signal Generator waveforms: one engine feeds both the transmitter (at the radio's 2 Msps) and the live preview
 * (at a rate that fits the signal on screen), so what the screen draws is what goes out. Every wave writes unit
 * baseband I/Q around the tuned frequency; the transmitter moves it onto its digital offset.
 * Twin of the Android core/SigGen.kt.
 */

export type WaveId =
  | 'cw' | 'am' | 'fm'
  | 'sine' | 'square' | 'triangle' | 'sawtooth'
  | 'ook' | 'fsk' | 'fskwide' | 'msk' | 'gfsk' | 'brute'
  | 'chirp' | 'noise' | 'gauss' | 'burst';

/** Which knob a wave reads: RATE is a tone, a symbol rate or a repeat rate; DEV is a deviation, a span or a depth. */
export interface Wave {
  id: WaveId;
  name: string;
  group: 'TONES' | 'SHAPES' | 'DATA' | 'SWEEP · NOISE';
  blurb: string;
  rate: { label: string; unit: string; min: number; max: number; def: number } | null;
  dev: { label: string; unit: string; min: number; max: number; def: number } | null;
  duty: boolean;
}

const tone = (def: number) => ({ label: 'TONE', unit: 'Hz', min: 10, max: 20_000, def });
const sym = (def: number) => ({ label: 'RATE', unit: 'baud', min: 100, max: 100_000, def });
const dev = (def: number, max = 400_000) => ({ label: 'DEVIATION', unit: 'Hz', min: 500, max, def });

export const WAVES: Wave[] = [
  { id: 'cw', name: 'Carrier', group: 'TONES', blurb: 'a pure unmodulated carrier', rate: null, dev: null, duty: false },
  { id: 'am', name: 'AM tone', group: 'TONES', blurb: 'amplitude moved by a tone', rate: tone(1000), dev: null, duty: false },
  { id: 'fm', name: 'FM tone', group: 'TONES', blurb: 'frequency moved by a tone', rate: tone(1000), dev: dev(5000, 100_000), duty: false },
  { id: 'sine', name: 'Sine', group: 'SHAPES', blurb: 'FM by a sine', rate: tone(400), dev: dev(25_000), duty: false },
  { id: 'square', name: 'Square', group: 'SHAPES', blurb: 'FM by a square, two tones', rate: tone(400), dev: dev(25_000), duty: false },
  { id: 'triangle', name: 'Triangle', group: 'SHAPES', blurb: 'FM by a triangle, a back and forth sweep', rate: tone(400), dev: dev(25_000), duty: false },
  { id: 'sawtooth', name: 'Sawtooth', group: 'SHAPES', blurb: 'FM by a ramp, a one way sweep', rate: tone(400), dev: dev(25_000), duty: false },
  { id: 'ook', name: 'OOK', group: 'DATA', blurb: 'random on-off keying, like a key fob', rate: sym(3800), dev: null, duty: false },
  { id: 'fsk', name: '2-FSK', group: 'DATA', blurb: 'random two tone data, narrow', rate: sym(4800), dev: dev(2380, 100_000), duty: false },
  { id: 'fskwide', name: '2-FSK wide', group: 'DATA', blurb: 'random two tone data, wide', rate: sym(4800), dev: dev(47_600, 200_000), duty: false },
  { id: 'msk', name: 'MSK', group: 'DATA', blurb: 'minimum shift keying, the tightest FSK', rate: sym(9600), dev: null, duty: false },
  { id: 'gfsk', name: 'GFSK', group: 'DATA', blurb: 'Gaussian shaped FSK, BT 0.5', rate: sym(9600), dev: dev(25_000, 200_000), duty: false },
  { id: 'brute', name: 'Code walk', group: 'DATA', blurb: '12 bit fixed codes counted up, OOK', rate: { label: 'PULSE', unit: 'µs', min: 100, max: 2000, def: 350 }, dev: null, duty: false },
  { id: 'chirp', name: 'Chirp', group: 'SWEEP · NOISE', blurb: 'a fast linear sweep across the span', rate: { label: 'SWEEPS', unit: '/s', min: 1, max: 20_000, def: 200 }, dev: { label: 'SPAN', unit: 'Hz', min: 1000, max: 900_000, def: 200_000 }, duty: false },
  { id: 'noise', name: 'White noise', group: 'SWEEP · NOISE', blurb: 'flat noise across the span', rate: null, dev: { label: 'SPAN', unit: 'Hz', min: 1000, max: 900_000, def: 100_000 }, duty: false },
  { id: 'gauss', name: 'Gaussian', group: 'SWEEP · NOISE', blurb: 'smooth bell shaped pulses', rate: { label: 'PULSES', unit: '/s', min: 1, max: 50_000, def: 1000 }, dev: null, duty: true },
  { id: 'burst', name: 'Burst', group: 'SWEEP · NOISE', blurb: 'carrier keyed on and off', rate: { label: 'BURSTS', unit: '/s', min: 1, max: 50_000, def: 50 }, dev: null, duty: true },
];
export const waveOf = (id: WaveId) => WAVES.find(w => w.id === id) ?? WAVES[0];

export interface SigParams { wave: WaveId; rate: number; dev: number; duty: number }
export const defaultParams = (id: WaveId): SigParams => {
  const w = waveOf(id);
  return { wave: id, rate: w.rate?.def ?? 0, dev: w.dev?.def ?? 0, duty: 0.5 };
};

/** The span the preview should show for these settings: wide enough for the whole signal, never wider than 2 MHz. */
export function previewSpan(p: SigParams): number {
  let bw: number;
  switch (p.wave) {
    case 'cw': bw = 2000; break;
    case 'am': bw = 2 * p.rate; break;
    case 'fm': case 'sine': case 'square': case 'triangle': case 'sawtooth': bw = 2 * (p.dev + p.rate); break;
    case 'ook': bw = 4 * p.rate; break;
    case 'brute': bw = 4e6 / Math.max(1, p.rate); break;   // a pulse of [rate] µs
    case 'fsk': case 'fskwide': case 'gfsk': bw = 2 * p.dev + 2 * p.rate; break;
    case 'msk': bw = 1.5 * p.rate; break;
    case 'chirp': case 'noise': bw = p.dev; break;
    default: bw = 6 * p.rate / Math.max(0.05, Math.min(1, p.duty));
  }
  return Math.min(2_000_000, Math.max(8000, bw * 2.2));
}

/** A small, fast, repeatable random source (xorshift32), the same on every platform. */
class Rand {
  private s: number;
  constructor(seed = 0x9e3779b9) { this.s = seed >>> 0 || 1; }
  u32(): number { let x = this.s; x ^= x << 13; x >>>= 0; x ^= x >>> 17; x ^= x << 5; x >>>= 0; this.s = x; return x; }
  bit(): boolean { return (this.u32() & 1) === 1; }
  uni(): number { return this.u32() / 4294967296; }
  gauss(): number { const u = Math.max(1e-12, this.uni()), v = this.uni(); return Math.sqrt(-2 * Math.log(u)) * Math.cos(2 * Math.PI * v); }
}

const TAU = 2 * Math.PI;

/** One running waveform. set() takes new settings without a click: the phase carries on. */
export class SigGen {
  private p: SigParams;
  private ph = 0;          // carrier phase
  private mph = 0;         // modulation phase, 0..1
  private symLeft = 0;     // samples left in this symbol
  private bit = 1;         // the current data level, +1 or -1 (0 for OOK off)
  private gfLast = 0;      // the Gaussian filter's output
  private nI = [0, 0, 0, 0]; private nQ = [0, 0, 0, 0]; private nPw = 1e-4;
  private code = 0; private pulse: number[] = []; private pIdx = 0;
  private rnd = new Rand();
  private ramp = 0;

  constructor(p: SigParams, private readonly fs: number) { this.p = { ...p }; }
  get params(): SigParams { return this.p; }
  set(p: SigParams): void { if (p.wave !== this.p.wave) { this.pulse = []; this.pIdx = 0; this.symLeft = 0; } this.p = { ...p }; }

  /** Write n unit-amplitude baseband samples. */
  fill(re: Float32Array, im: Float32Array, n: number): void {
    const p = this.p, fs = this.fs;
    for (let i = 0; i < n; i++) {
      let a = 1, f = 0;
      switch (p.wave) {
        case 'cw': break;
        case 'am': this.mph = (this.mph + p.rate / fs) % 1; a = 0.5 + 0.5 * Math.sin(TAU * this.mph); break;
        case 'fm': case 'sine': this.mph = (this.mph + p.rate / fs) % 1; f = p.dev * Math.sin(TAU * this.mph); break;
        case 'square': this.mph = (this.mph + p.rate / fs) % 1; f = this.mph < 0.5 ? p.dev : -p.dev; break;
        case 'triangle': this.mph = (this.mph + p.rate / fs) % 1; f = p.dev * (this.mph < 0.5 ? 4 * this.mph - 1 : 3 - 4 * this.mph); break;
        case 'sawtooth': this.mph = (this.mph + p.rate / fs) % 1; f = p.dev * (2 * this.mph - 1); break;
        case 'chirp': this.mph = (this.mph + p.rate / fs) % 1; f = (p.dev / 2) * (2 * this.mph - 1); break;
        case 'ook': {
          if (this.symLeft <= 0) { this.symLeft += fs / p.rate; this.bit = this.rnd.bit() ? 1 : 0; }
          this.symLeft--;
          const r = 1 / Math.max(1, fs / p.rate * 0.08);   // a short edge ramp keeps the splatter down
          this.ramp += this.bit ? r : -r; this.ramp = Math.min(1, Math.max(0, this.ramp)); a = this.ramp;
          break;
        }
        case 'fsk': case 'fskwide': case 'msk': {
          if (this.symLeft <= 0) { this.symLeft += fs / p.rate; this.bit = this.rnd.bit() ? 1 : -1; }
          this.symLeft--;
          f = this.bit * (p.wave === 'msk' ? p.rate / 4 : p.dev);
          break;
        }
        case 'gfsk': {
          if (this.symLeft <= 0) { this.symLeft += fs / p.rate; this.bit = this.rnd.bit() ? 1 : -1; }
          this.symLeft--;
          // a one-pole stand-in for the BT 0.5 Gaussian: about 0.3 of a symbol to settle
          const k = 1 - Math.exp(-1 / Math.max(1, 0.3 * fs / p.rate));
          this.gfLast += k * (this.bit - this.gfLast); f = p.dev * this.gfLast;
          break;
        }
        case 'brute': {
          if (this.pIdx >= this.pulse.length) this.nextCode();
          const lvl = this.pulse[this.pIdx];
          if (this.symLeft <= 0) this.symLeft = Math.abs(lvl) * p.rate * 1e-6 * fs;
          a = lvl > 0 ? 1 : 0;
          if (--this.symLeft <= 0) this.pIdx++;
          break;
        }
        case 'noise': {
          // four one-pole stages per rail (-3 dB at half the span, a steep shoulder past it), held at a steady level
          const k = 1 - Math.exp(-TAU * (p.dev / 2) / 0.435 / fs);
          let x = this.rnd.gauss(), y = this.rnd.gauss();
          for (let s = 0; s < 4; s++) { this.nI[s] += k * (x - this.nI[s]); this.nQ[s] += k * (y - this.nQ[s]); x = this.nI[s]; y = this.nQ[s]; }
          this.nPw += 1e-3 * (x * x + y * y - this.nPw);
          const g = 0.45 / Math.sqrt(Math.max(1e-12, this.nPw));
          x *= g; y *= g;
          const m = Math.hypot(x, y); if (m > 1) { x /= m; y /= m; }
          re[i] = x; im[i] = y;
          continue;
        }
        case 'gauss': {
          this.mph = (this.mph + p.rate / fs) % 1;
          const w = Math.max(0.02, p.duty) / 4, d = (this.mph - 0.5) / w;
          a = Math.exp(-0.5 * d * d);
          break;
        }
        case 'burst': {
          this.mph = (this.mph + p.rate / fs) % 1;
          const r = 1 / Math.max(1, fs * 2e-5);
          this.ramp += this.mph < p.duty ? r : -r; this.ramp = Math.min(1, Math.max(0, this.ramp)); a = this.ramp;
          break;
        }
      }
      this.ph += TAU * f / fs; if (this.ph > Math.PI) this.ph -= TAU; else if (this.ph < -Math.PI) this.ph += TAU;
      re[i] = a * Math.cos(this.ph); im[i] = a * Math.sin(this.ph);
    }
  }

  /** The next 12 bit code as Princeton pulses (in units of the pulse width; negative = off), with its sync gap. */
  private nextCode(): void {
    const c = this.code; this.code = (this.code + 1) & 0xfff;
    const out: number[] = [];
    for (let b = 11; b >= 0; b--) { if ((c >> b) & 1) out.push(3, -1); else out.push(1, -3); }
    out.push(1, -31);
    this.pulse = out; this.pIdx = 0; this.symLeft = 0;
  }
}
