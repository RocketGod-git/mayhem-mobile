/**
 * Airband receiver: every aviation voice channel inside the span at once, each opened on its own voice against its
 * own noise floor and demodulated as AM. It is CB's receiver (VoiceWatch) on a different channel list: an airport's
 * voice channels, or every channel of the band's grid for SCAN BAND, where a channel only shows once it is heard.
 *
 * In MIX every open channel is heard together with the newest talker a little louder; SOLO is the follow of the shared
 * watcher (one channel alone). Mutes are the watcher's too.
 */
import type { Emit } from '../core.js';
import type { WatchPlan } from '../hamplus/engine.js';
import { chanKey } from '../hamplus/tracker.js';
import { VoiceWatch } from '../cb/engine.js';
import { MIL_TUNE_STEP } from './uhf.js';
import { AIR_SCAN_NARROW, AIR_STEP, AIR_STEP_833, airMhz, airSpanHalf, airTrackerPlan, is833 } from './plan.js';

/** In MIX, the talkers who keyed up before the newest are this loud against it. */
export const AIR_OLDER_GAIN = 0.7;
/** How far either side of a channel its bins reach: 25 kHz channels, and 8.33 kHz ones (Hz). */
export const AIR_HALF_HZ = 4_000, AIR_HALF_833_HZ = 3_000;
/** A channel this much weaker than an open neighbor this near is its splatter (the next 25 kHz channel). */
export const AIR_SPLATTER_HZ = 25_000;
/** At most this many idle grid points measure the noise of a short list (an airport's few channels). */
const NOISE_REFS = 240;

export interface AirChanInfo { hz: number; label: string }

export class AirbandEngine extends VoiceWatch {
  /** SCAN BAND: the whole grid is watched and only channels heard are reported. */
  scan = false;
  private readonly names: Map<number, string>;
  /** The band the channels are in: civil VHF, or military UHF (225 to 400 MHz). */
  band: 'vhf' | 'uhf' = 'vhf';
  /** [type]: the snapshot's message type ('airband'; the Military app runs its own on 'milair'). */
  constructor(emit: Emit, sink: (chunk: Float32Array) => void, clock: () => number = () => Date.now(), perf: () => number = () => performance.now(), type = 'airband') {
    const plan: WatchPlan = {
      name: type === 'airband' ? 'Airband' : 'Military air', type, raster: AIR_STEP, inPlan: () => true,
      nfft: rate => 1 << Math.max(12, Math.min(14, Math.ceil(Math.log2(rate / 250)))), spanHalf: airSpanHalf,
      peakSteps: 0, clearSteps: 1, snap: false,
    };
    const names = new Map<number, string>();
    super(plan, { list: [], halfHz: AIR_HALF_HZ, splatterHz: AIR_SPLATTER_HZ, tracker: airTrackerPlan(hz => names.get(Math.round(hz)) ?? '') }, emit, sink, clock, perf);
    this.names = names;
    this.fixedMode = 'AM';
    this.params.mode = 'mix';
    this.centerHz = AIR_SCAN_NARROW;
  }

  /**
   * The channels to watch, with their labels ('' for a plain frequency), whether this is SCAN BAND, and the band. On UHF
   * the channels are 25 kHz apart; a field that publishes a 5 kHz step puts the raster on 5 kHz.
   */
  setChannels(chans: AirChanInfo[], scan: boolean, band: 'vhf' | 'uhf' = 'vhf'): void {
    const list = [...new Set(chans.map(c => Math.round(c.hz)))].sort((a, b) => a - b);
    this.names.clear(); for (const c of chans) if (c.label) this.names.set(Math.round(c.hz), c.label);
    this.band = band;
    if (band === 'uhf') {
      this.plan.raster = list.every(h => h % AIR_STEP === 0) ? AIR_STEP : MIL_TUNE_STEP;
      this.set.halfHz = AIR_HALF_HZ;
    } else {
      const fine = list.some(is833);
      this.plan.raster = fine ? AIR_STEP_833 : AIR_STEP;
      this.set.halfHz = fine ? AIR_HALF_833_HZ : AIR_HALF_HZ;
    }
    this.scan = scan;
    this.setList(list);
    if (this.rate) this.layout();
  }
  /** New labels for the channels watched (the atlas arrived): nothing is retuned and no measurement restarts. */
  setLabels(chans: AirChanInfo[]): void {
    this.names.clear(); for (const c of chans) if (c.label) this.names.set(Math.round(c.hz), c.label);
  }
  /** A short list measures its noise on idle grid points of the span too. */
  protected override layout(): void {
    super.layout();
    if (this.scan) { this.noiseRefs = []; return; }
    const half = this.plan.spanHalf(this.rate) - AIR_STEP, lo = Math.ceil((this.centerHz - half) / AIR_STEP) * AIR_STEP, refs: number[] = [];
    for (let hz = lo; hz <= this.centerHz + half; hz += AIR_STEP) if (!this.list.some(c => Math.abs(c - hz) < AIR_STEP / 2) && Math.abs(hz - this.centerHz) > 10_000) refs.push(hz);
    const step = Math.max(1, Math.ceil(refs.length / NOISE_REFS));
    this.noiseRefs = refs.filter((_, i) => i % step === 0);
  }
  /** MIX: the newest talker at full level, the ones before it a little lower. */
  protected override mixGain(rank: number, of: number): number { return of > 1 && rank < of - 1 ? AIR_OLDER_GAIN : 1; }

  /** The label a channel goes by: `KLAX TWR 133.900`, or the frequency. */
  label(hz: number): string { const n = this.names.get(Math.round(hz)); return n ? `${n} ${airMhz(hz)}` : airMhz(hz); }

  override snapshot(now = this.nowMs()) {
    const s = super.snapshot(now);
    // SCAN BAND reports only the channels heard (open, on the air before, or holding a carrier)
    const heard = new Set(s.tiles.map(t => t.key));
    const chans = this.scan ? s.chans.filter(c => c.inSpan && (c.open || c.steady || heard.has(c.key))) : s.chans;
    return { ...s, chans: chans.map(c => ({ ...c, label: this.label(c.hz), name: this.names.get(Math.round(c.hz)) ?? '' })), scan: this.scan, listed: this.list.length };
  }
}
export type AirSnap = ReturnType<AirbandEngine['snapshot']>;
export { chanKey as airKey };
