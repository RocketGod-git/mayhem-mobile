/**
 * ADALM-Pluto, and the Z7010 boards built on it, over WebUSB.
 *
 * A HackRF or a dongle is driven register by register. A Pluto runs Linux, and its AD9363/AD9364 is reached the way
 * Analog Devices' own libiio reaches it: the IIO daemon's text protocol (VERSION, PRINT, READ, WRITE, OPEN, READBUF,
 * CLOSE, each line ending in CR LF, each reply a signed number line and then its bytes) carried over the USB
 * interface whose name is "IIO". That interface holds bulk endpoint pairs, IN then OUT, one pair per pipe: pipe 0
 * for the commands, pipe 1 for the receive stream. Three vendor requests to the interface reset, open and close the
 * pipes. Written from that protocol, not from libiio's code.
 *
 * What makes it pleasant to use, and different from the other two drivers:
 * - Retunes and gain changes go out on the command pipe while samples keep arriving on the stream pipe, so nothing
 *   is drained, and a retune costs the stream nothing.
 * - The chip's real envelope is read from the chip: the tuning range (an AD9363 stops at 325 MHz to 3.8 GHz, an
 *   AD9364 does 70 MHz to 6 GHz), the sample rates, and the gain range, which changes with the band (73 dB at
 *   100 MHz, 71 at 2.4 GHz, 62 at 5.5 GHz), so it is read again after every retune.
 * - Under about 2.08 Msps the AD936x needs a FIR filter loaded to sample at all. Instead of loading one, the driver
 *   samples at a whole multiple of the rate an app asks for and decimates with its own lowpass, so every app gets
 *   exactly its rate, 250 ksps included, and the chip is never left in an unusual state.
 * - Samples come off the chip as 12-bit I/Q in 16-bit words. Four bits down puts the converter's full scale exactly
 *   on the app's eight-bit full scale, so the automatic gain and the clip warnings mean what they mean on a HackRF.
 */

import { DeliveryMeter } from './delivery.js';
import { Backoff, type Radio, type RadioCaps, type RadioEvents, type RadioLimits, type TxJob, type TxRadio } from './radio.js';

export const PLUTO_FILTERS: USBDeviceFilter[] = [
  { vendorId: 0x0456, productId: 0xb673 },   // ADALM-Pluto, and the Z7010 boards that run its firmware
];
export function isPluto(d: USBDevice): boolean {
  return d.vendorId === 0x0456 && d.productId === 0xb673;
}

/** The vendor requests libiio's USB backend sends to the IIO interface (no data stage, wIndex = the interface). */
const PIPE_CMD = { RESET: 0, OPEN: 1, CLOSE: 2 } as const;

/**
 * What a Pluto will do before bring-up has asked the chip: the widest an AD936x reaches, so nothing is refused in the
 * moment before the chip answers. Bring-up replaces these with the chip's own figures (a stock AD9363 narrows to
 * 325 MHz to 3.8 GHz, and the app then says so).
 *
 * Transmit runs alongside receive: its own pipe and its own DMA, on the chip's one sample clock (full duplex).
 */
export const PLUTO_LIMITS: RadioLimits = {
  minHz: 70_000_000,
  maxHz: 6_000_000_000,
  rates: [[200_000, 61_440_000]],
  canTransmit: true,
  // USB 2.0 carries the 16-bit samples: past about this rate the link, not the chip, starts dropping buffers.
  cleanRate: 6_000_000,   // measured: 6 Msps lost nothing over minutes; 8 lost about 5%, 10 about 24% (16-bit over USB 2.0)
  fullDuplex: true,
};

/** The slowest an AD936x samples without its FIR filter: below it the driver samples faster and decimates. */
export const PLUTO_RATE_FLOOR = 2_083_334;

/** The one gain an AD936x has, its own automatic gain, and the correction. */
export const PLUTO_CAPS: RadioCaps = {
  stagedGain: false, tunerGain: false, amp: false, biasT: false, biasVolts: 0,
  tunerAgc: false, rtlAgc: false, ppm: true, directSampling: false, bbFilters: [],
  oneGain: true, hwAgc: true,
};

/** Samples a second taken from the board in burst mode (above the clean rate): under it, so the link and the page
 *  keep up with room to spare, whatever the span. */
const BURST_BUDGET = 4_000_000;
const enc = new TextEncoder();
const dec = new TextDecoder();
const sleep = (ms: number) => new Promise<void>(r => setTimeout(r, ms));
const ERRNO: Record<number, string> = {
  1: 'not permitted', 2: 'no such attribute', 5: 'I/O error', 16: 'busy', 19: 'no such device', 22: 'invalid value',
  32: 'broken pipe', 110: 'timed out',
};
/** The chip said no (a negative status): the pipe is still in step, so the caller may carry on. Anything else
 *  (a timeout, a USB failure) means the replies can no longer be matched to the requests, and the session ends. */
class IioRefused extends Error {}
const iioErr = (what: string, n: number) => new IioRefused(`${what}: ${ERRNO[-n] ?? 'error'} (${n})`);
/** Carry on past a refusal only. */
const refusedOk = (e: unknown): undefined => { if (e instanceof IioRefused) return undefined; throw e; };
/** "[lo step hi]", the form the chip states its ranges in. */
function range3(s: string): [number, number] | null {
  const m = /^\[\s*(-?[\d.]+)\s+[-\d.]+\s+(-?[\d.]+)\s*\]$/.exec(s.trim());
  return m ? [Number(m[1]), Number(m[2])] : null;
}

/**
 * One bulk pipe pair on the IIO interface. A pool of reads is kept in flight from the moment the pipe starts, so the
 * radio never waits on the page; what arrives is queued, and the one reader takes it a line, a count of bytes or a
 * run of samples at a time.
 */
class Pipe {
  private chunks: Uint8Array[] = [];
  private head = 0;
  private avail = 0;
  private waiter: (() => void) | null = null;
  private err: Error | null = null;
  private inflight = 0;
  /** Bytes the reads in flight asked for (they may come back short). */
  private inflightBytes = 0;
  /** Reading whatever comes, for the drain at bring-up; otherwise reads are asked for only as replies are due. */
  private draining = false;
  /** When bytes last arrived (performance.now()), so a drain can tell when a pipe has gone quiet. */
  lastAt = 0;
  /** Reads that stalled (their data is dropped with them): a cause for the stream to slip out of step. */
  stalls = 0;

  constructor(private dev: USBDevice, readonly id: number, private epIn: number, private epOut: number,
              private depth: number, private readSize: number) {}

  /** Read whatever comes until halt(): the drain at bring-up and after a slip. */
  start(): void { this.draining = true; this.err = null; if (!this.inflight) this.issue(65536); }
  halt(): void { this.draining = false; }
  /** Forget anything queued (a pipe that was reset starts with nothing). */
  clear(): void { this.chunks = []; this.head = 0; this.avail = 0; }

  /**
   * Reads are asked for only for what is due, as libiio does. A USB read ends when it is full or a short packet ends
   * it, and the daemon sends whole buffers (multiples of the 512-byte packet) with no short packet after them: a read
   * asked for more than is coming would sit waiting, holding the last bytes of the buffer, until the next reply.
   * [want] bytes are expected beyond what is queued and in flight, 0 for a reply line of unknown length.
   */
  private ask(want: number): void {
    if (want <= 0) { if (!this.inflight) this.issue(512); return; }
    let short = want - this.avail - this.inflightBytes;
    while (short > 0 && this.inflight < this.depth) {
      // whole packets only: a read shorter than a packet the board sends whole ends in an overflow
      const size = Math.min(this.readSize, Math.ceil(short / 512) * 512);
      this.issue(size); short -= size;
    }
  }

  private issue(size: number): void {
    this.inflight++; this.inflightBytes += size;
    this.dev.transferIn(this.epIn, size).then(r => {
      this.inflight--; this.inflightBytes -= size;
      if (r.status === 'ok' && r.data && r.data.byteLength) {
        this.chunks.push(new Uint8Array(r.data.buffer, r.data.byteOffset, r.data.byteLength));
        this.avail += r.data.byteLength;
        this.lastAt = performance.now();
      } else if (r.status === 'stall') { this.stalls++; void this.dev.clearHalt('in', this.epIn).catch(() => undefined); }
      else if (r.status !== 'ok') this.err ??= new Error(`IIO pipe ${this.id}: ${r.status}`);
      if (this.draining && !this.err && !this.inflight) this.issue(65536);
      this.wake();
    }, (e: Error) => {
      this.inflight--; this.inflightBytes -= size;
      this.err ??= e;
      this.wake();
    });
  }

  private wake(): void { const w = this.waiter; this.waiter = null; w?.(); }
  private async wait(ms: number): Promise<void> {
    if (this.err) throw this.err;
    await new Promise<void>((res, rej) => {
      const t = setTimeout(() => { this.waiter = null; rej(new Error(`IIO pipe ${this.id}: no reply in ${ms} ms`)); }, ms);
      this.waiter = () => { clearTimeout(t); res(); };
    });
    if (this.err) throw this.err;
  }
  private async need(n: number, ms: number): Promise<void> { while (this.avail < n) { this.ask(n); await this.wait(ms); } }
  private advance(n: number): void {
    this.avail -= n;
    while (n > 0) {
      const c = this.chunks[0], left = c.length - this.head;
      if (n < left) { this.head += n; return; }
      n -= left; this.chunks.shift(); this.head = 0;
    }
  }
  private byteAt(i: number): number {
    let off = this.head;
    for (const c of this.chunks) { if (i < c.length - off) return c[off + i]; i -= c.length - off; off = 0; }
    return -1;
  }
  /** The bytes up to the next newline, without it (and without a CR before it). */
  async line(ms = 5000): Promise<string> {
    for (;;) {
      let i = 0;
      for (; i < this.avail; i++) if (this.byteAt(i) === 10) break;
      if (i < this.avail) {
        const b = await this.exact(i + 1, ms);
        return dec.decode(b.subarray(0, b[i - 1] === 13 ? i - 1 : i));
      }
      if (this.avail > 4096) throw new Error(`IIO pipe ${this.id}: reply line too long`);
      this.ask(0);
      await this.wait(ms);
    }
  }
  /** A reply's leading number: a length, a status, or a negative error. */
  async int(ms = 5000): Promise<number> {
    const before = this.peekHex();
    const l = (await this.line(ms)).trim();
    if (!/^-?\d+$/.test(l)) throw new Error(`IIO pipe ${this.id}: unexpected reply (bytes ${before})`);
    return Number(l);
  }
  async exact(n: number, ms = 5000): Promise<Uint8Array> {
    await this.need(n, ms);
    const out = new Uint8Array(n);
    let o = 0;
    while (o < n) {
      const c = this.chunks[0], take = Math.min(n - o, c.length - this.head);
      out.set(c.subarray(this.head, this.head + take), o); o += take; this.advance(take);
    }
    return out;
  }
  /** Consume the channel mask if it is what comes next: [words] words of eight hex digits and a newline, which the
   *  daemon sends ahead of a buffer's samples. Recognized by its shape, not its value (the daemon states the mask it
   *  actually enabled, which need not be the one asked for). Returns it, or null when the samples start at once. */
  async takeMask(words: number, ms = 5000): Promise<string | null> {
    const len = words * 8 + 1;
    // a mask comes as its own short write; samples come in whole packets, so one packet's read answers either way
    while (this.avail < len) { this.ask(0); await this.wait(ms); }
    for (let i = 0; i < len - 1; i++) {
      const c = this.byteAt(i);
      if (!((c >= 48 && c <= 57) || (c >= 97 && c <= 102) || (c >= 65 && c <= 70))) return null;
    }
    if (this.byteAt(len - 1) !== 10) return null;
    return dec.decode(await this.exact(len, ms)).trim();
  }
  /**
   * A buffer reply's byte count. The daemon repeats the channel mask on its own now and then (after the board's
   * buffers overflowed, it seems), so a mask line here is stepped over: a mask is exactly eight hex digits a word,
   * and a byte count never is (the largest, 1048576, has seven digits).
   */
  async count(words: number, expected = 0, ms = 5000): Promise<{ n: number; masks: number; slipped: boolean }> {
    let masks = 0, slipped = false;
    const mw = words * 8, cs = expected ? String(expected) : '';
    for (;;) {
      const before = this.peekHex();
      const l = (await this.line(ms)).trim();
      if (!l) continue;   // a bare newline between replies carries nothing
      if (l.length === mw && /^[0-9a-fA-F]+$/.test(l)) { masks++; continue; }
      if (/^-?\d+$/.test(l)) return { n: Number(l), masks, slipped };
      // In wide bursts the daemon now and then puts the mask out of its usual place, and the chunk before runs a few
      // bytes long: what arrives here is those leftover samples with the real line glued on after them. Keep the line.
      if (cs) {
        if (l.endsWith(cs)) return { n: expected, masks, slipped: true };
        if (/^[0-9a-fA-F]+$/.test(l.slice(-mw))) { masks++; slipped = true; continue; }
        if (await this.seek(enc.encode(`${cs}\n`), 8 << 20, ms)) return { n: expected, masks, slipped: true };
      }
      throw new Error(`IIO pipe ${this.id}: unexpected reply (bytes ${before})`);
    }
  }
  /** Drop bytes up to and including the next [pat] (within [max] bytes); false when it does not come. */
  async seek(pat: Uint8Array, max: number, ms = 5000): Promise<boolean> {
    let dropped = 0;
    for (;;) {
      let i = 0;
      for (; i + pat.length <= this.avail; i++) {
        let k = 0;
        while (k < pat.length && this.byteAt(i + k) === pat[k]) k++;
        if (k === pat.length) { this.advance(i + pat.length); return true; }
      }
      const keep = Math.min(this.avail, pat.length - 1), drop = this.avail - keep;
      this.advance(drop); dropped += drop;
      if (dropped > max) return false;
      this.ask(0);
      await this.wait(ms);
    }
  }
  /** The next few bytes as hex, for an error that needs to show what actually arrived. */
  peekHex(n = 24): string {
    const out: string[] = [];
    for (let i = 0; i < Math.min(n, this.avail); i++) out.push(this.byteAt(i).toString(16).padStart(2, '0'));
    return out.join(' ');
  }
  /** Hand the next [n] bytes to [use] as they arrive, in place, with no copying. */
  async consume(n: number, use: (b: Uint8Array) => void, ms = 5000): Promise<void> {
    while (n > 0) {
      if (!this.avail) { this.ask(n); await this.wait(ms); continue; }
      const c = this.chunks[0], take = Math.min(n, c.length - this.head);
      use(c.subarray(this.head, this.head + take));
      this.advance(take); n -= take;
    }
  }
  async write(b: Uint8Array | string, ms = 5000): Promise<void> {
    let t = 0;
    const r = await Promise.race([
      this.dev.transferOut(this.epOut, typeof b === 'string' ? enc.encode(b) : b),
      new Promise<never>((_, rej) => { t = setTimeout(() => rej(new Error(`IIO pipe ${this.id}: write not taken in ${ms} ms`)), ms) as unknown as number; }),
    ]).finally(() => clearTimeout(t));
    if (r.status !== 'ok') throw new Error(`IIO pipe ${this.id}: write ${r.status}`);
  }
}

/**
 * Sixteen-bit, twelve-bit-scaled I/Q in, the app's signed eight-bit I/Q out, at the rate the app asked for: one in
 * [k] samples kept, through a windowed-sinc lowpass, when the chip runs [k] times faster than that.
 */
class IqOut {
  private k = 1;
  private n = 1;
  private taps = new Float32Array(1);
  private hi = new Float32Array(2);
  private hq = new Float32Array(2);
  private pos = 0;
  private phase = 0;
  private carry = new Uint8Array(4);
  private carryN = 0;
  private out = new Int8Array(0);
  private outN = 0;

  constructor(private emit: (b: Int8Array) => void) {}

  /** Keep one sample in [k], and hand the app blocks of about [blockBytes]. */
  configure(k: number, blockBytes: number): void {
    this.k = k; this.carryN = 0; this.outN = 0; this.pos = 0; this.phase = 0;
    this.out = new Int8Array(blockBytes & ~1);
    if (k > 1) {
      // Blackman-windowed sinc: the edge of the passband at 88% of the new Nyquist, gone by the old one's alias
      const n = 12 * k + 1, fc = 0.44 / k, mid = (n - 1) / 2;
      const t = new Float32Array(n);
      let sum = 0;
      for (let i = 0; i < n; i++) {
        const x = i - mid;
        const sinc = x === 0 ? 2 * fc : Math.sin(2 * Math.PI * fc * x) / (Math.PI * x);
        const w = 0.42 - 0.5 * Math.cos(2 * Math.PI * i / (n - 1)) + 0.08 * Math.cos(4 * Math.PI * i / (n - 1));
        t[i] = sinc * w; sum += t[i];
      }
      for (let i = 0; i < n; i++) t[i] /= sum * 16;   // unity gain, and the four bits down to eight-bit scale
      this.taps = t; this.n = n;
      this.hi = new Float32Array(2 * n); this.hq = new Float32Array(2 * n);
    }
  }

  /** Bytes from the chip, any length and any alignment. Returns the output samples it produced. */
  push(b: Uint8Array): number {
    let made = 0, j = 0;
    if (this.carryN) {
      while (this.carryN < 4 && j < b.length) this.carry[this.carryN++] = b[j++];
      if (this.carryN < 4) return 0;
      made += this.sample(this.carry, 0);
      this.carryN = 0;
    }
    const end = j + ((b.length - j) & ~3);
    if (this.k === 1) {
      // straight through: 16-bit little-endian, sign-extended 12-bit, four bits down is exactly the eight-bit range
      let o = this.outN;
      const out = this.out, cap = out.length;
      for (let i = j; i < end; i += 2) {
        out[o++] = ((b[i] | (b[i + 1] << 8)) << 16 >> 16) >> 4;
        if (o === cap) { this.outN = o; this.flush(); o = 0; }
      }
      this.outN = o;
      made += (end - j) >> 2;
    } else {
      for (let i = j; i < end; i += 4) made += this.sample(b, i);
    }
    for (let i = end; i < b.length; i++) this.carry[this.carryN++] = b[i];
    return made;
  }

  private sample(b: Uint8Array, i: number): number {
    const iv = (b[i] | (b[i + 1] << 8)) << 16 >> 16, qv = (b[i + 2] | (b[i + 3] << 8)) << 16 >> 16;
    if (this.k === 1) {
      this.out[this.outN++] = iv >> 4; this.out[this.outN++] = qv >> 4;
      if (this.outN === this.out.length) this.flush();
      return 1;
    }
    const n = this.n, p = this.pos;
    this.hi[p] = this.hi[p + n] = iv; this.hq[p] = this.hq[p + n] = qv;
    this.pos = p + 1 === n ? 0 : p + 1;
    if (++this.phase < this.k) return 0;
    this.phase = 0;
    const t = this.taps, hi = this.hi, hq = this.hq, base = p + 1;
    let ai = 0, aq = 0;
    for (let m = 0; m < n; m++) { const c = t[m]; ai += c * hi[base + m]; aq += c * hq[base + m]; }
    this.out[this.outN++] = ai > 127 ? 127 : ai < -128 ? -128 : Math.round(ai);
    this.out[this.outN++] = aq > 127 ? 127 : aq < -128 ? -128 : Math.round(aq);
    if (this.outN === this.out.length) this.flush();
    return 1;
  }

  /** Forget a part-sample carried over: after a slip the next byte starts a fresh sample. */
  resync(): void { this.carryN = 0; }
  /** Send what is waiting. Each block owns its buffer: the page transfers it to the DSP worker whole. */
  flush(): void {
    if (!this.outN) return;
    this.emit(this.out.slice(0, this.outN));
    this.outN = 0;
  }
}

/**
 * The transmit side of IqOut: a generator's signed eight-bit I/Q at its own rate in, the DAC's sixteen-bit words at
 * the chip's rate out. Transmit and receive share the chip's one sample clock, so the generator is resampled to
 * whatever receive runs at (Catmull-Rom between its samples) rather than the clock moved under receive. Eight bits
 * up puts the app's full scale on the DAC's twelve-bit full scale, left-aligned as the DAC takes it.
 */
class TxFeed {
  private src = new Int8Array(65536);
  private n = 0;
  private i = 0;
  /** The four generator samples around the output point, I and Q, oldest first. */
  private wi = new Float32Array(4);
  private wq = new Float32Array(4);
  private frac = 0;
  /** Generator samples per chip sample. */
  private step = 1;
  /** Zeros let through the window after the generator ended, so its last samples go out whole. */
  private tail = 0;
  done = false;

  constructor(private fill: (buf: Int8Array) => number, genRate: number, chipRate: number) {
    this.step = genRate / chipRate;
    for (let k = 0; k < 3; k++) this.shift();   // the window full before the first output
  }

  private shift(): void {
    let i = 0, q = 0;
    if (this.i >= this.n && this.tail === 0) {
      this.n = Math.max(0, this.fill(this.src)) >> 1; this.i = 0;
      if (!this.n) this.tail = 1;
    }
    if (this.i < this.n) { i = this.src[2 * this.i]; q = this.src[2 * this.i + 1]; this.i++; }
    else if (++this.tail > 4) this.done = true;
    const wi = this.wi, wq = this.wq;
    wi[0] = wi[1]; wi[1] = wi[2]; wi[2] = wi[3]; wi[3] = i;
    wq[0] = wq[1]; wq[1] = wq[2]; wq[2] = wq[3]; wq[3] = q;
  }

  /** The chip's clock moved under a transmission (receive changed rate): keep the generator's own rate. */
  setRates(genRate: number, chipRate: number): void { this.step = genRate / chipRate; }

  /** Fill [out] (I, Q words); returns the samples made, fewer than asked only when the generator has ended. */
  produce(out: Int16Array): number {
    const N = out.length >> 1, wi = this.wi, wq = this.wq;
    let k = 0;
    if (this.step === 1 && this.frac === 0) {
      // the generator already runs at the chip's rate: its samples go straight through (eight bits up)
      for (; k < N; k++) {
        this.shift();
        if (this.done) break;
        out[2 * k] = wi[1] * 256; out[2 * k + 1] = wq[1] * 256;
      }
      out.fill(0, 2 * k);
      return k;
    }
    for (; k < N; k++) {
      while (this.frac >= 1) { this.frac -= 1; this.shift(); }
      if (this.done) break;
      const t = this.frac;
      const ci = wi[1] + 0.5 * t * (wi[2] - wi[0] + t * (2 * wi[0] - 5 * wi[1] + 4 * wi[2] - wi[3] + t * (3 * (wi[1] - wi[2]) + wi[3] - wi[0])));
      const cq = wq[1] + 0.5 * t * (wq[2] - wq[0] + t * (2 * wq[0] - 5 * wq[1] + 4 * wq[2] - wq[3] + t * (3 * (wq[1] - wq[2]) + wq[3] - wq[0])));
      const vi = Math.round(ci * 256), vq = Math.round(cq * 256);
      out[2 * k] = vi > 32767 ? 32767 : vi < -32768 ? -32768 : vi;
      out[2 * k + 1] = vq > 32767 ? 32767 : vq < -32768 ? -32768 : vq;
      this.frac += this.step;
    }
    out.fill(0, 2 * k);
    return k;
  }
}

/** The receive settings at one instant, written to the chip from one reading (see HackRf's RxSettings). */
interface PlutoRx { freqHz: number; ppm: number; gainDb: number; hwAgc: boolean }

export class PlutoSdr implements Radio, TxRadio {
  readonly kind = 'pluto' as const;
  readonly limits: RadioLimits = { ...PLUTO_LIMITS, rates: PLUTO_LIMITS.rates.map(r => [...r] as [number, number]) };
  readonly caps = PLUTO_CAPS;
  readonly delivery = new DeliveryMeter();

  /** 'PlutoSDR · AD9364', once bring-up has read the context. */
  label = 'PlutoSDR';
  /** The board's own description (e.g. "Analog Devices PlutoSDR Rev.B (Z7010-AD9364)"). */
  hwModel = '';
  firmware = '';
  /** The transceiver: ad9363 or ad9364. */
  model = '';

  targetFreqHz = 100_000_000;
  targetRateHz = 2_000_000;
  /** The one gain, 0 dB up: the app's LNA and VGA figures added (its AGC climbs VGA to 62, then LNA). */
  targetGainDb = 40;
  /** The AD936x's own slow-attack AGC in place of the app's. */
  hwAgc = false;
  ppm = 0;
  running = false;

  private stopFlag = false;
  /** Every pipe the IIO interface has. Pipe 0 carries the commands; the stream takes the last one (see claim()). */
  private pipes: Pipe[] = [];
  private ctl: Pipe | null = null;
  private rxPipe: Pipe | null = null;
  private streamPipe = 1;
  private streamOpen = false;
  private iface = 0;
  private phyId = 'ad9361-phy';
  private rxId = 'cf-ad9361-lpc';
  private maskHex = '00000003';
  private maskWords = 1;
  private maskSeen = '';
  /** Mask lines the daemon repeated between chunks, stepped over (counted for the log). */
  private extraMasks = 0;
  /** Times the stream was put back in step in place, and when that was last logged. */
  private resyncs = 0;
  private resyncSaid = 0;
  /** The chip's own sample-rate floor without its FIR filter, and its ceiling. */
  private hwMin = PLUTO_RATE_FLOOR;
  /** Samples the board's kernel buffers and the pipe may hold while streaming: what a retune leaves behind it. */
  queuedSamples = 0;
  private hwMax = 61_440_000;
  private gainRange: [number, number] = [0, 73];
  private applied: PlutoRx | null = null;
  private appliedRate = 0;
  private hwRate = 0;
  private ctlBusy = false;
  /** One command at a time on pipe 0: a reply belongs to whoever asked last. */
  private ctlQueue: Promise<unknown> = Promise.resolve();
  private conv: IqOut;
  private dbgBuffers = 0;

  /** The transmit DMA device, its channel mask, and the pipe it streams on (pipe 1: commands 0, receive the last). */
  private txId = '';
  private txMaskHex = '00000003';
  private txMaskWords = 1;
  private txPipe: Pipe | null = null;
  private txPipeId = 1;
  /** A transmission is running (transmit() to its onDone). */
  txActive = false;
  private txCancel = false;
  /** The chip's own digital loopback (TX data straight into RX, the transmitter's LO left off): the transmit path
   *  tested end to end with nothing on the air. A bench switch only, never set by the app. */
  loopback = false;
  /** Blocks of samples handed to the page so far: a block made after a retune is one numbered past what tuneBoth()
   *  returned (the block the page is handed is numbered by this count when it arrives). */
  blocksOut = 0;

  constructor(private dev: USBDevice, private ev: RadioEvents) {
    this.conv = new IqOut(b => {
      if (this.dbgBuffers < 3) this.firstLook(b);
      this.blocksOut++;
      this.ev.onIq(b);
    });
  }

  static async remembered(): Promise<USBDevice | undefined> {
    return (await navigator.usb.getDevices()).find(isPluto);
  }
  static request(): Promise<USBDevice> {
    return navigator.usb.requestDevice({ filters: PLUTO_FILTERS });
  }

  /** The one gain, in the three terms the interface offers: the app's AGC steps VGA to 62 and then the LNA in eights,
   *  so their sum walks the chip's whole range (up to 73 dB) straight from the existing loop. The amp is not there. */
  setGain(lnaDb: number, vgaDb: number, _amp: boolean): void { this.targetGainDb = Math.max(0, lnaDb + vgaDb); }
  /** The gain the chip is running now, inside what it allows at this frequency. */
  get gainDb(): number { return this.clampGain(this.targetGainDb); }
  get gainRangeDb(): [number, number] { return this.gainRange; }

  async open(): Promise<void> {
    await this.dev.open();
    try { await this.claim(); } catch (e) { await this.dev.close().catch(() => undefined); throw e; }
  }

  private async claim(): Promise<void> {
    if (this.dev.configuration === null) await this.dev.selectConfiguration(1);
    const ifs = this.dev.configuration?.interfaces ?? [];
    // libiio finds the interface by its name string, "IIO". Chrome on Windows reports no interface names (and calls
    // this one class 2), so the shape decides: the only function with two or more bulk pairs, IN then OUT. The
    // network, storage and serial functions have one pair at most.
    const paired = (a: USBAlternateInterface) => {
      const eps = a.endpoints.filter(e => e.type === 'bulk');
      return eps.length >= 4 && eps.length % 2 === 0 && eps.every((e, i) => e.direction === (i % 2 ? 'out' : 'in'));
    };
    const named = ifs.find(i => i.alternates.some(a => a.interfaceName === 'IIO'));
    const it = named ?? ifs.find(i => paired(i.alternate));
    if (!it) throw new Error('no IIO interface on this Pluto (firmware older than v0.30 has none)');
    this.iface = it.interfaceNumber;
    await this.dev.claimInterface(this.iface);
    const eps = it.alternate.endpoints.filter(e => e.type === 'bulk');
    // pairs in descriptor order, IN before OUT. Pipe 0 carries the commands. The stream takes the LAST pipe, not
    // pipe 1: libiio's own tools (iio_readdev, SDR++, GNU Radio) stream on pipe 1, and one of them killed mid-stream
    // leaves a daemon thread behind there that the next open of pipe 1 waits on forever, taking the daemon's USB
    // side down with it. On the last pipe, a stopped tool is never in our way.
    const n = eps.length / 2;
    this.pipes = Array.from({ length: n }, (_, k) => {
      const a = eps[2 * k], b = eps[2 * k + 1];
      if (!a || !b || a.direction !== 'in' || b.direction !== 'out') throw new Error('the IIO interface endpoints are not in IN/OUT pairs');
      const stream = k === n - 1;
      return new Pipe(this.dev, k, a.endpointNumber, b.endpointNumber, stream ? 8 : 1, stream ? 131072 : 65536);
    });
    this.streamPipe = n - 1;
    this.ctl = this.pipes[0]; this.rxPipe = this.pipes[n - 1];
    // transmit takes pipe 1 when there is one between the two (every Pluto firmware with IIO over USB has three)
    this.txPipeId = 1; this.txPipe = n >= 3 ? this.pipes[1] : null;
    const ep = (p: number) => `0x${(0x80 | eps[2 * p].endpointNumber).toString(16)}/0x${eps[2 * p + 1].endpointNumber.toString(16)}`;
    this.ev.onLog(`Pluto: IIO interface ${this.iface}${named ? '' : ' (found by its endpoint pairs)'}, ${n} pipes, command ${ep(0)}, stream pipe ${n - 1} ${ep(n - 1)}`);
  }

  /** Bring the radio up and stream until stop(). Resolves when streaming ends. */
  async run(): Promise<void> {
    if (this.running) return;
    this.running = true; this.stopFlag = false; this.dbgBuffers = 0;
    this.applied = null; this.appliedRate = 0;
    try {
      this.ev.onLog('=== Pluto bring-up (WebUSB, IIO daemon protocol) ===');
      this.ev.onStatus('Pluto · initializing…');
      // A page reloaded mid-stream leaves the daemon finishing its last buffer, which can land on the new session's
      // first reply. One more bring-up (it drains again first) clears it; a second failure is real.
      try { await this.bringUp(); } catch (e) {
        if (this.stopFlag || !/unexpected reply|no reply|write not taken/.test((e as Error).message)) throw e;
        this.ev.onLog(`Pluto: bring-up out of step (${(e as Error).message}), the last session's stream was still ending; again`);
        this.streamOpen = false;
        await sleep(500);
        await this.bringUp();
      }
      const slips: number[] = [];
      while (!this.stopFlag) {
        await this.setRate(this.targetRateHz);
        await this.applyRx(true);
        let why: 'stop' | 'rate';
        try { why = await this.stream(); } catch (e) {
          // The stream slipped out of step with the daemon (seen after minutes of wide bursts). Rather than end the
          // session, reset the pipes, forget what was in flight and carry on; only a run of slips ends it.
          if (this.stopFlag || !/unexpected reply/.test((e as Error).message)) throw e;
          const now = performance.now();
          slips.push(now);
          while (slips.length && now - slips[0] > 60_000) slips.shift();
          if (slips.length > 3) throw e;
          this.ev.onLog(`Pluto: the stream slipped out of step (${(e as Error).message}); resetting the pipes and carrying on`);
          await this.recoverPipes();
          continue;
        }
        if (why === 'stop') break;
      }
    } catch (e) {
      this.ev.onLog(`Pluto error: ${(e as Error).message}`);
      this.ev.onStatus(`Pluto stopped: ${(e as Error).message}`);
    } finally {
      // a transmission ends first, so its LO is off and its buffer closed before the pipes are reset under it
      if (this.txActive) { this.txCancel = true; for (let i = 0; i < 40 && this.txActive; i++) await sleep(50); }
      for (const p of this.pipes) p.halt();
      // close the stream pipe as libiio does, then a clean slate for the next session whatever state the rest is in
      if (this.streamOpen) { try { await this.pipeCmd(PIPE_CMD.CLOSE, this.streamPipe); } catch { /* gone */ } this.streamOpen = false; }
      try { await this.pipeCmd(PIPE_CMD.RESET, 0); } catch { /* device may be gone */ }
      try { await this.dev.releaseInterface(this.iface); } catch { /* ignore */ }
      try { await this.dev.close(); } catch { /* ignore */ }
      this.running = false;
      this.ev.onLog('Pluto: RX loop stopped');
    }
  }

  stop(): void { this.stopFlag = true; }
  /** On page unload: close the device, which aborts the reads in flight and releases the interface, so a refresh
   *  re-claims the radio without a replug. The next bring-up resets the pipes first, so nothing is left hanging. */
  releaseNow(): void { this.stopFlag = true; this.dev.close().catch(() => undefined); }

  // ---- bring-up ---------------------------------------------------------------------------------------------------

  private async bringUp(): Promise<void> {
    const ctl = this.ctl!;
    // A client that went away mid-stream (a closed tab, a killed tool) can leave a daemon thread still sending its
    // last buffer. Read every pipe until all go quiet, so any such thread can finish before anything waits on it;
    // opening a pipe whose old thread never finishes stops the daemon's USB side until the board restarts.
    for (const p of this.pipes) { p.clear(); p.start(); }
    const t0 = performance.now();
    while (performance.now() - t0 < 3000 && this.pipes.some(p => performance.now() - p.lastAt < 300)) await sleep(50);
    await sleep(150);
    // drained: back to reads only as replies are due (a full-size read left pending would hold a buffer's last bytes)
    for (const p of this.pipes) { p.halt(); p.clear(); }
    // then every pipe closed, and the command pipe open
    await this.pipeCmd(PIPE_CMD.RESET, 0);
    await this.pipeCmd(PIPE_CMD.OPEN, 0);
    ctl.clear();
    const ver = await this.cmd(async p => { await p.write('VERSION\r\n', 2500); return p.line(2500); }).catch((e: Error) => {
      throw new Error(`the Pluto's USB service is not answering (${e.message}). A program stopped while it was streaming can leave it like this; unplug the Pluto, plug it back in and connect again`);
    });
    const xml = await this.cmd(async p => {
      await p.write('PRINT\r\n');
      const n = await p.int();
      if (n < 0) throw iioErr('PRINT', n);
      return dec.decode((await p.exact(n + 1, 10_000)).subarray(0, n));
    });
    this.readContext(xml);
    this.ev.onLog(`Pluto: iiod ${ver.trim()} · ${this.hwModel || 'model unknown'} · fw ${this.firmware || '?'}`);

    // the envelope, from the chip
    const fr = range3((await this.attr('OUTPUT', 'altvoltage0', 'frequency_available').catch(refusedOk)) ?? '');
    if (fr) { this.limits.minHz = fr[0]; this.limits.maxHz = fr[1]; }
    const sr = range3((await this.attr('INPUT', 'voltage0', 'sampling_frequency_available').catch(refusedOk)) ?? '');
    if (sr) { this.hwMin = Math.ceil(sr[0]); this.hwMax = sr[1]; this.limits.rates = [[200_000, sr[1]]]; }
    await this.readGainRange();
    this.label = `PlutoSDR · ${(this.model || 'AD936x').toUpperCase()}`;
    this.ev.onLog(`Pluto: tunes ${(this.limits.minHz / 1e6).toFixed(0)} MHz to ${(this.limits.maxHz / 1e9).toFixed(2)} GHz, samples ${(this.hwMin / 1e6).toFixed(3)}–${(this.hwMax / 1e6).toFixed(2)} Msps (lower rates decimated here), gain ${this.gainRange[0]}–${this.gainRange[1]} dB`);

    // the receive LO on, and more kernel buffers for slack against a busy page
    await this.write('OUTPUT', 'altvoltage0', 'powerdown', '0').catch(refusedOk);
    await this.cmd(async p => {
      await p.write(`SET ${this.rxId} BUFFERS_COUNT 8\r\n`);
      const n = await p.int();
      if (n < 0) throw iioErr('BUFFERS_COUNT', n);
    }).catch(refusedOk);
    await this.pipeCmd(PIPE_CMD.OPEN, this.streamPipe);
    this.streamOpen = true;
    this.rxPipe!.clear();
    await this.rxPipe!.write('TIMEOUT 4000\r\n');
    const t = (await this.rxPipe!.count(this.maskWords)).n;   // count(): steps over a bare line a stopped stream left
    if (t < 0) this.ev.onLog(`Pluto: stream timeout not set (${t})`);
  }

  /** After a slip: every pipe reset, what the old daemon threads were sending let through and dropped, then the
   *  command and stream pipes open again from nothing. The chip keeps its settings; applyRx writes them anyway. */
  private async recoverPipes(): Promise<void> {
    for (let i = 0; i < 120 && this.ctlBusy; i++) await sleep(50);
    this.streamOpen = false;
    await this.pipeCmd(PIPE_CMD.RESET, 0);
    for (const p of this.pipes) p.start();
    const t0 = performance.now();
    while (performance.now() - t0 < 2000 && this.pipes.some(p => performance.now() - p.lastAt < 200)) await sleep(40);
    await sleep(100);
    for (const p of this.pipes) { p.halt(); p.clear(); }
    await this.pipeCmd(PIPE_CMD.OPEN, 0);
    await this.pipeCmd(PIPE_CMD.OPEN, this.streamPipe);
    this.streamOpen = true;
    await this.rxPipe!.write('TIMEOUT 4000\r\n');
    await this.rxPipe!.count(this.maskWords).catch(() => undefined);
    this.applied = null;
  }

  /** The device ids, the receive channels' mask, the model and firmware, from the context the daemon PRINTs. */
  private readContext(xml: string): void {
    const doc = new DOMParser().parseFromString(xml, 'text/xml');
    const ctxAttr = (name: string) => doc.querySelector(`context-attribute[name="${name}"]`)?.getAttribute('value') ?? '';
    this.hwModel = ctxAttr('hw_model');
    this.firmware = ctxAttr('fw_version');
    this.model = ctxAttr('ad9361-phy,model') || (/AD936\d/i.exec(this.hwModel)?.[0] ?? '');
    const devs = [...doc.querySelectorAll('device')];
    const byName = (n: string) => devs.find(d => d.getAttribute('name') === n);
    const phy = byName('ad9361-phy'), rx = byName('cf-ad9361-lpc');
    if (!phy || !rx) throw new Error('this IIO context has no AD936x (ad9361-phy / cf-ad9361-lpc)');
    this.phyId = phy.getAttribute('id') ?? 'ad9361-phy';
    this.rxId = rx.getAttribute('id') ?? 'cf-ad9361-lpc';
    // the mask the daemon expects covers every channel of the device; I and Q are the scan elements voltage0 and 1
    const chans = [...rx.querySelectorAll('channel')];
    const words = Math.max(1, Math.ceil(chans.length / 32));
    const mask = new Uint32Array(words);
    for (const id of ['voltage0', 'voltage1']) {
      const c = chans.find(x => x.getAttribute('id') === id && x.getAttribute('type') === 'input');
      const idx = Number(c?.querySelector('scan-element')?.getAttribute('index') ?? (id === 'voltage0' ? 0 : 1));
      mask[idx >> 5] |= 1 << (idx & 31);
    }
    let hex = '';
    for (let w = words - 1; w >= 0; w--) hex += (mask[w] >>> 0).toString(16).padStart(8, '0');
    this.maskHex = hex; this.maskWords = words;
    // the transmit DMA: I and Q are its output scan elements voltage0 and 1
    const tx = byName('cf-ad9361-dds-core-lpc');
    this.txId = tx?.getAttribute('id') ?? '';
    if (tx) {
      const tch = [...tx.querySelectorAll('channel')];
      const tw = Math.max(1, Math.ceil(tch.length / 32));
      const tm = new Uint32Array(tw);
      for (const id of ['voltage0', 'voltage1']) {
        const c = tch.find(x => x.getAttribute('id') === id && x.getAttribute('type') === 'output' && x.querySelector('scan-element'));
        const idx = Number(c?.querySelector('scan-element')?.getAttribute('index') ?? (id === 'voltage0' ? 0 : 1));
        tm[idx >> 5] |= 1 << (idx & 31);
      }
      let th = '';
      for (let w = tw - 1; w >= 0; w--) th += (tm[w] >>> 0).toString(16).padStart(8, '0');
      this.txMaskHex = th; this.txMaskWords = tw;
    }
  }

  // ---- the stream -------------------------------------------------------------------------------------------------

  /**
   * Samples per kernel buffer at the chip's rate: about 25 ms, inside libiio's 1 MiB bulk ceiling, and always a whole
   * number of host reads (32768 samples = one 128 KiB read). A buffer is a multiple of the 512-byte USB packet and the
   * daemon sends no short packet after it, so a host read left part-filled at its end would wait for bytes that only
   * come with the next request; ending exactly on a read keeps every read complete.
   */
  private bufSamples(): number { return Math.min(262_144, Math.max(32_768, Math.round(this.hwRate * 0.025 / 32_768) * 32_768)); }

  /**
   * Stream until stop() or a new rate. One READBUF is asked for at a time, as libiio does: with two waiting, the
   * daemon now and then repeats the channel mask inside a reply, which puts every later byte nine out of place. The
   * board's kernel buffers keep filling meanwhile, so asking again costs only a round trip. Each reply is a byte
   * count line, the channel mask, then the samples, possibly in several such chunks.
   */
  private async stream(): Promise<'stop' | 'rate'> {
    const p = this.rxPipe!;
    const S = this.bufSamples(), bytes = S * 4, k = this.hwRate / this.appliedRate;
    await p.write(`OPEN ${this.rxId} ${S} ${this.maskHex}\r\n`);
    const st = (await p.count(this.maskWords)).n;
    if (st < 0) throw iioErr('OPEN', st);
    const out = this.appliedRate;
    this.conv.configure(k, Math.max(4096, Math.min(65536, Math.round(out * 2 * 0.02))));
    this.queuedSamples = Math.round(8 * S / k + 8 * 131072 / 4 / k);
    const restart = () => this.delivery.restart(out, performance.now(), this.queuedSamples, S / k);
    restart();
    const reqs: { remain: number; mask: boolean }[] = [];
    let ending: 'stop' | 'rate' | null = null;
    // Past the clean rate the link cannot carry every sample, nor the page process them. Then the stream runs as bursts:
    // each buffer is still a contiguous slice at the full rate (a clean picture of the whole span), but only as many are
    // asked for as BURST_BUDGET allows; the board overwrites the rest. Nothing between slices is reported lost, since
    // nothing was meant to be kept: the waterfall simply runs on slice after slice.
    // A transmission running alongside takes its share of the link first; receive gets what is left, as bursts if
    // that cannot carry it whole (a waterfall that keeps moving beats a transmission with holes in it).
    const clean = this.limits.cleanRate ?? Infinity;
    const budget = () => this.txActive ? Math.max(1_000_000, clean - this.hwRate) : clean;
    const burst = out > clean;
    let bursting = burst;
    let tokens = S, lastT = performance.now();
    const ask = async () => {
      while (!ending && reqs.length < 1) {
        if (out > budget()) {
          for (;;) {
            const now = performance.now();
            tokens = Math.min(S, tokens + (now - lastT) / 1000 * Math.min(BURST_BUDGET, budget())); lastT = now;
            if (tokens >= S || this.stopFlag || this.targetRateHz !== this.appliedRate) break;
            await sleep(4);
          }
          tokens -= S;
        }
        await p.write(`READBUF ${this.rxId} ${bytes}\r\n`);
        reqs.push({ remain: bytes, mask: true });
      }
    };
    await ask();
    let lastStatus = 0;
    this.ev.onLog(`Pluto: streaming ${(this.targetFreqHz / 1e6).toFixed(3)} MHz at ${(out / 1e6).toFixed(3)} Msps${k > 1 ? ` (chip at ${(this.hwRate / 1e6).toFixed(3)}, decimated ${k}:1)` : ''}, ${S} samples a buffer${burst ? `, as bursts of ${(S / out * 1000).toFixed(1)} ms, ${Math.round(BURST_BUDGET / S)} a second` : ''}`);
    const trace: string[] = [];
    const tr = (t: string) => { trace.push(t); if (trace.length > 14) trace.shift(); };
    try {
    while (reqs.length) {
      const { n, masks, slipped } = await p.count(this.maskWords, bytes);
      const r = reqs[0];
      if (masks) this.extraMasks += masks;
      if (slipped) {
        this.conv.resync();
        this.resyncs++;
        const now = performance.now();
        if (now - this.resyncSaid > 10_000) { this.resyncSaid = now; this.ev.onLog(`Pluto: stream back in step (${this.resyncs} times so far): the daemon misplaced a mask, a few samples dropped`); }
      }
      tr(`len ${n}${masks ? ` after ${masks} mask` : ''} (req ${r.remain}${r.mask ? ' new' : ''})`);
      if (n < 0) throw iioErr('READBUF', n);
      if (n === 0) { reqs.shift(); await ask(); continue; }   // the daemon cut this one short
      if (r.mask) {
        r.mask = false;
        const m = await p.takeMask(this.maskWords);
        tr(`mask ${m ?? 'none'}`);
        if (m && m !== this.maskSeen) { this.maskSeen = m; if (m !== this.maskHex) this.ev.onLog(`Pluto: the daemon reports channel mask ${m} (asked for ${this.maskHex})`); }
      }
      let made = 0;
      await p.consume(n, b => { made += this.conv.push(b); });
      this.conv.flush();
      const nowBurst = out > budget();
      if (!nowBurst) {
        if (bursting) restart();   // back to every sample: the meter starts over rather than count the bursts as lost
        const gap = this.delivery.push(made, performance.now());
        if (gap) this.ev.onGap?.(gap);
      }
      bursting = nowBurst;
      r.remain -= n;
      if (r.remain <= 0) reqs.shift();
      this.kickControl();
      if (!ending) {
        if (this.stopFlag) ending = 'stop';
        else if (this.targetRateHz !== this.appliedRate) ending = 'rate';
      }
      await ask();
      const now = performance.now();
      if (now - lastStatus > 1000) { lastStatus = now; this.ev.onStatus(`${this.label} · ${((this.applied?.freqHz ?? this.targetFreqHz) / 1e6).toFixed(3)} MHz`); }
    }
    } catch (e) { this.ev.onLog(`Pluto: stream trace (${p.stalls} stalled reads): ${trace.join(' | ')}`); throw e; }
    this.queuedSamples = 0;
    await p.write(`CLOSE ${this.rxId}\r\n`);
    const c = await p.count(this.maskWords).then(x => x.n, () => -5);
    if (c < 0) this.ev.onLog(`Pluto: CLOSE ${c}`);
    return ending ?? 'stop';
  }

  /** A first look at the samples, as the other drivers do: all zero or under one count says something is wrong. */
  private firstLook(b: Int8Array): void {
    this.dbgBuffers++;
    let nz = 0, mn = 127, mx = -128;
    for (let i = 0; i < b.length; i++) { const v = b[i]; if (v) nz++; if (v < mn) mn = v; if (v > mx) mx = v; }
    this.ev.onLog(`Pluto raw: n=${b.length} nonZero=${nz}/${b.length} min=${mn} max=${mx}`);
    if (!nz) { this.ev.onLog('Pluto: all-zero samples. Check the antenna on the RX port.'); this.ev.onStatus('Pluto: no signal, check the antenna on RX'); }
  }

  // ---- control (pipe 0, alongside the stream) ---------------------------------------------------------------------

  private snapshot(): PlutoRx { return { freqHz: this.targetFreqHz, ppm: this.ppm, gainDb: this.targetGainDb, hwAgc: this.hwAgc }; }
  private pending(): boolean {
    const a = this.applied, w = this.snapshot();
    return !a || a.freqHz !== w.freqHz || a.ppm !== w.ppm || a.gainDb !== w.gainDb || a.hwAgc !== w.hwAgc;
  }
  /** The slowest the chip samples at without decimating: [PLUTO_RATE_FLOOR] until bring-up reads its own. */
  get rateFloor(): number { return this.hwMin; }
  /** Every setting asked for has been written, the gain included. */
  settled(): boolean { return !this.pending() && !this.ctlBusy && this.targetRateHz === this.appliedRate; }
  /** Apply a waiting change without holding up the stream: the command pipe is separate. */
  private kickControl(): void {
    const key = JSON.stringify(this.snapshot());
    if (this.ctlBusy || !this.pending() || !this.ctlRetry.due(key, performance.now())) return;
    this.ctlBusy = true;
    void this.applyRx(false).then(() => this.ctlRetry.took(), e => {
      if (this.ctlRetry.refused(key, performance.now())) this.ev.onLog(`Pluto: control failed, trying again after 1, 2, 4, 8 and 16 s: ${(e as Error).message}`);
    }).finally(() => { this.ctlBusy = false; });
  }
  private ctlRetry = new Backoff();
  /** Everything waiting, written from one reading of the controls; [all] writes it all regardless. */
  private async applyRx(all: boolean): Promise<void> {
    const want = this.snapshot(), had = all ? null : this.applied;
    // nothing is known until every write has gone: one that fails part way leaves the next pass writing them all
    this.applied = null;
    let retuned = false;
    if (!had || had.freqHz !== want.freqHz || had.ppm !== want.ppm) {
      const hz = Math.round(want.freqHz / (1 + want.ppm / 1e6));
      await this.write('OUTPUT', 'altvoltage0', 'frequency', String(Math.max(this.limits.minHz, Math.min(this.limits.maxHz, hz))));
      await this.readGainRange();   // the gain table, and so its range, depends on the band
      retuned = true;
      this.ev.onStatus(`${this.label} · ${(want.freqHz / 1e6).toFixed(3)} MHz`);
    }
    if (retuned || !had || had.gainDb !== want.gainDb || had.hwAgc !== want.hwAgc) {
      if (!had || had.hwAgc !== want.hwAgc) await this.write('INPUT', 'voltage0', 'gain_control_mode', want.hwAgc ? 'slow_attack' : 'manual');
      if (!want.hwAgc) await this.write('INPUT', 'voltage0', 'hardwaregain', String(this.clampGain(want.gainDb)));
    }
    this.applied = want;
    if (retuned && this.appliedRate) this.delivery.restart(this.appliedRate, performance.now());
  }
  private clampGain(db: number): number { return Math.max(Math.max(0, this.gainRange[0]), Math.min(this.gainRange[1], Math.round(db))); }
  private async readGainRange(): Promise<void> {
    const g = range3((await this.attr('INPUT', 'voltage0', 'hardwaregain_available').catch(refusedOk)) ?? '');
    if (g) this.gainRange = [g[0], g[1]];
  }

  /**
   * The chip runs at the app's rate, or at the smallest whole multiple of it the chip can sample at, and the
   * analog filter is set to the app's span so what the decimation throws away is mostly gone already.
   */
  private async setRate(want: number): Promise<void> {
    const rate = Math.max(this.limits.rates[0][0], Math.min(this.hwMax, Math.round(want)));
    const k = rate >= this.hwMin ? 1 : Math.ceil(this.hwMin / rate);
    const hw = rate * k;
    await this.write('INPUT', 'voltage0', 'sampling_frequency', String(hw));
    const bw = range3((await this.attr('INPUT', 'voltage0', 'rf_bandwidth_available').catch(refusedOk)) ?? '');
    const bwHz = Math.max(bw?.[0] ?? 200_000, Math.min(bw?.[1] ?? 56_000_000, rate));
    await this.write('INPUT', 'voltage0', 'rf_bandwidth', String(bwHz)).catch(refusedOk);
    this.hwRate = hw; this.appliedRate = want === rate ? want : rate;
    if (this.appliedRate !== this.targetRateHz) this.targetRateHz = this.appliedRate;
  }

  // ---- transmit (pipe 1, alongside receive) -----------------------------------------------------------------------

  /**
   * Start a transmission; receive carries on while it runs. False when the radio is down, already sending, or has no
   * transmit pipe. [job] is in HackRF terms, so every generator the app has works here unchanged.
   */
  transmit(job: TxJob): boolean {
    if (!this.running || this.txActive || !this.txPipe || !this.txId) return false;
    this.txActive = true; this.txCancel = false;
    void this.doTransmit(job);
    return true;
  }
  abortTx(): void { this.txCancel = true; }
  /** The rate the stream runs at now (the app's rate, once a change has landed). */
  get rateHz(): number { return this.appliedRate; }
  /** The transmitter's LO moved mid-transmission, on the command pipe while the samples keep flowing. The move lands
   *  as the samples being made now go out, a few buffers (under 0.1 s) after they were made. */
  retuneTx(hz: number): void {
    if (!this.txActive) return;
    const lo = Math.round(Math.max(this.limits.minHz, Math.min(this.limits.maxHz, hz / (1 + this.ppm / 1e6))));
    void this.write('OUTPUT', 'altvoltage1', 'frequency', String(lo)).catch(e => this.ev.onLog(`Pluto TX: retune failed, ${(e as Error).message}`));
  }

  /**
   * One step of a sweep: the transmitter and the receiver both to [hz], awaited. Returns the block count when both
   * have landed; blocks numbered more than one past it were sampled wholly after the move (the one in between may
   * straddle it). The LOs settle in well under a block (about 20 ms) once written.
   */
  async tuneBoth(hz: number): Promise<number> {
    const lo = Math.round(Math.max(this.limits.minHz, Math.min(this.limits.maxHz, hz / (1 + this.ppm / 1e6))));
    this.targetFreqHz = hz;
    for (let i = 0; i < 200 && this.ctlBusy; i++) await sleep(5);
    this.ctlBusy = true;
    try {
      if (this.txActive) await this.write('OUTPUT', 'altvoltage1', 'frequency', String(lo));
      await this.write('OUTPUT', 'altvoltage0', 'frequency', String(lo));
      // An LO write cannot confirm a gain change that failed earlier.
      if (this.applied) this.applied.freqHz = hz;
    } finally { this.ctlBusy = false; }
    return this.blocksOut;
  }

  /** HackRF gain terms onto the AD936x's transmit attenuation: the most a HackRF gives (47 dB VGA + the 14 dB amp)
   *  is 0 dB, the chip's full power, and every dB less is a dB more attenuation. */
  private txAttenDb(job: TxJob): number { return Math.max(-89.75, Math.min(0, job.txVgaDb + (job.amp ? 14 : 0) - 61)); }

  private async doTransmit(job: TxJob): Promise<void> {
    const p = this.txPipe!;
    let err: string | null = null, pipeOpen = false, bufOpen = false, loUp = false, loop = false;
    try {
      // one clock for both: a generator faster than receive runs now raises it (receive then shows the wider span)
      if (job.rateHz > this.hwRate + 1) {
        this.targetRateHz = Math.min(this.hwMax, Math.round(job.rateHz));
        for (let i = 0; i < 100 && this.running && this.hwRate + 1 < job.rateHz; i++) await sleep(30);
      }
      let chip = this.hwRate;
      if (!chip) throw new Error('receive has not started yet');
      const att = this.txAttenDb(job);
      const lo = Math.round(job.freqHz / (1 + this.ppm / 1e6));
      if (lo < this.limits.minHz || lo > this.limits.maxHz) throw new Error(`${(job.freqHz / 1e6).toFixed(3)} MHz is outside what this Pluto tunes`);
      this.ev.onLog(`Pluto TX: ${job.label} at ${(job.freqHz / 1e6).toFixed(4)} MHz, ${(job.rateHz / 1e6).toFixed(3)} Msps on the chip's ${(chip / 1e6).toFixed(3)}, attenuation ${att.toFixed(2)} dB${this.loopback ? ', digital loopback with the transmitter LO off' : ''}`);
      this.ev.onStatus(`TX · ${job.label}`);
      // silent until samples flow: full attenuation first, then the LO, the filter, the buffer, and the gain last
      await this.write('OUTPUT', 'voltage0', 'hardwaregain', '-89.75');
      await this.write('OUTPUT', 'altvoltage1', 'frequency', String(lo));
      const bw = range3((await this.attr('OUTPUT', 'voltage0', 'rf_bandwidth_available').catch(refusedOk)) ?? '');
      await this.write('OUTPUT', 'voltage0', 'rf_bandwidth', String(Math.max(bw?.[0] ?? 200_000, Math.min(bw?.[1] ?? 40_000_000, Math.round(job.rateHz))))).catch(refusedOk);
      if (this.loopback) { await this.writeDebug('loopback', '1'); loop = true; }
      else { await this.write('OUTPUT', 'altvoltage1', 'powerdown', '0'); loUp = true; }
      await this.pipeCmd(PIPE_CMD.OPEN, this.txPipeId); pipeOpen = true;
      p.clear();
      await p.write('TIMEOUT 4000\r\n');
      await p.count(this.txMaskWords);
      // about 20 ms a buffer: short enough that a stop is heard at once, long enough to keep the DAC fed
      const S = Math.max(16_384, Math.min(262_144, Math.round(chip * 0.02 / 8192) * 8192)), bytes = S * 4;
      await p.write(`OPEN ${this.txId} ${S} ${this.txMaskHex}\r\n`);
      const st = (await p.count(this.txMaskWords)).n;
      if (st < 0) throw iioErr('OPEN (transmit)', st);
      bufOpen = true;
      const feed = new TxFeed(job.fill, job.rateHz, chip);
      const words = new Int16Array(S * 2), raw = new Uint8Array(words.buffer);
      let first = true;
      while (!this.txCancel && this.running) {
        if (this.hwRate !== chip && this.hwRate) { chip = this.hwRate; feed.setRates(job.rateHz, chip); }
        const made = feed.produce(words);
        if (!made && !first) break;
        await this.writeBuf(p, raw, bytes);
        if (first) { first = false; if (!this.loopback) await this.write('OUTPUT', 'voltage0', 'hardwaregain', att.toFixed(2)); }
        if (made < S) break;
      }
      // one buffer of silence after the last, so what the DMA holds at the end is nothing, not the signal
      words.fill(0);
      await this.writeBuf(p, raw, bytes).catch(() => undefined);
    } catch (e) { err = (e as Error).message; }
    finally {
      await this.write('OUTPUT', 'voltage0', 'hardwaregain', '-89.75').catch(() => undefined);
      if (loUp) await this.write('OUTPUT', 'altvoltage1', 'powerdown', '1').catch(() => undefined);
      if (loop) await this.writeDebug('loopback', '0').catch(() => undefined);
      if (bufOpen) { try { await p.write(`CLOSE ${this.txId}\r\n`); await p.count(this.txMaskWords, 0, 2000); } catch { /* the pipe close below ends it */ } }
      if (pipeOpen) await this.pipeCmd(PIPE_CMD.CLOSE, this.txPipeId).catch(() => undefined);
      this.txActive = false;
      this.ev.onLog(`Pluto TX: ${err ? `stopped, ${err}` : 'done'}`);
      job.onDone(err);
    }
  }

  /** One buffer out: the command, the daemon's go-ahead, the samples (a transfer of their own), the count taken. */
  private async writeBuf(p: Pipe, raw: Uint8Array, bytes: number): Promise<void> {
    await p.write(`WRITEBUF ${this.txId} ${bytes}\r\n`);
    const a = (await p.count(this.txMaskWords)).n;
    if (a < 0) throw iioErr('WRITEBUF', a);
    await p.write(raw.subarray(0, bytes));
    const b = (await p.count(this.txMaskWords)).n;
    if (b < 0) throw iioErr('WRITEBUF', b);
  }

  // ---- the protocol -----------------------------------------------------------------------------------------------

  private cmd<T>(f: (p: Pipe) => Promise<T>): Promise<T> {
    const run = this.ctlQueue.then(() => f(this.ctl!));
    this.ctlQueue = run.catch(() => undefined);
    return run;
  }
  /** A channel attribute of the AD936x control device. */
  private attr(dir: 'INPUT' | 'OUTPUT', chan: string, name: string): Promise<string> {
    return this.cmd(async p => {
      await p.write(`READ ${this.phyId} ${dir} ${chan} ${name}\r\n`);
      const n = await p.int();
      if (n < 0) throw iioErr(`READ ${chan} ${name}`, n);
      return dec.decode((await p.exact(n + 1)).subarray(0, n)).replace(/\0+$/, '').trim();
    });
  }
  private write(dir: 'INPUT' | 'OUTPUT', chan: string, name: string, value: string): Promise<void> {
    return this.cmd(async p => {
      const v = enc.encode(value + '\0');   // libiio sends the terminator with the value
      // Two transfers, never one: over USB the daemon takes a whole bulk transfer as the command line, so a value sent
      // in the same transfer is swallowed with it and the daemon waits for value bytes that never come.
      await p.write(`WRITE ${this.phyId} ${dir} ${chan} ${name} ${v.length}\r\n`);
      await p.write(v);
      const n = await p.int();
      if (n < 0) throw iioErr(`WRITE ${chan} ${name}=${value}`, n);
    });
  }
  /** A debug attribute of the AD936x control device (the chip's loopback lives here). */
  private writeDebug(name: string, value: string): Promise<void> {
    return this.cmd(async p => {
      const v = enc.encode(value + '\0');
      await p.write(`WRITE ${this.phyId} DEBUG ${name} ${v.length}\r\n`);
      await p.write(v);
      const n = await p.int();
      if (n < 0) throw iioErr(`WRITE debug ${name}=${value}`, n);
    });
  }
  private async pipeCmd(req: number, pipe: number): Promise<void> {
    const r = await this.dev.controlTransferOut({ requestType: 'vendor', recipient: 'interface', request: req, value: pipe, index: this.iface });
    if (r.status !== 'ok') throw new Error(`IIO pipe control ${req}/${pipe}: ${r.status}`);
    if (req === PIPE_CMD.RESET) await sleep(20);
  }
}
