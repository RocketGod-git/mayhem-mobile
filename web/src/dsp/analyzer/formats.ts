/**
 * Recording formats: every common way a radio's I/Q is written to disk, read and written here, plus the WAV and
 * SigMF containers around them and the guess at what a bare file holds.
 *
 * Inside the Analyzer every sample is a signed byte pair (I, Q), as the radio delivers it. A file in any other
 * layout is decoded to floats first (full scale = 1.0: an 8-bit value v reads as v/128, a 16-bit one as v/32768)
 * and then scaled into bytes by the file's measured peak, so a quiet 16-bit or float recording uses the whole
 * byte range instead of a few of its steps. The 8-bit layouts are copied straight across, unscaled, exactly as
 * before. Writing goes the other way: floats out in the chosen layout.
 *
 * Twin of core/analyzer/Formats.kt and Formats.swift.
 */

/**
 * A sample layout, every one interleaved I then Q, little-endian:
 *  cu8 unsigned bytes (offset 128), cs8 signed bytes, cs16 / cu16 16-bit, cs24 / cs32 integer (WAV only, read),
 *  cf32 / cf64 IEEE floats.
 */
export type IqFormat = 'cu8' | 'cs8' | 'cs16' | 'cu16' | 'cs24' | 'cs32' | 'cf32' | 'cf64';
/** The layouts a raw file can be written in. */
export const RAW_FORMATS: IqFormat[] = ['cu8', 'cs8', 'cs16', 'cu16', 'cf32', 'cf64'];
export const FORMAT_LABEL: Record<IqFormat, string> = {
  cu8: 'unsigned 8-bit', cs8: 'signed 8-bit', cs16: 'signed 16-bit', cu16: 'unsigned 16-bit',
  cs24: 'signed 24-bit', cs32: 'signed 32-bit', cf32: '32-bit float', cf64: '64-bit float',
};

/** Bytes per value (one of I or Q). */
export const valueBytes = (f: IqFormat): number => ({ cu8: 1, cs8: 1, cs16: 2, cu16: 2, cs24: 3, cs32: 4, cf32: 4, cf64: 8 }[f]);
/** Bytes per complex sample (I and Q). */
export const sampleBytes = (f: IqFormat): number => 2 * valueBytes(f);

/** What a file name says it holds. */
export type FileKind = 'iq' | 'wav' | 'sigmf-meta' | 'sigmf-data' | 'sigmf' | 'audio' | 'sub' | 'session' | 'unknown';

/** The kind of file a name is, from its extension alone. */
export function kindFromName(name: string): FileKind {
  const n = name.toLowerCase();
  if (n.endsWith('.sub')) return 'sub';
  if (n.endsWith('.mmanalyzer')) return 'session';
  if (n.endsWith('.sigmf-meta')) return 'sigmf-meta';
  if (n.endsWith('.sigmf-data')) return 'sigmf-data';
  if (n.endsWith('.sigmf')) return 'sigmf';
  if (n.endsWith('.wav') || n.endsWith('.wave')) return 'wav';
  if (/\.(mp3|ogg|oga|opus|flac|m4a|aac|webm|mp4|caf|aif|aiff)$/.test(n)) return 'audio';
  if (formatFromName(n) || /\.(raw|bin|dat|iq|cfile)$/.test(n)) return 'iq';
  return 'unknown';
}

/**
 * The layout a file's extension names, or null when it names none (or only a vague one: .raw .bin .dat, which are
 * sniffed). `.iq` is unsigned 8-bit, as this app has always read it (but it is sniffed too, see `vagueName`).
 * URH's names count samples in bits per complex sample: `.complex16u` is two unsigned bytes, `.complex32s` two
 * signed 16-bit values, `.complex` two 32-bit floats.
 */
export function formatFromName(name: string): IqFormat | null {
  const n = name.toLowerCase();
  if (/\.(cu8|u8|complex16u|iq|raw)$/.test(n)) return 'cu8';
  if (/\.(cs8|c8|s8|complex16s)$/.test(n)) return 'cs8';
  if (/\.(cs16|sc16|s16|complex32s|cs16le)$/.test(n)) return 'cs16';
  if (/\.(cu16|complex32u)$/.test(n)) return 'cu16';
  if (/\.(cf32|fc32|cfile|complex|cf32le)$/.test(n)) return 'cf32';
  if (/\.(cf64|fc64)$/.test(n)) return 'cf64';
  return null;
}

/** Whether a name's extension says little about the layout (.raw .bin .dat .iq or none): the bytes are sniffed. */
export const vagueName = (name: string): boolean => !/\.[a-z0-9]{1,12}$/i.test(name) || /\.(raw|bin|dat|iq)$/i.test(name);

/** The extension a layout is written with. */
export const FORMAT_EXT: Record<IqFormat, string> = { cu8: 'cu8', cs8: 'cs8', cs16: 'cs16', cu16: 'cu16', cs24: 'cs24', cs32: 'cs32', cf32: 'cf32', cf64: 'cf64' };

// ---- decoding --------------------------------------------------------------------------------------------------

/**
 * Bytes of a layout to floats at full scale 1.0, interleaved I, Q. `bytes` must hold whole samples (the tail of a
 * partial sample is ignored). `swap` reads big-endian values (SigMF `_be`).
 */
export function decodeF(bytes: Uint8Array, f: IqFormat, swap = false): Float32Array {
  const vb = valueBytes(f);
  return decodeValues(bytes.subarray(0, Math.floor(bytes.length / (2 * vb)) * 2 * vb), f, swap);
}

/** Bytes of a layout to floats at full scale 1.0, value by value (any count: one audio channel, or I and Q). */
export function decodeValues(bytes: Uint8Array, f: IqFormat, swap = false): Float32Array {
  const vb = valueBytes(f), n = Math.floor(bytes.length / vb);
  const out = new Float32Array(n);
  if (f === 'cu8') { for (let i = 0; i < n; i++) out[i] = (bytes[i] - 128) / 128; return out; }
  if (f === 'cs8') { for (let i = 0; i < n; i++) out[i] = ((bytes[i] << 24) >> 24) / 128; return out; }
  const dv = new DataView(bytes.buffer, bytes.byteOffset, n * vb);
  const le = !swap;
  if (f === 'cs16') for (let i = 0; i < n; i++) out[i] = dv.getInt16(2 * i, le) / 32768;
  else if (f === 'cu16') for (let i = 0; i < n; i++) out[i] = (dv.getUint16(2 * i, le) - 32768) / 32768;
  else if (f === 'cs24') for (let i = 0; i < n; i++) { const p = 3 * i; const v = le ? bytes[p] | (bytes[p + 1] << 8) | (bytes[p + 2] << 16) : bytes[p + 2] | (bytes[p + 1] << 8) | (bytes[p] << 16); out[i] = ((v << 8) >> 8) / 8388608; }
  else if (f === 'cs32') for (let i = 0; i < n; i++) out[i] = dv.getInt32(4 * i, le) / 2147483648;
  else if (f === 'cf32') for (let i = 0; i < n; i++) { const v = dv.getFloat32(4 * i, le); out[i] = Number.isFinite(v) ? v : 0; }
  else for (let i = 0; i < n; i++) { const v = dv.getFloat64(8 * i, le); out[i] = Number.isFinite(v) ? v : 0; }
  return out;
}

/**
 * Bytes of a layout to the Analyzer's signed bytes. The 8-bit layouts are copied across unscaled (as the import
 * always did); everything else goes through floats times `gain` (127 / the file's peak, see `peakOf`), rounded
 * and clipped to -128..127.
 */
export function decodeI8(bytes: Uint8Array, f: IqFormat, gain: number, swap = false): Int8Array {
  if (f === 'cu8') { const n = bytes.length & ~1, out = new Int8Array(n); for (let i = 0; i < n; i++) out[i] = bytes[i] - 128; return out; }
  if (f === 'cs8') { const n = bytes.length & ~1, out = new Int8Array(n); for (let i = 0; i < n; i++) out[i] = (bytes[i] << 24) >> 24; return out; }
  const fl = decodeF(bytes, f, swap), out = new Int8Array(fl.length);
  for (let i = 0; i < fl.length; i++) { const v = Math.round(fl[i] * gain); out[i] = v > 127 ? 127 : v < -128 ? -128 : v; }
  return out;
}

/** The largest |I| or |Q| in a block of floats. */
export function peakOf(f: Float32Array): number {
  let p = 0;
  for (let i = 0; i < f.length; i++) { const a = Math.abs(f[i]); if (a > p) p = a; }
  return p;
}

/** The byte gain for a file whose measured peak (full scale 1.0) is `peak`: its peak lands on 127. */
export const gainForPeak = (peak: number): number => (peak > 1e-9 ? 127 / peak : 127);

// ---- encoding --------------------------------------------------------------------------------------------------

/** Floats (full scale 1.0, interleaved I, Q) to a raw layout, rounded and clipped. Little-endian. */
export function encodeF(v: Float32Array, f: IqFormat): Uint8Array {
  const vb = valueBytes(f), out = new Uint8Array(v.length * vb);
  const clip = (x: number, lo: number, hi: number) => (x < lo ? lo : x > hi ? hi : x);
  if (f === 'cu8') { for (let i = 0; i < v.length; i++) out[i] = clip(Math.round(v[i] * 128) + 128, 0, 255); return out; }
  if (f === 'cs8') { for (let i = 0; i < v.length; i++) out[i] = clip(Math.round(v[i] * 128), -128, 127) & 0xff; return out; }
  const dv = new DataView(out.buffer);
  if (f === 'cs16') for (let i = 0; i < v.length; i++) dv.setInt16(2 * i, clip(Math.round(v[i] * 32768), -32768, 32767), true);
  else if (f === 'cu16') for (let i = 0; i < v.length; i++) dv.setUint16(2 * i, clip(Math.round(v[i] * 32768) + 32768, 0, 65535), true);
  else if (f === 'cs24') for (let i = 0; i < v.length; i++) { const x = clip(Math.round(v[i] * 8388608), -8388608, 8388607); out[3 * i] = x & 0xff; out[3 * i + 1] = (x >> 8) & 0xff; out[3 * i + 2] = (x >> 16) & 0xff; }
  else if (f === 'cs32') for (let i = 0; i < v.length; i++) dv.setInt32(4 * i, clip(Math.round(v[i] * 2147483648), -2147483648, 2147483647), true);
  else if (f === 'cf32') for (let i = 0; i < v.length; i++) dv.setFloat32(4 * i, v[i], true);
  else for (let i = 0; i < v.length; i++) dv.setFloat64(8 * i, v[i], true);
  return out;
}

/** The Analyzer's signed bytes as floats (v / 128): what a burst is exported from. Exact both ways for 8-bit. */
export function i8ToF(iq: Int8Array): Float32Array {
  const out = new Float32Array(iq.length);
  for (let i = 0; i < iq.length; i++) out[i] = iq[i] / 128;
  return out;
}

// ---- sniffing --------------------------------------------------------------------------------------------------

export interface Sniff { fmt: IqFormat; why: string; sure: boolean }

/** Shannon entropy, bits, of a byte histogram. */
function entropy(h: Uint32Array, n: number): number {
  let e = 0;
  for (let i = 0; i < 256; i++) if (h[i]) { const p = h[i] / n; e -= p * Math.log2(p); }
  return e;
}

/** How many of the values read as floats of this size are plausible samples: finite, under 1000, and zero or over 1e-12. */
function floatShare(bytes: Uint8Array, size: 4 | 8): number {
  const n = Math.floor(bytes.length / size);
  if (n < 64) return 0;
  const dv = new DataView(bytes.buffer, bytes.byteOffset, n * size);
  let ok = 0, zero = 0;
  for (let i = 0; i < n; i++) {
    const v = size === 4 ? dv.getFloat32(i * size, true) : dv.getFloat64(i * size, true);
    if (v === 0) { zero++; ok++; continue; }
    const a = Math.abs(v);
    if (Number.isFinite(v) && a < 1000 && a > 1e-12) ok++;
  }
  // a file of nothing but zeros says nothing about its layout
  return zero > n * 0.9 ? 0 : ok / n;
}

/**
 * A guess at a bare file's layout from its first bytes (a few hundred kilobytes is plenty), in this order:
 *  1. 64-bit floats: 99% of the 8-byte values are plausible samples (finite, |v| < 1000, zero or |v| > 1e-12);
 *  2. 32-bit floats: the same at 4 bytes (8-bit or 16-bit samples read as floats come out huge or denormal);
 *  3. 16-bit: the odd bytes (the high byte of each little-endian value) carry far less information than the even
 *     ones (1.5 bits of entropy less): a real recording rarely fills 16 bits, so its high bytes stay near 0x00 and
 *     0xFF (signed) or near 0x80 (unsigned), while the two halves of an 8-bit pair look alike;
 *  4. 8-bit: bytes gathered near 128 are unsigned, near 0 (both sides of it) signed. Unsure either way: unsigned.
 * `sure` is false when the evidence was thin; the person can always pick another.
 */
export function sniffFormat(bytes: Uint8Array): Sniff {
  const b = bytes.subarray(0, bytes.length & ~15);
  if (b.length < 512) return { fmt: 'cu8', why: 'too short to tell, read as unsigned 8-bit', sure: false };
  if (floatShare(b, 8) >= 0.99) return { fmt: 'cf64', why: 'every value is a plausible 64-bit float', sure: true };
  if (floatShare(b, 4) >= 0.99) return { fmt: 'cf32', why: 'every value is a plausible 32-bit float', sure: true };
  const even = new Uint32Array(256), odd = new Uint32Array(256);
  for (let i = 0; i < b.length; i += 2) { even[b[i]]++; odd[b[i + 1]]++; }
  const half = b.length / 2, ee = entropy(even, half), eo = entropy(odd, half);
  if (ee - eo > 1.5) {
    // the high bytes: near 0 (0x00 and 0xFF, either side of zero) is signed, near 0x80 unsigned
    let nearZero = 0, nearMid = 0;
    for (let v = 0; v < 256; v++) { const d0 = Math.min(v, 256 - v), dm = Math.abs(v - 128); if (d0 < 32) nearZero += odd[v]; if (dm < 32) nearMid += odd[v]; }
    if (nearMid > nearZero) return { fmt: 'cu16', why: 'high bytes sit near 0x80, unsigned 16-bit', sure: nearMid > half * 0.8 };
    return { fmt: 'cs16', why: 'high bytes look like sign extension, signed 16-bit', sure: nearZero > half * 0.8 };
  }
  let d128 = 0, d0 = 0;
  for (let v = 0; v < 256; v++) { const c = even[v] + odd[v]; d128 += c * Math.abs(v - 128); d0 += c * Math.min(v, 256 - v); }
  const n = b.length;
  d128 /= n; d0 /= n;
  if (d0 < d128 * 0.6) return { fmt: 'cs8', why: 'bytes gather near 0, signed 8-bit', sure: d0 < d128 * 0.35 };
  return { fmt: 'cu8', why: d128 < d0 * 0.6 ? 'bytes gather near 128, unsigned 8-bit' : 'no clear sign, read as unsigned 8-bit', sure: d128 < d0 * 0.35 };
}

// ---- WAV -----------------------------------------------------------------------------------------------------

export interface WavInfo {
  channels: number;
  rate: number;
  bits: number;
  /** 32/64-bit IEEE float samples rather than integers. */
  float: boolean;
  /** Where the samples start and how many bytes of them (to the end of the file when the header does not say). */
  dataOffset: number;
  dataBytes: number;
  /** The center frequency from an SDR#-style `auxi` chunk, Hz, or null. */
  centerHz: number | null;
  /** The I/Q layout the samples are in when read as I/Q (two channels), or the per-channel layout for audio. */
  fmt: IqFormat;
}

const tag = (b: Uint8Array, p: number) => String.fromCharCode(b[p], b[p + 1], b[p + 2], b[p + 3]);

/**
 * Read a WAV (RIFF, or RF64 for files past 4 GB) header from the file's first bytes (64 KB is plenty unless big
 * chunks come before `fmt `). PCM 8-bit (unsigned), 16, 24 and 32-bit integers, 32 and 64-bit floats, plain or
 * WAVE_FORMAT_EXTENSIBLE. An `auxi` chunk (written by SDR# and HDSDR: two SYSTEMTIMEs, then the center frequency as
 * a 32-bit little-endian value at byte 32 of the chunk) gives the center. `fileSize` stands in for a data length of
 * 0 or 0xFFFFFFFF (a recorder that never went back to fill it in). Null when it is not a WAV.
 */
export function parseWav(head: Uint8Array, fileSize: number): WavInfo | null {
  if (head.length < 12) return null;
  const riff = tag(head, 0);
  if ((riff !== 'RIFF' && riff !== 'RF64') || tag(head, 8) !== 'WAVE') return null;
  const dv = new DataView(head.buffer, head.byteOffset, head.byteLength);
  let p = 12, channels = 0, rate = 0, bits = 0, code = 0, centerHz: number | null = null, rf64Data = -1;
  while (p + 8 <= head.length) {
    const id = tag(head, p), size = dv.getUint32(p + 4, true), body = p + 8;
    if (id === 'ds64' && body + 24 <= head.length) rf64Data = Number(dv.getBigUint64(body + 8, true));
    if (id === 'fmt ' && body + 16 <= head.length) {
      code = dv.getUint16(body, true); channels = dv.getUint16(body + 2, true); rate = dv.getUint32(body + 4, true); bits = dv.getUint16(body + 14, true);
      // WAVE_FORMAT_EXTENSIBLE: the real format is the first two bytes of the subformat GUID
      if (code === 0xfffe && size >= 40 && body + 26 <= head.length) code = dv.getUint16(body + 24, true);
    }
    if (id === 'auxi' && body + 36 <= head.length) { const c = dv.getUint32(body + 32, true); if (c > 0) centerHz = c; }
    if (id === 'data') {
      if (!channels || !rate) return null;
      let dataBytes = riff === 'RF64' && rf64Data >= 0 ? rf64Data : size;
      if (!dataBytes || dataBytes === 0xffffffff || body + dataBytes > fileSize) dataBytes = fileSize - body;
      const float = code === 3;
      if (!(code === 1 || code === 3)) return null;
      const fmt: IqFormat | null = float ? (bits === 32 ? 'cf32' : bits === 64 ? 'cf64' : null)
        : bits === 8 ? 'cu8' : bits === 16 ? 'cs16' : bits === 24 ? 'cs24' : bits === 32 ? 'cs32' : null;
      if (!fmt) return null;
      return { channels, rate, bits, float, dataOffset: body, dataBytes, centerHz, fmt };
    }
    p = body + size + (size & 1);
  }
  return null;
}

/** A WAV header's `auxi` chunk: start and stop times (left zero) and the center frequency, as SDR# writes it. */
function auxiChunk(centerHz: number): Uint8Array {
  const out = new Uint8Array(8 + 64), dv = new DataView(out.buffer);
  out.set([0x61, 0x75, 0x78, 0x69], 0);
  dv.setUint32(4, 64, true);
  dv.setUint32(8 + 32, Math.max(0, Math.min(0xffffffff, Math.round(centerHz))), true);
  return out;
}

/**
 * A WAV header for `dataBytes` of samples: 16-bit integers or 32-bit floats, `channels` interleaved, with an
 * `auxi` chunk carrying the center frequency when there is one (two-channel I/Q).
 */
export function wavHeader(rate: number, channels: number, bits: 16 | 32, float: boolean, dataBytes: number, centerHz = 0): Uint8Array {
  const aux = centerHz > 0 ? auxiChunk(centerHz) : new Uint8Array(0);
  const out = new Uint8Array(12 + 24 + aux.length + 8), dv = new DataView(out.buffer);
  const put = (p: number, s: string) => { for (let i = 0; i < 4; i++) out[p + i] = s.charCodeAt(i); };
  put(0, 'RIFF'); dv.setUint32(4, Math.min(0xffffffff, out.length - 8 + dataBytes), true); put(8, 'WAVE');
  put(12, 'fmt '); dv.setUint32(16, 16, true);
  dv.setUint16(20, float ? 3 : 1, true); dv.setUint16(22, channels, true); dv.setUint32(24, Math.round(rate), true);
  dv.setUint32(28, Math.round(rate) * channels * bits / 8, true); dv.setUint16(32, channels * bits / 8, true); dv.setUint16(34, bits, true);
  out.set(aux, 36);
  put(36 + aux.length, 'data'); dv.setUint32(40 + aux.length, Math.min(0xffffffff, dataBytes), true);
  return out;
}

/** Floats (any number of interleaved channels) as WAV sample bytes: 16-bit integers or 32-bit floats. */
export function wavSamples(v: Float32Array, bits: 16 | 32): Uint8Array {
  return encodeF(v, bits === 16 ? 'cs16' : 'cf32');
}

/** A whole WAV file. */
export function toWav(v: Float32Array, rate: number, channels: number, bits: 16 | 32 = 16, centerHz = 0): Uint8Array {
  const data = wavSamples(v, bits), head = wavHeader(rate, channels, bits, bits === 32, data.length, centerHz);
  const out = new Uint8Array(head.length + data.length);
  out.set(head, 0); out.set(data, head.length);
  return out;
}

// ---- SigMF ----------------------------------------------------------------------------------------------------

/** A region a SigMF file marks: samples [start, start + count), with its label and band edges when given. */
export interface Annotation { start: number; count: number; label: string; fLo?: number; fHi?: number }

export interface SigmfInfo {
  /** The layout, and whether its values are big-endian; null when the datatype is not one read here. */
  fmt: IqFormat | null;
  swap: boolean;
  /** A real (one-channel) datatype: read as audio. */
  real: boolean;
  datatype: string;
  rate: number | null;
  centerHz: number | null;
  annotations: Annotation[];
  /** The first capture's sample offset into the data file, in samples (core:sample_start). */
  sampleStart: number;
  description: string;
}

const SIGMF_TYPES: Record<string, IqFormat> = { u8: 'cu8', i8: 'cs8', i16: 'cs16', u16: 'cu16', i32: 'cs32', f32: 'cf32', f64: 'cf64' };

/**
 * A `.sigmf-meta` file (SigMF 1.x JSON): `global.core:datatype` such as `ci16_le`, `cf32_le`, `cu8`, `ci8`
 * (c complex, r real; then the value type; then `_le` or `_be` for multi-byte values), `global.core:sample_rate`,
 * `captures[0].core:frequency` and `core:sample_start`, and `annotations[]` (`core:sample_start`,
 * `core:sample_count`, `core:label` or `core:comment`, `core:freq_lower_edge`, `core:freq_upper_edge`).
 */
export function parseSigmfMeta(text: string): SigmfInfo | null {
  let j: Record<string, unknown>;
  try { j = JSON.parse(text); } catch { return null; }
  const g = (j.global ?? {}) as Record<string, unknown>;
  const datatype = String(g['core:datatype'] ?? '');
  const m = /^([cr])(f32|f64|i32|i16|u32|u16|i8|u8)(?:_(le|be))?$/.exec(datatype.trim().toLowerCase());
  const fmt = m && SIGMF_TYPES[m[2]] ? SIGMF_TYPES[m[2]] : null;
  const caps = Array.isArray(j.captures) ? j.captures as Record<string, unknown>[] : [];
  const c0 = caps[0] ?? {};
  const ann = Array.isArray(j.annotations) ? j.annotations as Record<string, unknown>[] : [];
  const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : undefined);
  return {
    fmt, swap: m?.[3] === 'be', real: m?.[1] === 'r', datatype,
    rate: num(g['core:sample_rate']) ?? null,
    centerHz: num(c0['core:frequency']) ?? null,
    sampleStart: num(c0['core:sample_start']) ?? 0,
    description: String(g['core:description'] ?? ''),
    annotations: ann.map(a => ({
      start: num(a['core:sample_start']) ?? 0, count: num(a['core:sample_count']) ?? 0,
      label: String(a['core:label'] ?? a['core:comment'] ?? a['core:description'] ?? ''),
      fLo: num(a['core:freq_lower_edge']), fHi: num(a['core:freq_upper_edge']),
    })).filter(a => a.count > 0),
  };
}

/** The SigMF datatype a layout is written as. */
export function sigmfDatatype(f: IqFormat): string {
  return { cu8: 'cu8', cs8: 'ci8', cs16: 'ci16_le', cu16: 'cu16_le', cs24: 'ci32_le', cs32: 'ci32_le', cf32: 'cf32_le', cf64: 'cf64_le' }[f];
}

/** A `.sigmf-meta` for a recording in layout `f`. */
export function sigmfMeta(o: { fmt: IqFormat; rate: number; centerHz: number; description?: string; annotations?: Annotation[]; datetime?: string }): string {
  const meta = {
    global: { 'core:datatype': sigmfDatatype(o.fmt), 'core:sample_rate': o.rate, 'core:version': '1.0.0', 'core:recorder': 'Mayhem Mobile Analyzer', ...(o.description ? { 'core:description': o.description } : {}) },
    captures: [{ 'core:sample_start': 0, ...(o.centerHz ? { 'core:frequency': o.centerHz } : {}), ...(o.datetime ? { 'core:datetime': o.datetime } : {}) }],
    annotations: (o.annotations ?? []).map(a => ({
      'core:sample_start': a.start, 'core:sample_count': a.count,
      ...(a.label ? { 'core:label': a.label } : {}),
      ...(a.fLo !== undefined ? { 'core:freq_lower_edge': a.fLo } : {}), ...(a.fHi !== undefined ? { 'core:freq_upper_edge': a.fHi } : {}),
    })),
  };
  return JSON.stringify(meta, null, 2);
}

// ---- tar (the .sigmf archive) --------------------------------------------------------------------------------------

export interface TarEntry { name: string; offset: number; size: number }

/** One 512-byte tar header block: its file name (with the ustar prefix), size, and type ('0' or NUL: a file). Null at the end. */
export function tarHeader(block: Uint8Array): { name: string; size: number; file: boolean } | null {
  if (block.length < 512 || block.every(v => v === 0)) return null;
  const str = (a: number, n: number) => { let s = ''; for (let i = a; i < a + n && block[i]; i++) s += String.fromCharCode(block[i]); return s; };
  const size = parseInt(str(124, 12).trim() || '0', 8) || 0;
  const type = String.fromCharCode(block[156] || 48);
  const prefix = str(257, 6).startsWith('ustar') ? str(345, 155) : '';
  const name = (prefix ? prefix + '/' : '') + str(0, 100);
  return { name, size, file: type === '0' || block[156] === 0 };
}

/** Every file in a tar archive, from a reader of byte ranges (so a big archive is never read whole). */
export async function tarEntries(read: (a: number, b: number) => Promise<Uint8Array>, total: number): Promise<TarEntry[]> {
  const out: TarEntry[] = [];
  for (let p = 0; p + 512 <= total;) {
    const h = tarHeader(await read(p, p + 512));
    if (!h) break;
    if (h.file) out.push({ name: h.name, offset: p + 512, size: h.size });
    p += 512 + Math.ceil(h.size / 512) * 512;
  }
  return out;
}

/**
 * A member path as ustar stores it: up to 100 bytes in the name field, and a longer path split at a '/' into the
 * prefix field (up to 155 bytes, at offset 345) and the name. A path no split fits is cut to 100 bytes.
 */
export function tarSplit(path: string): { prefix: string; name: string } {
  if (path.length <= 100) return { prefix: '', name: path };
  for (let i = path.lastIndexOf('/'); i > 0; i = path.lastIndexOf('/', i - 1)) {
    if (i <= 155 && path.length - i - 1 <= 100) return { prefix: path.slice(0, i), name: path.slice(i + 1) };
  }
  return { prefix: '', name: path.slice(0, 100) };
}

/** One ustar header block (mode 0644, a plain file) for a file of `size` bytes; a long path uses the prefix field. */
export function tarHead(name: string, size: number): Uint8Array {
  const out = new Uint8Array(512);
  const put = (a: number, s: string) => { for (let i = 0; i < s.length; i++) out[a + i] = s.charCodeAt(i) & 0x7f; };
  const sp = tarSplit(name);
  put(0, sp.name); put(345, sp.prefix);
  put(100, '0000644\0'); put(108, '0000000\0'); put(116, '0000000\0');
  put(124, size.toString(8).padStart(11, '0') + '\0');
  put(136, Math.floor(Date.now() / 1000).toString(8).padStart(11, '0') + '\0');
  out[156] = 48;
  put(257, 'ustar\0'); put(263, '00');
  put(148, '        ');
  let sum = 0; for (let i = 0; i < 512; i++) sum += out[i];
  put(148, sum.toString(8).padStart(6, '0') + '\0 ');
  return out;
}

/** Zeros that bring a tar member of `size` bytes to a whole block. */
export const tarPad = (size: number): Uint8Array => new Uint8Array((512 - (size % 512)) % 512);

/** A tar archive of a few in-memory files, for writing a `.sigmf`: each header, its data padded to 512, two empty blocks. */
export function tarOf(files: { name: string; data: Uint8Array }[]): Uint8Array {
  const parts: Uint8Array[] = [];
  for (const f of files) parts.push(tarHead(f.name, f.data.length), f.data, tarPad(f.data.length));
  parts.push(new Uint8Array(1024));
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let p = 0;
  for (const x of parts) { out.set(x, p); p += x.length; }
  return out;
}

/** A name carrying the rate and center, as `rateFromName` and `freqFromName` read them back: `base_433.920MHz_2000k.ext`. */
export function nameWith(base: string, rate: number, centerHz: number, ext: string): string {
  const b = base.replace(/\.(sigmf-meta|sigmf-data|[a-z0-9]{1,11})$/i, '').replace(/_\d+(?:\.\d+)?MHz/i, '').replace(/_\d+(?:\.\d+)?k(?=_|$)/i, '');
  return `${b}${centerHz ? `_${(centerHz / 1e6).toFixed(3)}MHz` : ''}_${Math.round(rate / 1e3)}k.${ext}`;
}
