/**
 * A recording opened in the Analyzer, read a window at a time so a file of any size is never loaded whole.
 *
 * What it holds is worked out from, in order: its header or metadata (WAV, SigMF), its extension, and its bytes
 * (see sniffFormat), and the person can override any of it. The rate and center come from the header or metadata,
 * then the file name (rateFromName, freqFromName), else the last rate the person used: shown as a guess, never
 * silently. A sound recording (mono WAV, a two-channel WAV marked as sound, a real SigMF datatype, or anything the
 * browser decoded: MP3, OGG, FLAC, M4A) is read as its analytic signal (see audio.ts).
 *
 * Every reader hands out interleaved I, Q floats at full scale 1.0. The byte gain the capture uses (`gain`) puts
 * the file's peak on 127: for 8-bit files it is exactly 128 (they are copied across unscaled, as before).
 *
 * Twin of core/analyzer/Source.kt and Source.swift.
 */

import { analytic, HILBERT_DELAY, INTERP_HALF, upFactor, upsample } from './audio.js';
import { decodeF, decodeI8, decodeValues, formatFromName, gainForPeak, kindFromName, parseSigmfMeta, parseWav, peakOf, sampleBytes, sniffFormat, tarEntries, valueBytes, vagueName, type Annotation, type IqFormat } from './formats.js';
import { freqFromName, rateFromName } from './files.js';

export type From = 'header' | 'meta' | 'name' | 'sniff' | 'user' | 'guess' | 'none';

/** What the person has set by hand for a file (anything left out is worked out). */
export interface OpenOpts {
  fmt?: IqFormat;
  rate?: number;
  centerHz?: number;
  /** Read a two-channel WAV as sound rather than I/Q. */
  wavAudio?: boolean;
  /** The rate to assume when nothing says (the last one the person used); 2 Msps if unset. */
  guessRate?: number;
}

export interface SourceInfo {
  name: string;
  kind: 'iq' | 'audio';
  fmt: IqFormat; fmtFrom: From; fmtWhy: string; sure: boolean;
  rate: number; rateFrom: From;
  centerHz: number; centerFrom: From;
  nSamples: number;
  annotations: Annotation[];
  /** The largest |I| or |Q| (sound: |x|), full scale 1.0; measured on up to 64 spread windows of a big file. */
  peak: number;
  /** What it was opened from: 'WAV', 'SigMF', 'sound', or the layout. */
  container: string;
}

/** A byte range reader: a File or Blob, or anything else that can hand out [a, b). */
export type ByteReader = (a: number, b: number) => Promise<Uint8Array>;
export const blobReader = (b: Blob): ByteReader => async (a, e) => new Uint8Array(await b.slice(a, e).arrayBuffer());

/** cos, sin of 2 pi p / 5, p = 0..4. */
const ROT5 = Float64Array.from({ length: 10 }, (_, i) => (i & 1 ? Math.sin : Math.cos)(2 * Math.PI * (i >> 1) / 5));

export class Source {
  info: SourceInfo;
  /** Where the samples start in the file, and how a sample is laid out there. */
  private readonly offset: number;
  private readonly swap: boolean;
  private readonly channels: number;
  /** A sound recording decoded whole by the browser (MP3 and the like). */
  private readonly pcm: Float32Array | null;

  constructor(info: SourceInfo, private readonly read: ByteReader | null, o: { offset?: number; swap?: boolean; channels?: number; pcm?: Float32Array }) {
    this.info = info; this.offset = o.offset ?? 0; this.swap = !!o.swap; this.channels = o.channels ?? 2; this.pcm = o.pcm ?? null;
  }

  /** The gain from full scale 1.0 to the capture's bytes: 128 for 8-bit I/Q (unscaled), else 127 over the peak. */
  get gain(): number { return this.info.kind === 'iq' && (this.info.fmt === 'cu8' || this.info.fmt === 'cs8') ? 128 : gainForPeak(this.info.peak); }

  private measured = 0;
  /**
   * The recording's real peak, for setting a sound level (CONVERT to AUDIO AM). `info.peak` is 1 for 8-bit I/Q,
   * which is never scaled for the capture; here it is measured as for the other layouts (whole, or 64 spread windows
   * of a big file), once.
   */
  async levelPeak(): Promise<number> {
    const i = this.info;
    if (!(i.kind === 'iq' && (i.fmt === 'cu8' || i.fmt === 'cs8')) || !this.read) return i.peak;
    if (!this.measured) this.measured = Math.max(1e-9, await measurePeak(this.read, this.offset, i.nSamples * sampleBytes(i.fmt), i.fmt, this.swap));
    return this.measured;
  }

  /** One channel of a sound recording, samples [a, b), zero outside the recording. */
  async readReal(a: number, b: number): Promise<Float32Array> {
    const out = new Float32Array(b - a), n = this.info.nSamples;
    const a0 = Math.max(0, a), b0 = Math.min(n, b);
    if (b0 <= a0) return out;
    if (this.pcm) { out.set(this.pcm.subarray(a0, b0), a0 - a); return out; }
    const vb = valueBytes(this.info.fmt), ch = this.channels;
    const bytes = await this.read!(this.offset + a0 * vb * ch, this.offset + b0 * vb * ch);
    const v = decodeValues(bytes, this.info.fmt, this.swap);
    for (let i = 0; i < b0 - a0; i++) out[a0 - a + i] = v[i * ch];
    return out;
  }

  /** Samples [start, start + count) as interleaved I, Q floats (sound: its analytic signal), zero past the end. */
  async readF(start: number, count: number): Promise<Float32Array> {
    if (this.info.kind === 'audio') {
      const m = HILBERT_DELAY, real = await this.readReal(start - m, start + count + m);
      return analytic(real, m, count);
    }
    const n = this.info.nSamples, a = Math.max(0, Math.min(n, start)), b = Math.max(a, Math.min(n, start + count));
    const sb = sampleBytes(this.info.fmt);
    const out = new Float32Array(2 * count);
    if (b > a) out.set(decodeF(await this.read!(this.offset + a * sb, this.offset + b * sb), this.info.fmt, this.swap), 2 * (a - start));
    return out;
  }

  /**
   * How many times a recording is upsampled for the capture, whose finder needs about 250 kHz to see a burst: sound
   * always (see upFactor), I/Q only below 125 kHz (narrow recordings); and the rate the capture reads at.
   */
  get up(): number { return this.info.kind === 'audio' || this.info.rate < 125_000 ? upFactor(this.info.rate) : 1; }
  /** Whether the capture reads this recording upsampled and moved up (sound, or narrow I/Q), rather than as it is. */
  get lifted(): boolean { return this.info.kind === 'audio' || this.up > 1; }
  get captureRate(): number { return this.info.rate * this.up; }
  get captureSamples(): number { return this.info.nSamples * this.up; }
  /** Where zero frequency lands for the capture when lifted: a fifth of its rate up (else 0). Bursts are moved back by it. */
  get captureShift(): number { return this.lifted ? this.captureRate / 5 : 0; }

  /**
   * Samples [start, start + count) at the capture's rate as signed bytes. 8-bit I/Q is copied across exactly as
   * before; sound is its analytic signal upsampled to about 250 kHz (see audio.ts).
   */
  async readI8(start: number, count: number): Promise<Int8Array> {
    const f = this.info.fmt;
    if (this.lifted) {
      const k = this.up, a = Math.floor(start / k) - INTERP_HALF, b = Math.ceil((start + count) / k) + INTERP_HALF;
      const v = upsample(await this.readF(a, b - a), a, k, start, count), g = this.gain, out = new Int8Array(v.length);
      // moved up by a fifth of the capture rate, clear of the finder's center: the phase repeats every 5 samples
      for (let j = 0; j < count; j++) {
        const p = (start + j) % 5, c = ROT5[2 * p], sn = ROT5[2 * p + 1], I = v[2 * j], Q = v[2 * j + 1];
        const x = Math.round((I * c - Q * sn) * g), y = Math.round((I * sn + Q * c) * g);
        out[2 * j] = x > 127 ? 127 : x < -128 ? -128 : x; out[2 * j + 1] = y > 127 ? 127 : y < -128 ? -128 : y;
      }
      return out;
    }
    if (this.info.kind === 'iq' && (f === 'cu8' || f === 'cs8')) {
      const n = this.info.nSamples, a = Math.max(0, Math.min(n, start)), b = Math.max(a, Math.min(n, start + count));
      const out = new Int8Array(2 * (b - a));
      if (b > a) out.set(decodeI8(await this.read!(this.offset + a * 2, this.offset + b * 2), f, 128));
      return out;
    }
    const v = await this.readF(start, count), g = this.gain, out = new Int8Array(v.length);
    for (let i = 0; i < v.length; i++) { const x = Math.round(v[i] * g); out[i] = x > 127 ? 127 : x < -128 ? -128 : x; }
    return out;
  }
}

/** A file's first bytes, for headers and sniffing. */
const HEAD = 1 << 18;

/**
 * The peak of a recording: the whole of it when under 64 MB, else 64 windows of 64 KB spread evenly through it
 * (the first and last included). Values are |I|, |Q| (or |x| for one channel).
 */
async function measurePeak(read: ByteReader, offset: number, bytes: number, fmt: IqFormat, swap: boolean): Promise<number> {
  const vb = valueBytes(fmt);
  if (bytes <= 64 << 20) {
    let p = 0;
    for (let a = 0; a < bytes; a += 8 << 20) p = Math.max(p, peakOf(decodeValues(await read(offset + a, offset + Math.min(bytes, a + (8 << 20))), fmt, swap)));
    return p;
  }
  const win = 64 << 10, step = (bytes - win) / 63;
  let p = 0;
  for (let k = 0; k < 64; k++) {
    const a = Math.floor(k * step / vb) * vb;
    p = Math.max(p, peakOf(decodeValues(await read(offset + a, offset + a + win), fmt, swap)));
  }
  return p;
}

/** Rate and center from a file name, or the guess. */
function fromName(name: string, o: OpenOpts): { rate: number; rateFrom: From; centerHz: number; centerFrom: From } {
  const r = rateFromName(name), c = freqFromName(name);
  return {
    rate: o.rate ?? r ?? o.guessRate ?? 2_000_000, rateFrom: o.rate ? 'user' : r ? 'name' : 'guess',
    centerHz: o.centerHz ?? c ?? 0, centerFrom: o.centerHz ? 'user' : c ? 'name' : 'none',
  };
}

/** Open a raw I/Q file (any of the layouts, by extension or sniffed). */
export async function openRaw(name: string, size: number, read: ByteReader, o: OpenOpts = {}, offset = 0, length = size - offset, swap = false, fixed?: IqFormat): Promise<Source> {
  const head = await read(offset, offset + Math.min(length, HEAD));
  let fmt: IqFormat, fmtFrom: From, fmtWhy: string, sure = true;
  const byName = formatFromName(name);
  if (o.fmt) { fmt = o.fmt; fmtFrom = 'user'; fmtWhy = 'set by hand'; }
  else if (fixed) { fmt = fixed; fmtFrom = 'meta'; fmtWhy = 'from the metadata'; }
  else if (byName && !vagueName(name)) { fmt = byName; fmtFrom = 'name'; fmtWhy = `from the .${name.split('.').pop()} extension`; }
  else {
    const s = sniffFormat(head);
    // a vague name that this app has always read as unsigned (.iq .raw) stays unsigned unless the bytes plainly say otherwise
    if (byName && !s.sure) { fmt = byName; fmtFrom = 'name'; fmtWhy = `from the .${name.split('.').pop()} extension (the bytes did not say otherwise)`; sure = false; }
    else { fmt = s.fmt; fmtFrom = 'sniff'; fmtWhy = s.why; sure = s.sure; }
  }
  const nm = fromName(name, o);
  const nSamples = Math.floor(length / sampleBytes(fmt));
  const peak = fmt === 'cu8' || fmt === 'cs8' ? 1 : await measurePeak(read, offset, nSamples * sampleBytes(fmt), fmt, swap);
  return new Source({ name, kind: 'iq', fmt, fmtFrom, fmtWhy, sure, ...nm, nSamples, annotations: [], peak, container: fmt }, read, { offset, swap });
}

/** Open a WAV: two channels as I/Q (unless marked as sound), one as sound. */
export async function openWav(name: string, size: number, read: ByteReader, o: OpenOpts = {}): Promise<Source | null> {
  const w = parseWav(await read(0, Math.min(size, HEAD)), size);
  if (!w) return null;
  const audio = w.channels !== 2 || !!o.wavAudio;
  const vb = valueBytes(w.fmt), frames = Math.floor(w.dataBytes / (vb * w.channels));
  const centerName = freqFromName(name);
  const info: SourceInfo = {
    name, kind: audio ? 'audio' : 'iq', fmt: o.fmt ?? w.fmt, fmtFrom: o.fmt ? 'user' : 'header', fmtWhy: `WAV ${w.float ? 'float' : 'integer'} ${w.bits}-bit, ${w.channels} channel${w.channels === 1 ? '' : 's'}`, sure: true,
    rate: o.rate ?? w.rate, rateFrom: o.rate ? 'user' : 'header',
    centerHz: o.centerHz ?? w.centerHz ?? centerName ?? 0, centerFrom: o.centerHz ? 'user' : w.centerHz ? 'header' : centerName ? 'name' : 'none',
    nSamples: frames, annotations: [], peak: 1, container: audio ? 'WAV sound' : 'WAV I/Q',
  };
  // the peak: of the I/Q, or of the left channel
  info.peak = await measurePeak(read, w.dataOffset, frames * vb * w.channels, info.fmt, false);
  return new Source(info, read, { offset: w.dataOffset, channels: w.channels });
}

/** Open a SigMF recording: its metadata and its data file (or both inside a `.sigmf` archive). */
export async function openSigmf(metaText: string, dataName: string, dataSize: number, read: ByteReader, o: OpenOpts = {}, dataOffset = 0): Promise<Source | string> {
  const m = parseSigmfMeta(metaText);
  if (!m) return 'the .sigmf-meta is not valid JSON';
  if (!m.fmt) return `datatype ${m.datatype || '(none)'} is not one this reads`;
  const nm = fromName(dataName, o);
  const rate = o.rate ?? m.rate ?? nm.rate, centerHz = o.centerHz ?? m.centerHz ?? nm.centerHz;
  const base = { rate, rateFrom: (o.rate ? 'user' : m.rate ? 'meta' : nm.rateFrom) as From, centerHz, centerFrom: (o.centerHz ? 'user' : m.centerHz ? 'meta' : nm.centerFrom) as From };
  const fmt = o.fmt ?? m.fmt;
  if (m.real) {
    const vb = valueBytes(fmt), n = Math.floor(dataSize / vb);
    const peak = await measurePeak(read, dataOffset, n * vb, fmt, m.swap);
    return new Source({ name: dataName, kind: 'audio', fmt, fmtFrom: o.fmt ? 'user' : 'meta', fmtWhy: `SigMF ${m.datatype}`, sure: true, ...base, nSamples: n, annotations: m.annotations, peak, container: 'SigMF sound' }, read, { offset: dataOffset, swap: m.swap, channels: 1 });
  }
  const s = await openRaw(dataName, dataOffset + dataSize, read, { ...o, fmt }, dataOffset, dataSize, m.swap, fmt);
  s.info = { ...s.info, ...base, fmtFrom: o.fmt ? 'user' : 'meta', fmtWhy: `SigMF ${m.datatype}`, annotations: m.annotations, container: 'SigMF' };
  return s;
}

/** A `.sigmf` archive: its first .sigmf-meta and the .sigmf-data beside it. */
export async function openSigmfArchive(name: string, size: number, read: ByteReader, o: OpenOpts = {}): Promise<Source | string> {
  const ents = await tarEntries(read, size);
  const meta = ents.find(e => e.name.endsWith('.sigmf-meta'));
  if (!meta) return 'no .sigmf-meta inside the archive';
  const base = meta.name.slice(0, -'.sigmf-meta'.length);
  const data = ents.find(e => e.name === base + '.sigmf-data') ?? ents.find(e => e.name.endsWith('.sigmf-data'));
  if (!data) return 'no .sigmf-data inside the archive';
  const text = new TextDecoder().decode(await read(meta.offset, meta.offset + meta.size));
  const s = await openSigmf(text, data.name.split('/').pop() ?? name, data.size, read, o, data.offset);
  if (typeof s !== 'string') s.info.name = name;
  return s;
}

/** A sound recording decoded by the browser: one channel of floats at its rate. */
export function openPcm(name: string, pcm: Float32Array, rate: number, o: OpenOpts = {}): Source {
  const c = freqFromName(name);
  return new Source({
    name, kind: 'audio', fmt: 'cf32', fmtFrom: 'header', fmtWhy: 'sound, decoded by the browser (left channel)', sure: true,
    rate, rateFrom: 'header', centerHz: o.centerHz ?? c ?? 0, centerFrom: o.centerHz ? 'user' : c ? 'name' : 'none',
    nSamples: pcm.length, annotations: [], peak: Math.max(1e-9, peakOf(pcm)), container: 'sound',
  }, null, { pcm });
}

/** Open whatever a file is, by its name (and header). `companions` are the other files picked with it (a SigMF pair). */
export async function openFile(f: { name: string; size: number; read: ByteReader }, o: OpenOpts = {}, companions: { name: string; size: number; read: ByteReader }[] = []): Promise<Source | string> {
  const kind = kindFromName(f.name);
  if (kind === 'wav') return (await openWav(f.name, f.size, f.read, o)) ?? 'not a WAV this reads (PCM 8, 16, 24, 32-bit or float)';
  if (kind === 'sigmf') return openSigmfArchive(f.name, f.size, f.read, o);
  if (kind === 'sigmf-meta' || kind === 'sigmf-data') {
    const base = f.name.replace(/\.sigmf-(meta|data)$/i, '');
    const other = companions.find(c => c.name.replace(/\.sigmf-(meta|data)$/i, '') === base && c.name !== f.name);
    if (!other) return `pick the .sigmf-${kind === 'sigmf-meta' ? 'data' : 'meta'} file with it`;
    const [meta, data] = kind === 'sigmf-meta' ? [f, other] : [other, f];
    return openSigmf(new TextDecoder().decode(await meta.read(0, meta.size)), data.name, data.size, data.read, o);
  }
  return openRaw(f.name, f.size, f.read, o);
}
