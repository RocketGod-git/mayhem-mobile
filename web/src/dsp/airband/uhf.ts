/**
 * Airband's second band: military aviation UHF, 225.000 to 399.975 MHz AM on the 25 kHz grid. The same receiver as the
 * civil VHF band (every channel in the span at once), but the band is 175 MHz wide, so no radio holds it in one span:
 * SCAN BAND steps the span through it window by window and lists the channels actually heard. A channel is named only
 * where the data names it: 243.000 MHz is GUARD (the international military aviation emergency channel), and the UHF
 * frequency rows OurAirports publishes for nearby fields name theirs (`EGVA TWR`). Everything else shows its frequency.
 */
import { airSpanHalf, airTypeName } from './plan.js';

export const MIL_LO = 225_000_000, MIL_HI = 399_975_000;
export const MIL_STEP = 25_000;
/** International military aviation emergency (Guard). */
export const GUARD_HZ = 243_000_000;
export const GUARD_LABEL = 'GUARD';
/** Published UHF rows are tuned on this grid (a few fields publish 5 kHz steps). */
export const MIL_TUNE_STEP = 5_000;
/** SCAN BAND stays on a window at least this long (the receiver settles for 3 s first), and this long after the last
 *  channel heard in it closes, so a reply is not cut off. */
export const MIL_DWELL_MS = 8_000, MIL_HANG_MS = 4_000;

/** Whether a frequency is in the military UHF band. */
export const isMilUhf = (hz: number) => hz >= MIL_LO - 2_500 && hz <= MIL_HI + 2_500;
/** A published UHF frequency on the receiver's grid (the nearest 5 kHz). */
export const milTuneHz = (hz: number) => Math.round(hz / MIL_TUNE_STEP) * MIL_TUNE_STEP;

/** Every channel of the band, 225.000 to 399.975 MHz. */
export function milScanList(): number[] {
  const out: number[] = [];
  for (let hz = MIL_LO; hz <= MIL_HI; hz += MIL_STEP) out.push(hz);
  return out;
}

/**
 * The span's step through the band at a sample rate: windows a multiple of 50 kHz wide whose centers sit halfway
 * between two channels (never on a channel's DC), each holding every channel inside it with room to spare.
 */
export function milWindowStep(rate: number): number {
  return Math.max(50_000, Math.floor(2 * (airSpanHalf(rate) - 16_500) / 50_000) * 50_000);
}
/** SCAN BAND's window centers at a sample rate, lowest first. */
export function milWindows(rate: number): number[] {
  const step = milWindowStep(rate), out: number[] = [];
  for (let lo = MIL_LO; lo <= MIL_HI; lo += step) out.push(lo + step / 2 - MIL_STEP / 2);
  return out;
}
/** The channels a window holds. */
export function milWindowChans(centerHz: number, rate: number): number[] {
  const half = milWindowStep(rate) / 2;
  return milScanList().filter(hz => hz >= centerHz - half && hz < centerHz + half);
}
/** The window holding [hz] (its index), or -1. */
export function milWindowOf(hz: number, rate: number): number {
  const w = milWindows(rate), half = milWindowStep(rate) / 2;
  return w.findIndex(c => hz >= c - half && hz < c + half);
}

/** An airport's UHF channel as the data has it. */
export interface MilAirChan { hz: number; type: string }
/**
 * SCAN BAND's labels: GUARD on 243.000, and each frequency a nearby field publishes named for the nearest field
 * using it (the list is nearest first). Nothing else is named.
 */
export function milLabels(aps: { ident: string; chans: MilAirChan[] }[]): Map<number, string> {
  const out = new Map<number, string>([[GUARD_HZ, GUARD_LABEL]]);
  for (const a of aps) for (const c of a.chans) { const hz = milTuneHz(c.hz); if (!out.has(hz)) out.set(hz, `${a.ident} ${airTypeName(c.type)}`); }
  return out;
}
/** A field's UHF channels as rows name them (one a frequency), GUARD named as GUARD whoever lists it. */
export function milAirportChans(ap: { ident: string; chans: MilAirChan[] }): { hz: number; name: string }[] {
  const out: { hz: number; name: string }[] = [];
  for (const c of ap.chans) {
    const hz = milTuneHz(c.hz);
    if (!out.some(o => o.hz === hz)) out.push({ hz, name: hz === GUARD_HZ ? GUARD_LABEL : `${ap.ident} ${airTypeName(c.type)}` });
  }
  return out.sort((a, b) => a.hz - b.hz);
}

/**
 * SCAN BAND's stepper: each window for at least [MIL_DWELL_MS], longer while a channel in it is on the air and for
 * [MIL_HANG_MS] after (a scan never cuts a conversation), then the next. Paused, it stays where it is.
 */
export class MilScan {
  idx = 0; until = 0; hold = 0; paused = false;
  constructor(public n: number, now: number, idx = 0) { this.idx = Math.max(0, Math.min(n - 1, idx)); this.until = now + MIL_DWELL_MS; }
  /** The window to move to now, or null to stay. [open]: a channel in this window is on the air. */
  step(now: number, open: boolean): number | null {
    if (open) this.hold = now + MIL_HANG_MS;
    if (this.paused || this.n < 2 || now < this.until || now < this.hold) return null;
    this.idx = (this.idx + 1) % this.n; this.until = now + MIL_DWELL_MS;
    return this.idx;
  }
  /** Moved by hand (or by a retune): the dwell starts over there. */
  moved(idx: number, now: number): void { this.idx = idx; this.until = now + MIL_DWELL_MS; this.hold = 0; }
  /** Seconds left on this window (0 while held by a channel on the air). */
  left(now: number): number { return Math.max(0, Math.ceil((Math.max(this.until, this.hold) - now) / 1000)); }
}
