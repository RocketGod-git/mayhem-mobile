/**
 * The Compare screen: two to eight radios at once, each on its own antenna, measured the same way (compare.ts).
 * - LIVE: every radio on one frequency. The spectra lie over each other, a window marks the signal being measured,
 *   a tile per radio reads its SNR (or level) and its difference from radio A, and a strip chart keeps the last two
 *   minutes so you can move or turn an antenna and watch the line follow.
 * - SWEEP: every radio steps across a band together. Signals are found in the stitched spectra and each is read by
 *   every radio; the difference against A is plotted across the band, the band is scored segment by segment, and the
 *   signals are listed (tap one to measure it LIVE).
 * GAIN AUTO gives each radio the gain that puts its own noise well above its converter's, so radios of different
 * makes are each compared at their best; LOW, MID and HIGH give every radio the same nominal gain.
 * Radio A is the one CONNECT opened (main.ts lends it through `Host`); the others are the pool's (multi.ts), which
 * Compare holds while it is open. Each radio is measured in a worker of its own (compare-meter.ts), and every
 * measurement starts on all radios together, once each has settled where it was sent.
 */

import { CRYSTAL_PPM, FFT_N, Layout, MAX_SIGNALS, NO_READING, SWEEP_KEEP, Stitch, crowded, dbOf, findSignals, floorDb, gainMove, leader, lin, median, patchDc, readWindow, segmentDeltas, sweepPlans, type Reading, type Signal } from './compare.js';
import { gainSteps } from './rtlsdr.js';
import { BUS_BYTES, GapLog, LETTERS, Settle, cheapestRate, commonRate, needsOf, silent, wireBytes, type Lease, type Pool, type RadioView, type Receiver, type SettleView } from './multi.js';
import { SERIES, esc, mountRadioRow } from './multi-ui.js';
import { alpha, colors } from './analyzer-paint.js';
import type { Radio } from './radio.js';
import type { Gap } from './delivery.js';
import type { PlutoSdr } from './pluto.js';

export interface Host {
  /** The radio CONNECT opened, while it runs, and its device. */
  main(): Radio | null;
  mainDev(): USBDevice | null;
  /** The main radio to [hz] at [rate], through the app's own state so the dial and the worker follow. */
  tune(hz: number, rate: number): void;
  /** The main radio's gain held at these (its automatic gain off), through the app's state so its gain chip says so. */
  gain(lnaDb: number, vgaDb: number): void;
  /** The main radio's gain settings as they stand, in one string: it differs whenever anything changed them. */
  gainKey(): string;
  /** While set, every receive block of the main radio goes to [block] instead of the app's worker (true: taken), and
   *  its status lines and lost samples are told. */
  tap(block: ((b: Int8Array) => boolean) | null, status?: (s: string) => void, gap?: (g: Gap) => void): void;
  /** The app's frequency readout and dial show [hz], the signal LIVE measures. */
  shown(hz: number): void;
  /** The header: its lamp, and its meter at [frac] of full scale with a caption. */
  face(lamp: string, tone: '' | 'ok' | 'amber', frac: number, caption: string): void;
  /** Where the app's dial is, for LIVE's first frequency. */
  dial(): number;
  showing(): boolean;
}

type Metric = 'snr' | 'level';
type View = 'live' | 'sweep';

const VIEWS: { id: View; word: string; how: string }[] = [
  { id: 'live', word: 'LIVE', how: 'One signal on every radio at once.' },
  { id: 'sweep', word: 'SWEEP', how: 'Every radio steps across a band together.' },
];
/** Window widths to measure a signal in, Hz. */
const BWS: [string, number][] = [['12.5K', 12_500], ['25K', 25_000], ['200K', 200_000], ['1M', 1_000_000]];
/** LIVE runs no faster than this for a window this narrow or narrower: its FFT bins (2 kHz) then resolve the window. */
const NARROW_BW = 25_000, NARROW_RATE = 2_400_000;
/** A narrow window centres on each radio's own peak near the chosen frequency when it stands this far over the floor. */
const OWN_PEAK_DB = 10;
/** Two peaks closer than this in strength are too alike to pick one by. */
const UNCLEAR_DB = 6;
/** Receive gain presets, the same nominal gain on every radio, dB in each radio's own terms (a HackRF's is its LNA and
 *  VGA together, the amplifier off). */
const GAINS: { w: string; hack: number; pluto: number; rtl: number }[] = [
  { w: 'LOW', hack: 26, pluto: 25, rtl: 15 },
  { w: 'MID', hack: 44, pluto: 45, rtl: 30 },
  { w: 'HIGH', hack: 62, pluto: 62, rtl: 42 },
];
/** A HackRF Pro's presets sit this much over a One's (main.ts boardGains). */
const PRO_EXTRA_DB = 28;
/** GAIN AUTO: each radio's gain found for it (compare.ts gainMove). */
const AUTO = -1;
/** FFT frames AUTO reads a radio's noise from, and the most passes it takes. */
const SEEK_FRAMES = 12, SEEK_PASSES = 8;
const BANDS: [string, number, number][] = [
  ['FM', 88, 108], ['AIR', 118, 137], ['2 M', 144, 148], ['MARINE', 156, 163], ['70 CM', 420, 450], ['UHF', 450, 470],
  ['ISM 433', 430, 440], ['800', 851, 869], ['ISM 915', 902, 928], ['0.1–1 GHZ', 100, 1000], ['1–3 GHZ', 1000, 3000],
];
/** Stored bins per radio across a sweep, at most: wider bands store coarser bins, so finding signals stays quick. */
const SWEEP_BINS = 200_000;
/** How often the signals are found again while a sweep runs, ms (and at the end of every sweep). */
const FIND_MS = 2000;
/** CAL takes a signal every radio has heard at this SNR or more over its last readings, its level steady within
 *  this much. */
const CAL_SNR_DB = 6, CAL_SPREAD_DB = 1, CAL_READINGS = 8;
/** Strip chart: two minutes at four readings a second. */
const STRIP = 480, TICK_MS = 250;
/** FFT frames averaged for each step of a sweep. */
const STEP_FRAMES = 24;
/** Segments the band is scored in. */
const SEGMENTS = 12;
/** How long the measuring waits for every radio to stream, and then to settle, before it says which have not. */
const OPEN_WAIT_MS = 20_000, SETTLE_WAIT_MS = 2500, STEP_WAIT_MS = 2500;
/** A LIVE reading needs at least this share of the samples the busiest radio gave: fewer means its samples were
 *  held back part of the time (a retune it is still settling, a stall). */
const MIN_FRAMES = 0.5;
/** A radio with no usable reading this many times running (LIVE readings, SWEEP steps) is measured without: the
 *  others go on, and it joins again once it has one. */
const OUT_AFTER = 3;
/** LIVE keeps this many readings: a gap a driver finds late takes back the readings it fell in. */
const IV_KEEP = 12;
/** LIVE smoothing: each older reading weighs this much of the one after it. */
const IV_DECAY = 0.65;

const mhz = (hz: number, d = 3) => (hz / 1e6).toFixed(d);
const sleep = (ms: number) => new Promise<void>(res => setTimeout(res, ms));
/** LIVE keeps its window this many FFT bins clear of the DC spike. */
const LIVE_GUARD_BINS = 8;
/** Signal finding runs every [FIND_MS] for up to this many stored bins over all radios, less often past it. */
const FIND_BINS = 400_000;
/** Blocks a radio's worker may have waiting at most: past it, blocks are dropped and the stream marked broken. */
const MAX_QUEUE = 16;
const fmtDb = (v: number, sign = false) => (Number.isFinite(v) ? `${sign && v >= 0.05 ? '+' : ''}${(Math.abs(v) < 0.05 ? 0 : v).toFixed(1)}` : '—');
/** A band edge as typed: up to three decimals, none when whole. */
const bandMhz = (hz: number) => String(+(hz / 1e6).toFixed(3));
const fmtBw = (hz: number) => (hz >= 1e6 ? `${(hz / 1e6).toFixed(2)} MHz` : `${+(hz / 1e3).toFixed(1)} kHz`);

/** A gain in dB as the radio's stages take it, in HackRF terms (LNA, VGA): an RTL-SDR has one tuner gain (the VGA
 *  term), a Pluto one RF gain (the sum), a HackRF two stages shared about evenly. */
function stages(r: RadioView, db: number): [number, number] {
  if (r.kind === 'pluto') { const l = Math.min(40, Math.floor(db / 8) * 8); return [l, db - l]; }
  if (r.kind === 'hackrf') { const l = Math.min(40, Math.round(db / 16) * 8); return [l, Math.min(62, Math.round((db - l) / 2) * 2)]; }
  return [0, db];
}

/** One radio's measuring worker, seen from the page. */
class Meter {
  private w: Worker | null;
  /** It is gathering a spectrum now. */
  private on = false;
  private seq = 0;
  private got: Float32Array | null = null;
  doneAt = 0;
  /** The spectrum asked for had samples missing inside it. */
  private gapped = false;
  /** The next block is the first of a measurement: what was skipped before it is the settling, not a gap. */
  private fresh = false;
  /** Questions waiting for the worker's answer, by number, with the timer that gives up on each. */
  private q = 0;
  private waits = new Map<number, { res: (v: unknown) => void; timer: ReturnType<typeof setTimeout> }>();
  /** Blocks sent and blocks the worker has taken, and whether some were dropped since the last sent. */
  private sent = 0;
  private taken = 0;
  private dropped = false;
  /** The samples the spectrum asked for was made from, as the worker counted them. */
  private gotSpan: Span = NO_SPAN;

  constructor(private readonly told: () => void, failed: (why: string) => void) {
    this.w = new Worker('./build/compare-worker.js', { type: 'module' });
    this.w.onerror = () => failed('The measuring worker (build/compare-worker.js) did not load: reload the page.');
    this.w.onmessage = (e: MessageEvent) => {
      const m = e.data as { type: string; seq?: number; q?: number; frames?: number; gap?: boolean; spec?: Float32Array | null; from?: number; to?: number; samples?: number };
      const span: Span = { from: m.from ?? NaN, to: m.to ?? NaN, samples: m.samples ?? 0 };
      // an answer to a question: only the one still waiting takes it, a late one is dropped
      if (m.q) { const w = this.waits.get(m.q); if (w) { this.waits.delete(m.q); clearTimeout(w.timer); w.res({ spec: m.spec ?? null, frames: m.frames ?? 0, gap: !!m.gap, ...span }); } return; }
      if (m.type === 'done') { this.taken = (m as unknown as { n: number }).n; return; }
      // the first answer to a request is its answer
      if (m.type === 'spec' && m.seq === this.seq && this.on && !this.got) { this.got = m.spec ?? null; this.doneAt = performance.now(); this.gapped = !!m.gap; this.gotSpan = span; this.told(); }
    };
  }

  /** Whether it takes blocks now. */
  get wants(): boolean { return !!this.w && this.on && !this.got; }
  /** The spectrum asked for with [spec] is in. */
  get done(): boolean { return !!this.got; }
  get result(): Float32Array | null { return this.got; }
  /** Samples went missing inside it: it does not cover the same stretch of time as the other radios'. */
  get gap(): boolean { return this.gapped; }

  /** A block, given away, its first sample at position [at]: [broke] when blocks before it were skipped or lost. */
  feed(b: Int8Array, broke: boolean, at: number): void {
    if (!this.wants) return;
    // a worker that falls behind is not left to queue without end: what it cannot take is a gap
    if (this.sent - this.taken > MAX_QUEUE) { this.dropped = true; return; }
    // counted before the transfer, which empties [b]
    const n = b.length >> 1;
    const own = b.byteOffset === 0 && b.byteLength === b.buffer.byteLength ? b : b.slice();
    this.w!.postMessage({ type: 'iq', buf: own.buffer, broke: (broke || this.dropped) && !this.fresh, at, n }, [own.buffer]);
    this.sent++; this.dropped = false; this.fresh = false;
  }
  /** The samples the spectrum asked for with [spec] was made from (positions, and how many). */
  get span(): Span { return this.gotSpan; }
  /** A fresh spectrum of [frames] frames (0: until [take]), [per] at most from each block. */
  spec(frames: number, per: number): void {
    this.got = null; this.gapped = false; this.on = true; this.fresh = true; this.gotSpan = NO_SPAN;
    this.w?.postMessage({ type: 'spec', seq: ++this.seq, frames, per });
  }
  /** The spectrum so far, the samples it was made from, whether samples went missing inside it, and a fresh start
   *  (null spectrum: none, or no answer in time). */
  take(): Promise<Taken> {
    return this.ask({ type: 'take', seq: this.seq }).then(v => (v as Taken | null) ?? { spec: null, frames: 0, gap: false, ...NO_SPAN });
  }
  /** Nothing measured until asked again. */
  off(): void { this.on = false; this.got = null; }
  close(): void {
    this.w?.terminate(); this.w = null;
    for (const w of this.waits.values()) { clearTimeout(w.timer); w.res(null); }
    this.waits.clear();
  }

  private ask(m: { type: string; seq?: number }): Promise<unknown> {
    if (!this.w) return Promise.resolve(null);
    const q = ++this.q;
    return new Promise(res => {
      // a worker that never answers must not hold the measuring up
      this.waits.set(q, { res, timer: setTimeout(() => { if (this.waits.delete(q)) res(null); }, 2000) });
      this.w!.postMessage({ ...m, q });
    });
  }
}

/** The stretch of a radio's samples a measurement was made from: positions (NaN: none), and how many it was given. */
interface Span { from: number; to: number; samples: number }
const NO_SPAN: Span = { from: NaN, to: NaN, samples: 0 };
/** LIVE: a point of a radio's history, and when it was read. */
interface HistPoint { snr: number; level: number; t: number }
/** A spectrum taken from a radio's worker: the frames it averages, and whether samples went missing inside it. */
type Taken = { spec: Float32Array | null; frames: number; gap: boolean } & Span;

/** LIVE: one reading of every radio, kept so a gap found late can take it back for all of them. */
interface Interval {
  /** Per radio: its spectrum as power (null: none, or set aside), and its samples. */
  pow: (Float32Array | null)[];
  span: Span[];
  /** The points this reading added to each radio's history. */
  hist: (HistPoint | null)[];
  /** Some radio's reading failed: the reading is left out for every radio. */
  bad: boolean;
}

/** SWEEP: one step measured, waiting until a gap found late can no longer fall in it. */
interface Step { i: number; at: number; bad: Rx[]; rs: { r: Rx; spec: Float32Array; span: Span }[] }

/** One radio in the session: radio A (no [x]) or one of the pool's. */
class Rx {
  readonly meter: Meter;
  /** Radio A's gaps by sample position (an extra's are the pool's). */
  readonly aLog = new GapLog();
  /** Readings (or SWEEP steps) running it had none, and whether it is set aside for that: measured without. */
  misses = 0;
  out = false;
  trying = false;
  probe: { hz: number; expires: number } | null = null;
  /** LIVE: the spectrum, smoothed over about a second, dBFS per bin. */
  spec: Float32Array | null = null;
  /** LIVE: the reading in the window, newest (NO_READING while it has none). */
  read: Reading = NO_READING;
  /** LIVE: SNR and uncalibrated level over time, oldest first; NaN where a reading was missing. */
  hist: HistPoint[] = [];
  /** LIVE: the reading its held offset was found in. */
  shiftFrom: Interval | null = null;
  stitch: Stitch | null = null;
  /** SWEEP: the band plot's columns, as last drawn from [stitch]. */
  cols: { key: string; out: Float32Array } | null = null;
  /** The level offset CAL found against radio A, dB (NaN: none), and the gain it holds for. */
  cal = NaN;
  calGain = NaN;
  rate = 0;
  /** The gain asked of it, and the gain it runs at, dB in its own terms (NaN: not set yet). */
  asked = NaN;
  gainDb = NaN;
  /** Radio A: its first samples since it connected arrived (its bring-up, and so its tuning range, is done). */
  started = false;
  /** LIVE: how far its own window sits from the chosen frequency, Hz: centred on its own peak in a narrow window. */
  shift = 0;
  /** LIVE: signals fill so much of its span that its floor reads high. */
  crowded = false;
  /** LIVE: its own peak is found and held ([shift]), or two peaks in reach were too alike to choose. */
  shiftHeld = false;
  unclear = false;
  constructor(readonly slot: number, readonly radio: RadioView, readonly x: Receiver | null, readonly settle: SettleView, told: () => void, failed: (why: string) => void) {
    this.meter = new Meter(told, failed);
  }
  get letter(): string { return LETTERS[this.slot]; }
  get color(): string { return SERIES[this.slot]; }
  get main(): boolean { return !this.x; }
  get running(): boolean { return this.x ? this.x.status === 'running' : this.radio.running && this.started; }
  /** Its samples are from where it was last sent. */
  get ready(): boolean { return this.running && this.settle.ready; }
  /** Whether it lost samples inside [s]. */
  lost(s: Span): boolean { return Number.isFinite(s.from) && (this.x ? this.x.lostIn(s.from, s.to) : this.aLog.lostIn(s.from, s.to)); }
  /** How long after a gap its driver may take to find it, ms: its delivery meter waits out the reads it keeps queued. */
  get findsGapIn(): number { const q = this.radio.queuedSamples ?? 0, rt = Math.max(1, this.radio.targetRateHz); return 2 * Math.max(300, 1500 * q / rt + 100) + 250; }
}

export class CompareUi {
  view: View = 'live';
  metric: Metric = 'snr';
  gain = AUTO;
  /** LIVE: the signal measured, Hz, and the window around it. */
  freq = 0;
  bw = 200_000;
  /** SWEEP: the band, and whether the sweep runs (PAUSE stops it). */
  startHz = 88e6;
  stopHz = 108e6;
  sweeping = true;
  private rxs: Rx[] = [];
  /** Radio A's retunes, tracked here: the app's own tracking is for its worker. */
  private aSettle = new Settle(() => this.host.main()?.queuedSamples ?? 0, () => this.host.main()?.settled?.() ?? true);
  private aBroke = false;
  /** Radio A's gain settings as Compare last left them: anything else changed them. */
  private aKey = '';
  private lease: Lease | null = null;
  private box: HTMLElement | null = null;
  private row: { redraw: () => void; off: () => void } | null = null;
  private offPool: (() => void) | null = null;
  private offFail: (() => void) | null = null;
  /** A message for something the user did (ADD RADIO, CAL). */
  private note = '';
  /** What the measuring is waiting for, said by the loop itself. */
  private wait = '';
  private rate = 0;
  /** LIVE: where the radios are tuned; the signal sits a quarter span above, clear of the DC spike. */
  private lo = 0;
  private looping = false;
  /** Which measuring loop is current: a mode switch or leaving starts a new one while the old one winds down. */
  private loopId = 0;
  private dirty = false;
  /** Wakes a waiting loop at once when something changes. */
  private wakers = new Set<() => void>();
  /** The extras are parked: the measuring has no use for them now. */
  private parked = false;
  /** Sweep steps left out this sweep because a radio did not measure them, and which radios. */
  private missed = 0;
  private missedBy = new Set<string>();
  private raf = 0;
  /** The loop finding the radios' gains now (0: none). */
  private seeking = 0;
  /** Where CAL was taken. */
  private calHz = 0;
  // SWEEP
  private stepHz = 0;
  /** The two plans sweeps alternate between, and the one running now. */
  private plans: number[][] = [];
  private plan: number[] = [];
  /** The share of the band asked for that two sweeps measure, and the part the radios cannot reach. */
  private coverage = 1;
  private reachNote = '';
  private stepAt = -1;
  private sweeps = 0;
  private stitchKey = '';
  private signals: Signal[] = [];
  private lastFind = 0;
  /** The frequency under the pointer on the main plot (0: none). */
  private cursorHz = 0;
  /** Strip or delta chart: the pointer's fraction across (-1: none). */
  private cursor2 = -1;
  /** The pointer is on the signal list. */
  private listHeld = false;
  /** LIVE: the readings kept, oldest first, and which radios they were taken on. */
  private ivs: Interval[] = [];
  private ivWho = '';
  /** SWEEP: the radios the signals were read on (a radio set aside has no reading). */
  private used: boolean[] = [];
  /** Starts in a row where some radio did not settle in time. */
  private lateTries = 0;
  /** SWEEP: why each segment reads as it does, and the one tapped (-1: none). */
  private segWhy: string[] = [];
  private segAt = -1;
  /** SWEEP: what the summaries were last built from; pointer moves alone do not build them again. */
  private sigVersion = 0;
  private builtFor = '';
  private listFor = '';
  /** SWEEP: steps whose spectrum was too full of signals to read the noise from, this sweep. */
  private crowdedSteps = 0;

  constructor(private readonly host: Host, private readonly pool: Pool) {}

  /** The radio being measured right now, for the dial (0: none). */
  get dialHz(): number { return this.view === 'live' ? this.freq : this.plan[this.stepAt] ?? 0; }
  /** The rate the session runs at, for the app to open at. */
  get openRate(): number { return this.rate || 2_400_000; }

  /** The dial, keypad or step keys moved: LIVE measures there (SWEEP keeps its band). */
  tuneTo(hz: number): void {
    if (!(hz > 0)) return;
    if (this.view !== 'live') { this.note = 'The dial sets LIVE\'s frequency: in SWEEP, the band sets where the radios go.'; this.refresh(); return; }
    this.measureAt(Math.round(hz));
  }

  private poke(): void { for (const f of this.wakers) f(); this.wakers.clear(); }

  // ---- the page ---------------------------------------------------------------------------------------------

  html(): string {
    const seg = (name: string, vals: { v: string; w: string }[], cur: string) => `<div class="seg">${vals.map(x => `<button data-cm${name}="${x.v}" class="${cur === x.v ? 'on' : ''}">${x.w}</button>`).join('')}</div>`;
    const gain = `
      <div class="ctlrow dx-row"><span class="rl">GAIN</span>${seg('gain', [{ v: String(AUTO), w: 'AUTO' }, ...GAINS.map((g, i) => ({ v: String(i), w: g.w }))], String(this.gain))}</div>`;
    const common = `
      <div class="ctlrow dx-row"><span class="rl">READ</span>${seg('metric', [{ v: 'snr', w: 'SNR' }, { v: 'level', w: 'LEVEL' }], this.metric)}<button class="chip" id="cm-cal"></button></div>${gain}`;
    const top = `
      <div class="dx-status" id="cm-status"></div>
      <div id="cm-radios"></div>
      <div class="ctlrow dx-row"><span class="rl">MODE</span>${seg('view', VIEWS.map(v => ({ v: v.id, w: v.word })), this.view)}</div>
      <div class="dx-how">${VIEWS.find(v => v.id === this.view)!.how}</div>
      <div class="cm-tiles" id="cm-tiles"></div>`;
    if (this.view === 'live') return `${top}
      <div class="cm-chart"><div class="cm-cap" id="cm-cap2"></div><canvas id="cm-cv2"></canvas></div>
      <div class="ctlrow dx-row"><span class="rl">FREQ</span><input id="cm-freq" class="txin dx-hz" inputmode="decimal" value="${mhz(this.freq)}" aria-label="Frequency, MHz"><span class="rl">MHZ</span><button class="chip" id="cm-peak">STRONGEST</button></div>
      <div class="ctlrow dx-row"><span class="rl">WIDTH</span>${seg('bw', BWS.map(([w, v]) => ({ v: String(v), w })), String(this.bw))}</div>
      ${common}
      <div class="ctlrow dx-row"><button class="chip" id="cm-clear">CLEAR CHART</button></div>`;
    const bands = BANDS.map(([w, a, z]) => `<button class="chip" data-cmpre="${a}:${z}">${w}</button>`).join('');
    return `${top}
      <div class="cm-chart"><div class="cm-cap" id="cm-cap2"></div><canvas id="cm-cv2"></canvas></div>
      <div class="cm-score" id="cm-score"></div>
      <div class="ctlrow dx-row dx-bands"><span class="rl">BAND</span>${bands}</div>
      <div class="ctlrow dx-row"><span class="rl">FROM</span><input id="cm-start" class="txin dx-hz" inputmode="decimal" value="${bandMhz(this.startHz)}" aria-label="From, MHz"><span class="rl">TO</span><input id="cm-stop" class="txin dx-hz" inputmode="decimal" value="${bandMhz(this.stopHz)}" aria-label="To, MHz"><span class="rl">MHZ</span></div>
      <div class="ctlrow dx-row"><label class="rl" for="cm-step">STEP</label><input id="cm-step" class="txin dx-hz" inputmode="decimal" aria-label="Step, MHz" value="${this.stepHz ? bandMhz(this.stepHz) : ''}"><span class="rl">MHZ</span><button class="chip" id="cm-auto">AUTO</button><span class="rl" id="cm-coverage"></span></div>
      ${common}
      <div class="ctlrow dx-row"><button class="tog" id="cm-go"></button><button class="chip" id="cm-clear">CLEAR</button></div>
      <div class="cm-list" id="cm-list"></div>`;
  }

  mount(root: HTMLElement): void {
    this.box = root.querySelector<HTMLElement>('.cm-controls') ?? root;
    if (!this.freq) { this.freq = this.host.dial() || 100_000_000; const i = this.box.querySelector<HTMLInputElement>('#cm-freq'); if (i) i.value = mhz(this.freq); }
    // Compare holds the pool while it is open: the radios of the last visit open again
    this.lease ??= this.pool.claim('compare');
    if (!this.lease) this.note = `The extra radios are in use by ${this.pool.owner}.`;
    this.offPool ??= this.pool.onChange(() => { this.syncRadios(); if (this.parked) this.park(true); this.poke(); this.schedule(); });
    this.offFail ??= this.pool.onFailure(s => { this.note = s; this.schedule(); });
    this.bind(root);
    this.resume();
  }

  /** Running, if it is not yet and can be: on entry, when a radio connects or is added. */
  resume(): void {
    if (!this.host.showing() || !this.box) return;
    this.syncRadios();
    if (!this.looping) void this.run();
    this.poke();
    this.refresh();
  }

  /** Leaving the app: the loop ends, radio A is handed back and the extras let go, to be opened again next time. */
  close(): void {
    this.loopId++;
    this.looping = false;
    this.poke();
    this.host.tap(null);
    this.row?.off(); this.row = null;
    this.offPool?.(); this.offPool = null;
    this.offFail?.(); this.offFail = null;
    this.parked = false;
    this.lease?.release(); this.lease = null;
    for (const r of this.rxs) r.meter.close();
    this.rxs = [];
    this.clearData();
    if (this.raf) cancelAnimationFrame(this.raf);
    this.raf = 0;
    this.box = null;
  }

  /** A setting the loop must start over for. */
  private changed(): void {
    this.clearData();
    this.dirty = true;
    this.resume();
  }

  private clearData(): void {
    for (const r of this.rxs) { r.hist = []; r.spec = null; r.stitch = null; r.cols = null; r.read = NO_READING; r.shift = 0; r.shiftHeld = false; r.shiftFrom = null; r.unclear = false; r.out = false; r.trying = false; r.probe = null; r.misses = 0; }
    this.plans = []; this.plan = []; this.signals = []; this.used = []; this.stitchKey = ''; this.sweeps = 0; this.stepAt = -1; this.missed = 0; this.missedBy.clear();
    this.sigVersion++; this.segAt = -1; this.crowdedSteps = 0;
  }

  private bind(root: HTMLElement): void {
    const box = this.box!;
    this.builtFor = ''; this.listFor = '';
    box.querySelectorAll<HTMLButtonElement>('[data-cmview]').forEach(b => b.onclick = () => {
      if (b.dataset.cmview === this.view) return;
      this.view = b.dataset.cmview as View; this.note = '';
      this.restart(root);
    });
    box.querySelectorAll<HTMLButtonElement>('[data-cmmetric]').forEach(b => b.onclick = () => { this.metric = b.dataset.cmmetric as Metric; this.refresh(); });
    box.querySelectorAll<HTMLButtonElement>('[data-cmgain]').forEach(b => b.onclick = () => {
      this.gain = Number(b.dataset.cmgain);
      for (const r of this.rxs) this.applyGain(r);
      this.changed();
    });
    // a new width moves the radios: the window must fit clear of the DC spike, and a narrow one runs at a lower rate
    box.querySelectorAll<HTMLButtonElement>('[data-cmbw]').forEach(b => b.onclick = () => { this.bw = Number(b.dataset.cmbw); this.lo = 0; this.changed(); });
    const fi = box.querySelector<HTMLInputElement>('#cm-freq');
    if (fi) {
      const t = () => { const hz = Math.round(Number(fi.value.replace(',', '.')) * 1e6); if (hz > 0) this.measureAt(hz); };
      fi.onchange = t; fi.onkeydown = e => { if (e.key === 'Enter') t(); };
    }
    box.querySelector<HTMLButtonElement>('#cm-peak')?.addEventListener('click', () => this.strongest());
    const setBand = (a: number, z: number) => {
      if (!(a > 0 && z > a && Number.isFinite(a) && Number.isFinite(z))) return;
      this.startHz = a; this.stopHz = z;
      const s = box.querySelector<HTMLInputElement>('#cm-start'), e = box.querySelector<HTMLInputElement>('#cm-stop');
      if (s) s.value = bandMhz(a);
      if (e) e.value = bandMhz(z);
      this.cursorHz = 0;
      this.sweeping = true;
      this.changed();
    };
    box.querySelectorAll<HTMLButtonElement>('[data-cmpre]').forEach(b => b.onclick = () => { const [a, z] = b.dataset.cmpre!.split(':').map(Number); setBand(a * 1e6, z * 1e6); });
    const typed = () => setBand(Number(box.querySelector<HTMLInputElement>('#cm-start')!.value.replace(',', '.')) * 1e6, Number(box.querySelector<HTMLInputElement>('#cm-stop')!.value.replace(',', '.')) * 1e6);
    for (const id of ['#cm-start', '#cm-stop']) { const i = box.querySelector<HTMLInputElement>(id); if (i) { i.onchange = typed; i.onkeydown = e => { if (e.key === 'Enter') typed(); }; } }
    const step = box.querySelector<HTMLInputElement>('#cm-step');
    if (step) {
      const setStep = (value: string) => {
        const hz = Math.round(Number(value.trim().replace(',', '.')) * 1000) * 1000;
        if (value.trim() && (!Number.isSafeInteger(hz) || hz <= 0)) {
          step.setCustomValidity('Enter a positive step in MHz or choose AUTO.');
          step.reportValidity();
          return;
        }
        step.setCustomValidity('');
        this.stepHz = hz;
        step.value = hz ? bandMhz(hz) : '';
        const width = (this.rate || this.pickRate()) * SWEEP_KEEP;
        this.note = hz && hz < width ? `The smallest step at ${(width / SWEEP_KEEP / 1e6).toFixed(1)} Msps is ${bandMhz(width)} MHz, so the sweep steps that far.` : '';
        this.changed();
      };
      step.oninput = () => step.setCustomValidity('');
      step.onchange = () => setStep(step.value);
      step.onkeydown = e => { if (e.key === 'Enter') step.blur(); };
      box.querySelector<HTMLButtonElement>('#cm-auto')!.onclick = () => setStep('');
    }
    box.querySelector<HTMLButtonElement>('#cm-go')?.addEventListener('click', () => {
      this.sweeping = !this.sweeping;
      this.dirty = true;
      this.poke();
      this.refresh();
    });
    box.querySelector<HTMLButtonElement>('#cm-clear')?.addEventListener('click', () => {
      if (this.view === 'live') for (const r of this.rxs) r.hist = [];
      else { this.clearData(); this.dirty = true; }
      this.poke();
      this.refresh();
    });
    box.querySelector<HTMLButtonElement>('#cm-cal')?.addEventListener('click', () => this.calibrate());
    const rl = box.querySelector<HTMLElement>('#cm-radios');
    this.row?.off();
    this.row = rl && this.lease ? mountRadioRow(rl, this.pool, this.lease, () => { const r = this.host.main(); return r ? { radio: r, dev: this.host.mainDev() } : null; }, s => { this.note = s; this.refresh(); }, slot => {
      const r = this.rxs.find(x => x.slot === slot);
      return r && Number.isFinite(r.gainDb) ? `<small>${+r.gainDb.toFixed(1)} dB</small>` : '';
    }) : null;
    const score = box.querySelector<HTMLElement>('#cm-score');
    if (score) score.onclick = e => {
      const c = (e.target as HTMLElement).closest<HTMLElement>('[data-cmseg]');
      if (!c) return;
      const k = Number(c.dataset.cmseg);
      this.segAt = this.segAt === k ? -1 : k;
      this.builtFor = ''; this.listFor = '';
      this.refresh();
    };
    // the signal list: tap one to measure it LIVE
    const list = box.querySelector<HTMLElement>('#cm-list');
    // the list holds still under the pointer, so a row is not redrawn between press and release
    if (list) { list.onpointerenter = () => { this.listHeld = true; }; list.onpointerleave = () => { this.listHeld = false; this.listFor = ''; this.schedule(); }; list.onpointerdown = () => { this.listHeld = true; }; }
    if (list) list.onclick = e => {
      this.listHeld = false;
      const row = (e.target as HTMLElement).closest<HTMLElement>('[data-cmhz]');
      if (!row) return;
      const hz = Number(row.dataset.cmhz), bw = Number(row.dataset.cmbwhz);
      this.freq = Math.round(hz / 1000) * 1000;
      this.bw = BWS.map(([, v]) => v).find(v => v >= bw * 1.2) ?? BWS[BWS.length - 1][1];
      this.lo = 0; this.view = 'live';
      this.restart(root);
    };
    // the plots read out where they are pointed at or tapped; a finger that moves scrolls the page
    const cv = root.querySelector<HTMLCanvasElement>('#cm-cv');
    if (cv) {
      const at = (e: PointerEvent) => {
        const r = cv.getBoundingClientRect();
        const f = (e.clientX - r.left - 48) / (r.width - 48 - 10);
        const [a, z] = this.span();
        this.cursorHz = f >= 0 && f <= 1 ? a + f * (z - a) : 0;
        this.schedule();
      };
      pointer(cv, at, () => { this.cursorHz = 0; this.schedule(); }, e => {
        at(e);
        // LIVE: a tap moves the window onto the signal there (the radios stay put)
        if (this.view !== 'live' || !this.cursorHz) return;
        const hz = this.snapPeak(this.cursorHz);
        if (hz !== null) this.measureAt(hz);
      });
    }
    const cv2 = box.querySelector<HTMLCanvasElement>('#cm-cv2');
    if (cv2) {
      const at = (e: PointerEvent) => { const r = cv2.getBoundingClientRect(), f = (e.clientX - r.left - 44) / (r.width - 44 - 26); this.cursor2 = f >= 0 && f <= 1 ? f : -1; this.schedule(); };
      pointer(cv2, at, () => { this.cursor2 = -1; this.schedule(); }, at);
    }
    this.refresh();
  }

  /** A new mode: the outgoing one stops at once, the screen is drawn again (its controls differ) and a new measuring
   *  loop starts on fresh data. The radios stay as they are. */
  private restart(root: HTMLElement): void {
    this.loopId++; this.looping = false; this.dirty = true; this.seeking = 0;
    for (const r of this.rxs) r.meter.off();
    this.clearData();
    this.poke();
    const box = this.box;
    if (!box) return;
    box.innerHTML = this.html();
    this.bind(root);
    this.resume();
  }

  // ---- the radios -------------------------------------------------------------------------------------------

  /** The session as it stands: radio A while CONNECT has it, and every radio in the pool, opening or not. */
  private syncRadios(): void {
    if (!this.host.showing() || !this.box) return;
    const m = this.host.main(), lease = this.lease;
    const want: { slot: number; radio: RadioView; x: Receiver | null }[] = [];
    if (m) want.push({ slot: 0, radio: m, x: null });
    if (lease?.live) for (const x of this.pool.extras) want.push({ slot: x.slot, radio: x.radio, x });
    const same = want.length === this.rxs.length && want.every((w, i) => this.rxs[i].radio === w.radio && this.rxs[i].x === w.x);
    if (same) { this.row?.redraw(); return; }
    {
      const oldA = this.a?.radio;
      const keep = new Set<Rx>();
      const next = want.map(w => {
        let r = this.rxs.find(o => o.radio === w.radio && o.x === w.x);
        if (!r) r = new Rx(w.slot, w.radio, w.x, w.x ? w.x.settle : this.aSettle, () => this.poke(), why => { this.note = why; this.schedule(); });
        keep.add(r);
        return r;
      });
      for (const r of this.rxs) if (!keep.has(r)) r.meter.close();
      this.rxs = next;
      // every result is for the old set of radios; a calibration still holds for the radios that stay, unless the
      // radio they were all calibrated against changed
      this.clearData();
      this.dirty = true;
      if (this.a?.radio !== oldA) {
        for (const r of this.rxs) { r.cal = NaN; r.calGain = NaN; }
        this.aKey = '';
        this.aSettle.forget();
      }
    }
    if (lease?.live) for (const r of this.rxs) if (r.x) { const rx = r; this.pool.sink(lease, r.x, (b, broke, at) => rx.meter.feed(b, broke, at)); }
    const a = this.rxs.find(r => r.main);
    if (a) {
      // while Compare is open radio A's blocks come here only: the app's worker would compute a waterfall no one sees
      this.host.tap(b => {
        // its first samples: its bring-up is over, so its tuning range is known
        a.started = true;
        const at = a.aLog.block(b.length >> 1);
        if (!this.aSettle.block(b.length >> 1)) { this.aBroke = true; return true; }
        if (a.meter.wants) { a.meter.feed(b, this.aBroke, at); this.aBroke = false; }
        return true;
      }, s => this.aSettle.status(s, performance.now()), g => { this.aBroke = true; a.aLog.gap(g); });
    } else this.host.tap(null);
    this.row?.redraw();
  }

  /** The extras stop streaming while nothing is measured (the bus is free), or come back. */
  private park(on: boolean): void {
    this.parked = on;
    const lease = this.lease;
    if (lease) for (const x of this.pool.extras) { if (on) this.pool.park(lease, x); else this.pool.wake(lease, x); }
  }

  /** A radio's gain range, dB in its own terms. */
  private gainSpan(r: RadioView): [number, number] {
    if (r.kind === 'pluto') { const g = (r as unknown as PlutoSdr).gainRangeDb; return [Math.max(0, g[0]), g[1]]; }
    return r.kind === 'rtlsdr' ? [0, 48] : [0, 102];
  }

  /** One radio's gain to about [db] in its own terms, with any automatic gain of its own off; its gain is then what
   *  its stages give. Radio A's goes through the app, which keeps what it had to give back when Compare closes. */
  private setGainDb(rx: Rx, db: number): void {
    const r = rx.radio, [lo, hi] = this.gainSpan(r);
    db = Math.round(Math.max(lo, Math.min(hi, db)));
    const [l, v] = stages(r, db);
    if (rx.x) { if (db !== rx.asked && this.lease) this.pool.setGain(this.lease, rx.x, l, v); }
    else if (db !== rx.asked || this.host.gainKey() !== this.aKey) { this.host.gain(l, v); this.regain(rx); }
    rx.asked = db;
    if (!rx.x) this.aKey = this.host.gainKey();
    this.followGain(rx);
  }

  /** What a radio really runs at: an RTL-SDR's tuner and a Pluto's gain table round what is asked, and a Pluto's
   *  ceiling moves with the band. A change here means a calibration taken before it no longer holds. */
  private followGain(rx: Rx): void {
    const r = rx.radio, db = rx.asked;
    if (!Number.isFinite(db)) return;
    const [l, v] = stages(r, db);
    const now = r.kind === 'pluto' ? (r as unknown as PlutoSdr).gainDb : r.kind === 'rtlsdr' ? gainSteps(Math.round(v * 10)).total / 10 : l + v;
    if (now === rx.gainDb) return;
    rx.gainDb = now;
    this.checkCal(rx);
  }

  /** The chosen gain on one radio: its preset, or under AUTO the gain last found for it (MID before any was). */
  private applyGain(rx: Rx): void {
    const r = rx.radio, k = r.kind === 'pluto' ? 'pluto' : r.kind === 'rtlsdr' ? 'rtl' : 'hack';
    // a HackRF Pro needs about 28 dB more than a One for the same level, as the app's own presets allow for
    const pro = r.kind === 'hackrf' && /pro/i.test(r.label) ? PRO_EXTRA_DB : 0;
    this.setGainDb(rx, this.gain === AUTO ? (Number.isFinite(rx.asked) ? rx.asked : GAINS[1][k] + pro) : GAINS[this.gain][k] + pro);
  }

  /** Radio A's gain changed where it is: the samples from before the change are skipped (an extra's are, by the
   *  pool). */
  private regain(rx: Rx): void { this.aSettle.request(this.aSettle.target, performance.now(), silent(rx.radio)); }

  /** Radio A's gain was changed outside Compare (the RADIO panel): its calibration and every other radio's no longer
   *  hold, and the measuring starts over on Compare's own gains. */
  private aGainMoved(): boolean {
    if (!this.aKey || this.aLost() || this.host.gainKey() === this.aKey) return false;
    for (const r of this.rxs) { r.cal = NaN; r.calGain = NaN; }
    this.note = 'Radio A\'s gain, correction or filter was changed outside Compare. Compare sets its own gain again; CAL again to use LEVEL.';
    const a = this.rxs.find(r => r.main);
    if (a) a.asked = NaN;
    this.aKey = '';
    this.dirty = true;
    return true;
  }

  /** Radio A disconnected, or another took its place, since the session was set up. */
  private aLost(): boolean { const a = this.a; return !a || this.host.main() !== a.radio; }

  /** What every measuring loop stops for: the loop ended, a setting changed, a radio joined or left, radio A went,
   *  a radio's tuning range changed (a Pluto learns its own at bring-up), or A's gain was changed elsewhere. */
  private cutFor(alive: () => boolean, n: number): () => boolean {
    const reach = this.reachKey();
    return () => !alive() || this.dirty || this.rxs.length !== n || this.aLost() || this.reachKey() !== reach || this.aGainMoved();
  }
  private reachKey(): string { return this.rxs.map(r => `${r.radio.limits.minHz}:${r.radio.limits.maxHz}`).join(','); }

  /**
   * GAIN AUTO: every radio on [hz], each one's gain moved until its own noise sits where its converter's noise is far
   * under it (or its range ends), then held there while the measurement runs. A calibration holds the gains it was
   * taken at, so AUTO does not move them while one exists. False when it was cut short.
   */
  private async seekGain(alive: () => boolean, id: number, hz: number): Promise<boolean> {
    // a calibration holds the gains it was taken at: those radios keep theirs, a radio added since is still sought
    const calibrated = this.rxs.some(r => !r.main && this.calHolds(r));
    const seek = this.rxs.filter(r => !(calibrated && this.calHolds(r)));
    if (this.gain !== AUTO || !seek.length) return true;
    const cut = this.cutFor(alive, this.rxs.length);
    this.seeking = id;
    this.refresh();
    try {
      const open = new Set(seek);
      for (const r of this.rxs) this.place(r, hz);
      for (let pass = 0; pass < SEEK_PASSES && open.size; pass++) {
        if (!(await this.together(alive, cut, [...open]))) { if (cut()) return false; break; }
        for (const r of open) r.meter.spec(SEEK_FRAMES, 4);
        await this.until(alive, () => cut() || [...open].every(r => r.meter.done), 3000);
        if (cut()) return false;
        let moved = false;
        for (const r of [...open]) {
          const s = r.meter.result;
          if (!s) continue;
          patchDc(s);
          const was = r.asked;
          this.setGainDb(r, was + gainMove(s));
          if (r.asked === was) { open.delete(r); continue; }
          moved = true;
        }
        // nothing moved and some radio gave no samples: waiting longer will not change that
        if (!moved && open.size) break;
        this.schedule();
      }
      return !cut();
    } finally {
      if (this.seeking === id) this.seeking = 0;
      this.schedule();
    }
  }

  /** The session's rate: what every radio in it can run at together; for a narrow LIVE window, the rate up to
   *  [NARROW_RATE] that moves the fewest bytes (its FFT bins then resolve the window). */
  private pickRate(): number { return this.rateFor(this.view, this.bw); }
  private rateFor(view: View, bw: number): number {
    const needs = this.rxs.map(r => needsOf(r.radio));
    return view === 'live' && bw <= NARROW_BW ? cheapestRate(needs, NARROW_RATE) : commonRate(needs);
  }
  /** Bytes a second over USB at the session's rate, when that is over the budget (0 when it fits). */
  private overBus(): number {
    const t = this.rxs.reduce((a, r) => a + wireBytes(needsOf(r.radio), this.rate), 0);
    return t > BUS_BYTES ? t : 0;
  }
  /** The frequencies every radio in the session reaches, and the radios that set each end. */
  private reach(): [number, number] {
    return [Math.max(0, ...this.rxs.map(r => r.radio.limits.minHz)), Math.min(...this.rxs.map(r => r.radio.limits.maxHz))];
  }

  /** One radio to [hz] at the session's rate. */
  private place(rx: Rx, hz: number): void {
    const rate = this.rate || this.pickRate();
    rx.rate = rate;
    if (rx.x) { if (this.lease) this.pool.tune(this.lease, rx.x, hz, rate); return; }
    this.aSettle.request(hz, performance.now(), silent(rx.radio));
    this.host.tune(hz, rate);
  }

  /** Nothing is measured until every one of [rxs] has settled where it was sent: then a measurement starts on all of
   *  them at once, over the same moments. False when [cut] or the wait ran out. */
  private async together(alive: () => boolean, cut: () => boolean, rxs = this.rxs): Promise<boolean> {
    for (const r of rxs) r.meter.off();
    await this.until(alive, () => cut() || rxs.every(r => r.ready), SETTLE_WAIT_MS);
    return !cut() && rxs.every(r => r.ready);
  }

  // ---- the loops --------------------------------------------------------------------------------------------

  private async run(): Promise<void> {
    const id = ++this.loopId;
    const alive = () => id === this.loopId && this.host.showing();
    this.looping = true;
    try {
      while (alive()) {
        this.dirty = false;
        this.syncRadios();
        if (!this.rxs.some(r => r.main)) {
          // A is the reference every other radio is measured against: nothing is compared without it
          this.wait = this.rxs.length ? 'Radio A is the reference: CONNECT a radio to compare against.' : 'CONNECT a radio, then ADD RADIO for each other one.';
          await this.idle(alive, () => this.dirty || !!this.host.main());
          continue;
        }
        if (this.view === 'sweep' && !this.sweeping) { this.wait = ''; await this.idle(alive, () => this.sweeping || this.dirty); continue; }
        this.park(false);
        const notYet = () => this.rxs.filter(r => !r.running);
        if (notYet().length) {
          this.wait = `Waiting for ${notYet().map(r => r.letter).join(', ')} to open.`;
          this.refresh();
          await this.until(alive, () => this.dirty || !notYet().length, OPEN_WAIT_MS, 250);
          continue;
        }
        this.wait = '';
        this.rate = this.pickRate();
        for (const r of this.rxs) this.applyGain(r);
        if (this.view === 'live') await this.runLive(alive, id);
        else await this.runSweep(alive, id);
      }
    } finally {
      // a loop that is no longer current leaves the radios to the one that is
      if (id === this.loopId) { this.looping = false; for (const r of this.rxs) r.meter.off(); }
      this.refresh();
    }
  }

  /** Waiting with nothing to measure: the extras parked until [done]; any change wakes it. */
  private async idle(alive: () => boolean, done: () => boolean): Promise<void> {
    this.park(true);
    for (const r of this.rxs) { r.meter.off(); r.probe = null; }
    this.refresh();
    await this.until(alive, done, 3_600_000, 1000);
  }

  /** Until [done], checked every [tick] ms and whenever something changes; false when [ms] ran out or the loop
   *  ended. */
  private async until(alive: () => boolean, done: () => boolean, ms = 3_600_000, tick = 30): Promise<boolean> {
    const t0 = performance.now();
    while (alive() && !done()) {
      if (performance.now() - t0 > ms) return false;
      let wake = () => {};
      const woken = new Promise<void>(res => { wake = res; this.wakers.add(res); });
      await Promise.race([sleep(tick), woken]);
      this.wakers.delete(wake);
    }
    return alive() && done();
  }

  /** LIVE: how far the window must sit from the radios' LO, Hz: clear of the DC spike with its whole width, and its
   *  far edge inside the kept middle of the span. Null when the width does not fit the rate at all. */
  private liveOffsets(rate: number, bw = this.bw): [number, number] | null {
    const near = bw / 2 + LIVE_GUARD_BINS * rate / FFT_N, far = rate * 0.45 - bw / 2;
    return near <= far ? [near, far] : null;
  }

  /** Where the radios sit for LIVE: about a quarter span off the signal, inside every radio's reach. 0 when no LO can
   *  hear [freq] with the window's width. */
  private liveLo(rate: number): number {
    const off = this.liveOffsets(rate);
    if (!off) return 0;
    const [mn, mx] = this.reach(), [near, far] = off;
    const d = Math.max(near, Math.min(far, rate / 4));
    for (const lo of [this.freq - d, this.freq + d, mx, mn]) {
      const o = Math.abs(this.freq - lo);
      if (lo >= mn && lo <= mx && o >= near && o <= far) return Math.round(lo);
    }
    return 0;
  }

  /** LIVE: the window can stay where the radios are for a signal at [hz]. */
  private windowFits(hz: number): boolean {
    const off = this.liveOffsets(this.rate), o = Math.abs(hz - this.lo);
    return !!off && !!this.lo && o >= off[0] && o <= off[1];
  }

  /** Every radio settled, or nothing is started: a radio still on its way is named and the loop tries again. */
  private async startTogether(alive: () => boolean, cut: () => boolean): Promise<boolean> {
    if (await this.together(alive, cut)) { this.lateTries = 0; return true; }
    if (cut()) return false;
    // after a few tries the others are measured without the late ones, which join once they settle
    const late = this.rxs.filter(r => !r.ready);
    if (++this.lateTries >= OUT_AFTER && this.a?.ready && late.length < this.rxs.length - 1) {
      for (const r of late) { r.out = true; r.misses = OUT_AFTER; }
      return true;
    }
    this.wait = this.lateWords(late.map(r => r.letter));
    this.refresh();
    await this.until(alive, cut, 1000, 250);
    return false;
  }
  private lateWords(late: string[]): string {
    return `${late.join(', ')} did not confirm ${late.length === 1 ? 'its' : 'their'} frequency in time: trying again.`;
  }

  /** LIVE: every radio on [lo], a reading four times a second over the same moments on every radio, until something
   *  changes. A radio with too few samples in a reading (still settling, stalled) has none for it. */
  private async runLive(alive: () => boolean, id: number): Promise<void> {
    const rate = this.rate;
    if (!this.liveOffsets(rate)) {
      this.wait = `The ${fmtBw(this.bw)} window needs a wider span than the ${(rate / 1e6).toFixed(1)} Msps these radios share: choose a narrower WIDTH.`;
      await this.idle(alive, () => this.dirty);
      return;
    }
    const lo = this.liveLo(rate);
    if (!lo) {
      const [mn, mx] = this.reach();
      this.wait = `${mhz(this.freq)} MHz is outside what every radio here reaches, ${mhz(mn, 0)} to ${mhz(mx, 0)} MHz.`;
      await this.idle(alive, () => this.dirty);
      return;
    }
    this.lo = lo;
    if (!(await this.seekGain(alive, id, lo))) return;
    const cut = this.cutFor(alive, this.rxs.length);
    for (const r of this.rxs) { r.spec = null; r.read = NO_READING; r.out = false; r.misses = 0; this.place(r, lo); }
    this.ivs = [];
    if (!(await this.startTogether(alive, cut))) return;
    this.wait = '';
    for (const r of this.rxs) r.meter.spec(0, 4);
    while (!cut()) {
      await sleep(TICK_MS);
      // a change made while asleep: the samples gathered are for what was measured before it
      if (cut()) break;
      // something outside Compare moved a radio (the RADIO panel's rate): start over on the session's settings
      if (this.rxs.some(r => r.radio.targetRateHz !== r.rate || r.radio.targetFreqHz !== lo)) { this.dirty = true; break; }
      const got = await Promise.all(this.rxs.map(r => r.meter.take()));
      if (cut()) break;
      this.liveReading(got);
      this.schedule();
    }
  }

  /**
   * LIVE: one reading of every radio. One that failed for any radio (too few samples: it was settling or stalled;
   * samples missing inside it, found now or by a driver later) is left out for every radio, so all are smoothed over
   * the same moments. A radio that fails [OUT_AFTER] times running is set aside and the others go on without it.
   */
  private liveReading(got: Taken[]): void {
    const most = Math.max(...got.map(g => g.samples));
    const ok = this.rxs.map((r, i) => !!got[i].spec && r.ready && !got[i].gap && got[i].samples >= MIN_FRAMES * most && !r.lost(got[i]));
    this.rxs.forEach((r, i) => {
      r.misses = ok[i] ? 0 : r.misses + 1;
      // radio A is the reference: never set aside
      r.out = !r.main && r.misses >= OUT_AFTER;
    });
    // a radio set aside or back: every radio's smoothing starts again here, so all cover the same readings
    const who = this.rxs.map(r => (r.out ? 0 : 1)).join('');
    if (who !== this.ivWho) { this.ivWho = who; this.ivs = []; }
    const iv: Interval = {
      pow: got.map((g, i) => { if (!ok[i]) return null; patchDc(g.spec!); return Float32Array.from(g.spec!, lin); }),
      span: got, hist: [], bad: this.rxs.some((r, i) => !r.out && !ok[i]),
    };
    this.ivs.push(iv);
    if (this.ivs.length > IV_KEEP) this.ivs.shift();
    // a gap found since in a reading already used: that reading is taken back for every radio, and the smoothing
    // starts again after it (the points smoothed over it are taken back too, and an offset found in it is dropped)
    let hit = -1;
    this.ivs.forEach((v, k) => { if (!v.bad && this.rxs.some((r, i) => v.pow[i] && r.lost(v.span[i]))) hit = k; });
    if (hit >= 0) {
      const gone = this.ivs.splice(0, hit + 1);
      for (const v of gone.slice(-1).concat(this.ivs)) for (const h of v.hist) if (h) { h.snr = NaN; h.level = NaN; }
      for (const r of this.rxs) if (r.shiftFrom && gone.includes(r.shiftFrom)) { r.shiftHeld = false; r.shift = 0; r.shiftFrom = null; }
    }
    this.rxs.forEach((r, i) => {
      this.followGain(r);
      // smoothed as power, not as dB (an average of dB reads a fluctuating signal low), over the readings kept
      let sum: Float32Array | null = null, w = 0, wk = 1;
      for (let k = this.ivs.length - 1; k >= 0; k--, wk *= IV_DECAY) {
        const v = this.ivs[k], p = v.pow[i];
        if (v.bad || !p) continue;
        if (!sum) sum = new Float32Array(p.length);
        for (let j = 0; j < p.length; j++) sum[j] += wk * p[j];
        w += wk;
      }
      let h: HistPoint = { snr: NaN, level: NaN, t: performance.now() };
      if (iv.bad || !ok[i] || !sum || !this.ivs.includes(iv)) r.read = NO_READING;
      else {
        r.spec = Float32Array.from(sum, x => dbOf(x / w));
        const fl = floorDb(r.spec);
        r.crowded = crowded(r.spec);
        if (!r.shiftHeld) { this.ownShift(r, fl); if (r.shiftHeld) r.shiftFrom = iv; }
        const [a, b] = this.windowBins(this.freq + r.shift);
        r.read = readWindow(r.spec, a, b, fl, got[i].frames);
        h = { snr: r.read.snrDb, level: r.read.heard ? r.read.levelDb : NaN, t: h.t };
      }
      r.hist.push(h);
      iv.hist[i] = h;
      if (r.hist.length > STRIP) r.hist.shift();
    });
  }

  /** SWEEP: every radio across the band together, step by step, the signals found as it goes. Each step is measured
   *  on every radio over the same moments, once all have settled; a step any radio did not measure is left out for all
   *  of them, so every comparison is over the same frequencies. */
  private async runSweep(alive: () => boolean, id: number): Promise<void> {
    const rate = this.rate;
    const [mn, mx] = this.reach();
    const lo = Math.max(this.startHz, mn), hi = Math.min(this.stopHz, mx);
    const short = (hz: number) => this.rxs.filter(r => hz < r.radio.limits.minHz || hz > r.radio.limits.maxHz).map(r => r.letter).join(', ');
    this.reachNote = hi < this.stopHz ? `${short(this.stopHz)} reach${short(this.stopHz).includes(',') ? '' : 'es'} only to ${mhz(mx, 0)} MHz: ${mhz(mx, 0)} to ${bandMhz(this.stopHz)} MHz is not measured.`
      : lo > this.startHz ? `${short(this.startHz)} reach${short(this.startHz).includes(',') ? '' : 'es'} down to ${mhz(mn, 0)} MHz only: ${bandMhz(this.startHz)} to ${mhz(mn, 0)} MHz is not measured.` : '';
    if (hi <= lo) {
      this.wait = `The radios do not all reach ${bandMhz(this.startHz)} to ${bandMhz(this.stopHz)} MHz.`;
      await this.idle(alive, () => this.dirty);
      return;
    }
    // keyed on the gains asked: a Pluto's ceiling moves with the band, so its applied gain changes from step to step
    const keyOf = () => `${lo}:${hi}:${rate}:${this.stepHz}:${this.gain}:${this.rxs.map(r => `${r.slot}/${r.asked}`).join(',')}`;
    if (keyOf() !== this.stitchKey) {
      for (const r of this.rxs) r.probe = null;
      this.plans = sweepPlans(lo, hi, mn, mx, rate, this.stepHz);
      // AUTO finds the gains once, in the middle of the band, and holds them for every sweep of it
      const mid = this.plans[0];
      if (!(await this.seekGain(alive, id, mid[mid.length >> 1]))) return;
      const layout = new Layout(lo, hi, Math.max(rate / FFT_N, (hi - lo) / SWEEP_BINS), this.plans, rate / FFT_N);
      this.signals = []; this.sweeps = 0;
      for (const r of this.rxs) r.stitch = new Stitch(layout);
      this.coverage = layout.coverage(this.startHz, this.stopHz, FFT_N);
      // the gains AUTO found are part of what this data was measured at
      this.stitchKey = keyOf();
    }
    const pass = this.sweeps % this.plans.length, plan = this.plan = this.plans[pass];
    const cut0 = this.cutFor(alive, this.rxs.length), cut = () => cut0() || !this.sweeping;
    this.missed = 0; this.missedBy.clear(); this.crowdedSteps = 0;
    const pend: Step[] = [];
    const finish = async () => {
      await this.until(alive, () => cut() || !pend.length || performance.now() >= pend[pend.length - 1].at + this.findsGapIn, 5000, 100);
      if (!cut()) this.commitSteps(pass, pend, true);
    };
    for (let i = 0; i < plan.length; i++) {
      if (cut()) return;
      this.stepAt = i;
      for (const r of this.rxs) {
        // A slow radio needs to finish one reading at a fixed frequency while the others move on.
        if (r.out && r.probe && (r.meter.done || performance.now() < r.probe.expires) &&
            r.radio.targetFreqHz === r.probe.hz && r.radio.targetRateHz === rate) continue;
        this.place(r, plan[i]);
        if (r.out && !r.trying) {
          r.probe = { hz: plan[i], expires: performance.now() + STEP_WAIT_MS };
          r.meter.spec(STEP_FRAMES, 8);
        }
      }
      const use = this.rxs.filter(r => !r.out || r.trying);
      const settled = await this.together(alive, cut, use);
      if (cut()) return;
      if (settled) {
        for (const r of use) r.meter.spec(STEP_FRAMES, 8);
        await this.until(alive, () => cut() || use.every(r => r.meter.done), STEP_WAIT_MS);
        if (cut()) return;
      }
      if (this.rxs.some(r => r.radio.targetRateHz !== r.rate || r.radio.targetFreqHz !== (r.probe?.hz ?? plan[i]))) { this.dirty = true; return; }
      const bad = use.filter(r => !r.ready || (settled && (!r.meter.done || r.meter.gap)));
      // Count failures in step order, including losses reported after the worker replied.
      const measured = settled ? use.filter(r => !bad.includes(r)) : [];
      pend.push({ i, at: performance.now(), bad, rs: measured.map(r => ({ r, spec: r.meter.result!, span: r.meter.span })) });
      if (this.commitSteps(pass, pend, false)) {
        await finish();
        if (cut()) return;
      }
      for (const r of this.rxs) {
        if (!r.probe || !r.meter.done) continue;
        const { doneAt, gap, span } = r.meter;
        const valid = r.ready && doneAt <= r.probe.expires && !gap && !r.lost(span);
        if (valid && performance.now() - doneAt < r.findsGapIn) continue;
        r.probe = null;
        r.trying = valid;
      }
      // finding signals costs more the more bins and radios there are: it runs less often then
      if (performance.now() - this.lastFind > FIND_MS * Math.max(1, plan.length && this.rxs[0].stitch!.bins * this.rxs.length / FIND_BINS)) this.find();
      this.schedule();
    }
    await finish();
    if (cut()) return;
    this.sweeps++;
    this.find();
  }

  /** SWEEP: every radio's averages from nothing, on the same layout (the radios taking part changed). */
  private restartStitches(): void {
    for (const r of this.rxs) if (r.stitch) r.stitch = new Stitch(r.stitch.at);
    this.signals = []; this.used = []; this.sigVersion++;
  }

  /** How long after a gap any radio's driver may take to find it, ms. */
  private get findsGapIn(): number { return Math.max(0, ...this.rxs.map(r => r.findsGapIn)); }

  /** SWEEP: the steps measured long enough ago that a gap in them would have been found (all of them when [all]),
   *  into the stitches; a step a gap fell in is left out for every radio. */
  private commitSteps(pass: number, pend: Step[], all: boolean): boolean {
    const now = performance.now();
    while (pend.length && (all || !pend[0].rs.length || now - pend[0].at >= this.findsGapIn)) {
      const st = pend.shift()!;
      for (const { r, span } of st.rs) {
        if (r.lost(span)) st.bad.push(r);
        else r.misses = 0;
      }
      if (st.bad.length) {
        this.missed++;
        let removed = false;
        for (const r of st.bad) {
          this.missedBy.add(r.letter);
          if (r.out) r.trying = false;
          else if (++r.misses >= OUT_AFTER && !r.main) { r.out = true; removed = true; }
        }
        if (removed) this.restartStitches();
        // Finish the readings already taken together before tuning a smaller group.
        if (!all && pend.length && st.bad.some(r => r.out)) return true;
        continue;
      }
      // Keep the others' averages until a returning radio completes a shared step.
      if (st.rs.some(x => x.r.out)) {
        for (const { r } of st.rs) { r.out = false; r.trying = false; }
        this.restartStitches();
      }
      // the step's own center is left out here and measured by the other plan's step beside it
      for (const x of st.rs) { this.followGain(x.r); x.r.stitch!.add(pass, st.i, x.spec); }
      if (st.rs.some(x => crowded(x.spec))) this.crowdedSteps++;
    }
    return false;
  }

  private find(): void {
    this.lastFind = performance.now();
    const st = this.rxs.map(r => r.stitch).filter((s): s is Stitch => !!s);
    if (st.length === this.rxs.length) { this.used = this.rxs.map(r => !r.out); this.signals = findSignals(st, STEP_FRAMES, MAX_SIGNALS, this.used); this.sigVersion++; }
  }

  /** LIVE: the window's edges around [hz], in fractional FFT bins (bin i spans i - 0.5 to i + 0.5). */
  private windowBins(hz = this.freq): [number, number] {
    const fBin = this.rate / FFT_N, c = FFT_N / 2 + (hz - this.lo) / fBin, h = this.bw / fBin / 2;
    return [Math.max(-0.5, c - h), Math.min(FFT_N - 0.5, c + h)];
  }

  /**
   * LIVE: in a narrow window, how far this radio's own peak sits from the chosen frequency. Radios disagree about
   * frequency by their crystals, and a narrow window on the chosen frequency alone would read one radio's signal and
   * another's noise. The search reaches only as far as crystals disagree ([CRYSTAL_PPM] of the frequency), so a
   * neighbouring channel stays out of it; the offset found is held until the frequency or the radios change. Two
   * peaks of like strength in reach are not guessed between: the window stays on the chosen frequency and says so.
   */
  private ownShift(r: Rx, fl: number): void {
    r.shift = 0; r.unclear = false;
    if (this.bw > NARROW_BW || !r.spec) { r.shiftHeld = true; return; }
    const spec = r.spec, fBin = this.rate / FFT_N, c = FFT_N / 2 + (this.freq - this.lo) / fBin;
    const reach = Math.max(fBin, CRYSTAL_PPM * 1e-6 * this.freq) / fBin;
    const lo = Math.max(1, Math.ceil(c - reach)), hi = Math.min(FFT_N - 2, Math.floor(c + reach));
    const peaks: number[] = [];
    for (let i = lo; i <= hi; i++) if (spec[i] >= spec[i - 1] && spec[i] > spec[i + 1] && spec[i] - fl >= OWN_PEAK_DB) peaks.push(i);
    if (!peaks.length) return;
    peaks.sort((x, y) => spec[y] - spec[x]);
    if (peaks.length > 1 && spec[peaks[0]] - spec[peaks[1]] < UNCLEAR_DB) { r.unclear = true; return; }
    r.shift = Math.round((peaks[0] - c) * fBin);
    r.shiftHeld = true;
  }
  /** LIVE: the width the window really measures, Hz (narrower than asked where the span cuts it). */
  private get windowHz(): number { if (!this.rate || !this.lo) return this.bw; const [a, b] = this.windowBins(); return (b - a) * this.rate / FFT_N; }

  /** LIVE: measure [hz] now, whether typed, dialled, tapped or found. The radios stay where they are when the window
   *  fits there; otherwise they move. */
  private measureAt(hz: number): void {
    if (hz === this.freq && this.lo) return;
    this.freq = hz;
    const i = this.box?.querySelector<HTMLInputElement>('#cm-freq'); if (i) i.value = mhz(hz);
    this.host.shown(hz);
    // each radio's own peak is looked for again around the new frequency, and nothing read at the old one is kept
    for (const r of this.rxs) { r.shift = 0; r.shiftHeld = false; r.shiftFrom = null; r.unclear = false; r.read = NO_READING; }
    if (!this.windowFits(hz)) { this.lo = 0; this.changed(); return; }
    for (const r of this.rxs) r.hist = [];
    this.refresh();
  }

  /** The strongest signal in the span (by the radio that hears most), clear of the DC spike and the edges. */
  private strongest(): void {
    if (!this.rate || !this.rxs.some(r => r.spec)) return;
    const fBin = this.rate / FFT_N;
    let best = -Infinity, at = -1;
    for (const r of this.rxs) {
      if (!r.spec) continue;
      const fl = floorDb(r.spec);
      for (let i = Math.floor(FFT_N * 0.12); i < FFT_N * 0.88; i++) if (Math.abs(i - FFT_N / 2) > 5 && r.spec[i] - fl > best) { best = r.spec[i] - fl; at = i; }
    }
    if (at >= 0) this.measureAt(Math.round((this.lo + (at - FFT_N / 2) * fBin) / 1000) * 1000);
  }

  /** The local peak near [hz], within the window's width, so a tap lands on the signal (null before any spectrum). */
  private snapPeak(hz: number): number | null {
    if (!this.rate || !this.lo || !this.rxs.some(r => r.spec)) return null;
    const fBin = this.rate / FFT_N;
    const c = Math.round(FFT_N / 2 + (hz - this.lo) / fBin), h = Math.max(1, Math.round(this.bw / fBin));
    let best = -Infinity, at = c;
    for (const r of this.rxs) {
      if (!r.spec) continue;
      for (let i = Math.max(0, c - h); i <= Math.min(FFT_N - 1, c + h); i++) if (r.spec[i] > best) { best = r.spec[i]; at = i; }
    }
    return Math.round((this.lo + (at - FFT_N / 2) * fBin) / 100) * 100;
  }

  // ---- level calibration ------------------------------------------------------------------------------------

  /** A radio's level offset while its calibration holds: taken, at the gain it was taken at, with radio A's gain
   *  unchanged too. 0 otherwise. */
  private calOf(r: Rx): number { return this.calHolds(r) ? r.cal : 0; }
  private calHolds(r: Rx): boolean {
    const a = this.rxs.find(x => x.main);
    return !!a && Number.isFinite(r.cal) && r.gainDb === r.calGain && a.gainDb === a.calGain;
  }
  private get calibrated(): boolean { return this.rxs.length > 1 && this.rxs.every(r => this.calHolds(r)); }

  /** A radio's gain was just set: a calibration taken at another gain no longer holds. Radio A's gain is every
   *  radio's reference, so a change there clears them all. */
  private checkCal(rx: Rx): void {
    if (!Number.isFinite(rx.cal) || rx.gainDb === rx.calGain) return;
    if (rx.main) { for (const r of this.rxs) { r.cal = NaN; r.calGain = NaN; } this.note = 'Radio A\'s gain changed, so the level calibration is cleared. CAL again to use LEVEL.'; }
    else { rx.cal = NaN; rx.calGain = NaN; this.note = `${rx.letter}'s gain changed, so its level calibration is cleared. CAL again to use LEVEL.`; }
  }

  /** CAL: the same signal is in every radio now, so the level differences are the radios' own; zero them. With one
   *  taken, the same button lets it go. GAIN AUTO holds the gains while a calibration exists. */
  private calibrate(): void {
    if (this.rxs.some(r => Number.isFinite(r.cal))) { for (const r of this.rxs) { r.cal = NaN; r.calGain = NaN; } this.note = 'Level calibration cleared.'; this.refresh(); return; }
    if (this.view !== 'live') { this.note = 'CAL is taken in LIVE: the same signal into every radio, one antenna through a splitter.'; this.refresh(); return; }
    const a = this.rxs[0];
    if (!a?.main || this.rxs.length < 2) { this.note = 'CAL needs radio A and at least one more.'; this.refresh(); return; }
    // a signal every radio hears well, and steadily: noise or a fading signal would put its own scatter into the offsets
    // only points old enough that a gap a driver finds late can no longer take them back
    const lim = performance.now() - Math.max(...this.rxs.map(r => r.findsGapIn));
    const last = (r: Rx) => r.hist.filter(h => h.t <= lim).slice(-CAL_READINGS);
    const steady = (r: Rx) => {
      const h = last(r);
      return r.ready && h.length === CAL_READINGS && h.every(x => x.snr >= CAL_SNR_DB) && Math.max(...h.map(x => x.level)) - Math.min(...h.map(x => x.level)) <= CAL_SPREAD_DB;
    };
    const notYet = this.rxs.filter(r => !steady(r));
    if (notYet.length) { this.note = `CAL needs one steady signal every radio hears at ${CAL_SNR_DB} dB SNR or more: ${notYet.map(r => r.letter).join(', ')} ${notYet.length === 1 ? 'does' : 'do'} not yet.`; this.refresh(); return; }
    // each radio's level over the readings checked, as the mean of their power
    const mean = (r: Rx) => dbOf(last(r).reduce((t, h) => t + lin(h.level), 0) / CAL_READINGS);
    const am = mean(a);
    for (const r of this.rxs) { r.cal = am - mean(r); r.calGain = r.gainDb; }
    this.calHz = this.freq;
    this.metric = 'level';
    this.note = `Levels zeroed against A at ${mhz(this.freq)} MHz. Now give each radio its own antenna.`;
    this.refresh();
  }

  // ---- reading ----------------------------------------------------------------------------------------------

  /** A reading as the chosen metric reads it, NaN where the radio does not hear the signal: its LEVEL is then its own
   *  noise, which says nothing about its antenna. */
  private val(rd: Reading, r: Rx): number { return !rd.heard ? NaN : this.metric === 'snr' ? rd.snrDb : rd.levelDb + this.calOf(r); }
  private sigVal(s: Signal, i: number): number { const rd = s.read[i], r = this.rxs[i]; return rd && r ? this.val(rd, r) : NaN; }
  private hears(s: Signal, i: number): boolean { return !!s.read[i]?.heard; }
  /** SWEEP: radio [i] was read this sweep (not set aside): one mask for the tiles, segments, list and dots. */
  private isRead(i: number): boolean { return this.used.length === this.rxs.length ? this.used[i] : !this.rxs[i].out; }
  private get canCompareSweep(): boolean { return this.rxs.filter((_, i) => this.isRead(i)).length >= 2; }
  /** SWEEP: the signals every radio read hears. */
  private wholeSigs(): Signal[] { return this.signals.filter(s => this.rxs.every((_, i) => !this.isRead(i) || Number.isFinite(this.sigVal(s, i)))); }

  private span(): [number, number] {
    if (this.view === 'sweep') return [this.startHz, this.stopHz];
    const r = this.rate || 2_400_000, lo = this.lo || this.freq;
    return [lo - r / 2, lo + r / 2];
  }

  private schedule(): void { if (!this.raf && this.box) this.raf = requestAnimationFrame(() => { this.raf = 0; this.refresh(); }); }

  /** Radio A, while it is in the session: nothing is compared without it. */
  private get a(): Rx | undefined { return this.rxs.find(r => r.main); }

  refresh(): void {
    const box = this.box;
    if (!box || !this.host.showing()) return;
    box.querySelectorAll<HTMLButtonElement>('[data-cmview]').forEach(b => b.classList.toggle('on', b.dataset.cmview === this.view));
    box.querySelectorAll<HTMLButtonElement>('[data-cmmetric]').forEach(b => b.classList.toggle('on', b.dataset.cmmetric === this.metric));
    box.querySelectorAll<HTMLButtonElement>('[data-cmgain]').forEach(b => b.classList.toggle('on', Number(b.dataset.cmgain) === this.gain));
    box.querySelectorAll<HTMLButtonElement>('[data-cmbw]').forEach(b => {
      const v = Number(b.dataset.cmbw);
      b.classList.toggle('on', v === this.bw);
      // a width the rate it would run at cannot hold clear of the DC spike
      b.disabled = this.rxs.length > 0 && v !== this.bw && !this.liveOffsets(this.rateFor('live', v), v);
    });
    box.querySelectorAll<HTMLButtonElement>('[data-cmpre]').forEach(b => { const [a, z] = b.dataset.cmpre!.split(':').map(Number); b.classList.toggle('on', a * 1e6 === this.startHz && z * 1e6 === this.stopHz); });
    const step = box.querySelector<HTMLInputElement>('#cm-step');
    if (step) {
      const width = this.rate * SWEEP_KEEP;
      step.placeholder = width ? bandMhz(width) : 'AUTO';
      box.querySelector('#cm-auto')!.classList.toggle('on', !this.stepHz);
      this.setHtml('#cm-coverage', !this.plans.length ? '' : this.coverage >= 0.999 ? 'FULL BAND IN 2 SWEEPS' : `${Math.floor(this.coverage * 100)}% OF THE BAND`);
    }
    const go = box.querySelector<HTMLButtonElement>('#cm-go');
    if (go) { go.textContent = this.sweeping ? 'PAUSE' : 'RUN'; go.classList.toggle('on', this.sweeping); }
    const cal = box.querySelector<HTMLButtonElement>('#cm-cal');
    if (cal) { const has = this.rxs.some(r => Number.isFinite(r.cal)); cal.textContent = has ? 'CLEAR CAL' : 'CAL'; cal.classList.toggle('on', has); }
    this.setHtml('#cm-status', this.statusHtml());
    this.row?.redraw();
    this.face();
    const a = this.a;
    if (this.view === 'live') this.setHtml('#cm-tiles', a ? this.liveTiles() : '');
    else {
      const key = `${!!a}:${this.sigVersion}:${this.metric}:${this.rxs.map(r => `${r.slot}/${r.cal}/${r.calGain}/${r.gainDb}`).join(',')}:${this.sweeps}:${this.stepAt > 0}`;
      if (key !== this.builtFor) {
        this.builtFor = key;
        this.setHtml('#cm-tiles', a ? this.sweepTiles() : '');
        this.setHtml('#cm-score', a ? this.scoreHtml() : '');
      }
      // only the list holds still under the pointer
      if (key !== this.listFor && !this.listHeld) { this.listFor = key; this.listHtml(); }
    }
    this.setHtml('#cm-cap2', this.view === 'live'
      ? `<b>${this.metric === 'snr' ? 'SNR' : 'LEVEL'} OVER TIME</b><span>last 2 minutes · ${this.metric === 'snr' ? 'dB over each radio\'s noise' : 'dBFS'}</span>`
      : `<b>DIFFERENCE FROM A ACROSS THE BAND</b><span>each dot a signal every radio hears · line its median by segment · above 0 hears it better than A</span>`);
    const cv = document.getElementById('cm-cv') as HTMLCanvasElement | null;
    if (cv) {
      if (this.view === 'live') this.paintLive(cv);
      else this.paintBand(cv);
    }
    const cv2 = box.querySelector<HTMLCanvasElement>('#cm-cv2');
    if (cv2) {
      if (this.view === 'live') this.paintStrip(cv2);
      else this.paintDelta(cv2);
    }
  }

  /** The header: what Compare is doing, and in LIVE radio A's SNR on the meter. */
  private face(): void {
    const a = this.a;
    const lamp = !a ? 'NO RADIO A' : this.seeking ? 'SETTING GAIN' : this.view === 'sweep' && !this.sweeping ? 'PAUSED' : this.wait ? 'WAITING' : 'MEASURING';
    const tone = !a ? '' : this.seeking || this.wait ? 'amber' : this.view === 'sweep' && !this.sweeping ? '' : 'ok';
    const snr = this.view === 'live' && a?.read.heard ? a.read.snrDb : NaN;
    this.host.face(lamp, tone, Number.isFinite(snr) ? Math.max(0, snr) / 40 : 0, Number.isFinite(snr) ? `A SNR ${fmtDb(snr, true)} dB` : '');
  }

  /** What each part was last given, compared as written: the browser's own serialization differs, and redrawing a
   *  part every frame would pull a button out from under a tap. */
  private written = new WeakMap<Element, string>();
  private put(el: Element | null | undefined, html: string): void {
    if (el && this.written.get(el) !== html) { el.innerHTML = html; this.written.set(el, html); }
  }
  private setHtml(sel: string, html: string): void { this.put(this.box?.querySelector(sel), html); }

  /** A table under its caption. The table stays where it is and only its rows change, so a list scrolled down stays
   *  scrolled. No [head]: the caption alone. */
  private setTable(sel: string, cap: string, head: string, rows: string): void {
    const el = this.box?.querySelector<HTMLElement>(sel);
    if (!el) return;
    if (!head) { this.put(el, `<div class="cm-cap">${cap}</div>`); return; }
    if (!el.querySelector('.cm-tablewrap')) {
      el.innerHTML = '<div class="cm-cap"></div><div class="cm-tablewrap"><table class="cm-table"><thead></thead><tbody></tbody></table></div>';
      this.written.set(el, '');
    }
    this.put(el.querySelector('.cm-cap'), cap);
    this.put(el.querySelector('thead'), head);
    this.put(el.querySelector('tbody'), rows);
  }

  private statusHtml(): string {
    const n = this.rxs.length, a = this.a;
    const words: string[] = [];
    if (!a) words.push('NO RADIO A');
    else {
      words.push(`${n} radio${n === 1 ? '' : 's'}`);
      if (this.rate) words.push(`${(this.rate / 1e6).toFixed(1)} Msps each`);
      if (this.view === 'live') words.push(`${mhz(this.freq)} MHz`, `${fmtBw(this.windowHz)} window`);
      else {
        words.push(this.plan.length ? `${this.plan.length} steps` : '', this.sweeping ? (this.stepAt >= 0 ? `step ${this.stepAt + 1}` : 'starting') : 'PAUSED', `${this.sweeps} sweep${this.sweeps === 1 ? '' : 's'} done`);
        const st = this.rxs[0]?.stitch, left = st && this.sweeps ? 1 - st.measured(this.startHz, this.stopHz) : 0;
        if (left > 0.0005) words.push(`${(left * 100).toFixed(left < 0.01 ? 1 : 0)}% of the band not measured${this.sweeps < 2 && this.coverage >= 0.999 ? ' yet' : ''}`);
      }
      if (this.metric === 'level') {
        const off = this.rxs.filter(r => !this.calHolds(r)).map(r => r.letter);
        words.push(this.calibrated ? 'CALIBRATED' : off.length < n && n > 1 ? `NOT CALIBRATED: ${off.join(', ')}` : 'NOT CALIBRATED');
      }
      if (this.seeking) words.push('SETTING GAIN');
    }
    const why: string[] = [];
    if (this.wait) why.push(this.wait);
    if (this.note) why.push(this.note);
    if (a && this.view === 'sweep' && this.reachNote) why.push(this.reachNote);
    if (a && this.view === 'sweep' && this.metric === 'level' && this.rxs.some(r => !r.main && this.calHolds(r))) why.push(`LEVEL uses the CAL taken at ${mhz(this.calHz)} MHz across the whole band: elsewhere the radios' own gains may differ from it.`);
    if (n === 1 && a && !this.wait) why.push('ADD RADIO to compare: with one radio, only its own reading shows.');
    const full = this.view === 'live' ? this.rxs.filter(r => r.crowded).map(r => r.letter).join(', ') : '';
    if (a && full) why.push(`Signals fill most of the span on ${full}: the noise floor reads high there, so SNR reads low. LEVEL with CAL compares better here.`);
    if (a && this.view === 'sweep' && this.crowdedSteps) why.push(`${this.crowdedSteps} step${this.crowdedSteps === 1 ? ' was' : 's were'} too full of signals to read the noise floor: SNR there reads low.`);
    if (a) {
      const now = performance.now();
      const stuck = this.rxs.filter(r => r.running && r.settle.waited(now) > 3000).map(r => r.letter);
      if (stuck.length) why.push(`${stuck.join(', ')} not tuned yet: no samples from ${stuck.length === 1 ? 'it' : 'them'} are used until the radio confirms the frequency.`);
      const out = this.rxs.filter(r => r.out), one = out.length === 1;
      if (out.length) {
        const missing = out.map(r => r.letter).join(', ');
        const whyOut = out.every(r => !r.ready) ? `${one ? 'it is' : 'they are'} not tuned` : `${one ? 'its' : 'their'} readings failed`;
        const remaining = n - out.length === 1 ? 'Only A is measuring.' : 'The other radios are still being compared.';
        why.push(`No reading from ${missing}: ${whyOut}. ${missing} ${one ? 'rejoins' : 'rejoin'} after a good reading. ${remaining}`);
      }
      if (this.view === 'sweep' && this.missed) why.push(`${this.missed} step${this.missed === 1 ? '' : 's'} left out this sweep: ${[...this.missedBy].join(', ') || 'a radio'} did not measure ${this.missed === 1 ? 'it' : 'them'} in time.`);
      const bus = this.rate ? this.overBus() : 0;
      if (bus) why.push(`${(bus / 1e6).toFixed(0)} MB/s over USB is more than one USB 2.0 bus carries reliably: put radios on separate USB controllers (ports on one controller share its bandwidth), or remove one.`);
    }
    return `<span class="dx-head">${esc(words.filter(Boolean).join(' · '))}</span>${why.map(w => `<div class="dx-why">${esc(w)}</div>`).join('')}`;
  }

  private liveTiles(): string {
    const a = this.rxs[0], aHeard = a.read.heard;
    const vals = this.rxs.map(r => this.val(r.read, r)), av = vals[0];
    const best = this.rxs.length > 1 ? leader(vals) : -1;
    return this.rxs.map((r, i) => {
      const v = vals[i], d = v - av, has = Number.isFinite(r.read.levelDb);
      const heard = r.read.heard;
      const sub = i === 0 ? (has && !heard ? 'reference, does not hear it' : 'reference') : !has ? 'no reading' : !heard ? 'does not hear it'
        : !aHeard ? 'A does not hear it' : `${fmtDb(d, true)} dB vs A`;
      const own = r.unclear ? ' · two peaks near: window not moved' : Math.abs(r.shift) >= 1000 ? ` · own peak ${r.shift > 0 ? '+' : '−'}${(Math.abs(r.shift) / 1e3).toFixed(1)} kHz` : '';
      return `<div class="cm-tile ${i === best ? 'best' : ''}" style="--c:${r.color}">
        <div class="cm-th"><i>${r.letter}</i><span>${esc(r.radio.label)}</span></div>
        <div class="cm-big">${fmtDb(v)}<small>${this.metric === 'snr' ? 'dB SNR' : 'dBFS'}</small></div>
        <div class="cm-d ${i && Number.isFinite(d) && d > 0.5 ? 'up' : i && Number.isFinite(d) && d < -0.5 ? 'down' : ''}">${sub}</div>
        <div class="cm-small">floor ${fmtDb(r.read.floorDb)} · level ${fmtDb(r.read.levelDb + this.calOf(r))}${own}</div></div>`;
    }).join('');
  }

  private sweepTiles(): string {
    const sigs = this.signals, n = this.rxs.length;
    const wins = new Array(n).fill(0);
    let ties = 0;
    // a signal counts toward a win only when every radio read hears it, and a tie is no one's win
    const compare = this.canCompareSweep, whole = compare ? this.wholeSigs() : [];
    for (const s of whole) { const b = leader(this.rxs.map((_, i) => (this.isRead(i) ? this.sigVal(s, i) : NaN))); if (b >= 0) wins[b]++; else ties++; }
    const most = Math.max(...wins);
    return this.rxs.map((r, i) => {
      // the difference is over the signals every radio hears, the same set the segments and the trend line use
      const md = this.isRead(i) ? median(whole.map(s => this.sigVal(s, i) - this.sigVal(s, 0))) : NaN;
      const heard = sigs.filter(s => this.hears(s, i)).length;
      // the median is over the signals both hear: what one hears and the other does not is said beside it
      const misses = sigs.filter(s => !this.hears(s, i) && (i ? this.hears(s, 0) : this.rxs.some((_, j) => j && this.hears(s, j)))).length;
      const extra = i ? sigs.filter(s => this.hears(s, i) && !this.hears(s, 0)).length : 0;
      const miss = i ? `${misses ? `misses ${misses} A hears` : ''}${misses && extra ? ' · ' : ''}${extra ? `hears ${extra} A misses` : ''}` : misses ? `misses ${misses} another radio hears` : '';
      return `<div class="cm-tile ${most > 0 && wins[i] === most && wins.filter(w => w === most).length === 1 ? 'best' : ''}" style="--c:${r.color}">
        <div class="cm-th"><i>${r.letter}</i><span>${esc(r.radio.label)}</span></div>
        ${compare && this.isRead(i) ? `<div class="cm-big">${i === 0 ? '0.0' : fmtDb(md, true)}<small>dB vs A, median</small></div>
        <div class="cm-d">${i ? `over the ${whole.length} every radio hears · ` : ''}best on ${wins[i]} of ${whole.length}${ties ? ` · ${ties} tied` : ''}</div>` : ''}
        <div class="cm-small">${this.isRead(i) ? `hears ${heard} of ${sigs.length}${miss ? ` · ${miss}` : ''}` : 'no reading this sweep'}</div></div>`;
    }).join('');
  }

  /**
   * The band in segments: which radio does best in each, by the median difference from A over the signals every radio
   * hears there, so every lead is over one set of signals. Where no signal is heard by all, the radio that hears the
   * most leads by how many it hears, and no dB lead is claimed. Tapping a segment says why it reads as it does.
   */
  private scoreHtml(): string {
    const n = this.rxs.length;
    if (!this.canCompareSweep) return '';
    const seg = segmentDeltas(this.signals, this.startHz, this.stopHz, SEGMENTS, (s, r) => this.sigVal(s, r), n, this.used.length === n ? this.used : undefined);
    // enough decimals that neighbouring segments' starts differ, and every start shows the same number of them
    const dec = Math.max(0, Math.ceil(-Math.log10((this.stopHz - this.startHz) / SEGMENTS / 1e6)) + 1);
    const heardAll = (sg: typeof seg[0]) => this.rxs.flatMap((x, i) => this.isRead(i) ? [`${x.letter} ${sg.heard[i]}`] : []).join(', ');
    this.segWhy = [];
    const cells = seg.map((sg, k) => {
      const where = `${mhz(sg.lo, dec)}–${mhz(sg.hi, dec)} MHz`, at = `<small>${mhz(sg.lo, dec)}</small>`;
      const cell = (why: string, cls: string, body: string, color = '') => {
        this.segWhy[k] = `${where}: ${why}`;
        return `<button class="cm-seg ${cls}" data-cmseg="${k}"${color ? ` style="--c:${color}"` : ''}>${body}${at}</button>`;
      };
      if (!sg.count) return cell('no signals.', 'none', '<b>·</b>');
      if (sg.common) {
        const b = leader(sg.d);
        if (b < 0) return cell(`tied over the ${sg.common} signal${sg.common === 1 ? '' : 's'} every radio hears here.`, 'tie', '<b>=</b><span>tie</span>');
        const lead = sg.d[b] - Math.max(...sg.d.filter((x, i) => i !== b && Number.isFinite(x)));
        const r = this.rxs[b];
        return cell(`${r.letter} leads the next best by ${lead.toFixed(1)} dB over the ${sg.common} signal${sg.common === 1 ? '' : 's'} every radio hears here. Heard here: ${heardAll(sg)}.`, '', `<b>${r.letter}</b><span>+${lead.toFixed(1)}</span>`, r.color);
      }
      const top = Math.max(...sg.heard), h = sg.heard.indexOf(top);
      if (!top || sg.heard.filter(x => x === top).length > 1) return cell(`no signal here is heard by every radio, so none leads. Heard here: ${heardAll(sg)}.`, 'none', '<b>·</b>');
      const r = this.rxs[h];
      return cell(`no signal here is heard by every radio, so there is no dB lead; ${r.letter} hears the most. Heard here: ${heardAll(sg)}.`, '', `<b>${r.letter}</b><span>hears ${top}</span>`, r.color);
    }).join('');
    const why = this.segAt >= 0 && this.segWhy[this.segAt] ? `<div class="cm-segwhy">${esc(this.segWhy[this.segAt])}</div>` : '';
    return `<div class="cm-cap"><b>BEST ANTENNA ACROSS THE BAND</b><span>${SEGMENTS} segments, MHz · lead over the next best, dB, over the signals every radio hears · = tied · tap one for why</span></div><div class="cm-segs">${cells}</div>${why}`;
  }

  private listHtml(): void {
    const sigs = [...this.signals].sort((a, b) => a.hz - b.hz);
    if (!this.a || !sigs.length) { this.setTable('#cm-list', `<b>SIGNALS</b><span>${this.sweeps || this.stepAt > 0 ? 'none found yet' : 'found as the sweep goes'}</span>`, '', ''); return; }
    const compare = this.canCompareSweep, unit = this.metric === 'snr' ? 'SNR dB' : 'dBFS';
    const head = `<tr><th>MHZ</th><th>WIDTH</th>${this.rxs.map(r => `<th style="--c:${r.color}"><i>${r.letter}</i></th>`).join('')}${compare ? '<th>BEST</th>' : ''}</tr>`;
    const rows = sigs.map(s => {
      // a radio set aside this sweep has no reading: it is left out of BEST, not counted as not hearing
      const v = this.rxs.map((_, i) => (this.isRead(i) ? this.sigVal(s, i) : NaN));
      // a best only where every radio read hears it and one leads
      const whole = compare && v.every((x, i) => !this.isRead(i) || Number.isFinite(x)), b = whole ? leader(v) : -1;
      const best = b >= 0 ? `<i style="--c:${this.rxs[b].color}">${this.rxs[b].letter}</i>` : whole ? '=' : '—';
      return `<tr data-cmhz="${Math.round(s.hz)}" data-cmbwhz="${Math.round(s.bwHz)}"><td>${mhz(s.hz)}</td><td>${fmtBw(s.bwHz)}</td>${v.map((x, i) => `<td class="${i === b ? 'win' : ''}">${!this.isRead(i) ? 'no reading' : Number.isFinite(x) ? fmtDb(x) : 'not heard'}</td>`).join('')}${compare ? `<td>${best}</td>` : ''}</tr>`;
    }).join('');
    const cut = this.signals.length >= MAX_SIGNALS ? ` · the ${MAX_SIGNALS} strongest` : '';
    this.setTable('#cm-list', `<b>SIGNALS · ${this.signals.length}</b><span>${unit}${compare ? ' · = tied' : ''} · tap one to measure it LIVE${cut}</span>`, head, rows);
  }

  // ---- drawing ----------------------------------------------------------------------------------------------

  private fit(cv: HTMLCanvasElement, h0: number): { g: CanvasRenderingContext2D; W: number; H: number; dpr: number } {
    const dpr = window.devicePixelRatio || 1;
    const W = Math.max(120, Math.round(cv.clientWidth * dpr)), H = Math.max(80, Math.round((cv.clientHeight || h0) * dpr));
    if (cv.width !== W || cv.height !== H) { cv.width = W; cv.height = H; }
    return { g: cv.getContext('2d')!, W, H, dpr };
  }

  /** The frame every plot shares: dB gridlines on the left, frequency ticks along the bottom. */
  private axes(g: CanvasRenderingContext2D, k: ReturnType<typeof colors>, dpr: number, pad: { l: number; r: number; t: number; b: number }, W: number, H: number, top: number, bot: number, a: number, z: number, unit: string): void {
    const ph = H - pad.t - pad.b, pw = W - pad.l - pad.r;
    g.font = `${11 * dpr}px ui-monospace, monospace`;
    g.strokeStyle = alpha(k.muted, 0.22); g.fillStyle = k.muted; g.lineWidth = 1;
    const stepDb = top - bot > 60 ? 20 : top - bot > 24 ? 10 : 5;
    g.textAlign = 'right'; g.textBaseline = 'middle';
    for (let d = top; d >= bot; d -= stepDb) {
      const y = pad.t + (top - d) / (top - bot) * ph;
      g.beginPath(); g.moveTo(pad.l, y); g.lineTo(W - pad.r, y); g.stroke();
      g.fillText(`${d}`, pad.l - 4 * dpr, y);
    }
    g.textAlign = 'left'; g.textBaseline = 'top'; g.fillText(unit, 4 * dpr, 2 * dpr);
    g.textAlign = 'center'; g.textBaseline = 'top';
    const ticks = W / dpr < 420 ? 3 : 5;
    for (let i = 0; i <= ticks; i++) {
      const hz = a + (z - a) * i / ticks, x = pad.l + pw * i / ticks;
      g.beginPath(); g.moveTo(x, pad.t); g.lineTo(x, pad.t + ph); g.stroke();
      g.fillText(mhz(hz, z - a > 50e6 ? 0 : z - a > 5e6 ? 1 : 3), Math.min(W - 26 * dpr, Math.max(pad.l + 20 * dpr, x)), pad.t + ph + 5 * dpr);
    }
  }

  /** [s] in the middle of the chart, clear of an axis [l] wide on its left and [r] on its right. */
  private empty(g: CanvasRenderingContext2D, k: ReturnType<typeof colors>, dpr: number, W: number, H: number, s: string, l = 0, r = 0): void {
    g.textAlign = 'center'; g.textBaseline = 'middle'; g.fillStyle = k.muted; g.font = `${13 * dpr}px ui-monospace, monospace`;
    g.fillText(s, l + (W - l - r) / 2, H / 2, W - l - r - 24 * dpr);
  }

  /** A tag in the plot's corner naming each line, so a line is never known by its color alone. */
  private legend(g: CanvasRenderingContext2D, k: ReturnType<typeof colors>, dpr: number, x: number, y: number, rxs: Rx[]): void {
    g.font = `700 ${11 * dpr}px ui-monospace, monospace`; g.textBaseline = 'middle'; g.textAlign = 'left';
    let cx = x;
    for (const r of rxs) {
      g.fillStyle = r.color; g.fillRect(cx, y - 1 * dpr, 12 * dpr, 2.5 * dpr);
      g.fillStyle = k.ink; g.fillText(r.letter, cx + 15 * dpr, y);
      cx += 30 * dpr;
    }
  }

  /** LIVE: every radio's spectrum over the others, the measured window shaded. */
  private paintLive(cv: HTMLCanvasElement): void {
    const { g, W, H, dpr } = this.fit(cv, 300), k = colors(cv);
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    const pad = { l: 48 * dpr, r: 10 * dpr, t: 22 * dpr, b: 22 * dpr };
    const pw = W - pad.l - pad.r, ph = H - pad.t - pad.b;
    const [a, z] = this.span();
    const specs = this.rxs.filter(r => r.spec);
    let mx = -60, mn = -100;
    if (specs.length) {
      mx = Math.max(...specs.map(r => Math.max(...r.spec!.subarray(FFT_N * 0.05, FFT_N * 0.95))));
      mn = Math.min(...specs.map(r => floorDb(r.spec!)));
    }
    const top = Math.ceil((mx + 5) / 10) * 10, bot = Math.min(top - 30, Math.floor((mn - 8) / 10) * 10);
    this.axes(g, k, dpr, pad, W, H, top, bot, a, z, 'dBFS');
    const x = (hz: number) => pad.l + (hz - a) / (z - a) * pw, y = (d: number) => pad.t + (top - Math.max(bot, Math.min(top, d))) / (top - bot) * ph;
    // the window
    const wa = x(this.freq - this.bw / 2), wz = x(this.freq + this.bw / 2);
    g.fillStyle = alpha(k.accent, 0.13); g.fillRect(wa, pad.t, Math.max(2 * dpr, wz - wa), ph);
    g.strokeStyle = alpha(k.ink, 0.5); g.setLineDash([4 * dpr, 4 * dpr]);
    for (const e of [wa, wz]) { g.beginPath(); g.moveTo(e, pad.t); g.lineTo(e, pad.t + ph); g.stroke(); }
    g.setLineDash([]);
    g.fillStyle = k.ink; g.font = `${11 * dpr}px ui-monospace, monospace`; g.textAlign = 'center'; g.textBaseline = 'bottom';
    g.fillText(`${mhz(this.freq)} MHz`, Math.min(W - 50 * dpr, Math.max(pad.l + 50 * dpr, (wa + wz) / 2)), pad.t - 3 * dpr);
    if (!this.a || !specs.length) { this.empty(g, k, dpr, W, H, this.a ? 'waiting for the radios' : this.rxs.length ? 'CONNECT radio A: every radio is compared with it' : 'connect a radio, then ADD RADIO for each other one', pad.l, pad.r); return; }
    const fBin = this.rate / FFT_N;
    g.lineJoin = 'round';
    for (const r of specs) {
      // one point per pixel column: the strongest bin in it, so narrow signals survive on a narrow screen
      g.strokeStyle = r.color; g.lineWidth = 1.5 * dpr; g.beginPath();
      const cols = Math.max(2, Math.round(pw / dpr));
      for (let c = 0; c < cols; c++) {
        const i0 = Math.floor(c / cols * FFT_N), i1 = Math.max(i0 + 1, Math.floor((c + 1) / cols * FFT_N));
        let v = -Infinity; for (let i = i0; i < i1; i++) v = Math.max(v, r.spec![i]);
        const px = pad.l + (c + 0.5) / cols * pw;
        if (c) g.lineTo(px, y(v)); else g.moveTo(px, y(v));
      }
      g.stroke();
    }
    this.legend(g, k, dpr, pad.l + 6 * dpr, pad.t + 10 * dpr, specs);
    if (this.cursorHz) {
      const i = Math.round(FFT_N / 2 + (this.cursorHz - this.lo) / fBin);
      if (i >= 0 && i < FFT_N) this.readout(g, k, dpr, W, pad, ph, x(this.cursorHz), `${mhz(this.cursorHz)} MHz`, specs.map(r => `${r.letter} ${r.spec![i].toFixed(1)}`));
    }
  }

  /** SWEEP: every radio's spectrum across the band, the signals marked along the top. */
  private paintBand(cv: HTMLCanvasElement): void {
    const { g, W, H, dpr } = this.fit(cv, 300), k = colors(cv);
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    const pad = { l: 48 * dpr, r: 10 * dpr, t: 22 * dpr, b: 22 * dpr };
    const pw = W - pad.l - pad.r, ph = H - pad.t - pad.b;
    const [a, z] = this.span();
    const st = this.rxs.filter(r => r.stitch);
    const cols = Math.max(2, Math.round(pw / dpr));
    // per radio, the strongest stored bin in each pixel column, in dB
    const lines = st.map(r => {
      const s = r.stitch!, key = `${s.version}:${cols}:${a}:${z}`;
      // drawn again on every pointer move: the columns are worked out again only when the sweep has moved on
      if (r.cols?.key === key) return { r, out: r.cols.out };
      const out = new Float32Array(cols).fill(NaN);
      for (let c = 0; c < cols; c++) {
        const b0 = s.at.binOf(a + (z - a) * c / cols), b1 = Math.max(b0 + 1, s.at.binOf(a + (z - a) * (c + 1) / cols));
        let v = -Infinity;
        for (let b = Math.max(0, b0); b < Math.min(s.bins, b1); b++) if (s.seen[b] && s.p[b] > v) v = s.p[b];
        if (v > 0) out[c] = 10 * Math.log10(v);
      }
      r.cols = { key, out };
      return { r, out };
    });
    const all = lines.flatMap(l => Array.from(l.out).filter(Number.isFinite));
    let top = -40, bot = -100;
    if (all.length) { all.sort((p, q) => p - q); top = Math.ceil((all[all.length - 1] + 5) / 10) * 10; bot = Math.min(top - 30, Math.floor((all[Math.floor(all.length * 0.02)] - 6) / 10) * 10); }
    this.axes(g, k, dpr, pad, W, H, top, bot, a, z, 'dBFS');
    const y = (d: number) => pad.t + (top - Math.max(bot, Math.min(top, d))) / (top - bot) * ph;
    const x = (hz: number) => pad.l + (hz - a) / (z - a) * pw;
    // where the sweep is now
    if (this.sweeping && this.stepAt >= 0 && this.plan.length) {
      g.fillStyle = alpha(k.accent, 0.7); g.fillRect(pad.l, 0, pw * (this.stepAt + 1) / this.plan.length, 3 * dpr);
      const hz = this.plan[this.stepAt], half = this.rate * SWEEP_KEEP / 2;
      g.fillStyle = alpha(k.accent, 0.08); g.fillRect(x(hz - half), pad.t, Math.max(1, x(hz + half) - x(hz - half)), ph);
    }
    if (!this.a || !all.length) { this.empty(g, k, dpr, W, H, !this.a ? (this.rxs.length ? 'CONNECT radio A: every radio is compared with it' : 'connect a radio, then ADD RADIO for each other one') : this.sweeping ? 'the first sweep draws here as it goes' : 'PAUSED, tap RUN to sweep', pad.l, pad.r); return; }
    g.lineJoin = 'round';
    for (const { r, out } of lines) {
      g.strokeStyle = r.color; g.lineWidth = 1.5 * dpr; g.beginPath();
      let first = true;
      for (let c = 0; c < cols; c++) {
        if (!Number.isFinite(out[c])) { first = true; continue; }
        const px = pad.l + (c + 0.5) / cols * pw;
        if (first) { g.moveTo(px - 0.5 * dpr, y(out[c])); g.lineTo(px, y(out[c])); }
        else g.lineTo(px, y(out[c]));
        first = false;
      }
      g.stroke();
    }
    // the signals found, as ticks along the top
    g.fillStyle = alpha(k.ink, 0.7);
    for (const s of this.signals) { const px = x(s.hz); g.fillRect(px - 0.75 * dpr, pad.t - 8 * dpr, 1.5 * dpr, 6 * dpr); }
    this.legend(g, k, dpr, pad.l + 6 * dpr, pad.t + 10 * dpr, st);
    if (this.cursorHz) {
      const c = Math.floor((this.cursorHz - a) / (z - a) * cols);
      const near = this.signals.reduce<Signal | null>((m, s) => (Math.abs(s.hz - this.cursorHz) < (m ? Math.abs(m.hz - this.cursorHz) : Infinity) ? s : m), null);
      const closeSig = near && Math.abs(x(near.hz) - x(this.cursorHz)) < 10 * dpr ? near : null;
      const parts = closeSig ? this.rxs.map((r, i) => `${r.letter} ${fmtDb(this.sigVal(closeSig, i))}`) : lines.map(l => `${l.r.letter} ${fmtDb(l.out[c])}`);
      this.readout(g, k, dpr, W, pad, ph, x(closeSig ? closeSig.hz : this.cursorHz), `${mhz(closeSig ? closeSig.hz : this.cursorHz)} MHz${closeSig ? (this.metric === 'snr' ? ' SNR' : ' dBFS') : ''}`, parts);
    }
  }

  /** A line where the plot is touched and the readings there in a box by it, wrapped into rows as the width needs. */
  private readout(g: CanvasRenderingContext2D, k: ReturnType<typeof colors>, dpr: number, W: number, pad: { l: number; r: number; t: number }, ph: number, cx: number, head: string, parts: string[]): void {
    g.strokeStyle = alpha(k.ink, 0.6); g.lineWidth = 1; g.beginPath(); g.moveTo(cx, pad.t); g.lineTo(cx, pad.t + ph); g.stroke();
    g.font = `${12 * dpr}px ui-monospace, monospace`; g.textBaseline = 'top'; g.textAlign = 'left';
    const room = W - pad.l - pad.r - 14 * dpr, gap = '  ';
    const rows: string[] = [];
    let cur = head;
    for (const p of parts) {
      const t = `${cur}${gap}${p}`;
      if (g.measureText(t).width > room) { rows.push(cur); cur = p; } else cur = t;
    }
    rows.push(cur);
    const lh = 16 * dpr;
    const tw = Math.min(room, Math.max(...rows.map(r => g.measureText(r).width))) + 14 * dpr, th = rows.length * lh + 6 * dpr;
    const bx = Math.min(W - pad.r - tw, Math.max(pad.l, cx - tw / 2)), by = Math.max(pad.t, pad.t + ph - th - 4 * dpr);
    g.fillStyle = alpha(k.paper, 0.92); g.fillRect(bx, by, tw, th);
    g.strokeStyle = alpha(k.ink, 0.35); g.strokeRect(bx, by, tw, th);
    g.fillStyle = k.ink;
    rows.forEach((r, i) => g.fillText(r, bx + 7 * dpr, by + 4 * dpr + i * lh, tw - 14 * dpr));
  }

  /** LIVE: each radio's reading over the last two minutes, named at its end. */
  private paintStrip(cv: HTMLCanvasElement): void {
    const key = this.metric === 'snr' ? 'snr' : 'level';
    // levels are kept uncalibrated and corrected as drawn, so a calibration cleared or invalidated redraws them too
    const cal = (r: Rx) => (key === 'level' ? this.calOf(r) : 0);
    this.paintLines(cv, 170, this.a ? this.rxs.map(r => ({ r, v: r.hist.map(h => h[key] + cal(r)) })) : [], {
      span: STRIP, secPer: TICK_MS / 1000, cursor: this.cursor2, fmt: v => fmtDb(v),
      empty: this.a ? 'the readings draw here, four a second' : '',
    });
  }

  /**
   * One line per radio over time, the newest point at the right edge and each line named at its end. [span] points
   * fill the width, [secPer] seconds apart; the scale follows the values in 5 dB steps.
   */
  private paintLines(cv: HTMLCanvasElement, h0: number, lines: { r: Rx; v: number[] }[],
    o: { span: number; secPer: number; cursor: number; fmt: (v: number) => string; empty: string }): void {
    const { g, W, H, dpr } = this.fit(cv, h0), k = colors(cv);
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    const pad = { l: 44 * dpr, r: 26 * dpr, t: 10 * dpr, b: 18 * dpr };
    const pw = W - pad.l - pad.r, ph = H - pad.t - pad.b;
    const vals = lines.flatMap(l => l.v).filter(Number.isFinite);
    if (!vals.length) { this.empty(g, k, dpr, W, H, o.empty); return; }
    const top = Math.ceil((Math.max(...vals) + 3) / 5) * 5, bot = Math.min(top - 15, Math.floor((Math.min(...vals) - 3) / 5) * 5);
    const step = top - bot > 40 ? 10 : 5;
    const y = (d: number) => pad.t + (top - d) / (top - bot) * ph;
    g.font = `${10 * dpr}px ui-monospace, monospace`; g.strokeStyle = alpha(k.muted, 0.22); g.fillStyle = k.muted; g.lineWidth = 1;
    g.textAlign = 'right'; g.textBaseline = 'middle';
    for (let d = top; d >= bot - step / 1e6; d -= step) { g.beginPath(); g.moveTo(pad.l, y(d)); g.lineTo(W - pad.r, y(d)); g.stroke(); g.fillText(`${+d.toFixed(2)}`, pad.l - 4 * dpr, y(d)); }
    g.textAlign = 'center'; g.textBaseline = 'top';
    const whole = o.span * o.secPer / 60, ago = (m: number) => `−${+m.toFixed(1)} min`;
    for (const [f, t] of [[0, ago(whole)], [0.5, ago(whole / 2)], [1, 'now']] as const) g.fillText(t, Math.min(W - pad.r - 12 * dpr, Math.max(pad.l + 18 * dpr, pad.l + pw * f)), pad.t + ph + 4 * dpr);
    const x = (i: number, n: number) => pad.l + pw - (n - 1 - i) / (o.span - 1) * pw;
    const ends: { y: number; r: Rx }[] = [];
    g.lineJoin = 'round';
    for (const { r, v } of lines) {
      const n = v.length;
      g.strokeStyle = r.color; g.lineWidth = 2 * dpr; g.beginPath();
      let first = true, last = NaN;
      for (let i = 0; i < n; i++) {
        if (!Number.isFinite(v[i])) { first = true; continue; }
        if (first) g.moveTo(x(i, n), y(v[i])); else g.lineTo(x(i, n), y(v[i]));
        first = false; last = v[i];
      }
      g.stroke();
      if (Number.isFinite(last)) ends.push({ y: y(last), r });
    }
    this.endLetters(g, k, dpr, W, pad, H, ends);
    if (o.cursor >= 0) {
      const back = (1 - o.cursor) * (o.span - 1);
      const parts = lines.map(({ r, v }) => { const i = Math.round(v.length - 1 - back); return `${r.letter} ${i >= 0 ? o.fmt(v[i]) : '—'}`; });
      this.readout(g, k, dpr, W, pad, ph, pad.l + pw * o.cursor, `${(back * o.secPer).toFixed(0)} s ago`, parts);
    }
  }

  /** The letters at the right end of each line, pushed apart where lines end close together, all inside the plot:
   *  down first, then back up from the bottom when the last runs past it. */
  private endLetters(g: CanvasRenderingContext2D, k: ReturnType<typeof colors>, dpr: number, W: number, pad: { r: number; t: number; b: number }, H: number, ends: { y: number; r: Rx }[]): void {
    const gap = 12 * dpr, top = pad.t + gap / 2, bot = H - pad.b - gap / 2, padR = pad.r;
    ends.sort((p, q) => p.y - q.y);
    for (let i = 0; i < ends.length; i++) ends[i].y = Math.max(ends[i].y, top, i ? ends[i - 1].y + gap : top);
    for (let i = ends.length - 1; i >= 0; i--) ends[i].y = Math.min(ends[i].y, i < ends.length - 1 ? ends[i + 1].y - gap : bot);
    g.font = `700 ${11 * dpr}px ui-monospace, monospace`; g.textAlign = 'left'; g.textBaseline = 'middle';
    for (const e of ends) { g.fillStyle = e.r.color; g.fillRect(W - padR + 3 * dpr, e.y - 1, 5 * dpr, 2.5 * dpr); g.fillStyle = k.ink; g.fillText(e.r.letter, W - padR + 10 * dpr, e.y); }
  }

  /** SWEEP: each radio's difference from A at every signal (dots) and its median by segment (the line). */
  private paintDelta(cv: HTMLCanvasElement): void {
    const { g, W, H, dpr } = this.fit(cv, 190), k = colors(cv);
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    const pad = { l: 44 * dpr, r: 26 * dpr, t: 10 * dpr, b: 18 * dpr };
    const pw = W - pad.l - pad.r, ph = H - pad.t - pad.b;
    const n = this.rxs.length;
    if (n < 2 || !this.a) { this.empty(g, k, dpr, W, H, this.a ? 'ADD RADIO: the difference from A draws here' : ''); return; }
    if (!this.canCompareSweep) { this.empty(g, k, dpr, W, H, 'Waiting for a second radio to measure'); return; }
    if (!this.signals.length) { this.empty(g, k, dpr, W, H, 'no signals found yet'); return; }
    const [a, z] = this.span();
    const d = this.signals.flatMap(s => this.rxs.slice(1).map((_, j) => (this.isRead(j + 1) ? this.sigVal(s, j + 1) - this.sigVal(s, 0) : NaN))).filter(Number.isFinite);
    const m = Math.max(6, Math.ceil(Math.max(...d.map(Math.abs), 0) / 3) * 3);
    const y = (v: number) => pad.t + (m - Math.max(-m, Math.min(m, v))) / (2 * m) * ph;
    const x = (hz: number) => pad.l + (hz - a) / (z - a) * pw;
    g.font = `${10 * dpr}px ui-monospace, monospace`; g.lineWidth = 1;
    g.textAlign = 'right'; g.textBaseline = 'middle';
    const step = m > 18 ? 10 : m > 9 ? 5 : 3;
    for (let v = -Math.floor(m / step) * step; v <= m; v += step) {
      g.strokeStyle = alpha(k.muted, v === 0 ? 0.7 : 0.22); g.beginPath(); g.moveTo(pad.l, y(v)); g.lineTo(W - pad.r, y(v)); g.stroke();
      g.fillStyle = k.muted; g.fillText(`${v > 0 ? '+' : ''}${v}`, pad.l - 4 * dpr, y(v));
    }
    g.textAlign = 'center'; g.textBaseline = 'top';
    const ticks = W / dpr < 420 ? 3 : 5;
    for (let i = 0; i <= ticks; i++) { const hz = a + (z - a) * i / ticks; g.fillText(mhz(hz, z - a > 50e6 ? 0 : 1), Math.min(W - pad.r - 12 * dpr, Math.max(pad.l + 18 * dpr, x(hz))), pad.t + ph + 4 * dpr); }
    g.textAlign = 'left'; g.fillStyle = k.muted; g.textBaseline = 'top';
    g.fillText('BETTER THAN A', pad.l + 4 * dpr, pad.t + 2 * dpr);
    g.textBaseline = 'bottom'; g.fillText('WORSE THAN A', pad.l + 4 * dpr, pad.t + ph - 2 * dpr);
    // the dots, a surface ring each so overlapping ones stay apart: the signals every radio hears, as the line
    const whole = this.wholeSigs();
    for (let j = 1; j < n; j++) {
      const r = this.rxs[j];
      if (!this.isRead(j)) continue;
      for (const s of whole) {
        const v = this.sigVal(s, j) - this.sigVal(s, 0);
        if (!Number.isFinite(v)) continue;
        g.beginPath(); g.arc(x(s.hz), y(v), 3.5 * dpr, 0, 2 * Math.PI);
        g.fillStyle = alpha(r.color, 0.75); g.fill();
        g.strokeStyle = k.paper; g.lineWidth = 1 * dpr; g.stroke();
      }
    }
    // the trend: the median per segment, drawn through the segments that have signals
    const seg = segmentDeltas(this.signals, a, z, SEGMENTS * 2, (s, r) => this.sigVal(s, r), n, this.used.length === n ? this.used : undefined);
    const ends: { y: number; r: Rx }[] = [];
    for (let j = 1; j < n; j++) {
      const r = this.rxs[j];
      g.strokeStyle = r.color; g.lineWidth = 2 * dpr; g.lineJoin = 'round'; g.beginPath();
      let first = true, last = NaN;
      for (const sg of seg) {
        const v = sg.d[j];
        if (!sg.count || !Number.isFinite(v)) { first = true; continue; }
        const px = x((sg.lo + sg.hi) / 2);
        if (first) g.moveTo(px, y(v)); else g.lineTo(px, y(v));
        first = false; last = v;
      }
      g.stroke();
      if (Number.isFinite(last)) ends.push({ y: y(last), r });
    }
    this.endLetters(g, k, dpr, W, pad, H, ends);
    if (this.cursor2 >= 0) {
      const hz = a + (z - a) * this.cursor2;
      const sg = seg.find(s => hz >= s.lo && hz < s.hi);
      const parts = this.rxs.slice(1).map((r, j) => `${r.letter} ${sg && sg.count ? fmtDb(sg.d[j + 1], true) : '—'}`);
      this.readout(g, k, dpr, W, pad, ph, pad.l + pw * this.cursor2, `${mhz(hz, 1)} MHz median vs A`, parts);
    }
  }
}

/**
 * A chart that reads out where it is pointed at: a mouse as it moves, a finger or pen where it taps. A finger that
 * moves is scrolling the page (the chart lets vertical pans through), never a tap. [tap] runs on a tap or a click.
 */
function pointer(cv: HTMLCanvasElement, at: (e: PointerEvent) => void, leave: () => void, tap: (e: PointerEvent) => void): void {
  let down: { x: number; y: number; t: number } | null = null;
  cv.onpointermove = e => { if (e.pointerType === 'mouse') at(e); };
  cv.onpointerleave = e => { if (e.pointerType === 'mouse') leave(); };
  cv.onpointerdown = e => { down = { x: e.clientX, y: e.clientY, t: performance.now() }; };
  cv.onpointercancel = () => { down = null; };
  cv.onpointerup = e => {
    const d = down;
    down = null;
    if (d && Math.hypot(e.clientX - d.x, e.clientY - d.y) < 10 && performance.now() - d.t < 600) tap(e);
  };
}
