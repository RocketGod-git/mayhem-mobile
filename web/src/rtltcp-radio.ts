/**
 * An RTL-SDR on the network: a dongle on another computer behind `rtl_tcp`, reached through a WebSocket bridge
 * (tools/rtl-tcp-bridge), because a browser cannot open a TCP socket. To every app it is an RTL-SDR: the same kind,
 * limits and controls, and the worker gets the same signed buffers of the same size as from the USB driver, so every
 * receive app works on it unchanged. Receive only, as rtl_tcp has no transmit.
 *
 * Settings are sent as five-byte rtl_tcp commands when they change. A dropped link ends the session: the app shows it
 * disconnected and why, and CONNECT in RADIO starts it again.
 */

import { DeliveryMeter } from './delivery.js';
import type { Radio, RadioCaps, RadioEvents, RadioLimits } from './radio.js';
import { RTL_LIMITS, RTL_MAX_GAIN_DB } from './rtlsdr.js';
import { RtlTcpReassembler, RtlTcpSettings, bridgeWhere, canDirectSample, closeMessage, type RtlTcpTargets } from './rtltcp.js';

/** A connect that failed in a way the user can act on; the message is for the screen. */
export class BridgeError extends Error {
  override name = 'BridgeError';
}

/** Buffers handed on, the size the USB driver reads. */
const SIZE = 65536;
const HEADER_TIMEOUT_MS = 5_000;
const STALL_MS = 5_000;

export class RtlTcpRadio implements Radio {
  readonly kind = 'rtlsdr' as const;
  readonly delivery = new DeliveryMeter();
  readonly limits: RadioLimits = { ...RTL_LIMITS };

  targetFreqHz = 433_920_000;
  targetRateHz = 2_000_000;
  /** Tuner gain in tenths of a decibel. Near-maximum by default, as on USB. */
  targetGainTenthDb = 488;
  tunerAgc = false;
  rtlAgc = false;
  ppm = 0;
  directSamplingAllowed = true;
  running = false;
  tuner = '';
  gainSteps = 0;
  label: string;
  /** Why the link ended, for the screen; '' while it is up or when the user stopped it. */
  endReason = '';

  private ws: WebSocket | null = null;
  private tunerType = 0;
  private biasTee = false;
  private readonly rx: RtlTcpReassembler;
  private settings: RtlTcpSettings | null = null;
  private stopFlag = false;
  private ended = false;
  private wake: (() => void) | null = null;
  private timer = 0;
  private lastData = 0;
  private lastStatus = 0;
  private saidFreq = 0;

  constructor(readonly url: string, private ev: RadioEvents) {
    this.label = `rtl_tcp · ${bridgeWhere(url)}`;
    this.rx = new RtlTcpReassembler(buf => {
      const gap = this.delivery.push(buf.length >> 1, performance.now());
      this.ev.onIq(buf);
      if (gap) this.ev.onGap?.(gap);
    }, SIZE);
  }

  get caps(): RadioCaps {
    return {
      stagedGain: false, tunerGain: true, amp: false, biasT: true, biasVolts: 4.5,
      tunerAgc: true, rtlAgc: true, ppm: true, directSampling: canDirectSample(this.tunerType), bbFilters: [],
    };
  }

  /** Allow or refuse direct sampling on an R820T. Off, the floor goes back to 24 MHz. */
  setDirectSampling(on: boolean): void {
    this.directSamplingAllowed = on;
    if (canDirectSample(this.tunerType)) this.limits.minHz = on ? 1_000_000 : RTL_LIMITS.minHz;
  }

  /** The one tuner gain, taken from the app's VGA figure as the USB driver does. */
  setGain(_lnaDb: number, vgaDb: number, _amp: boolean): void {
    this.targetGainTenthDb = Math.max(0, Math.min(Math.round(RTL_MAX_GAIN_DB * 10), Math.round(vgaDb * 10)));
  }

  async setBiasTee(on: boolean): Promise<void> { this.biasTee = on; }

  private targets(): RtlTcpTargets {
    return {
      freqHz: this.targetFreqHz, rateHz: this.targetRateHz, gainTenthDb: this.tunerAgc ? -1 : this.targetGainTenthDb,
      rtlAgc: this.rtlAgc, ppm: this.ppm, biasTee: this.biasTee, directSamplingAllowed: this.directSamplingAllowed,
    };
  }

  /** Reach the bridge, read the server's header and send every setting. Throws a BridgeError the screen can show. */
  async open(): Promise<void> {
    const where = bridgeWhere(this.url);
    this.ev.onLog(`=== rtl_tcp bring-up (WebSocket bridge ${where}) ===`);
    let ws: WebSocket;
    try { ws = new WebSocket(this.url.trim()); } catch { throw new BridgeError('Not a bridge address. Type it as wss://host:port/path.'); }
    ws.binaryType = 'arraybuffer';
    this.ws = ws;
    try {
      await new Promise<void>((res, rej) => {
        ws.onopen = () => res();
        ws.onclose = e => rej(new BridgeError(closeMessage(e.code, e.reason, false, false)));
      });
      await new Promise<void>((res, rej) => {
        const t = setTimeout(() => rej(new BridgeError(closeMessage(1000, '', true, false))), HEADER_TIMEOUT_MS);
        ws.onmessage = e => {
          if (!(e.data instanceof ArrayBuffer)) return;
          this.lastData = performance.now();
          this.rx.feed(new Uint8Array(e.data));
          if (this.rx.bad) { clearTimeout(t); rej(new BridgeError('The bridge answered, but not with an rtl_tcp server.')); }
          else if (this.rx.info) { clearTimeout(t); res(); }
        };
        ws.onclose = e => { clearTimeout(t); rej(new BridgeError(closeMessage(e.code, e.reason, true, false))); };
      });
    } catch (e) {
      ws.onclose = null; ws.onmessage = null;
      try { ws.close(); } catch { /* already closed */ }
      this.ws = null;
      throw e;
    }
    const info = this.rx.info!;
    this.tunerType = info.tunerType; this.tuner = info.tuner; this.gainSteps = info.gainCount;
    this.setDirectSampling(this.directSamplingAllowed);
    this.ev.onLog(`rtl_tcp: ${where} · tuner ${info.tuner} (type ${info.tunerType}) · ${info.gainCount} gain steps`);
    ws.onclose = e => {
      if (!this.stopFlag) this.endReason = closeMessage(e.code, e.reason, true, true);
      this.end();
    };
    this.settings = new RtlTcpSettings(info.tunerType);
    this.apply();
  }

  async run(): Promise<void> {
    if (this.running || !this.ws) return;
    this.running = true;
    try {
      this.ev.onLog(`rtl_tcp: streaming ${(this.targetFreqHz / 1e6).toFixed(3)} MHz @ ${(this.targetRateHz / 1e6).toFixed(3)} Msps`);
      this.ev.onStatus(`${this.label} · ${(this.targetFreqHz / 1e6).toFixed(3)} MHz`);
      await new Promise<void>(res => {
        this.wake = res;
        if (this.ended) { res(); return; }
        this.timer = window.setInterval(() => this.tick(), 20);
      });
    } finally {
      clearInterval(this.timer);
      const ws = this.ws; this.ws = null;
      if (ws) { ws.onclose = null; ws.onmessage = null; try { ws.close(1000); } catch { /* already closed */ } }
      if (this.endReason) this.ev.onLog(`rtl_tcp: ${this.endReason}`);
      this.running = false;
      this.ev.onLog('rtl_tcp: RX loop stopped');
    }
  }

  /** The user stopped it (DISCONNECT, or another radio picked), rather than the link dropping. */
  get stopped(): boolean { return this.stopFlag; }

  stop(): void {
    this.stopFlag = true;
    // still connecting: closing the socket ends open()
    if (!this.running) try { this.ws?.close(1000); } catch { /* already closed */ }
    this.end();
  }

  private end(): void {
    this.ended = true;
    const w = this.wake; this.wake = null;
    w?.();
  }

  /** Send what changed. A new rate restarts the delivery watch, as a rate change does on USB. */
  private apply(): void {
    const ws = this.ws, s = this.settings;
    if (!ws || !s || ws.readyState !== WebSocket.OPEN) return;
    const rate = s.appliedRate;
    for (const cmd of s.pending(this.targets())) ws.send(cmd);
    // a second of samples may be in flight across the network, so a stall shorter than that is not a gap
    if (s.appliedRate !== rate) this.delivery.restart(s.appliedRate, performance.now(), s.appliedRate, SIZE / 2);
  }

  private tick(): void {
    if (this.stopFlag) { this.end(); return; }
    this.apply();
    const now = performance.now();
    if (now - this.lastData > STALL_MS) { this.endReason = `The bridge sent nothing for ${STALL_MS / 1000} s.`; this.end(); return; }
    // at once after a retune, so a sweep waiting on the new frequency hears of it now
    if (this.settings && (now - this.lastStatus > 1000 || this.settings.appliedFreq !== this.saidFreq)) {
      this.lastStatus = now; this.saidFreq = this.settings.appliedFreq;
      this.ev.onStatus(`${this.label} · ${(this.settings.appliedFreq / 1e6).toFixed(3)} MHz`);
    }
  }
}
