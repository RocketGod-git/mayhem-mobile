/**
 * Decoded frames as a table, for a spreadsheet (CSV) or a script (JSON): one row per frame of every burst, with
 * when and where it was heard, how it was read, its bits and hex, the named fields of the protocol it matched and
 * whether that protocol's checksum held.
 *
 * Columns, in order: burst, frame, time (when the frame starts: ISO 8601 for live bursts, counted back from when the
 * burst ended; seconds into the file for imports), source (the
 * file, or empty), freq_hz, modulation, coding, symbol_us, baud, bits, hex, fields (name=value pairs joined by
 * "; "), protocol, check ("ok", "bad" or empty). JSON holds the same as objects, `fields` as an object.
 *
 * Twin of core/analyzer/Table.kt and Table.swift.
 */

import { bitsToHex } from './demod.js';

export interface FrameRow {
  burst: number;
  frame: number;
  time: string;
  source: string;
  freqHz: number;
  modulation: string;
  coding: string;
  symbolUs: number;
  baud: number;
  bits: string;
  hex: string;
  fields: Record<string, string>;
  protocol: string;
  check: string;
}

/** What a row is made from: a burst's reading and, when it matched a protocol, that protocol's field values. */
export interface RowIn {
  id: number;
  /** Live: wall-clock ms; file: seconds into it (with `src`). */
  wall: number; t: number; src?: string;
  freqHz: number;
  mod: string; coding: string; symUs: number; baud: number;
  frames: string[];
  /** Each frame's start, seconds from the burst's first sample, and the burst's length, seconds. */
  offsets?: number[];
  dur?: number;
  protocol?: string;
  /** Field values per frame, and whether the check held per frame (null: no check). */
  fields?: Record<string, string>[];
  checks?: (boolean | null)[];
}

export function frameRows(bursts: RowIn[]): FrameRow[] {
  const out: FrameRow[] = [];
  for (const b of bursts) {
    b.frames.forEach((bits, i) => out.push({
      burst: b.id, frame: i + 1,
      time: b.src ? (b.t + (b.offsets?.[i] ?? 0)).toFixed(6) : new Date(b.wall - ((b.dur ?? 0) - (b.offsets?.[i] ?? 0)) * 1000).toISOString(), source: b.src ?? '',
      freqHz: Math.round(b.freqHz), modulation: b.mod, coding: b.coding, symbolUs: +b.symUs.toFixed(2), baud: +b.baud.toFixed(1),
      bits, hex: bitsToHex(bits), fields: b.fields?.[i] ?? {}, protocol: b.protocol ?? '',
      check: b.checks?.[i] === true ? 'ok' : b.checks?.[i] === false ? 'bad' : '',
    }));
  }
  return out;
}

const cell = (v: string | number) => { const s = String(v); return /[",\n;]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s; };

export function rowsCsv(rows: FrameRow[]): string {
  const head = 'burst,frame,time,source,freq_hz,modulation,coding,symbol_us,baud,bits,hex,fields,protocol,check';
  return [head, ...rows.map(r => [r.burst, r.frame, r.time, r.source, r.freqHz, r.modulation, r.coding, r.symbolUs, r.baud, r.bits, r.hex,
    Object.entries(r.fields).map(([k, v]) => `${k}=${v}`).join('; '), r.protocol, r.check].map(cell).join(','))].join('\n') + '\n';
}

export function rowsJson(rows: FrameRow[]): string { return JSON.stringify(rows, null, 1); }

/** A time offset in seconds as the cards show it: "+0.010 s", "-0.010 s" (never "+-"), and "+0.000 s" for nothing. Twin of Table.kt. */
export function offsetText(s: number): string {
  const v = s.toFixed(3);
  return /^-0\.000$/.test(v) || !v.startsWith('-') ? `+${v.replace(/^-/, '')} s` : `${v} s`;
}

/**
 * Whether the last frame is a repeat cut short (a recording that ends inside it, or a capture that hit its limit):
 * the frames before it all hold the same number of bits and it holds fewer. It is still shown, marked CUT, but not
 * counted as a repeat (the generator sends the whole ones). Twin of Table.kt.
 */
export function cutLast(frames: { bits: string }[]): boolean {
  if (frames.length < 2) return false;
  const len = frames[0].bits.length;
  return frames.slice(0, -1).every(f => f.bits.length === len) && frames[frames.length - 1].bits.length < len;
}

/** The repeats a burst holds: its frames, less a last one cut short. Twin of Table.kt. */
export const wholeFrames = (frames: { bits: string }[]): number => frames.length - (cutLast(frames) ? 1 : 0);
