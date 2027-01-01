/**
 * The Duplex and Radar screens: what a radio that sends and receives at once can do that a half-duplex one cannot.
 * - Duplex (THRU, REFLECT, LOOP): a network analyzer (duplex.ts NetSweep). It sweeps live from the moment it opens,
 *   sweep after sweep, on a big display in the waterfall's place that answers what the mode is for; every setting applies at once. BAND
 *   picks a common band (or FROM and TO a band of your own), CAL takes the reference the trace is measured against,
 *   and the plot reads out wherever it is touched.
 * - Radar (MOTION): a CW Doppler radar (duplex.ts DopplerRadar). The orb traces the echo's phase as things move, the
 *   micro-Doppler waterfall shows their speed toward or away over time. It runs from the moment it opens too.
 * Each visit is a session: leaving ends it, and anything still starting from it stops itself, so no tone outlives
 * its screen. main.ts supplies the radio and the transmitter through `Host`, with the waterfall over it as every
 * receiver has.
 */

import { DopplerRadar, NetSweep, SWEEP_RATE, TONE_OFFSET, antennaMatch, leftOutNote, passband, swrFromRl, sweepFreqs, sweepSkip, sweepStart, type DuplexMode, type SweepPoint, type SweepRadio } from './duplex.js';
import { blockedBand, blockedMessage } from './tx-bands.js';
import { alpha, colors } from './analyzer-paint.js';
import { heat } from './wf-palette.js';
import { fmtSpeedMs } from './units.js';

export interface Host {
  /** The full-duplex radio, or null. */
  radio(): (SweepRadio & { loopback: boolean; label: string; rateHz: number; limits: { minHz: number; maxHz: number } }) | null;
  /** The tone on (true when it started); goes through the transmit gate, so the safety prompt comes first. */
  toneOn(hz: number, txVgaDb: number): boolean;
  /** A transmission still running (one just stopped may take a moment to end). */
  txBusy(): boolean;
  /** Whether the transmit safety question is still to be answered. */
  needsPrompt(): boolean;
  toneRefusal(hz: number): string;
  /** Whether Settings allows transmitting in protected bands (off: a sweep leaves out the steps in them). */
  allowProtected(): boolean;
  toneOff(): void;
  /** Every receive block to [f] while set, and [gap] when the radio drops samples. */
  tap(f: ((b: Int8Array) => void) | null, gap?: () => void): void;
  /** Hold the receive gain at [db] (the automatic gain off); null gives it back. */
  holdGain(db: number | null): void;
  log(s: string): void;
  showing(): boolean;
  /** A step was measured (the dial follows it). */
  stepped?(): void;
  /** The waterfall palette the rest of the app draws with: 256 RGBA entries, low to high. */
  palette?(): Uint8ClampedArray;
}

const MODES: { id: DuplexMode; word: string; how: string }[] = [
  { id: 'reflect', word: 'SWR · S11', how: 'Bridge on TX and RX, antenna on DUT. CAL OPEN first.' },
  { id: 'thru', word: 'THRU · S21', how: 'TX into the device, device into RX. CAL THRU with a cable first.' },
  { id: 'loop', word: 'SELF-TEST', how: 'Nothing to connect. Checks the analyzer.' },
];
/** Common bands to sweep, MHz. */
const BANDS: [string, number, number][] = [
  ['2 M', 144, 148], ['1.25 M', 222, 225], ['70 CM', 420, 450], ['33 CM', 902, 928], ['23 CM', 1240, 1300],
  ['13 CM', 2300, 2450], ['9 CM', 3300, 3500], ['5 CM', 5650, 5925], ['ALL', 70, 6000],
];
const POINTS = [51, 101, 201] as const;
/** The tone's level, as HackRF TX VGA terms the transmitter maps onto the Pluto's attenuation (61 is full power):
 *  LOW about -53 dBm out, MID about -33, HIGH about -13, all safe into the receiver over a plain cable. */
const LEVELS: { word: string; vga: number }[] = [
  { word: '−53 dBm', vga: 1 }, { word: '−33 dBm', vga: 21 }, { word: '−13 dBm', vga: 41 },
];
/** The radar's bands (ISM), MHz: higher turns the same motion into more Doppler. */
const RADAR_BANDS = [915, 2450, 5800] as const;
/** The receive gain a sweep holds, and the radar's. */
const SWEEP_GAIN = 20, RADAR_GAIN = 30;
/** Sweeps kept for the history map, and Doppler rows for the micro-Doppler waterfall (10 s at 20 a second). */
const HISTORY = 120, DOP_ROWS = 200;
/** Doppler this far over what is usual in its bin reads as something moving. */
const MOVING_DB = 15;
/** The micro-Doppler view's half span, m/s. */
const VIEW_MS = 6;

export const DUPLEX_ABOUT = 'Antenna turns a radio that sends and receives at once into a scalar network analyzer. The transmitter puts out one tone, both ends step across the band together, and the receiver measures that tone at every step. SWR (S11) reads an antenna through a return-loss bridge or a directional coupler, for its resonance, return loss, SWR and 2:1 bandwidth. THRU (S21) measures a filter, cable, attenuator or amplifier, for its insertion loss or gain and its -3 dB passband. SELF-TEST loops the Pluto\'s TX into its RX inside the chip, with nothing on the air. Calibrate first, CAL OPEN for SWR and CAL THRU with a cable for THRU, and keep the same band and points after. Power levels are approximate. A plain cable from TX to RX is safe at every level here, and an amplifier needs an attenuator ahead of it. It measures magnitude only, not phase, so there is no Smith chart.';
export const RADAR_ABOUT = 'Radar turns a radio that sends and receives at once into a Doppler radar. Put an antenna on each port: the transmitter holds one tone and the receiver hears its echoes. Anything that moves turns its echo\'s phase, the orb traces it, and the waterfall shows its speed toward or away over time. TOWARD and AWAY name the strongest motion and its speed. It learns what is still for two seconds when it starts, so keep clear of the antennas then. Wave a hand, walk past, breathe near it. A higher band turns the same motion into more Doppler.';

const esc = (s: string) => s.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]!));
const mhz = (hz: number) => (hz / 1e6).toFixed(hz % 1e6 === 0 ? 0 : 3);
const C = 299_792_458;
const sleep = (ms: number) => new Promise<void>(res => setTimeout(res, ms));

export class DuplexUi {
  mode: DuplexMode = 'reflect';
  startHz = 144e6;
  stopHz = 148e6;
  points: number = 101;
  level = 0;
  radarMhz: number = 2450;
  /** The analyzer sweeps continuously unless PAUSE is tapped. */
  live = true;
  private sweep: NetSweep | null = null;
  /** The live loop is running (from starting the tone to letting it go). */
  private looping = false;
  /** Bumped on every leave: whatever a visit started and is still waiting on stops itself when it sees the change. */
  private session = 0;
  /** Something changed that the loop must start over for (band, points, mode, level). */
  private dirty = false;
  private trace: SweepPoint[] = [];
  /** Finished sweeps, newest last, as the plot reads them when they finished. */
  private history: { v: number[]; key: string }[] = [];
  /** The last whole sweep, as the plot read it (with its reference, if any), for the reading line. */
  private lastFull: { hz: number; v: number }[] = [];
  /** The reference per mode, with the band and points it was taken on (a CAL holds for that sweep only). */
  private cal: Partial<Record<DuplexMode, { key: string; db: number[]; skipped: number[] }>> = {};
  private calNext = false;
  private note = '';
  /** Which steps the sweep leaves out for protected bands ('' for none). */
  private skipNote = '';
  /** The frequency being measured right now, for the dial (0: none). */
  stepHz = 0;
  /** The frequency under a finger or the pointer on the plot, for the readout there (0: none). */
  private cursorHz = 0;
  private box: HTMLElement | null = null;
  private raf = 0;
  // MOTION
  private radar: DopplerRadar | null = null;
  private starting = false;
  private dop: Float32Array[] = [];
  /** The waterfall's color floor: the spectra's median, averaged over a few seconds so the picture never re-shades at once. */
  private dopFloor: number | null = null;
  /** The micro-Doppler picture, one row added per Doppler frame and scrolled, never drawn again whole. */
  private wf: HTMLCanvasElement | null = null;
  /** The heat palette as a table (256 steps), so a row costs a lookup a pixel. */
  private static lut: Uint8ClampedArray | null = null;
  private lastPaint = 0;
  private peak = { hz: 0, overDb: 0 };
  /** The last motion read, held a moment so the readout does not flicker between frames. */
  private held = { hz: 0, overDb: 0, at: -1e9 };
  private orbScale = 1e-4;
  private loop = 0;

  /** [app] 'radar' is the Doppler radar on its own; 'duplex' the network analyzer. */
  constructor(private readonly host: Host, readonly app: 'duplex' | 'radar' = 'duplex') { if (app === 'radar') { this.mode = 'motion'; this.level = 2; } }

  get running(): boolean { return this.looping || !!this.radar; }
  private key(): string { return `${this.startHz}:${this.stopHz}:${this.points}`; }
  private calFor(): number[] | null { const c = this.cal[this.mode]; return c && c.key === this.key() ? c.db : null; }

  html(): string {
    const seg = (name: string, vals: { v: string; w: string }[], cur: string) => `<div class="seg">${vals.map(x => `<button data-dx${name}="${x.v}" class="${cur === x.v ? 'on' : ''}">${x.w}</button>`).join('')}</div>`;
    const lvl = `<div class="ctlrow dx-row"><span class="rl">TX POWER</span>${seg('lvl', LEVELS.map((l, i) => ({ v: String(i), w: l.word })), String(this.level))}</div>`;
    if (this.mode === 'motion') return `
      <div class="dx-status" id="dx-status"></div>
      <div class="dx-radar"><div class="dx-orb"><canvas id="dx-orb"></canvas></div><div class="dx-dop"><canvas id="dx-dop"></canvas></div></div>
      <div class="ctlrow dx-row"><span class="rl">BAND</span>${seg('band', RADAR_BANDS.map(b => ({ v: String(b), w: `${b} MHZ` })), String(this.radarMhz))}</div>
      ${lvl}
      <div class="ctlrow dx-row"><button class="chip" id="dx-clear">CLEAR</button></div>`;
    const bands = BANDS.map(([w, a, z]) => `<button class="chip" data-dxpre="${a}:${z}">${w}</button>`).join('');
    return `
      <div class="dx-status" id="dx-status"></div>
      <div class="ctlrow dx-row"><span class="rl">MODE</span>${seg('mode', MODES.map(m => ({ v: m.id, w: m.word })), this.mode)}</div>
      <div class="dx-how" id="dx-how"></div>
      <div class="ctlrow dx-row dx-bands"><span class="rl">BAND</span>${bands}</div>
      <div class="ctlrow dx-row"><span class="rl">FROM</span><input id="dx-start" class="txin dx-hz" inputmode="decimal" value="${mhz(this.startHz)}" aria-label="from, MHz"><span class="rl">TO</span><input id="dx-stop" class="txin dx-hz" inputmode="decimal" value="${mhz(this.stopHz)}" aria-label="to, MHz"><span class="rl">MHZ</span></div>
      <div class="ctlrow dx-row"><span class="rl">POINTS</span>${seg('pts', POINTS.map(p => ({ v: String(p), w: String(p) })), String(this.points))}</div>
      ${lvl}
      <div class="ctlrow dx-row"><button class="tog" id="dx-go"></button><button class="chip" id="dx-cal"></button></div>`;
  }

  mount(root: HTMLElement): void {
    this.box = root.querySelector<HTMLElement>('.dx-controls') ?? root;
    this.bind();
    this.resume();
  }

  /**
   * Running, if it is not yet and can be: on entry, once the transmit question is answered, once a radio connects,
   * after RUN.
   */
  resume(): void {
    if (!this.host.showing()) return;
    if (this.app === 'radar') { if (!this.radar && !this.starting) void this.goMotion(); }
    else if (this.live && !this.looping) void this.runLive();
  }

  /** Leaving the app: this visit's session ends, and everything it started stops. */
  close(): void {
    this.session++;
    this.sweep?.stop();
    this.stopMotion();
  }

  /** A setting the live sweep must start over for. */
  private changed(clearTrace = true): void {
    if (clearTrace) { this.trace = []; this.history = []; this.lastFull = []; this.skipNote = ''; }
    this.dirty = true;
    this.sweep?.stop();
    this.refresh();
    this.resume();
  }

  /** The radar again from the top (a new band or level). */
  private restartMotion(): void { if (this.radar) { this.stopMotion(); this.resume(); } }

  private bind(): void {
    const root = this.box;
    if (!root) return;
    root.querySelectorAll<HTMLButtonElement>('[data-dxmode]').forEach(b => b.onclick = () => {
      if (b.dataset.dxmode === this.mode) return;
      this.mode = b.dataset.dxmode as DuplexMode; this.note = ''; this.changed();
    });
    root.querySelectorAll<HTMLButtonElement>('[data-dxpts]').forEach(b => b.onclick = () => { this.points = Number(b.dataset.dxpts); this.changed(); });
    root.querySelectorAll<HTMLButtonElement>('[data-dxlvl]').forEach(b => b.onclick = () => {
      this.level = Number(b.dataset.dxlvl);
      if (this.app === 'radar') { this.refresh(); this.restartMotion(); } else this.changed(false);
    });
    root.querySelectorAll<HTMLButtonElement>('[data-dxband]').forEach(b => b.onclick = () => {
      this.radarMhz = Number(b.dataset.dxband); this.dop = []; this.wf = null; this.refresh(); this.restartMotion();
    });
    const setBand = (a: number, z: number) => {
      if (!(a > 0 && z > a && Number.isFinite(a) && Number.isFinite(z))) return;
      this.startHz = a; this.stopHz = z;
      const s = root.querySelector<HTMLInputElement>('#dx-start'), e = root.querySelector<HTMLInputElement>('#dx-stop');
      if (s) s.value = mhz(a);
      if (e) e.value = mhz(z);
      this.cursorHz = 0;
      this.changed();
    };
    root.querySelectorAll<HTMLButtonElement>('[data-dxpre]').forEach(b => b.onclick = () => {
      const [a, z] = b.dataset.dxpre!.split(':').map(Number);
      setBand(a * 1e6, z * 1e6);
    });
    const typed = () => setBand(Number(root.querySelector<HTMLInputElement>('#dx-start')!.value.replace(',', '.')) * 1e6,
      Number(root.querySelector<HTMLInputElement>('#dx-stop')!.value.replace(',', '.')) * 1e6);
    for (const id of ['#dx-start', '#dx-stop']) {
      const i = root.querySelector<HTMLInputElement>(id);
      if (i) { i.onchange = typed; i.onkeydown = (e) => { if (e.key === 'Enter') typed(); }; }
    }
    // RUN and PAUSE: the analyzer sweeps until paused
    root.querySelector<HTMLButtonElement>('#dx-go')?.addEventListener('click', () => {
      this.live = !this.live;
      if (this.live) { this.note = ''; this.resume(); } else this.sweep?.stop();
      this.refresh();
    });
    // CAL takes the next whole sweep as the reference; with one taken, the same button lets it go
    root.querySelector<HTMLButtonElement>('#dx-cal')?.addEventListener('click', () => {
      if (this.calFor()) { delete this.cal[this.mode]; this.history = []; this.note = 'reference cleared'; this.refresh(); return; }
      this.calNext = true; this.note = 'taking the reference, the next whole sweep becomes it';
      if (!this.live) this.live = true;
      this.changed(false);
    });
    root.querySelector<HTMLButtonElement>('#dx-clear')?.addEventListener('click', () => { this.dop = []; this.wf = null; this.peak = { hz: 0, overDb: 0 }; this.refresh(); });
    // the plot reads out where it is touched or pointed at
    const cv = document.getElementById('dx-cv') as HTMLCanvasElement | null;
    if (cv) {
      const at = (e: PointerEvent) => {
        const r = cv.getBoundingClientRect(), padL = 44, padR = 8;
        const f = (e.clientX - r.left - padL) / (r.width - padL - padR);
        this.cursorHz = f >= 0 && f <= 1 ? this.startHz + f * (this.stopHz - this.startHz) : 0;
        this.schedule();
      };
      cv.onpointermove = at; cv.onpointerdown = at;
      cv.onpointerleave = (e) => { if (e.pointerType === 'mouse') { this.cursorHz = 0; this.schedule(); } };
    }
    this.refresh();
  }

  // ---- the network analyzer ----------------------------------------------------------------------------------

  /** Sweep after sweep while live and on screen, starting over whenever a setting changes. */
  private async runLive(): Promise<void> {
    const my = this.session;
    const alive = () => my === this.session && this.host.showing();
    this.looping = true;
    let toneKey = '';
    let held = false, tapped = false;
    let lastR: ReturnType<Host['radio']> = null;
    try {
      // the analyzer's timing is built on its rate: wait for the stream to be running at it (the app has just asked)
      for (let i = 0; i < 40 && alive() && this.host.radio()?.rateHz !== SWEEP_RATE; i++) await sleep(50);
      while (this.live && alive()) {
        // settings read from here on are this sweep's: a change from now starts it over
        this.dirty = false;
        const r = this.host.radio();
        if (!r) { this.note = 'Antenna needs a radio that sends and receives at once, a PlutoSDR'; break; }
        lastR = r;
        const lo = Math.max(this.startHz, r.limits.minHz), hi = Math.min(this.stopHz, r.limits.maxHz);
        if (hi <= lo) { this.note = `${r.label} tunes ${mhz(r.limits.minHz)} to ${mhz(r.limits.maxHz)} MHz`; break; }
        const freqs = sweepFreqs(lo, hi, this.points);
        const skip = sweepSkip(() => this.host.allowProtected());
        const first = sweepStart(freqs, skip);
        if (first === null) { this.skipNote = ''; this.note = blockedMessage(blockedBand(freqs[0] + TONE_OFFSET)!); break; }
        // the tone starts over when its level or the loopback changes; otherwise it keeps on, retuned by each step
        const want = `${this.level}:${this.mode === 'loop'}`;
        if (want !== toneKey) {
          if (toneKey) { this.host.toneOff(); for (let i = 0; i < 30 && this.host.txBusy(); i++) await sleep(50); }
          if (!alive()) break;
          r.loopback = this.mode === 'loop';
          let on = false;
          for (let i = 0; i < 20 && alive() && !(on = this.host.toneOn(first, LEVELS[this.level].vga)) && this.host.txBusy(); i++) await sleep(100);
          if (!on) { toneKey = ''; this.note = this.host.needsPrompt() ? 'answer the transmit question to start' : this.host.toneRefusal(first) || 'the transmitter is busy with another app'; break; }
          toneKey = want;
          // running now: a note about why it could not start has had its day
          if (this.note.startsWith('answer the transmit') || this.note.startsWith('the transmitter is busy') || this.note.startsWith('transmit is switched off') || this.note.startsWith('blocked: ')) this.note = '';
          if (this.dirty) continue;   // changed while the tone was starting: read the settings again
        }
        if (!held) { this.host.holdGain(SWEEP_GAIN); held = true; }
        const s = this.sweep = new NetSweep(r, SWEEP_RATE);
        this.host.tap(b => s.feed(b)); tapped = true;
        const cal = this.calNext;
        this.trace = [];
        this.skipNote = leftOutNote(freqs.filter(skip));
        this.refresh();
        const pts = await s.run(freqs, (p) => { this.trace.push(p); this.stepHz = p.hz; this.host.stepped?.(); this.schedule(); }, skip);
        if (!alive()) break;
        if (this.dirty || pts.length !== freqs.length) continue;   // a setting changed or PAUSE: start over, or stop
        if (cal) {
          this.cal[this.mode] = { key: this.key(), db: pts.map(p => p.db), skipped: s.skipped };
          this.calNext = false; this.history = []; this.lastFull = this.values();
          this.note = this.mode === 'reflect' ? 'reference taken, now put the antenna on the test port' : this.mode === 'thru' ? 'reference taken, now put the device in place of the cable' : 'reference taken';
        } else {
          if (this.note.startsWith('reference taken')) this.note = '';
          this.lastFull = this.values();
          this.history.push({ v: this.lastFull.map(p => p.v), key: this.key() });
          if (this.history.length > HISTORY) this.history.shift();
        }
      }
    } finally {
      if (tapped) this.host.tap(null);
      if (toneKey) this.host.toneOff();
      if (held) this.host.holdGain(null);
      if (lastR) lastR.loopback = false;
      this.sweep = null;
      this.looping = false;
      this.refresh();
    }
  }

  // ---- the radar ---------------------------------------------------------------------------------------------

  private async goMotion(): Promise<void> {
    const my = this.session;
    const alive = () => my === this.session && this.host.showing();
    const r = this.host.radio();
    if (!r) { this.note = 'Radar needs a radio that sends and receives at once, a PlutoSDR'; this.refresh(); return; }
    const hz = this.radarMhz * 1e6;
    if (hz < r.limits.minHz || hz > r.limits.maxHz) { this.note = `${r.label} tunes ${mhz(r.limits.minHz)} to ${mhz(r.limits.maxHz)} MHz`; this.refresh(); return; }
    r.loopback = false;
    this.starting = true;
    let on = false;
    try {
      // the radar's timing is built on its rate: wait for the stream to be running at it (the app has just asked)
      for (let i = 0; i < 40 && alive() && r.rateHz !== SWEEP_RATE; i++) await sleep(50);
      // a tone still ending (the last band's, a moment ago) is let finish first
      for (let i = 0; i < 20 && alive() && !(on = this.host.toneOn(hz, LEVELS[this.level].vga)) && this.host.txBusy(); i++) await sleep(100);
      if (on && !alive()) { this.host.toneOff(); return; }   // left while it was starting: nothing is left on
      if (!on) { this.note = this.host.needsPrompt() ? 'answer the transmit question to start' : this.host.toneRefusal(hz) || 'the transmitter is busy with another app'; this.refresh(); return; }
      this.host.holdGain(RADAR_GAIN);
      await r.tuneBoth(hz);
      if (!alive()) { this.host.toneOff(); this.host.holdGain(null); return; }
    } finally { this.starting = false; }
    this.dop = []; this.dopFloor = null; this.wf = null; this.orbScale = 1e-4; this.note = '';
    this.radar = new DopplerRadar(SWEEP_RATE, TONE_OFFSET, spec => {
      this.dop.push(spec); if (this.dop.length > DOP_ROWS) this.dop.shift();
      const med = Float32Array.from(spec).sort()[spec.length >> 1];
      this.dopFloor = this.dopFloor === null ? med : this.dopFloor + 0.05 * (med - this.dopFloor);
      this.wfRow(spec);
      this.peak = this.radar?.motion(MOVING_DB) ?? { hz: 0, overDb: 0 };
      if (this.peak.overDb >= MOVING_DB) this.held = { ...this.peak, at: performance.now() };
    });
    const radar = this.radar;
    // a frame drawn across a break is covered by the one before it (taking it off would scroll the waterfall back)
    radar.onBreak = () => { const d = this.dop; if (d.length > 1) d[d.length - 1] = d[d.length - 2]; this.wfRepeat(); };
    this.host.tap(b => radar.feed(b), () => radar.gap());
    this.host.log(`Radar: on ${this.radarMhz} MHz`);
    this.refresh();
    const tick = (t: number) => {
      if (!this.radar) return;
      if (t - this.lastPaint >= 33) { this.lastPaint = t; this.refresh(); }
      this.loop = requestAnimationFrame(tick);
    };
    this.loop = requestAnimationFrame(tick);
  }

  private stopMotion(): void {
    if (!this.radar) return;
    const r = this.radar;
    this.host.log(`Radar: stopped, still echo ${r.stillDb.toFixed(0)} dBFS, LOs ${Math.abs(r.offsetHz).toFixed(1)} Hz apart, ${r.breaks} breaks in the tone skipped`);
    this.radar = null;
    cancelAnimationFrame(this.loop);
    this.host.tap(null);
    this.host.toneOff();
    this.host.holdGain(null);
    this.note = '';
    this.refresh();
  }

  /**
   * The radar's reading in fixed slots, so nothing on screen moves as it changes: which way (TOWARD, AWAY, STILL),
   * how fast, and how far over the usual.
   */
  private motionHtml(): string {
    const r = this.radar;
    const h = this.held, live = performance.now() - h.at < 800;
    let dir = 'OFF', cls = 'off', spd = '—', ovr = '—';
    if (r && !r.settled) { dir = 'LEARNING'; cls = 'learn'; }
    else if (r && live) {
      const v = this.speed(h.hz);
      dir = v > 0 ? 'TOWARD' : 'AWAY'; cls = v > 0 ? 'toward' : 'away';
      spd = fmtSpeedMs(Math.abs(v), 1); ovr = `${h.overDb.toFixed(0)} dB`;
    } else if (r) { dir = 'STILL'; cls = 'still'; }
    return `<div class="dx-mo"><span class="dx-dir dx-${cls}">${dir}</span><span class="dx-spd">${esc(spd)}</span><span class="dx-ovr">${esc(ovr)}</span></div>`;
  }

  /** Doppler Hz to speed, m/s (positive: toward). */
  private speed(hz: number): number { return hz * C / (this.radarMhz * 1e6) / 2; }

  // ---- drawing -----------------------------------------------------------------------------------------------

  private schedule(): void { if (!this.raf) this.raf = requestAnimationFrame(() => { this.raf = 0; this.refresh(); }); }

  /** The trace as the mode reads it: raw dB full scale, or against the reference. */
  private values(): { hz: number; v: number }[] {
    const c = this.calFor(), left = this.cal[this.mode]?.skipped;
    // a step the reference left out has nothing to be read against, so it has no value either
    return this.trace.map((p, i) => ({ hz: p.hz, v: c && Number.isFinite(c[i]) ? p.db - c[i] : c && left?.includes(i) ? NaN : p.db }));
  }

  refresh(): void {
    const root = this.box;
    if (!root || !this.host.showing()) return;
    root.querySelectorAll<HTMLButtonElement>('[data-dxmode]').forEach(b => b.classList.toggle('on', b.dataset.dxmode === this.mode));
    root.querySelectorAll<HTMLButtonElement>('[data-dxpts]').forEach(b => b.classList.toggle('on', Number(b.dataset.dxpts) === this.points));
    root.querySelectorAll<HTMLButtonElement>('[data-dxlvl]').forEach(b => b.classList.toggle('on', Number(b.dataset.dxlvl) === this.level));
    root.querySelectorAll<HTMLButtonElement>('[data-dxband]').forEach(b => b.classList.toggle('on', Number(b.dataset.dxband) === this.radarMhz));
    root.querySelectorAll<HTMLButtonElement>('[data-dxpre]').forEach(b => { const [a, z] = b.dataset.dxpre!.split(':').map(Number); b.classList.toggle('on', a * 1e6 === this.startHz && z * 1e6 === this.stopHz); });
    const go = root.querySelector<HTMLButtonElement>('#dx-go');
    if (go) { go.textContent = this.live ? 'PAUSE' : 'RUN'; go.classList.toggle('on', this.live); }
    const cal = root.querySelector<HTMLButtonElement>('#dx-cal');
    if (cal) { const has = !!this.calFor(); cal.textContent = this.calNext ? 'TAKING CAL' : has ? 'CLEAR CAL' : this.mode === 'reflect' ? 'CAL OPEN' : this.mode === 'thru' ? 'CAL THRU' : 'CAL'; cal.classList.toggle('on', has || this.calNext); }
    const how = root.querySelector<HTMLElement>('#dx-how');
    if (how) { const t = MODES.find(m => m.id === this.mode)?.how ?? ''; if (how.textContent !== t) how.textContent = t; }
    const st = root.querySelector<HTMLElement>('#dx-status');
    if (st) {
      let html: string;
      if (this.mode === 'motion') {
        const words = [`${this.radarMhz} MHz`, `λ ${(C / (this.radarMhz * 1e6) * 100).toFixed(1)} cm`, this.radar ? 'ON' : this.starting ? 'STARTING' : 'OFF'];
        html = `<span class="dx-head">${esc(words.join(' · '))}</span>${this.motionHtml()}${this.note ? `<div class="dx-why">${esc(this.note)}</div>` : ''}`;
      } else {
        const step = (this.stopHz - this.startHz) / Math.max(1, this.points - 1);
        const words = [`${this.points} points`, `${step >= 1e6 ? `${(step / 1e6).toFixed(2)} MHz` : `${Math.round(step / 1e3)} kHz`} steps`, this.calFor() ? 'CALIBRATED' : 'NOT CALIBRATED', this.live ? 'LIVE' : 'PAUSED'];
        html = `<span class="dx-head">${esc(words.join(' · '))}</span>${this.note ? `<div class="dx-why">${esc(this.note)}</div>` : ''}${this.skipNote ? `<div class="dx-why">${esc(this.skipNote)}</div>` : ''}`;
      }
      if (st.innerHTML !== html) st.innerHTML = html;
    }
    if (this.mode === 'motion') {
      const orb = root.querySelector<HTMLCanvasElement>('#dx-orb'), dop = root.querySelector<HTMLCanvasElement>('#dx-dop');
      if (orb) this.paintOrb(orb);
      if (dop) this.paintDoppler(dop);
    } else {
      const cv = document.getElementById('dx-cv') as HTMLCanvasElement | null;
      if (cv) this.paint(cv);
    }
  }

  private fit(cv: HTMLCanvasElement, h0: number): { g: CanvasRenderingContext2D; W: number; H: number; dpr: number } {
    const dpr = window.devicePixelRatio || 1;
    const W = Math.max(120, Math.round(cv.clientWidth * dpr)), H = Math.max(80, Math.round((cv.clientHeight || h0) * dpr));
    if (cv.width !== W || cv.height !== H) { cv.width = W; cv.height = H; }
    return { g: cv.getContext('2d')!, W, H, dpr };
  }

  /**
   * The instrument's display, in the panel where a receiver has its waterfall. It answers the question each mode is for:
   * REFLECT with a reference is an SWR curve over its zones (green under 1.5, amber to 2, red above), the antenna's
   * best match marked and its 2:1 span shaded; THRU with a reference finds the passband, its -3 dB edges and the band
   * between them; LOOP says how flat the path is. A headline over the plot gives the numbers that matter, read from
   * the last whole sweep so they hold still while the next one draws.
   */
  private paint(cv: HTMLCanvasElement): void {
    const { g, W, H, dpr } = this.fit(cv, 320), k = colors(cv);
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    const pad = { l: 48 * dpr, r: 10 * dpr, t: 10 * dpr, b: 22 * dpr };
    const pw = W - pad.l - pad.r, ph = H - pad.t - pad.b;
    // the new sweep as far as it has come, and the last whole one: together, the newest reading at every frequency
    const cur = this.values(), prev = this.lastFull.length === this.points ? this.lastFull : [];
    const merged = prev.length ? prev.map((p, i) => (i < cur.length ? cur[i] : p)) : cur;
    const v = merged.filter(p => Number.isFinite(p.v));
    const cal = !!this.calFor();
    const swrMode = this.mode === 'reflect' && cal;
    const x = (hz: number) => pad.l + (hz - this.startHz) / (this.stopHz - this.startHz) * pw;
    // the y axis: SWR from 1 to 5 (log spaced, as a meter's) in REFLECT with a reference, dB otherwise
    const SWR_TOP = 5;
    const swrOf = (d: number) => Math.min(SWR_TOP, swrFromRl(-d));
    let top = 0, bot = -60;
    if (v.length && !swrMode) {
      const mx = Math.max(...v.map(p => p.v)), mn = Math.min(...v.map(p => p.v));
      top = Math.ceil((mx + 2) / 10) * 10; bot = Math.min(top - 20, Math.floor((mn - 2) / 10) * 10);
    }
    const yS = (s: number) => pad.t + (1 - Math.log(Math.max(1, Math.min(SWR_TOP, s))) / Math.log(SWR_TOP)) * ph;
    const y = (d: number) => (swrMode ? yS(swrOf(d)) : pad.t + (top - d) / (top - bot) * ph);
    g.font = `${11 * dpr}px ui-monospace, monospace`; g.textBaseline = 'middle';
    if (swrMode) {
      // the SWR zones, then their gridlines
      const zone = (a: number, b: number, c: string) => { g.fillStyle = c; g.fillRect(pad.l, yS(b), pw, yS(a) - yS(b)); };
      zone(1, 1.5, alpha(k.ok, 0.10)); zone(1.5, 2, alpha(k.accent2, 0.09)); zone(2, SWR_TOP, alpha('#ff5d5d', 0.07));
      g.strokeStyle = alpha(k.muted, 0.25); g.fillStyle = k.muted; g.lineWidth = 1;
      for (const s of [1, 1.5, 2, 3, 5]) {
        g.beginPath(); g.moveTo(pad.l, yS(s)); g.lineTo(W - pad.r, yS(s)); g.stroke();
        g.textAlign = 'right'; g.fillText(`${s}:1`, pad.l - 4 * dpr, yS(s));
      }
    } else {
      g.strokeStyle = alpha(k.muted, 0.25); g.fillStyle = k.muted; g.lineWidth = 1;
      const stepDb = top - bot > 60 ? 20 : 10;
      for (let d = top; d >= bot; d -= stepDb) {
        g.beginPath(); g.moveTo(pad.l, y(d)); g.lineTo(W - pad.r, y(d)); g.stroke();
        g.textAlign = 'right'; g.fillText(`${d}`, pad.l - 4 * dpr, y(d));
      }
    }
    g.strokeStyle = alpha(k.muted, 0.25); g.fillStyle = k.muted;
    g.textAlign = 'center'; g.textBaseline = 'top';
    for (let i = 0; i <= 4; i++) {
      const hz = this.startHz + (this.stopHz - this.startHz) * i / 4;
      g.beginPath(); g.moveTo(x(hz), pad.t); g.lineTo(x(hz), pad.t + ph); g.stroke();
      g.fillText(mhz(Math.round(hz)), Math.min(W - 24 * dpr, Math.max(pad.l + 16 * dpr, x(hz))), pad.t + ph + 5 * dpr);
    }
    if (this.sweep?.running && this.points) {
      g.fillStyle = alpha(k.accent, 0.7);
      g.fillRect(pad.l, 0, pw * Math.min(1, this.trace.length / this.points), 3 * dpr);
    }
    if (!v.length) {
      g.textAlign = 'center'; g.textBaseline = 'middle'; g.fillStyle = k.muted; g.font = `${13 * dpr}px ui-monospace, monospace`;
      g.fillText(this.live ? 'the first sweep draws here as it goes' : 'PAUSED, tap RUN to sweep', pad.l + pw / 2, pad.t + ph / 2, pw - 16 * dpr);
      return;
    }
    // the analysis, from the last whole sweep (or this one, before there is one)
    const basis = prev.length ? prev : v;
    const pb = this.mode === 'thru' && cal ? passband(basis) : null;
    const am = swrMode ? antennaMatch(basis) : null;
    const band = (lo: number | null, hi: number | null, c: string) => {
      const a = x(lo ?? this.startHz), b = x(hi ?? this.stopHz);
      g.fillStyle = c; g.fillRect(a, pad.t, b - a, ph);
      g.strokeStyle = alpha(k.ink, 0.45); g.lineWidth = 1; g.setLineDash([4 * dpr, 4 * dpr]);
      for (const e of [lo, hi]) if (e !== null) { g.beginPath(); g.moveTo(x(e), pad.t); g.lineTo(x(e), pad.t + ph); g.stroke(); }
      g.setLineDash([]);
    };
    if (pb) band(pb.loHz, pb.hiHz, alpha(k.ok, 0.10));
    if (am?.inBand) band(am.loHz, am.hiHz, alpha(k.ok, 0.12));
    const line = (pts: { hz: number; v: number }[]) => {
      g.beginPath();
      let first = true;
      for (const p of pts) { if (!Number.isFinite(p.v)) { first = true; continue; } if (first) g.moveTo(x(p.hz), y(p.v)); else g.lineTo(x(p.hz), y(p.v)); first = false; }
      g.stroke();
    };
    g.lineJoin = 'round';
    // the last whole sweep, faint, where the new one has not reached yet
    if (prev.length && cur.length < prev.length) {
      g.strokeStyle = alpha(k.accent, 0.35); g.lineWidth = 1.5 * dpr;
      line(prev.slice(Math.max(0, cur.length - 1)));
    }
    // the new sweep glows: a wide soft pass under a sharp one
    for (const [w, a] of [[8, 0.16], [2.5, 1]] as const) { g.strokeStyle = alpha(k.accent, a); g.lineWidth = w * dpr; line(cur); }
    // the points that matter, marked
    const dot = (hz: number, d: number, c: string, r = 5) => { g.fillStyle = c; g.beginPath(); g.arc(x(hz), y(d), r * dpr, 0, 2 * Math.PI); g.fill(); };
    if (am) { const b = basis.find(p => p.hz === am.bestHz); if (b) dot(b.hz, b.v, am.bestSwr <= 1.5 ? k.ok : am.bestSwr <= 2 ? k.accent2 : '#ff5d5d', 6); }
    else if (pb) dot(pb.peakHz, pb.peakDb, k.ok, 6);
    else if (!swrMode) {
      const lo = v.reduce((a, b) => (b.v < a.v ? b : a)), hi = v.reduce((a, b) => (b.v > a.v ? b : a));
      dot(lo.hz, lo.v, k.accent2); dot(hi.hz, hi.v, k.ok);
    }
    this.paintHeadline(g, W, pad, dpr, k, basis, pb, am, cal);
    // the cursor: a line where the plot is touched, and the point's reading by it
    if (this.cursorHz) {
      const near = v.reduce((a, b) => (Math.abs(b.hz - this.cursorHz) < Math.abs(a.hz - this.cursorHz) ? b : a));
      const cx = x(near.hz), cy = y(near.v);
      g.strokeStyle = alpha(k.ink, 0.6); g.lineWidth = 1; g.beginPath(); g.moveTo(cx, pad.t); g.lineTo(cx, pad.t + ph); g.stroke();
      g.fillStyle = k.ink; g.beginPath(); g.arc(cx, cy, 3.5 * dpr, 0, 2 * Math.PI); g.fill();
      let txt = `${mhz(near.hz)} MHz  ${near.v.toFixed(1)} ${cal ? 'dB' : 'dBFS'}`;
      if (swrMode) { const s = swrFromRl(-near.v); txt = `${mhz(near.hz)} MHz  SWR ${Number.isFinite(s) ? s.toFixed(2) : 'over 99'}  RL ${(-near.v).toFixed(1)} dB`; }
      g.font = `${12 * dpr}px ui-monospace, monospace`; g.textBaseline = 'top';
      const tw = g.measureText(txt).width + 14 * dpr;
      const bx = Math.min(W - pad.r - tw, Math.max(pad.l, cx - tw / 2)), by = pad.t + ph - 26 * dpr;
      g.fillStyle = alpha(k.paper, 0.88); g.fillRect(bx, by, tw, 20 * dpr);
      g.strokeStyle = alpha(k.ink, 0.35); g.strokeRect(bx, by, tw, 20 * dpr);
      g.fillStyle = k.ink; g.textAlign = 'left'; g.fillText(txt, bx + 7 * dpr, by + 4 * dpr);
    }
  }

  /** The numbers that matter for the mode, big, over the plot's top left. */
  private paintHeadline(g: CanvasRenderingContext2D, W: number, pad: { l: number; t: number; r: number }, dpr: number, k: ReturnType<typeof colors>,
    basis: { hz: number; v: number }[], pb: ReturnType<typeof passband>, am: ReturnType<typeof antennaMatch>, cal: boolean): void {
    let big = '', small = '', tone = k.ink;
    const w = (lo: number | null, hi: number | null) => (lo === null || hi === null ? 'wider than this band' : `${((hi - lo) / 1e6).toFixed(2)} MHz`);
    if (this.mode === 'reflect') {
      if (!cal) { big = 'NOT CALIBRATED'; small = 'tap CAL OPEN with nothing on the bridge\'s DUT port'; tone = k.muted; }
      else if (am) {
        big = `SWR ${am.bestSwr >= 99 ? 'over 99' : am.bestSwr.toFixed(2)}`;
        tone = am.bestSwr <= 1.5 ? k.ok : am.bestSwr <= 2 ? k.accent2 : '#ff5d5d';
        small = am.inBand ? `resonant at ${mhz(am.bestHz)} MHz · 2:1 bandwidth ${w(am.loHz, am.hiHz)}` : `lowest at ${mhz(am.bestHz)} MHz · never under 2:1 in this band`;
      }
    } else if (this.mode === 'thru') {
      if (!cal) { big = 'NOT CALIBRATED'; small = 'tap CAL THRU with a plain cable or barrel in place'; tone = k.muted; }
      else if (pb) {
        big = pb.peakDb > 0.5 ? `GAIN ${pb.peakDb.toFixed(1)} dB` : `LOSS ${Math.max(0, -pb.peakDb).toFixed(1)} dB`;   // insertion loss at the passband's best
        const ctr = pb.loHz !== null && pb.hiHz !== null ? (pb.loHz + pb.hiHz) / 2 : pb.peakHz;
        small = `${pb.peakDb > 0.5 ? 'gain' : 'insertion loss'} at ${mhz(pb.peakHz)} MHz · center ${mhz(Math.round(ctr))} MHz · -3 dB bandwidth ${w(pb.loHz, pb.hiHz)}`;
      }
    } else {
      const f = basis.filter(p => Number.isFinite(p.v));
      if (f.length) {
        const spread = Math.max(...f.map(p => p.v)) - Math.min(...f.map(p => p.v));
        big = spread <= 1 ? 'SELF-TEST OK' : 'SELF-TEST UNEVEN';
        tone = spread <= 1 ? k.ok : k.accent2;
        small = `flat within ${spread.toFixed(1)} dB across the band, nothing on the air`;
      }
    }
    if (!big) return;
    const x0 = pad.l + 12 * dpr, y0 = pad.t + 10 * dpr;
    g.textAlign = 'left'; g.textBaseline = 'top';
    g.font = `700 ${28 * dpr}px ui-monospace, monospace`;
    const bw = g.measureText(big).width;
    g.font = `${12 * dpr}px ui-monospace, monospace`;
    const sw = g.measureText(small).width;
    const boxW = Math.min(W - pad.l - pad.r - 16 * dpr, Math.max(bw, sw) + 24 * dpr);
    g.fillStyle = alpha(k.paper, 0.78); g.fillRect(x0 - 12 * dpr, y0 - 8 * dpr, boxW, 62 * dpr);
    g.fillStyle = tone; g.font = `700 ${28 * dpr}px ui-monospace, monospace`; g.fillText(big, x0, y0, boxW - 24 * dpr);
    g.fillStyle = k.muted; g.font = `${12 * dpr}px ui-monospace, monospace`; g.fillText(small, x0, y0 + 34 * dpr, boxW - 24 * dpr);
  }

  /** The orb: the echo's motion as a glowing trail in the I/Q plane, newest brightest; a ring marks the scale. */
  private paintOrb(cv: HTMLCanvasElement): void {
    const { g, W, H, dpr } = this.fit(cv, 240), k = colors(cv);
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    const cx = W / 2, cy = H / 2, R = Math.min(W, H) * 0.42;
    g.strokeStyle = alpha(k.muted, 0.22); g.lineWidth = 1;
    for (const f of [1, 0.5]) { g.beginPath(); g.arc(cx, cy, R * f, 0, 2 * Math.PI); g.stroke(); }
    g.beginPath(); g.moveTo(cx - R, cy); g.lineTo(cx + R, cy); g.moveTo(cx, cy - R); g.lineTo(cx, cy + R); g.stroke();
    const rd = this.radar;
    if (!rd) { this.label(g, this.starting ? 'starting' : 'waiting for the radio', W, H, dpr, k.muted); return; }
    const T = DopplerRadar.TRAIL, tr = rd.trail;
    let m = 0;
    for (let i = 0; i < T; i++) m = Math.max(m, Math.hypot(tr[2 * i], tr[2 * i + 1]));
    // the scale follows the motion: up at once, down slowly, so stillness shrinks to a dot rather than noise filling the ring
    this.orbScale = Math.max(this.orbScale * 0.985, m, 2e-5);
    const s = R / this.orbScale;
    const moving = this.peak.overDb >= MOVING_DB;
    const col = moving ? (this.peak.hz > 0 ? k.accent2 : k.accent) : k.muted;
    g.lineCap = 'round'; g.lineJoin = 'round';
    const seg = 30;
    for (let a = 0; a < T; a += seg) {
      g.beginPath();
      for (let j = 0; j <= seg && a + j < T; j++) {
        const i = (rd.trailAt + a + j) % T;
        const px = cx + tr[2 * i] * s, py = cy - tr[2 * i + 1] * s;
        if (j) g.lineTo(px, py); else g.moveTo(px, py);
      }
      const age = a / T, w = (1 + 2 * age) * dpr;
      g.strokeStyle = alpha(col, 0.12 * age * age); g.lineWidth = w * 4; g.stroke();
      g.strokeStyle = alpha(col, 0.08 + 0.92 * age * age); g.lineWidth = w; g.stroke();
    }
    const last = (rd.trailAt + T - 1) % T;
    g.fillStyle = col; g.beginPath(); g.arc(cx + tr[2 * last] * s, cy - tr[2 * last + 1] * s, 4 * dpr, 0, 2 * Math.PI); g.fill();
    this.label(g, `ECHO PHASE · ring ${(20 * Math.log10(this.orbScale)).toFixed(0)} dBFS`, W, H, dpr, k.muted);
  }

  /** The micro-Doppler waterfall: speed across (away left, toward right), time down, newest at the top. */
  private paintDoppler(cv: HTMLCanvasElement): void {
    const { g, W, H, dpr } = this.fit(cv, 240), k = colors(cv);
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    const N = DopplerRadar.N, { half, nb } = this.view();
    const axis = 18 * dpr;
    if (this.wf) { g.imageSmoothingEnabled = true; g.drawImage(this.wf, 0, 0, nb, DOP_ROWS, 0, 0, W, H - axis); }
    // speed ticks: zero in the middle, then the speeds at a quarter and the edge of the Doppler span
    g.fillStyle = k.muted; g.strokeStyle = alpha(k.ink, 0.25); g.lineWidth = 1;
    g.font = `${10 * dpr}px ui-monospace, monospace`; g.textBaseline = 'top'; g.textAlign = 'center';
    const span = half * DopplerRadar.OUT_RATE / N;
    for (const f of [-1, -0.5, 0, 0.5, 1]) {
      const px = W / 2 + f * (W / 2) * (1 - 1 / nb);
      g.beginPath(); g.moveTo(px, 0); g.lineTo(px, H - axis); g.stroke();
      const txt = f === 0 ? '0' : fmtSpeedMs(Math.abs(this.speed(f * span)), 1);
      g.fillText(txt, Math.min(W - 30 * dpr, Math.max(30 * dpr, px)), H - axis + 3 * dpr);
    }
    g.textAlign = 'left'; g.fillText('AWAY', 4 * dpr, 4 * dpr);
    g.textAlign = 'right'; g.fillText('TOWARD', W - 4 * dpr, 4 * dpr);
  }

  /** The bins on view: about ±6 m/s, what people and things near the antennas do, whatever the band. */
  private view(): { half: number; b0: number; nb: number } {
    const N = DopplerRadar.N;
    const half = Math.max(96, Math.min(N / 2, Math.round(2 * VIEW_MS / (C / (this.radarMhz * 1e6)) / (DopplerRadar.OUT_RATE / N))));
    return { half, b0: N / 2 - half, nb: 2 * half };
  }

  /** One Doppler frame onto the waterfall: the picture moves down a row and the frame is colored in at the top, its
   *  colors from a floor that follows the spectra's median (slowly), 40 dB up to full. */
  private wfRow(spec: Float32Array): void {
    const { b0, nb } = this.view();
    if (!this.wf || this.wf.width !== nb) { this.wf = document.createElement('canvas'); this.wf.width = nb; this.wf.height = DOP_ROWS; }
    const c = this.wf.getContext('2d')!;
    c.drawImage(this.wf, 0, 0, nb, DOP_ROWS - 1, 0, 1, nb, DOP_ROWS - 1);
    const lut = DuplexUi.lut ??= (() => { const t = new Uint8ClampedArray(256 * 3); for (let i = 0; i < 256; i++) t.set(heat(i / 255), i * 3); return t; })();
    const img = c.createImageData(nb, 1), d = img.data, floor = this.dopFloor ?? 0;
    for (let i = 0; i < nb; i++) {
      const t = (spec[b0 + i] - floor - 3) / 40, k = Math.max(0, Math.min(255, Math.round(t * 255))) * 3;
      d[4 * i] = lut[k]; d[4 * i + 1] = lut[k + 1]; d[4 * i + 2] = lut[k + 2]; d[4 * i + 3] = t > 0 ? 255 : 90;
    }
    c.putImageData(img, 0, 0);
  }
  /** A frame drawn across a break is covered by the row before it. */
  private wfRepeat(): void { const w = this.wf; if (w) w.getContext('2d')!.drawImage(w, 0, 1, w.width, 1, 0, 0, w.width, 1); }

  private label(g: CanvasRenderingContext2D, s: string, W: number, H: number, dpr: number, color: string): void {
    g.fillStyle = color; g.font = `${10 * dpr}px ui-monospace, monospace`; g.textAlign = 'center'; g.textBaseline = 'bottom';
    g.fillText(s, W / 2, H - 4 * dpr, W - 8 * dpr);
  }
}
