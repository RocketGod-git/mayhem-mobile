/**
 * HackRF over WebUSB — a port of app/.../usb/HackRfOne.kt (itself a port of libhackrf). Vendor control transfers
 * on endpoint 0, bulk IN for signed-int8 IQ. Handles HackRF One / One r9 / Pro ("Praline") / Jawbreaker / rad1o,
 * including the Pro's post-RECEIVE cache-busting re-tune (see the comment at the bring-up).
 */

import { DeliveryMeter } from './delivery.js';
import { Backoff, type Radio, type RadioCaps, type RadioEvents, type RadioLimits } from './radio.js';

export const HACKRF_FILTERS: USBDeviceFilter[] = [
  { vendorId: 0x1d50, productId: 0x6089 },   // HackRF One / One r9 / HackRF Pro
  { vendorId: 0x1d50, productId: 0x604b },   // Jawbreaker
  { vendorId: 0x1d50, productId: 0xcc15 },   // rad1o
];
const PID_MAYHEM_SERIAL = 0x6018;
/** A PortaPack running Mayhem shows up as a USB serial device until it is told to reboot into HackRF mode. */
export const MAYHEM_SERIAL_FILTER: USBDeviceFilter = { vendorId: 0x1d50, productId: PID_MAYHEM_SERIAL };

export function isHackRf(d: USBDevice): boolean {
  return d.vendorId === 0x1d50 && HACKRF_FILTERS.some(f => f.productId === d.productId);
}
export function isMayhemSerial(d: USBDevice): boolean {
  return d.vendorId === 0x1d50 && d.productId === PID_MAYHEM_SERIAL;
}

const REQ = {
  SET_TRANSCEIVER_MODE: 1, SAMPLE_RATE_SET: 6, BASEBAND_FILTER_BW_SET: 7, BOARD_ID_READ: 14, VERSION_STRING_READ: 15,
  SET_FREQ: 16, AMP_ENABLE: 17, SET_LNA_GAIN: 19, SET_VGA_GAIN: 20, SET_TXVGA_GAIN: 21, ANTENNA_ENABLE: 23, SET_HW_SYNC_MODE: 29, BOARD_REV_READ: 45,
} as const;
const MODE_OFF = 0, MODE_RECEIVE = 1, MODE_TRANSMIT = 2;
/** The MAX2837's baseband filter bandwidths (libhackrf max2837_ft). */
export const BB_FILTER_BW = [1750000, 2500000, 3500000, 5000000, 5500000, 6000000, 7000000, 8000000, 9000000, 10000000,
  12000000, 14000000, 15000000, 20000000, 24000000, 28000000];

export function boardName(id: number): string {
  return ['Jellybean', 'Jawbreaker', 'HackRF One', 'rad1o', 'HackRF One r9', 'HackRF Pro'][id] ?? 'HackRF?';
}

const sleep = (ms: number) => new Promise<void>(r => setTimeout(r, ms));

/** One bulk read, in bytes. */
const READ_SIZE = 65536;
/** Reads kept in flight, so a stalled page (a busy Mac audio thread, say) does not overflow the radio and drop
 *  samples - the loss bursts that are heard as audio pops. 16 at the wide audio rates (130 ms at 2 Msps), 32 from
 *  5 Msps up (131 ms at 8, 52 ms at 20), 8 at the narrow rates where a stall is unlikely and latency matters more.
 *  At 8 Msps 16 reads held only 65 ms, and a slower computer that runs the page 100 ms late now and then lost 1 to
 *  10% of the samples (Dispatch voice frames broken, calls dropped). A hidden tab, which the browser runs late, keeps
 *  four times as many. */
/** At most this many reads in flight (8 MiB), whatever the rate, the tab and the boost after lost samples. */
const MAX_DEPTH = 128;
export function readDepth(rate: number, hidden = false): number { return (rate >= 5_000_000 ? 32 : rate >= 1_500_000 ? 16 : 8) * (hidden ? 4 : 1); }

/** Kept as a name of its own; structurally this is `RadioEvents`. */
export type HackRfEvents = RadioEvents;

/**
 * What a HackRF will do. One megahertz to six gigahertz, and it transmits, which is the whole reason to reach
 * for one over a dongle.
 *
 * The rate floor is deliberately below the two megasamples the datasheet quotes. This structure exists so an
 * RTL-SDR's much tighter limits can be enforced, and it must never alter what a HackRF already did: the HAM
 * screen has always opened at 1.92 Msps and that works, so a floor of two would have quietly rounded it up on
 * hardware that was perfectly happy. Anything the app asks a HackRF for has to fall inside this range, and
 * `test/rtlsdr.mjs` checks every rate in the app against it.
 */
export const HACKRF_LIMITS: RadioLimits = {
  minHz: 1_000_000,
  maxHz: 6_000_000_000,
  rates: [[1_000_000, 20_000_000]],
  canTransmit: true,
};

/** Everything a HackRF (One, r9, Pro, or a PortaPack in HackRF mode) can be told besides frequency. */
export const HACKRF_CAPS: RadioCaps = {
  stagedGain: true, tunerGain: false, amp: true, biasT: true, biasVolts: 3.3,
  tunerAgc: false, rtlAgc: false, ppm: true, directSampling: false, bbFilters: BB_FILTER_BW,
};

export class HackRf implements Radio {
  readonly kind = 'hackrf' as const;
  readonly limits = HACKRF_LIMITS;
  readonly caps = HACKRF_CAPS;
  /** What to call it on screen. Only known once bring-up has read the board id. */
  get label(): string { return this.board || 'HackRF'; }

  setGain(lnaDb: number, vgaDb: number, amp: boolean): void {
    this.lnaDb = lnaDb; this.vgaDb = vgaDb; this.amp = amp;
  }

  // Live control, applied between bulk transfers (retune never straddles a buffer).
  targetFreqHz = 92_300_000;
  targetRateHz = 2_000_000;
  lnaDb = 24;
  vgaDb = 24;
  amp = false;
  /** Antenna port power (libhackrf hackrf_set_antenna_enable): 3.3 V for an inline LNA. Off at every connect. */
  biasT = false;
  /** Baseband filter in hertz, or 0 to follow the sample rate (the largest bandwidth under it, as libhackrf does). */
  bbFilterHz = 0;
  /** Crystal correction in parts per million: every tune, receive and transmit, is moved to cancel it. */
  ppm = 0;

  board = '';
  firmware = '';
  running = false;

  private epIn = 1; private epOut = 2;
  /** A queued transmission (see transmit()). The RX loop yields to it between buffers. */
  private txJob: { label: string; freqHz: number; rateHz: number; txVgaDb: number; amp: boolean; fill: (buf: Int8Array) => number; onDone: (err: string | null) => void } | null = null;
  private txCancel = false;
  txActive = false;
  private stopFlag = false;
  private powerOffStarted = false;
  private appliedFreq = 0;
  /** Exactly what was last written to the radio (null: nothing yet, or a transmission changed it). */
  private applied: AppliedRx | null = null;
  private dbgBuffers = 0;

  constructor(private dev: USBDevice, private ev: HackRfEvents) {}

  static async remembered(): Promise<USBDevice | undefined> {
    const ds = await navigator.usb.getDevices();
    // A granted PortaPack still in Mayhem mode counts too, so start-up can switch it without a tap.
    return ds.find(isHackRf) ?? ds.find(isMayhemSerial);
  }

  static request(): Promise<USBDevice> {
    return navigator.usb.requestDevice({ filters: HACKRF_FILTERS });
  }

  async open(): Promise<void> {
    await this.dev.open();
    if (this.dev.configuration === null) await this.dev.selectConfiguration(1);
    await this.dev.claimInterface(0);
    const alt = this.dev.configuration?.interfaces[0]?.alternate;
    const ep = alt?.endpoints.find(e => e.type === 'bulk' && e.direction === 'in');
    if (!ep) throw new Error('no bulk-IN endpoint');
    this.epIn = ep.endpointNumber;
    const epo = alt?.endpoints.find(e => e.type === 'bulk' && e.direction === 'out');
    if (epo) this.epOut = epo.endpointNumber;
    this.ev.onLog(`HackRF: RX endpoint=0x${(0x80 | this.epIn).toString(16)} (expect 0x81)`);
  }

  /** Bring the radio up and stream until stop(). Resolves when streaming ends. */
  async run(): Promise<void> {
    if (this.running) return;
    this.running = true; this.stopFlag = false; this.powerOffStarted = false; this.dbgBuffers = 0;
    this.appliedFreq = 0; this.applied = null;
    try {
      this.ev.onLog('=== HackRF bring-up (WebUSB, libhackrf protocol) ===');
      this.ev.onStatus('HackRF · initializing…');
      const id = await this.boardId();
      this.board = boardName(id);
      this.firmware = await this.versionString();
      this.ev.onLog(`HackRF: board id = ${id} (${this.board})`);
      this.ev.onLog(`HackRF: fw='${this.firmware}' boardRev=${await this.boardRev()}`);

      // Clean slate: a HackRF left in RECEIVE makes a second RECEIVE a no-op that streams zeros; HW-sync left on
      // waits for a trigger forever. Force both off first (libhackrf never leaves the device in these states).
      while (!this.stopFlag) {
        await this.bringUpRx();
        await this.stream();
        const job = this.txJob;
        if (!job || this.stopFlag) break;
        this.txJob = null;
        await this.doTransmit(job);
      }
    } catch (e) {
      this.ev.onLog(`HackRF error: ${(e as Error).message}`);
      this.ev.onStatus(`HackRF stopped: ${(e as Error).message}`);
    } finally {
      try { await this.setTransceiverMode(MODE_OFF); } catch { /* device may be gone */ }
      await this.disableAntennaPower();
      this.applied = null;
      this.inflightReads = 0;
      try { await this.dev.releaseInterface(0); } catch { /* ignore */ }
      try { await this.dev.close(); } catch { /* ignore */ }
      this.running = false;
      this.ev.onLog('HackRF: RX loop stopped');
    }
  }

  stop(): void { this.stopFlag = true; }
  // Page unload may abort both control transfers before they finish.
  releaseNow(): void {
    this.stopFlag = true;
    void this.disableAntennaPower();
    this.setTransceiverMode(MODE_OFF).catch(() => undefined);
    this.dev.close().catch(() => undefined);
  }

  /** Queue a transmission; the RX loop picks it up between buffers. Returns false if the radio is down or busy. */
  transmit(job: { label: string; freqHz: number; rateHz: number; txVgaDb: number; amp: boolean; fill: (buf: Int8Array) => number; onDone: (err: string | null) => void }): boolean {
    if (!this.running || this.txJob || this.txActive) return false;
    this.txCancel = false; this.txJob = job; return true;
  }
  abortTx(): void { this.txCancel = true; }
  /** Buffers filled so far in this transmission, and the hops asked for while each was being made. */
  private txFilled = 0;
  private txHops: { seq: number; hz: number }[] = [];
  /** Move the transmitter mid-transmission (a hopper). Asked for while a buffer is being made, so it is applied when
   *  the buffers before that one have gone out: the hop lands with its samples, within one buffer (8 ms at 2 Msps). */
  retuneTx(hz: number): void { if (this.txActive) this.txHops.push({ seq: this.txFilled, hz }); }

  private async bringUpRx(): Promise<void> {
    this.appliedFreq = 0; this.applied = null;
    await this.setTransceiverMode(MODE_OFF); await sleep(100);
    await this.setHwSync(false);
    // every value from one snapshot: the page moves the controls while each transfer is awaited
    const want = this.snapshot();
    const g = gainStages(want);
    const rate = await this.setSampleRate(want.rateHz) === 8;
    const bb = await this.setBasebandFilter(bbFor(want)) >= 0;
    const hz = hackrfTuneHz(want.freqHz, want.ppm);
    await this.setFreq(hz);
    await this.setGains(g);
    await this.setTransceiverMode(MODE_RECEIVE);
    // Pro: cache-busting re-tune after RECEIVE so the FPGA quarter shift is re-programmed
    await sleep(40);
    const freq = await this.retune(hz);
    const gains = await this.setGains(g);
    const bias = await this.setAntennaPower(want.bias);
    this.appliedFreq = freq ? want.freqHz : 0;
    // a control moved during bring-up differs from this, and one the radio refused is recorded as unknown: the first
    // applyPending sends both
    this.applied = recorded(want, { rate, bb, freq, gains }, bias);
    await sleep(60);
    this.ev.onLog(`HackRF: streaming IQ @ ${(want.freqHz / 1e6).toFixed(3)} MHz, ${(want.rateHz / 1e6).toFixed(2)} Msps`);
    this.ev.onStatus(`${this.board} · ${(want.freqHz / 1e6).toFixed(3)} MHz`);
  }

  private async doTransmit(job: { label: string; freqHz: number; rateHz: number; txVgaDb: number; amp: boolean; fill: (buf: Int8Array) => number; onDone: (err: string | null) => void }): Promise<void> {
    this.txActive = true;
    let err: string | null = null;
    try {
      this.ev.onLog(`HackRF TX: ${job.label} @ ${(job.freqHz / 1e6).toFixed(4)} MHz, ${(job.rateHz / 1e6).toFixed(2)} Msps, txvga=${job.txVgaDb} amp=${job.amp}`);
      this.ev.onStatus(`TX · ${job.label}`);
      await this.setTransceiverMode(MODE_OFF); await sleep(50);
      await this.setSampleRate(job.rateHz); await this.setBasebandFilter(bbFilterRoundDownLt(job.rateHz));
      const hz = hackrfTuneHz(job.freqHz, this.ppm);
      await this.setFreq(hz + 1_000_000); await this.setFreq(hz);
      await this.ctrlOut(REQ.AMP_ENABLE, job.amp ? 1 : 0, 0, undefined, 'AMP');
      await this.ctrlIn(REQ.SET_TXVGA_GAIN, 0, Math.min(47, Math.max(0, job.txVgaDb)), 1, 'TXVGA');
      await sleep(40);
      await this.setTransceiverMode(MODE_TRANSMIT);
      const buf = new Int8Array(32768);
      const N = 4; const inflight: Promise<USBOutTransferResult>[] = [];
      this.txFilled = 0; this.txHops = [];
      const fillOne = (): Int8Array | null => { const n = job.fill(buf); this.txFilled++; if (n <= 0) return null; return buf.slice(0, n); };
      for (let i = 0; i < N; i++) { const c = fillOne(); if (c) inflight.push(this.dev.transferOut(this.epOut, c)); }
      let sent = 0;
      while (inflight.length && !this.stopFlag && !this.txCancel) {
        const r = await inflight.shift()!;
        if (r.status !== 'ok') { err = `bulk OUT ${r.status}`; break; }
        sent++;
        while (this.txHops.length && this.txHops[0].seq <= sent) await this.setFreq(hackrfTuneHz(this.txHops.shift()!.hz, this.ppm));
        const c = fillOne(); if (c) inflight.push(this.dev.transferOut(this.epOut, c));
      }
      await Promise.allSettled(inflight);
      const zero = new Int8Array(32768);
      for (let i = 0; i < 2; i++) await this.dev.transferOut(this.epOut, zero).catch(() => undefined);
    } catch (e) { err = (e as Error).message; }
    finally {
      await this.setTransceiverMode(MODE_OFF).catch(() => undefined);
      await this.ctrlOut(REQ.AMP_ENABLE, 0, 0, undefined, 'AMP').catch(() => undefined);
      await sleep(60);
      this.txActive = false;
      job.onDone(err);
    }
  }

  /** Samples delivered against wall time (delivery.ts), restarted with every rate and retune. */
  readonly delivery = new DeliveryMeter();
  /**
   * How many times readDepth() is kept in flight: doubled (up to 4) each time samples are lost anyway, for the rest of
   * the connection. A computer short on CPU can hand the page its finished reads late in bursts longer than the usual
   * queue covers; a deeper queue costs only memory and a little delay, and only where reads were already lost.
   */
  private depthBoost = 1;
  private inflightReads = 0;
  /** When settings the radio refused are sent again. */
  private retry = new Backoff();
  /** Writes sent again after a refusal are not logged one by one. */
  private quiet = false;
  get queuedSamples(): number { return this.inflightReads * READ_SIZE / 2; }
  private depth(rate: number, hidden = false): number { return Math.min(MAX_DEPTH, readDepth(rate, hidden) * this.depthBoost); }
  private restartDelivery(): void {
    const had = this.applied?.rateHz, rate = had !== undefined && Number.isFinite(had) ? had : this.targetRateHz;
    this.delivery.restart(rate, performance.now(), this.depth(rate) * READ_SIZE / 2, READ_SIZE / 2);
  }

  // ---- streaming: keep a pool of bulk reads in flight, FIFO ---------------------------------------------------
  private async stream(): Promise<void> {
    const inflight: Promise<USBInTransferResult>[] = [];
    const topUp = (): void => {
      while (!this.stopFlag && !this.txJob && inflight.length < this.depth(this.targetRateHz, typeof document !== 'undefined' && document.hidden)) {
        const read = this.dev.transferIn(this.epIn, READ_SIZE);
        // An unplug rejects the whole queue at once. Await the original promise below to report the first error.
        void read.catch(() => undefined);
        inflight.push(read);
      }
      this.inflightReads = inflight.length;
    };
    topUp();
    this.restartDelivery();
    let lastStatus = 0;
    while (!this.stopFlag && !this.txJob && inflight.length) {
      const res = await inflight.shift()!;
      topUp();
      if (res.status !== 'ok' || !res.data) { this.ev.onLog(`HackRF: transfer ${res.status}`); if (res.status === 'stall') await this.dev.clearHalt('in', this.epIn); continue; }
      const dv = res.data;
      const gap = this.delivery.push(dv.byteLength >> 1, performance.now());
      const buf = new Int8Array(dv.buffer, dv.byteOffset, dv.byteLength);
      if (this.dbgBuffers < 3) {
        this.dbgBuffers++;
        let nz = 0, mn = 127, mx = -128;
        for (let k = 0; k < buf.length; k++) { const v = buf[k]; if (v !== 0) nz++; if (v < mn) mn = v; if (v > mx) mx = v; }
        this.ev.onLog(`HackRF raw: n=${buf.length} nonZero=${nz}/${buf.length} min=${mn} max=${mx}`);
        if (nz === 0) {
          this.ev.onLog('HackRF: RX is all-zero samples — front-end delivering nothing. Check antenna, a data-capable OTG cable / powered hub, and that a PortaPack is in HackRF mode.');
          this.ev.onStatus('HackRF: no signal, check the antenna, the cable and PortaPack mode');
        } else if (nz * 50 < buf.length) {
          // A HackRF Pro at HackRF One gain settings sits well below one ADC count: not a fault, just too little gain.
          this.ev.onLog(`HackRF: RX level is under 1 LSB (${nz}/${buf.length} non-zero) — raise LNA / VGA (a HackRF Pro needs roughly 30 dB more VGA than a HackRF One).`);
        }
      }
      this.ev.onIq(buf);
      if (gap) this.ev.onGap?.(gap);
      if (gap && this.depthBoost < 4) {
        this.depthBoost *= 2;
        this.ev.onLog(`HackRF: samples were lost, so ${this.depth(this.targetRateHz)} reads are kept waiting from now on`);
        topUp(); this.restartDelivery();
      }
      if (!this.stopFlag && await this.applyPending()) this.restartDelivery();
      const now = performance.now();
      if (now - lastStatus > 1000) { lastStatus = now; this.ev.onStatus(`${this.board} · ${(this.appliedFreq / 1e6).toFixed(3)} MHz`); }
    }
    // drain
    await Promise.allSettled(inflight);
    this.inflightReads = 0;
  }

  /** Every control as last written: nothing waits to go out. */
  settled(): boolean { return !!this.applied && !retunePlan(this.snapshot(), this.applied).length; }

  /** The live controls at one instant. */
  snapshot(): RxSettings {
    return { rateHz: this.targetRateHz, freqHz: this.targetFreqHz, bbHz: this.bbFilterHz, lna: this.lnaDb, vga: this.vgaDb, amp: this.amp, bias: this.biasT, ppm: this.ppm };
  }

  /** Any change asked for since the last buffer. The controls are read once, written from that one reading and recorded as
   *  sent; a control moved while a transfer was awaited differs from the record and goes out on the next pass. */
  private async applyPending(): Promise<boolean> {
    const want = this.snapshot();
    const plan = retunePlan(want, this.applied);
    if (!plan.length) return false;
    // the same settings refused again wait their turn and go without logging each transfer; a new change goes now
    const key = JSON.stringify(want);
    if (!this.retry.due(key, performance.now())) return false;
    this.quiet = !!this.writeError && key === this.lastTried;
    this.lastTried = key;
    const ok = { rate: true, bb: true, freq: true, gains: true, bias: true };
    let bias: boolean | null = want.bias;
    for (const w of plan) {
      switch (w.kind) {
        case 'rate': ok.rate = await this.setSampleRate(w.hz) === 8; break;
        case 'bb': ok.bb = await this.setBasebandFilter(w.hz) >= 0; break;
        case 'bias':
          bias = await this.setAntennaPower(w.on);
          ok.bias = bias !== null;
          break;
        case 'retune':
          ok.freq = await this.retune(hackrfTuneHz(w.hz, want.ppm));
          // a refused transfer leaves the radio off where it was sent: not announced, and sent again next pass
          if (!ok.freq) break;
          this.appliedFreq = w.hz;
          await sleep(50);
          this.ev.onStatus(`${this.board} · ${(w.hz / 1e6).toFixed(3)} MHz`);
          break;
        case 'gains': ok.gains = await this.setGains(w); break;
      }
    }
    // only what the radio took is recorded: the rest stays pending, so it is sent again and settled() says so
    this.applied = recorded(want, ok, bias);
    this.quiet = false;
    const failed = Object.entries(ok).filter(([, v]) => !v).map(([k]) => k).join(', ');
    if (!failed) this.retry.took();
    else if (this.retry.refused(key, performance.now()) && failed !== this.writeError) this.ev.onLog(`HackRF: the radio refused the ${failed} write, sending it again after 1, 2, 4, 8 and 16 s`);
    this.writeError = failed;
    // a new rate restarts the delivery meter; a retune does not, so a gap just before it is still found (the reads
    // kept in flight cover its pause)
    return plan.some(w => w.kind === 'rate') && ok.rate;
  }
  private writeError = '';
  private lastTried = '';

  /** To [hz] through [hz] + 1 MHz (the Pro's cache-busting retune): both are always sent, and both must take. */
  private async retune(hz: number): Promise<boolean> {
    const first = await this.setFreq(hz + 1_000_000) === 8;
    return await this.setFreq(hz) === 8 && first;
  }

  // ---- vendor protocol ----------------------------------------------------------------------------------------
  private async ctrlOut(request: number, value: number, index: number, data?: BufferSource, tag = ''): Promise<number> {
    const r = await this.dev.controlTransferOut({ requestType: 'vendor', recipient: 'device', request, value, index }, data);
    const rc = r.status === 'ok' ? (r.bytesWritten ?? 0) : -1;
    if (tag && !this.quiet) this.ev.onLog(`HackRF tx ${tag.padEnd(9)} OUT req=${request} wV=0x${value.toString(16).padStart(4, '0')} wI=0x${index.toString(16).padStart(4, '0')} rc=${rc}`);
    return rc;
  }
  private async ctrlIn(request: number, value: number, index: number, length: number, tag = ''): Promise<DataView | null> {
    const r = await this.dev.controlTransferIn({ requestType: 'vendor', recipient: 'device', request, value, index }, length);
    const ok = r.status === 'ok' && !!r.data;
    if (tag && !this.quiet) this.ev.onLog(`HackRF tx ${tag.padEnd(9)} IN  req=${request} wV=0x${value.toString(16).padStart(4, '0')} wI=0x${index.toString(16).padStart(4, '0')} rc=${ok ? r.data!.byteLength : -1}`);
    return ok ? r.data! : null;
  }

  private async boardId(): Promise<number> { const d = await this.ctrlIn(REQ.BOARD_ID_READ, 0, 0, 1); return d ? d.getUint8(0) : -1; }
  private async boardRev(): Promise<number> { try { const d = await this.ctrlIn(REQ.BOARD_REV_READ, 0, 0, 1); return d ? d.getUint8(0) : -1; } catch { return -1; } }
  private async versionString(): Promise<string> {
    try {
      const d = await this.ctrlIn(REQ.VERSION_STRING_READ, 0, 0, 255);
      return d ? new TextDecoder('ascii').decode(new Uint8Array(d.buffer, d.byteOffset, d.byteLength)).trim() : '?';
    } catch { return '?'; }
  }
  private setTransceiverMode(m: number) { return this.ctrlOut(REQ.SET_TRANSCEIVER_MODE, m, 0, undefined, 'TRXMODE'); }
  private setHwSync(on: boolean) { return this.ctrlOut(REQ.SET_HW_SYNC_MODE, on ? 1 : 0, 0, undefined, 'HWSYNC'); }
  private setSampleRate(rate: number) {
    const d = new DataView(new ArrayBuffer(8)); d.setUint32(0, rate, true); d.setUint32(4, 1, true);
    return this.ctrlOut(REQ.SAMPLE_RATE_SET, 0, 0, d.buffer, 'SAMPLERATE');
  }
  private setBasebandFilter(bw: number) { return this.ctrlOut(REQ.BASEBAND_FILTER_BW_SET, bw & 0xffff, (bw >>> 16) & 0xffff, undefined, 'BBFILTER'); }
  private setFreq(hz: number) {
    const mhz = Math.floor(hz / 1_000_000), rem = hz - mhz * 1_000_000;
    const d = new DataView(new ArrayBuffer(8)); d.setUint32(0, mhz, true); d.setUint32(4, rem, true);
    return this.ctrlOut(REQ.SET_FREQ, 0, 0, d.buffer, 'SETFREQ');
  }
  private async setAntennaPower(on: boolean): Promise<boolean | null> {
    // OFF overrides an ON queued before a rate or filter transfer.
    const enable = on && this.biasT && !this.stopFlag;
    // The switch can move back while the USB transfer is still in flight.
    if (this.applied) this.applied.bias = null;
    const rc = await this.ctrlOut(REQ.ANTENNA_ENABLE, enable ? 1 : 0, 0, undefined, 'ANTPOWER');
    return rc >= 0 ? enable : null;
  }
  private async disableAntennaPower(): Promise<void> {
    // releaseNow and the run loop's cleanup can overlap while the device closes.
    if (this.powerOffStarted || this.applied?.bias === false) return;
    this.powerOffStarted = true;
    try {
      if (await this.setAntennaPower(false) === false) return;
    } catch { /* device may be gone */ }
    this.ev.onLog('HackRF: could not confirm antenna power is off');
  }
  /** True when the radio took all three. A gain is taken only when its one-byte reply is nonzero (libhackrf
   *  hackrf_set_lna_gain): zero is a refusal that still completes the transfer. */
  private async setGains(g: { amp: boolean; lna: number; vga: number }): Promise<boolean> {
    const took = (d: DataView | null) => !!d && d.byteLength === 1 && d.getUint8(0) !== 0;
    const amp = await this.ctrlOut(REQ.AMP_ENABLE, g.amp ? 1 : 0, 0, undefined, 'AMP') >= 0;
    const lna = took(await this.ctrlIn(REQ.SET_LNA_GAIN, 0, g.lna, 1, 'LNA'));
    const vga = took(await this.ctrlIn(REQ.SET_VGA_GAIN, 0, g.vga, 1, 'VGA'));
    return amp && lna && vga;
  }
}

// A refused write may have taken effect, so neither switch position is confirmed.
type AppliedRx = Omit<RxSettings, 'amp' | 'bias'> & { amp: boolean | null; bias: boolean | null };

function recorded(want: RxSettings, ok: { rate: boolean; bb: boolean; freq: boolean; gains: boolean }, bias: boolean | null): AppliedRx {
  return {
    rateHz: ok.rate ? want.rateHz : NaN, bbHz: ok.bb ? want.bbHz : NaN,
    freqHz: ok.freq ? want.freqHz : NaN, ppm: ok.freq ? want.ppm : NaN,
    lna: ok.gains ? want.lna : NaN, vga: ok.gains ? want.vga : NaN, amp: ok.gains ? want.amp : null,
    bias,
  };
}

/** Everything the radio is told in receive, read from the live controls at one instant. The page moves those controls while
 *  a control transfer is awaited, often several in a row (an app switch sets the rate twice and the gains three times), so a
 *  pass that re-read a control after writing it could record a value it never sent, and then never send it: the radio stayed
 *  at the old rate or gain while the app believed the new one. Every write comes from one snapshot, and the snapshot is recorded. */
export interface RxSettings {
  rateHz: number; freqHz: number;
  /** The baseband filter set by hand, 0 = follow the rate. */
  bbHz: number;
  lna: number; vga: number; amp: boolean; bias: boolean;
  /** Crystal correction, ppm. */
  ppm: number;
}
/** One step of a receive retune, in the order it is sent. 'retune' is the Pro's cache-busting pair (1 MHz off, then the target). */
export type RxWrite =
  | { kind: 'rate'; hz: number } | { kind: 'bb'; hz: number } | { kind: 'bias'; on: boolean }
  | { kind: 'retune'; hz: number } | { kind: 'gains'; amp: boolean; lna: number; vga: number };

/** What to ask the radio for so it lands on [hz] when its crystal runs [ppm] fast. */
export function hackrfTuneHz(hz: number, ppm: number): number { return Math.round(hz / (1 + ppm / 1e6)); }
/** The baseband filter for a setting: the one set by hand, else the largest under the rate (libhackrf's rule). */
export function bbFor(s: RxSettings): number { return s.bbHz || bbFilterRoundDownLt(s.rateHz); }
/** The stage values a setting asks for, on the steps the chips take (LNA 8 dB, VGA 2 dB). */
export function gainStages(s: RxSettings): { amp: boolean; lna: number; vga: number } {
  return { amp: s.amp, lna: Math.min(40, Math.max(0, s.lna)) & ~7, vga: Math.min(62, Math.max(0, s.vga)) & ~1 };
}
/** The writes that take the radio from what it was last told (have) to want, or every one of them when nothing was. */
export function retunePlan(want: RxSettings, have: AppliedRx | null): RxWrite[] {
  const rate = !have || have.rateHz !== want.rateHz;
  const freq = !have || have.freqHz !== want.freqHz || have.ppm !== want.ppm;
  const bb = !have || have.bbHz !== want.bbHz;
  const bias = !have || have.bias !== want.bias;
  const gain = !have || have.lna !== want.lna || have.vga !== want.vga || have.amp !== want.amp;
  const w: RxWrite[] = [];
  if (rate) w.push({ kind: 'rate', hz: want.rateHz });
  if (rate || bb) w.push({ kind: 'bb', hz: bbFor(want) });
  if (bias) w.push({ kind: 'bias', on: want.bias });
  // any freq or rate change gets the cache-bust retune so the Pro's quarter shift is re-programmed
  if (freq || rate) w.push({ kind: 'retune', hz: want.freqHz });
  if (gain) w.push({ kind: 'gains', ...gainStages(want) });
  return w;
}

function bbFilterRoundDownLt(rate: number): number {
  let chosen = BB_FILTER_BW[0];
  for (const bw of BB_FILTER_BW) { if (bw < rate) chosen = bw; else break; }
  return chosen;
}
