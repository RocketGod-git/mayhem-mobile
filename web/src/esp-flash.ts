/**
 * Flash an ESP32 board over the serial ROM bootloader, in the browser, with esptool-js (Web Serial).
 * Used by the Firmware tool for the Evil Crow RF V2 (ESP32 + two CC1101): our CrowLink firmware, the stock
 * Evil Crow firmware, a full-flash backup you can download, and a restore from any .bin you saved. Images are
 * single merged .bin files written at 0x0 (bootloader + partitions + app together), the same artifact the
 * native flashers use. A backup is the whole 4 MB flash, so a restore puts the board back exactly as it was.
 */
import { ESPLoader, Transport, type FlashModeValues, type FlashFreqValues, type FlashSizeValues } from 'esptool-js';

export interface EspFlashHooks {
  log(msg: string): void;
  progress(written: number, total: number): void;
}

/** A flashable ESP32 board: a merged image plus the USB-serial chip to pick in the port chooser. */
export interface EspTarget {
  id: string;
  name: string;
  blurb: string;
  bin: string;          // asset path, fetched at flash time
  vendorId: number;     // USB-serial bridge VID/PID, to prefilter the Web Serial port chooser
  productId: number;
  baud: number;
}

/** The Evil Crow RF V2 uses a CH340 USB-serial bridge; the whole flash is 4 MB. */
const CROW_VID = 0x1a86;
const CROW_PID = 0x7523;
const CROW_BAUD = 460800;
export const CROW_FLASH_SIZE = 0x400000; // 4 MB

/** Our CrowLink firmware: sub-GHz RX, TX and full duplex that feed ProtoPirate. */
export const EVIL_CROW: EspTarget = {
  id: 'crowlink',
  name: 'CrowLink (ours)',
  blurb: 'CrowLink, sub-GHz RX, TX and full duplex for ProtoPirate',
  bin: 'assets/firmware/crowlink-evilcrow-v2-0.2.3.bin',
  vendorId: CROW_VID,
  productId: CROW_PID,
  baud: CROW_BAUD,
};

/** Stock Evil Crow RF V2 firmware (the original web UI). A clean way back off CrowLink. */
export const EVIL_CROW_STOCK: EspTarget = {
  id: 'stock',
  name: 'Stock Evil Crow RF',
  blurb: 'the original Evil Crow firmware and its own Wi-Fi web interface',
  bin: 'assets/firmware/evilcrow-stock-v2-4m.bin',
  vendorId: CROW_VID,
  productId: CROW_PID,
  baud: CROW_BAUD,
};

export const CROW_TARGETS: EspTarget[] = [EVIL_CROW, EVIL_CROW_STOCK];

export function hasWebSerial(): boolean {
  return typeof navigator !== 'undefined' && 'serial' in navigator;
}

function serialApi(): { requestPort(opts?: unknown): Promise<SerialPort> } {
  return (navigator as Navigator & { serial: { requestPort(opts?: unknown): Promise<SerialPort> } }).serial;
}

/** Pick the Evil Crow's CH340 serial port (the chooser is prefiltered to it) and open an ESP loader on it. */
async function openLoader(baud: number, hooks: EspFlashHooks): Promise<{ loader: ESPLoader; transport: Transport }> {
  if (!hasWebSerial()) {
    throw new Error('This browser has no Web Serial. Use Chrome or Edge on a computer, or Chrome on Android.');
  }
  const port = await serialApi().requestPort({ filters: [{ usbVendorId: CROW_VID, usbProductId: CROW_PID }] });
  const transport = new Transport(port, false);
  const terminal = {
    clean() { /* nothing to clear in our log view */ },
    writeLine: (d: string) => hooks.log(d.replace(/\s+$/, '')),
    write: (_d: string) => { /* partial lines ignored */ },
  };
  const loader = new ESPLoader({ transport, baudrate: baud, romBaudrate: 115200, terminal });
  const chip = await loader.main();
  hooks.log(`Connected over serial: ${chip}`);
  return { loader, transport };
}

/** Write a merged image to flash at 0x0 over an already-open loader. */
async function writeImage(loader: ESPLoader, data: Uint8Array, hooks: EspFlashHooks): Promise<void> {
  await loader.writeFlash({
    fileArray: [{ data, address: 0 }],
    flashMode: 'keep' as FlashModeValues,
    flashFreq: 'keep' as FlashFreqValues,
    flashSize: 'keep' as FlashSizeValues,
    eraseAll: false,
    compress: true,
    reportProgress: (_i: number, written: number, total: number) => hooks.progress(written, total),
  });
  hooks.log('Written and verified. Resetting the board...');
  await loader.after('hard_reset');
}

/** Flash raw image bytes (a backup file you picked) onto the Evil Crow at 0x0. */
export async function flashEspBytes(data: Uint8Array, hooks: EspFlashHooks): Promise<void> {
  hooks.log(`Restoring a ${(data.length / 1024).toFixed(0)} KB image`);
  const { loader, transport } = await openLoader(CROW_BAUD, hooks);
  try {
    await writeImage(loader, data, hooks);
  } finally {
    try { await transport.disconnect(); } catch { /* port already gone */ }
  }
}

/** Download the target's merged image and flash it at 0x0 over the ESP32 serial ROM bootloader. */
export async function flashEsp(target: EspTarget, hooks: EspFlashHooks): Promise<void> {
  const r = await fetch(target.bin, { cache: 'no-cache' });
  if (!r.ok) throw new Error(`Could not load ${target.bin} (${r.status}).`);
  const data = new Uint8Array(await r.arrayBuffer());
  hooks.log(`${target.name}: ${(data.length / 1024).toFixed(0)} KB image loaded`);
  const { loader, transport } = await openLoader(target.baud, hooks);
  try {
    await writeImage(loader, data, hooks);
  } finally {
    try { await transport.disconnect(); } catch { /* port already gone */ }
  }
}

/** Read the Evil Crow's whole 4 MB flash into a merged image you can save and later restore. */
export async function backupEsp(hooks: EspFlashHooks): Promise<Uint8Array> {
  const { loader, transport } = await openLoader(CROW_BAUD, hooks);
  try {
    hooks.log('Reading the whole 4 MB flash. This takes a couple of minutes...');
    const data = await loader.readFlash(0, CROW_FLASH_SIZE, (_pkt, read, total) => hooks.progress(read, total));
    hooks.log('Flash read. Saving the backup file...');
    await loader.after('hard_reset');
    return data;
  } finally {
    try { await transport.disconnect(); } catch { /* port already gone */ }
  }
}
