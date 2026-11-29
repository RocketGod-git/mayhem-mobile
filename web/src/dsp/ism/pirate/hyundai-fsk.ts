/** Twin of pirate/PPHyundaiFsk.kt. Worked out from a Hyundai ix20 (2011) lock press, not a ProtoPirate port. */
import { PPDecoder, PPModulation, ppConst, hx, type PPHit } from './pp-base.js';

/**
 * Hyundai FSK: 2-FSK about ±35 kHz on 433.92 MHz, Manchester at 500 us a half bit (1 kbit/s; upper tone then lower is
 * a 1). A press is about 100 ms of zero bits, then the same frame four times, each after a 4 ms hold on the upper
 * tone: seven zero bits, the bits 1 0, then a 32-bit ID that stays the same, a 32-bit code that changes every press,
 * a check byte (the XOR of the eight before it) and one more byte. The buttons are not known yet: only lock has been
 * heard, so the button is not shown.
 */
export class PPHyundaiFsk extends PPDecoder {
  /** Half bits since the last break: true is the upper tone (the FM list also runs every decoder inverted). */
  private half: boolean[] = [];
  private lastKey = '';
  private code = 0n; private check = 0; private extra = 0;

  constructor() { super('Hyundai FSK', PPModulation.FM, ppConst(500, 1000, 150, 72)); }

  override reset(): void { super.reset(); this.half = []; }

  feed(level: boolean, duration: number): void {
    const n = this.isShort(duration) ? 1 : this.isLong(duration) ? 2 : 0;
    if (n) { for (let i = 0; i < n; i++) this.half.push(level); if (this.half.length > 600) this.half.splice(0, this.half.length - 600); return; }
    // a hold (the 4 ms gap between copies, upper tone) closes a frame: its first half completes the last bit
    if (duration >= 2500 && level) this.half.push(true);
    this.frame();
    this.half = [];
  }

  /** The frame at the end of the half bits: zeros, then 1 0, then 80 bits. */
  private frame(): void {
    const h = this.half;
    // 80 bits after the sync (160 half bits), the sync (4), and at least five zero bits before it (10)
    for (let s = h.length - 164; s >= 10; s--) {
      // the sync: 1 (upper, lower) then 0 (lower, upper), after five zero bits (lower, upper)
      if (!(h[s] && !h[s + 1] && !h[s + 2] && h[s + 3])) continue;
      let pre = true;
      for (let k = 1; k <= 5 && pre; k++) pre = !h[s - 2 * k] && h[s - 2 * k + 1];
      if (!pre) continue;
      const bits: number[] = [];
      for (let k = 0; k < 80; k++) {
        const a = h[s + 4 + 2 * k], b = h[s + 5 + 2 * k];
        if (a === b) { bits.length = 0; break; }
        bits.push(a ? 1 : 0);
      }
      if (bits.length !== 80) continue;
      const by: number[] = [];
      for (let k = 0; k < 10; k++) { let v = 0; for (let j = 0; j < 8; j++) v = (v << 1) | bits[8 * k + j]; by.push(v); }
      let x = 0; for (let k = 0; k < 8; k++) x ^= by[k];
      if (x !== by[8]) continue;
      const id = (BigInt(by[0]) << 24n) | (BigInt(by[1]) << 16n) | (BigInt(by[2]) << 8n) | BigInt(by[3]);
      if (id === 0n || id === 0xFFFFFFFFn) continue;
      const key = by.map(v => v.toString(16).padStart(2, '0')).join('').toUpperCase();
      // the four copies of one press read the same: one hit a press
      if (key === this.lastKey) return;
      this.lastKey = key;
      this.code = (BigInt(by[4]) << 24n) | (BigInt(by[5]) << 16n) | (BigInt(by[6]) << 8n) | BigInt(by[7]);
      this.check = by[8]; this.extra = by[9];
      this.data = (id << 32n) | this.code; this.dataCountBit = 80; this.serial = id;
      this.emit();
      return;
    }
  }

  override describe(): PPHit {
    return { name: this.name, bits: this.dataCountBit, key: this.lastKey, serial: this.serial, btn: null, cnt: null,
      fields: [{ name: 'Code', value: hx('%08X', this.code) }, { name: 'Check', value: hx('%02X', this.check) + ' - OK' }, { name: 'Extra', value: hx('%02X', this.extra) }] };
  }

  override cString(h: PPHit): string {
    return `${h.name} ${h.bits}bit | Key:${h.key} | ` + hx('Sn:%08X', h.serial ?? 0n) + ` | Code:${h.fields[0]?.value ?? ''} | Check:${h.fields[1]?.value ?? ''}`;
  }
}
