/**
 * Dispatch REC: every call heard is kept when it ends, a row of what the air said about it and, for a clear call that
 * brought audio, its audio as a WAV (8 kHz, 16-bit mono PCM, the decoded voice as heard). Here are the parts with no
 * DOM and no storage: the row of a call, the WAV and ZIP writers (a store-only ZIP with CRC-32, no compression), the
 * export's calls.csv and file names, and the RECORDED header line. The page keeps the rows and WAVs in IndexedDB.
 */
import type { CallRow } from './calls.js';
import { Leveler, MAKEUP, soft } from './codec.js';

/** Audio sample rate of every recording. */
export const REC_RATE = 8_000;
/** IndexedDB names the page keeps the recordings under (database, call rows, WAV blobs). */
export const REC_DB = 'mm-dispatch-rec', REC_CALLS = 'calls', REC_AUDIO = 'audio';
/** Where the REC switch is remembered on the device ('1' on). */
export const REC_KEY = 'mm.fleet.rec';

/** One recorded call, as kept and exported. */
export interface RecRow {
  /** The call's key: unique, and the key of its audio. */
  id: string;
  startMs: number; endMs: number; ms: number;
  proto: string; tdma: boolean;
  /** The system as the cards name it, and its key (what talkgroup names are kept under). */
  system: string; sys: string; site: string; hz: number;
  tg: number; group: boolean; tgName: string;
  unit: number; unitAlias: string;
  emergency: boolean; encrypted: boolean;
  /** The WAV's file name in the export, '' with no audio; its size in bytes, and the audio's length in ms. */
  audio: string; bytes: number; audioMs: number;
  /** The WAV's CRC-32, worked out when it was kept, so an export never reads the audio twice. */
  crc?: number;
  /** The agency the system was labeled with when the call ended ('' or absent when none: rows kept before agencies). */
  agency?: string;
  /** Security fields kept from the live call. */
  algId?: number; keyId?: number; mi?: string; pi?: string; secFrom?: string; sec?: string;
  codec?: string; levelDb?: number; peakDb?: number; audioDb?: number; decoded?: number; badFrames?: number;
  cwId?: string; lpcn?: number; chDerived?: boolean;
}

/** A call's row at the moment it ended, with what the page knows about it (system name, talkgroup name, unit alias). */
export function recRow(c: CallRow, ctx: { system: string; tgName: string; unitAlias: string; audioMs: number; bytes: number; agency?: string }): RecRow {
  const r: RecRow = {
    id: c.key, startMs: c.startMs, endMs: c.endMs || c.lastMs, ms: Math.max(0, (c.endMs || c.lastMs) - c.startMs), proto: c.proto, tdma: c.tdma,
    system: ctx.system, sys: c.sys, site: c.site, hz: c.hz, tg: c.tg, group: c.group, tgName: c.group ? ctx.tgName : '',
    unit: c.src, unitAlias: c.alias || ctx.unitAlias, emergency: c.emergency, encrypted: c.encrypted,
    audio: '', bytes: ctx.audioMs > 0 ? ctx.bytes : 0, audioMs: ctx.audioMs > 0 && !c.encrypted ? ctx.audioMs : 0,
    agency: ctx.agency ?? '',
    algId: c.algId, keyId: c.keyId, mi: c.mi, pi: c.pi, secFrom: c.secFrom, sec: c.sec,
    codec: c.codec, levelDb: c.levelDb, peakDb: c.peakDb, audioDb: c.audioDb, decoded: c.decoded, badFrames: c.badFrames,
    cwId: c.cwId, lpcn: c.lpcn, chDerived: c.chDerived,
  };
  if (r.audioMs) r.audio = recWavName(r);
  else r.bytes = 0;
  return r;
}
/** Why a row has no audio, as the list says it: 'ENCRYPTED', 'NO AUDIO', or '' when it has some. */
export const recNoAudio = (r: Pick<RecRow, 'encrypted' | 'audioMs'>) => r.encrypted ? 'ENCRYPTED' : r.audioMs > 0 ? '' : 'NO AUDIO';

const p2 = (n: number) => String(n).padStart(2, '0');
/** 'YYYYMMDD-HHMMSS' of a UTC time. */
export function recStamp(ms: number): string {
  const d = new Date(ms);
  return `${d.getUTCFullYear()}${p2(d.getUTCMonth() + 1)}${p2(d.getUTCDate())}-${p2(d.getUTCHours())}${p2(d.getUTCMinutes())}${p2(d.getUTCSeconds())}`;
}
/** A recording's file name: `YYYYMMDD-HHMMSS_TG<tg>_<unit>.wav`, the start time in UTC, 0 for a unit not heard. */
export const recWavName = (r: Pick<RecRow, 'startMs' | 'tg' | 'unit'>) => `${recStamp(r.startMs)}_TG${r.tg}_${r.unit}.wav`;

/**
 * The decoded audio of a call as it was heard: the same leveler and make-up gain the live output uses (before the
 * volume), the peaks rounded off, as 16-bit PCM.
 */
export function recPcm16(pcm: Float32Array): Int16Array {
  const lev = new Leveler(), out = new Int16Array(pcm.length);
  for (let o = 0; o < pcm.length; o += 8_000) {
    const y = lev.process(pcm.subarray(o, Math.min(pcm.length, o + 8_000)));
    for (let i = 0; i < y.length; i++) out[o + i] = Math.round(soft(y[i] * MAKEUP) * 32_767);
  }
  return out;
}
/** 16-bit PCM back to the decoded level (before the make-up gain), for a replay through the live output. */
export function recFloat(pcm: Int16Array): Float32Array {
  const out = new Float32Array(pcm.length);
  for (let i = 0; i < pcm.length; i++) out[i] = pcm[i] / 32_767 / MAKEUP;
  return out;
}
/** A WAV file (RIFF, PCM format 1, mono, 16-bit) holding [pcm] at [rate]. */
export function wavBytes(pcm: Int16Array, rate = REC_RATE): Uint8Array {
  const data = pcm.length * 2, b = new Uint8Array(44 + data), v = new DataView(b.buffer);
  const tag = (o: number, s: string) => { for (let i = 0; i < 4; i++) b[o + i] = s.charCodeAt(i); };
  tag(0, 'RIFF'); v.setUint32(4, 36 + data, true); tag(8, 'WAVE');
  tag(12, 'fmt '); v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true);
  v.setUint32(24, rate, true); v.setUint32(28, rate * 2, true); v.setUint16(32, 2, true); v.setUint16(34, 16, true);
  tag(36, 'data'); v.setUint32(40, data, true);
  for (let i = 0; i < pcm.length; i++) v.setInt16(44 + 2 * i, pcm[i], true);
  return b;
}
/** The 16-bit samples of a WAV this writer made (or any plain PCM16 WAV), or null when it is not one. */
export function wavPcm(b: Uint8Array): Int16Array | null {
  if (b.length < 12) return null;
  const v = new DataView(b.buffer, b.byteOffset, b.byteLength), tag = (o: number) => String.fromCharCode(b[o], b[o + 1], b[o + 2], b[o + 3]);
  if (tag(0) !== 'RIFF' || tag(8) !== 'WAVE') return null;
  for (let o = 12; o + 8 <= b.length;) {
    const id = tag(o), n = v.getUint32(o + 4, true);
    if (id === 'data') { const k = Math.min(n, b.length - o - 8) >> 1, out = new Int16Array(k); for (let i = 0; i < k; i++) out[i] = v.getInt16(o + 8 + 2 * i, true); return out; }
    o += 8 + n + (n & 1);
  }
  return null;
}

/** CRC-32 (IEEE 802.3, the ZIP one). */
const CRC_TABLE = (() => { const t = new Uint32Array(256); for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c >>> 0; } return t; })();
export function crc32(b: Uint8Array, crc = 0): number {
  let c = ~crc >>> 0;
  for (let i = 0; i < b.length; i++) c = CRC_TABLE[(c ^ b[i]) & 0xff] ^ (c >>> 8);
  return ~c >>> 0;
}
/** A file for the ZIP: its name, its bytes (or a Blob with its CRC-32 known), and its time (ms). */
export type ZipFile = { name: string; data: Uint8Array; ms?: number } | { name: string; blob: Blob; crc: number; ms?: number };
/** The MS-DOS date and time a ZIP entry carries, in local time as unzip tools read it. */
function dosTime(ms: number): [number, number] {
  const d = new Date(ms), y = Math.max(1980, d.getFullYear());
  return [(d.getHours() << 11) | (d.getMinutes() << 5) | (d.getSeconds() >> 1), ((y - 1980) << 9) | ((d.getMonth() + 1) << 5) | d.getDate()];
}
/**
 * A ZIP archive of [files], stored (no compression: WAV audio hardly compresses and the export stays fast), each
 * with its CRC-32, names in UTF-8. Returned as parts to put in a Blob, so a large export is never copied whole.
 */
export function zipParts(files: ZipFile[]): (Uint8Array | Blob)[] {
  const enc = new TextEncoder(), parts: (Uint8Array | Blob)[] = [], central: Uint8Array[] = [];
  let off = 0;
  for (const f of files) {
    const body = 'blob' in f ? f.blob : f.data, size = 'blob' in f ? f.blob.size : f.data.length;
    const name = enc.encode(f.name), crc = 'blob' in f ? f.crc : crc32(f.data), [tm, dt] = dosTime(f.ms ?? Date.now());
    const h = new Uint8Array(30 + name.length), v = new DataView(h.buffer);
    v.setUint32(0, 0x04034b50, true); v.setUint16(4, 20, true); v.setUint16(6, 0x0800, true); v.setUint16(8, 0, true);
    v.setUint16(10, tm, true); v.setUint16(12, dt, true); v.setUint32(14, crc, true); v.setUint32(18, size, true); v.setUint32(22, size, true);
    v.setUint16(26, name.length, true); v.setUint16(28, 0, true); h.set(name, 30);
    const c = new Uint8Array(46 + name.length), w = new DataView(c.buffer);
    w.setUint32(0, 0x02014b50, true); w.setUint16(4, 20, true); w.setUint16(6, 20, true); w.setUint16(8, 0x0800, true); w.setUint16(10, 0, true);
    w.setUint16(12, tm, true); w.setUint16(14, dt, true); w.setUint32(16, crc, true); w.setUint32(20, size, true); w.setUint32(24, size, true);
    w.setUint16(28, name.length, true); w.setUint32(42, off, true); c.set(name, 46);
    parts.push(h, body); central.push(c);
    off += h.length + size;
  }
  const size = central.reduce((n, c) => n + c.length, 0), e = new Uint8Array(22), v = new DataView(e.buffer);
  v.setUint32(0, 0x06054b50, true); v.setUint16(8, files.length, true); v.setUint16(10, files.length, true); v.setUint32(12, size, true); v.setUint32(16, off, true);
  return [...parts, ...central, e];
}
/** The whole ZIP in one array (the tests, and small exports). */
export function zipBytes(files: { name: string; data: Uint8Array; ms?: number }[]): Uint8Array {
  const ps = zipParts(files) as Uint8Array[], out = new Uint8Array(ps.reduce((n, p) => n + p.length, 0));
  let o = 0; for (const p of ps) { out.set(p, o); o += p.length; }
  return out;
}

/** A value for a CSV cell: quoted when it holds a comma, a quote or a line break. */
const csvCell = (v: string | number) => { const t = String(v); return /[",\n\r]/.test(t) ? `"${t.replace(/"/g, '""')}"` : t; };
/** calls.csv's columns, in order. */
export const REC_CSV_HEAD = ['start_utc', 'end_utc', 'seconds', 'protocol', 'system', 'system_key', 'site', 'frequency_hz', 'talkgroup', 'talkgroup_name', 'unit', 'unit_alias', 'emergency', 'encrypted', 'audio_file', 'agency'];
/** Every row, oldest first, every field (yes or empty for the flags; the audio file as named in the ZIP). */
export function recCsv(rows: RecRow[], fileOf: (r: RecRow) => string = r => r.audio): string {
  const out = [...rows].sort((a, b) => a.startMs - b.startMs).map(r => [new Date(r.startMs).toISOString(), new Date(r.endMs).toISOString(), (r.ms / 1000).toFixed(1),
    r.proto === 'P25' && r.tdma ? 'P25 PHASE 2' : r.proto, r.system, r.sys, r.site, r.hz || '', r.tg || '', r.tgName, r.unit || '', r.unitAlias,
    r.emergency ? 'yes' : '', r.encrypted ? 'yes' : '', fileOf(r), r.agency ?? ''].map(csvCell).join(','));
  return [REC_CSV_HEAD.join(','), ...out].join('\n') + '\n';
}
/** The export's file names: each row's WAV name, with -2, -3... where two calls share a second, talkgroup and unit. */
export function recFileNames(rows: RecRow[]): Map<string, string> {
  const used = new Set<string>(), out = new Map<string, string>();
  for (const r of [...rows].sort((a, b) => a.startMs - b.startMs)) {
    if (!r.audio) continue;
    let n = r.audio, k = 2;
    while (used.has(n)) n = r.audio.replace(/\.wav$/, `-${k++}.wav`);
    used.add(n); out.set(r.id, n);
  }
  return out;
}

/** A byte count, short: '820 KB', '12.4 MB', '1.2 GB'. */
export function recSize(b: number): string {
  return b < 1_000_000 ? `${Math.round(b / 1000)} KB` : b < 1_000_000_000 ? `${(b / 1e6).toFixed(1)} MB` : `${(b / 1e9).toFixed(2)} GB`;
}
/** h:mm of an audio length (rounded to the minute). */
export const recHm = (ms: number) => { const m = Math.round(ms / 60_000); return `${Math.floor(m / 60)}:${String(m % 60).padStart(2, '0')}`; };
/** The RECORDED header line: `n calls · h:mm of audio · size`. */
export function recHeader(rows: Pick<RecRow, 'audioMs' | 'bytes'>[]): string {
  const ms = rows.reduce((n, r) => n + r.audioMs, 0), b = rows.reduce((n, r) => n + r.bytes, 0);
  return `${rows.length} ${rows.length === 1 ? 'call' : 'calls'} · ${recHm(ms)} of audio · ${recSize(b)}`;
}
