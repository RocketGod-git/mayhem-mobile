/**
 * Data whitening: many packet radios XOR their payload with a pseudo-random sequence before sending it, so long
 * runs of equal bits never reach the air. Reading such a packet, the bits after the sync word look random from
 * frame to frame even where the data is fixed; XORed with the same sequence again they read plainly.
 *
 *  - PN9, as the TI CC1101 and the Silicon Labs Si443x whiten: a 9-bit LFSR, x^9 + x^5 + 1, started at all ones
 *    (0x1FF). Each byte of the sequence is the register's low 8 bits; the register then steps 8 times, each step
 *    shifting right and feeding bit 0 XOR bit 5 in at bit 8. The sequence starts FF E1 1D 9A ED 85 33 24. Bytes
 *    go out most significant bit first, so it is XORed onto the bits in that order, starting at the first bit
 *    after the sync word.
 *  - CCITT 7-bit: the x^7 + x^4 + 1 scrambler, bit by bit from a register of all ones (0x7F): each step the
 *    output is bit 6 XOR bit 3, which is shifted in at bit 0.
 *
 * Twin of core/analyzer/Whiten.kt and Whiten.swift.
 */

export type Whitening = 'pn9' | 'ccitt7';
export const WHITENINGS: Whitening[] = ['pn9', 'ccitt7'];

/** The first `n` bytes of the PN9 sequence from `seed`. */
export function pn9Bytes(n: number, seed = 0x1ff): Uint8Array {
  const out = new Uint8Array(n);
  let s = seed & 0x1ff;
  for (let i = 0; i < n; i++) {
    out[i] = s & 0xff;
    for (let k = 0; k < 8; k++) { const b = (s ^ (s >> 5)) & 1; s = (s >> 1) | (b << 8); }
  }
  return out;
}

/** The sequence as bits ('0'/'1'), `n` of them, most significant bit of each byte first. */
export function whitenBits(kind: Whitening, n: number): string {
  let out = '';
  if (kind === 'pn9') {
    const bytes = pn9Bytes(Math.ceil(n / 8));
    for (const b of bytes) out += b.toString(2).padStart(8, '0');
    return out.slice(0, n);
  }
  let s = 0x7f;
  for (let i = 0; i < n; i++) { const o = ((s >> 6) ^ (s >> 3)) & 1; s = ((s << 1) | o) & 0x7f; out += o ? '1' : '0'; }
  return out;
}

/** Bits with the sequence XORed on from bit `from` (whitening and dewhitening are the same operation). */
export function dewhiten(bits: string, kind: Whitening, from: number): string {
  if (from < 0 || from >= bits.length) return bits;
  const seq = whitenBits(kind, bits.length - from);
  let out = bits.slice(0, from);
  for (let i = from; i < bits.length; i++) out += bits[i] === seq[i - from] ? '0' : '1';
  return out;
}

/**
 * Where a frame's whitened part may start: after its training run (alternating bits from the start, 16 or more) and
 * a sync word of 16 or 32 bits. Where the run ends is not certain by one bit: when the preamble's last bit and the
 * sync's first differ, the sync's first bit carries the alternation on (0xAA then 0xD3: …1010 1101…), so the run
 * seems to end a bit late. The places in order: run end + 16, run end - 1 + 16, run end + 32, run end - 1 + 32, or,
 * when the frame is a whole number of bytes from run end - 1 (a sync word and its packet are whole bytes), the
 * run end - 1 places first. Frames without a training run: after 16 or 32 bits.
 */
export function whitenStarts(bits: string): number[] {
  let e = 1;
  while (e < bits.length && bits[e] !== bits[e - 1]) e++;
  const early = (bits.length - (e - 1)) % 8 === 0;
  const c = e < 16 ? [16, 32] : early ? [e + 15, e + 16, e + 31, e + 32] : [e + 16, e + 15, e + 32, e + 31];
  return c.filter(x => x < bits.length);
}

/** The first of those places (what AUTO uses). */
export const whitenStart = (bits: string): number => whitenStarts(bits)[0] ?? bits.length;
