/**
 * Flipper Zero as a sub-GHz radio front end, over Web Serial (USB CDC, 0483:5740). The Flipper's own decoders are never
 * used: `subghz rx_raw <hz>` streams the CC1101's demodulated level timings, and those go into our own decoders the same
 * way an Evil Crow burst does. A CC1101 is not an SDR, so there is no IQ and no spectrum, one frequency at a time.
 *
 * CLI facts (measured on a Momentum Flipper, 2026-12-26): line based, CRLF, prompt ">: ", ANSI colors in output. After
 * `subghz rx_raw <hz>` it prints "Listening at <actual hz>. Press CTRL+C to stop", then space separated SIGNED integers,
 * each one level interval in microseconds (+N carrier for N us, -N no carrier), strictly alternating, with very large
 * values for the idle time between transmissions. Ctrl-C (0x03) stops it and returns the prompt.
 */

/**
 * A saved capture frame ends at any interval this long (mark or gap). Car keys carry internal gaps up to ~80 ms
 * (Land Rover repeats, Ford and Mazda headers), so frames are only for saving and Analyze: decoding never depends on
 * them, it runs on the continuous interval stream (see [FlipperRaw.onInterval]).
 */
export const FLIPPER_GAP_US = 100_000;
/** The stream's idle values run to ~1e9 us; a decoder only needs to know it was long. */
export const FLIPPER_CLIP_US = 1_000_000;
/** Shorter frames are squelch noise, not a remote. A 24-bit fixed code is about 50 intervals. */
export const FLIPPER_MIN_PULSES = 24;
/** A frame that never sees a long interval is cut here, so a noisy band cannot build an endless frame. */
export const FLIPPER_MAX_PULSES = 4096;

const ANSI = /\x1b\[[0-9;?]*[A-Za-z]/g;
const SIGNED = /^[+-]\d+$/;

/**
 * Turns the rx_raw text stream into pulse frames (signed microseconds, starting on a mark). Pure and stateful across
 * chunks: a token cut in half at the end of one serial chunk is held until the next. Only explicitly signed integers
 * count, so the "Listening at 314999664." line, the prompt and "Packets received N" are skipped on their own.
 */
export class FlipperRaw {
  private tail = '';
  private frame: number[] = [];
  /** The frequency the radio reports it actually tuned to, from the "Listening at" line, or 0. */
  tunedHz = 0;

  /**
   * [onFrame] gets each capture frame (for save and Analyze). [onInterval] gets every interval in order, long ones
   * clipped to [FLIPPER_CLIP_US]: that is the stream the decoders run on, exactly as the radio heard it.
   */
  constructor(private onFrame: (pulses: number[]) => void, private onInterval?: (us: number) => void) {}

  feed(text: string): void {
    const s = (this.tail + text).replace(ANSI, '');
    const m = /Listening at (\d+)/.exec(s);
    if (m) this.tunedHz = Number(m[1]);
    // the last token is only complete once whitespace follows it
    const cut = Math.max(s.lastIndexOf(' '), s.lastIndexOf('\n'), s.lastIndexOf('\r'), s.lastIndexOf('\t'));
    const done = cut >= 0 ? s.slice(0, cut) : '';
    this.tail = cut >= 0 ? s.slice(cut + 1) : s;
    if (this.tail.length > 32) this.tail = '';   // never a pulse token: drop it rather than grow
    for (const tok of done.split(/\s+/)) this.token(tok);
  }

  /** End of a receive (Ctrl-C): the held token and the open frame are complete now. */
  flush(): void {
    const t = this.tail.replace(ANSI, ''); this.tail = '';
    this.token(t.trim());
    this.emit();
  }

  private token(tok: string): void {
    if (!SIGNED.test(tok)) return;
    const v = Number(tok);
    if (v === 0 || !Number.isFinite(v)) return;
    this.onInterval?.(Math.sign(v) * Math.min(Math.abs(v), FLIPPER_CLIP_US));
    if (Math.abs(v) >= FLIPPER_GAP_US) { this.emit(); return; }
    if (this.frame.length === 0 && v < 0) return;      // a frame starts on a mark
    this.frame.push(v);
    if (this.frame.length >= FLIPPER_MAX_PULSES) this.emit();
  }

  private emit(): void {
    const f = this.frame; this.frame = [];
    if (f.length > 0 && f[f.length - 1] < 0) f.pop();   // the trailing gap belongs to the idle time
    if (f.length >= FLIPPER_MIN_PULSES) this.onFrame(f);
  }
}

export interface FlipperInfo { name: string; firmware: string; hardware: string; region: string }

/** Pick the fields the portal shows out of `device_info` ("key : value" lines); only what the device reports. */
export function parseDeviceInfo(text: string): FlipperInfo {
  const kv = new Map<string, string>();
  for (const raw of text.replace(ANSI, '').split(/\r?\n/)) {
    const m = /^\s*([a-z0-9_]+)\s*:\s*(.*?)\s*$/i.exec(raw);
    if (m) kv.set(m[1].toLowerCase(), m[2]);
  }
  const fw = [kv.get('firmware_origin_fork'), kv.get('firmware_version'), kv.get('firmware_branch')].filter(Boolean);
  return {
    name: kv.get('hardware_name') ?? '',
    firmware: fw.join(' '),
    hardware: kv.get('hardware_ver') ? `hardware ${kv.get('hardware_ver')}` : '',
    region: kv.get('hardware_region_provisioned') ?? kv.get('hardware_region') ?? '',
  };
}

/** One received frame, kept for save and Analyze: signed microseconds, a mark first. */
export interface FlipperCapture { pulses: number[]; hz: number; at: number }

// ---- one Flipper per page -------------------------------------------------------------------------------------------
// Web Serial lets one owner hold a port, so the Flipper Zero app and ProtoPirate share this link. ProtoPirate registers
// a decoder factory: every listen, wherever it was started, streams into a fresh set of ProtoPirate's own decoders.
let shared: FlipperLink | null = null;
let decoderFactory: (() => (us: number) => void) | null = null;
const watchers = new Set<() => void>();
function notify(): void { for (const w of watchers) { try { w(); } catch { /* one view's error never stops the rest */ } } }

export function flipperLink(): FlipperLink | null { return shared; }
/** Called on connect, disconnect, status and each new capture. Returns the unsubscribe. */
export function onFlipperChange(fn: () => void): () => void { watchers.add(fn); return () => { watchers.delete(fn); }; }
export function setFlipperDecoder(make: () => (us: number) => void): void { decoderFactory = make; }

/** Pick the Flipper's port and open its CLI (or return the open one). */
export async function connectFlipper(): Promise<FlipperLink> {
  if (shared) return shared;
  const l = new FlipperLink();
  try { await l.connect(); } catch (e) { await l.close(); throw e; }
  shared = l; notify();
  return l;
}

export async function disconnectFlipper(): Promise<void> {
  const l = shared; shared = null; notify();
  if (l) await l.close();
}

export const FLIPPER_VID = 0x0483;
export const FLIPPER_PID = 0x5740;

/** The Flipper's CLI over Web Serial, driving rx_raw into [onBurst]. */
export class FlipperLink {
  private port: SerialPort | null = null;
  private reader: ReadableStreamDefaultReader<Uint8Array> | null = null;
  private writer: WritableStreamDefaultWriter<Uint8Array> | null = null;
  private text = '';            // everything since the last mark, for prompt and reply matching
  private closed = false;
  private rx: FlipperRaw | null = null;
  rxHz = 0;
  info: FlipperInfo | null = null;
  status = '';
  /** The most recent capture frames, newest first, for save and Analyze. */
  captures: FlipperCapture[] = [];

  get listening(): boolean { return this.rx !== null; }

  private setStatus(s: string): void { this.status = s; notify(); }

  async connect(): Promise<void> {
    if (!('serial' in navigator)) throw new Error('This browser has no Web Serial. Use Chrome or Edge on a computer, or Chrome on Android.');
    const serial = (navigator as Navigator & { serial: { requestPort(opts?: unknown): Promise<SerialPort> } }).serial;
    this.port = await serial.requestPort({ filters: [{ usbVendorId: FLIPPER_VID, usbProductId: FLIPPER_PID }] });
    await this.port.open({ baudRate: 115200 });     // USB CDC ignores the rate
    try { await this.port.setSignals({ dataTerminalReady: true }); } catch { /* not every platform has signals */ }
    this.writer = this.port.writable!.getWriter();
    void this.pump();
    // a fresh CLI session prints its banner; a press of Enter brings the prompt either way
    this.text = '';
    await this.write('\r\n');
    if (!(await this.waitFor('>:', 3000))) throw new Error('No prompt from the Flipper. Close qFlipper or any app using it, then replug.');
    this.text = '';
    await this.write('device_info\r\n');
    await this.waitFor('>:', 3000);
    this.info = parseDeviceInfo(this.text);
  }

  private async pump(): Promise<void> {
    const dec = new TextDecoder();
    this.reader = this.port!.readable!.getReader();
    try {
      while (!this.closed) {
        const { value, done } = await this.reader.read();
        if (done) break;
        if (!value) continue;
        const s = dec.decode(value, { stream: true });
        if (this.rx) this.rx.feed(s);
        this.text += s;
        if (this.text.length > 200_000) this.text = this.text.slice(-50_000);
      }
    } catch { /* port gone */ }
  }

  private async write(s: string): Promise<void> { await this.writer?.write(new TextEncoder().encode(s)); }

  private async waitFor(needle: string, ms: number): Promise<boolean> {
    const end = Date.now() + ms;
    while (Date.now() < end) {
      if (this.text.includes(needle)) return true;
      await new Promise(r => setTimeout(r, 40));
    }
    return false;
  }

  /** Listen on one frequency (any running listen is stopped first: one CC1101, one frequency). */
  async startRx(hz: number): Promise<void> {
    if (this.rx) await this.stopRx();
    this.rxHz = hz;
    // every interval goes to ProtoPirate's own decoders (a fresh set per listen), frames to the capture list
    const feed = decoderFactory?.() ?? null;
    this.rx = new FlipperRaw(p => {
      this.captures.unshift({ pulses: p, hz: this.rxHz, at: Date.now() });
      if (this.captures.length > 40) this.captures.pop();
      notify();
    }, us => feed?.(us));
    this.text = '';
    await this.write(`subghz rx_raw ${Math.round(hz)}\r\n`);
    const ok = await this.waitFor('Listening at', 2500);
    if (!ok) {
      this.rx = null;
      const err = /error|region|not allowed|unknown/i.test(this.text) ? this.text.replace(ANSI, '').trim().split(/\r?\n/).pop() : '';
      this.setStatus(err ? `The Flipper refused ${(hz / 1e6).toFixed(3)} MHz, ${err}` : 'The Flipper did not start listening. Replug it and try again.');
      return;
    }
    this.setStatus(`Listening on ${(hz / 1e6).toFixed(3)} MHz`);
  }

  async stopRx(): Promise<void> {
    const rx = this.rx;
    if (!rx) return;
    this.text = '';
    await this.write('\x03');
    await this.waitFor('>:', 2000);
    rx.flush();
    this.rx = null;
    this.setStatus('Receive stopped');
  }

  async close(): Promise<void> {
    try { await this.stopRx(); } catch { /* going away */ }
    this.closed = true;
    try { await this.reader?.cancel(); } catch { /* ignore */ }
    try { this.writer?.releaseLock(); } catch { /* ignore */ }
    try { await this.port?.close(); } catch { /* ignore */ }
    this.port = null;
  }
}
