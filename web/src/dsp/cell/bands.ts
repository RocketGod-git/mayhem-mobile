/**
 * LTE downlink presets, low to high, for two regions (36.101 Table 5.5-1 operating bands, Table 5.7.3-1 EARFCN), and
 * carrier finding from a stitched power profile: a downlink carrier is a flat block of 1.08, 2.7, 4.5, 9, 13.5 or
 * 18 MHz occupied (N_RB x 180 kHz) whose center sits on the 100 kHz raster.
 * AMERICAS: the US bands (B29 is downlink only, B48 is the CBRS TDD band). n77 and n78 are 5G only (no LTE there):
 * the sweep visits them for the 5G search. INTL: Europe, Africa, the Middle East and
 * most of Asia and Oceania (B28 as Europe uses it, 758 to 788 MHz; B32 is downlink only; B38 and B40 are TDD).
 */
export interface BandPreset { id: string; label: string; bands: number[]; lo: number; hi: number; tdd: boolean }
export type CellRegion = 'AMERICAS' | 'INTL';
const AMERICAS: BandPreset[] = [
  { id: 'B71', label: 'B71', bands: [71], lo: 617e6, hi: 652e6, tdd: false },
  { id: 'B29', label: 'B29', bands: [29], lo: 717e6, hi: 728e6, tdd: false },
  { id: 'B12', label: 'B12/17', bands: [12, 17], lo: 729e6, hi: 746e6, tdd: false },
  { id: 'B13', label: 'B13', bands: [13], lo: 746e6, hi: 756e6, tdd: false },
  { id: 'B14', label: 'B14', bands: [14], lo: 758e6, hi: 768e6, tdd: false },
  { id: 'B5', label: 'B5/26', bands: [5, 26], lo: 859e6, hi: 894e6, tdd: false },
  { id: 'B2', label: 'B2/25', bands: [2, 25], lo: 1930e6, hi: 1995e6, tdd: false },
  { id: 'B4', label: 'B4/66', bands: [4, 66], lo: 2110e6, hi: 2200e6, tdd: false },
  { id: 'B30', label: 'B30', bands: [30], lo: 2350e6, hi: 2360e6, tdd: false },
  { id: 'B41', label: 'B41 TDD', bands: [41], lo: 2496e6, hi: 2690e6, tdd: true },
  { id: 'B48', label: 'B48 CBRS', bands: [48], lo: 3550e6, hi: 3700e6, tdd: true },
  { id: 'N77', label: 'n77 5G', bands: [], lo: 3450e6, hi: 3980e6, tdd: true },
];
const INTL: BandPreset[] = [
  { id: 'B28', label: 'B28', bands: [28], lo: 758e6, hi: 788e6, tdd: false },
  { id: 'B20', label: 'B20', bands: [20], lo: 791e6, hi: 821e6, tdd: false },
  { id: 'B5', label: 'B5', bands: [5], lo: 869e6, hi: 894e6, tdd: false },
  { id: 'B8', label: 'B8', bands: [8], lo: 925e6, hi: 960e6, tdd: false },
  { id: 'B32', label: 'B32', bands: [32], lo: 1452e6, hi: 1496e6, tdd: false },
  { id: 'B3', label: 'B3', bands: [3], lo: 1805e6, hi: 1880e6, tdd: false },
  { id: 'B1', label: 'B1', bands: [1], lo: 2110e6, hi: 2170e6, tdd: false },
  { id: 'B40', label: 'B40 TDD', bands: [40], lo: 2300e6, hi: 2400e6, tdd: true },
  { id: 'B38', label: 'B38 TDD', bands: [38], lo: 2570e6, hi: 2620e6, tdd: true },
  { id: 'B7', label: 'B7', bands: [7], lo: 2620e6, hi: 2690e6, tdd: false },
  { id: 'N78', label: 'n78 5G', bands: [], lo: 3300e6, hi: 3800e6, tdd: true },
];
export const CELL_REGIONS: Record<CellRegion, BandPreset[]> = { AMERICAS, INTL };
/** The bands of the region in use (the page and the worker each set it). */
export let CELL_BANDS: BandPreset[] = AMERICAS;
let region: CellRegion = 'AMERICAS';
export const cellRegion = (): CellRegion => region;
export function setCellRegion(r: CellRegion): void { region = r === 'INTL' ? 'INTL' : 'AMERICAS'; CELL_BANDS = CELL_REGIONS[region]; }
/** The region at a position: west of 25 degrees W (Alaska and Hawaii to Brazil) is AMERICAS, the rest INTL. */
export const cellRegionAt = (lat: number, lon: number): CellRegion => Number.isFinite(lat) && lon < -25 && lon >= -180 ? 'AMERICAS' : 'INTL';
/** Without a position: the clock's time zone (an America/ zone or Hawaii is AMERICAS, any other INTL). */
export function guessCellRegion(): CellRegion {
  try { return /^(America\/|Pacific\/Honolulu$)/.test(Intl.DateTimeFormat().resolvedOptions().timeZone) ? 'AMERICAS' : 'INTL'; } catch { return 'AMERICAS'; }
}
export const OCCUPIED_MHZ: [number, number][] = [[6, 1.08], [15, 2.7], [25, 4.5], [50, 9], [75, 13.5], [100, 18]];
/** Sample rate that holds a whole carrier of n RBs (a power-of-two FFT at 15 kHz). */
export const rateForRb = (nrb: number) => nrb <= 6 ? 1_920_000 : nrb <= 15 ? 3_840_000 : nrb <= 25 ? 7_680_000 : nrb <= 75 ? 15_360_000 : 30_720_000;
export const bandOf = (hz: number) => CELL_BANDS.find(b => hz >= b.lo - 1e5 && hz <= b.hi + 1e5) ?? null;

/** A stitched profile: power in dB at fixed steps from lo. */
export interface Profile { lo: number; step: number; db: Float32Array; seen: Uint8Array }
export function newProfile(lo: number, hi: number, step = 50_000): Profile {
  const n = Math.ceil((hi - lo) / step) + 1;
  return { lo, step, db: new Float32Array(n).fill(-200), seen: new Uint8Array(n) };
}
/** Writes one window's measurement (absolute Hz of its first point, step, dB values). */
export function stitch(p: Profile, lo: number, step: number, db: ArrayLike<number>): void {
  for (let i = 0; i < db.length; i++) {
    const j = Math.round((lo + i * step - p.lo) / p.step);
    if (j < 0 || j >= p.db.length) continue;
    p.db[j] = p.seen[j] ? Math.max(p.db[j], db[i]) : db[i]; p.seen[j] = 1;
  }
}
export interface CarrierGuess { centerHz: number; occupiedMhz: number; nrb: number; levelDb: number }
/**
 * Occupied blocks of the profile (above floor + 8 dB, at least 1 MHz) and the carrier centers they imply. A block
 * wider than one carrier is also offered as two or more 5 or 10 MHz carriers side by side.
 */
export function findCarriers(p: Profile, raster = 100_000): CarrierGuess[] {
  const vals = Array.from(p.db).filter((_, i) => p.seen[i]).sort((a, b) => a - b);
  if (vals.length < 10) return [];
  const floor = vals[Math.floor(vals.length * 0.15)], thr = floor + 8, out: CarrierGuess[] = [];
  const snap = (hz: number) => Math.round(hz / raster) * raster;
  let i = 0;
  while (i < p.db.length) {
    if (!p.seen[i] || p.db[i] < thr) { i++; continue; }
    let j = i, sum = 0;
    while (j < p.db.length && p.seen[j] && p.db[j] >= thr) { sum += p.db[j]; j++; }
    const lo = p.lo + (i - 0.5) * p.step, hi = p.lo + (j - 0.5) * p.step, w = (hi - lo) / 1e6, level = sum / (j - i) - floor;
    if (w >= 1) {
      let best = OCCUPIED_MHZ[0];
      for (const o of OCCUPIED_MHZ) if (Math.abs(o[1] - w) < Math.abs(best[1] - w)) best = o;
      out.push({ centerHz: snap((lo + hi) / 2), occupiedMhz: best[1], nrb: best[0], levelDb: level });
      if (w > 9.6) for (const [nrb, occ] of [[50, 9], [25, 4.5]] as [number, number][]) {
        const n = Math.round(w / (occ + 0.5));
        if (n < 2) continue;
        const pitch = (w * 1e6) / n;
        for (let k = 0; k < n; k++) out.push({ centerHz: snap(lo + pitch * (k + 0.5)), occupiedMhz: occ, nrb, levelDb: level });
      }
    }
    i = j;
  }
  const seen = new Set<number>();
  return out.filter(c => !seen.has(c.centerHz) && (seen.add(c.centerHz), true));
}

/**
 * The carriers a scan visits in [lo, hi]: exact centers first (SIB5 inter-frequency EARFCNs and cells already heard),
 * then the power-profile guesses that are not within 300 kHz of one of them (a raster search covers that much).
 */
export function scanCandidates(lo: number, hi: number, guesses: CarrierGuess[], exact: number[]): CarrierGuess[] {
  const out: CarrierGuess[] = [];
  for (const hz of exact) if (hz >= lo && hz <= hi && !out.some(c => Math.abs(c.centerHz - hz) < 50_000)) out.push({ centerHz: hz, occupiedMhz: 0, nrb: 0, levelDb: 0 });
  const n = out.length;
  for (const g of guesses) if (g.centerHz >= lo && g.centerHz <= hi && !out.slice(0, n).some(c => Math.abs(c.centerHz - g.centerHz) <= 300_000) && !out.some(c => c.centerHz === g.centerHz)) out.push(g);
  return out;
}
