/**
 * Drawing Live Eye: the eye (two symbols of every trace laid over each other, each its own stroke, the older ones
 * dimmer, as an oscilloscope's persistence fades) and the I×Q view beside it (the carrier's samples, older ones
 * dimmer, each symbol's middle brighter). The eye follows the Analyzer's (analyzer-paint.ts paintEye): the cut
 * dashed, the two symbol edges ticked at a quarter and three quarters across, the sample point between them. The
 * captions wrap to the view's width. The I/Q points come unrounded and scaled to the largest, so a weak signal keeps
 * its shape.
 * Twin of the Android ui/LiveEyePaint.kt and the Apple App/ui/LiveEyePaint.swift.
 */

import { alpha, colors } from './analyzer-paint.js';
import type { EyeSnap } from './dsp/liveeye/engine.js';

/** Size a canvas to its box in device pixels; returns the context and the size. */
function fit(cv: HTMLCanvasElement, h0: number): { g: CanvasRenderingContext2D; W: number; H: number; dpr: number } {
  const dpr = window.devicePixelRatio || 1;
  const W = Math.max(120, Math.round(cv.clientWidth * dpr)), H = Math.max(80, Math.round((cv.clientHeight || h0) * dpr));
  if (cv.width !== W || cv.height !== H) { cv.width = W; cv.height = H; }
  return { g: cv.getContext('2d')!, W, H, dpr };
}

/**
 * A caption across the top of a view, `parts` joined with dots and wrapped onto as many lines as the width needs
 * (a narrow phone gets two or three short lines rather than one cut off). Returns the height it took.
 */
export function caption(g: CanvasRenderingContext2D, parts: string[], W: number, dpr: number, color: string, paper: string): number {
  const max = W - 12 * dpr, lines: string[] = [];
  let cur = '';
  for (const p of parts) {
    const next = cur ? `${cur} · ${p}` : p;
    if (!cur || g.measureText(next).width <= max) cur = next;
    else { lines.push(cur); cur = p; }
  }
  if (cur) lines.push(cur);
  const lh = 13 * dpr, h = 4 * dpr + lines.length * lh;
  g.fillStyle = paper; g.fillRect(0, 0, W, h);
  g.fillStyle = color;
  lines.forEach((l, k) => g.fillText(l, 6 * dpr, 4 * dpr + k * lh));
  return h;
}

/** Where the traces' values (lowest level 0, highest 1) are drawn: FSK with room either side, OOK and ASK from a little under nothing. */
export const eyeRange = (fm: boolean): [number, number] => (fm ? [-0.3, 1.3] : [-0.1, 1.3]);

/** The eye. `trail` is how many of the newest traces to draw. */
export function paintLiveEye(cv: HTMLCanvasElement, s: EyeSnap | null, trail: number): void {
  const { g, W, H, dpr } = fit(cv, 240), k = colors(cv);
  g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
  g.font = `${10 * dpr}px ui-monospace, Menlo, Consolas, monospace`; g.textBaseline = 'top';
  const m = s && s.count ? Math.max(1, Math.min(trail, s.count)) : 0;
  const parts = s && s.count
    ? ['EYE', `${m} traces`, `${s.symRate >= 1000 ? `${(s.symRate / 1000).toFixed(2)}k` : s.symRate.toFixed(0)} symbols a second`, 'ticks at the symbol edges', 'the sample point between them']
    : ['EYE'];
  const top = caption(g, parts, W, dpr, k.muted, k.paper) + 2 * dpr, h = H - top - 6 * dpr;
  // the symbol edges at a quarter and three quarters across, the sample point between them
  g.strokeStyle = alpha(k.ok, 0.6); g.lineWidth = 1; g.beginPath();
  for (const x of [W / 4, 3 * W / 4]) { g.moveTo(x, top); g.lineTo(x, top + h); }
  g.stroke();
  if (!s || !s.count) {
    g.fillStyle = k.muted; g.textAlign = 'center';
    g.fillText(s && s.state !== 'searching' ? 'waiting for the signal' : 'no clock yet', W / 2, top + h / 2 - 6 * dpr);
    g.textAlign = 'left';
    return;
  }
  const fm = s.mod === 'FSK' || s.mod === '4FSK';
  const [lo, hi] = eyeRange(fm);
  const yOf = (v: number) => top + h - (Math.max(lo, Math.min(hi, v)) - lo) / (hi - lo) * h;
  // the levels, faint
  g.strokeStyle = alpha(k.muted, 0.35); g.beginPath();
  for (const v of s.levels) { g.moveTo(0, yOf(v)); g.lineTo(W, yOf(v)); }
  g.stroke();
  // the traces, oldest first: each its own stroke, so where they overlap the eye fills in, and older ones fade out
  const P = s.points, first = s.count - m;
  g.lineWidth = Math.max(1, dpr); g.lineJoin = 'round';
  for (let t = first; t < s.count; t++) {
    const age = (t - first + 1) / m;
    g.strokeStyle = alpha(k.accent, 0.05 + 0.6 * age * age);
    g.beginPath();
    for (let q = 0; q < P; q++) { const x = q / (P - 1) * W, y = yOf(s.traces[t * P + q]); if (q) g.lineTo(x, y); else g.moveTo(x, y); }
    g.stroke();
  }
  // the newest, brightest, while the clock is locked (paused or searching, the newest is no fresher than the rest)
  if (s.state === 'locked') {
    g.strokeStyle = k.ink; g.globalAlpha = 0.9; g.beginPath();
    for (let q = 0; q < P; q++) { const x = q / (P - 1) * W, y = yOf(s.traces[(s.count - 1) * P + q]); if (q) g.lineTo(x, y); else g.moveTo(x, y); }
    g.stroke(); g.globalAlpha = 1;
  }
  // the cut(s)
  g.strokeStyle = k.accent2; g.setLineDash([6 * dpr, 4 * dpr]); g.beginPath();
  for (const c of s.cuts) { g.moveTo(0, yOf(c)); g.lineTo(W, yOf(c)); }
  g.stroke(); g.setLineDash([]);
  caption(g, parts, W, dpr, k.muted, k.paper);
}

/** The I×Q view: the carrier's samples and each symbol's middle, scaled to the largest, older ones dimmer. */
export function paintLiveIq(cv: HTMLCanvasElement, s: EyeSnap | null): void {
  const { g, W, H, dpr } = fit(cv, 240), k = colors(cv);
  g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
  g.font = `${10 * dpr}px ui-monospace, Menlo, Consolas, monospace`; g.textBaseline = 'top';
  const parts = s && (s.iqCount || s.symCount) ? ['I×Q', `${s.iqCount} samples`, "bright, each symbol's middle"] : ['I×Q'];
  const top = caption(g, parts, W, dpr, k.muted, k.paper) + 2 * dpr, h = H - top - 6 * dpr;
  const side = Math.min(W - 8 * dpr, h), cx = W / 2, cy = top + h / 2, r = side / 2;
  g.strokeStyle = alpha(k.muted, 0.4); g.lineWidth = 1; g.beginPath();
  g.moveTo(cx - r, cy); g.lineTo(cx + r, cy); g.moveTo(cx, cy - r); g.lineTo(cx, cy + r); g.stroke();
  g.strokeRect(cx - r, cy - r, side, side);
  if (!s) return;
  const dot = Math.max(1, dpr), big = Math.max(2, 2 * dpr);
  const pts = (a: Float32Array, n: number, col: string, a0: number, a1: number, sz: number) => {
    // drawn in eight steps of age, oldest first, so the newest sit on top
    for (let b = 0; b < 8; b++) {
      g.fillStyle = alpha(col, a0 + (a1 - a0) * (b + 1) / 8);
      for (let i = Math.floor(b * n / 8); i < Math.floor((b + 1) * n / 8); i++) g.fillRect(cx + a[2 * i] * r - sz / 2, cy - a[2 * i + 1] * r - sz / 2, sz, sz);
    }
  };
  pts(s.iq, s.iqCount, k.accent, 0.04, 0.4, dot);
  pts(s.sym, s.symCount, k.accent2, 0.1, 0.9, big);
}
