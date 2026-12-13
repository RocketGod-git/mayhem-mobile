/**
 * Where the radio sits when the user dials a frequency by hand. Every SDR has a strong spike at the center of its
 * span (the LO leaking through and the DC offset of the mixers, about 30 kHz either side), so a radio tuned exactly
 * onto the dialed frequency buries it. The radio goes 250 kHz above the channel instead (the same shift AIS, APRS
 * and HAM already use) and the receiver mixes the channel back down, so what was dialed is heard clean.
 *
 * The shift is bounded by the span: the channel keeps EDGE_GUARD clear of the span edge, where the anti-alias filter
 * rolls off. A rate too narrow for the full 250 kHz takes the largest shift that fits, and one that cannot fit even
 * MIN_SHIFT gets none (a shift smaller than the spike buys nothing).
 */
export const DIAL_SHIFT = 250_000;
/** Half the width of the spike at the radio's center. */
export const DC_CLEAR = 30_000;
/** How far a channel keeps from the edge of the span. */
export const EDGE_GUARD = 40_000;
/** The smallest shift worth making. */
export const MIN_SHIFT = 60_000;
/** HD Radio's digital sidebands reach this far either side of the station's center. */
export const HD_SIDEBAND = 200_000;
/** The margin HD keeps between its sidebands and the span edge (the same 260 kHz from the center HD_REACH keeps). */
export const HD_MARGIN = 60_000;

/** How far off a channel of width `bw` the radio may sit at `rate` samples per second (0: no room). */
export function dialShift(rate: number, bw: number, half = rate / 2): number {
  const s = Math.min(DIAL_SHIFT, Math.floor(half - bw / 2 - EDGE_GUARD));
  return s >= MIN_SHIFT ? s : 0;
}

/**
 * The radio's center for a channel dialed at `f`: `shift` above it, or below when above would pass the top of what
 * the radio tunes, and never under the radio's floor.
 */
export function dialLoFor(f: number, shift: number, min: number, max: number): number {
  let lo = f + shift;
  if (lo > max && f - shift >= min) lo = f - shift;
  return Math.max(min, Math.min(max, lo));
}

/** The radio's center for a channel of width `bw` dialed at `f`, at `rate`. */
export function dialLo(f: number, rate: number, bw: number, min: number, max: number): number {
  return dialLoFor(f, dialShift(rate, bw), min, max);
}

/** Whether a channel of width `bw` at `f` takes in the spike of a radio centered on `lo`. */
export function onSpike(f: number, lo: number, bw: number): boolean {
  return Math.abs(f - lo) < bw / 2 + DC_CLEAR;
}

/** HD Radio: how far off the station the radio may sit and still hold both sidebands with margin (0: no room). */
export function hdShift(rate: number): number {
  const s = Math.min(DIAL_SHIFT, Math.floor(rate / 2 - HD_SIDEBAND - HD_MARGIN));
  return s >= MIN_SHIFT ? s : 0;
}

/** Dispatch: the width of one of its channels. */
export const FLEET_BW = 12_500;
/** Dispatch reads carriers out to 0.44 of its rate either side of the center (its own span). */
export const fleetShift = (rate: number) => dialShift(rate, FLEET_BW, rate * 0.44 - FLEET_BW / 2);

/**
 * Dispatch following one call: halfway between the voice channel and the control channel when both fit, else the
 * voice channel a fifth of the span in. When that would put the voice channel on the spike (a control channel right
 * beside it), the radio goes `shift` above the voice channel instead.
 */
export function followCenter(voice: number, cc: number | null, span: number, shift: number): number {
  const c = cc !== null && Math.abs(voice - cc) < span * 0.8 ? Math.round((voice + cc) / 2) : Math.round(voice + span * 0.2);
  return shift && onSpike(voice, c, FLEET_BW) ? voice + shift : c;
}

/**
 * Dispatch locked on a system: the scan window that holds its control channel, unless none does or its center would
 * put the control channel on the spike; then the control channel itself, dialed (`null`: dial it).
 */
export function lockWindow(cc: number, windowHz: number | null): number | null {
  return windowHz !== null && !onSpike(cc, windowHz, FLEET_BW) ? windowHz : null;
}

/**
 * A plain receiver's center after a frequency is dialed by hand at `f`, with the radio now at `lo`: it stays where it
 * is while the channel is inside the span (`guard` from its edge) and clear of the spike, so the waterfall is not
 * thrown sideways; otherwise it goes to dialLo.
 */
export function handLo(f: number, lo: number, rate: number, bw: number, guard: number, min: number, max: number): number {
  return Math.abs(f - lo) > rate / 2 - guard || onSpike(f, lo, bw) ? dialLo(f, rate, bw, min, max) : lo;
}

/** HD Radio's center after a station is picked by hand: the same, with HD's own reach and shift. */
export function hdHandLo(f: number, lo: number, rate: number, reach: number, min: number, max: number): number {
  return Math.abs(f - lo) > reach || onSpike(f, lo, HD_SIDEBAND) ? dialLoFor(f, hdShift(rate), min, max) : lo;
}
