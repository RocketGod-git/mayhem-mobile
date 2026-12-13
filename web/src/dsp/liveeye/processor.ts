/**
 * Live Eye, the worker side: the tuned channel mixed down from wherever it sits in the span, brought down to about
 * 250 kHz by the same decimator the Analyzer's channels use, and fed to the eye as unrounded I/Q (the eye narrows it
 * further to the signal and makes its own envelope and discriminator).
 *
 * Out: `leframe` (an EyeSnap, see engine.ts) about 15 times a second.
 * Twin of the Android core/liveeye/LiveEyeProcessor.kt and the Apple Sources/MayhemCore/LiveEye/LiveEyeProcessor.swift.
 */

import type { Emit, IqProcessor } from '../core.js';
import { Baseband } from '../r433/baseband.js';
import { EYE_RATE, LiveEye, type EyeSettings } from './engine.js';

/** Frames a second to the screen. */
const SHOW_HZ = 15;

export class LiveEyeProcessor implements IqProcessor {
  private bb = new Baseband();
  private eye: LiveEye | null = null;
  private rate = 0;
  private off = NaN;
  private center = NaN;
  private settings: EyeSettings = { demod: 'AUTO', symRate: 0 };
  private mixed = new Int8Array(0);
  // the mixer's phasor, carried across buffers
  private cr = 1; private ci = 0;
  private since = 0;

  /**
   * `offset` is where the tuned channel sits from the radio's center, Hz, and `centerHz` the radio's center (the
   * worker's, read every buffer): a change in either puts another signal under the eye.
   */
  constructor(private readonly emit: Emit, private readonly offset: () => number, private readonly centerHz: () => number = () => 0) {}

  reset(rate: number): void {
    this.rate = rate;
    const decim = Math.max(1, Math.round(rate / EYE_RATE));
    this.bb = new Baseband(); this.bb.decim = decim; this.bb.keepIqF = true;
    this.eye = new LiveEye(rate / decim);
    this.eye.set(this.settings);
    this.cr = 1; this.ci = 0; this.off = this.offset(); this.center = this.centerHz(); this.since = 0;
  }

  set(s: EyeSettings): void { this.settings = { ...s }; this.eye?.set(s); }
  clear(): void { this.eye?.clear(); }

  onIq(iq: Int8Array, rate: number): void {
    if (rate !== this.rate || !this.eye) this.reset(rate);
    const eye = this.eye!;
    // a retune moves another signal under the eye: start over
    const off = this.offset(), center = this.centerHz();
    if (off !== this.off || center !== this.center) { this.off = off; this.center = center; this.cr = 1; this.ci = 0; eye.restart('retuned'); }
    const n = iq.length >> 1;
    if (this.mixed.length < iq.length) this.mixed = new Int8Array(iq.length);
    const out = this.mixed;
    if (off === 0) out.set(iq.subarray(0, 2 * n));
    else {
      // the channel down to the center: multiply by e^(-j 2 pi off t), the phasor stepped by a rotation
      const w = -2 * Math.PI * off / rate, dr = Math.cos(w), di = Math.sin(w);
      let cr = this.cr, ci = this.ci;
      for (let k = 0; k < n; k++) {
        const x = iq[2 * k], y = iq[2 * k + 1];
        const r = x * cr - y * ci, q = x * ci + y * cr;
        out[2 * k] = r > 127 ? 127 : r < -128 ? -128 : Math.round(r);
        out[2 * k + 1] = q > 127 ? 127 : q < -128 ? -128 : Math.round(q);
        const nr = cr * dr - ci * di; ci = cr * di + ci * dr; cr = nr;
      }
      // held to unit length, so rounding never lets it grow or shrink over a long run
      const m = Math.hypot(cr, ci) || 1;
      this.cr = cr / m; this.ci = ci / m;
    }
    const b = this.bb.process(out.subarray(0, 2 * n));
    eye.push(b.iqf, b.n);
    this.since += b.n;
    if (this.since >= eye.rate / SHOW_HZ) {
      this.since = 0;
      const s = eye.snapshot();
      this.emit({ type: 'leframe', ...s }, [s.traces.buffer, s.iq.buffer, s.sym.buffer]);
    }
  }
}
