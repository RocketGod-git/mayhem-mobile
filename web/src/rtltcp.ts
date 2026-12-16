/**
 * The rtl_tcp protocol, as an RTL-SDR on another computer speaks it, with no browser in it so it can be tested alone.
 *
 * The server opens with twelve bytes: the magic "RTL0", the tuner type and the number of gain steps, each a big-endian
 * u32. Then it streams unsigned 8-bit interleaved I/Q, byte for byte what a dongle on USB hands over. The client steers
 * it with five-byte commands: one command byte and a big-endian u32 value. The same protocol the Android app speaks
 * (net/RtlTcpLink.kt); a browser cannot open a TCP socket, so here it arrives through a WebSocket bridge
 * (tools/rtl-tcp-bridge), which relays the bytes unchanged and in chunks of any size.
 */

export const RTLTCP_HEADER_LEN = 12;

export const CMD_FREQ = 0x01;
export const CMD_RATE = 0x02;
export const CMD_GAIN_MODE = 0x03;
export const CMD_GAIN = 0x04;
export const CMD_PPM = 0x05;
export const CMD_RTL_AGC = 0x08;
export const CMD_DIRECT_SAMPLING = 0x09;
export const CMD_GAIN_INDEX = 0x0d;
export const CMD_BIAS_TEE = 0x0e;

/** librtlsdr's tuner numbering, as rtl_tcp sends it. */
export const TUNERS = ['unknown', 'E4000', 'FC0012', 'FC0013', 'FC2580', 'R820T', 'R828D'];
export const tunerName = (t: number): string => TUNERS[t] ?? `tuner ${t}`;
/** The tuners that can sample HF straight off the ADC the way the USB driver does it (an R820T/R820T2). */
export const canDirectSample = (t: number): boolean => t === 5;
/** Below this the R82xx tracking filter runs out, as in the USB driver. */
export const HF_MAX_HZ = 24_000_000;

/** What the server said about its dongle. */
export interface RtlTcpInfo { tunerType: number; gainCount: number; tuner: string }

const u32 = (b: Uint8Array, at: number): number => ((b[at] << 24) >>> 0) + (b[at + 1] << 16) + (b[at + 2] << 8) + b[at + 3];

/** The header, or null when it does not start with "RTL0". */
export function parseHeader(h: Uint8Array): RtlTcpInfo | null {
  if (h.length < RTLTCP_HEADER_LEN || h[0] !== 0x52 || h[1] !== 0x54 || h[2] !== 0x4c || h[3] !== 0x30) return null;
  const tunerType = Math.min(u32(h, 4), 0x7fffffff), gainCount = Math.min(u32(h, 8), 0x7fffffff);
  return { tunerType, gainCount, tuner: tunerName(tunerType) };
}

/** One command: the command byte, then the value as a big-endian u32 (a negative ppm as two's complement). */
export function encodeCommand(cmd: number, value: number): Uint8Array {
  const v = Math.trunc(value) >>> 0;
  return new Uint8Array([cmd & 0xff, (v >>> 24) & 0xff, (v >>> 16) & 0xff, (v >>> 8) & 0xff, v & 0xff]);
}

/**
 * Turns the byte stream back into what the app expects from an RTL-SDR: the header once, then signed I/Q in buffers of
 * exactly [size] bytes, the size the USB driver reads, so every receive app sees the same thing either way. Chunks may
 * split the header, an I/Q pair or a buffer anywhere. Each buffer handed on is new, as the app transfers it to the worker.
 */
export class RtlTcpReassembler {
  info: RtlTcpInfo | null = null;
  /** The far end answered with something other than an rtl_tcp header. */
  bad = false;
  bytesIn = 0;
  private head = new Uint8Array(RTLTCP_HEADER_LEN);
  private headFill = 0;
  private buf: Uint8Array;
  private fill = 0;

  constructor(private onBuf: (buf: Int8Array) => void, readonly size = 65536) {
    this.buf = new Uint8Array(size);
  }

  /** Bytes as they came off the wire. */
  feed(chunk: Uint8Array): void {
    if (this.bad) return;
    let at = 0;
    if (!this.info) {
      const n = Math.min(RTLTCP_HEADER_LEN - this.headFill, chunk.length);
      this.head.set(chunk.subarray(0, n), this.headFill);
      this.headFill += n; at = n;
      if (this.headFill < RTLTCP_HEADER_LEN) return;
      this.info = parseHeader(this.head);
      if (!this.info) { this.bad = true; return; }
    }
    this.bytesIn += chunk.length - at;
    while (at < chunk.length) {
      const n = Math.min(this.size - this.fill, chunk.length - at);
      this.buf.set(chunk.subarray(at, at + n), this.fill);
      this.fill += n; at += n;
      if (this.fill === this.size) {
        const out = this.buf;
        // offset binary to signed, as the USB driver does: flipping the top bit maps 0 to -128 and 255 to 127
        for (let k = 0; k < out.length; k++) out[k] ^= 0x80;
        this.buf = new Uint8Array(this.size); this.fill = 0;
        this.onBuf(new Int8Array(out.buffer));
      }
    }
  }
}

/** The settings the server should be running. [gainTenthDb] below zero hands the gain to the tuner's own AGC. */
export interface RtlTcpTargets {
  freqHz: number;
  rateHz: number;
  gainTenthDb: number;
  rtlAgc: boolean;
  ppm: number;
  biasTee: boolean;
  directSamplingAllowed: boolean;
}

/**
 * What to send to bring the server to the targets: only what differs from what it was last told. Everything is sent the
 * first time, so a server left in another state by its last client is put where the app is. Mirrors RtlTcpStream on
 * Android.
 */
export class RtlTcpSettings {
  appliedFreq = 0;
  appliedRate = 0;
  private appliedGain = Number.MIN_SAFE_INTEGER;
  private appliedRtlAgc: boolean | null = null;
  private appliedPpm: number | null = null;
  private appliedBias: boolean | null = null;
  private appliedDs = -1;

  constructor(private tunerType: number) {}

  /** The commands to send now, in order. Returns [] when the server is already there. */
  pending(t: RtlTcpTargets): Uint8Array[] {
    const out: Uint8Array[] = [];
    if (t.ppm !== this.appliedPpm) { out.push(encodeCommand(CMD_PPM, t.ppm)); this.appliedPpm = t.ppm; }
    if (t.rateHz !== this.appliedRate) { out.push(encodeCommand(CMD_RATE, t.rateHz)); this.appliedRate = t.rateHz; }
    // HF on an R820T the way the USB driver reaches it: the ADC's Q branch read straight, the tuner bypassed
    const ds = canDirectSample(this.tunerType) && t.directSamplingAllowed && t.freqHz < HF_MAX_HZ ? 2 : 0;
    if (ds !== this.appliedDs) {
      // the server starts with it off, so there is nothing to say until it is wanted
      if (this.appliedDs !== -1 || ds !== 0) out.push(encodeCommand(CMD_DIRECT_SAMPLING, ds));
      this.appliedDs = ds; this.appliedFreq = 0;
    }
    if (t.freqHz !== this.appliedFreq) { out.push(encodeCommand(CMD_FREQ, Math.max(0, Math.min(0xffffffff, t.freqHz)))); this.appliedFreq = t.freqHz; }
    const g = t.gainTenthDb < 0 ? -1 : Math.round(t.gainTenthDb);
    if (g !== this.appliedGain) {
      if (g < 0) out.push(encodeCommand(CMD_GAIN_MODE, 0));
      else { if (this.appliedGain < 0) out.push(encodeCommand(CMD_GAIN_MODE, 1)); out.push(encodeCommand(CMD_GAIN, g)); }
      this.appliedGain = g;
    }
    if (t.rtlAgc !== this.appliedRtlAgc) { out.push(encodeCommand(CMD_RTL_AGC, t.rtlAgc ? 1 : 0)); this.appliedRtlAgc = t.rtlAgc; }
    if (t.biasTee !== this.appliedBias) {
      // off is the server's own start, so off is only sent to turn it back off
      if (this.appliedBias !== null || t.biasTee) out.push(encodeCommand(CMD_BIAS_TEE, t.biasTee ? 1 : 0));
      this.appliedBias = t.biasTee;
    }
    return out;
  }
}

/**
 * Why a bridge address will not work from this page, or '' when it will. A page served over https may only open wss:
 * (the browser blocks ws: there), except to this computer itself, which browsers allow for local testing.
 */
export function bridgeUrlProblem(url: string, pageProtocol: string): string {
  let u: URL;
  try { u = new URL(url.trim()); } catch { return 'Not a bridge address. Type it as wss://host:port/path.'; }
  if (u.protocol !== 'wss:' && u.protocol !== 'ws:') return 'The bridge address starts with wss://.';
  const local = u.hostname === 'localhost' || u.hostname === '127.0.0.1';
  if (u.protocol === 'ws:' && pageProtocol === 'https:' && !local) return 'This page is on https, so the bridge must be wss://. Browsers block ws:// here.';
  return '';
}

/** The bridge address without its token, for the screen and the log. */
export function bridgeWhere(url: string): string {
  try { return new URL(url.trim()).host; } catch { return url; }
}

/**
 * Why the link to the bridge ended, in one line for the screen. A browser hides why a WebSocket could not open (a
 * refused connection, a wrong path, a refused origin and an untrusted certificate all look the same), so that case can
 * only point at the usual causes. Once open, the bridge says why it closed.
 */
export const UNREACHABLE = 'Could not reach the bridge. Check the URL and that its certificate is trusted.';
/** Chromium asks before a public page may reach a private address, and a refusal looks like any other failed connect. */
export function localNetworkNote(state: string): string {
  return state === 'denied' ? ' The browser is blocking this page from your local network. Allow it in the site settings.'
    : state === 'prompt' ? ' If the browser asks to reach devices on your network, choose Allow.' : '';
}
export function closeMessage(code: number, reason: string, opened: boolean, gotHeader: boolean): string {
  if (!opened) return UNREACHABLE;
  if (reason) return `The bridge closed the link: ${reason}.`;
  if (!gotHeader) return 'The bridge answered, but no rtl_tcp server did. Check that rtl_tcp is running.';
  return code === 1000 ? 'The bridge closed the link.' : 'Lost the link to the bridge.';
}
