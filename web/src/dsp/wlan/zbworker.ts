/**
 * 802.15.4 on a Web Worker of its own: the census hands every 20 Msps buffer to it, and the frames come back. Its
 * channelizer costs as much as the whole Wi-Fi side, so on a phone the two run on different cores. At most a few
 * buffers wait; past that they are dropped (and counted), so a slow core never leaves it seconds behind.
 *
 * Chrome would not start the worker script by its URL from inside the DSP worker (an error event with no
 * message), but a module worker that imports it does start: the worker is a two-line wrapper that imports the DSP
 * worker's own bundle, and says when it is ready (messages sent before that would be lost).
 */
import type { ZbSink } from './census.js';
import { ZbBank } from './census.js';
import type { ZbFrame } from './zigbee.js';

export const ZB_WORKER_NAME = 'wlan-zb';
const MAX_OUT = 6;

export class ZbRemote implements ZbSink {
  private readonly w: Worker;
  private out = 0;
  private ms = 0;
  private ready = false;
  private centerHz = 0;
  dropped = 0;
  failed = false;
  constructor(url: string | URL, onFrame: (f: ZbFrame) => void) {
    const src = `try { await import(${JSON.stringify(String(url))}); } catch (e) { postMessage({ type: 'zbFailed', why: String(e) }); }`;
    this.w = new Worker(URL.createObjectURL(new Blob([src], { type: 'text/javascript' })), { type: 'module', name: ZB_WORKER_NAME });
    this.w.onerror = () => { this.failed = true; };
    this.w.onmessage = (e: MessageEvent) => {
      const m = e.data;
      if (m.type === 'zbDone') { this.out = Math.max(0, this.out - 1); this.ms = m.loadMs as number; }
      else if (m.type === 'zbFrame') onFrame(m.f as ZbFrame);
      else if (m.type === 'zbReady') { this.ready = true; if (this.centerHz) this.setCenter(this.centerHz); }
      else if (m.type === 'zbFailed') this.failed = true;
    };
  }
  setCenter(hz: number): void {
    this.centerHz = hz;
    if (!this.ready) return;
    this.out = 0;
    this.w.postMessage({ type: 'center', hz });
  }
  push(iq: Int8Array): void {
    if (!this.ready) return;
    if (this.out >= MAX_OUT) { this.dropped++; return; }
    const c = iq.slice();
    this.out++;
    this.w.postMessage({ type: 'iq', buf: c.buffer }, [c.buffer]);
  }
  load(): number { return this.ms; }
  close(): void { this.w.terminate(); }
}

/** The worker side. */
export function startZbWorker(): void {
  const post = (self as unknown as { postMessage: (m: unknown, t?: Transferable[]) => void }).postMessage.bind(self);
  const bank = new ZbBank(f => post({ type: 'zbFrame', f }, [f.psdu.buffer]));
  let samples = 0, ms = 0, loadMs = 0, t = performance.now();
  self.onmessage = (e: MessageEvent) => {
    const m = e.data;
    if (m.type === 'center') bank.setCenter(m.hz as number);
    else if (m.type === 'iq') {
      const iq = new Int8Array(m.buf as ArrayBuffer), t0 = performance.now();
      bank.push(iq);
      ms += performance.now() - t0; samples += iq.length >> 1;
      if (performance.now() - t > 1000) { loadMs = samples ? Math.round(ms / (samples / 20e6)) : 0; ms = 0; samples = 0; t = performance.now(); }
      post({ type: 'zbDone', loadMs });
    }
  };
  post({ type: 'zbReady' });
}
