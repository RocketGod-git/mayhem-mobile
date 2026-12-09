/**
 * Car keys, gate and garage remotes, and Mayhem's weather sensors, read from one tuned channel.
 *
 * These decoders (Mayhem's subghzd protocols and ProtoPirate's car keys) want a plain list of levels and how long
 * each lasted. The slicer below makes two such lists from a channel's envelope and discriminator: one for the
 * carrier going on and off, one for the frequency going high and low while the carrier is up. Each decoder reads
 * the list that matches how its device transmits; the frequency-keyed car keys read both polarities, since which
 * tone a fob calls "high" varies.
 */

import { Fam, type FProto } from '../ism/base.js';
import { allProtos } from '../ism/registry.js';
import { parseWeather, weatherName } from '../ism/weather-fields.js';
import { parseRemote, remoteName } from '../ism/remote-fields.js';
import { parseCar, carName } from '../ism/car-fields.js';
import type { PPDecoder, PPHit } from '../ism/pirate/pp-base.js';
import { ppAll } from '../ism/pirate/protos.js';

/** What a key, remote or sensor said, ready to list. */
export interface KeyReading {
  family: 'key' | 'remote' | 'weather';
  model: string;
  /** The transmitter's own identity, when it has one (serial, ID). Empty when it does not. */
  id: string;
  /** Everything else decoded, in order, as label and value. */
  fields: [string, string][];
  /** The frame as received, hex, for de-duplication and the detail card. */
  raw: string;
  bits: number;
}

/**
 * A carrier's first samples are held back until both of its tones have shown up (or this many have gone by, 2 ms
 * at 250 kHz): only then is the middle between them known, and the held samples are read against it, so the
 * opening of the preamble is not lost however long its first symbol is.
 */
const SETTLE_MAX = 512;
/** Less shift than this (in discriminator units, about 2 kHz at 250 kHz) is a plain carrier, not two tones. */
const MIN_SPREAD = 500;
/** A carrier is 10 dB over the noise to come up, and lets go below 7 dB. */
const ON_K = 3.2, OFF_K = 2.2;
/**
 * A mark's edges are cut halfway between the noise and the mark's own level, where the smoothed envelope's rise
 * and fall cross at the same delay, so widths come out true at any strength. It lets go this share of the way
 * below that middle.
 */
const MARK_HYST = 0.15;
/** How long a rising mark is watched for its level before it is cut, in us. */
const RISE_US = 96;
/** Samples kept for backdating an edge (256 us at 250 kHz). */
const RECENT = 64;

/**
 * A 24-bit frame as the 12 tri-state symbols of a PT2262-style encoder, when it is one: every bit pair is 00 (0),
 * 11 (1) or 01 (F, floating). A 10 pair means it is not tri-state (an EV1527-style 20-bit ID and 4-bit button).
 */
export function triState(data: bigint, bits: number): string | null {
  if (bits !== 24) return null;
  let out = '';
  for (let i = 22; i >= 0; i -= 2) {
    const pair = Number((data >> BigInt(i)) & 3n);
    if (pair === 2) return null;
    out += pair === 0 ? '0' : pair === 3 ? '1' : 'F';
  }
  return out;
}

const hex = (v: bigint, w = 1) => v.toString(16).toUpperCase().padStart(w, '0');

/**
 * Levels and durations from one channel. A carrier is present while the envelope stands about ten decibels over
 * the noise (seven to let go, so a dip does not chop it in two); while it is, the frequency is "high" above its
 * own running middle, which tracks wherever in the channel the transmitter actually sits. The on-off stream is
 * cut separately, at the middle of each mark (see MARK_HYST).
 */
export class KeySlicer {
  private usPer = 4; private riseMax = 24;
  private noise = 0; private noiseN = 0;
  private on = false; private fmHi = 0; private fmLo = 0; private bufHi = 0; private away = 0; private skip = 0;
  /** The on-off mark: up, being measured, its level and middle, and samples it has stood below that middle. */
  private mark = false; private rising = false; private riseN = 0; private peak = 0;
  private lvl = 0; private mid = 0; private hyst = 0; private below = 0; private quiet = 0;
  private readonly recent = new Float32Array(RECENT); private readonly recentEnv = new Float32Array(RECENT); private recentAt = 0;
  private readonly settle: number[] = []; private settled = true;
  private ookLvl = false; private ookRun = 0;
  private fmLvl = false; private fmRun = 0;

  constructor(private readonly onOok: (level: boolean, us: number) => void, private readonly onFsk: (level: boolean, us: number) => void) {}

  reset(rate: number): void {
    this.usPer = 1e6 / rate;
    this.riseMax = Math.max(8, Math.min(RECENT - 16, Math.round(RISE_US / this.usPer)));
    this.noise = 0; this.noiseN = 0; this.on = false; this.fmHi = 0; this.fmLo = 0;
    this.mark = false; this.rising = false; this.below = 0; this.quiet = 0;
    this.recent.fill(0); this.recentEnv.fill(0); this.recentAt = 0; this.settle.length = 0; this.settled = true;
    this.ookLvl = false; this.ookRun = 0; this.fmLvl = false; this.fmRun = 0;
  }

  /** The envelope `k` samples before the newest. */
  private envAt(k: number): number { return this.recentEnv[(this.recentAt - 1 - k + RECENT * 2) & (RECENT - 1)]; }

  /**
   * A rising mark has shown its level: cut it where the envelope crossed the middle, backdating the on-off stream
   * (and the carrier, if this starts one) to that sample.
   */
  private markUp(): void {
    this.rising = false;
    const level = this.peak;
    this.mid = (this.noise + level) / 2; this.hyst = (level - this.noise) * MARK_HYST; this.lvl = level;
    let k = 0;
    while (k < RECENT - 1 && this.envAt(k) < this.mid) k++;
    const tail = k;
    while (k < RECENT - 1 && this.envAt(k) >= this.mid) k++;
    if (k === tail) return;
    const up = k - 1;
    const back = Math.min(up, this.ookRun - 1);
    if (this.ookRun - back > 0) this.onOok(false, Math.round((this.ookRun - back) * this.usPer));
    this.ookLvl = true; this.ookRun = back;
    // the current sample is counted again below
    this.mark = true; this.below = Math.max(0, tail - 1);
    if (this.on) return;
    // a new carrier: the backdated samples start the frequency's settling
    this.on = true;
    const fb = Math.max(0, Math.min(up, this.fmRun - 1));
    this.fmRun -= fb;
    this.settle.length = 0; this.bufHi = 0; this.away = 0;
    for (let j = fb; j >= 1; j--) this.settle.push(this.recent[(this.recentAt - 1 - j + RECENT * 2) & (RECENT - 1)]);
    this.skip = Math.min(this.settle.length, 3) + 3;
    this.settled = false;
  }

  process(env: Int16Array, fm: Int16Array, n: number): void {
    const usPer = this.usPer, recent = this.recent, recentEnv = this.recentEnv;
    for (let i = 0; i < n; i++) {
      const e = env[i], f = fm[i];
      recent[this.recentAt] = f; recentEnv[this.recentAt] = e; this.recentAt = (this.recentAt + 1) & (RECENT - 1);
      if (!this.mark && !this.rising) this.quiet++;
      // the noise level, settled quickly at first and slowly after. It is read a rise's length late and only well
      // clear of a mark, so neither a mark's tail nor the start of the next one (before it trips the line) counts.
      if (!this.on && !this.rising && this.quiet > this.riseMax * 2) {
        this.noiseN++;
        this.noise += (this.envAt(this.riseMax) - this.noise) / (this.noiseN < 256 ? this.noiseN : 256);
      }
      if (this.rising) {
        // the mark's level: the highest 4-sample average while it rises, until it levels off or falls back
        this.riseN++;
        const s4 = (e + this.envAt(1) + this.envAt(2) + this.envAt(3)) / 4;
        if (s4 > this.peak) this.peak = s4;
        if (this.riseN >= this.riseMax || (this.riseN >= 4 && s4 < this.peak * 0.75)) this.markUp();
      } else if (!this.mark && this.noiseN > 64 && e > (this.on ? Math.max(this.noise * ON_K, this.mid + this.hyst) : this.noise * ON_K)) {
        this.rising = true; this.riseN = 0; this.peak = 0; this.quiet = 0;
      }
      if (this.mark) {
        if (e >= this.mid) { this.below = 0; this.lvl += (e - this.lvl) / 32; this.mid = (this.noise + this.lvl) / 2; this.hyst = (this.lvl - this.noise) * MARK_HYST; }
        else this.below++;
        if (e < this.mid - this.hyst) {
          // down: the samples since it fell through the middle are the space
          this.mark = false;
          const back = Math.min(this.below - 1, this.ookRun - 1);
          if (this.ookRun - back > 0) this.onOok(true, Math.round((this.ookRun - back) * usPer));
          this.ookLvl = false; this.ookRun = back;
        }
      }
      if (this.on && !this.mark && !this.rising && e < this.noise * OFF_K) this.on = false;
      const on = this.on, mark = this.mark;
      if (mark === this.ookLvl) this.ookRun++;
      else { this.onOok(this.ookLvl, Math.round(this.ookRun * usPer)); this.ookLvl = mark; this.ookRun = 1; }
      // The first few samples of a carrier only settle the middle and the size of the shift; once they have, they
      // are read with the rest, so none of the mark is lost to it.
      if (on && !this.settled) {
        this.hold(f);
        if (this.settle.length >= SETTLE_MAX || this.away >= 4) this.release();
        continue;
      }
      if (!on && !this.settled && this.settle.length) this.release();
      this.fsk(f, on);
    }
  }

  private hold(f: number): void {
    this.settle.push(f);
    // Skipping the backdated samples and the first few after them, while the discriminator swings in from the
    // noise: the first tone is the running average of what is held; the second has arrived once the frequency
    // has stood well away from it for several samples running.
    const k = this.settle.length - this.skip;
    if (k <= 0) return;
    if (k <= 8) { this.bufHi += (f - this.bufHi) / k; return; }
    if (Math.abs(f - this.bufHi) > MIN_SPREAD * 2) this.away++;
    else { this.away = 0; this.bufHi += (f - this.bufHi) / k; }
  }

  /** Both tones are in (or it is a plain carrier): set the extremes from the held samples, then read them in order. */
  private release(): void {
    const s = this.settle;
    // the two tones: the average of the held samples on each side of the middle between the first tone and the
    // newest samples (a plain carrier has only the one)
    const from = Math.min(this.skip, s.length - 1);
    const second = this.away >= 4 ? (s[s.length - 1] + s[s.length - 2] + s[s.length - 3] + s[s.length - 4]) / 4 : this.bufHi;
    const t = (this.bufHi + second) / 2;
    let hi = 0, nh = 0, lo = 0, nl = 0;
    for (let i = from; i < s.length; i++) { if (s[i] > t) { hi += s[i]; nh++; } else { lo += s[i]; nl++; } }
    this.fmHi = nh ? hi / nh : t; this.fmLo = nl ? lo / nl : t;
    this.away = 0; this.bufHi = 0;
    // the backdated and first few samples are the carrier coming up through the noise: they read as the first clean one
    for (let i = 0; i < from; i++) s[i] = s[from];
    this.settled = true;
    for (const v of s) this.fsk(v, true);
    s.length = 0;
  }

  /**
   * One sample of the frequency stream. The two tones are tracked as a high and a low that jump quickly to a new
   * extreme and relax slowly; the level is high above the middle between them, and flips only once the
   * frequency is well past it, so noise riding on one tone cannot flicker it.
   */
  private fsk(f: number, on: boolean): void {
    let l = false;
    if (on) {
      this.fmHi += (f - this.fmHi) * (f > this.fmHi ? 0.25 : 1 / 256);
      this.fmLo += (f - this.fmLo) * (f < this.fmLo ? 0.25 : 1 / 256);
      const spread = this.fmHi - this.fmLo, mid = (this.fmHi + this.fmLo) / 2, h = spread * 0.15;
      l = spread < MIN_SPREAD ? false : f > mid + h ? true : f < mid - h ? false : this.fmLvl;
    }
    if (l === this.fmLvl) this.fmRun++;
    else { this.onFsk(this.fmLvl, Math.round(this.fmRun * this.usPer)); this.fmLvl = l; this.fmRun = 1; }
  }

  /** End whatever is in flight with a long silence, so every decoder finishes its frame. */
  flush(): void {
    const usPer = this.usPer;
    if (this.ookRun) this.onOok(this.ookLvl, Math.round(this.ookRun * usPer));
    if (this.fmRun) this.onFsk(this.fmLvl, Math.round(this.fmRun * usPer));
    this.onOok(false, 50_000); this.onFsk(false, 50_000);
    this.ookLvl = false; this.ookRun = 0; this.fmLvl = false; this.fmRun = 0; this.on = false;
    this.mark = false; this.rising = false; this.below = 0;
  }
}

/** One full set of decoders, fed by one slicer. */
/** Every key, remote and weather decoder that runs on each burst, by name, for the protocol list. */
export function keyProtocols(): { kind: 'key' | 'remote' | 'weather'; name: string; fm: boolean }[] {
  const out = new Map<string, { kind: 'key' | 'remote' | 'weather'; name: string; fm: boolean }>();
  for (const p of allProtos()) {
    const kind = p.family === Fam.WEATHER ? 'weather' : p.family === Fam.REMOTE ? 'remote' : 'key';
    const name = kind === 'weather' ? weatherName(p.sensorType) : kind === 'remote' ? remoteName(p.sensorType) : carName(p.sensorType);
    if (name && name !== 'Unknown' && !out.has(`${kind}/${name}`)) out.set(`${kind}/${name}`, { kind, name, fm: false });
  }
  const pp = ppAll();
  for (const [list, fm] of [[pp.am, false], [pp.fm, true]] as const) {
    for (const d of list) { const k = `key/${d.name}`, e = out.get(k); if (e) e.fm = e.fm || fm; else out.set(k, { kind: 'key', name: d.name, fm }); }
  }
  return [...out.values()];
}

/**
 * Sliced frequency levels shorter than this (us) are discriminator glitches: the shortest FM car-key symbol any
 * decoder accepts is 26 us (65 us less its 39 us tolerance). Twin of Keys.kt.
 */
const GLITCH_US = 26;

export class KeyDecoders {
  readonly slicer: KeySlicer;
  private readonly protos: FProto[];
  private readonly pirAm: PPDecoder[];
  private readonly pirFm: PPDecoder[];
  private readonly pirFmInv: PPDecoder[];

  constructor(private readonly onReading: (r: KeyReading) => void) {
    this.protos = allProtos();
    for (const p of this.protos) p.callback = (q) => this.onHit(q);
    const pp = ppAll();
    this.pirAm = pp.am; this.pirFm = pp.fm; this.pirFmInv = ppAll().fm;
    for (const p of [...this.pirAm, ...this.pirFm, ...this.pirFmInv]) p.onHit = (h) => this.onPirate(h);
    this.slicer = new KeySlicer((l, us) => this.ook(l, us), (l, us) => this.fskSliced(l, us));
  }

  /** The sliced frequency level waiting to go to the decoders, held until the next level proves it was not a glitch. */
  private fskLvl = false;
  private fskUs = 0;

  /**
   * One frequency level from the slicer. A level shorter than GLITCH_US is a click of the discriminator (a strong
   * key near the antenna, a clipped sample): no FM car key's shortest symbol is that short, so it is folded into the
   * level it interrupts instead of splitting that symbol in two. Twin of Keys.kt fskSliced.
   */
  private fskSliced(l: boolean, us: number): void {
    // a long silence (the slicer's flush) goes on at once, after what is held, so every decoder finishes its frame
    if (us >= 20_000) { if (this.fskUs > 0) this.fsk(this.fskLvl, this.fskUs); this.fskUs = 0; this.fsk(l, us); return; }
    if (this.fskUs > 0 && (l === this.fskLvl || us < GLITCH_US)) { this.fskUs += us; return; }
    if (this.fskUs > 0) this.fsk(this.fskLvl, this.fskUs);
    this.fskLvl = l; this.fskUs = us;
  }

  /** One on-off level and how long it lasted. */
  ook(l: boolean, us: number): void { for (const p of this.protos) p.feed(l, us); for (const p of this.pirAm) p.feed(l, us); }
  /** One frequency level and how long it lasted. */
  fsk(l: boolean, us: number): void { for (const p of this.pirFm) p.feed(l, us); for (const p of this.pirFmInv) p.feed(!l, us); }

  /**
   * Known pulse widths (signed us, positive high, as a Flipper `.sub` holds them), straight to the decoders, as
   * the slicer would hand them over: quiet first, and a long silence after. For FSK the carrier is up throughout.
   */
  feedPulses(us: number[], fsk: boolean): void {
    let lvl = false, run = 50_000, total = 0;
    const put = fsk ? (l: boolean, d: number) => this.fsk(l, d) : (l: boolean, d: number) => this.ook(l, d);
    for (const x of us) {
      if (!x) continue;
      const l = x > 0, d = Math.abs(x);
      total += d;
      if (l === lvl) run += d;
      else { put(lvl, run); lvl = l; run = d; }
    }
    put(lvl, run); put(false, 50_000);
    if (fsk) { this.ook(false, 50_000); this.ook(true, total); this.ook(false, 50_000); }
  }

  /**
   * A new burst on a fresh channel: every car-key decoder starts clean. ProtoPirate's own "same frame as last
   * time" filter is for repeats within one transmission; across bursts, repeats are merged by the receiver.
   */
  reset(): void { this.fskUs = 0; for (const p of [...this.pirAm, ...this.pirFm, ...this.pirFmInv]) p.reset(); }

  private onPirate(h: PPHit): void {
    const fields: [string, string][] = [];
    if (h.btn) fields.push(['BUTTON', h.btn]);
    if (h.cnt !== null) fields.push(['COUNTER', h.cnt.toString()]);
    for (const f of h.fields) fields.push([f.name.toUpperCase(), f.value]);
    this.onReading({ family: 'key', model: h.name, id: h.serial !== null ? hex(h.serial) : '', fields, raw: h.key, bits: h.bits });
  }

  private onHit(p: FProto): void {
    const raw = hex(p.decodeData) + (p.decodeData2 !== 0n ? hex(p.decodeData2) : '');
    if (p.family === Fam.WEATHER) {
      const w = parseWeather(p.sensorType, p.decodeData);
      const fields: [string, string][] = [];
      // in °C only: the screen shows it in the units picked in Settings, on the card and in the detail alike
      if (w.temp !== null) fields.push(['TEMPERATURE', `${w.temp.toFixed(1)} °C`]);
      if (w.humidity !== null) fields.push(['HUMIDITY', `${w.humidity}%`]);
      if (w.channel !== null) fields.push(['CHANNEL', String(w.channel)]);
      if (w.batteryLow !== null) fields.push(['BATTERY', w.batteryLow ? 'low' : 'OK']);
      this.onReading({ family: 'weather', model: w.name, id: w.id.toString(), fields, raw, bits: p.dataCountBit });
    } else if (p.family === Fam.REMOTE) {
      const r = p.remoteInfo() ?? parseRemote(p.sensorType, p.decodeData, p.dataCountBit);
      const tri = r.name === 'Princeton' ? triState(p.decodeData, p.dataCountBit) : null;
      if (tri) {
        // A PT2262-style remote: 8 address symbols (its DIP switches) and 4 data symbols (the pins its buttons
        // drive). Split 20+4 bits instead, one remote's buttons read as different remotes with odd button numbers.
        const fields: [string, string][] = [['BUTTON', tri.slice(8)], ['DIP SWITCHES', tri.slice(0, 8)], ['CODE', `${hex(p.decodeData, 6)} (tri-state ${tri})`]];
        this.onReading({ family: 'remote', model: 'Princeton PT2262', id: tri.slice(0, 8), fields, raw, bits: p.dataCountBit });
        return;
      }
      const fields: [string, string][] = [];
      if (r.btn !== null) fields.push(['BUTTON', String(r.btn)]);
      if (r.cnt !== null) fields.push(['COUNTER', String(r.cnt)]);
      for (const e of r.extra) { const i = e.indexOf(' '); fields.push(i > 0 ? [e.slice(0, i).toUpperCase(), e.slice(i + 1)] : ['NOTE', e]); }
      this.onReading({ family: 'remote', model: r.name, id: r.serial !== 0n ? hex(r.serial) : '', fields, raw, bits: p.dataCountBit });
    } else {
      const c = parseCar(p.sensorType, p.decodeData, p.decodeData2, p.dataCountBit);
      const fields: [string, string][] = [];
      if (c.btn) fields.push(['BUTTON', c.btn]);
      if (c.cnt !== null) fields.push(['COUNTER', String(c.cnt)]);
      for (const e of c.extra) { const i = e.indexOf(' '); fields.push(i > 0 ? [e.slice(0, i).toUpperCase(), e.slice(i + 1)] : ['NOTE', e]); }
      this.onReading({ family: 'key', model: c.name, id: hex(c.serial), fields, raw, bits: p.dataCountBit });
    }
  }
}
