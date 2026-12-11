/**
 * The Military app's receiver: the bands picked, on whatever span the radio is on now. On HF (below 30 MHz) the HFGCS
 * voice watcher and the ALE reader share the span; on UHF the military aviation receiver (Airband's, on its own
 * channels) takes it. The page moves the span between the bands picked.
 */
import type { Emit, IqProcessor } from '../core.js';
import { AirbandEngine } from '../airband/engine.js';
import { AleScanner } from './ale-rx.js';
import { HF_TOP_HZ, HfgcsEngine } from './hfgcs.js';

export type MilBand = 'hfgcs' | 'ale' | 'uhf';
export const MIL_BANDS: MilBand[] = ['hfgcs', 'ale', 'uhf'];

export class MilitaryEngine implements IqProcessor {
  readonly hf: HfgcsEngine; readonly ale: AleScanner; readonly uhf: AirbandEngine;
  /** The bands picked: a band not picked is not run even when its span is up. */
  on: Record<MilBand, boolean> = { hfgcs: true, ale: true, uhf: true };
  private center = 9_870_000;
  constructor(emit: Emit, sink: (chunk: Float32Array) => void, clock: () => number = () => Date.now(), perf: () => number = () => performance.now()) {
    this.hf = new HfgcsEngine(emit, sink, clock, perf);
    this.ale = new AleScanner(emit, clock, perf);
    this.uhf = new AirbandEngine(emit, sink, clock, perf, 'milair');
  }
  get centerHz(): number { return this.center; }
  set centerHz(hz: number) {
    const was = this.onHf;
    this.center = hz;
    // coming back to HF from UHF: what was open there closes, and the measurements start over on the new signal
    if (hz < HF_TOP_HZ) { if (!was || this.hf.centerHz !== hz) { this.hf.centerHz = hz; this.hf.restart(); } if (!was || this.ale.centerHz !== hz) { this.ale.centerHz = hz; this.ale.restart(); } }
    else this.uhf.centerHz = hz;
  }
  /** Whether the span is on HF now. */
  get onHf(): boolean { return this.center < HF_TOP_HZ; }
  reset(_rate: number): void { /* each part resets itself on its first block at a new rate */ }
  onIq(iq: Int8Array, rate: number): void {
    if (this.onHf) {
      if (this.on.hfgcs) this.hf.onIq(iq, rate);
      if (this.on.ale) this.ale.onIq(iq, rate);
    } else if (this.on.uhf) this.uhf.onIq(iq, rate);
  }
}
