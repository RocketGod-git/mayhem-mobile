/**
 * The 2.4 GHz census processor: 20 Msps from the radio, every Wi-Fi frame centered on the tuned channel (802.11b DSSS
 * and 802.11a/g OFDM) and every 802.15.4 frame on the channels inside the span.
 *
 * Wi-Fi is bursty, so the front end is only an energy detector over 16-sample blocks (two multiplies a sample);
 * each burst is copied out of a ring and handed to the OFDM preamble detector, and to the DSSS receiver when it has
 * no OFDM preamble. 802.15.4 runs on its own bank of channels, inline or on a worker of its own (ZbBank).
 * When the decoders fall behind, bursts are counted and skipped rather than queued.
 */
import type { Emit, IqProcessor } from '../core.js';
import { dsssDecode, dsssPhase } from './dsss.js';
import { ofdmDetect, OfdmRx } from './ofdm.js';
import { ZbChannel, zbChannelsIn, type ZbFrame } from './zigbee.js';
import { WlanModel, wifiChannel, type WlanStats } from './model.js';

const RING = 1 << 19, MASK = RING - 1;
const BLK = 16;
/** 4 µs of blocks for the smoothed envelope */
const AVG = 5;
/** the longest burst kept (a 1 Mbps frame of 1600 bytes) */
const MAX_BURST = 270_000;

/** Every 802.15.4 channel inside the span, fed from one shared float buffer. */
export class ZbBank {
  private chans: ZbChannel[] = [];
  private xf = new Float32Array(0);
  private g = 0;
  cpuMs = 0;
  private samples = 0;
  constructor(private readonly onFrame: (f: ZbFrame) => void) {}
  setCenter(hz: number, maxOff = 7.5e6): void {
    this.chans = zbChannelsIn(hz, maxOff).map(c => new ZbChannel(c.ch, c.offHz, this.onFrame));
    this.g = 0; this.xf = new Float32Array(0);
  }
  get channels(): number[] { return this.chans.map(c => c.ch); }
  push(iq: Int8Array): void {
    const t0 = performance.now();
    const n = iq.length >> 1;
    if (this.xf.length !== 2 * (n + 8)) { const old = this.xf; this.xf = new Float32Array(2 * (n + 8)); if (old.length >= 16) this.xf.set(old.subarray(old.length - 16)); }
    else this.xf.copyWithin(0, 2 * n, 2 * n + 16);
    const xf = this.xf;
    for (let j = 0; j < 2 * n; j++) xf[16 + j] = iq[j];
    for (const c of this.chans) c.feed(xf, this.g, n);
    this.g += n;
    this.samples += n;
    this.cpuMs += performance.now() - t0;
  }
  /** ms of work per second of samples since the last call */
  load(rate: number): number { const v = this.samples ? this.cpuMs / (this.samples / rate) : 0; this.cpuMs = 0; this.samples = 0; return v; }
}

/** Where 802.15.4 runs: inline, or posted to a worker (which answers with frames). */
export interface ZbSink { setCenter(hz: number): void; push(iq: Int8Array): void; load(rate: number): number; close?(): void; dropped?: number; failed?: boolean }

export class WlanCensus implements IqProcessor {
  readonly model = new WlanModel();
  centerHz = 2437e6;
  private rate = 20e6;
  private readonly ringI = new Int8Array(2 * RING);
  /** samples received */
  private abs = 0;
  // the envelope
  private blkAcc = 0; private blkN = 0;
  private readonly env = new Float64Array(AVG); private envI = 0; private envSum = 0;
  private floor = 0;
  private burstStart = -1; private quiet = 0;
  private stats: WlanStats = { wifiFrames: 0, wifiBad: 0, zbFrames: 0, zbBad: 0, bursts: 0, skipped: 0, cpuMs: 0, zbCpuMs: 0, zbDropped: 0, zbWorker: 0, ht: 0, cck: 0 };
  private cpuAcc = 0; private cpuSamples = 0;
  private lastPost = 0;
  /** the ms of decoding a second of samples may take before bursts are skipped */
  budgetMs = 650;
  private spent = 0; private spentSince = 0;
  zb: ZbSink;
  zbOn = true;
  private zbFellBack = false;
  wifiOn = true;

  constructor(private readonly emit: Emit | null, zb?: ZbSink) {
    this.zb = zb ?? new ZbBank(f => this.onZb(f));
    this.zb.setCenter(this.centerHz);
  }

  /** A decoded 802.15.4 frame (from the bank, wherever it runs). */
  onZb(f: ZbFrame): void {
    if (!f.fcsOk) { this.stats.zbBad++; return; }
    this.stats.zbFrames++;
    this.model.zigbee(f.psdu, f.ch, f.snrDb);
  }

  reset(rate: number): void { this.rate = rate; this.tuned(); }
  /**
   * A retune: the ring, the floor and the 802.15.4 channels start over, and the first 40 ms are dropped: buffers
   * still in flight from the old frequency would put a frame on the wrong channel.
   */
  tuned(): void {
    this.holdOff = Math.round(0.04 * this.rate);
    this.abs = 0; this.blkAcc = 0; this.blkN = 0; this.env.fill(0); this.envSum = 0; this.envI = 0; this.floor = 0; this.burstStart = -1; this.quiet = 0;
    this.zb.setCenter(this.centerHz);
  }
  setCenter(hz: number): void { if (hz !== this.centerHz) { this.centerHz = hz; this.tuned(); } }
  clear(): void { this.model.clear(); for (const k of Object.keys(this.stats) as (keyof WlanStats)[]) this.stats[k] = 0; this.post(); }

  onIq(iq: Int8Array, rate: number): void {
    if (rate !== this.rate) this.reset(rate);
    if (this.holdOff > 0) { this.holdOff -= iq.length >> 1; return; }
    const n = iq.length >> 1;
    // its own worker failed to start: 802.15.4 runs here instead
    if (this.zb.failed) { this.zb.close?.(); this.zb = new ZbBank(f => this.onZb(f)); this.zb.setCenter(this.centerHz); this.zbFellBack = true; }
    if (this.zbOn) this.zb.push(iq);
    const t1 = performance.now();
    if (this.wifiOn) {
      // into the ring
      const at = (this.abs & MASK) << 1;
      if (at + iq.length <= this.ringI.length) this.ringI.set(iq, at);
      else { const k = this.ringI.length - at; this.ringI.set(iq.subarray(0, k), at); this.ringI.set(iq.subarray(k), 0); }
      this.ringEnd = this.abs + n;
      // the envelope, block by block
      let acc = this.blkAcc, bn = this.blkN;
      for (let i = 0; i < n; i++) {
        const a = iq[2 * i], b = iq[2 * i + 1];
        acc += a * a + b * b;
        if (++bn === BLK) { this.block(acc / BLK, this.abs + i + 1); acc = 0; bn = 0; }
      }
      this.blkAcc = acc; this.blkN = bn;
    }
    this.abs += n;
    const t2 = performance.now();
    this.cpuAcc += t2 - t1; this.cpuSamples += n;
    if (performance.now() - this.lastPost > 1000) this.post();
  }

  /** One block's mean power; `end` is the sample after it. */
  private block(p: number, end: number): void {
    this.envSum += p - this.env[this.envI]; this.env[this.envI] = p; this.envI = (this.envI + 1) % AVG;
    const e = this.envSum / AVG;
    // the floor: a low quantile of the envelope (down fast, up slowly)
    if (this.floor === 0) this.floor = e || 1;
    else if (e < this.floor) this.floor += 0.02 * (e - this.floor); else this.floor += 5e-6 * (e - this.floor);
    const fl = Math.max(this.floor, 0.05);
    if (this.burstStart < 0) {
      if (e > fl * 3.16) { this.burstStart = end - AVG * BLK; this.quiet = 0; }
      return;
    }
    if (e < fl * 2) this.quiet++; else this.quiet = 0;
    const len = end - this.burstStart;
    if (this.quiet >= 2 || len > MAX_BURST) {
      const s = this.burstStart, stop = end - this.quiet * BLK;
      this.burstStart = -1; this.quiet = 0;
      if (stop - s >= 16 * 20) this.burst(s, stop, fl);
    }
  }

  private decoding = false;
  /** samples still to drop after a retune */
  private holdOff = 0;
  /** the sample after the newest one in the ring */
  private ringEnd = 0;
  /** A burst from sample s to e (absolute). */
  private burst(s: number, e: number, floor: number): void {
    this.stats.bursts++;
    if (this.decoding) return;
    // the budget: decoding may take budgetMs in any second (a decaying sum over about the last second)
    const now = performance.now();
    this.spent *= Math.exp(-(now - this.spentSince) / 1000); this.spentSince = now;
    if (this.spent > this.budgetMs) { this.stats.skipped++; return; }
    const from = Math.max(s - 240, this.abs - RING + 1, 0), to = Math.min(e + 200, this.ringEnd);
    const n = to - from;
    if (n <= 0) return;
    this.decoding = true;
    const t0 = performance.now();
    try { this.decode(from, n, floor); } finally { this.decoding = false; }
    this.spent += performance.now() - t0;
  }
  /** n samples from absolute sample `from`, out of the ring as floats. */
  private copy(from: number, n: number): [Float32Array, Float32Array] {
    const re = new Float32Array(n), im = new Float32Array(n), R = this.ringI;
    for (let j = 0; j < n; j++) { const k = ((from + j) & MASK) << 1; re[j] = R[k]; im[j] = R[k + 1]; }
    return [re, im];
  }

  /**
   * One burst: its first 70 µs say what it is. An OFDM preamble there (each frame is its own burst: SIFS is longer
   * than the detector's hang time), else a Barker correlation peak; anything else is not read at all.
   */
  private decode(from: number, n: number, floor: number): void {
    const ch = wifiChannel(this.centerHz);
    const HEAD = 1400;
    let [re, im] = this.copy(from, Math.min(n, HEAD));
    let starts = ofdmDetect(re, im, 0, Math.min(n, 900), 3 * floor);
    let dsss = false;
    if (!starts.length && n >= 4200) dsss = dsssPhase(re, im) >= 0;
    // neither at the start: something else (802.15.4, Bluetooth) held the channel first; an OFDM frame may follow
    if (!starts.length && !dsss && n > 900) { [re, im] = this.copy(from, n); starts = ofdmDetect(re, im, 900, n, 3 * floor); }
    if (starts.length) {
      if (n > HEAD) [re, im] = this.copy(from, n);
      const rx = new OfdmRx(re, im);
      // frames back to back inside one burst: look again after each
      for (let guard = 0; starts.length && guard < 8; guard++) {
        let end = 0;
        for (const s of starts) {
          const r = rx.frame(s);
          if (!r) continue;
          end = Math.max(end, r.lsigOk ? r.end : s + 400);
          if (!r.lsigOk) continue;
          if (r.ht) { this.stats.ht++; continue; }
          if (!r.psdu) continue;
          if (r.fcsOk) { this.stats.wifiFrames++; this.model.wifi(r.psdu, ch, r.snrDb, `${r.rate} Mbps OFDM`); } else this.stats.wifiBad++;
        }
        if (n - end < 600) break;
        starts = ofdmDetect(re, im, end, Math.min(n, end + 900), 3 * floor);
      }
      return;
    }
    if (!dsss) return;
    if (re.length < n) [re, im] = this.copy(from, n);
    // DSSS: one frame at the start, then any that follows inside the burst (an ACK after SIFS)
    let at = 0;
    for (let tries = 0; tries < 3 && re.length - at >= 4200; tries++) {
      const r = dsssDecode(re.subarray(at), im.subarray(at));
      if (!r) return;
      if (r.hdrOk && (r.rate === 5.5 || r.rate === 11)) this.stats.cck++;
      if (r.psdu) {
        if (r.fcsOk) {
          this.stats.wifiFrames++;
          const snr = this.snrOf(re, im, at, at + r.end, floor);
          this.model.wifi(r.psdu, ch, snr, `${r.rate} Mbps DSSS`);
        } else this.stats.wifiBad++;
      }
      if (!r.hdrOk) return;
      at += Math.max(r.end - 240, 4000);
    }
  }
  private snrOf(re: Float32Array, im: Float32Array, a: number, b: number, floor: number): number {
    let p = 0;
    b = Math.min(b, re.length);
    for (let i = a; i < b; i += 4) p += re[i] * re[i] + im[i] * im[i];
    p /= Math.max(1, (b - a) / 4);
    return Math.round(10 * Math.log10(Math.max(1e-6, p / floor - 1)) * 10) / 10;
  }

  /** ms of processing per second of samples, Wi-Fi side */
  private load(): number { const v = this.cpuSamples ? this.cpuAcc / (this.cpuSamples / this.rate) : 0; this.cpuAcc = 0; this.cpuSamples = 0; return v; }

  post(): void {
    this.lastPost = performance.now();
    this.stats.cpuMs = Math.round(this.load());
    this.stats.zbCpuMs = Math.round(this.zb.load(this.rate));
    this.stats.zbDropped = this.zb.dropped ?? 0;
    this.stats.zbWorker = this.zbFellBack ? -1 : this.zb instanceof ZbBank ? 0 : 1;
    if (!this.emit) return;
    this.emit({ type: 'wlan', centerHz: this.centerHz, ch: wifiChannel(this.centerHz), ...this.model.snapshot({ ...this.stats }) });
  }
}
