/**
 * Flipper Zero as a sub-GHz radio front end, over Web Serial (USB CDC, 0483:5740). The Flipper's own decoders are never
 * used: `subghz rx_raw <hz>` streams the CC1101's demodulated level timings, and those go into our own decoders the same
 * way an Evil Crow burst does. A CC1101 is not an SDR, so there is no IQ and no spectrum, one frequency at a time.
 *
 * CLI facts (measured on a Momentum Flipper, 2026-12-26): line based, CRLF, prompt ">: ", ANSI colors in output. After
 * `subghz rx_raw <hz>` it prints "Listening at <actual hz>. Press CTRL+C to stop", then space separated SIGNED integers,
 * each one level interval in microseconds (+N carrier for N us, -N no carrier), strictly alternating, with very large
 * values for the idle time between transmissions. Ctrl-C (0x03) stops it and returns the prompt.
 *
 * With the Mayhem TPP companion app (flipper/mayhem_tpp in this repo) the same session gains a `tpp` command: 2-FSK
 * presets, RSSI ("r<dBm>" tokens) and a screen that shows what Mayhem decodes. [FlipperLink.prepareCompanion] installs
 * it when this Flipper's firmware has a matching build, the way Flipper's own tools do (`storage write_chunk`, then
 * `loader open <path>`). No match, or any step failing, leaves the stock rx_raw path (AM only). The Android
 * FlipperLink is its twin.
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
export const FLIPPER_MAX_PULSES = 16384;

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
  constructor(private onFrame: (pulses: number[]) => void, private onInterval?: (us: number) => void, private onRssi?: (dbm: number) => void, private onScreen?: (fb: Uint8Array) => void) {}

  feed(text: string): void {
    const s = (this.tail + text).replace(ANSI, '');
    const m = /Listening at (\d+)/.exec(s);
    if (m) this.tunedHz = Number(m[1]);
    // the last token is only complete once whitespace follows it
    const cut = Math.max(s.lastIndexOf(' '), s.lastIndexOf('\n'), s.lastIndexOf('\r'), s.lastIndexOf('\t'));
    const done = cut >= 0 ? s.slice(0, cut) : '';
    this.tail = cut >= 0 ? s.slice(cut + 1) : s;
    if (this.tail.length > (this.tail.startsWith('v') ? 1400 : 32)) this.tail = '';   // never a token: drop it rather than grow
    for (const tok of done.split(/\s+/)) this.token(tok);
  }

  /** End of a receive (Ctrl-C): the held token and the open frame are complete now. */
  flush(): void {
    const t = this.tail.replace(ANSI, ''); this.tail = '';
    this.token(t.trim());
    this.emit();
  }

  private token(tok: string): void {
    if (tok.length > 1000 && tok[0] === 'v') {   // Mayhem TPP's screen, 4 frames a second
      try { const b = Uint8Array.from(atob(tok.slice(1)), c => c.charCodeAt(0)); if (b.length === 1024) this.onScreen?.(b); } catch { /* a torn token */ }
      return;
    }
    if (/^r-?\d+$/.test(tok)) { this.onRssi?.(Number(tok.slice(1))); return; }   // Mayhem TPP's RSSI, every 100 ms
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

export interface FlipperInfo { name: string; firmware: string; hardware: string; region: string; fork: string; apiMajor: number; apiMinor: number }

/**
 * A CC1101 register preset Mayhem TPP receives with: [wire] is what the `tpp` command takes (a stock name, a preset the
 * firmware defines, or "regs:" and the raw registers), [shiftHz] the FSK tone spacing (twice the deviation) a saved
 * capture records. These are the stock presets ProtoPirate's Flipper app uses for every car but Honda (AM 650 and
 * FM 47.6), plus FM FAST for FSK keys too fast for the stock data rate; the companion takes any other by name or
 * registers, but no key needs its own. The Android FlipperPreset
 * is its twin.
 */
export interface FlipperPreset { wire: string; label: string; fsk: boolean; shiftHz: number; slope?: boolean }
export const FLIPPER_PRESETS: FlipperPreset[] = [
  { wire: 'ook270', label: 'AM 270', fsk: false, shiftHz: 0 }, { wire: 'ook650', label: 'AM 650', fsk: false, shiftHz: 0 },
  { wire: 'fsk238', label: 'FM 2.38', fsk: true, shiftHz: 4_760 }, { wire: 'fsk476', label: 'FM 47.6', fsk: true, shiftHz: 95_200 },
  // FM 47.6 with its data filter moved from 4.8 to 15.6 kBaud (MDMCFG4 0x67 to 0x69, MDMCFG3 0x83 to 0x3B) and
  // the stock 270 kHz receive filter kept: the stock data filter smooths the discriminator over about 208 us, so
  // FSK chips of 64 us never reach the stream. A general fast FSK receive mode for any such key, sent as
  // registers so every firmware runs it.
  { wire: 'regs:020D0B0608320704140013021204113B10691547181819161D911C001B0720FB22102156000000C0000000000000', label: 'FM FAST', fsk: true, shiftHz: 95_200 },
  // AM 650 with its data rate raised from 3.8 to 15.6 kBaud (MDMCFG4 0x17 to 0x19, MDMCFG3 0x32 to 0x3B): the CC1101's
  // async output is resampled in steps of about 1/8 of the data rate, so the stock rate quantizes to about 33 us and
  // smears 64 us chips. Fast OOK for any such key; [slope] also runs the FM decoders, on both polarities, since the
  // wide AM filter hears an FSK key's tones on its slopes (how the Flipper reads a Land Rover FSK key).
  { wire: 'regs:020D030708320B06140013001230113B1019181819181D911C001B0720FB221121B6000000C0000000000000', label: 'AM FAST', fsk: false, shiftHz: 0, slope: true },
];
const presetOf = (w: string | null) => FLIPPER_PRESETS.find(p => p.wire === w) ?? FLIPPER_PRESETS[1];

/** The companion's version; `tpp info` must report exactly this or it is reinstalled. */
export const TPP_VERSION = '1.5';
const FAP_DIR = '/ext/apps/Sub-GHz';
const FAP_PATH = `${FAP_DIR}/mayhem_tpp.fap`;
/** storage write_chunk size, the one Flipper's own storage.py uses. */
const CHUNK = 8192;
const KNOWN_FORK = /momentum|unleashed|roguemaster|xtreme/i;
/**
 * The bundled builds: a FAP loads on the same fork and API major with an equal or newer minor. Always built against the
 * latest release of each firmware (re-pin per build, flipper/mayhem_tpp/build.sh). fork null = official firmware.
 */
const TPP_BUILDS: { fork: string | null; major: number; minor: number; file: string }[] = [
  { fork: 'momentum', major: 87, minor: 1, file: 'assets/flipper/mayhem_tpp-mntm.fap' },
  { fork: 'unleashed', major: 88, minor: 39, file: 'assets/flipper/mayhem_tpp-unlsh.fap' },
  { fork: null, major: 88, minor: 2, file: 'assets/flipper/mayhem_tpp-ofw.fap' },
];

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
    fork: kv.get('firmware_origin_fork') ?? '',
    apiMajor: Number(kv.get('firmware_api_major')) || 0,
    apiMinor: Number(kv.get('firmware_api_minor')) || 0,
  };
}

/** One received frame, kept for save and Analyze: signed microseconds, a mark first. */
/** [fsk] and [shiftHz] are the preset it was heard on, so Analyze and a saved .sub read it as FM when it was. */
export interface FlipperCapture { pulses: number[]; hz: number; at: number; fsk: boolean; shiftHz: number }

// ---- one Flipper per page -------------------------------------------------------------------------------------------
// Web Serial lets one owner hold a port, so the Flipper Zero app and ProtoPirate share this link. ProtoPirate registers
// a decoder factory: every listen, wherever it was started, streams into a fresh set of ProtoPirate's own decoders.
let shared: FlipperLink | null = null;
/** A decode for the Flipper's screen: the make's 24-unit SVG badge (or null), the make, two detail lines, a log line. */
export interface FlipperCard { logo: string | null; title: string; line2: string; line3: string; log: string }
type DecoderFactory = (fsk: () => boolean, onHit: (card: FlipperCard) => void, slope: () => boolean) => (us: number) => void;
let decoderFactory: DecoderFactory | null = null;
const watchers = new Set<() => void>();
function notify(): void { for (const w of watchers) { try { w(); } catch { /* one view's error never stops the rest */ } } }

export function flipperLink(): FlipperLink | null { return shared; }
/** Called on connect, disconnect, status and each new capture. Returns the unsubscribe. */
export function onFlipperChange(fn: () => void): () => void { watchers.add(fn); return () => { watchers.delete(fn); }; }
export function setFlipperDecoder(make: DecoderFactory): void { decoderFactory = make; }

// The band the Flipper listens on whenever it is connected (owner: if connected it should just work), kept for next time.
const HZ_KEY = 'mm-flipper-hz';
let flipHz = (() => { try { return Number(localStorage.getItem(HZ_KEY)) || 433_920_000; } catch { return 433_920_000; } })();
export function flipperHz(): number { return flipHz; }

const PRESET_KEY = 'mm-flipper-preset';
let flipPreset = (() => { try { return presetOf(localStorage.getItem(PRESET_KEY)); } catch { return presetOf(null); } })();
export function flipperPreset(): FlipperPreset { return flipPreset; }

/** Receive with [p] from now on (AM 270 and FM need Mayhem TPP), and remember it. */
/**
 * AUTO (the default): one CC1101 hears AM or FM, never both, where an SDR hears both at once. So AUTO takes turns,
 * 1.5 s on AM 650 then on FM 47.6 (the two presets ProtoPirate's Flipper app receives every car with), and stays on
 * whichever one just decoded for 20 s: a key decodes on its own modulation without anyone having to know it (the
 * Land Rover keys are FM, most remotes AM). The Android twin is FlipperZero.auto.
 */
const AUTO_KEY = 'mm-flipper-auto';
let flipAuto = (() => { try { return localStorage.getItem(AUTO_KEY) !== '0'; } catch { return true; } })();
let autoTimer = 0;
export function flipperAuto(): boolean { return flipAuto; }
export async function setFlipperAuto(on: boolean): Promise<void> {
  if (on !== flipAuto) console.info(`flipper: modulation ${on ? 'AUTO (AM 650 and FM 47.6 in turn, holds on a decode)' : 'manual'}`);
  flipAuto = on;
  try { localStorage.setItem(AUTO_KEY, on ? '1' : '0'); } catch { /* no storage */ }
  notify();
  if (!on) await shared?.setPreset(flipPreset);
}
function runAuto(l: FlipperLink): void {
  clearInterval(autoTimer);
  const turns = [FLIPPER_PRESETS[1], FLIPPER_PRESETS[3]];
  let i = 0;
  autoTimer = window.setInterval(() => {
    if (shared !== l) { clearInterval(autoTimer); return; }
    if (!flipAuto || !l.companion || !l.listening) return;
    if (Date.now() - l.lastDecode < 20_000) return;   // stay where it decoded
    i = (i + 1) % turns.length;
    void l.setPreset(turns[i], true);
  }, 1500);
}

/** Receive with [p] from now on, and remember it. Turns AUTO off. */
export async function setFlipperPreset(p: FlipperPreset): Promise<void> {
  if (flipAuto) { flipAuto = false; try { localStorage.setItem(AUTO_KEY, '0'); } catch { /* no storage */ } }
  flipPreset = p;
  try { localStorage.setItem(PRESET_KEY, p.wire); } catch { /* no storage */ }
  notify();
  await shared?.setPreset(p);
}

/** Listen on [hz] from now on, and remember it. */
export async function tuneFlipper(hz: number): Promise<void> {
  flipHz = hz;
  try { localStorage.setItem(HZ_KEY, String(hz)); } catch { /* no storage */ }
  notify();
  await shared?.startRx(hz);
}

/** Pick the Flipper's port (or use one already granted) and open its CLI; connected means receiving. */
export async function connectFlipper(given?: SerialPort): Promise<FlipperLink> {
  if (shared) return shared;
  const l = new FlipperLink();
  try { await l.connect(given); } catch (e) { await l.close(); throw e; }
  shared = l; notify();
  void (async () => {
    // the Mayhem TPP companion (FM presets, RSSI, decodes on the Flipper's screen); AM via rx_raw without it
    await l.prepareCompanion();
    await l.setPreset(flipAuto ? FLIPPER_PRESETS[1] : flipPreset);
    runAuto(l);
    await l.startRx(flipHz);
  })();
  return l;
}

/**
 * On load: a Flipper this browser was already allowed to open reconnects with no picker and starts receiving, and an
 * unplug drops the link. Quiet when there is none.
 */
export function autoConnectFlipper(): void {
  if (!('serial' in navigator)) return;
  type Ser = EventTarget & { getPorts(): Promise<SerialPort[]> };
  const serial = (navigator as Navigator & { serial: Ser }).serial;
  const isFlipper = (p: SerialPort) => { const i = p.getInfo(); return i.usbVendorId === FLIPPER_VID && i.usbProductId === FLIPPER_PID; };
  const tryPorts = async () => {
    if (shared) return;
    const port = (await serial.getPorts()).find(isFlipper);
    if (port) { try { await connectFlipper(port); } catch { /* busy (qFlipper) or gone: the app's CONNECT still works */ } }
  };
  serial.addEventListener('connect', () => void tryPorts());
  serial.addEventListener('disconnect', (e: Event) => {
    const p = (e as Event & { target: SerialPort }).target;
    if (shared && isFlipper(p)) void disconnectFlipper();
  });
  void tryPorts();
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
  /** Bursts heard since connecting, decoded or not, so a screen can show the radio is hearing something. */
  heard = 0;
  /** The Mayhem TPP app is running on the Flipper: FM presets, RSSI and decodes on its screen. */
  companion = false;
  /** Why the companion is not running, or what it is doing (installing, starting). */
  companionNote = 'Checking the Flipper';
  /** The CC1101's RSSI in dBm while the companion receives, newest last (a short trace), empty on the stock path. */
  rssi: number[] = [];
  preset: FlipperPreset = FLIPPER_PRESETS[1];
  /** The Flipper's own screen, 128x64 in u8g2 pages (byte x + 128*(y/8), bit y%8), from the companion. */
  screen: Uint8Array | null = null;
  /** When ProtoPirate last read a remote off this Flipper (ms), so AUTO can stay on the modulation that worked. */
  lastDecode = 0;
  private burstLogs = 0;
  private burstSec = 0;

  get listening(): boolean { return this.rx !== null; }

  private setStatus(s: string): void { this.status = s; notify(); }

  /** Open the Flipper's CLI: [given] is a port the browser already granted, else the picker opens. */
  async connect(given?: SerialPort): Promise<void> {
    if (!('serial' in navigator)) throw new Error('This browser has no Web Serial. Use Chrome or Edge on a computer, or Chrome on Android.');
    const serial = (navigator as Navigator & { serial: { requestPort(opts?: unknown): Promise<SerialPort> } }).serial;
    this.port = given ?? await serial.requestPort({ filters: [{ usbVendorId: FLIPPER_VID, usbProductId: FLIPPER_PID }] });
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

  /** Run one CLI command and return what it printed before the prompt came back (empty on a timeout). */
  private async run(cmd: string, ms = 3000): Promise<string> {
    this.text = '';
    await this.write(`${cmd}\r`);
    const end = Date.now() + ms;
    while (Date.now() < end) {
      const p = this.text.lastIndexOf('>:');
      if (p > cmd.length) return this.text.slice(0, p).replace(ANSI, '');
      await new Promise(r => setTimeout(r, 30));
    }
    return '';
  }

  private note(s: string): void { this.companionNote = s; notify(); }

  private async tppInfo(): Promise<boolean> { return (await this.run('tpp info', 1500)).includes(`TPP mayhem_tpp ${TPP_VERSION}`); }

  /** The bundled build for this Flipper's firmware, or null with the reason in [companionNote]. */
  private pickBuild(i: FlipperInfo): string | null {
    const official = !KNOWN_FORK.test(i.fork);
    const b = TPP_BUILDS.find(x => x.major === i.apiMajor && (x.fork === null ? official : i.fork.toLowerCase().includes(x.fork)));
    if (!b) {
      this.note(`No Mayhem TPP build for ${i.fork || 'this firmware'} API ${i.apiMajor}.${i.apiMinor}. Update the Flipper to the latest Momentum, Unleashed or official firmware for FM (2-FSK) keys. Listening AM only.`);
      return null;
    }
    if (i.apiMinor < b.minor) {
      this.note(`Update the Flipper's firmware for FM (2-FSK) keys, Mayhem TPP needs API ${b.major}.${b.minor} and this Flipper has ${i.apiMajor}.${i.apiMinor}. Listening AM only.`);
      return null;
    }
    return b.file;
  }

  /**
   * Make sure Mayhem TPP is running: already open is fine, else install the matching build (skipped when the copy on
   * the SD card has the same md5) and open it. False leaves the stock rx_raw path; [companionNote] says why.
   */
  async prepareCompanion(): Promise<boolean> {
    const ok = () => { this.companion = true; this.companionNote = ''; notify(); return true; };
    if (await this.tppInfo()) return ok();
    const i = this.info; if (!i) return false;
    const file = this.pickBuild(i); if (!file) return false;
    let bytes: Uint8Array;
    try { const r = await fetch(file, { cache: 'no-cache' }); if (!r.ok) throw new Error(String(r.status)); bytes = new Uint8Array(await r.arrayBuffer()); }
    catch { this.note('Could not load Mayhem TPP from this site. Listening AM only.'); return false; }
    const md5 = md5Hex(bytes);
    // an open Flipper app can block storage and always blocks ours from opening: close it first (as Flipper's runfap does)
    await this.run('loader close', 2000);
    const hashOf = async () => (await this.run(`storage md5 "${FAP_PATH}"`)).split(/\r?\n/).map(s => s.trim()).find(s => /^[0-9a-f]{32}$/.test(s));
    if ((await hashOf()) !== md5) {
      this.note('Installing Mayhem TPP on the Flipper');
      await this.run(`storage mkdir "${FAP_DIR}"`);
      await this.run(`storage remove "${FAP_PATH}"`);
      for (let off = 0; off < bytes.length; off += CHUNK) {
        const n = Math.min(CHUNK, bytes.length - off);
        this.text = '';
        await this.write(`storage write_chunk "${FAP_PATH}" ${n}\r`);
        if (!(await this.waitFor('Ready', 3000)) || this.text.includes('Storage error')) {
          const why = this.text.replace(ANSI, '').split(/\r?\n/).map(s => s.trim()).filter(s => s && !s.includes('>:')).pop() ?? '';
          await this.write('\x03');
          this.note(`Could not write Mayhem TPP to the Flipper's SD card${why ? `: ${why.slice(0, 100)}` : ''}. Listening AM only.`);
          return false;
        }
        this.text = '';
        await this.writer?.write(bytes.subarray(off, off + n));
        if (!(await this.waitFor('>:', 8000))) { this.note('The Flipper stopped answering while installing Mayhem TPP. Listening AM only.'); return false; }
      }
      if ((await hashOf()) !== md5) { this.note('Mayhem TPP did not copy cleanly to the Flipper (md5 mismatch). Listening AM only.'); return false; }
    }
    this.note('Starting Mayhem TPP on the Flipper');
    const opened = await this.run(`loader open "${FAP_PATH}"`, 4000);
    for (let t = 0; t < 10; t++) {   // it registers `tpp` as it opens
      if (await this.tppInfo()) return ok();
      await new Promise(r => setTimeout(r, 300));
    }
    const why = opened.split(/\r?\n/).map(s => s.trim()).filter(s => s && !s.startsWith('loader')).pop() ?? '';
    console.warn(`flipper: Mayhem TPP did not start: ${why || '(no reply)'}`);
    this.note(`Mayhem TPP did not start on the Flipper${why ? `, it said: ${why.slice(0, 100)}` : ''}. Close any open Flipper app and replug. Listening AM only.`);
    return false;
  }

  /** Pick the receive preset; AM 270 and FM need the companion. A running listen retunes in place. */
  async setPreset(p: FlipperPreset, quiet = false): Promise<void> {
    if (p.wire !== 'ook650' && !this.companion) return;
    if (this.preset.wire !== p.wire && !quiet) console.info(`flipper: modulation ${p.label} (${p.wire})`);
    this.preset = p; notify();
    if (this.rx && this.companion) await this.write(`p ${p.wire}\r`);
  }

  /** Put a line on the Flipper's screen (the companion's banner), e.g. what ProtoPirate just decoded. */
  /** Put a decode on the Flipper's screen as a card: the make's badge (24x24 XBM drawn here), the make, two lines. */
  showCard(c: FlipperCard): void {
    this.lastDecode = Date.now();
    console.info(`flipper: on ${this.preset.label}, ${c.log} at ${(this.rxHz / 1e6).toFixed(3)} MHz`);
    if (!this.companion || !this.rx) return;
    const clean = (t: string, n: number) => t.replace(/[\r\n|\x03]/g, ' ').slice(0, n);
    const badge = c.logo ? logoXbm(c.logo) : '';
    void this.write(`d ${badge}|${clean(c.title, 20)}|${clean(c.line2, 30)}|${clean(c.line3, 30)}\r`);
  }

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
    if (this.rx && this.companion) {   // the companion retunes in place, no stop and restart
      this.rxHz = hz; await this.write(`f ${Math.round(hz)}\r`);
      this.setStatus(`Listening on ${(hz / 1e6).toFixed(3)} MHz`); return;
    }
    if (this.rx) await this.stopRx();
    this.rxHz = hz;
    const comp = this.companion;
    // every interval goes to ProtoPirate's own decoders (a fresh set per listen), frames to the capture list
    const feed = decoderFactory?.(() => comp && this.preset.fsk, card => this.showCard(card), () => comp && !!this.preset.slope) ?? null;
    this.rx = new FlipperRaw(p => {
      this.captures.unshift({ pulses: p, hz: this.rxHz, at: Date.now(), fsk: this.preset.fsk, shiftHz: this.preset.shiftHz });
      if (this.captures.length > 40) this.captures.pop();
      this.heard++;
      // every burst into the console, at most 3 a second so a noisy band cannot bury the rest
      const sec = Math.floor(Date.now() / 1000);
      if (sec !== this.burstSec) { this.burstSec = sec; this.burstLogs = 0; }
      if (++this.burstLogs <= 3) console.info(`flipper: burst ${p.length} pulses at ${(this.rxHz / 1e6).toFixed(3)} MHz ${this.preset.wire}${this.rssi.length ? `, ${this.rssi[this.rssi.length - 1]} dBm` : ''}`);
      notify();
    }, us => feed?.(us), dbm => { this.rssi.push(dbm); if (this.rssi.length > 90) this.rssi.shift(); notify(); }, fb => { this.screen = fb; notify(); });
    const cmd = comp ? `tpp rx ${Math.round(hz)} ${this.preset.wire}` : `subghz rx_raw ${Math.round(hz)}`;
    this.text = '';
    await this.write(`${cmd}\r\n`);
    // Started = the "Listening" line in any wording or case, or the first signed interval (a fork with no banner).
    // Back at the prompt first, or 2.5 s of nothing, is a refusal or a CLI without rx_raw.
    const end = Date.now() + 2500;
    let started = false;
    while (Date.now() < end) {
      if (/listening/i.test(this.text) || /(^|\s)[+-]\d{2,}(\s|$)/.test(this.text)) { started = true; break; }
      if (this.text.indexOf('>:', cmd.length + 2) >= 0) break;
      await new Promise(r => setTimeout(r, 40));
    }
    if (!started) {
      this.rx = null;
      const reply = this.text.replace(ANSI, '').split(/\r?\n/).map(s => s.trim()).filter(s => s && !s.startsWith(cmd) && s !== '>:');
      console.warn(`flipper: ${cmd} did not start on ${this.info?.firmware || 'unknown firmware'}, reply: ${reply.join(' | ').slice(0, 400) || '(nothing)'}`);
      await this.write('\x03');   // leave the CLI clean for the next try
      const why = reply[reply.length - 1] ?? '';
      this.setStatus(why ? `The Flipper did not start listening on ${(hz / 1e6).toFixed(3)} MHz, it said: ${why.slice(0, 120)}`
        : `The Flipper did not start listening on ${(hz / 1e6).toFixed(3)} MHz and said nothing. Tap a band to try again.`);
      return;
    }
    // No squelch, like the Flipper's own Sub-GHz app: the decoders see every edge, and a frame is never cut short
    // when the RSSI dips mid-press. (The companion's FM default was -88 dBm.)
    if (comp) await this.write('g -127\r');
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
    this.rssi = [];
    this.setStatus('Receive stopped');
  }

  async close(): Promise<void> {
    try { await this.stopRx(); } catch { /* going away */ }
    // close the companion too, so the next connect starts it fresh instead of finding it mid-state
    if (this.companion) {
      try { await new Promise(r => setTimeout(r, 150)); await this.write('tpp quit\r\n'); await new Promise(r => setTimeout(r, 150)); } catch { /* going away */ }
    }
    this.closed = true;
    try { await this.reader?.cancel(); } catch { /* ignore */ }
    try { this.writer?.releaseLock(); } catch { /* ignore */ }
    try { await this.port?.close(); } catch { /* ignore */ }
    this.port = null;
  }
}

/** MD5 of [b] as lowercase hex, to compare with `storage md5` (RFC 1321; small and only used on the 15 KB companion). */
export function md5Hex(b: Uint8Array): string {
  const K = new Int32Array(64), S = [7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21];
  for (let i = 0; i < 64; i++) K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 2 ** 32) | 0;
  const len = b.length, n = ((len + 8) >> 6) + 1, w = new Int32Array(n * 16);
  for (let i = 0; i < len; i++) w[i >> 2] |= b[i] << ((i % 4) * 8);
  w[len >> 2] |= 0x80 << ((len % 4) * 8);
  w[n * 16 - 2] = (len * 8) | 0; w[n * 16 - 1] = Math.floor(len / 0x20000000);
  let a0 = 0x67452301, b0 = 0xefcdab89 | 0, c0 = 0x98badcfe | 0, d0 = 0x10325476;
  for (let j = 0; j < n * 16; j += 16) {
    let A = a0, B = b0, C = c0, D = d0;
    for (let i = 0; i < 64; i++) {
      let F: number, g: number;
      if (i < 16) { F = (B & C) | (~B & D); g = i; }
      else if (i < 32) { F = (D & B) | (~D & C); g = (5 * i + 1) % 16; }
      else if (i < 48) { F = B ^ C ^ D; g = (3 * i + 5) % 16; }
      else { F = C ^ (B | ~D); g = (7 * i) % 16; }
      const s = S[(i >> 4) * 4 + (i % 4)];
      const x = (A + F + K[i] + w[j + g]) | 0;
      A = D; D = C; C = B; B = (B + ((x << s) | (x >>> (32 - s)))) | 0;
    }
    a0 = (a0 + A) | 0; b0 = (b0 + B) | 0; c0 = (c0 + C) | 0; d0 = (d0 + D) | 0;
  }
  return [a0, b0, c0, d0].map(v => Array.from({ length: 4 }, (_, k) => ((v >>> (k * 8)) & 255).toString(16).padStart(2, '0')).join('')).join('');
}

/** A brand's 24-unit SVG path as a 24x24 1-bit XBM (rows of 3 bytes, low bit leftmost), base64; '' without a canvas. */
export function logoXbm(path: string): string {
  try {
    const cv = document.createElement('canvas'); cv.width = 24; cv.height = 24;
    const g = cv.getContext('2d'); if (!g) return '';
    g.fillStyle = '#000'; g.fill(new Path2D(path));
    const a = g.getImageData(0, 0, 24, 24).data;
    const out = new Uint8Array(72);
    for (let y = 0; y < 24; y++) for (let x = 0; x < 24; x++) if (a[(y * 24 + x) * 4 + 3] > 110) out[y * 3 + (x >> 3)] |= 1 << (x & 7);
    return btoa(String.fromCharCode(...out));
  } catch { return ''; }
}
