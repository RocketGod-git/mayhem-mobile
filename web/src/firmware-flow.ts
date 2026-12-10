/**
 * Firmware tool, the runs: back up, check, confirm, erase, write, verify. No DOM; the screen and storage come in as
 * hooks, so the tests drive every path (and every way it can fail) with a fake device.
 *
 * The order never changes: a full backup is read, checked and saved before anything is erased; nothing is written
 * without one explicit yes; every byte is read back; a mismatch is written once more; and every way out says whether
 * anything was written and what the next safe step is.
 */
import { checkImage, checkRestore, firstMismatch, wordSum, type BoardInfo, type HackRfFlasher } from './firmware.js';

export type StageId = 'backup' | 'check' | 'write' | 'verify';
export type StageState = 'run' | 'done' | 'err' | 'skip' | null;
export type Written = 'nothing' | 'partial' | 'complete';
export type NextStep = 'none' | 'retry' | 'restore' | 'dfu';

export interface FlowResult {
  ok: boolean;
  written: Written;
  title: string;
  detail: string;
  next: NextStep;
  /** The backup read at the start of the run, so the screen can offer it straight back. */
  backup?: Uint8Array;
  /** Nothing needed changing: the flash already held exactly this. */
  same?: boolean;
}
export interface WriteSummary {
  board: string; current: string; target: string;
  /** Where the backup went, in a sentence. */
  backupNote: string;
  /** Anything else worth saying before a yes (a backup for another serial, a checksum that does not add up). */
  warning?: string;
}
export interface FlowHooks {
  stage(id: StageId, state: StageState, pct?: number): void;
  /** Bytes through the current stage, for speed and time left. */
  progress?(id: StageId, done: number, total: number): void;
  log(m: string): void;
  /** Keep the backup (a download and the browser's own store). Returns where it went, in a sentence. Throwing stops the run. */
  saveBackup(img: Uint8Array, sumOk: boolean): Promise<string>;
  /** The flash as read does not sum to 0: a restore of it would put back something damaged. */
  confirmBadBackup(sum: number): Promise<boolean>;
  /** The one yes before anything is erased. */
  confirmWrite(s: WriteSummary): Promise<boolean>;
  /** On while the flash is being erased or written: the leave-page guard and the do-not-unplug banner. */
  guard(on: boolean): void;
}
export interface Target {
  /** Its name in the confirm and the result, e.g. "Mayhem v2.4.0 (stable)". */
  label: string;
  /** What to write, made from the backup just read (NetRF is patched into the Mayhem already there). */
  build(current: Uint8Array): { img: Uint8Array; same?: boolean };
  /** 'mayhem' must pass every image check; 'restore' must be the right size, and a bad checksum needs a second yes. */
  kind: 'mayhem' | 'restore';
  warning?: string;
  /** Words for the success result. */
  doneText?: string;
}
export interface DeviceInfo { board: BoardInfo; version: string }

const NOTHING = 'Nothing was written.';
const PARTIAL_NEXT = 'The flash was erased and only partly written, so the HackRF may not start. Do not unplug it. Press Restore to put your backup back. If it no longer shows up as a HackRF, use DFU recovery.';
const errText = (e: unknown) => (e instanceof Error ? e.message : String(e)) || 'Unknown error.';

async function readBackup(f: HackRfFlasher, dev: DeviceInfo, h: FlowHooks): Promise<{ img: Uint8Array; sumOk: boolean; where: string } | FlowResult> {
  h.stage('backup', 'run', 0);
  h.log(`Backup: reading all ${dev.board.flash / 1024} KB of flash`);
  const img = await f.readAll(dev.board.flash, (d, t) => { h.stage('backup', 'run', 100 * d / t); h.progress?.('backup', d, t); });
  const sum = wordSum(img), sumOk = sum === 0;
  h.log(`Backup: read, checksum ${sumOk ? 'adds up' : `does NOT add up (0x${sum.toString(16)})`}`);
  if (!sumOk && !(await h.confirmBadBackup(sum))) {
    h.stage('backup', 'err');
    return { ok: false, written: 'nothing', title: 'Stopped before writing', detail: `The backup's checksum did not add up and you chose to stop. ${NOTHING}`, next: 'none', backup: img };
  }
  const where = await h.saveBackup(img, sumOk);
  h.log(`Backup: ${where}`);
  h.stage('backup', 'done');
  return { img, sumOk, where };
}

/** A full backup, checked and saved. Never writes. */
export async function runBackup(f: HackRfFlasher, dev: DeviceInfo, h: FlowHooks): Promise<FlowResult> {
  try {
    const b = await readBackup(f, dev, h);
    if ('ok' in b) return b;
    return { ok: true, written: 'nothing', title: 'Backup saved', detail: `${b.where}${b.sumOk ? '' : ' Its checksum does not add up, so the flash it came from was already damaged.'}`, next: 'none', backup: b.img };
  } catch (e) {
    h.stage('backup', 'err');
    return { ok: false, written: 'nothing', title: 'Backup stopped', detail: `${errText(e)} ${NOTHING} Unplug the HackRF, plug it back in and try again.`, next: 'retry' };
  }
}

/** Back up, check, confirm, then erase, write and verify (writing once more if the read-back differs). */
export async function runFlash(f: HackRfFlasher, dev: DeviceInfo, target: Target, h: FlowHooks): Promise<FlowResult> {
  let written: Written = 'nothing';
  let at: StageId = 'backup';
  let backup: Uint8Array | undefined;
  try {
    const b = await readBackup(f, dev, h);
    if ('ok' in b) return b;
    backup = b.img;

    at = 'check';
    h.stage('check', 'run', 30);
    const built = target.build(b.img);
    const img = built.img;
    let warning = target.warning;
    if (target.kind === 'mayhem') {
      const c = checkImage(img, dev.board);
      if (!c.ok) { h.stage('check', 'err'); return { ok: false, written: 'nothing', title: 'Not written', detail: `${c.reason} ${NOTHING}`, next: 'none', backup }; }
    } else {
      const c = checkRestore(img, dev.board);
      if (!c.ok) { h.stage('check', 'err'); return { ok: false, written: 'nothing', title: 'Not written', detail: `${c.reason} ${NOTHING}`, next: 'none', backup }; }
      if (!c.sumOk) warning = `${warning ? warning + ' ' : ''}This backup's checksum does not add up, so the HackRF may not start from it.`;
    }
    if (built.same || firstMismatch(img, b.img) < 0) {
      h.stage('check', 'done'); h.stage('write', 'skip'); h.stage('verify', 'skip');
      return { ok: true, written: 'nothing', same: true, title: 'Already installed', detail: `The flash already holds exactly ${target.label}. Nothing needed changing, and nothing was written.`, next: 'none', backup };
    }
    h.stage('check', 'done');
    h.log(`Check: ${target.label} is fit for this ${dev.board.name}`);

    const yes = await h.confirmWrite({ board: dev.board.name, current: dev.version || 'unknown', target: target.label, backupNote: b.where, warning });
    if (!yes) return { ok: false, written: 'nothing', title: 'Canceled', detail: `${NOTHING} Your backup is kept.`, next: 'none', backup };

    h.guard(true);
    for (let attempt = 1; attempt <= 2; attempt++) {
      at = 'write';
      h.stage('write', 'run', 0); h.stage('verify', null);
      h.log(attempt === 1 ? 'Write: erasing the flash (up to a minute)' : 'Write: erasing again for a second full write');
      written = 'partial';
      await f.erase();
      await f.writeAll(img, (d, t) => { h.stage('write', 'run', 100 * d / t); h.progress?.('write', d, t); });
      h.stage('write', 'done');
      at = 'verify';
      h.stage('verify', 'run', 0);
      const back = await f.readAll(img.length, (d, t) => { h.stage('verify', 'run', 100 * d / t); h.progress?.('verify', d, t); });
      const bad = firstMismatch(back, img);
      if (bad < 0) {
        written = 'complete';
        h.stage('verify', 'done');
        h.log('Verify: every byte matches');
        return { ok: true, written, title: 'Done', detail: target.doneText ?? `${target.label} is written and every byte checked.`, next: 'none', backup };
      }
      h.stage('verify', 'err');
      h.log(`Verify: mismatch at 0x${bad.toString(16)} on write ${attempt}`);
    }
    return { ok: false, written: 'partial', title: 'Verify failed twice', detail: `The flash did not read back the same after two full writes. ${PARTIAL_NEXT}`, next: 'restore', backup };
  } catch (e) {
    h.stage(at, 'err');
    h.log(`Stopped: ${errText(e)}`);
    if (written === 'nothing') return { ok: false, written, title: 'Stopped', detail: `${errText(e)} ${NOTHING}`, next: 'retry', backup };
    return { ok: false, written, title: 'Stopped while writing', detail: `${errText(e)} ${PARTIAL_NEXT}`, next: 'restore', backup };
  } finally {
    h.guard(false);
  }
}
