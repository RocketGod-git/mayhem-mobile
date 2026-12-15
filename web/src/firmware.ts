/**
 * Firmware tool, the pure part: no DOM, no storage. HackRF SPI flash over vendor control transfers, Mayhem image
 * checks, the NetRF patch, the .ppfw.tar reader, a small zip writer for the SD card apps, and LPC43xx ROM DFU.
 * Everything here runs against anything shaped like a WebUSB device, so the tests drive it with fakes.
 */

// ---- USB ids and requests ------------------------------------------------------------------------------------------
export const HACKRF_VID = 0x1d50;
export const HACKRF_PID = 0x6089;
export const MAYHEM_SERIAL_PID = 0x6018;
/** The LPC43xx boot ROM's DFU device (hold DFU, tap RESET, release DFU). */
export const DFU_VID = 0x1fc9;
export const DFU_PID = 0x000c;
export const REQ = { ERASE: 10, WRITE: 11, READ: 12, BOARD: 14, VERSION: 15 } as const;
export const PAGE = 256;
const MB = 1024 * 1024;

// ---- boards ----------------------------------------------------------------------------------------------------------
export type BoardKind = 'one' | 'pro';
export interface BoardInfo {
  id: number; kind: BoardKind; name: string;
  /** SPI flash size in bytes, which is also the size of a Mayhem image for it. */
  flash: number;
  /** hackrf.app's name for it in fetch_*_firmware?device= */
  device: 'hackrf' | 'hpro';
  /** The image file in a Mayhem release, and the RAM firmware the ROM DFU loads. */
  file: string; dfu: string;
}
const ONE = { kind: 'one' as const, flash: MB, device: 'hackrf' as const, file: 'firmware_hackrf.bin', dfu: 'hackrf_usb.dfu' };
const PRO = { kind: 'pro' as const, flash: 4 * MB, device: 'hpro' as const, file: 'firmware_hpro.bin', dfu: 'hackrf_hpro_usb.dfu' };
/** The only boards this tool writes to. Anything else (and PortaRF, which cannot be told apart in HackRF mode) is refused. */
export const BOARDS: Readonly<Record<number, BoardInfo>> = {
  2: { id: 2, name: 'HackRF One', ...ONE },
  4: { id: 4, name: 'HackRF One r9', ...ONE },
  5: { id: 5, name: 'HackRF Pro', ...PRO },
};
/** The board picked by hand for DFU recovery, where the ROM does not say which one it is. */
export const KIND_BOARD: Readonly<Record<BoardKind, BoardInfo>> = { one: BOARDS[2], pro: BOARDS[5] };
export const boardById = (id: number): BoardInfo | null => BOARDS[id] ?? null;
/** The FPGA bitstream on a HackRF Pro image; everything from here to the checksum word is kept byte for byte. */
export const PRO_FPGA_OFFSET = 0x380000;

// ---- NetRF per board ------------------------------------------------------------------------------------------------
/** The HackRF One build of NetRF exists but has not been tested on hardware yet. */
export const NETRF_ONE_ENABLED = true; // bench-verified 2026-12-10 on a HackRF One R10 (H4M): boots, stock HackRF to a PC, 9.7 Msps
/** The NetRF HRF1 chunk for each board, under assets/firmware/. */
export const NETRF_CHUNK: Readonly<Record<BoardKind, string>> = { pro: 'netrf_hrf1_pro.chunk', one: 'netrf_hrf1_one.chunk' };
export const netrfOffered = (kind: BoardKind): boolean => kind === 'pro' || (kind === 'one' && NETRF_ONE_ENABLED);

// ---- control transfers with a timeout ------------------------------------------------------------------------------
/** The part of a WebUSB device this tool uses: control transfers on endpoint 0. */
export interface ControlDevice {
  controlTransferIn(setup: USBControlTransferParameters, length: number): Promise<USBInTransferResult>;
  controlTransferOut(setup: USBControlTransferParameters, data?: BufferSource): Promise<USBOutTransferResult>;
}
export class UsbTimeout extends Error {
  constructor(what: string, ms: number) { super(`The device stopped answering (${what}, no reply in ${Math.round(ms / 1000)} s).`); this.name = 'UsbTimeout'; }
}
/** WebUSB has no timeout of its own: a transfer the device never finishes hangs the page forever without this. */
export function withTimeout<T>(p: Promise<T>, ms: number, what: string): Promise<T> {
  let t: ReturnType<typeof setTimeout> | undefined;
  const timer = new Promise<never>((_, rej) => { t = setTimeout(() => rej(new UsbTimeout(what, ms)), ms); });
  return Promise.race([p, timer]).finally(() => clearTimeout(t));
}
const sleep = (ms: number) => new Promise<void>(r => setTimeout(r, ms));

// ---- flash reads that never stall -----------------------------------------------------------------------------------
export interface ReadPiece { addr: number; len: number }
/**
 * Stock Mayhem's HackRF mode stalls on any SPIFLASH_READ whose length is a multiple of 64 bytes: the data arrives but
 * the transfer never ends. So reads are split at page boundaries and any piece that is a multiple of 64 is read as
 * all but its last byte, then that byte on its own (a full page is 255 + 1).
 */
export function planRead(addr: number, len: number): ReadPiece[] {
  const out: ReadPiece[] = [];
  const end = addr + len;
  let a = addr;
  while (a < end) {
    const n = Math.min(end, (Math.floor(a / PAGE) + 1) * PAGE) - a;
    if (n % 64 === 0) { out.push({ addr: a, len: n - 1 }, { addr: a + n - 1, len: 1 }); }
    else out.push({ addr: a, len: n });
    a += n;
  }
  return out;
}
export const safeReadLength = (n: number): boolean => n > 0 && n <= PAGE && n % 64 !== 0;

export interface FlasherOptions {
  /** Any ordinary request. */
  timeoutMs?: number;
  /** The erase request and the wait for the chip to finish erasing (tens of seconds on a 4 MB chip). */
  eraseTimeoutMs?: number;
  /** Each page write (default 30 s): a write can wait on the chip too. */
  writeTimeoutMs?: number;
  /** The pause between probes while the chip erases (default 3 s). */
  probeGapMs?: number;
}
export type Progress = (done: number, total: number) => void;

/** A HackRF (or a PortaPack in HackRF mode) and its SPI flash. */
export class HackRfFlasher {
  private timeoutMs: number; private eraseTimeoutMs: number; private writeTimeoutMs: number; private probeGapMs: number;
  constructor(private dev: ControlDevice, opts: FlasherOptions = {}) {
    this.timeoutMs = opts.timeoutMs ?? 5000;
    this.eraseTimeoutMs = opts.eraseTimeoutMs ?? 120_000;
    this.writeTimeoutMs = opts.writeTimeoutMs ?? 30_000;
    this.probeGapMs = opts.probeGapMs ?? 3000;
  }
  async vin(req: number, value: number, index: number, len: number, ms = this.timeoutMs): Promise<Uint8Array> {
    if (req === REQ.READ && !safeReadLength(len)) throw new Error(`Internal error: a flash read of ${len} bytes would stall the device.`);
    const r = await withTimeout(this.dev.controlTransferIn({ requestType: 'vendor', recipient: 'device', request: req, value, index }, len), ms, `request ${req}`);
    if (r.status !== 'ok' || !r.data) throw new Error(`USB read failed (${r.status}).`);
    return new Uint8Array(r.data.buffer, r.data.byteOffset, r.data.byteLength);
  }
  async vout(req: number, value: number, index: number, data: Uint8Array = new Uint8Array(0), ms = this.timeoutMs): Promise<void> {
    const r = await withTimeout(this.dev.controlTransferOut({ requestType: 'vendor', recipient: 'device', request: req, value, index }, data), ms, `request ${req}`);
    if (r.status !== 'ok') throw new Error(`USB write failed (${r.status}).`);
  }
  /** Restarts the HackRF into Mayhem: NetRF's HackRF mode answers 0xF1, stock HackRF mode the standard reset (30).
   * The one that does not apply is refused, and once the board restarts the other request fails; both are fine. */
  async restart(): Promise<void> {
    for (const req of [0xF1, 30]) {
      try { await this.vout(req, 0, 0, new Uint8Array(0), 1500); } catch { /* refused, or already gone */ }
      await sleep(400);
    }
  }
  async boardId(): Promise<number> { return (await this.vin(REQ.BOARD, 0, 0, 1))[0]; }
  async version(): Promise<string> {
    const b = await this.vin(REQ.VERSION, 0, 0, 63);
    return new TextDecoder().decode(b).replace(/\0.*$/s, '').trim();
  }
  /** Whether the flash answers a short read just under `size` (the firmware refuses reads past its flash). */
  async answersAt(size: number): Promise<boolean> {
    try { await this.read(size - PAGE, 16); return true; } catch (e) { if (e instanceof UsbTimeout) throw e; return false; }
  }
  async read(addr: number, len: number): Promise<Uint8Array> {
    const out = new Uint8Array(len);
    for (const p of planRead(addr, len)) {
      const b = await this.vin(REQ.READ, p.addr >>> 16, p.addr & 0xffff, p.len);
      if (b.length !== p.len) throw new Error(`Short flash read at 0x${p.addr.toString(16)} (${b.length} of ${p.len} bytes).`);
      out.set(b, p.addr - addr);
    }
    return out;
  }
  async readAll(size: number, onProgress?: Progress): Promise<Uint8Array> {
    const img = new Uint8Array(size);
    const step = 16 * PAGE;
    for (let a = 0; a < size; a += step) {
      img.set(await this.read(a, Math.min(step, size - a)), a);
      onProgress?.(Math.min(size, a + step), size);
    }
    return img;
  }
  /** Erases the whole chip and waits for it. The firmware starts the erase and answers at once, and any flash request
   * after it waits inside the device until the erase is done (well over 5 s on a HackRF Pro's 4 MB chip). Windows fails
   * a control transfer that takes 5 s (measured 2026-12-12 on a Pro: "transfer error" at 5.0 s), so nothing may wait that
   * long: a short read probes the chip every few seconds until it answers. A probe that fails only means still busy. */
  async erase(): Promise<void> {
    await this.vout(REQ.ERASE, 0, 0, undefined, this.timeoutMs);
    const end = Date.now() + this.eraseTimeoutMs;
    for (;;) {
      await sleep(this.probeGapMs);
      try { await this.vin(REQ.READ, 0, 0, 16, Math.max(this.timeoutMs, 8000)); return; }
      catch (e) { if ((e as Error)?.name === 'NotFoundError' || Date.now() > end) throw e; }
    }
  }
  /** Writes every page that is not blank. Call erase() first. Each write has a long timeout of its own (libhackrf's
   * hackrf_spiflash waits forever), since a write can also wait on the chip. */
  async writeAll(img: Uint8Array, onProgress?: Progress): Promise<void> {
    for (let a = 0; a < img.length; a += PAGE) {
      const page = img.subarray(a, a + PAGE);
      if (!page.every(b => b === 0xff)) await this.vout(REQ.WRITE, a >>> 16, a & 0xffff, page, this.writeTimeoutMs);
      if ((a & 0x3fff) === 0 || a + PAGE >= img.length) onProgress?.(Math.min(img.length, a + PAGE), img.length);
    }
  }
}

export interface Identity {
  boardId: number;
  /** null: a board this tool will not write to (reason says why). */
  board: BoardInfo | null;
  version: string;
  netrfRunning: boolean;
  reason?: string;
}
/**
 * Probe a 1 MB board beyond its 1 MB: a HackRF One refuses that read, so a board that answers is not a plain One
 * (a PortaRF has 2 MB) and is refused. Needs a hardware check (see the report); switch off if a real One misbehaves.
 */
export const PROBE_BEYOND_ONE = true;

/** Who is on the other end, and whether its flash is the size its board id says. */
export async function identify(f: HackRfFlasher, usb?: { deviceVersionMajor?: number; deviceVersionMinor?: number }): Promise<Identity> {
  const boardId = await f.boardId();
  let version = '';
  try { version = await f.version(); } catch { version = ''; }
  const netrfRunning = usb?.deviceVersionMajor === 0x4e && usb?.deviceVersionMinor === 0x52;
  const board = boardById(boardId);
  if (!board) return { boardId, board: null, version, netrfRunning, reason: `Board id ${boardId} is not a HackRF One or HackRF Pro, so this tool will not write to it. PortaRF owners, please use hackrf.app.` };
  if (!(await f.answersAt(board.flash))) return { boardId, board: null, version, netrfRunning, reason: `The flash did not answer at ${board.flash / MB} MB, which a ${board.name} should. Nothing will be written. Unplug it, plug it back in and try again.` };
  if (board.kind === 'one' && PROBE_BEYOND_ONE) {
    // A 1 MB chip answers past 1 MB too: its addresses wrap, so 0x100000 reads the same bytes as 0x0 (measured on a
    // HackRF One with Mayhem n_260609). Only a second megabyte that differs from the first means a bigger flash.
    let bigger = false;
    try {
      for (const at of [0, 0x10000, 0x80000]) {
        const lo = await f.read(at, 255);
        let hi: Uint8Array;
        try { hi = await f.read(MB + at, 255); } catch (e) { if (e instanceof UsbTimeout) throw e; break; }
        if (lo.some((x, i) => x !== hi[i])) { bigger = true; break; }
      }
    } catch { return { boardId, board: null, version, netrfRunning, reason: 'The board stopped answering while its flash size was checked. Unplug it, plug it back in and try again. Nothing was written.' }; }
    await f.boardId();
    if (bigger) return { boardId, board: null, version, netrfRunning, reason: 'This board has more than 1 MB of flash, so it is not a plain HackRF One (a PortaRF, perhaps). Nothing will be written. PortaRF owners, please use hackrf.app.' };
  }
  return { boardId, board, version, netrfRunning };
}

// ---- Mayhem images --------------------------------------------------------------------------------------------------
/** The u32 little-endian word sum; every official Mayhem image sums to 0. */
export function wordSum(img: Uint8Array, end = img.length): number {
  const v = new DataView(img.buffer, img.byteOffset, img.byteLength);
  let s = 0;
  for (let i = 0; i + 4 <= end; i += 4) s = (s + v.getUint32(i, true)) >>> 0;
  return s;
}
export interface Chunk { tag: string; p: number; dlen: number }
export interface Chain { start: number; end: number; chunks: Chunk[] }
const isTag = (b: Uint8Array, o: number) => { for (let k = 0; k < 4; k++) if (b[o + k] < 48 || b[o + k] > 90) return false; return true; };
/** Where the baseband chunk chain may reach: the FPGA area on a Pro, the checksum word on a One. */
export const chainLimit = (img: Uint8Array): number => img.length === PRO.flash ? PRO_FPGA_OFFSET : img.length - 4;
/** Mayhem's baseband chunk chain: [tag(4) len(4) data(len + 4)]... ending in an all-zero 8-byte tag. */
export function findChain(img: Uint8Array, limit = chainLimit(img)): Chain | null {
  const v = new DataView(img.buffer, img.byteOffset, img.byteLength);
  for (let s = 0; s + 8 < limit; s += 4) {
    if (img[s] !== 0x50 || !isTag(img, s)) continue;
    let p = s; const chunks: Chunk[] = []; let ok = false;
    while (p + 8 <= limit) {
      if (v.getUint32(p, true) === 0) { ok = v.getUint32(p + 4, true) === 0 && chunks.length >= 10; break; }
      if (!isTag(img, p)) break;
      const dlen = v.getUint32(p + 4, true) + 4;
      if (dlen > limit) break;
      chunks.push({ tag: String.fromCharCode(...img.subarray(p, p + 4)), p, dlen });
      p += 8 + dlen;
    }
    if (ok) return { start: s, chunks, end: p + 8 };
  }
  return null;
}
/** Which board an image is for, by its size (PortaRF is recognized only to be refused). */
export function imageKind(img: Uint8Array): BoardKind | 'portarf' | null {
  return img.length === PRO.flash ? 'pro' : img.length === ONE.flash ? 'one' : img.length === 2 * MB ? 'portarf' : null;
}
const kindName = (k: BoardKind) => (k === 'pro' ? 'HackRF Pro' : 'HackRF One');

export type Check = { ok: true; chain: Chain } | { ok: false; reason: string };
/** A Mayhem image fit to write to this board. */
export function checkImage(img: Uint8Array, board: BoardInfo): Check {
  const kind = imageKind(img);
  if (kind === 'portarf') return { ok: false, reason: 'That is a PortaRF image (2 MB). This tool does not write PortaRF, please use hackrf.app.' };
  if (!kind) return { ok: false, reason: `That file is ${img.length.toLocaleString('en-US')} bytes, not a full Mayhem image (1 MB for a HackRF One, 4 MB for a HackRF Pro).` };
  if (kind !== board.kind) return { ok: false, reason: `That image is for a ${kindName(kind)}, and this is a ${board.name}.` };
  if (img.length !== board.flash) return { ok: false, reason: 'That image is not the size of this board\'s flash.' };
  if (wordSum(img) !== 0) return { ok: false, reason: 'That image\'s checksum does not add up, so it is damaged or not a Mayhem image.' };
  if (kind === 'pro' && img.subarray(PRO_FPGA_OFFSET, PRO_FPGA_OFFSET + 4).every(b => b === 0xff)) return { ok: false, reason: 'That HackRF Pro image has no FPGA bitstream at 0x380000.' };
  const chain = findChain(img);
  if (!chain) return { ok: false, reason: 'Mayhem\'s baseband chain was not found in that image.' };
  if (!chain.chunks.some(c => c.tag === 'HRF1')) return { ok: false, reason: 'That image has no HackRF mode (HRF1), so it could never be updated from here again.' };
  return { ok: true, chain };
}
/** A flash backup fit to restore to this board: the right size is required; a bad checksum is for the user to accept. */
export function checkRestore(img: Uint8Array, board: BoardInfo): { ok: boolean; reason?: string; sumOk: boolean } {
  if (img.length !== board.flash) return { ok: false, sumOk: false, reason: `That file is ${img.length.toLocaleString('en-US')} bytes, and a ${board.name} backup is ${board.flash.toLocaleString('en-US')}.` };
  return { ok: true, sumOk: wordSum(img) === 0 };
}
export const firstMismatch = (a: Uint8Array, b: Uint8Array): number => {
  if (a.length !== b.length) return Math.min(a.length, b.length);
  for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return i;
  return -1;
};

// ---- NetRF patch ----------------------------------------------------------------------------------------------------
export class PatchError extends Error { constructor(m: string) { super(m); this.name = 'PatchError'; } }
/**
 * This Mayhem with NetRF as its HackRF mode: only the HRF1 chunk changes, the chain after it slides along, the FPGA
 * area on a Pro is kept byte for byte, and the checksum word is set so the image sums to 0 again.
 */
export function patchHrf1(img: Uint8Array, chunk: Uint8Array): { out: Uint8Array; same: boolean } {
  const kind = imageKind(img);
  if (kind !== 'one' && kind !== 'pro') throw new PatchError('That is not a HackRF One or HackRF Pro image.');
  if (chunk.length < 12 || String.fromCharCode(...chunk.subarray(0, 4)) !== 'HRF1'
    || new DataView(chunk.buffer, chunk.byteOffset).getUint32(4, true) + 12 !== chunk.length) throw new PatchError('The iPhone support (NetRF) download is damaged.');
  if (wordSum(img) !== 0) throw new PatchError('The Mayhem image\'s checksum does not add up, so it is not one this tool understands.');
  const size = img.length, limit = chainLimit(img);
  if (kind === 'pro' && img.subarray(PRO_FPGA_OFFSET, PRO_FPGA_OFFSET + 4).every(b => b === 0xff)) throw new PatchError('No FPGA bitstream at 0x380000, so this Mayhem build is not supported yet.');
  const chain = findChain(img, limit);
  const old = chain?.chunks.find(c => c.tag === 'HRF1');
  if (!chain || !old) throw new PatchError('Mayhem\'s HackRF mode was not found in the image.');
  const parts: Uint8Array[] = [img.subarray(0, chain.start)];
  for (const c of chain.chunks) parts.push(c.tag === 'HRF1' ? chunk : img.subarray(c.p, c.p + 8 + c.dlen));
  parts.push(new Uint8Array(8));
  const used = parts.reduce((n, a) => n + a.length, 0);
  if (used > limit) throw new PatchError(`iPhone support (NetRF) does not fit in this Mayhem image (${(used - limit).toLocaleString('en-US')} bytes too many).`);
  const out = new Uint8Array(size).fill(0xff);
  let o = 0; for (const a of parts) { out.set(a, o); o += a.length; }
  if (kind === 'pro') out.set(img.subarray(PRO_FPGA_OFFSET, size - 4), PRO_FPGA_OFFSET);
  new DataView(out.buffer).setUint32(size - 4, (0 - wordSum(out, size - 4)) >>> 0, true);
  if (wordSum(out) !== 0) throw new PatchError('Internal checksum error.');
  const same = old.dlen + 8 === chunk.length && img.subarray(old.p, old.p + 8 + old.dlen).every((b, i) => b === chunk[i]);
  return { out, same };
}
/** Whether this image already carries exactly this NetRF. */
export function hasChunk(img: Uint8Array, chunk: Uint8Array): boolean {
  const old = findChain(img)?.chunks.find(c => c.tag === 'HRF1');
  return !!old && old.dlen + 8 === chunk.length && img.subarray(old.p, old.p + 8 + old.dlen).every((b, i) => b === chunk[i]);
}

// ---- .ppfw.tar ------------------------------------------------------------------------------------------------------
export interface TarEntry { name: string; data: Uint8Array }
const cstr = (b: Uint8Array) => { const z = b.indexOf(0); return new TextDecoder().decode(z < 0 ? b : b.subarray(0, z)); };
const octal = (b: Uint8Array) => { const s = cstr(b).trim(); return s ? parseInt(s, 8) : 0; };
/** Plain ustar files (and GNU long names). Directories are skipped. */
export function readTar(buf: Uint8Array): TarEntry[] {
  const out: TarEntry[] = [];
  let p = 0, longName = '';
  while (p + 512 <= buf.length) {
    const h = buf.subarray(p, p + 512);
    if (h.every(b => b === 0)) break;
    let sum = 0;
    for (let i = 0; i < 512; i++) sum += i >= 148 && i < 156 ? 32 : h[i];
    if (sum !== octal(h.subarray(148, 156))) throw new Error('The firmware package is damaged (tar header checksum).');
    const size = octal(h.subarray(124, 136)), type = String.fromCharCode(h[156] || 48);
    let name = cstr(h.subarray(0, 100));
    if (cstr(h.subarray(257, 262)) === 'ustar') { const pre = cstr(h.subarray(345, 500)); if (pre) name = `${pre}/${name}`; }
    const data = buf.subarray(p + 512, p + 512 + size);
    if (data.length !== size) throw new Error('The firmware package is cut short.');
    p += 512 + Math.ceil(size / 512) * 512;
    if (type === 'L') { longName = cstr(data); continue; }
    if (longName) { name = longName; longName = ''; }
    if (type === '0' || type === '\0' || type === '7') out.push({ name: name.replace(/^\.\//, ''), data });
  }
  return out;
}
export interface Package { firmware: Uint8Array; firmwareName: string; apps: TarEntry[] }
/** A Mayhem .ppfw.tar: FIRMWARE/<name>.bin is the raw flash image, APPS/ the SD card apps for that version. */
export function unpackPpfw(buf: Uint8Array): Package {
  const files = readTar(buf);
  const fw = files.find(f => /^FIRMWARE\/[^/]+\.bin$/i.test(f.name));
  if (!fw) throw new Error('The firmware package has no FIRMWARE/*.bin inside.');
  return { firmware: fw.data, firmwareName: fw.name.slice(9), apps: files.filter(f => /^APPS\/[^/]+$/i.test(f.name)) };
}
export const isTar = (buf: Uint8Array): boolean => buf.length >= 512 && cstr(buf.subarray(257, 262)) === 'ustar';

// ---- CRC-32 and a store-only zip ------------------------------------------------------------------------------------
const CRC_TABLE = (() => { const t = new Uint32Array(256); for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c >>> 0; } return t; })();
/** The CRC register after `data`, starting from 0xFFFFFFFF, without the final inversion (DFU suffixes store this). */
export function crc32Raw(data: Uint8Array, crc = 0xffffffff): number {
  for (let i = 0; i < data.length; i++) crc = CRC_TABLE[(crc ^ data[i]) & 0xff] ^ (crc >>> 8);
  return crc >>> 0;
}
export const crc32 = (data: Uint8Array): number => (crc32Raw(data) ^ 0xffffffff) >>> 0;
/** A zip with every file stored as is (the SD card apps are already compact). */
export function makeZip(files: TarEntry[]): Uint8Array {
  const enc = new TextEncoder(), locals: Uint8Array[] = [], central: Uint8Array[] = [];
  let off = 0;
  for (const f of files) {
    const name = enc.encode(f.name), crc = crc32(f.data);
    const lh = new Uint8Array(30 + name.length), lv = new DataView(lh.buffer);
    lv.setUint32(0, 0x04034b50, true); lv.setUint16(4, 20, true); lv.setUint16(8, 0, true);
    lv.setUint32(14, crc, true); lv.setUint32(18, f.data.length, true); lv.setUint32(22, f.data.length, true); lv.setUint16(26, name.length, true);
    lh.set(name, 30);
    const ch = new Uint8Array(46 + name.length), cv = new DataView(ch.buffer);
    cv.setUint32(0, 0x02014b50, true); cv.setUint16(4, 20, true); cv.setUint16(6, 20, true);
    cv.setUint32(16, crc, true); cv.setUint32(20, f.data.length, true); cv.setUint32(24, f.data.length, true); cv.setUint16(28, name.length, true);
    cv.setUint32(42, off, true); ch.set(name, 46);
    locals.push(lh, f.data); central.push(ch);
    off += lh.length + f.data.length;
  }
  const cdSize = central.reduce((n, c) => n + c.length, 0);
  const end = new Uint8Array(22), ev = new DataView(end.buffer);
  ev.setUint32(0, 0x06054b50, true); ev.setUint16(8, files.length, true); ev.setUint16(10, files.length, true);
  ev.setUint32(12, cdSize, true); ev.setUint32(16, off, true);
  const all = [...locals, ...central, end], out = new Uint8Array(all.reduce((n, a) => n + a.length, 0));
  let o = 0; for (const a of all) { out.set(a, o); o += a.length; }
  return out;
}

// ---- versions -------------------------------------------------------------------------------------------------------
export type VersionType = 'stable' | 'nightly' | 'custom' | 'unknown';
export function versionType(v: string): VersionType {
  if (/^v?\d+\.\d+\.\d+$/.test(v)) return 'stable';
  if (/^n_\d+$/.test(v)) return 'nightly';
  if (/^[a-f0-9]{6,}$/.test(v)) return 'custom';
  return 'unknown';
}
/** The release page for a Mayhem version string, as hackrf.app links it. */
export function versionLink(v: string): string {
  const t = versionType(v);
  if (t === 'stable') return `https://github.com/portapack-mayhem/mayhem-firmware/releases/tag/${v}`;
  if (t === 'nightly') { const d = v.slice(2); return `https://github.com/portapack-mayhem/mayhem-firmware/releases/tag/nightly-tag-20${d.slice(0, 2)}-${d.slice(2, 4)}-${d.slice(4, 6)}`; }
  if (t === 'custom') return `https://github.com/portapack-mayhem/mayhem-firmware/commit/${v}`;
  return '';
}
export const RELEASES_URL = 'https://github.com/portapack-mayhem/mayhem-firmware/releases';
export const WONT_BOOT_URL = 'https://github.com/portapack-mayhem/mayhem-firmware/wiki/Wont-boot';
export const ZADIG_URL = 'https://zadig.akeo.ie';
export const API = 'https://hackrf.app/api';
/** Our mirror of the official packages (firmware-mirror.yml): raw GitHub allows browser fetches, release downloads do not. */
export const MIRROR = 'https://raw.githubusercontent.com/RocketGod-git/mayhem-mobile/firmware-mirror';
const UPSTREAM_API = 'https://api.github.com/repos/portapack-mayhem/mayhem-firmware';
export type Channel = 'stable' | 'nightly';
export interface LatestVersions { stable: { version: string }; nightly: { version: string } }
interface MirrorFile { name: string; size: number; sha256: string; version: string }
interface MirrorManifest { stable: { version: string; files: Record<string, MirrorFile> }; nightly: { version: string; files: Record<string, MirrorFile> } }
type FetchFn = (url: string) => Promise<Response>;
/** A few tries before giving up: hosts answer 500 now and then. */
async function fetchRetry(url: string, what: string, fetchFn: FetchFn, tries = 3): Promise<Response> {
  let last = '';
  for (let i = 0; i < tries; i++) {
    try {
      const r = await fetchFn(url);
      if (r.ok) return r;
      last = `the server answered ${r.status}`;
    } catch (e) { last = (e as Error).message || 'no connection'; }
    if (i < tries - 1) await sleep(800 * (i + 1));
  }
  throw new Error(`${what} (${last})`);
}
let manifestCache: Promise<MirrorManifest> | null = null;
function mirrorManifest(fetchFn: FetchFn): Promise<MirrorManifest> {
  if (!manifestCache || fetchFn !== fetch) {
    const p = fetchRetry(`${MIRROR}/manifest.json?t=${Math.floor(Date.now() / 300000)}`, 'the mirror list', fetchFn, 2)
      .then(r => r.json() as Promise<MirrorManifest>)
      .then(m => { if (!m?.stable?.version || !m?.nightly?.version) throw new Error('the mirror list is not readable'); return m; });
    if (fetchFn !== fetch) return p;
    manifestCache = p.catch(e => { manifestCache = null; throw e; });
  }
  return manifestCache;
}
const tagToVersion = (tag: string): string => {
  const m = /^nightly-tag-20(\d\d)-(\d\d)-(\d\d)$/.exec(tag);
  return m ? `n_${m[1]}${m[2]}${m[3]}` : tag;
};
/** Latest stable and nightly: our mirror first, then GitHub's own API, then hackrf.app. */
export async function fetchVersions(fetchFn: FetchFn = fetch): Promise<LatestVersions> {
  const errs: string[] = [];
  try { const m = await mirrorManifest(fetchFn); return { stable: { version: m.stable.version }, nightly: { version: m.nightly.version } }; }
  catch (e) { errs.push((e as Error).message); }
  try {
    const st = await (await fetchRetry(`${UPSTREAM_API}/releases/latest`, 'GitHub', fetchFn, 2)).json() as { tag_name?: string };
    const list = await (await fetchRetry(`${UPSTREAM_API}/releases?per_page=20`, 'GitHub', fetchFn, 2)).json() as { tag_name: string; prerelease: boolean }[];
    const n = Array.isArray(list) ? list.find(r => r.prerelease && r.tag_name.startsWith('nightly-tag-')) : undefined;
    if (st?.tag_name && n) return { stable: { version: st.tag_name }, nightly: { version: tagToVersion(n.tag_name) } };
    errs.push('GitHub sent an unexpected list');
  } catch (e) { errs.push((e as Error).message); }
  try {
    const j = await (await fetchRetry(`${API}/get_versions`, 'hackrf.app', fetchFn)).json() as LatestVersions;
    if (j?.stable?.version && j?.nightly?.version) return j;
    errs.push('hackrf.app sent an unexpected list');
  } catch (e) { errs.push((e as Error).message); }
  throw new Error(`Could not get the version list: ${errs.join('; ')}. Try again, or get the file from the Mayhem releases page and use Flash a file.`);
}
async function sha256Hex(data: Uint8Array): Promise<string> {
  const h = new Uint8Array(await crypto.subtle.digest('SHA-256', data));
  return Array.from(h, b => b.toString(16).padStart(2, '0')).join('');
}
/** The official package for this board: our mirror (sha256 checked), then hackrf.app. Either way the image inside
 * still goes through checkImage (size, board, checksum) before anything is written. */
export async function fetchPackage(channel: Channel, board: BoardInfo, fetchFn: FetchFn = fetch): Promise<Package> {
  const errs: string[] = [];
  try {
    const m = await mirrorManifest(fetchFn);
    const f = m[channel].files[board.device];
    if (!f) throw new Error(`the mirror has no ${channel} package for this board`);
    const buf = new Uint8Array(await (await fetchRetry(`${MIRROR}/${channel}/${encodeURIComponent(f.name)}`, 'the mirror', fetchFn, 2)).arrayBuffer());
    if (buf.length !== f.size || await sha256Hex(buf) !== f.sha256) throw new Error('the mirrored file did not match its checksum');
    return unpackPpfw(buf);
  } catch (e) { errs.push((e as Error).message); }
  try {
    const r = await fetchRetry(`${API}/fetch_${channel}_firmware?device=${board.device}`, 'hackrf.app', fetchFn);
    return unpackPpfw(new Uint8Array(await r.arrayBuffer()));
  } catch (e) { errs.push((e as Error).message); }
  throw new Error(`Could not download the ${channel} firmware: ${errs.join('; ')}. Try again, or get the file from the Mayhem releases page and use Flash a file.`);
}

// ---- LPC43xx ROM DFU ------------------------------------------------------------------------------------------------
export interface DfuFile {
  /** What is sent: the whole file less the DFU suffix (the LPC header at its start stays, the ROM reads it). */
  payload: Uint8Array;
  suffix: { vid: number; pid: number; bcdDfu: number; crcOk: boolean } | null;
}
/** Strips and checks the 16-byte DFU suffix ('UFD' signature, CRC) when there is one. */
export function parseDfu(file: Uint8Array): DfuFile {
  const n = file.length;
  if (n > 16 && file[n - 8] === 0x55 && file[n - 7] === 0x46 && file[n - 6] === 0x44 && file[n - 5] === 16) {
    const v = new DataView(file.buffer, file.byteOffset, n);
    const crcOk = v.getUint32(n - 4, true) === crc32Raw(file.subarray(0, n - 4));
    if (!crcOk) throw new Error('The recovery file is damaged (DFU CRC does not match).');
    return { payload: file.subarray(0, n - 16), suffix: { pid: v.getUint16(n - 14, true), vid: v.getUint16(n - 12, true), bcdDfu: v.getUint16(n - 10, true), crcOk } };
  }
  return { payload: file, suffix: null };
}
/** The LPC43xx image header: its length field (in 512-byte blocks) must cover what follows it. */
export function lpcHeaderOk(payload: Uint8Array): boolean {
  if (payload.length < 32) return false;
  const blocks = payload[2] | (payload[3] << 8), body = payload.length - 16;
  return blocks * 512 >= body && blocks * 512 - body < 512;
}
export const DFU = { DNLOAD: 1, GETSTATUS: 3, CLRSTATUS: 4, GETSTATE: 5, ABORT: 6 } as const;
export const DFU_STATE = { IDLE: 2, DNLOAD_SYNC: 3, DNBUSY: 4, DNLOAD_IDLE: 5, MANIFEST_SYNC: 6, MANIFEST: 7, MANIFEST_WAIT_RESET: 8, ERROR: 10 } as const;
export interface DfuStatus { status: number; pollMs: number; state: number }
export interface DfuOptions { iface?: number; blockSize?: number; timeoutMs?: number; onProgress?: Progress; log?: (m: string) => void; wait?: (ms: number) => Promise<void> }
/** Standard DFU 1.1 download, as dfu-util does it against the LPC ROM (2048-byte blocks). */
export async function dfuDownload(dev: ControlDevice, payload: Uint8Array, o: DfuOptions = {}): Promise<void> {
  const iface = o.iface ?? 0, bs = o.blockSize ?? 2048, ms = o.timeoutMs ?? 5000, wait = o.wait ?? sleep;
  const setup = (request: number, value = 0): USBControlTransferParameters => ({ requestType: 'class', recipient: 'interface', request, value, index: iface });
  const out = async (request: number, value = 0, data: Uint8Array = new Uint8Array(0)) => {
    const r = await withTimeout(dev.controlTransferOut(setup(request, value), data), ms, `DFU request ${request}`);
    if (r.status !== 'ok') throw new Error(`DFU request ${request} failed (${r.status}).`);
  };
  const status = async (): Promise<DfuStatus> => {
    const r = await withTimeout(dev.controlTransferIn(setup(DFU.GETSTATUS), 6), ms, 'DFU status');
    if (r.status !== 'ok' || !r.data || r.data.byteLength < 6) throw new Error(`DFU status failed (${r.status}).`);
    const d = r.data;
    return { status: d.getUint8(0), pollMs: d.getUint8(1) | (d.getUint8(2) << 8) | (d.getUint8(3) << 16), state: d.getUint8(4) };
  };
  let s = await status();
  if (s.state === DFU_STATE.ERROR) { o.log?.(`DFU: clearing an earlier error (status ${s.status})`); await out(DFU.CLRSTATUS); s = await status(); }
  if (s.state !== DFU_STATE.IDLE) { o.log?.(`DFU: aborting state ${s.state}`); await out(DFU.ABORT); s = await status(); }
  if (s.state !== DFU_STATE.IDLE) throw new Error(`The DFU device is not ready (state ${s.state}). Unplug it and put it in DFU mode again.`);
  const blocks = Math.ceil(payload.length / bs);
  for (let i = 0; i < blocks; i++) {
    await out(DFU.DNLOAD, i, payload.subarray(i * bs, Math.min(payload.length, (i + 1) * bs)));
    const until = Date.now() + 10_000;
    for (;;) {
      s = await status();
      if (s.status !== 0 || s.state === DFU_STATE.ERROR) throw new Error(`The DFU device refused block ${i} (status ${s.status}, state ${s.state}).`);
      if (s.state === DFU_STATE.DNLOAD_IDLE) break;
      if (s.state !== DFU_STATE.DNBUSY && s.state !== DFU_STATE.DNLOAD_SYNC) throw new Error(`Unexpected DFU state ${s.state} after block ${i}.`);
      if (Date.now() > until) throw new Error(`The DFU device stayed busy on block ${i}.`);
      await wait(Math.max(1, s.pollMs));
    }
    o.onProgress?.(Math.min(payload.length, (i + 1) * bs), payload.length);
  }
  // the zero-length download ends it; the ROM then runs the image from RAM and the device leaves the bus, so an
  // error from here on is expected and not a failure
  await out(DFU.DNLOAD, blocks);
  try { s = await status(); o.log?.(`DFU: finished (state ${s.state})`); } catch { o.log?.('DFU: finished, the device left the bus'); }
}
