/**
 * Extra radios beside the one CONNECT opened (radio A), for features that use several radios at once. The pool opens,
 * runs, parks and closes them; what a feature does with their samples is the feature's.
 *
 * One feature owns the pool at a time, through the [Lease] [Pool.claim] gives it. Every release ends an ownership,
 * and anything still under way for that ownership (a chooser, a radio opening, a restore) lets its radio go instead
 * of starting it.
 */

import { cleanWidest, type Radio, type RadioEvents } from './radio.js';
import type { Gap } from './delivery.js';
import { HackRf, isHackRf } from './hackrf.js';
import { RtlSdr, isRtlSdr } from './rtlsdr.js';
import { PlutoSdr, PLUTO_RATE_FLOOR, isPluto } from './pluto.js';

/** Radio A and up to seven extras, by letter. */
export const LETTERS = 'ABCDEFGH';
export const MAX_EXTRAS = 7;

// ---- rates ---------------------------------------------------------------------------------------------------

/** What all the radios together may move over USB, bytes a second. One USB 2.0 bus carries about 40 MB/s of bulk
 *  data in practice, and a Pluto already loses samples at 32 MB/s (pluto.ts, its clean rate). */
export const BUS_BYTES = 24_000_000;
/** The rates radios running together pick from, highest first. */
export const RATE_STEPS = [8_000_000, 6_000_000, 4_000_000, 3_200_000, 2_400_000, 2_000_000];

/** What a radio needs from a shared rate: the rates it takes, the widest it runs clean, bytes per complex sample on
 *  the wire (4 for a Pluto's sixteen-bit I/Q), and the lowest rate its chip samples at (a Pluto below it samples
 *  faster and decimates, so the wire carries the faster rate). */
export interface RateNeeds { rates: [number, number][]; clean: number; bytes: number; hwMin?: number }

export function needsOf(r: RadioView): RateNeeds {
  const pluto = r.kind === 'pluto';
  // a Pluto's own floor, once bring-up has read it from the chip
  return { rates: r.limits.rates, clean: cleanWidest(r.limits), bytes: pluto ? 4 : 2, hwMin: pluto ? (r as { rateFloor?: number }).rateFloor ?? PLUTO_RATE_FLOOR : undefined };
}

/** Of the steps up to [most] every radio takes cleanly, the one that moves the fewest bytes over USB (a Pluto at
 *  2 Msps samples at twice that and decimates, so 2.4 Msps costs it less); the lowest step when none is taken. */
export function cheapestRate(radios: RateNeeds[], most: number): number {
  let best = 0, cost = Infinity;
  for (const r of RATE_STEPS) {
    if (r > most || !radios.every(x => r <= x.clean && x.rates.some(([lo, hi]) => r >= lo && r <= hi))) continue;
    const c = radios.reduce((t, x) => t + wireBytes(x, r), 0);
    if (c < cost) { best = r; cost = c; }
  }
  return best || RATE_STEPS[RATE_STEPS.length - 1];
}

/** Bytes a second a radio moves over USB at rate [r]. */
export function wireBytes(x: RateNeeds, r: number): number {
  const hw = x.hwMin && r < x.hwMin ? Math.ceil(x.hwMin / r) * r : r;
  return hw * x.bytes;
}

/** The highest step at most [most] that every radio samples cleanly with all of them inside the bus budget; when none
 *  fits, the step that moves the fewest bytes (the caller says the bus is over budget). */
export function commonRate(radios: RateNeeds[], most = Infinity): number {
  for (const r of RATE_STEPS) {
    if (r > most || !radios.every(x => r <= x.clean && x.rates.some(([lo, hi]) => r >= lo && r <= hi))) continue;
    if (radios.reduce((t, x) => t + wireBytes(x, r), 0) > BUS_BYTES) continue;
    return r;
  }
  return cheapestRate(radios, most);
}

// ---- retunes -------------------------------------------------------------------------------------------------

/**
 * Whether a radio's samples are from where it was last sent. A change lands between two of a driver's blocks, but
 * the reads the driver already has outstanding at that moment hold samples from before it. Nothing lands until the
 * driver says every setting asked for was written and took ([written]). A HackRF and a Pluto also name the new
 * frequency in a status line the moment a retune lands, and every driver names where it is every second: a change to
 * a frequency the radio has not confirmed waits for that line, however often it is asked for again, unless the radio
 * never names its retunes (an RTL-SDR). From the landing, every sample of the reads outstanding at that moment is
 * skipped, plus one block. A status line naming another frequency stops its samples being used until one names the
 * target.
 */
export class Settle {
  private phase: 'ready' | 'wait' | 'skip' = 'ready';
  private hz = 0;
  private reqAt = 0;
  private skip = 0;
  private quiet = false;
  private lastBlock = 0;
  /** The frequency the radio last named (NaN: none since it opened). */
  private confirmed = NaN;
  /** The radio named the target: it lands once its writes are confirmed too. */
  private named = false;

  /** [queued]: samples in the reads the driver has outstanding now; [written]: every setting asked for is written. */
  constructor(private readonly queued: () => number, private readonly written: () => boolean) {}

  get ready(): boolean { return this.phase === 'ready'; }
  get target(): number { return this.hz; }
  /** How long it has waited for the radio to land, ms (0 when ready). */
  waited(now: number): number { return this.phase === 'ready' ? 0 : now - this.reqAt; }

  /** The radio to [hz]; [silent]: it never names its retunes. */
  request(hz: number, now: number, silent: boolean): void {
    this.hz = hz; this.reqAt = now; this.phase = 'wait'; this.named = false;
    this.quiet = silent || Math.abs(hz - this.confirmed) < 600;
  }

  /** The radio opened again: nothing it said before counts. */
  forget(): void { this.confirmed = NaN; }

  /** A status line from the radio: one that names the target frequency means the retune landed. */
  status(s: string, now: number): void {
    const m = /(\d+\.\d+) MHz/.exec(s);
    if (!m) return;
    this.confirmed = Number(m[1]) * 1e6;
    if (Math.abs(this.confirmed - this.hz) >= 600) {
      // somewhere else (a retune that did not land, or one made elsewhere): wait until it says it is back
      if (this.phase !== 'wait' || this.quiet) { this.phase = 'wait'; this.quiet = false; this.reqAt = now; }
      this.named = false;
      return;
    }
    if (this.phase === 'wait' && !this.quiet) { this.named = true; if (this.written()) this.landed(); }
  }

  private landed(): void {
    this.phase = 'skip';
    this.skip = this.queued() + this.lastBlock;
  }

  /** A block of [samples] arrived: whether it may be used. */
  block(samples: number): boolean {
    this.lastBlock = samples;
    if (this.phase === 'ready') {
      if (this.written()) return true;
      // a setting changed under it (the RADIO panel's correction or filter): nothing is used until it is written
      this.phase = 'wait'; this.quiet = true; this.reqAt = performance.now();
      return false;
    }
    if (this.phase === 'wait') {
      // the driver confirms its writes between blocks: only then does draining what it read before them begin
      if ((this.quiet || this.named) && this.written()) this.landed();
      return false;
    }
    this.skip -= samples;
    if (this.skip <= 0) this.phase = 'ready';
    return false;
  }
}

// ---- the pool ------------------------------------------------------------------------------------------------

/** What a feature may read of a retune's progress. */
export interface SettleView {
  readonly ready: boolean;
  readonly target: number;
  waited(now: number): number;
}

/** What a feature reads of a radio: nothing that stops, retunes or closes it. */
export type RadioView = Readonly<Pick<Radio, 'kind' | 'label' | 'limits' | 'running' | 'targetFreqHz' | 'targetRateHz' | 'delivery' | 'queuedSamples'>>;

/** One extra radio, as a feature sees it: read only. Every change goes through the pool, under the lease. */
export interface Receiver {
  readonly slot: number;
  readonly letter: string;
  readonly label: string;
  /** 'opening' until its driver delivers its first samples (its tuning range known by then), 'running' while it
   *  does, 'idle' while parked (its device closed). */
  readonly status: 'opening' | 'running' | 'idle';
  readonly radio: RadioView;
  readonly serial: string;
  readonly settle: SettleView;
  /** Whether samples were lost anywhere from sample [from] to [to] (positions as the sink is given them). */
  lostIn(from: number, to: number): boolean;
}

/** Where a driver's gaps fall, by sample position: it finds one only after more blocks have come, so a feature
 *  checks a stretch of samples against it once those have. */
export class GapLog {
  /** Samples delivered so far: the next block's first sample. */
  pos = 0;
  private gaps: [number, number][] = [];
  /** A block of [n] samples arrived; returns where its first sample is. */
  block(n: number): number { const at = this.pos; this.pos += n; return at; }
  /** The driver found a gap: [g.back] samples before the end of the last block, give or take [g.slack]. */
  gap(g: Gap): void {
    const at = this.pos - g.back;
    this.gaps.push([at - g.slack, at + g.slack]);
    if (this.gaps.length > 32) this.gaps.shift();
  }
  lostIn(from: number, to: number): boolean { return this.gaps.some(([a, b]) => a <= to && b >= from); }
}

/** One extra radio's lifecycle, the pool's alone. */
class Rig implements Receiver {
  status: 'opening' | 'running' | 'idle' = 'opening';
  /** What the pool wants of it. */
  want: 'run' | 'idle' | 'gone' = 'run';
  readonly settle: Settle;
  readonly log = new GapLog();
  sink: ((b: Int8Array, broke: boolean, at: number) => void) | null = null;
  /** Blocks before the next were skipped or lost. */
  broke = false;
  /** Wakes the lifecycle of a parked radio. */
  nudge: (() => void) | null = null;
  /** Its first samples since it opened arrived. */
  started: (() => void) | null = null;
  /** Each open-and-run of its driver has its own number: a stop asked of one never touches the next. */
  run = 0;
  /** The run in progress (0: none, parked or between runs). */
  active = 0;
  /** The run a stop was asked of, its one timer and the run it was set for, and what gives up on that run when the
   *  driver does not let go. */
  stopping = 0;
  kill: ReturnType<typeof setTimeout> | null = null;
  killRun = 0;
  abandon: (() => void) | null = null;
  /** An open given up on and not settled yet: the device stays the pool's until it does. */
  lingering: Promise<void> | null = null;
  /** Its name has been logged. */
  named = false;

  constructor(readonly slot: number, readonly radio: Radio, readonly dev: USBDevice) {
    this.settle = new Settle(() => radio.queuedSamples ?? 0, () => radio.settled?.() ?? true);
  }

  get letter(): string { return LETTERS[this.slot]; }
  get label(): string { return this.radio.label; }
  get serial(): string { return this.dev.serialNumber ?? ''; }
  lostIn(from: number, to: number): boolean { return this.log.lostIn(from, to); }

  block(b: Int8Array): void {
    if (this.status === 'opening') { this.status = 'running'; this.started?.(); }
    const at = this.log.block(b.length >> 1);
    if (!this.settle.block(b.length >> 1)) { this.broke = true; return; }
    const f = this.sink;
    if (!f) return;
    f(b, this.broke, at);
    this.broke = false;
  }
}

/** A radio that never names its retunes in a status line. */
export const silent = (r: RadioView) => r.kind === 'rtlsdr';
/** How long a stopped radio's driver may take to let go before its device is closed under it. */
const STOP_WAIT_MS = 2000;
/** A radio not open this long after it was asked, or not delivering samples this long after it opened, is given up on. */
const OPEN_WAIT_MS = 10_000;

export interface PoolHost {
  /** The device CONNECT has, from choosing it until it has closed it, or else the one it would open: never offered
   *  as an extra. */
  reserved(): Promise<USBDevice | undefined>;
  filters(): USBDeviceFilter[];
  /** The per-device setup CONNECT gives a radio before it opens (its saved frequency correction). */
  prepare(r: Radio, d: USBDevice): void;
  log(s: string): void;
}

/** A feature's hold on the pool: every change to the pool's radios goes through it, and only while [live]. */
export interface Lease {
  readonly owner: string;
  readonly live: boolean;
  release(): void;
}

/** The radios this pool may open: what CONNECT opens, as long as the app supports it. */
const usable = (d: USBDevice) => isHackRf(d) || isRtlSdr(d) || isPluto(d);

/**
 * The extra radios the page has open. The feature that holds the lease asks for radios with [add] (one tap: a radio
 * this site may already use, or the browser's chooser), parks the ones it has no use for at the moment with [park],
 * and lets them all go by releasing its lease; the next [claim] opens the same ones again without the chooser.
 */
export class Pool {
  private readonly rigs: Rig[] = [];
  /** Which ownership is current: every release starts a new one, and work begun under an older one stops. */
  private gen = 0;
  private lease: Lease | null = null;
  /** The radios the user wants as extras, in the order added: kept across leases until removed or failed. */
  private wanted: USBDevice[] = [];
  /** Every device the pool has from choosing it until its driver has let it go: never opened twice, never CONNECT's. */
  private held = new Map<USBDevice, Promise<void>>();
  /** Radios that failed to open this session: ADD does not pick them again on its own. */
  private failedDevs = new WeakSet<USBDevice>();
  /** The ADD choosing a radio now (one at a time; each clears only its own). */
  private choosing: object | null = null;
  /** Every rig whose driver has not let go yet, in the pool or not. */
  private alive = new Set<Rig>();
  private listeners = new Set<() => void>();
  private failures = new Set<(s: string) => void>();

  constructor(private readonly host: PoolHost) {
    if (typeof window !== 'undefined') window.addEventListener('pagehide', () => { for (const x of this.alive) try { x.radio.releaseNow?.(); } catch { /* unloading */ } });
  }

  /** The extra radios, in slot order: a copy, read only. */
  get extras(): readonly Receiver[] { return [...this.rigs]; }
  /** [f] runs whenever a radio joins, leaves or changes state, until the returned function is called. */
  onChange(f: () => void): () => void { this.listeners.add(f); return () => { this.listeners.delete(f); }; }
  private changed(): void { for (const f of this.listeners) f(); }
  /** [f] is told, in words for the screen, when a radio fails to open or stops on its own. */
  onFailure(f: (s: string) => void): () => void { this.failures.add(f); return () => { this.failures.delete(f); }; }
  private fail(s: string): void { this.host.log(s); for (const f of this.failures) f(s); }
  /** The rig behind [x], when [x] is in the pool now under [lease]. */
  private own(lease: Lease, x?: Receiver): Rig | null {
    if (this.lease !== lease) return null;
    return (x && this.rigs.find(r => r === x)) ?? null;
  }

  get full(): boolean { return this.rigs.length >= MAX_EXTRAS; }
  /** Who holds the pool now ('' when no one does). */
  get owner(): string { return this.lease?.owner ?? ''; }
  /** Whether [d] is the pool's: chosen, opening, running, parked or still closing. */
  holds(d: USBDevice): boolean { return this.held.has(d); }

  /** [d] is wanted elsewhere (firmware): the pool forgets it, lets it go if it has it, and resolves once its driver has
   *  closed it. */
  async yieldDevice(d: USBDevice): Promise<void> {
    this.wanted = this.wanted.filter(w => w !== d);
    const x = this.rigs.find(r => r.dev === d);
    if (x) { this.rigs.splice(this.rigs.indexOf(x), 1); this.end(x); this.changed(); }
    await this.held.get(d);
  }

  /** [owner] takes the pool, and the radios it wanted before open again. Null while anyone holds it. */
  claim(owner: string): Lease | null {
    if (this.lease) return null;
    const gen = ++this.gen, pool = this;
    const lease: Lease = this.lease = {
      owner,
      get live(): boolean { return pool.lease === lease; },
      release: () => pool.release(lease),
    };
    void this.restore(gen);
    return lease;
  }

  private release(lease: Lease): void {
    if (this.lease !== lease) return;
    this.lease = null;
    this.gen++;
    for (const x of this.rigs.splice(0)) this.end(x);
    this.changed();
  }

  /** The wanted radios not open yet, one at a time; a newer lease restores what is left. */
  private async restore(gen: number): Promise<void> {
    for (const d of [...this.wanted]) {
      // added again already under this lease: nothing to wait for
      if (this.rigs.some(x => x.dev === d)) continue;
      // the lease before let it go a moment ago: wait for its driver to close it
      await this.held.get(d);
      const main = await this.host.reserved();
      if (gen !== this.gen) return;
      if (!this.wanted.includes(d) || d === main || d.opened || this.holds(d) || this.full) continue;
      await this.open(d, gen).catch(e => this.fail((e as Error).message));
    }
  }

  /**
   * ADD RADIO: a radio this site may already use and nothing has, or else the browser's chooser (it needs a tap). One
   * radio is chosen at a time (a double tap chooses once). Null when the chooser was closed or the lease ended
   * meanwhile; throws with a message for the screen when the radio cannot be used.
   */
  async add(lease: Lease): Promise<Receiver | null> {
    if (this.lease !== lease || this.choosing) return null;
    if (this.full) throw new Error(`${MAX_EXTRAS + 1} radios is the most at once.`);
    if (typeof navigator === 'undefined' || !navigator.usb) throw new Error('This browser has no WebUSB: extra radios need Chrome or Edge.');
    const token = {};
    this.choosing = token;
    let opening: Promise<Receiver | null>;
    try {
      const gen = this.gen;
      const main = await this.host.reserved();
      // a radio that failed to open this session (another tab has it) is not picked again on its own: the chooser is
      const free = (x: USBDevice) => usable(x) && x !== main && !this.holds(x) && !x.opened && !this.failedDevs.has(x);
      let d: USBDevice | undefined;
      try {
        d = (await navigator.usb.getDevices()).find(free);
        if (gen !== this.gen) return null;
        d ??= await navigator.usb.requestDevice({ filters: this.host.filters() });
      } catch { return null; }
      if (gen !== this.gen) return null;
      if (d === main || d === await this.host.reserved()) throw new Error('That radio is radio A, the one CONNECT opens. Plug in another radio and pick it.');
      // one removed a moment ago and picked again: it opens once its driver has let it go
      if (this.holds(d) && !this.rigs.some(x => x.dev === d)) await this.held.get(d);
      if (gen !== this.gen) return null;
      if (this.holds(d) || d.opened) throw new Error('That radio is already in use here. Plug in another radio and pick it.');
      if (!usable(d)) throw new Error('That is not a HackRF, RTL-SDR or Pluto in receive mode.');
      if (!this.wanted.includes(d)) this.wanted.push(d);
      opening = this.open(d, gen);
    } finally {
      // the choosing is over: another ADD may choose while this radio opens
      if (this.choosing === token) this.choosing = null;
    }
    return opening;
  }

  /** Open [d] as an extra and run it until it is removed, released or fails. Resolves once it delivers samples or is
   *  parked (null if the ownership ended first). */
  private async open(d: USBDevice, gen: number): Promise<Receiver | null> {
    const used = new Set(this.rigs.map(x => x.slot));
    let slot = 1;
    while (used.has(slot)) slot++;
    if (slot > MAX_EXTRAS) return null;
    let x: Rig | null = null, shown = '';
    const ev: RadioEvents = {
      onIq: b => x?.block(b),
      onGap: g => { if (x) { x.broke = true; x.log.gap(g); } },
      onLog: s => this.host.log(`${LETTERS[slot]}: ${s}`),
      onStatus: s => {
        if (!x) return;
        x.settle.status(s, performance.now());
        // the board's name is known only once bring-up has read it
        if (x.radio.label !== shown) { shown = x.radio.label; this.changed(); }
      },
    };
    const r: Radio = isPluto(d) ? new PlutoSdr(d, ev) : isRtlSdr(d) ? new RtlSdr(d, ev) : new HackRf(d, ev);
    this.host.prepare(r, d);
    const rig = x = new Rig(slot, r, d);
    this.rigs.push(rig);
    this.rigs.sort((a, b) => a.slot - b.slot);
    this.changed();
    return new Promise<Receiver | null>((resolve, reject) => {
      let told = false;
      const tell = (v: Receiver | null, e?: Error) => { if (told) return; told = true; if (e) reject(e); else resolve(v); };
      this.alive.add(rig);
      // a failure after the radio was handed back (it would not reopen after a park) goes to the screen note
      const done = this.life(rig, gen, () => tell(rig), e => { if (told) this.fail(e.message); else tell(null, e); }).finally(() => {
        this.alive.delete(rig);
        tell(null);
      });
      // the device stays the pool's until an open given up on has settled too
      const free = done.catch(() => undefined).then(() => rig.lingering ?? undefined);
      this.held.set(d, free);
      void free.then(() => { if (this.held.get(d) === free) this.held.delete(d); });
    });
  }

  /**
   * One extra from open to gone: parked radios close their device and wait to be woken. Nothing is started once its
   * ownership has ended. Each open-and-run is one numbered run: a stop asked of it is given [STOP_WAIT_MS], then its
   * device is closed under it and the run abandoned, whether it was still opening or streaming. An open that takes
   * longer than [OPEN_WAIT_MS], or a driver that delivers no samples that long after it opened, fails.
   */
  private async life(x: Rig, gen: number, opened: () => void, failed: (e: Error) => void): Promise<void> {
    const live = () => gen === this.gen && x.want !== 'gone';
    try {
      while (live()) {
        if (x.want === 'idle') {
          x.status = 'idle'; this.changed();
          opened();
          await new Promise<void>(res => { x.nudge = res; });
          x.nudge = null;
          continue;
        }
        // an open given up on before: nothing opens the device again until it has settled
        if (x.lingering && await Promise.race([x.lingering.then(() => false), sleep(OPEN_WAIT_MS).then(() => true)])) {
          this.giveUp(x, failed, 'its last open never finished');
          break;
        }
        if (!live() || x.want !== 'run') continue;
        // a timer left from a stop asked between runs belongs to no run
        this.clearKill(x);
        const run = x.active = ++x.run;
        const abandoned = new Promise<'abandoned'>(res => { x.abandon = () => res('abandoned'); });
        x.status = 'opening'; this.changed();
        const opening = x.radio.open().then(() => 'open' as const, (e: Error) => e);
        const got = await Promise.race([opening, abandoned, sleep(OPEN_WAIT_MS).then(() => 'late' as const)]);
        if (got !== 'open') {
          // the device may be open with its interface unclaimed (the open failed after opening it): close it
          if (got !== 'abandoned' && got !== 'late') await this.shut(x.dev);
          // given up on while it was still opening: whether it opens or fails later, it is closed then, and the device
          // stays the pool's until it is (no one else can have opened it meanwhile)
          else this.linger(x, opening.then(() => this.shut(x.dev)));
          this.endRun(x, run);
          if (got === 'abandoned') continue;
          this.giveUp(x, failed, got === 'late' ? 'it did not answer in 10 seconds' : got.message);
          break;
        }
        this.failedDevs.delete(x.dev);
        // let go while it was opening: its driver never starts, so it cannot stream for a feature that is gone
        if (!live() || x.want !== 'run') { await this.shut(x.dev); this.endRun(x, run); continue; }
        // what it said before it closed no longer holds; its first samples mark it running (block())
        x.settle.forget();
        if (x.settle.target) x.settle.request(x.settle.target, performance.now(), false);
        let silentRun = false;
        x.started = () => {
          // first samples after it was let go count for nothing
          if (!live() || x.run !== run) return;
          if (!x.named) { x.named = true; this.host.log(`${x.letter} is ${x.radio.label}`); }
          this.changed(); opened();
        };
        // opened, but no samples: its bring-up hangs, and it would hold up every radio opened after it
        const noStart = setTimeout(() => { if (x.run === run && x.status === 'opening') { silentRun = true; this.stop(x); } }, OPEN_WAIT_MS);
        const running = x.radio.run().catch(e => this.host.log(`${x.letter}: ${(e as Error).message}`));
        // abandoned, its driver may still close the device when it finally ends: the device stays the pool's until then
        if (await Promise.race([running, abandoned]) === 'abandoned') this.linger(x, running);
        clearTimeout(noStart);
        x.started = null;
        await this.shut(x.dev);
        this.endRun(x, run);
        if (silentRun && live()) { this.giveUp(x, failed, 'it opened but sent no samples in 10 seconds'); break; }
        // the driver ended on its own (unplugged, or an error it logged)
        if (x.stopping !== run && live() && x.want === 'run') {
          this.fail(`${x.letter} stopped: it was unplugged or its driver failed.`);
          this.wanted = this.wanted.filter(d => d !== x.dev);
          x.want = 'gone';
        }
      }
    } finally {
      x.status = 'idle';
      const i = this.rigs.indexOf(x);
      if (i >= 0) { this.rigs.splice(i, 1); this.changed(); }
    }
  }

  /** [x]'s device stays the pool's until [p] (an open or a run given up on) settles too. */
  private linger(x: Rig, p: Promise<unknown>): void {
    const l: Promise<void> = Promise.all([x.lingering, p]).then(() => { if (x.lingering === l) x.lingering = null; });
    x.lingering = l;
  }

  /** [x] could not be used: it is forgotten, not picked by ADD on its own again, and the feature is told why. */
  private giveUp(x: Rig, failed: (e: Error) => void, why: string): void {
    this.failedDevs.add(x.dev);
    this.wanted = this.wanted.filter(d => d !== x.dev);
    failed(new Error(`${x.letter} could not open: ${why}`));
    x.want = 'gone';
  }

  /** Run [run] of [x] is over: its stop timer, if set for it, goes with it. */
  private endRun(x: Rig, run: number): void {
    if (x.run !== run) return;
    if (x.killRun === run) this.clearKill(x);
    x.active = 0; x.abandon = null;
  }
  private clearKill(x: Rig): void {
    if (x.kill) clearTimeout(x.kill);
    x.kill = null; x.killRun = 0;
  }

  private async shut(d: USBDevice): Promise<void> {
    try { if (d.opened) await d.close(); } catch { /* gone */ }
  }

  private end(x: Rig): void {
    x.want = 'gone';
    x.sink = null;
    this.stop(x);
    x.nudge?.();
  }

  /** Its current run stops. A driver that has not let go after [STOP_WAIT_MS] (a USB read never finished, an open
   *  never answered) has its device closed under it, and the run is abandoned. */
  private stop(x: Rig): void {
    const run = x.active;
    x.stopping = x.run;
    x.radio.stop();
    // between runs there is no driver to wait for; one timer per radio, for the run it was set for
    if (!run || x.killRun === run) return;
    this.clearKill(x);
    x.killRun = run;
    x.kill = setTimeout(() => {
      x.kill = null; x.killRun = 0;
      if (x.run !== run || !this.alive.has(x)) return;
      this.host.log(`${x.letter} did not let go in time: closing its device`);
      try { x.radio.releaseNow?.(); } catch { /* gone */ }
      void this.shut(x.dev);
      x.abandon?.();
    }, STOP_WAIT_MS);
  }

  /** Stop one extra for good, and forget it. Its device stays the pool's until its driver has let it go. */
  remove(lease: Lease, slot: number): void {
    const x = this.lease === lease ? this.rigs.find(e => e.slot === slot) : undefined;
    if (!x) return;
    this.wanted = this.wanted.filter(d => d !== x.dev);
    this.rigs.splice(this.rigs.indexOf(x), 1);
    this.end(x);
    this.changed();
  }

  /** Where an extra's usable blocks go (the buffers are the sink's to keep). */
  sink(lease: Lease, x: Receiver, f: ((b: Int8Array, broke: boolean, at: number) => void) | null): void { const r = this.own(lease, x); if (r) r.sink = f; }

  /** An extra to [hz] at [rate]; its samples are skipped until the radio confirms the frequency. */
  tune(lease: Lease, x: Receiver, hz: number, rate: number): void {
    const r = this.own(lease, x);
    if (!r) return;
    r.settle.request(hz, performance.now(), silent(r.radio));
    r.radio.targetFreqHz = hz;
    r.radio.targetRateHz = rate;
  }

  /** An extra's gain in HackRF terms, which each driver maps onto its own, with the radio's own automatic gain off.
   *  Its samples are skipped until the change has landed. */
  setGain(lease: Lease, x: Receiver, lnaDb: number, vgaDb: number): void {
    const rig = this.own(lease, x);
    if (!rig) return;
    const r = rig.radio;
    if (r.kind === 'pluto') (r as PlutoSdr).hwAgc = false;
    else if (r.kind === 'rtlsdr') { const t = r as RtlSdr; t.tunerAgc = false; t.rtlAgc = false; }
    r.setGain(lnaDb, vgaDb, false);
    rig.settle.request(rig.settle.target, performance.now(), silent(r));
  }

  /** Stop an extra streaming while the feature has no use for it (its device closes, so the bus is free); [wake]
   *  brings it back. */
  park(lease: Lease, x: Receiver): void {
    const r = this.own(lease, x);
    if (!r || r.want !== 'run') return;
    r.want = 'idle';
    this.stop(r);
  }
  wake(lease: Lease, x: Receiver): void {
    const r = this.own(lease, x);
    if (!r || r.want !== 'idle') return;
    r.want = 'run';
    r.nudge?.();
  }
}

const sleep = (ms: number) => new Promise<void>(res => setTimeout(res, ms));
