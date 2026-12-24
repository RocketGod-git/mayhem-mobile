/**
 * Flash an ESP32 board over the serial ROM bootloader, in the browser, with esptool-js (Web Serial).
 * Used by the Firmware tool to flash our CrowLink firmware onto an Evil Crow RF V2 (ESP32 + two CC1101).
 * The image is a single merged .bin written at 0x0 (bootloader + partitions + app together), the same
 * artifact the native flashers use.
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

/** Evil Crow RF V2: ESP32 + two CC1101, CH340 USB-serial bridge. */
export const EVIL_CROW: EspTarget = {
  id: 'crowlink',
  name: 'Evil Crow RF V2',
  blurb: 'CrowLink, sub-GHz RX, TX and full duplex for ProtoPirate',
  bin: 'assets/firmware/crowlink-evilcrow-v2-0.1.0.bin',
  vendorId: 0x1a86,
  productId: 0x7523,
  baud: 460800,
};

export function hasWebSerial(): boolean {
  return typeof navigator !== 'undefined' && 'serial' in navigator;
}

/** Download the target's merged image and flash it at 0x0 over the ESP32 serial ROM bootloader. */
export async function flashEsp(target: EspTarget, hooks: EspFlashHooks): Promise<void> {
  if (!hasWebSerial()) {
    throw new Error('This browser has no Web Serial. Use Chrome or Edge on a computer, or Chrome on Android.');
  }
  const r = await fetch(target.bin, { cache: 'no-cache' });
  if (!r.ok) throw new Error(`Could not load ${target.bin} (${r.status}).`);
  const data = new Uint8Array(await r.arrayBuffer());
  hooks.log(`${target.name}: ${(data.length / 1024).toFixed(0)} KB image loaded`);

  const serial = (navigator as Navigator & { serial: { requestPort(opts?: unknown): Promise<SerialPort> } }).serial;
  const port = await serial.requestPort({ filters: [{ usbVendorId: target.vendorId, usbProductId: target.productId }] });
  const transport = new Transport(port, false);
  const terminal = {
    clean() { /* nothing to clear in our log view */ },
    writeLine: (d: string) => hooks.log(d.replace(/\s+$/, '')),
    write: (_d: string) => { /* partial lines ignored */ },
  };
  const loader = new ESPLoader({ transport, baudrate: target.baud, romBaudrate: 115200, terminal });
  try {
    const chip = await loader.main();
    hooks.log(`Connected over serial: ${chip}`);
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
  } finally {
    try { await transport.disconnect(); } catch { /* port already gone */ }
  }
}
