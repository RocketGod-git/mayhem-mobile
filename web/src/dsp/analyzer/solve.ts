/**
 * Working out an unknown checksum from frames that carry it.
 *
 * The common CRCs and sums are tried first (fields.ts findCheck, the fast path). When none holds, this solves for
 * one, given where the check sits (byte `at`, 8 or 16 bits wide, either byte order):
 *
 *  - CRC, any polynomial, any start value and final XOR, either bit order. A CRC is linear over GF(2) apart from a
 *    constant that depends only on the start value, the final XOR and the length: so for two frames of the same
 *    length, the XOR of their checks equals the plain CRC (start 0, final XOR 0) of the XOR of their bytes, and the
 *    start value and final XOR cancel. Every polynomial (all 65535 for 16 bits, 255 for 8) is tested on those
 *    differences in both bit orders; the frames' leading bytes that never differ add nothing to a CRC started at 0,
 *    so the polynomial does not depend on where the covered bytes begin. For each polynomial that holds, the start
 *    of the covered bytes and the start value are then looked for: start values 0 and all ones are tried from every
 *    byte, and the final XOR follows from the first frame. A result with a final XOR of 0 or all ones is preferred
 *    (as real protocols use), then the widest coverage. Frames of other lengths must agree too.
 *  - byte sums and XORs plus a constant: SUM-8 (or its negation) and XOR-8 over any run of bytes up to the check.
 *  - a Galois LFSR digest (8-bit): a key register steps through a Galois LFSR with generator g, one step per message
 *    bit (most significant bit first); every 1 bit XORs the current key into the digest; the key steps right, the
 *    generator XORed in when the bit shifted out was 1 (or left, XORed in when the top bit was 1). Any generator and
 *    starting key (65536 pairs, both directions), plus a final XOR from the first frame. The 16-bit digest the same
 *    way with a 16-bit key and generator, its key solved by linear algebra (see solveLfsr16).
 *
 * Without at least two frames that differ there is nothing to solve. With few frames many answers can fit: every
 * one found is returned, and the person is told to capture more.
 *
 * Twin of core/analyzer/Solve.kt and Solve.swift.
 */

export interface Solved {
  /** 'crc' | 'sum8' | 'negsum8' | 'xor8' | 'lfsr8' | 'lfsr16' */
  kind: string;
  width: number;
  poly: number;
  init: number;
  xorout: number;
  refl: boolean;
  /** LFSR digest: the starting key, and whether the key steps left. */
  key?: number;
  left?: boolean;
  /** Bytes [from, to) covered, the check at byte `at`, and its byte order (16-bit). */
  from: number;
  to: number;
  at: number;
  little: boolean;
  name: string;
}

const hx = (v: number, w: number) => '0x' + v.toString(16).toUpperCase().padStart(Math.ceil(w / 4), '0');

/** A CRC over bytes [a, b) with any parameters; reflected input and output when `refl`. */
export function crcAny(bytes: Uint8Array, a: number, b: number, width: number, poly: number, init: number, refl: boolean, xorout: number): number {
  const mask = width === 16 ? 0xffff : 0xff;
  let crc = init & mask;
  if (!refl) {
    const top = 1 << (width - 1);
    for (let i = a; i < b; i++) {
      crc ^= bytes[i] << (width - 8);
      for (let k = 0; k < 8; k++) crc = (crc & top ? (crc << 1) ^ poly : crc << 1) & mask;
    }
    return (crc ^ xorout) & mask;
  }
  // reflected: shift right with the polynomial reversed, which is the same CRC with input and output reflected
  let rp = 0; for (let k = 0; k < width; k++) if (poly & (1 << k)) rp |= 1 << (width - 1 - k);
  let r = 0; for (let k = 0; k < width; k++) if (crc & (1 << k)) r |= 1 << (width - 1 - k);
  crc = r;
  for (let i = a; i < b; i++) {
    crc ^= bytes[i];
    for (let k = 0; k < 8; k++) crc = crc & 1 ? (crc >>> 1) ^ rp : crc >>> 1;
  }
  return (crc ^ xorout) & mask;
}

/** The 16-bit Galois LFSR digest over bytes [a, b): as the 8-bit one with a 16-bit key and generator. */
export function lfsrDigest16(bytes: Uint8Array, a: number, b: number, gen: number, key: number, left: boolean): number {
  let sum = 0, k = key & 0xffff;
  for (let i = a; i < b; i++) {
    for (let bit = 7; bit >= 0; bit--) {
      if ((bytes[i] >> bit) & 1) sum ^= k;
      if (left) k = ((k << 1) ^ (k & 0x8000 ? gen : 0)) & 0xffff;
      else k = (k >> 1) ^ (k & 1 ? gen : 0);
    }
  }
  return sum;
}

/** The 8-bit Galois LFSR digest over bytes [a, b) (see the top of this file). */
export function lfsrDigest8(bytes: Uint8Array, a: number, b: number, gen: number, key: number, left: boolean): number {
  let sum = 0, k = key & 0xff;
  for (let i = a; i < b; i++) {
    for (let bit = 7; bit >= 0; bit--) {
      if ((bytes[i] >> bit) & 1) sum ^= k;
      if (left) k = ((k << 1) ^ (k & 0x80 ? gen : 0)) & 0xff;
      else k = (k >> 1) ^ (k & 1 ? gen : 0);
    }
  }
  return sum;
}

const storedOf = (r: Uint8Array, at: number, wb: number, little: boolean) => (wb === 1 ? r[at] : little ? r[at] | (r[at + 1] << 8) : (r[at] << 8) | r[at + 1]);

/**
 * Solve for the check at byte `at` (`width` 8 or 16) over `rows` (each frame's bytes from the data start). Returns
 * every model that holds on every frame, best first: CRCs, then sums and XORs, then LFSR digests. Stops after
 * `limit` CRC polynomials.
 */
export function solveCheck(rows: Uint8Array[], at: number, width: 8 | 16, limit = 12): Solved[] {
  const wb = width >> 3;
  const fit = rows.filter(r => r.length >= at + wb);
  if (fit.length < 2 || at < 1) return [];
  const out: Solved[] = [];
  for (const little of wb === 2 ? [false, true] : [false]) {
    const s = fit.map(r => storedOf(r, at, wb, little));
    if (s.every(v => v === s[0])) continue;
    out.push(...solveCrc(fit, s, at, width, little, limit));
    if (width === 8) out.push(...solveSums(fit, s, at), ...solveLfsr(fit, s, at));
    else out.push(...solveLfsr16(fit, s, at, little));
  }
  return out;
}

function solveCrc(rows: Uint8Array[], s: number[], at: number, width: number, little: boolean, limit: number): Solved[] {
  const mask = width === 16 ? 0xffff : 0xff, ones = mask;
  // differences between frames of the first frame's length: init and xorout cancel
  const r0 = rows[0];
  const diffs: { d: Uint8Array; x: number }[] = [];
  for (let j = 1; j < rows.length; j++) {
    const d = new Uint8Array(at);
    let any = false;
    for (let i = 0; i < at; i++) { d[i] = r0[i] ^ rows[j][i]; if (d[i]) any = true; }
    if (any) diffs.push({ d, x: s[0] ^ s[j] });
  }
  if (!diffs.length) return [];
  // the first byte where any frame differs: coverage may start anywhere up to it
  let firstDiff = at;
  for (const { d } of diffs) for (let i = 0; i < at; i++) if (d[i]) { firstDiff = Math.min(firstDiff, i); break; }
  const out: Solved[] = [];
  for (const refl of [false, true]) {
    for (let poly = 1; poly <= mask; poly++) {
      if (!diffs.every(({ d, x }) => crcAny(d, 0, at, width, poly, 0, refl, 0) === x)) continue;
      // where the covered bytes start, the start value, and the final XOR
      let best: Solved | null = null, bestScore = -1;
      for (let from = firstDiff; from >= 0; from--) {
        for (const init of [0, ones]) {
          const xorout = s[0] ^ crcAny(r0, from, at, width, poly, init, refl, 0);
          if (!rows.every((r, i) => crcAny(r, from, at, width, poly, init, refl, xorout) === s[i])) continue;
          const nice = xorout === 0 || xorout === ones ? 2 : 0;
          const score = nice * 1000 + (init === ones ? 1 : 0) * 500 + (at - from);
          if (score > bestScore) { bestScore = score; best = { kind: 'crc', width, poly, init, xorout, refl, from, to: at, at, little, name: '' }; }
        }
      }
      if (best) {
        best.name = `CRC-${width} poly ${hx(poly, width)}, init ${hx(best.init, width)}${refl ? ', reflected' : ''}, xor ${hx(best.xorout, width)}`;
        out.push(best);
        if (out.length >= limit) return out;
      }
    }
  }
  return out;
}

function solveSums(rows: Uint8Array[], s: number[], at: number): Solved[] {
  const out: Solved[] = [];
  for (let from = 0; from < at; from++) {
    const sum = (r: Uint8Array) => { let v = 0; for (let i = from; i < at; i++) v += r[i]; return v & 0xff; };
    const xor = (r: Uint8Array) => { let v = 0; for (let i = from; i < at; i++) v ^= r[i]; return v; };
    const base = { width: 8, poly: 0, init: 0, refl: false, from, to: at, at, little: false };
    const c1 = (s[0] - sum(rows[0])) & 0xff;
    if (rows.every((r, i) => ((sum(r) + c1) & 0xff) === s[i])) out.push({ ...base, kind: 'sum8', xorout: c1, name: `SUM-8 over bytes ${from}–${at - 1}${c1 ? ` plus ${hx(c1, 8)}` : ''}` });
    const c2 = (s[0] + sum(rows[0])) & 0xff;
    if (rows.every((r, i) => ((c2 - sum(r)) & 0xff) === s[i])) out.push({ ...base, kind: 'negsum8', xorout: c2, name: `${hx(c2, 8)} minus SUM-8 over bytes ${from}–${at - 1}` });
    const c3 = s[0] ^ xor(rows[0]);
    if (rows.every((r, i) => (xor(r) ^ c3) === s[i])) out.push({ ...base, kind: 'xor8', xorout: c3, name: `XOR-8 over bytes ${from}–${at - 1}${c3 ? ` xor ${hx(c3, 8)}` : ''}` });
  }
  // the widest coverage first
  return out.sort((x, y) => x.from - y.from).slice(0, 6);
}

function solveLfsr(rows: Uint8Array[], s: number[], at: number): Solved[] {
  const out: Solved[] = [];
  for (const left of [false, true]) {
    for (let gen = 1; gen < 256; gen++) {
      for (let key = 1; key < 256; key++) {
        // the digest is linear in the message: the difference of two frames' checks is the digest of their difference
        let ok = true;
        for (let j = 1; j < rows.length && ok; j++) {
          let d = 0, k = key;
          for (let i = 0; i < at; i++) {
            const x = rows[0][i] ^ rows[j][i];
            for (let bit = 7; bit >= 0; bit--) {
              if ((x >> bit) & 1) d ^= k;
              k = left ? ((k << 1) ^ (k & 0x80 ? gen : 0)) & 0xff : (k >> 1) ^ (k & 1 ? gen : 0);
            }
          }
          if (d !== (s[0] ^ s[j])) ok = false;
        }
        if (!ok) continue;
        const xorout = s[0] ^ lfsrDigest8(rows[0], 0, at, gen, key, left);
        out.push({ kind: 'lfsr8', width: 8, poly: gen, init: 0, xorout, refl: false, key, left, from: 0, to: at, at, little: false,
          name: `LFSR digest-8, generator ${hx(gen, 8)}, key ${hx(key, 8)}, ${left ? 'shifting left' : 'shifting right'}${xorout ? `, xor ${hx(xorout, 8)}` : ''} over bytes 0–${at - 1}` });
        if (out.length >= 6) return out;
      }
    }
  }
  return out;
}

/**
 * The 16-bit LFSR digest: 65535 generators each way are too many keys to try one by one (2^32 pairs), but for one
 * generator the digest is linear in the starting key: the digest of a message is the XOR of the key register's
 * values at its 1 bits, and each of those is a fixed linear map of the starting key. So for each generator the
 * digest of the first difference is worked out for each of the 16 single-bit keys (the columns of a 16 x 16 matrix
 * over GF(2)); a generator for which no key gives the wanted value is dropped at once. For the rest, every
 * difference's matrix is stacked and the key solved by elimination, then checked on every difference; the final XOR
 * follows from the first frame. Covers bytes 0..at-1; at most 6 found.
 */
function solveLfsr16(rows: Uint8Array[], s: number[], at: number, little: boolean): Solved[] {
  const out: Solved[] = [];
  const diffs: { d: Uint8Array; x: number }[] = [];
  for (let j = 1; j < rows.length; j++) {
    const d = new Uint8Array(at);
    let any = false;
    for (let i = 0; i < at; i++) { d[i] = rows[0][i] ^ rows[j][i]; if (d[i]) any = true; }
    if (any) diffs.push({ d, x: s[0] ^ s[j] });
  }
  if (!diffs.length) return out;
  const d0 = diffs[0];
  const col = new Uint16Array(16);
  for (const left of [false, true]) {
    for (let gen = 1; gen <= 0xffff; gen++) {
      for (let b = 0; b < 16; b++) col[b] = lfsrDigest16(d0.d, 0, at, gen, 1 << b, left);
      // the first difference alone rules out nearly every generator; the rest pin the key down (one difference
      // may leave some key bits free)
      if (solveGf2([{ cols: col, x: d0.x }]) < 0) continue;
      const sys = diffs.map(({ d, x }) => ({ cols: Uint16Array.from({ length: 16 }, (_, b) => lfsrDigest16(d, 0, at, gen, 1 << b, left)), x }));
      const key = solveGf2(sys);
      if (key < 0) continue;
      if (!diffs.every(({ d, x }) => lfsrDigest16(d, 0, at, gen, key, left) === x)) continue;
      const xorout = s[0] ^ lfsrDigest16(rows[0], 0, at, gen, key, left);
      out.push({ kind: 'lfsr16', width: 16, poly: gen, init: 0, xorout, refl: false, key, left, from: 0, to: at, at, little,
        name: `LFSR digest-16, generator ${hx(gen, 16)}, key ${hx(key, 16)}, ${left ? 'shifting left' : 'shifting right'}${xorout ? `, xor ${hx(xorout, 16)}` : ''} over bytes 0–${at - 1}` });
      if (out.length >= 6) return out;
    }
  }
  return out;
}

/**
 * Solve A k = x over GF(2) for a 16-bit k, A stacked from one or more 16 x 16 blocks each given by its columns
 * (column b = the block applied to the key with only bit b set). Returns a key (free bits taken as 0), or -1 when
 * there is none.
 */
function solveGf2(blocks: { cols: Uint16Array; x: number }[]): number {
  // one row per output bit of each block: bits 0..15 say which key bits feed it, bit 16 holds the target
  const m: number[] = [];
  for (const { cols, x } of blocks) for (let r = 0; r < 16; r++) { let v = 0; for (let b = 0; b < 16; b++) if ((cols[b] >> r) & 1) v |= 1 << b; m.push(v | (((x >> r) & 1) << 16)); }
  const pivotOf: number[] = [];
  let row = 0;
  for (let b = 0; b < 16 && row < m.length; b++) {
    let p = -1;
    for (let r = row; r < m.length; r++) if ((m[r] >> b) & 1) { p = r; break; }
    if (p < 0) continue;
    const t = m[p]; m[p] = m[row]; m[row] = t;
    for (let r = 0; r < m.length; r++) if (r !== row && (m[r] >> b) & 1) m[r] ^= m[row];
    pivotOf[row] = b; row++;
  }
  for (let r = row; r < m.length; r++) if ((m[r] >> 16) & 1) return -1;
  let k = 0;
  for (let r = 0; r < row; r++) if ((m[r] >> 16) & 1) k |= 1 << pivotOf[r];
  return k;
}

/** The value a solved model gives for a frame's bytes (to check it, or to fix a frame edited in the generator). */
export function solvedValue(m: Solved, bytes: Uint8Array): number {
  if (m.kind === 'crc') return crcAny(bytes, m.from, m.to, m.width, m.poly, m.init, m.refl, m.xorout);
  let v = 0;
  if (m.kind === 'lfsr8') return lfsrDigest8(bytes, m.from, m.to, m.poly, m.key ?? 0, !!m.left) ^ m.xorout;
  if (m.kind === 'lfsr16') return lfsrDigest16(bytes, m.from, m.to, m.poly, m.key ?? 0, !!m.left) ^ m.xorout;
  for (let i = m.from; i < m.to; i++) v = m.kind === 'xor8' ? v ^ bytes[i] : v + bytes[i];
  return m.kind === 'sum8' ? (v + m.xorout) & 0xff : m.kind === 'negsum8' ? (m.xorout - v) & 0xff : (v ^ m.xorout) & 0xff;
}

/**
 * A 16-bit CRC that holds on one frame on its own: each common model (fields.ts checkSpecs) over bytes [0, at) stored
 * at `at`, either byte order. Used to tell whether dewhitening uncovered a packet: with one frame, only a 16-bit
 * check is unlikely enough to hold by chance. Returns the check's name and place, or null.
 */
export function singleFrameCrc16(bytes: Uint8Array, specs: { kind: string; width: number; poly: number; init: number; refl: boolean; xorout: number }[]): { name: string; at: number } | null {
  for (let at = bytes.length - 2; at >= 2; at--) {
    for (const sp of specs) {
      if (sp.kind !== 'crc' || sp.width !== 16) continue;
      const v = crcAny(bytes, 0, at, 16, sp.poly, sp.init, sp.refl, sp.xorout);
      if (v === ((bytes[at] << 8) | bytes[at + 1]) || v === (bytes[at] | (bytes[at + 1] << 8))) return { name: `CRC-16 poly ${hx(sp.poly, 16)}, init ${hx(sp.init, 16)}${sp.refl ? ', reflected' : ''}${sp.xorout ? `, xor ${hx(sp.xorout, 16)}` : ''}`, at };
    }
  }
  return null;
}

/**
 * Why the solver cannot work on these frames, or null when it can: fewer than two frames reach the check, or every
 * frame that does is the same over the data and the check (a check is solved from how frames differ, so identical
 * frames carry nothing to solve from). Shown as the SOLVER line, and in capitals as the flash. Twin of Solve.kt.
 */
export function solverNote(rows: Uint8Array[], at: number, width: number): string | null {
  const end = at + width / 8;
  const reach = rows.filter(r => r.length >= end);
  if (reach.length < 2) return 'fewer than two frames reach the check, capture more frames';
  const r0 = reach[0];
  if (reach.every(r => { for (let i = 0; i < end; i++) if (r[i] !== r0[i]) return false; return true; })) return 'the frames are the same, capture frames that differ';
  return null;
}

/** The SOLVER line under COMPARE for what the solver found over `rows` frames. Twin of Solve.kt. */
export function solverLine(solved: Solved[], rows: number, note: string | null = null): string {
  return 'SOLVER · ' + (note ?? (solved.length
    ? `${solved.length === 1 ? '1 model holds' : `${solved.length} models hold`} on all ${rows} frames${solved.length > 3 ? ', capture more frames to narrow them' : ''}`
    : 'nothing holds on every frame'));
}

/** The flash after SOLVE CHECK. Twin of Solve.kt. */
export function solverFlash(solved: Solved[], note: string | null = null): string {
  if (note) return note.toUpperCase();
  return !solved.length ? 'NOTHING HOLDS, check the field or capture more frames' : solved.length === 1 ? '1 MODEL HOLDS' : `${solved.length} MODELS HOLD`;
}

/**
 * The same-frames note for frames compared whole (before any check is marked): every frame the same over the bytes
 * they all hold (and at least two frames), else null. SOLVE CHECK says this before asking for a check field. Twin of Solve.kt.
 */
export function sameFramesNote(rows: Uint8Array[]): string | null {
  if (rows.length < 2) return null;
  const len = Math.min(...rows.map(r => r.length));
  if (!len) return null;
  const n = solverNote(rows, 0, 8 * len);
  return n && n.startsWith('the frames are the same') ? n : null;
}
