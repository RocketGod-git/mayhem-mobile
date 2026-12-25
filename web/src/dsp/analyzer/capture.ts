/**
 * The Analyzer's capture: every burst in the span, kept whole.
 *
 * This is the Devices front end (`r433/channels.ts`) with a recorder on each channel. When something lights up
 * anywhere in the span, a narrow receiver is tuned to it from 12 ms before it began, and everything that receiver
 * hears (its envelope, its discriminator and its own I/Q samples, all at about 250 kHz) is kept until it lets go.
 * Each becomes one captured signal: when, where, how long and how strong.
 *
 * The same burst is also offered to every Devices decoder (rtl_433, ProtoPirate's car keys, Mayhem's remotes and
 * sensors, Z-Wave), so a capture that is a known device says so. Twin of core/analyzer/Capture.kt and Capture.swift.
 */

import type { Emit, IqProcessor } from '../core.js';
import { BurstChannels, MAX_CHANNELS, type BurstChannel } from '../r433/channels.js';
import { KeyDecoders, type KeyReading } from '../r433/keys.js';
import { PulseDetect, exactBursts, type PulseKind } from '../r433/detect.js';
import { R433 } from '../r433/runner.js';
import { REGISTRY, groupOf, type R433Data, type RDevice } from '../r433/device.js';
import type { PulseData } from '../r433/slicers.js';
import { carrierOf, noiseOf, twoMeans } from './demod.js';
import { informative } from './group.js';
import { zwDescribe, zwMatches } from '../r433/zwave.js';
import { ssnDemod } from '../r433/ssn.js';
import { Baseband } from '../r433/baseband.js';
import '../r433/devices/index.js';

export interface Burst {
  id: number;
  /** Seconds since capture started (or into the file, for an import) at the burst's first kept sample. */
  t: number;
  /** Wall-clock time it ended, ms. */
  wall: number;
  /** Offset from the radio's center, Hz. */
  hz: number;
  /** The channel's sample rate. */
  rate: number;
  n: number;
  env: Int16Array;
  fm: Int16Array;
  /** Interleaved I, Q bytes at `rate`. */
  iq: Int8Array;
  /** How long the carrier was up, ms (first rise to last fall). */
  ms: number;
  /** Peak level, dB below full scale, and over the noise before the burst. */
  dbfs: number;
  snr: number;
  /** What the Devices decoders made of it. */
  matches: string[];
  /** The file it came from, for an import. */
  src?: string;
}

/** A burst is kept for at most this long; past it, the rest is not stored (the decoders still hear it). */
export const MAX_BURST_S = 1.0;
/** Carriers shorter than this are clicks, not signals. */
const MIN_BURST_MS = 0.5;
/** Full scale of the envelope (see Baseband). */
const ENV_FULL = 16384;
/**
 * A peak envelope level in dB below full scale, never above 0: the envelope is |I + jQ|, which reaches 3 dB over full
 * scale when I and Q are both at the top (a sound file turned into I/Q does that, as does a radio clipping). Twin of
 * Capture.kt dbfsOf.
 */
export const dbfsOf = (peak: number): number => Math.min(0, 20 * Math.log10(Math.max(1, peak) / ENV_FULL));

/**
 * Two bursts at the same time within 150 kHz are one signal followed twice: an FSK packet's tones and sidebands can
 * light the spectrum wide enough for the finder to open a second channel beside the first. The stronger is kept,
 * or, within 3 dB, the one that hears two tones the further apart (the one centered on the packet).
 */
const SHADOW_HZ = 150_000;
const SHADOW_DB = 3;
/** An overload image: starting within this long of a burst at least this much stronger. */
const IMAGE_ONSET_S = 0.005;
const IMAGE_DB = 10;
/**
 * The receiver's mirror image: a burst at the radio's center mirrored (offset -hz, within MIRROR_HZ) of a burst at
 * least MIRROR_DB stronger that overlaps it in time. A Ford key hopping to 433.593 MHz with the radio at 433.92 shows
 * again at 434.247 MHz, about 16 dB down.
 */
const MIRROR_HZ = 20_000;
const MIRROR_DB = 15;
/** Bursts are held this long after they end (seconds), so a stronger one overlapping them can still claim them. */
const HOLD_S = 0.15;

interface Slot {
  env: Int16Array; fm: Int16Array; iq: Int8Array; n: number; t: number; hz: number; rate: number;
  pd: PulseDetect; keys: KeyDecoders; found: Found;
}

/**
 * What the decoders said of one burst, each label with when it was said (a count kept on the feeding side), so labels
 * the worker adds later still read in the order they were heard. `keys` is written while feeding (the key decoders,
 * a file's exact pulses), `rtl` by whoever runs rtl_433 (the worker, when there is one).
 */
interface Found { keys: [number, string][]; rtl: [number, string][] }
const newFound = (): Found => ({ keys: [], rtl: [] });

/** One ended channel: its samples (the first n count), where and when it was, and what the decoders said so far. */
interface EndOf {
  env: Int16Array; fm: Int16Array; iq: Int8Array; n: number; t: number; hz: number; rate: number;
  found: Found; keys: [number, string][]; end: number; wall: number;
}

/** Runs a job later, in the order given (Kotlin: an Executor; Swift: a serial queue). */
export type Runner = (job: () => void) => void;

let nextId = 1;
/** Silver Spring frames read from a burst's samples carry the label its decoder in the device list gives them. */
const SSN_LABEL = 'sensor: SilverSpring-Mesh';

/** What a decoder said, in a few words. */
export function matchLabel(r: KeyReading): string {
  const what = r.family === 'key' ? 'car key' : r.family === 'remote' ? 'remote' : 'weather';
  return `${what}: ${r.model}${r.id ? ` ${r.id}` : ''}`;
}

/** The word an rtl_433 reading is labeled with, by its protocol's group (see groupOf), as the key decoders label theirs. */
const FAMILY_WORD = { tire: 'tire', key: 'car key', remote: 'remote', weather: 'weather', other: 'sensor' } as const;
export const familyOf = (dev: { name: string; what?: string }): string => FAMILY_WORD[groupOf(dev.name, dev.what ?? '')];

/**
 * What an rtl_433 decoder said, labeled by its family like the others ("tire: Schrader 08E4452"). Its protocol number
 * is internal numbering and stays off the card (the Devices app's DECODER row shows it).
 */
export function deviceLabel(dev: RDevice, d: R433Data): string {
  return `${familyOf(dev)}: ${d.model}${d.id !== undefined ? ` ${d.id}` : ''}`;
}

/** A label from an older session ("protocol 60: Schrader 08E4452") as it reads now ("tire: Schrader 08E4452"); others as they are. */
export function normalizeLabel(label: string): string {
  const m = /^protocol (\d+): (.*)$/.exec(label);
  if (!m) return label;
  const dev = REGISTRY.find(d => d.num === Number(m[1]));
  return `${dev ? familyOf(dev) : 'sensor'}: ${m[2]}`;
}

/** A label's device, for telling two decoders' names for one device apart from two devices: no family word, case, spaces or punctuation. */
export const labelKey = (label: string): string => label.replace(/^[^:]*: /, '').toLowerCase().replace(/[^a-z0-9]/g, '');

/**
 * Labels with each device once: two decoders that name the same device ("weather: Acurite 606TX 28" and rtl_433's
 * "weather: Acurite-606TX 28") read the same once case, spaces and punctuation are set aside. Each device keeps the
 * place of its first label and, of its labels, the one first in plain character order (a space before a hyphen), so
 * the same device reads the same name whichever decoder heard it first (a sound file and its I/Q did not). Twin of
 * Capture.kt.
 */
export function uniqueLabels(labels: string[]): string[] {
  const at = new Map<string, string>();
  for (const l of labels) { const k = labelKey(l), had = at.get(k); if (had === undefined || l < had) at.set(k, l); }
  return [...at.values()];
}

export class AnalyzerCapture implements IqProcessor {
  private readonly channels: BurstChannels;
  private readonly slots: Slot[] = [];
  private readonly radio = new R433();
  private rate = 0;
  private cur = 0;
  /** Samples before the first one seen, for an import that starts part way in. */
  offsetS = 0;
  /** Stop keeping new bursts (the decoders and the finder carry on). */
  paused = false;
  src: string | undefined;
  /**
   * For a file of known pulse widths (a `.sub`): what the decoders made of the pulses heard between two times, in
   * seconds. Set, it stands in for reading the channels, so an import does not depend on the slicer.
   */
  exact: ((t0: number, t1: number) => string[]) | null = null;
  /** Ended bursts not yet passed on, and the last few passed on, for the splatter check. */
  private readonly held: { b: Burst; end: number; spread: number }[] = [];
  private readonly recent: { t0: number; t1: number; hz: number; snr: number; spread: number }[] = [];
  /** When the last bursts started and how strong they were, kept or not, for telling an overload image. */
  private readonly onsets: { t: number; snr: number }[] = [];

  /** Ended channels handed to the worker and not yet released, so a quiet band hands it nothing. */
  private waiting = 0;
  private said = 0;

  /**
   * With no `worker` everything runs as samples are fed (an import, a test), exactly as always. With one, feeding
   * keeps only the channels: finding, tuning, the decoders that read pulses as they come, and the bookkeeping. When a
   * channel lets go, its arrays are handed to the worker as they are (the slot starts fresh ones) and the rest runs
   * there in order: rtl_433 on each pulse burst, Z-Wave over the whole burst, the measurements, the copies to size,
   * holding and releasing, and onBurst. Each release is handed over with the sample time it was asked at, so the
   * bursts and their order are the same either way. Twin of Capture.kt (an Executor there, the DSP thread being the
   * radio's own) and Capture.swift.
   */
  constructor(private readonly onBurst: (b: Burst) => void, private readonly worker?: Runner) {
    this.channels = new BurstChannels((ch, env, fm, n, iq) => this.onChannel(ch, env, fm, n, iq), ch => this.onEnd(ch));
    this.channels.keepIq = true;
    for (let i = 0; i < MAX_CHANNELS; i++) {
      const slot: Slot = {
        env: new Int16Array(0), fm: new Int16Array(0), iq: new Int8Array(0), n: 0, t: 0, hz: 0, rate: 0,
        pd: new PulseDetect(250_000), keys: new KeyDecoders(r => slot.found.keys.push([this.said++, matchLabel(r)])), found: newFound(),
      };
      this.slots.push(slot);
    }
  }

  reset(rate: number): void { this.rate = rate; this.channels.reset(rate); }

  onIq(iq: Int8Array, rate: number): void {
    if (rate !== this.rate) this.reset(rate);
    this.channels.process(iq);
    if (!this.worker) this.release(false, this.now());
    else if (this.waiting > 0) { const t = this.now(); this.worker(() => this.release(false, t)); }
  }

  /** The sample clock, seconds: where the capture is in the recording (or since the radio started). */
  private now(): number { return this.offsetS + this.channels.samples / this.rate; }

  /** Bursts being followed right now, and how many have been since the start, for the status line. */
  active(): number { return this.channels.active(); }
  followed(): number { return this.channels.opened; }

  /** Let every open channel go and pass on everything held: the end of an imported file. */
  finish(): void {
    this.channels.reset(this.rate);
    const t = this.now();
    if (!this.worker) this.release(true, t); else this.worker(() => this.release(true, t));
  }

  /** The seconds a burst spans, for telling which overlap. */
  private static span(b: Burst): [number, number] { return [b.t, b.t + b.n / b.rate]; }

  /**
   * Pass on the held bursts that have ended long enough ago, unless another burst at the same time and nearly the
   * same frequency was far stronger: then this one is that one's splatter (an FSK packet's sidebands open a
   * channel of their own beside it), not a signal.
   */
  private release(all: boolean, now: number): void {
    const beats = (snr: number, spread: number, b: Burst, bSpread: number) => snr > b.snr + SHADOW_DB || (snr > b.snr - SHADOW_DB && spread > bSpread);
    const shadowed = (b: Burst, bSpread: number) => {
      const [a0, a1] = AnalyzerCapture.span(b);
      const over = (t0: number, t1: number, hz: number) => t0 < a1 && t1 > a0 && Math.abs(hz - b.hz) < SHADOW_HZ;
      return this.held.some(h => h.b !== b && over(...AnalyzerCapture.span(h.b), h.b.hz) && beats(h.b.snr, h.spread, b, bSpread))
        || this.recent.some(r => over(r.t0, r.t1, r.hz) && beats(r.snr, r.spread, b, bSpread));
    };
    // A strong signal close to an overloaded radio (a key held at the antenna, gain up) shows up again a few hundred
    // kHz away as weaker copies that start at the same instant. A burst starting within a few ms of one at least
    // 10 dB stronger is such a copy, unless a decoder found something in it. So is the receiver's mirror image of a
    // burst (see MIRROR_HZ).
    const image = (b: Burst) => {
      if (b.matches.length) return false;
      const near = (t: number, snr: number) => Math.abs(t - b.t) < IMAGE_ONSET_S && snr >= b.snr + IMAGE_DB;
      const [a0, a1] = AnalyzerCapture.span(b);
      const mirror = (t0: number, t1: number, hz: number, snr: number) => t0 < a1 && t1 > a0 && Math.abs(hz + b.hz) < MIRROR_HZ && snr >= b.snr + MIRROR_DB;
      return this.held.some(h => h.b !== b && (near(h.b.t, h.b.snr) || mirror(...AnalyzerCapture.span(h.b), h.b.hz, h.b.snr)))
        || this.onsets.some(w => near(w.t, w.snr)) || this.recent.some(r => mirror(r.t0, r.t1, r.hz, r.snr));
    };
    for (let i = 0; i < this.held.length;) {
      const h = this.held[i];
      if (!all && now - h.end < HOLD_S) { i++; continue; }
      const copy = image(h.b);
      this.onsets.push({ t: h.b.t, snr: h.b.snr });
      if (this.onsets.length > 32) this.onsets.shift();
      if (!copy && !shadowed(h.b, h.spread)) {
        const [t0, t1] = AnalyzerCapture.span(h.b);
        this.recent.push({ t0, t1, hz: h.b.hz, snr: h.b.snr, spread: h.spread });
        if (this.recent.length > 16) this.recent.shift();
        this.onBurst(h.b);
      }
      this.held.splice(i, 1);
      if (this.worker) this.waiting--;
    }
  }

  /**
   * A completed rtl_433 burst of the channel being read. Without a worker it is decoded right here; with one, the
   * pulses are copied and decoded there, ahead of the burst's end (the worker runs in order).
   */
  private readonly sink = (kind: PulseKind, pulses: PulseData) => {
    const f = this.slots[this.cur].found, at = this.said++;
    if (!this.worker) { this.decodeInto(f, at, kind, pulses); return; }
    const p: PulseData = { ...pulses, pulse: pulses.pulse.slice(), gap: pulses.gap.slice() };
    this.worker(() => this.decodeInto(f, at, kind, p));
  };

  private decodeInto(f: Found, at: number, kind: PulseKind, pulses: PulseData): void {
    for (const r of this.radio.run(kind, pulses)) if (!r.dev.disabled) f.rtl.push([at, deviceLabel(r.dev, r.data)]);
  }

  private onChannel(ch: BurstChannel, env: Int16Array, fm: Int16Array, n: number, iq?: Int8Array): void {
    const s = this.slots[ch.slot];
    this.cur = ch.slot;
    if (ch.fresh) {
      s.n = 0; s.hz = ch.hz; s.rate = ch.rate; s.found = newFound();
      s.t = this.offsetS + this.channels.startOf(ch.slot) / this.rate;
      s.pd.setSampleRate(ch.rate); s.pd.reset(); s.keys.slicer.reset(ch.rate); s.keys.slicer.flush(); s.keys.reset();
    }
    if (!this.exact) {
      s.pd.process(env, fm, n, this.sink);
      s.keys.slicer.process(env, fm, n);
    }
    const cap = Math.round(ch.rate * MAX_BURST_S);
    const take = Math.min(n, cap - s.n);
    if (take <= 0 || this.paused) return;
    if (s.env.length < s.n + take) {
      let size = Math.max(4096, s.env.length); while (size < s.n + take) size *= 2;
      const e = new Int16Array(size); e.set(s.env.subarray(0, s.n)); s.env = e;
      const f = new Int16Array(size); f.set(s.fm.subarray(0, s.n)); s.fm = f;
      const q = new Int8Array(size * 2); q.set(s.iq.subarray(0, s.n * 2)); s.iq = q;
    }
    s.env.set(env.subarray(0, take), s.n);
    s.fm.set(fm.subarray(0, take), s.n);
    if (iq) s.iq.set(iq.subarray(0, take * 2), s.n * 2);
    s.n += take;
  }

  private onEnd(ch: BurstChannel): void {
    const s = this.slots[ch.slot];
    this.cur = ch.slot;
    s.pd.flush(this.sink);
    s.keys.slicer.flush();
    if (this.exact) for (const m of this.exact(s.t, this.now())) s.found.keys.push([this.said++, m]);
    if (this.paused || s.n < 16) return;
    const e: EndOf = { env: s.env, fm: s.fm, iq: s.iq, n: s.n, t: s.t, hz: s.hz, rate: s.rate, found: s.found, keys: [...s.found.keys], end: this.now(), wall: Date.now() };
    if (!this.worker) { this.measure(e, true); return; }
    // the arrays go to the worker as they are; the slot starts fresh ones for its next burst
    s.env = new Int16Array(0); s.fm = new Int16Array(0); s.iq = new Int8Array(0);
    this.waiting++;
    this.worker(() => { if (!this.measure(e, false)) this.waiting--; });
  }

  /**
   * Z-Wave over the whole burst, then how long, how strong and how far apart its tones are; a burst long enough is
   * held (see release). Inline the slot's arrays are copied to size (the slot keeps them); handed over, they are this
   * burst's own and are trimmed to size here. Returns whether it was held.
   */
  private measure(e: EndOf, copy: boolean): boolean {
    const n = e.n;
    // the labels in the order they were heard (rtl_433's, run on the worker, are all in by now: it runs in order)
    const matches = new Set<string>([...e.keys, ...e.found.rtl].sort((x, y) => x[0] - y[0]).map(x => x[1]));
    for (const f of zwMatches(e.iq, n, e.rate)) matches.add(`Z-Wave: ${f.home} ${f.src}→${f.dst} ${zwDescribe(f).text}`);
    if (ssnDemod(e.iq, n, e.rate).length) matches.add(SSN_LABEL);
    const noise = noiseOf(e.env, n, e.rate);
    const on = carrierOf(e.env, n, noise);
    let a = 0, b = n, peak = 0;
    while (a < n && !on[a]) a++;
    while (b > a && !on[b - 1]) b--;
    const fmOn: number[] = [];
    for (let i = a; i < b; i++) { if (e.env[i] > peak) peak = e.env[i]; if (on[i]) fmOn.push(e.fm[i]); }
    const tones = twoMeans(fmOn);
    const ms = (b - a) / e.rate * 1000;
    if (ms < MIN_BURST_MS) return false;
    const sized = <T extends Int16Array | Int8Array>(x: T, len: number): T => (copy || x.length !== len ? x.slice(0, len) as T : x);
    this.held.push({ end: e.end, spread: tones.b - tones.a, b: {
      id: nextId++, t: e.t, wall: e.wall, hz: e.hz, rate: e.rate, n,
      env: sized(e.env, n), fm: sized(e.fm, n), iq: sized(e.iq, n * 2), ms,
      dbfs: dbfsOf(peak), snr: 20 * Math.log10(Math.max(1, peak) / noise),
      matches: uniqueLabels([...matches]), src: this.src,
    } });
    return true;
  }
}

/**
 * The capture as a worker processor: each burst goes to the interface, its arrays handed over rather than copied,
 * and once a second a status line. The work a burst's end takes (see AnalyzerCapture) is queued and run between
 * buffers, in order, so the buffer a burst ends in costs what its neighbors do (the worker is one thread: the work
 * is the same, it just no longer sits inside a buffer).
 */
export class AnalyzerProcessor implements IqProcessor {
  readonly capture: AnalyzerCapture;
  private lastStats = 0;
  private captured = 0;
  private readonly jobs: (() => void)[] = [];
  private armed = false;
  constructor(private readonly emit: Emit) {
    const later: Runner = job => {
      this.jobs.push(job);
      if (!this.armed) { this.armed = true; setTimeout(() => this.drain(), 0); }
    };
    this.capture = new AnalyzerCapture(b => { this.captured++; emit({ type: 'anburst', burst: b }, [b.env.buffer, b.fm.buffer, b.iq.buffer]); }, later);
  }
  private drain(): void {
    this.armed = false;
    for (let i = 0; i < this.jobs.length; i++) this.jobs[i]();
    this.jobs.length = 0;
  }
  reset(rate: number): void { this.capture.reset(rate); }
  onIq(iq: Int8Array, rate: number): void {
    this.capture.onIq(iq, rate);
    const now = Date.now();
    if (now - this.lastStats >= 1000) {
      this.lastStats = now;
      this.emit({ type: 'anstats', channels: this.capture.active(), followed: this.capture.followed(), captured: this.captured, span: rate });
    }
  }
}

/**
 * Run a whole recording through a fresh capture: an imported .cu8 / .cs8 (or a Flipper .sub turned back into
 * samples). The file is read in the same blocks a radio delivers, then a moment of silence lets the last burst go.
 * Its start is read first on its own behind quiet, for a burst the finder's warm-up would miss (see StartPass).
 */
export function captureFile(iq: Int8Array, rate: number, src: string, onBurst: (b: Burst) => void, exact?: { pulses: number[]; fsk: boolean }): number {
  let count = 0;
  let exactFn: AnalyzerCapture['exact'] = null;
  if (exact) {
    const segs = exactMatches(exact.pulses, exact.fsk);
    exactFn = (t0, t1) => segs.filter(g => g.t0 < t1 && g.t1 > t0).flatMap(g => g.matches);
  }
  const block = 262144;
  // the start first, behind quiet, for a burst in the finder's warm-up (see StartPass)
  const head = iq.subarray(0, 2 * Math.min(iq.length >> 1, startSpan(rate)));
  const sp = new StartPass(rate, src, exactFn, 0, head);
  for (let p = 0; p < head.length; p += block) sp.feed(head.subarray(p, Math.min(head.length, p + block)));
  sp.end();
  const cap = new AnalyzerCapture(b => { if (sp.pass(b)) { count++; onBurst(b); } });
  cap.src = src;
  cap.exact = exactFn;
  cap.reset(rate);
  for (let p = 0; p < iq.length; p += block) cap.onIq(iq.subarray(p, Math.min(iq.length, p + block)), rate);
  // a fifth of a second of quiet so every channel closes on its own (the finder lets go after 60 ms)
  cap.onIq(quietIq(Math.round(rate * 0.2)), rate);
  cap.finish();
  for (const b of sp.rest()) { count++; onBurst(b); }
  return count;
}

/** `samples` of the seeded quiet an import ends with (values -2..2, the same every time), times `gain`. */
export function quietIq(samples: number, gain = 1): Int8Array {
  const quiet = new Int8Array(samples * 2);
  let seed = 1;
  for (let i = 0; i < quiet.length; i++) {
    seed = (seed * 1103515245 + 12345) >>> 0;
    const v = Math.round((((seed >>> 16) % 5) - 2) * gain);
    quiet[i] = v > 127 ? 127 : v < -128 ? -128 : v;
  }
  return quiet;
}

/** How much of an import's start the start pass reads: the finder's warm-up, then room for the longest burst kept. */
const startSpan = (rate: number) => BurstChannels.warmupSamples(rate) + Math.round(rate * (MAX_BURST_S + 0.1));

/**
 * The start of an imported recording read first on its own, behind quiet. The burst finder spends its first 33
 * decisions learning the noise floor and opens nothing meanwhile (34 ms at 250 kHz, 0.21 s at 20 Msps), so a burst in
 * that stretch was missed or cut: an exported burst starts only 12 ms in. Here a fresh capture first reads the seeded
 * quiet, scaled to the noise in the recording's first 5 ms, for the warm-up and about 50 ms more (a whole number of
 * the finder's decisions, so it decides on the same samples as the ordinary read), then the recording's start. Its
 * bursts that begin within the warm-up are candidates. The ordinary read then runs as before, and each burst it
 * passes on that overlaps a candidate (in time, and within SHADOW_HZ):
 *  - starts within one decision of it: the same burst, found by both. The ordinary read's is kept and the
 *    candidate dropped, so a recording whose bursts the ordinary read found whole reads exactly as before;
 *  - starts later: the ordinary read caught only its end. It is dropped and the candidate kept.
 * Candidates left over (the ordinary read missed them) are passed on at the end.
 */
class StartPass {
  private readonly got: Burst[] = [];
  private readonly cap: AnalyzerCapture;
  private readonly warmS: number;
  private readonly stepS: number;
  private cands: Burst[] = [];
  constructor(private readonly rate: number, src: string, exact: AnalyzerCapture['exact'], private readonly startS: number, head: Int8Array) {
    this.cap = new AnalyzerCapture(b => this.got.push(b));
    this.cap.src = src; this.cap.exact = exact;
    this.cap.reset(rate);
    const warm = BurstChannels.warmupSamples(rate), step = warm / 33;
    const lead = warm + Math.ceil(rate * 0.05 / step) * step;
    this.warmS = warm / rate; this.stepS = step / rate;
    // the recording's noise: the 20th percentile of |I + jQ| over its first 5 ms (so a burst keyed up to 80% of that
    // time does not count), as a standard deviation per component (that percentile is 0.668 of it for noise); the
    // seeded quiet's is the square root of 2
    const m = Math.min(head.length >> 1, Math.max(16, Math.round(rate * 0.005)));
    const mag = Float64Array.from({ length: m }, (_, i) => Math.hypot(head[2 * i], head[2 * i + 1])).sort();
    const gain = m ? Math.max(1, mag[Math.floor(m * 0.2)] / 0.668 / Math.SQRT2) : 1;
    this.cap.offsetS = startS - lead / rate;
    this.cap.onIq(quietIq(lead, gain), rate);
  }
  feed(iq: Int8Array): void { for (let q = 0; q < iq.length; q += 2 * 131072) this.cap.onIq(iq.subarray(q, Math.min(iq.length, q + 2 * 131072)), this.rate); }
  /** The start read: the candidates are its bursts that begin within the warm-up. */
  end(): void {
    this.cap.onIq(quietIq(Math.round(this.rate * 0.2)), this.rate);
    this.cap.finish();
    this.cands = this.got.filter(b => b.t < this.startS + this.warmS);
  }
  /** Whether a burst of the ordinary read is passed on (see above). */
  pass(b: Burst): boolean {
    const [a0, a1] = [b.t, b.t + b.n / b.rate];
    const c = this.cands.find(x => x.t < a1 && x.t + x.n / x.rate > a0 && Math.abs(x.hz - b.hz) < SHADOW_HZ);
    if (!c) return true;
    if (b.t - c.t <= this.stepS + 1e-9) { this.cands.splice(this.cands.indexOf(c), 1); return true; }
    return false;
  }
  /** The candidates the ordinary read did not find whole. */
  rest(): Burst[] { return this.cands; }
}

/** A quiet this long (us) parts two bursts of a file, as the finder would part them (it lets go after 60 ms). */
const EXACT_SPLIT_US = 50_000;

/**
 * Every Devices decoder (car keys, remotes and sensors, rtl_433) run on a `.sub` file's own pulse widths, burst by
 * burst, with when each burst sits in the samples `synthesize` makes of the file (its 0.1 s lead, each pulse capped
 * at 0.2 s, as there).
 */
export function exactMatches(pulses: number[], fsk: boolean): { t0: number; t1: number; matches: string[] }[] {
  const out: { t0: number; t1: number; matches: string[] }[] = [];
  const keys = new KeyDecoders(r => cur.add(matchLabel(r)));
  const radio = new R433();
  let cur = new Set<string>();
  let t = 0.1, start = -1, seg: number[] = [];
  const end = (t1: number) => {
    if (!seg.length) return;
    cur = new Set();
    keys.reset(); keys.feedPulses(seg, fsk);
    exactBursts(seg, fsk, (kind, p) => {
      for (const r of radio.run(kind, p)) if (!r.dev.disabled) cur.add(deviceLabel(r.dev, r.data));
    });
    out.push({ t0: start, t1, matches: uniqueLabels([...cur]) });
    seg = []; start = -1;
  };
  for (const p of pulses) {
    const d = Math.min(Math.abs(p), 200_000);
    if (p < 0 && d >= EXACT_SPLIT_US) { end(t); t += d / 1e6; continue; }
    if (start < 0) start = t;
    seg.push(p);
    t += d / 1e6;
  }
  end(t);
  return out;
}

/** What the person keeps: bursts outside these are dropped as they arrive (counted, not shown). */
export interface CaptureFilter {
  /** Absolute frequency range, Hz (0 = no limit). */
  loHz: number; hiHz: number;
  minSnr: number;
  minMs: number; maxMs: number;
  /** Skip bursts a Devices decoder already claims. */
  unknownOnly: boolean;
  /** Keep only bursts that carry data (see hasData): on by default, so spurs and blips don't flood the list. */
  dataOnly: boolean;
  /** Channels the person hid (HIDE on a card), absolute Hz: bursts within HIDE_HZ of one are dropped as they arrive. */
  hidden?: number[];
}
export const NO_FILTER: CaptureFilter = { loHz: 0, hiHz: 0, minSnr: 0, minMs: 0, maxMs: 0, unknownOnly: false, dataOnly: false };
export const DEFAULT_FILTER: CaptureFilter = { ...NO_FILTER, dataOnly: true };

/**
 * Whether a burst looks like a transmission rather than a spur, a blip, or the ripple on a steady signal. A Devices
 * decoder claiming it settles it. Otherwise it must:
 *  - start from quiet: its level while keyed at least 6 dB over its look-back (a carrier that was already on, with
 *    a ripple or sidebands riding on it, is not keyed up from nothing; every decoded burst on record clears 8 dB);
 *  - end: not run to the capture's length limit (a carrier that never stops);
 *  - last 2 ms or more and read as 16 or more bits at 100 kbit/s or less, those bits spanning a quarter of it;
 *  - carry data: at least one frame that is not one short pattern over and over (a ripple sliced into bits reads as
 *    1010… or all ones);
 *  - be keyed in whole symbols: 70% of its pulses within a quarter of a whole number of symbols (every decoded burst
 *    on record does; flicker on a steady signal does not).
 * A plain carrier, two tones with no bits, a 1 ms tick read as 170 kbit/s, a few stray bits in 50 ms of noise, or a
 * steady emitter's modulation all fail.
 */
export function hasData(a: { frames: { bits: string }[]; baud: number; from?: number; to?: number; runs?: { n: number }[]; symUs?: number },
                        b: { ms: number; matches: string[]; env?: Int16Array; n?: number; rate?: number }): boolean {
  if (b.matches.length) return true;
  const bits = a.frames.reduce((n, f) => n + f.bits.length, 0);
  if (!(b.ms >= 2 && bits >= 16 && a.baud > 0 && a.baud <= 100_000)) return false;
  // the bits must fill a fair share of the burst: noise reads as a few stray bits spread over 50 ms, while real frames
  // (repeats and the gaps between them included) cover 40% of it or more
  if (bits / a.baud * 1000 < 0.25 * b.ms) return false;
  if (!a.frames.some(f => f.bits.length >= 16 && informative(f.bits))) return false;
  if (b.env && b.n && b.rate) {
    if (b.n / b.rate >= MAX_BURST_S * 0.95) return false;
    if (a.runs && a.symUs && fitShare(a.runs, a.symUs * b.rate / 1e6) < 0.7) return false;
    if (!fromQuiet(b.env, b.n, b.rate, a.from ?? 0, a.to ?? b.n)) return false;
  }
  return true;
}

/** The share of a burst's pulses (gaps of more than 8 symbols aside) within a quarter of a whole number of symbols `u`. */
export function fitShare(runs: { n: number }[], u: number): number {
  if (!(u > 0)) return 0;
  let ok = 0, all = 0;
  for (const r of runs) {
    const k = r.n / u;
    if (k > 8.5) continue;
    all++;
    const w = Math.max(1, Math.round(k));
    if (Math.abs(k - w) <= 0.25 * w) ok++;
  }
  return all ? ok / all : 0;
}

/**
 * Whether the burst's keyed level is 6 dB over its look-back: the median of its samples where the carrier is up (see
 * carrierOf) in [from, to). (The 75th percentile of all of them, as before, is the noise for a burst keyed less than
 * a quarter of the time, such as an Acurite's 15%.)
 */
export function fromQuiet(env: Int16Array, n: number, rate: number, from: number, to: number): boolean {
  const quiet = noiseOf(env, n, rate);
  const on = carrierOf(env, n, quiet);
  const v: number[] = [];
  for (let i = Math.max(0, from); i < Math.min(n, Math.max(from + 1, to)); i++) if (on[i]) v.push(env[i]);
  if (!v.length) return false;
  v.sort((x, y) => x - y);
  return v[v.length >> 1] >= quiet * 2; // 6 dB, in amplitude
}

/** Whether a burst heard with the radio at `center` gets through. A file with no known center skips the frequency test. */
export function passes(f: CaptureFilter, b: { hz: number; snr: number; ms: number; matches: string[] }, center: number): boolean {
  const hz = center + b.hz;
  if (center && f.loHz && hz < f.loHz) return false;
  if (center && f.hiHz && hz > f.hiHz) return false;
  if (f.minSnr && b.snr < f.minSnr) return false;
  if (f.minMs && b.ms < f.minMs) return false;
  if (f.maxMs && b.ms > f.maxMs) return false;
  if (f.unknownOnly && b.matches.length) return false;
  if (center && hiddenAt(f, hz)) return false;
  return true;
}

/** How close to a hidden channel a burst is hidden with it: 10 kHz either side. */
export const HIDE_HZ = 10_000;

/** Whether the absolute frequency `hz` is on a channel the person hid. Twin of Capture.kt hiddenAt. */
export function hiddenAt(f: CaptureFilter, hz: number): boolean { return (f.hidden ?? []).some(h => Math.abs(h - hz) <= HIDE_HZ); }

/**
 * The filter with the channel at `hz` hidden: rounded to the kHz, kept in order, and unchanged when that channel is
 * already hidden. Twin of Capture.kt hideChannel.
 */
export function hideChannel(f: CaptureFilter, hz: number): CaptureFilter {
  if (!(hz > 0) || hiddenAt(f, hz)) return f;
  return { ...f, hidden: [...(f.hidden ?? []), Math.round(hz / 1000) * 1000].sort((a, b) => a - b) };
}

/** The filter with the hidden channel `hz` shown again. Twin of Capture.kt showChannel. */
export function showChannel(f: CaptureFilter, hz: number): CaptureFilter { return { ...f, hidden: (f.hidden ?? []).filter(h => h !== hz) }; }

/** A channel as HIDE and the FILTER chips name it: "434.400". */
export function channelText(hz: number): string { return (hz / 1e6).toFixed(3); }

/**
 * A recording too big to hold, run through a fresh capture a window at a time: the same blocks a radio delivers
 * (131072 samples, counted from `from`), so a file reads exactly as `captureFile` would read it whole, then the same
 * fifth of a second of quiet, with the same start pass first (see StartPass). `read` hands out signed bytes for
 * samples [start, start + count). Burst times count from the start of the file. `progress` is called with the
 * samples done; `stop` ends it early.
 */
export async function captureSource(read: (start: number, count: number) => Promise<Int8Array>, nSamples: number, rate: number, src: string, onBurst: (b: Burst) => void,
                                     o: { from?: number; to?: number; progress?: (done: number) => void; stop?: () => boolean } = {}): Promise<number> {
  let count = 0;
  const from = Math.max(0, o.from ?? 0), to = Math.min(nSamples, o.to ?? nSamples);
  // the start first, behind quiet, for a burst in the finder's warm-up (see StartPass)
  const head = await read(from, Math.max(0, Math.min(to, from + startSpan(rate)) - from));
  const sp = new StartPass(rate, src, null, from / rate, head);
  sp.feed(head);
  sp.end();
  const cap = new AnalyzerCapture(b => { if (sp.pass(b)) { count++; onBurst(b); } });
  cap.src = src;
  cap.offsetS = from / rate;
  cap.reset(rate);
  const block = 131072, big = block * 16;
  for (let p = from; p < to; p += big) {
    if (o.stop?.()) break;
    const iq = await read(p, Math.min(big, to - p));
    for (let q = 0; q < iq.length; q += 2 * block) cap.onIq(iq.subarray(q, Math.min(iq.length, q + 2 * block)), rate);
    o.progress?.(Math.min(to, p + big) - from);
  }
  cap.onIq(quietIq(Math.round(rate * 0.2)), rate);
  cap.finish();
  for (const b of sp.rest()) { count++; onBurst(b); }
  return count;
}

/** The look-back put before a region analyzed by hand, so the reader has noise to measure the floor on (seconds). */
export const REGION_LEAD_S = 0.015;

/**
 * A region of a recording made into one burst, as if a channel had been tuned to it: `iq` (signed bytes at the file's
 * `rate`, starting `REGION_LEAD_S` or less before the region) is turned down by `hz` and narrowed to about 250 kHz
 * exactly as the capture's channels are (see Baseband), measured as the capture measures a burst, and offered to every
 * Devices decoder as a capture channel offers it (rtl_433, car keys, remotes and sensors, Z-Wave). `t` is when
 * `iq` starts in the file, seconds.
 */
export function burstOf(iq: Int8Array, rate: number, hz: number, t: number, src: string): Burst {
  const n0 = iq.length >> 1, mixed = new Int8Array(iq.length);
  const step = -2 * Math.PI * hz / rate;
  for (let k = 0; k < n0; k++) {
    const c = Math.cos(step * k), s = Math.sin(step * k), I = iq[2 * k], Q = iq[2 * k + 1];
    const yi = Math.round(I * c - Q * s), yq = Math.round(I * s + Q * c);
    mixed[2 * k] = yi > 127 ? 127 : yi < -128 ? -128 : yi;
    mixed[2 * k + 1] = yq > 127 ? 127 : yq < -128 ? -128 : yq;
  }
  const bb = new Baseband();
  bb.keepIq = true;
  bb.decim = Math.max(1, Math.round(rate / 250_000));
  const r = bb.process(mixed);
  const n = r.n, crate = rate / bb.decim;
  const env = r.env.slice(0, n), fm = r.fm.slice(0, n), ciq = r.iq.slice(0, 2 * n);
  const noise = noiseOf(env, n, crate), on = carrierOf(env, n, noise);
  let a = 0, b = n, peak = 0;
  while (a < n && !on[a]) a++;
  while (b > a && !on[b - 1]) b--;
  for (let i = 0; i < n; i++) if (env[i] > peak) peak = env[i];
  // every Devices decoder, as a capture channel runs them: the pulse detector into rtl_433's decoders, the key
  // slicer into the car key, remote and sensor decoders, then Z-Wave on the samples
  const found = new Set<string>();
  const pd = new PulseDetect(crate), keys = new KeyDecoders(r => found.add(matchLabel(r))), radio = new R433();
  const sink = (kind: PulseKind, pulses: PulseData) => {
    for (const r of radio.run(kind, pulses)) if (!r.dev.disabled) found.add(deviceLabel(r.dev, r.data));
  };
  pd.setSampleRate(crate); pd.reset(); keys.slicer.reset(crate); keys.slicer.flush(); keys.reset();
  pd.process(env, fm, n, sink); keys.slicer.process(env, fm, n);
  pd.flush(sink); keys.slicer.flush();
  for (const f of zwMatches(ciq, n, crate)) found.add(`Z-Wave: ${f.home} ${f.src}→${f.dst} ${zwDescribe(f).text}`);
  if (ssnDemod(ciq, n, crate).length) found.add(SSN_LABEL);
  const matches = uniqueLabels([...found]);
  return {
    id: nextId++, t, wall: Date.now(), hz, rate: crate, n, env, fm, iq: ciq, ms: (b - a) / crate * 1000,
    dbfs: dbfsOf(peak), snr: 20 * Math.log10(Math.max(1, peak) / noise), matches, src,
  };
}
