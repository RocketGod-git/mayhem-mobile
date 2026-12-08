/**
 * Phase keying: a carrier whose level and frequency stay put while its phase flips by half a turn (BPSK), the
 * bits either in the phase itself or in whether it flipped (DBPSK).
 *
 * Telling it: squaring the signal doubles every phase, so a carrier flipping between 0 and pi turns into a steady
 * line at twice its frequency, while the signal itself shows no line at all (its power is spread over the
 * keying's sidebands). A burst whose square has a line standing 20 dB over its spectrum's median, at least 8 dB
 * clearer than the strongest line of the signal itself, is BPSK.
 *
 * Reading it: the line gives the carrier's offset (half the line's frequency); a Costas loop then holds the phase:
 * each sample is turned back by the loop's phase, the error is I*Q / (I^2 + Q^2) (zero when the carrier sits on
 * the I axis either way up), and a second-order loop at a normalized bandwidth of 0.004 per sample with damping
 * 0.707 corrects phase and frequency. The I arm, which swings between the two phases, is the line read as bits.
 *
 * Twin of core/analyzer/Psk.kt and Psk.swift.
 */

import { fft } from '../../fft.js';

/** Costas loop: normalized noise bandwidth per sample, and damping. */
export const COSTAS_BW = 0.004;
export const COSTAS_ZETA = 0.707;
/** The squared signal's line over its median, and over the plain signal's line, for BPSK (dB). */
const LINE_DB = 20;
const CLEAR_DB = 8;

/** The power spectrum of samples [from, to) (as I, Q pairs, optionally squared), up to 65536 points, and its peak. */
function lineOf(iq: Int8Array, from: number, to: number, square: boolean): { db: number; bin: number; n: number } {
  let n = 1024;
  while (n < to - from && n < 65536) n *= 2;
  const re = new Float32Array(n), im = new Float32Array(n);
  const m = Math.min(n, to - from);
  for (let k = 0; k < m; k++) {
    const i = iq[2 * (from + k)], q = iq[2 * (from + k) + 1];
    if (square) { re[k] = i * i - q * q; im[k] = 2 * i * q; } else { re[k] = i; im[k] = q; }
  }
  fft(re, im);
  const p = new Float32Array(n);
  let peak = 0, bin = 0;
  for (let k = 0; k < n; k++) { p[k] = re[k] * re[k] + im[k] * im[k]; if (p[k] > peak) { peak = p[k]; bin = k; } }
  const s = Float32Array.from(p).sort();
  const med = Math.max(1e-9, s[n >> 1]);
  return { db: 10 * Math.log10(peak / med), bin: bin >= n / 2 ? bin - n : bin, n };
}

/**
 * Whether samples [from, to) of a burst are BPSK, and the carrier's offset (cycles per sample) if so. The span
 * must hold at least 256 samples.
 */
export function pskDetect(iq: Int8Array, from: number, to: number): { psk: boolean; freq: number; lineDb: number; plainDb: number } {
  if (to - from < 256) return { psk: false, freq: 0, lineDb: 0, plainDb: 0 };
  const sq = lineOf(iq, from, to, true), plain = lineOf(iq, from, to, false);
  const psk = sq.db >= LINE_DB && sq.db - plain.db >= CLEAR_DB;
  return { psk, freq: sq.bin / sq.n / 2, lineDb: sq.db, plainDb: plain.db };
}

/**
 * The Costas loop's I arm over the burst, scaled to about ±16384, zero outside [from, to): the line BPSK is sliced
 * from. `freq` is the carrier's offset, cycles per sample (from pskDetect).
 */
export function costas(iq: Int8Array, n: number, from: number, to: number, freq: number): Int16Array {
  const out = new Int16Array(n);
  const th = COSTAS_BW / (COSTAS_ZETA + 1 / (4 * COSTAS_ZETA));
  const d = 1 + 2 * COSTAS_ZETA * th + th * th;
  const alpha = 4 * COSTAS_ZETA * th / d, beta = 4 * th * th / d;
  let ph = 0, w = 2 * Math.PI * freq;
  // the arm is scaled by the burst's own level, so a weak burst fills the range as a strong one does
  let lvl = 0;
  for (let k = from; k < to; k++) lvl += Math.hypot(iq[2 * k], iq[2 * k + 1]);
  lvl = Math.max(1, lvl / Math.max(1, to - from));
  for (let k = from; k < to; k++) {
    const x = iq[2 * k], y = iq[2 * k + 1], c = Math.cos(ph), s = Math.sin(ph);
    const i = x * c + y * s, q = y * c - x * s;
    const e = (i * q) / (i * i + q * q + 1e-9);
    w += beta * e;
    ph += w + alpha * e;
    if (ph > Math.PI) ph -= 2 * Math.PI; else if (ph < -Math.PI) ph += 2 * Math.PI;
    const v = Math.round(i / lvl * 16384);
    out[k] = v > 32767 ? 32767 : v < -32768 ? -32768 : v;
  }
  return out;
}

/** DBPSK: a bit is 1 where the phase flipped from the symbol before, 0 where it held. The first symbol gives no bit. */
export function differential(symbols: string): string {
  let out = '';
  for (let i = 1; i < symbols.length; i++) out += symbols[i] === symbols[i - 1] ? '0' : '1';
  return out;
}
