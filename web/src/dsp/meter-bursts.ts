/**
 * The rtl_433 meter decoders, run on one burst at a time. The Utility Meters app's burst finder (MeshDecoder) already
 * finds every burst across the span, wherever it hops, and mixes it to DC; this narrows it to its own channel (about
 * 0.5 MHz, so a meter at a 19.2 MHz span is heard with a channel's noise, not the whole span's), turns it into the
 * envelope and discriminator streams rtl_433's pulse detector reads, and hands the pulses to the meter protocols only:
 * Itron ERT (SCM, SCM+, IDM, NetIDM), Neptune R900, Badger ORION, Master Meter Dialog3G, wireless M-Bus, Apator and
 * RADIAN. The detector needs a couple of milliseconds of quiet to learn the noise before a burst, so the burst is
 * padded with noise at the level measured just before it.
 */
import { R433 } from './r433/runner.js';
import { PulseDetect, PulseKind } from './r433/detect.js';
import { Baseband } from './r433/baseband.js';
import { REGISTRY, type R433Data } from './r433/device.js';
import { ChannelDecimator } from './ham/filters.js';
import { METER_PROTOCOLS } from './meter-data.js';
import './r433/devices/index.js';

/** One meter frame: the reading and, where the same bits read another way too, that reading (IDM as NetIDM, R900 as packed decimal). */
export interface MeterHit { data: R433Data; alt: R433Data | null }

/**
 * Samples of noise the detector sees before the burst (it waits 1024 to learn the floor) and after it (2 ms, then the
 * detector is told the burst is over rather than made to wait out the longest gap limit, IDM's 20 ms).
 */
const LEAD = 2048, TAIL = 2048;
/** The channel the burst arrives in: about 262 kHz, wide enough for every meter (±87 kHz pass). */
const CHANNEL = 262_144;
/**
 * The detector runs at four times that, about 1 MHz, as rtl_433 does above 800 MHz: its envelope filter takes some
 * twenty samples to settle, which at 262 kHz would smear an ERT chip (30 µs) into its neighbors.
 */
const UP = 4;

export class MeterBursts {
  private radio = new R433(REGISTRY.filter(d => METER_PROTOCOLS.includes(d.num)));
  private readonly pd = new PulseDetect(CHANNEL);
  private readonly bb = new Baseband();
  /** Bursts read, and frames found. */
  bursts = 0; frames = 0;
  /** How far the last burst's carrier sat from where it was mixed to, Hz. */
  carrierHz = 0;

  /** The decoders' counts: bursts, frames, near misses by protocol. */
  get stats(): R433['stats'] { return this.radio.stats; }

  /** Only these protocols (tests); null for all of METER_PROTOCOLS. */
  setProtocols(nums: number[] | null): void { this.radio = new R433(REGISTRY.filter(d => (nums ?? METER_PROTOCOLS).includes(d.num))); }

  /** Unit Gaussian noise, made once (a burst's padding is this, scaled to the noise measured before it). */
  private static readonly NOISE: Float32Array = (() => {
    const n = new Float32Array(2 * (LEAD + TAIL));
    let x = 0x2545F491;
    const u = () => { x ^= x << 13; x ^= x >>> 17; x ^= x << 5; return ((x >>> 0) + 0.5) / 4294967296; };
    for (let k = 0; k < n.length; k += 2) { const r = Math.sqrt(-2 * Math.log(u())), t = 2 * Math.PI * u(); n[k] = r * Math.cos(t); n[k + 1] = r * Math.sin(t); }
    return n;
  })();

  /**
   * `x`: the burst mixed to DC at `rate` (interleaved I, Q floats on the int8 scale, at most about 182), `len` samples,
   * with some quiet either side of it. The frames found, each once.
   */
  burst(x: Float32Array, len: number, rate: number): MeterHit[] {
    const chan = new ChannelDecimator(Math.max(1, Math.floor(rate / CHANNEL)));
    const { out: y, n } = chan.process(x, len);
    return this.channel(y.slice(0, 2 * n), n, rate / chan.total);
  }

  /**
   * The same, on a burst already in its own channel: `y` at `fs` (about 262 kHz), `n` samples. `y` is moved onto the
   * burst's carrier in place.
   */
  channel(y: Float32Array, n: number, fs: number): MeterHit[] {
    this.bursts++;
    if (n < 64) return [];
    let peak = 0;
    for (let k = 0; k < n; k++) { const m = Math.hypot(y[2 * k], y[2 * k + 1]); if (m > peak) peak = m; }
    if (peak <= 0) return [];
    // The finder centers a 2-FSK burst on whichever tone lit more bins, up to half the shift off: move it onto its
    // carrier (the mean frequency while it is on), so both tones sit evenly either side of the discriminator's zero.
    let fSum = 0, fN = 0;
    for (let k = 1; k < n; k++) {
      const i1 = y[2 * k], q1 = y[2 * k + 1], i0 = y[2 * k - 2], q0 = y[2 * k - 1];
      if (i1 * i1 + q1 * q1 < 0.25 * peak * peak || i0 * i0 + q0 * q0 < 0.25 * peak * peak) continue;
      fSum += Math.atan2(q1 * i0 - i1 * q0, i1 * i0 + q1 * q0); fN++;
    }
    this.carrierHz = 0;
    if (fN > 64) {
      this.carrierHz = fSum / fN * fs / (2 * Math.PI);
      const w = -fSum / fN, sr = Math.cos(w), si = Math.sin(w);
      let cr = 1, ci = 0;
      for (let k = 0; k < n; k++) {
        const iv = y[2 * k], qv = y[2 * k + 1];
        y[2 * k] = iv * cr - qv * ci; y[2 * k + 1] = iv * ci + qv * cr;
        const t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t;
        if ((k & 1023) === 0) { const gn = 1 / Math.sqrt(cr * cr + ci * ci); cr *= gn; ci *= gn; }
      }
    }
    const g = 90 / peak;
    // the noise: the quietest run of 32 samples in the window (the finder can catch a burst a little late, so what
    // it calls the lead-in can already hold the start of the frame; the window has quiet at both ends regardless)
    let quiet = Infinity;
    for (let a = 0; a + 32 <= n; a += 16) {
      let e = 0;
      for (let k = a; k < a + 32; k++) e += y[2 * k] * y[2 * k] + y[2 * k + 1] * y[2 * k + 1];
      if (e < quiet) quiet = e;
    }
    const noise = Math.sqrt(quiet / 32 / 2);
    const sd = Math.max(0.6, noise * g);
    const total = LEAD + UP * (n - 1) + 1 + TAIL;
    const iq = new Int8Array(2 * total);
    const q8 = (v: number) => v > 127 ? 127 : v < -128 ? -128 : Math.round(v);
    let p = 0;
    const N = MeterBursts.NOISE;
    for (let k = 0; k < 2 * LEAD; k++) iq[p++] = q8(sd * N[k]);
    // up by four, straight lines between samples (the channel is band-limited to a third of its rate, so the images
    // this leaves are well down)
    for (let k = 0; k < n - 1; k++) {
      const i0 = y[2 * k] * g, q0 = y[2 * k + 1] * g, di = (y[2 * k + 2] * g - i0) / UP, dq = (y[2 * k + 3] * g - q0) / UP;
      for (let j = 0; j < UP; j++) { iq[p++] = q8(i0 + j * di); iq[p++] = q8(q0 + j * dq); }
    }
    iq[p++] = q8(y[2 * n - 2] * g); iq[p++] = q8(y[2 * n - 1] * g);
    for (let k = 0; k < 2 * TAIL; k++) iq[p++] = q8(sd * N[2 * LEAD + k]);
    this.bb.decim = 1; this.bb.reset();
    this.pd.setSampleRate(Math.round(fs * UP)); this.pd.reset();
    const found: R433Data[] = [];
    const sink = (kind: PulseKind, pulses: Parameters<R433['run']>[1]) => { for (const r of this.radio.run(kind, pulses)) found.push(r.data); };
    const CH = 16_384;
    for (let s = 0; s < total; s += CH) {
      const e = Math.min(total, s + CH);
      const { env, fm, n: m } = this.bb.process(iq.subarray(2 * s, 2 * e));
      this.pd.process(env, fm, m, sink);
    }
    this.pd.flush(sink);
    // each frame once (a burst the detector splits can read twice), and the second reading of the same bits kept beside the first
    const hits: MeterHit[] = [];
    const seen = new Set<string>();
    const ALT: Record<string, string> = { NETIDM: 'IDM', 'Neptune-R900BCD': 'Neptune-R900' };
    for (const d of found) {
      const k = `${d.model}/${String(d.id)}/${JSON.stringify(d.raw ?? '')}`;
      if (seen.has(k)) continue;
      seen.add(k);
      const primary = ALT[d.model];
      if (primary) {
        const h = hits.find(x => x.data.model === primary && String(x.data.id) === String(d.id));
        if (h) { h.alt = d; continue; }
        if (found.some(x => x.model === primary && String(x.id) === String(d.id))) {
          // the primary comes later in the list: hold this one for it
          hits.push({ data: found.find(x => x.model === primary && String(x.id) === String(d.id))!, alt: d });
          seen.add(`${primary}/${String(d.id)}/${JSON.stringify(found.find(x => x.model === primary && String(x.id) === String(d.id))!.raw ?? '')}`);
          continue;
        }
      }
      hits.push({ data: d, alt: null });
    }
    this.frames += hits.length;
    return hits;
  }
}
